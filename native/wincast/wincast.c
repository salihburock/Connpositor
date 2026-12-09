// wincast — capture a single KWin window and stream it as encoded video.
//
// Pipeline: zkde_screencast_unstable_v1.stream_window (KWin) -> PipeWire stream
// (SHM buffers + damage metadata) -> libavcodec NVENC (h264/hevc/av1) -> stdout.
//
// KWin only exposes zkde_screencast to executables that have a .desktop file
// with X-KDE-Wayland-Interfaces=zkde_screencast_unstable_v1 (see install.sh).
//
// stdout framing (all integers big-endian), one record per message:
//   u8 type, u32 payload_len, payload
//   'J' : UTF-8 JSON object (events: ready, format, closed, failed, stats, error)
//   'V' : u64 pts_us, u8 flags (bit0 = keyframe), u16 width, u16 height, bitstream (Annex B)
// With --probe no video is encoded and every record is a plain JSON line instead.
//
// stdin accepts newline-terminated commands:
//   key                              force a keyframe
//   bitrate <kbps>                   change the target bitrate
//   crop <top> <left> <right> <bottom>  crop margins, e.g. to drop the title bar
//   quit

#define _GNU_SOURCE
#include <errno.h>
#include <getopt.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <wayland-client.h>
#include "zkde-screencast-unstable-v1-client-protocol.h"

#include <pipewire/pipewire.h>
#include <spa/param/video/format-utils.h>
#include <spa/param/buffers.h>
#include <spa/buffer/meta.h>
#include <spa/debug/types.h>
#include <spa/param/video/type-info.h>

#include <libavcodec/avcodec.h>
#include <libavutil/opt.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>

#define MAX_DAMAGE 16
// A requested keyframe that no new frame carried within this time is encoded from the held frame.
#define KEY_REFRESH_MS 40
// When a window stops changing, its last frame is encoded again a few times: the low-latency rate
// control gives each frame a small budget, so the last picture (or a keyframe) can be soft, and
// without new frames nothing would ever sharpen it. Static content makes these P-frames tiny.
#define REFINE_FRAMES 2
#define REFINE_MS 100

struct options {
    const char *window;
    const char *codec;
    int bitrate_kbps;
    int fps;
    bool probe;
    bool cursor;
    // Fall back to software H.264 (libx264) when NVENC cannot open, e.g. when other
    // programs hold most of the GPU memory or the driver's session limit is reached.
    bool fallback;
    // Smallest picture the client can decode: smaller windows (a 60 px panel) are padded with
    // black to this size; the "content" event tells the receiver which part is the window.
    int min_w, min_h;
    // Capture with alpha and trim fully transparent borders (floating panels, rounded popups): their
    // transparent margin would otherwise arrive black. The "content" event gives the offset.
    bool alpha;
    // Largest picture the client decodes (0 = no limit): bigger windows are scaled down to fit,
    // keeping their aspect ratio. E.g. a tablet whose decoder stops at 1920x1088.
    int max_w, max_h;
    long max_pixels;
    // The client decoder's size alignment (some take only multiples of 16): pictures are padded to it.
    int align;
};

static struct options opt = {
    .codec = "h264",
    .bitrate_kbps = 8000,
    .fps = 60,
    .fallback = true,
};

static pthread_mutex_t out_lock = PTHREAD_MUTEX_INITIALIZER;
static atomic_bool want_keyframe = true;
// Frames encoded from new captures (written by the PipeWire thread, watched by the main loop).
static atomic_ulong captured_frames;
static atomic_int new_bitrate = 0;
// Margins (px) cropped from the captured frame, e.g. the server-side decoration.
static atomic_int crop_top, crop_left, crop_right, crop_bottom;

static void set_crop(int t, int l, int r, int b)
{
    if (t < 0 || l < 0 || r < 0 || b < 0)
        return;
    atomic_store(&crop_top, t);
    atomic_store(&crop_left, l);
    atomic_store(&crop_right, r);
    atomic_store(&crop_bottom, b);
}
static volatile sig_atomic_t quit = 0;

// ---------------------------------------------------------------- output

static uint64_t now_us(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000u + ts.tv_nsec / 1000;
}

static bool write_all(const void *buf, size_t len)
{
    const uint8_t *p = buf;
    while (len) {
        ssize_t n = write(STDOUT_FILENO, p, len);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            quit = 1;
            return false;
        }
        p += n;
        len -= (size_t)n;
    }
    return true;
}

static void put_u16(uint8_t *p, uint16_t v) { p[0] = v >> 8; p[1] = v; }
static void put_u32(uint8_t *p, uint32_t v) { p[0] = v >> 24; p[1] = v >> 16; p[2] = v >> 8; p[3] = v; }
static void put_u64(uint8_t *p, uint64_t v) { put_u32(p, v >> 32); put_u32(p + 4, (uint32_t)v); }

// Emit a JSON event. In probe mode it is a plain line, otherwise a 'J' record.
static void emit_json(const char *fmt, ...)
{
    char body[4096];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);
    if (n < 0)
        return;
    if ((size_t)n >= sizeof(body))
        n = sizeof(body) - 1;

    pthread_mutex_lock(&out_lock);
    if (opt.probe) {
        body[n] = '\n';
        write_all(body, (size_t)n + 1);
    } else {
        uint8_t hdr[5] = {'J'};
        put_u32(hdr + 1, (uint32_t)n);
        write_all(hdr, sizeof(hdr));
        write_all(body, (size_t)n);
    }
    pthread_mutex_unlock(&out_lock);
}

static void emit_video(uint64_t pts, bool key, int w, int h, const uint8_t *data, size_t len)
{
    uint8_t hdr[5 + 13];
    hdr[0] = 'V';
    put_u32(hdr + 1, (uint32_t)(13 + len));
    put_u64(hdr + 5, pts);
    hdr[13] = key ? 1 : 0;
    put_u16(hdr + 14, (uint16_t)w);
    put_u16(hdr + 16, (uint16_t)h);
    pthread_mutex_lock(&out_lock);
    write_all(hdr, sizeof(hdr));
    write_all(data, len);
    pthread_mutex_unlock(&out_lock);
}

static void json_escape(const char *in, char *out, size_t cap)
{
    size_t o = 0;
    for (; *in && o + 7 < cap; in++) {
        unsigned char c = (unsigned char)*in;
        if (c == '"' || c == '\\') {
            out[o++] = '\\';
            out[o++] = (char)c;
        } else if (c < 0x20) {
            o += (size_t)snprintf(out + o, cap - o, "\\u%04x", c);
        } else {
            out[o++] = (char)c;
        }
    }
    out[o] = 0;
}

