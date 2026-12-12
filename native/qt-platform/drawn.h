// Connpositor Qt platform plugin: shared declarations.
//
// Frame format (little-endian; decoded by client-android DrawnScene.kt):
//
//   u8 version (1) | u32 width | u32 height (backing store, device pixels) | f32 devicePixelRatio
//   u8 flags (1 = window has alpha: clear the region first, 2 = region covers the whole window)
//   u32 n, n x rect (i32 x, y, w, h): the repainted region, device pixels
//   ops until OP_END
//
// Coordinates of drawing ops are painter (logical) coordinates; OP_MATRIX maps them to device
// pixels of the backing store. See the Op enum for each op's fields.
#pragma once

#include <QByteArray>
#include <QHash>
#include <QList>
#include <QPointer>
#include <QRegion>
#include <QTransform>
#include <QWindow>

#include <cstring>

static_assert(Q_BYTE_ORDER == Q_LITTLE_ENDIAN, "the frame format is little-endian");

namespace connpositor {

enum Op : quint8 {
    OP_END = 0,
    OP_PAINTER_BEGIN = 1, // u32 n, n x rect(i32): system clip (device px, 0 = none); resets painter state
    OP_MATRIX = 2,        // 9 x f32 (m11 m12 m13 m21 m22 m23 m31 m32 m33)
    OP_CLIP = 3,          // u8 enabled, u32 n, n x (u8 kind 0 rect/1 path/2 region, u8 op, 9 x f32 matrix, shape)
    OP_PEN = 4,           // u8 style, f32 width, u8 cosmetic, u8 cap, u8 join, f32 miter, BRUSH, u32 n, n x f32 dashes, f32 offset
    OP_BRUSH = 5,         // BRUSH
    OP_BRUSH_ORIGIN = 6,  // f32 x, y
    OP_OPACITY = 7,       // f32
    OP_COMPOSITION = 8,   // u8 QPainter::CompositionMode
    OP_HINTS = 9,         // u8: 1 antialiasing, 2 text antialiasing, 4 smooth pixmap transform
    OP_FILL_PATH = 10,    // PATH, filled with the brush
    OP_STROKE_PATH = 11,  // PATH, stroked with the pen
    OP_DRAW_PATH = 12,    // PATH, filled with the brush, then stroked with the pen
    OP_FILL_RECT = 13,    // 4 x f32, filled with the brush
    OP_IMAGE = 14,        // u64 key, 4 x f32 target, 4 x f32 source (image pixels)
    OP_TILED = 15,        // u64 key, 4 x f32 target, 2 x f32 offset, 2 x f32 tile size
    OP_TEXT = 16,         // u32 font, f32 pixel size, u8 synthetic (1 italic, 2 bold), f32 stretch, u32 n, n x u32 glyph, n x (f32 x, f32 y)
    OP_FONT = 17,         // u32 font, STR path, u32 face index, u64 file size, u64 mtime ms, u32 n, n x (u32 tag, f32 value)
    OP_IMAGE_DEF = 18,    // u64 key, u32 w, u32 h, BYTES qCompress'ed RGBA8888 premultiplied
    OP_IMAGE_FREE = 19,   // u64 key
    OP_POINTS = 20,       // u32 n, n x (f32 x, f32 y), drawn with the pen
};
// PATH:  u8 fill rule (0 odd-even, 1 winding), u32 n, n x (u8 type 0 move/1 line/2 curve/3 curve data, f32 x, f32 y)
// BRUSH: u8 style (Qt::BrushStyle), u32 argb, 9 x f32 transform, then for gradients
//        u8 spread, f32 x 4 (linear) / 6 (radial: cx cy r fx fy fr) / 3 (conical: cx cy angle),
//        u32 n, n x (f32 pos, u32 argb); for textures u64 image key.
// STR / BYTES: u32 length + bytes.

struct Encoder {
    QByteArray buf;
    void u8(quint8 v) { buf.append(char(v)); }
    void u32(quint32 v) { buf.append(reinterpret_cast<const char *>(&v), 4); }
    void i32(qint32 v) { u32(quint32(v)); }
    void u64(quint64 v) { buf.append(reinterpret_cast<const char *>(&v), 8); }
    void f32(qreal v) { float f = float(v); buf.append(reinterpret_cast<const char *>(&f), 4); }
    void bytes(const QByteArray &b) { u32(quint32(b.size())); buf.append(b); }
    void rect(const QRect &r) { i32(r.x()); i32(r.y()); i32(r.width()); i32(r.height()); }
    void rectf(const QRectF &r) { f32(r.x()); f32(r.y()); f32(r.width()); f32(r.height()); }
    void matrix(const QTransform &m)
    {
        f32(m.m11()); f32(m.m12()); f32(m.m13());
        f32(m.m21()); f32(m.m22()); f32(m.m23());
        f32(m.m31()); f32(m.m32()); f32(m.m33());
    }
    void region(const QRegion &r)
    {
        u32(quint32(r.rectCount()));
        for (const QRect &rc : r) rect(rc);
    }
};

class RecordingBackingStore;

/** A top-level window with a raster backing store: one that can be drawn on a device. */
struct DrawnWindow {
    quint32 id = 0;
    QPointer<QWindow> window;
    RecordingBackingStore *store = nullptr;
    bool subscribed = false;
    /** A frame was dropped (link too slow): repaint everything once the link has caught up. */
    bool needsFull = false;
    /** Part of the window is drawn on the GPU (QOpenGLWidget, QQuickWidget): not recordable. */
    bool gpu = false;

    // What the device already has, since it subscribed.
    QHash<quint64, qint64> images;
    QList<quint64> imageOrder; // least recently used first
    qint64 imageBytes = 0;
    QHash<QByteArray, quint32> fonts;
    quint32 nextFont = 1;

    void resetResources()
    {
        images.clear();
        imageOrder.clear();
        imageBytes = 0;
        fonts.clear();
        nextFont = 1;
    }
};

/** The connection to connpositor-host: a Unix socket this process listens on. */
class Server;
Server *server();

void serverStart();
void serverStop();
DrawnWindow *registerWindow(QWindow *window, RecordingBackingStore *store);
void unregisterWindow(DrawnWindow *w);
void windowChanged(DrawnWindow *w);
/** Hands a finished frame to the host; false if it was dropped (the link is backed up). */
bool sendFrame(DrawnWindow *w, bool full, const QByteArray &payload);
/** Ask the application to repaint the whole window (or send a snapshot if it cannot). */
void requestFullRepaint(DrawnWindow *w);

} // namespace connpositor