// ---------------------------------------------------------------- encoder

struct encoder {
    AVCodecContext *ctx;
    AVFrame *frame;
    AVPacket *pkt;
    int width, height;       // encoded size (even)
    enum AVPixelFormat pix;  // captured pixel format
    // Software fallback only: RGB -> YUV 4:2:0 conversion into a frame of our own.
    struct SwsContext *sws;
    AVFrame *yuv;
    // After a failed open, do not try again before this time (µs) instead of on every frame.
    uint64_t retry_at;
};

static enum AVPixelFormat spa_to_av(uint32_t spa)
{
    switch (spa) {
    case SPA_VIDEO_FORMAT_BGRx: return AV_PIX_FMT_BGR0;
    case SPA_VIDEO_FORMAT_BGRA: return AV_PIX_FMT_BGRA;
    case SPA_VIDEO_FORMAT_RGBx: return AV_PIX_FMT_RGB0;
    case SPA_VIDEO_FORMAT_RGBA: return AV_PIX_FMT_RGBA;
    default: return AV_PIX_FMT_NONE;
    }
}

static const char *codec_name(void)
{
    if (!strcmp(opt.codec, "hevc") || !strcmp(opt.codec, "h265"))
        return "hevc_nvenc";
    if (!strcmp(opt.codec, "av1"))
        return "av1_nvenc";
    return "h264_nvenc";
}

// Codec name of the NVENC stream as the host knows it.
static const char *stream_codec(void)
{
    const char *n = codec_name();
    return !strcmp(n, "hevc_nvenc") ? "hevc" : !strcmp(n, "av1_nvenc") ? "av1" : "h264";
}

static void encoder_close(struct encoder *e)
{
    avcodec_free_context(&e->ctx);
    av_frame_free(&e->frame);
    av_frame_free(&e->yuv);
    sws_freeContext(e->sws);
    e->sws = NULL;
    av_packet_free(&e->pkt);
    e->width = e->height = 0;
}

static AVCodecContext *encoder_context(const AVCodec *codec, int w, int h, enum AVPixelFormat pix, int64_t bitrate)
{
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx)
        return NULL;
    ctx->width = w;
    ctx->height = h;
    ctx->pix_fmt = pix;
    ctx->time_base = (AVRational){1, 1000000};
    ctx->framerate = (AVRational){opt.fps, 1};
    ctx->bit_rate = bitrate;
    ctx->rc_max_rate = bitrate;
    // One frame worth of VBV keeps latency low.
    ctx->rc_buffer_size = (int)(bitrate / (opt.fps > 0 ? opt.fps : 60)) * 2;
    ctx->gop_size = INT32_MAX / 2;   // keyframes only on demand
    ctx->max_b_frames = 0;
    ctx->color_range = AVCOL_RANGE_MPEG;
    ctx->colorspace = AVCOL_SPC_BT709;
    ctx->color_primaries = AVCOL_PRI_BT709;
    ctx->color_trc = AVCOL_TRC_BT709;
    return ctx;
}

static bool open_nvenc(struct encoder *e, int w, int h, enum AVPixelFormat pix, char *err, size_t errlen)
{
    const AVCodec *codec = avcodec_find_encoder_by_name(codec_name());
    if (!codec) {
        snprintf(err, errlen, "%s not available", codec_name());
        return false;
    }
    e->ctx = encoder_context(codec, w, h, pix, (int64_t)opt.bitrate_kbps * 1000);
    if (!e->ctx) {
        snprintf(err, errlen, "out of memory");
        return false;
    }
    av_opt_set(e->ctx->priv_data, "preset", "p1", 0);
    av_opt_set(e->ctx->priv_data, "tune", "ull", 0);
    av_opt_set(e->ctx->priv_data, "rc", "cbr", 0);
    av_opt_set_int(e->ctx->priv_data, "zerolatency", 1, 0);
    av_opt_set_int(e->ctx->priv_data, "delay", 0, 0);
    av_opt_set_int(e->ctx->priv_data, "forced-idr", 1, 0);
    if (!strcmp(codec->name, "h264_nvenc"))
        av_opt_set(e->ctx->priv_data, "profile", "high", 0);
    int r = avcodec_open2(e->ctx, codec, NULL);
    if (r < 0) {
        char msg[128];
        av_strerror(r, msg, sizeof(msg));
        snprintf(err, errlen, "%s: %s", codec_name(), msg);
        return false;
    }
    return true;
}

static bool open_x264(struct encoder *e, int w, int h, enum AVPixelFormat pix, char *err, size_t errlen)
{
    const AVCodec *codec = avcodec_find_encoder_by_name("libx264");
    if (!codec) {
        snprintf(err, errlen, "libx264 not available");
        return false;
    }
    // H.264 needs more bits than HEVC/AV1 for the same picture.
    int64_t bitrate = (int64_t)opt.bitrate_kbps * 1000;
    if (strcmp(stream_codec(), "h264"))
        bitrate = bitrate * 3 / 2;
    e->ctx = encoder_context(codec, w, h, AV_PIX_FMT_YUV420P, bitrate);
    if (!e->ctx) {
        snprintf(err, errlen, "out of memory");
        return false;
    }
    e->ctx->thread_count = 4;   // sliced threads with zerolatency: no added delay
    av_opt_set(e->ctx->priv_data, "preset", "superfast", 0);
    av_opt_set(e->ctx->priv_data, "tune", "zerolatency", 0);
    av_opt_set_int(e->ctx->priv_data, "forced-idr", 1, 0);
    int r = avcodec_open2(e->ctx, codec, NULL);
    if (r < 0) {
        char msg[128];
        av_strerror(r, msg, sizeof(msg));
        snprintf(err, errlen, "libx264: %s", msg);
        return false;
    }
    if (pix == AV_PIX_FMT_YUV420P)
        return true;   // already converted (downscaled pictures)
    e->sws = sws_getContext(w, h, pix, w, h, AV_PIX_FMT_YUV420P, SWS_BILINEAR, NULL, NULL, NULL);
    e->yuv = av_frame_alloc();
    if (!e->sws || !e->yuv) {
        snprintf(err, errlen, "swscale setup failed");
        return false;
    }
    // Full-range RGB in, BT.709 limited-range YUV out (what the stream is tagged as).
    sws_setColorspaceDetails(e->sws, sws_getCoefficients(SWS_CS_DEFAULT), 1,
                             sws_getCoefficients(SWS_CS_ITU709), 0, 0, 1 << 16, 1 << 16);
    e->yuv->format = AV_PIX_FMT_YUV420P;
    e->yuv->width = w;
    e->yuv->height = h;
    if (av_frame_get_buffer(e->yuv, 0) < 0) {
        snprintf(err, errlen, "frame allocation failed");
        return false;
    }
    return true;
}

static bool encoder_open(struct encoder *e, int w, int h, enum AVPixelFormat pix)
{
    encoder_close(e);
    uint64_t now = now_us();
    if (now < e->retry_at)
        return false;

    char err[256] = "", esc[512];
    if (!open_nvenc(e, w, h, pix, err, sizeof(err))) {
        encoder_close(e);
        char why[256];
        snprintf(why, sizeof(why), "%s", err);
        if (!opt.fallback || !open_x264(e, w, h, pix, err, sizeof(err))) {
            encoder_close(e);
            if (opt.fallback) {
                size_t n = strlen(why);
                snprintf(why + n, sizeof(why) - n, "; %s", err);
            }
            json_escape(why, esc, sizeof(esc));
            emit_json("{\"event\":\"error\",\"error\":\"cannot open encoder: %s\"}", esc);
            e->retry_at = now + 2000000;
            return false;
        }
        json_escape(why, esc, sizeof(esc));
        emit_json("{\"event\":\"encoder\",\"name\":\"libx264\",\"codec\":\"h264\",\"fallback\":true,\"reason\":\"%s\"}", esc);
    } else {
        emit_json("{\"event\":\"encoder\",\"name\":\"%s\",\"codec\":\"%s\",\"fallback\":false}", codec_name(), stream_codec());
    }
    e->retry_at = 0;
    e->frame = av_frame_alloc();
    e->pkt = av_packet_alloc();
    e->width = w;
    e->height = h;
    e->pix = pix;
    atomic_store(&want_keyframe, true);
    return true;
}

// ---------------------------------------------------------------- pipewire

struct capture {
    struct pw_thread_loop *loop;
    struct pw_context *context;
    struct pw_core *core;
    struct pw_stream *stream;
    struct spa_hook stream_listener;
    struct spa_video_info_raw info;
    bool have_format;
    struct encoder enc;

    // The last captured buffer is kept (not requeued) until the next one arrives, so that a
    // keyframe can be produced on request even when the window does not repaint: KWin only
    // sends frames on damage, and a client that just (re)started its decoder needs a keyframe.
    struct pw_buffer *held;
    const uint8_t *held_pixels;  // first pixel after PipeWire's own crop
    int held_w, held_h, held_stride;

    // Padding for windows smaller than the client's minimum picture size.
    uint8_t *pad;
    size_t pad_size;
    int content_w, content_h, coded_w, coded_h, content_x, content_y, stream_w, stream_h;

    // Downscaling for windows larger than the client decodes (--max-size / --max-pixels), into a
    // padded YUV 4:2:0 picture.
    struct SwsContext *scaler;
    int scaler_sw, scaler_sh, scaler_dw, scaler_dh;
    enum AVPixelFormat scaler_pix;
    AVFrame *sframe;

    uint64_t frames, bytes, empty, stat_start;
    double encode_ms;
};

static struct capture cap;

static void on_param_changed(void *data, uint32_t id, const struct spa_pod *param)
{
    struct capture *c = data;
    if (!param || id != SPA_PARAM_Format)
        return;

    struct spa_video_info vi = {0};
    if (spa_format_parse(param, &vi.media_type, &vi.media_subtype) < 0 ||
        vi.media_type != SPA_MEDIA_TYPE_video || vi.media_subtype != SPA_MEDIA_SUBTYPE_raw)
        return;
    if (spa_format_video_raw_parse(param, &vi.info.raw) < 0)
        return;

    c->info = vi.info.raw;
    c->have_format = true;
    const char *fname = spa_debug_type_find_short_name(spa_type_video_format, c->info.format);
    emit_json("{\"event\":\"format\",\"width\":%u,\"height\":%u,\"format\":\"%s\",\"modifier\":%llu,"
              "\"max_framerate\":\"%u/%u\"}",
              c->info.size.width, c->info.size.height, fname ? fname : "?",
              (unsigned long long)c->info.modifier,
              c->info.max_framerate.num, c->info.max_framerate.denom);

    uint8_t buffer[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buffer, sizeof(buffer));
    const struct spa_pod *params[4];
    int n = 0;
    params[n++] = spa_pod_builder_add_object(&b,
        SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(4, 2, 16),
        SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemFd) | (1 << SPA_DATA_MemPtr)));
    params[n++] = spa_pod_builder_add_object(&b,
        SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Header),
        SPA_PARAM_META_size, SPA_POD_Int(sizeof(struct spa_meta_header)));
    params[n++] = spa_pod_builder_add_object(&b,
        SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_VideoDamage),
        SPA_PARAM_META_size, SPA_POD_CHOICE_RANGE_Int(sizeof(struct spa_meta_region) * MAX_DAMAGE,
                                                       sizeof(struct spa_meta_region) * 1,
                                                       sizeof(struct spa_meta_region) * MAX_DAMAGE));
    params[n++] = spa_pod_builder_add_object(&b,
        SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_VideoCrop),
        SPA_PARAM_META_size, SPA_POD_Int(sizeof(struct spa_meta_region)));
    pw_stream_update_params(c->stream, params, (uint32_t)n);
}

static void on_state_changed(void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error)
{
    (void)data;
    (void)old;
    char esc[512];
    json_escape(error ? error : "", esc, sizeof(esc));
    emit_json("{\"event\":\"pw_state\",\"state\":\"%s\",\"error\":\"%s\"}", pw_stream_state_as_string(state), esc);
    if (state == PW_STREAM_STATE_ERROR || state == PW_STREAM_STATE_UNCONNECTED)
        quit = 1;
}

static void maybe_stats(struct capture *c)
{
    uint64_t t = now_us();
    if (!c->stat_start)
        c->stat_start = t;
    if (t - c->stat_start < 2000000)
        return;
    double secs = (double)(t - c->stat_start) / 1e6;
    emit_json("{\"event\":\"stats\",\"fps\":%.1f,\"kbps\":%.0f,\"encode_ms\":%.2f,\"empty\":%llu}",
              (double)c->frames / secs, (double)c->bytes * 8 / 1000 / secs,
              c->frames ? c->encode_ms / (double)c->frames : 0.0, (unsigned long long)c->empty);
    c->frames = c->bytes = c->empty = 0;
    c->encode_ms = 0;
    c->stat_start = t;
}

// The size a w x h picture is scaled down to so that the client can decode it, or false if it fits.
static bool fit_size(int w, int h, int *dw, int *dh)
{
    double k = 1.0;
    if (opt.max_w > 0 && w > opt.max_w)
        k = fmin(k, (double)opt.max_w / w);
    if (opt.max_h > 0 && h > opt.max_h)
        k = fmin(k, (double)opt.max_h / h);
    if (opt.max_pixels > 0 && (double)w * h > (double)opt.max_pixels)
        k = fmin(k, sqrt((double)opt.max_pixels / ((double)w * h)));
    if (k >= 1.0)
        return false;
    *dw = (int)(w * k) & ~1;
    *dh = (int)(h * k) & ~1;
    if (*dw < 16)
        *dw = 16;
    if (*dh < 16)
        *dh = 16;
    return true;
}

// Scale the w x h picture down to dw x dh and convert it to BT.709 limited-range YUV 4:2:0, into the
// top-left of c->sframe (pw x ph, the rest black). Threaded: a single thread needs ~11 ms for a 1440p
// window, four need ~3-4 ms.
static bool scale_down(struct capture *c, enum AVPixelFormat pix, const uint8_t *pixels, int w, int h,
                       int stride, int dw, int dh, int pw, int ph)
{
    if (!c->scaler || c->scaler_sw != w || c->scaler_sh != h || c->scaler_dw != dw || c->scaler_dh != dh ||
        c->scaler_pix != pix) {
        sws_freeContext(c->scaler);
        c->scaler = sws_alloc_context();
        if (!c->scaler)
            return false;
        av_opt_set_int(c->scaler, "srcw", w, 0);
        av_opt_set_int(c->scaler, "srch", h, 0);
        av_opt_set_int(c->scaler, "src_format", pix, 0);
        av_opt_set_int(c->scaler, "dstw", dw, 0);
        av_opt_set_int(c->scaler, "dsth", dh, 0);
        av_opt_set_int(c->scaler, "dst_format", AV_PIX_FMT_YUV420P, 0);
        // Bicubic keeps downscaled text sharper than bilinear.
        av_opt_set_int(c->scaler, "sws_flags", SWS_BICUBIC, 0);
        av_opt_set_int(c->scaler, "threads", 4, 0);
        if (sws_init_context(c->scaler, NULL, NULL) < 0) {
            sws_freeContext(c->scaler);
            c->scaler = NULL;
            return false;
        }
        // Full-range RGB in, BT.709 limited-range YUV out (what the stream is tagged as).
        sws_setColorspaceDetails(c->scaler, sws_getCoefficients(SWS_CS_DEFAULT), 1,
                                 sws_getCoefficients(SWS_CS_ITU709), 0, 0, 1 << 16, 1 << 16);
        c->scaler_sw = w;
        c->scaler_sh = h;
        c->scaler_dw = dw;
        c->scaler_dh = dh;
        c->scaler_pix = pix;
    }
    if (!c->sframe || c->sframe->width != pw || c->sframe->height != ph) {
        av_frame_free(&c->sframe);
        c->sframe = av_frame_alloc();
        if (!c->sframe)
            return false;
        c->sframe->format = AV_PIX_FMT_YUV420P;
        c->sframe->width = pw;
        c->sframe->height = ph;
        if (av_frame_get_buffer(c->sframe, 0) < 0) {
            av_frame_free(&c->sframe);
            return false;
        }
        // Black padding (limited range).
        for (int y = 0; y < ph; y++)
            memset(c->sframe->data[0] + (size_t)y * c->sframe->linesize[0], 16, (size_t)pw);
        for (int p = 1; p < 3; p++)
            for (int y = 0; y < (ph + 1) / 2; y++)
                memset(c->sframe->data[p] + (size_t)y * c->sframe->linesize[p], 128, (size_t)(pw + 1) / 2);
    }
    // The encoder may still reference the previous picture; this copies it first if so.
    if (av_frame_make_writable(c->sframe) < 0)
        return false;
    AVFrame *src = av_frame_alloc(), *dst = av_frame_alloc();
    bool ok = src && dst;
    if (ok) {
        src->format = pix;
        src->width = w;
        src->height = h;
        src->data[0] = (uint8_t *)pixels;
        src->linesize[0] = stride;
        src->color_range = AVCOL_RANGE_JPEG;
        src->colorspace = AVCOL_SPC_RGB;
        // A view of the top-left dw x dh of the padded picture.
        dst->format = AV_PIX_FMT_YUV420P;
        dst->width = dw;
        dst->height = dh;
        dst->color_range = AVCOL_RANGE_MPEG;
        dst->colorspace = AVCOL_SPC_BT709;
        for (int p = 0; p < 3; p++) {
            dst->data[p] = c->sframe->data[p];
            dst->linesize[p] = c->sframe->linesize[p];
        }
        dst->buf[0] = av_buffer_ref(c->sframe->buf[0]);
        ok = dst->buf[0] && sws_scale_frame(c->scaler, dst, src) >= 0;
    }
    av_frame_free(&src);
    av_frame_free(&dst);
    return ok;
}

// Crop, encode and emit one frame (PipeWire loop thread, or another thread holding the loop lock).
static void encode_frame(struct capture *c, const uint8_t *pixels, int w, int hgt, int stride)
{
    {
        int ct = atomic_load(&crop_top), cl = atomic_load(&crop_left);
        int cr = atomic_load(&crop_right), cb = atomic_load(&crop_bottom);
        if (ct + cb < hgt - 16 && cl + cr < w - 16) {
            pixels += (size_t)ct * stride + (size_t)cl * 4;
            w -= cl + cr;
            hgt -= ct + cb;
        }
    }

    enum AVPixelFormat pix = spa_to_av(c->info.format);

    // Trim fully transparent borders (alpha below 1/8) to the visible part of the window.
    int off_x = 0, off_y = 0;
    if (opt.alpha && (pix == AV_PIX_FMT_BGRA || pix == AV_PIX_FMT_RGBA) && w > 0 && hgt > 0) {
        const int min_a = 32;
        int top = 0, bottom = hgt - 1, left = 0, right = w - 1;
        #define A(xx, yy) (pixels[(size_t)(yy) * (size_t)stride + (size_t)(xx) * 4 + 3])
        for (; top <= bottom; top++) {
            int x = 0;
            while (x < w && A(x, top) < min_a) x++;
            if (x < w) break;
        }
        if (top > bottom) {
            c->empty++;  // nothing visible (e.g. a popup fading in)
            return;
        }
        for (; bottom > top; bottom--) {
            int x = 0;
            while (x < w && A(x, bottom) < min_a) x++;
            if (x < w) break;
        }
        for (; left < right; left++) {
            int y = top;
            while (y <= bottom && A(left, y) < min_a) y++;
            if (y <= bottom) break;
        }
        for (; right > left; right--) {
            int y = top;
            while (y <= bottom && A(right, y) < min_a) y++;
            if (y <= bottom) break;
        }
        #undef A
        left &= ~1;
        top &= ~1;
        off_x = left;
        off_y = top;
        pixels += (size_t)top * (size_t)stride + (size_t)left * 4;
        w = right - left + 1;
        hgt = bottom - top + 1;
    }
    // The window's part in window pixels (before any downscaling).
    int win_w = w & ~1, win_h = hgt & ~1;
    int br = atomic_exchange(&new_bitrate, 0);
    if (br > 0)
        opt.bitrate_kbps = br;
    if (pix == AV_PIX_FMT_NONE || win_w < 2 || win_h < 2) {
        c->empty++;
        return;
    }
    // Larger than the client decodes: scaled down (aspect kept) further below.
    int dw, dh;
    bool scaled = fit_size(win_w, win_h, &dw, &dh);
    int ew = scaled ? dw : win_w, eh = scaled ? dh : win_h;

    // Pad small windows (black, window at the top-left) up to what the client can decode, and to
    // the decoder's size alignment.
    int pw = ew, ph = eh;
    if (pw < opt.min_w) pw = (opt.min_w + 1) & ~1;
    if (ph < opt.min_h) ph = (opt.min_h + 1) & ~1;
    if (pw < 16) pw = 16;
    if (ph < 16) ph = 16;
    if (opt.align > 2) {
        pw = (pw + opt.align - 1) / opt.align * opt.align;
        ph = (ph + opt.align - 1) / opt.align * opt.align;
    }
    if (win_w != c->content_w || win_h != c->content_h || ew != c->stream_w || eh != c->stream_h ||
        pw != c->coded_w || ph != c->coded_h || off_x != c->content_x || off_y != c->content_y) {
        c->content_w = win_w;
        c->content_h = win_h;
        c->stream_w = ew;
        c->stream_h = eh;
        c->coded_w = pw;
        c->coded_h = ph;
        c->content_x = off_x;
        c->content_y = off_y;
        // x/y/width/height: the part of the window that is sent, in window pixels; stream_*: that
        // part in the picture (smaller when scaled down); coded_*: the whole picture (with padding).
        emit_json("{\"event\":\"content\",\"x\":%d,\"y\":%d,\"width\":%d,\"height\":%d,"
                  "\"stream_width\":%d,\"stream_height\":%d,\"coded_width\":%d,\"coded_height\":%d}",
                  off_x, off_y, win_w, win_h, ew, eh, pw, ph);
        if (c->pad)
            memset(c->pad, 0, c->pad_size);
    }
    enum AVPixelFormat enc_pix = pix;
    if (scaled) {
        // Scale and convert to YUV in one threaded pass, straight into the padded picture.
        if (!scale_down(c, pix, pixels, win_w, win_h, stride, ew, eh, pw, ph)) {
            c->empty++;
            return;
        }
        enc_pix = AV_PIX_FMT_YUV420P;
        ew = pw;
        eh = ph;
    } else if (pw != ew || ph != eh) {
        size_t need = (size_t)pw * (size_t)ph * 4;
        if (c->pad_size < need) {
            free(c->pad);
            c->pad = calloc(1, need);
            c->pad_size = c->pad ? need : 0;
            if (!c->pad)
                return;
        }
        for (int y = 0; y < eh; y++)
            memcpy(c->pad + (size_t)y * (size_t)pw * 4, pixels + (size_t)y * (size_t)stride, (size_t)ew * 4);
        pixels = c->pad;
        stride = pw * 4;
        ew = pw;
        eh = ph;
    }
    if (!c->enc.ctx || c->enc.width != ew || c->enc.height != eh || c->enc.pix != enc_pix || br > 0) {
        if (!encoder_open(&c->enc, ew, eh, enc_pix))
            return;
    }

    uint64_t t0 = now_us();
    AVFrame *f;
    if (scaled) {
        f = c->sframe;
    } else if (c->enc.sws) {
        // Software encoder: convert into our own frame (the encoder may still reference the last one).
        f = c->enc.yuv;
        if (av_frame_make_writable(f) < 0)
            return;
        const uint8_t *src[4] = {pixels, NULL, NULL, NULL};
        const int src_stride[4] = {stride, 0, 0, 0};
        sws_scale(c->enc.sws, src, src_stride, 0, eh, f->data, f->linesize);
    } else {
        f = c->enc.frame;
        f->format = pix;
        f->width = ew;
        f->height = eh;
        f->data[0] = (uint8_t *)pixels;
        f->linesize[0] = stride;
    }
    f->pts = (int64_t)t0;
    if (atomic_exchange(&want_keyframe, false)) {
        f->pict_type = AV_PICTURE_TYPE_I;
        f->flags |= AV_FRAME_FLAG_KEY;
    } else {
        f->pict_type = AV_PICTURE_TYPE_NONE;
        f->flags &= ~AV_FRAME_FLAG_KEY;
    }
    // The frame is not refcounted, so libavcodec copies the pixels before
    // returning; the PipeWire buffer can be requeued right after.
    int r = avcodec_send_frame(c->enc.ctx, f);
    if (!scaled && !c->enc.sws)
        f->data[0] = NULL;
    if (r == 0) {
        AVPacket *pkt = c->enc.pkt;
        while (avcodec_receive_packet(c->enc.ctx, pkt) == 0) {
            c->bytes += (uint64_t)pkt->size;
            emit_video((uint64_t)pkt->pts, (pkt->flags & AV_PKT_FLAG_KEY) != 0, ew, eh, pkt->data, (size_t)pkt->size);
            av_packet_unref(pkt);
        }
    }
    c->encode_ms += (double)(now_us() - t0) / 1000.0;
    c->frames++;
    maybe_stats(c);
}

static void on_process(void *data)
{
    struct capture *c = data;
    struct pw_buffer *b = pw_stream_dequeue_buffer(c->stream);
    if (!b)
        return;
    struct spa_buffer *buf = b->buffer;
    struct spa_data *d = &buf->datas[0];

    struct spa_meta_header *h = spa_buffer_find_meta_data(buf, SPA_META_Header, sizeof(*h));
    bool corrupted = h && (h->flags & SPA_META_HEADER_FLAG_CORRUPTED);
    if (!d->data || !d->chunk || d->chunk->size == 0 || corrupted || !c->have_format) {
        c->empty++;
        goto done;
    }

    int w = (int)c->info.size.width, hgt = (int)c->info.size.height;
    int stride = d->chunk->stride ? d->chunk->stride : w * 4;
    const uint8_t *pixels = (const uint8_t *)d->data + d->chunk->offset;

    struct spa_meta_region *crop = spa_buffer_find_meta_data(buf, SPA_META_VideoCrop, sizeof(*crop));
    if (crop && spa_meta_region_is_valid(crop)) {
        pixels += (size_t)crop->region.position.y * stride + (size_t)crop->region.position.x * 4;
        w = (int)crop->region.size.width;
        hgt = (int)crop->region.size.height;
    }

    if (!opt.probe) {
        encode_frame(c, pixels, w, hgt, stride);
        atomic_fetch_add(&captured_frames, 1);
        // Keep this buffer as the latest frame; hand the previous one back to KWin.
        if (c->held)
            pw_stream_queue_buffer(c->stream, c->held);
        c->held = b;
        c->held_pixels = pixels;
        c->held_w = w;
        c->held_h = hgt;
        c->held_stride = stride;
        return;
    }

    {
        int ct = atomic_load(&crop_top), cl = atomic_load(&crop_left);
        int cr = atomic_load(&crop_right), cb = atomic_load(&crop_bottom);
        if (ct + cb < hgt - 16 && cl + cr < w - 16) {
            pixels += (size_t)ct * stride + (size_t)cl * 4;
            w -= cl + cr;
            hgt -= ct + cb;
        }
    }

    {
        char dmg[1024] = "";
        size_t o = 0;
        struct spa_meta *m = spa_buffer_find_meta(buf, SPA_META_VideoDamage);
        int count = 0;
        if (m) {
            struct spa_meta_region *r;
            spa_meta_for_each(r, m) {
                if (!spa_meta_region_is_valid(r))
                    break;
                if (o < sizeof(dmg) - 64)
                    o += (size_t)snprintf(dmg + o, sizeof(dmg) - o, "%s[%d,%d,%u,%u]", count ? "," : "",
                                          r->region.position.x, r->region.position.y,
                                          r->region.size.width, r->region.size.height);
                count++;
            }
        }
        emit_json("{\"event\":\"frame\",\"t\":%llu,\"w\":%d,\"h\":%d,\"stride\":%d,\"damage_meta\":%s,"
                  "\"damage_count\":%d,\"damage\":[%s]}",
                  (unsigned long long)now_us(), w, hgt, stride, m ? "true" : "false", count, dmg);
        c->frames++;
    }

done:
    pw_stream_queue_buffer(c->stream, b);
    if (opt.probe)
        maybe_stats(c);
}

static void on_remove_buffer(void *data, struct pw_buffer *b)
{
    struct capture *c = data;
    if (c->held == b)
        c->held = NULL;
}

static const struct pw_stream_events stream_events = {
    PW_VERSION_STREAM_EVENTS,
    .param_changed = on_param_changed,
    .state_changed = on_state_changed,
    .remove_buffer = on_remove_buffer,
    .process = on_process,
};

// Encode the held (latest) frame again: as a keyframe if one is pending (a static window got a
// keyframe request), otherwise as a refinement P-frame.
static void reencode_held(void)
{
    if (!cap.loop || opt.probe)
        return;
    pw_thread_loop_lock(cap.loop);
    if (cap.held)
        encode_frame(&cap, cap.held_pixels, cap.held_w, cap.held_h, cap.held_stride);
    pw_thread_loop_unlock(cap.loop);
}

static bool capture_start(uint32_t node, uint64_t serial, bool have_serial)
{
    cap.loop = pw_thread_loop_new("wincast-pw", NULL);
    cap.context = pw_context_new(pw_thread_loop_get_loop(cap.loop), NULL, 0);
    if (pw_thread_loop_start(cap.loop) < 0)
        return false;
    pw_thread_loop_lock(cap.loop);
    cap.core = pw_context_connect(cap.context, NULL, 0);
    if (!cap.core) {
        pw_thread_loop_unlock(cap.loop);
        emit_json("{\"event\":\"error\",\"error\":\"cannot connect to pipewire\"}");
        return false;
    }

    char target[32];
    if (have_serial)
        snprintf(target, sizeof(target), "%llu", (unsigned long long)serial);
    else
        snprintf(target, sizeof(target), "%u", node);

    struct pw_properties *props = pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Video",
        PW_KEY_MEDIA_CATEGORY, "Capture",
        PW_KEY_MEDIA_ROLE, "Screen",
        PW_KEY_TARGET_OBJECT, target,
        NULL);
    cap.stream = pw_stream_new(cap.core, "wincast", props);
    pw_stream_add_listener(cap.stream, &cap.stream_listener, &stream_events, &cap);

    uint8_t buffer[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buffer, sizeof(buffer));
    const struct spa_pod *params[1];
    // With --alpha, formats with an alpha channel come first.
    if (opt.alpha) {
        params[0] = spa_pod_builder_add_object(&b,
            SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
            SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
            SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
            SPA_FORMAT_VIDEO_format, SPA_POD_CHOICE_ENUM_Id(5, SPA_VIDEO_FORMAT_BGRA, SPA_VIDEO_FORMAT_BGRA,
                SPA_VIDEO_FORMAT_RGBA, SPA_VIDEO_FORMAT_BGRx, SPA_VIDEO_FORMAT_RGBx),
            SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_RANGE_Rectangle(
                &SPA_RECTANGLE(1280, 720), &SPA_RECTANGLE(1, 1), &SPA_RECTANGLE(8192, 8192)),
            SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&SPA_FRACTION(0, 1)),
            SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(
                &SPA_FRACTION((uint32_t)opt.fps, 1), &SPA_FRACTION(1, 1), &SPA_FRACTION((uint32_t)opt.fps, 1)));
    } else {
        params[0] = spa_pod_builder_add_object(&b,
            SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
            SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
            SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
            SPA_FORMAT_VIDEO_format, SPA_POD_CHOICE_ENUM_Id(5, SPA_VIDEO_FORMAT_BGRx, SPA_VIDEO_FORMAT_BGRx,
                SPA_VIDEO_FORMAT_BGRA, SPA_VIDEO_FORMAT_RGBx, SPA_VIDEO_FORMAT_RGBA),
            SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_RANGE_Rectangle(
                &SPA_RECTANGLE(1280, 720), &SPA_RECTANGLE(1, 1), &SPA_RECTANGLE(8192, 8192)),
            SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&SPA_FRACTION(0, 1)),
            SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(
                &SPA_FRACTION((uint32_t)opt.fps, 1), &SPA_FRACTION(1, 1), &SPA_FRACTION((uint32_t)opt.fps, 1)));
    }

    int r = pw_stream_connect(cap.stream, PW_DIRECTION_INPUT, have_serial ? PW_ID_ANY : node,
                              PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS,
                              params, 1);
    pw_thread_loop_unlock(cap.loop);
    if (r < 0) {
        emit_json("{\"event\":\"error\",\"error\":\"pw_stream_connect failed: %d\"}", r);
        return false;
    }
    return true;
}

static void capture_stop(void)
{
    if (!cap.loop)
        return;
    pw_thread_loop_lock(cap.loop);
    cap.held = NULL;  // freed with the stream
    free(cap.pad);
    cap.pad = NULL;
    cap.pad_size = 0;
    if (cap.stream)
        pw_stream_destroy(cap.stream);
    if (cap.core)
        pw_core_disconnect(cap.core);
    pw_thread_loop_unlock(cap.loop);
    pw_thread_loop_stop(cap.loop);
    encoder_close(&cap.enc);
    pw_context_destroy(cap.context);
    pw_thread_loop_destroy(cap.loop);
}

// ---------------------------------------------------------------- wayland

struct wl_state {
    struct zkde_screencast_unstable_v1 *screencast;
    uint32_t version;
    bool created, failed, closed;
    uint32_t node;
    uint64_t serial;
    bool have_serial;
};

static struct wl_state wls;

static void reg_global(void *data, struct wl_registry *reg, uint32_t name, const char *iface, uint32_t version)
{
    struct wl_state *s = data;
    if (!strcmp(iface, zkde_screencast_unstable_v1_interface.name)) {
        s->version = version < 6 ? version : 6;
        s->screencast = wl_registry_bind(reg, name, &zkde_screencast_unstable_v1_interface, s->version);
    }
}

static void reg_global_remove(void *data, struct wl_registry *reg, uint32_t name)
{
    (void)data;
    (void)reg;
    (void)name;
}

static const struct wl_registry_listener reg_listener = {reg_global, reg_global_remove};

static void st_closed(void *data, struct zkde_screencast_stream_unstable_v1 *st)
{
    (void)st;
    ((struct wl_state *)data)->closed = true;
    emit_json("{\"event\":\"closed\"}");
    quit = 1;
}

static void st_created(void *data, struct zkde_screencast_stream_unstable_v1 *st, uint32_t node)
{
    (void)st;
    struct wl_state *s = data;
    s->node = node;
    s->created = true;
}

static void st_failed(void *data, struct zkde_screencast_stream_unstable_v1 *st, const char *error)
{
    (void)st;
    char esc[512];
    json_escape(error, esc, sizeof(esc));
    ((struct wl_state *)data)->failed = true;
    emit_json("{\"event\":\"failed\",\"error\":\"%s\"}", esc);
    quit = 1;
}

static void st_serial(void *data, struct zkde_screencast_stream_unstable_v1 *st, uint32_t hi, uint32_t lo)
{
    (void)st;
    struct wl_state *s = data;
    s->serial = ((uint64_t)hi << 32) | lo;
    s->have_serial = true;
    s->created = true;
}

static const struct zkde_screencast_stream_unstable_v1_listener stream_listener = {
    .closed = st_closed,
    .created = st_created,
    .failed = st_failed,
    .serial = st_serial,
};

// ---------------------------------------------------------------- main

static void on_signal(int sig)
{
    (void)sig;
    quit = 1;
}

// When the last "key" command arrived (µs), until a frame carried the keyframe.
static uint64_t key_requested_at;

static void handle_command(char *line)
{
    if (!strcmp(line, "key")) {
        atomic_store(&want_keyframe, true);
        key_requested_at = now_us();
    } else if (!strncmp(line, "bitrate ", 8)) {
        int kbps = atoi(line + 8);
        if (kbps > 0)
            atomic_store(&new_bitrate, kbps);
    } else if (!strncmp(line, "crop ", 5)) {
        int t, l, r, b;
        if (sscanf(line + 5, "%d %d %d %d", &t, &l, &r, &b) == 4)
            set_crop(t, l, r, b);
    } else if (!strcmp(line, "quit")) {
        quit = 1;
    }
}

static void usage(const char *argv0)
{
    fprintf(stderr,
            "usage: %s --window <uuid> [--codec h264|hevc|av1] [--bitrate kbps] [--fps n] [--crop t,l,r,b] [--cursor]\n"
            "          [--no-fallback] [--min-size WxH] [--max-size WxH] [--max-pixels n] [--align n]\n"
            "          [--alpha] [--probe]\n"
            "  NVENC is used for the codec; if it cannot open (GPU memory, session limit), the stream\n"
            "  falls back to software H.264 (libx264) unless --no-fallback is given.\n",
            argv0);
}

int main(int argc, char **argv)
{
    static const struct option longopts[] = {
        {"window", required_argument, 0, 'w'},
        {"codec", required_argument, 0, 'c'},
        {"bitrate", required_argument, 0, 'b'},
        {"fps", required_argument, 0, 'f'},
        {"probe", no_argument, 0, 'p'},
        {"cursor", no_argument, 0, 'C'},
        {"crop", required_argument, 0, 'r'},
        {"no-fallback", no_argument, 0, 'N'},
        {"min-size", required_argument, 0, 'm'},
        {"max-size", required_argument, 0, 'M'},
        {"max-pixels", required_argument, 0, 'P'},
        {"align", required_argument, 0, 'A'},
        {"alpha", no_argument, 0, 'a'},
        {"help", no_argument, 0, 'h'},
        {0, 0, 0, 0},
    };
    int ch;
    while ((ch = getopt_long(argc, argv, "w:c:b:f:pCr:Nm:M:P:A:ah", longopts, NULL)) != -1) {
        switch (ch) {
        case 'N': opt.fallback = false; break;
        case 'a': opt.alpha = true; break;
        case 'M':
            if (sscanf(optarg, "%dx%d", &opt.max_w, &opt.max_h) != 2)
                opt.max_w = opt.max_h = 0;
            break;
        case 'P': opt.max_pixels = atol(optarg); break;
        case 'A': opt.align = atoi(optarg); break;
        case 'm':
            if (sscanf(optarg, "%dx%d", &opt.min_w, &opt.min_h) != 2)
                opt.min_w = opt.min_h = 0;
            break;
        case 'w': opt.window = optarg; break;
        case 'c': opt.codec = optarg; break;
        case 'b': opt.bitrate_kbps = atoi(optarg); break;
        case 'f': opt.fps = atoi(optarg); break;
        case 'p': opt.probe = true; break;
        case 'C': opt.cursor = true; break;
        case 'r': {
            int t, l, r, b;
            if (sscanf(optarg, "%d,%d,%d,%d", &t, &l, &r, &b) == 4)
                set_crop(t, l, r, b);
            break;
        }
        default: usage(argv[0]); return 2;
        }
    }
    if (!opt.window) {
        usage(argv[0]);
        return 2;
    }
    if (opt.fps <= 0)
        opt.fps = 60;

    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGPIPE, SIG_IGN);

    pw_init(&argc, &argv);

    struct wl_display *display = wl_display_connect(NULL);
    if (!display) {
        emit_json("{\"event\":\"error\",\"error\":\"cannot connect to wayland\"}");
        return 1;
    }
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &reg_listener, &wls);
    wl_display_roundtrip(display);
    if (!wls.screencast) {
        emit_json("{\"event\":\"error\",\"error\":\"zkde_screencast_unstable_v1 not offered; "
                  "is the .desktop file with X-KDE-Wayland-Interfaces installed?\"}");
        return 1;
    }

    struct zkde_screencast_stream_unstable_v1 *stream =
        zkde_screencast_unstable_v1_stream_window(wls.screencast, opt.window, opt.cursor ? 2 : 1);
    zkde_screencast_stream_unstable_v1_add_listener(stream, &stream_listener, &wls);

    // Wait for created/serial or failure.
    while (!wls.created && !wls.failed && !quit) {
        if (wl_display_dispatch(display) < 0)
            break;
    }
    if (!wls.created) {
        if (!wls.failed)
            emit_json("{\"event\":\"error\",\"error\":\"stream not created\"}");
        return 1;
    }
    // With protocol v6 the serial may follow the deprecated created event; give it a roundtrip.
    if (wls.version >= 6 && !wls.have_serial)
        wl_display_roundtrip(display);

    emit_json("{\"event\":\"ready\",\"protocol_version\":%u,\"node\":%u,\"serial\":%llu,\"codec\":\"%s\"}",
              wls.version, wls.node, (unsigned long long)wls.serial, opt.probe ? "none" : codec_name());

    if (!capture_start(wls.node, wls.serial, wls.have_serial))
        return 1;

    char line[256];
    size_t line_len = 0;
    bool stdin_open = true;
    int wl_fd = wl_display_get_fd(display);
    unsigned long seen_frames = 0;
    int refine_left = 0;
    uint64_t refine_at = 0;
    while (!quit) {
        while (wl_display_prepare_read(display) != 0)
            wl_display_dispatch_pending(display);
        wl_display_flush(display);
        struct pollfd fds[2] = {
            {.fd = wl_fd, .events = POLLIN},
            {.fd = stdin_open ? STDIN_FILENO : -1, .events = POLLIN},
        };
        uint64_t now = now_us();
        int timeout = 250;
        if (key_requested_at)
            timeout = KEY_REFRESH_MS;
        if (refine_left && !opt.probe) {
            int until = refine_at > now ? (int)((refine_at - now) / 1000) + 1 : 0;
            if (until < timeout)
                timeout = until;
        }
        int r = poll(fds, 2, timeout);
        if (r > 0 && (fds[0].revents & POLLIN)) {
            wl_display_read_events(display);
            wl_display_dispatch_pending(display);
        } else {
            wl_display_cancel_read(display);
        }

        now = now_us();
        unsigned long cf = atomic_load(&captured_frames);
        if (cf != seen_frames) {
            seen_frames = cf;
            refine_left = REFINE_FRAMES;
            refine_at = now + REFINE_MS * 1000;
        }
        if (key_requested_at) {
            if (!atomic_load(&want_keyframe)) {
                key_requested_at = 0;  // a new frame carried the keyframe
            } else if (now - key_requested_at >= KEY_REFRESH_MS * 1000) {
                reencode_held();
                key_requested_at = 0;
                refine_left = REFINE_FRAMES;
                refine_at = now + REFINE_MS * 1000;
            }
        } else if (refine_left && now >= refine_at) {
            reencode_held();
            refine_left--;
            refine_at = now + REFINE_MS * 1000;
        }
        if (fds[0].revents & (POLLHUP | POLLERR))
            break;
        if (r > 0 && (fds[1].revents & (POLLIN | POLLHUP))) {
            char c;
            ssize_t n = read(STDIN_FILENO, &c, 1);
            if (n <= 0) {
                // stdin closed: keep running only in probe mode (useful from a shell).
                stdin_open = false;
                if (!opt.probe)
                    quit = 1;
            } else if (c == '\n') {
                line[line_len] = 0;
                handle_command(line);
                line_len = 0;
            } else if (line_len < sizeof(line) - 1) {
                line[line_len++] = c;
            }
        }
    }

    // Teardown has been seen to stall (rarely, while the stream was still connecting); the process
    // is done either way, so do not outlive the stream by more than a few seconds.
    signal(SIGALRM, SIG_DFL);
    alarm(3);
    capture_stop();
    zkde_screencast_stream_unstable_v1_close(stream);
    wl_display_flush(display);
    wl_display_disconnect(display);
    pw_deinit();
    return 0;
}
