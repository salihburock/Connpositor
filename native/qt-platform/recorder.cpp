#include "recorder.h"

#include <QBitmap>
#include <QFileInfo>
#include <QDateTime>
#include <QPixmap>
#include <QtGui/private/qfontengine_p.h>
#include <QtGui/private/qpainter_p.h>
#include <QtGui/private/qstatictext_p.h>
#include <QtGui/private/qtextengine_p.h>
#include <QtGui/private/qvectorpath_p.h>
#include <QtWaylandClient/private/qwaylandwindow_p.h>

namespace connpositor {

/** Device budget for images defined on a device, per window (least recently used are freed). */
static constexpr qint64 IMAGE_BUDGET = 48ll * 1024 * 1024;

/** True for the outermost drawing call only (the raster engine calls its own virtuals inside). */
struct RecordingEngine::Top {
    int &depth;
    bool top;
    explicit Top(int &d) : depth(d), top(d == 0) { ++depth; }
    ~Top() { --depth; }
};

RecordingEngine::RecordingEngine(QPaintDevice *device, RecordingBackingStore *store)
    : QRasterPaintEngine(device), m_store(store)
{
}

Encoder *RecordingEngine::out() const
{
    return m_store ? m_store->frame() : nullptr;
}

bool RecordingEngine::begin(QPaintDevice *device)
{
    const bool ok = QRasterPaintEngine::begin(device);
    m_haveMatrix = m_havePen = m_haveBrush = m_haveOrigin = m_haveOpacity = false;
    m_composition = m_hints = -1;
    m_clipGen++;
    m_emittedClipGen = 0;
    if (Encoder *o = out()) {
        o->u8(OP_PAINTER_BEGIN);
        o->region(systemClip());
    }
    return ok;
}

void RecordingEngine::setState(QPainterState *s)
{
    QRasterPaintEngine::setState(s);
    m_clipGen++;
}

void RecordingEngine::clipEnabledChanged()
{
    QRasterPaintEngine::clipEnabledChanged();
    m_clipGen++;
}

void RecordingEngine::clip(const QVectorPath &path, Qt::ClipOperation op)
{
    m_clipGen++;
    QRasterPaintEngine::clip(path, op);
}

void RecordingEngine::clip(const QRect &rect, Qt::ClipOperation op)
{
    m_clipGen++;
    QRasterPaintEngine::clip(rect, op);
}

void RecordingEngine::clip(const QRegion &region, Qt::ClipOperation op)
{
    m_clipGen++;
    QRasterPaintEngine::clip(region, op);
}

// ------------------------------------------------------------ state

static int hintBits(QPainter::RenderHints h)
{
    int bits = 0;
    if (h & QPainter::Antialiasing) bits |= 1;
    if (h & QPainter::TextAntialiasing) bits |= 2;
    if (h & QPainter::SmoothPixmapTransform) bits |= 4;
    return bits;
}

void RecordingEngine::emitClip(Encoder *o)
{
    const QPainterState *s = state();
    o->u8(OP_CLIP);
    o->u8(s->clipEnabled ? 1 : 0);
    if (!s->clipEnabled) {
        o->u32(0);
        return;
    }
    o->u32(quint32(s->clipInfo.size()));
    for (const QPainterClipInfo &c : s->clipInfo) {
        switch (c.clipType) {
        case QPainterClipInfo::RectClip:
            o->u8(0); o->u8(quint8(c.operation)); o->matrix(c.matrix); o->rectf(QRectF(c.rect));
            break;
        case QPainterClipInfo::RectFClip:
            o->u8(0); o->u8(quint8(c.operation)); o->matrix(c.matrix); o->rectf(c.rectf);
            break;
        case QPainterClipInfo::PathClip: {
            o->u8(1); o->u8(quint8(c.operation)); o->matrix(c.matrix);
            const QPainterPath &p = c.path;
            o->u8(p.fillRule() == Qt::WindingFill ? 1 : 0);
            o->u32(quint32(p.elementCount()));
            for (int i = 0; i < p.elementCount(); ++i) {
                const QPainterPath::Element &e = p.elementAt(i);
                o->u8(quint8(e.type)); o->f32(e.x); o->f32(e.y);
            }
            break;
        }
        case QPainterClipInfo::RegionClip:
            o->u8(2); o->u8(quint8(c.operation)); o->matrix(c.matrix); o->region(c.region);
            break;
        }
    }
}

void RecordingEngine::encodeBrush(Encoder *o, const QBrush &brush, const QRectF &bounds)
{
    o->u8(quint8(brush.style()));
    o->u32(brush.color().rgba());
    QTransform t = brush.transform();
    const QGradient *g = brush.gradient();
    if (g && (g->coordinateMode() == QGradient::ObjectBoundingMode || g->coordinateMode() == QGradient::ObjectMode)) {
        // Resolve to painter coordinates with the shape being filled.
        const QTransform box(bounds.width(), 0, 0, bounds.height(), bounds.x(), bounds.y());
        t = g->coordinateMode() == QGradient::ObjectMode ? brush.transform() * box : box * brush.transform();
    }
    o->matrix(t);
    if (g) {
        o->u8(quint8(g->spread()));
        switch (g->type()) {
        case QGradient::LinearGradient: {
            auto *l = static_cast<const QLinearGradient *>(g);
            o->f32(l->start().x()); o->f32(l->start().y()); o->f32(l->finalStop().x()); o->f32(l->finalStop().y());
            break;
        }
        case QGradient::RadialGradient: {
            auto *r = static_cast<const QRadialGradient *>(g);
            o->f32(r->center().x()); o->f32(r->center().y()); o->f32(r->centerRadius());
            o->f32(r->focalPoint().x()); o->f32(r->focalPoint().y()); o->f32(r->focalRadius());
            break;
        }
        case QGradient::ConicalGradient: {
            auto *c = static_cast<const QConicalGradient *>(g);
            o->f32(c->center().x()); o->f32(c->center().y()); o->f32(c->angle());
            break;
        }
        default:
            break;
        }
        const QGradientStops stops = g->stops();
        o->u32(quint32(stops.size()));
        for (const auto &s : stops) {
            o->f32(s.first);
            o->u32(s.second.rgba());
        }
    } else if (brush.style() == Qt::TexturePattern) {
        o->u64(textureKey(brush, nullptr));
    }
}

quint64 RecordingEngine::textureKey(const QBrush &brush, QImage *image)
{
    if (!brush.textureImage().isNull() && brush.texture().isNull()) {
        if (image) *image = brush.textureImage();
        return quint64(brush.textureImage().cacheKey()) & ~(1ull << 63);
    }
    return pixmapKey(brush.texture(), image);
}

void RecordingEngine::defineTexture(Encoder *o, const QBrush &brush)
{
    if (brush.style() != Qt::TexturePattern) return;
    QImage image;
    const quint64 key = textureKey(brush, &image);
    defineImage(o, key, image);
}

void RecordingEngine::emitBrush(Encoder *o, const QBrush &brush, const QRectF &bounds)
{
    const QGradient *g = brush.gradient();
    const bool boundsMatter = g && g->coordinateMode() != QGradient::LogicalMode;
    if (m_haveBrush && m_brush == brush && (!boundsMatter || m_brushBounds == bounds)) return;
    // A texture must be defined before the brush op that uses it.
    defineTexture(o, brush);
    o->u8(OP_BRUSH);
    encodeBrush(o, brush, bounds);
    m_haveBrush = true;
    m_brush = brush;
    m_brushBounds = bounds;
}

void RecordingEngine::emitPen(Encoder *o, const QPen &pen)
{
    if (m_havePen && m_pen == pen) return;
    defineTexture(o, pen.brush());
    Encoder brush;
    encodeBrush(&brush, pen.brush(), QRectF());
    o->u8(OP_PEN);
    o->u8(quint8(pen.style()));
    o->f32(pen.widthF());
    o->u8(pen.isCosmetic() ? 1 : 0);
    o->u8(pen.capStyle() == Qt::SquareCap ? 1 : pen.capStyle() == Qt::RoundCap ? 2 : 0);
    o->u8(pen.joinStyle() == Qt::BevelJoin ? 1 : pen.joinStyle() == Qt::RoundJoin ? 2 : 0);
    o->f32(pen.miterLimit());
    o->buf.append(brush.buf);
    const QList<qreal> dashes = (pen.style() > Qt::SolidLine && pen.style() < Qt::CustomDashLine) || pen.style() == Qt::CustomDashLine
        ? pen.dashPattern() : QList<qreal>();
    o->u32(quint32(dashes.size()));
    for (qreal d : dashes) o->f32(d);
    o->f32(pen.dashOffset());
    m_havePen = true;
    m_pen = pen;
}

void RecordingEngine::sync(Encoder *o, bool pen, bool brush, const QRectF &bounds)
{
    const QPainterState *s = state();
    if (m_emittedClipGen != m_clipGen) {
        emitClip(o);
        m_emittedClipGen = m_clipGen;
    }
    if (!m_haveMatrix || m_matrix != s->matrix) {
        o->u8(OP_MATRIX);
        o->matrix(s->matrix);
        m_matrix = s->matrix;
        m_haveMatrix = true;
    }
    if (!m_haveOpacity || m_opacity != s->opacity) {
        o->u8(OP_OPACITY);
        o->f32(s->opacity);
        m_opacity = s->opacity;
        m_haveOpacity = true;
    }
    if (m_composition != int(s->composition_mode)) {
        o->u8(OP_COMPOSITION);
        o->u8(quint8(s->composition_mode));
        m_composition = int(s->composition_mode);
    }
    const int hints = hintBits(s->renderHints);
    if (m_hints != hints) {
        o->u8(OP_HINTS);
        o->u8(quint8(hints));
        m_hints = hints;
    }
    if (pen) emitPen(o, s->pen);
    if (brush) emitBrush(o, s->brush, bounds);
    if ((pen || brush) && (!m_haveOrigin || m_origin != s->brushOrigin)) {
        o->u8(OP_BRUSH_ORIGIN);
        o->f32(s->brushOrigin.x());
        o->f32(s->brushOrigin.y());
        m_origin = s->brushOrigin;
        m_haveOrigin = true;
    }
}

// ------------------------------------------------------------ paths

void RecordingEngine::emitPath(Encoder *o, quint8 op, const QPainterPath &p)
{
    o->u8(op);
    o->u8(p.fillRule() == Qt::WindingFill ? 1 : 0);
    o->u32(quint32(p.elementCount()));
    for (int i = 0; i < p.elementCount(); ++i) {
        const QPainterPath::Element &e = p.elementAt(i);
        o->u8(quint8(e.type)); o->f32(e.x); o->f32(e.y);
    }
}

void RecordingEngine::emitVectorPath(Encoder *o, quint8 op, const QVectorPath &path)
{
    const int n = path.elementCount();
    const qreal *pts = path.points();
    const QPainterPath::ElementType *types = path.elements();
    const bool close = path.hasImplicitClose() && n > 1;
    o->u8(op);
    o->u8((path.hints() & QVectorPath::OddEvenFill) ? 0 : 1);
    o->u32(quint32(n + (close ? 1 : 0)));
    for (int i = 0; i < n; ++i) {
        o->u8(types ? quint8(types[i]) : quint8(i == 0 ? 0 : 1));
        o->f32(pts[2 * i]); o->f32(pts[2 * i + 1]);
    }
    if (close) {
        o->u8(1); o->f32(pts[0]); o->f32(pts[1]);
    }
}

static QRectF vectorBounds(const QVectorPath &path)
{
    const QRectF r = path.controlPointRect();
    return r;
}

void RecordingEngine::fill(const QVectorPath &path, const QBrush &brush)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && brush.style() != Qt::NoBrush && path.elementCount() > 0) {
        const QRectF bounds = vectorBounds(path);
        sync(o, false, false);
        emitBrush(o, brush, bounds);
        if (!m_haveOrigin || m_origin != state()->brushOrigin) {
            o->u8(OP_BRUSH_ORIGIN); o->f32(state()->brushOrigin.x()); o->f32(state()->brushOrigin.y());
            m_origin = state()->brushOrigin; m_haveOrigin = true;
        }
        emitVectorPath(o, OP_FILL_PATH, path);
    }
    QRasterPaintEngine::fill(path, brush);
}

void RecordingEngine::stroke(const QVectorPath &path, const QPen &pen)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && pen.style() != Qt::NoPen && path.elementCount() > 0) {
        sync(o, false, false);
        emitPen(o, pen);
        emitVectorPath(o, OP_STROKE_PATH, path);
    }
    QRasterPaintEngine::stroke(path, pen);
}

void RecordingEngine::drawPolygon(const QPointF *points, int pointCount, PolygonDrawMode mode)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && pointCount > 0) {
        QPainterPath p;
        p.setFillRule(mode == OddEvenMode ? Qt::OddEvenFill : Qt::WindingFill);
        p.moveTo(points[0]);
        for (int i = 1; i < pointCount; ++i) p.lineTo(points[i]);
        if (mode != PolylineMode) p.closeSubpath();
        sync(o, true, mode != PolylineMode, p.controlPointRect());
        emitPath(o, mode == PolylineMode ? OP_STROKE_PATH : OP_DRAW_PATH, p);
    }
    QRasterPaintEngine::drawPolygon(points, pointCount, mode);
}

void RecordingEngine::drawPolygon(const QPoint *points, int pointCount, PolygonDrawMode mode)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && pointCount > 0) {
        QPainterPath p;
        p.setFillRule(mode == OddEvenMode ? Qt::OddEvenFill : Qt::WindingFill);
        p.moveTo(points[0]);
        for (int i = 1; i < pointCount; ++i) p.lineTo(points[i]);
        if (mode != PolylineMode) p.closeSubpath();
        sync(o, true, mode != PolylineMode, p.controlPointRect());
        emitPath(o, mode == PolylineMode ? OP_STROKE_PATH : OP_DRAW_PATH, p);
    }
    QRasterPaintEngine::drawPolygon(points, pointCount, mode);
}

void RecordingEngine::drawEllipse(const QRectF &rect)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr) {
        QPainterPath p;
        p.addEllipse(rect);
        sync(o, true, true, rect);
        emitPath(o, OP_DRAW_PATH, p);
    }
    QRasterPaintEngine::drawEllipse(rect);
}

void RecordingEngine::fillRect(const QRectF &rect, const QBrush &brush)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && brush.style() != Qt::NoBrush) {
        sync(o, false, false);
        emitBrush(o, brush, rect);
        if (!m_haveOrigin || m_origin != state()->brushOrigin) {
            o->u8(OP_BRUSH_ORIGIN); o->f32(state()->brushOrigin.x()); o->f32(state()->brushOrigin.y());
            m_origin = state()->brushOrigin; m_haveOrigin = true;
        }
        o->u8(OP_FILL_RECT);
        o->rectf(rect);
    }
    QRasterPaintEngine::fillRect(rect, brush);
}

void RecordingEngine::fillRect(const QRectF &rect, const QColor &color)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr) {
        sync(o, false, false);
        emitBrush(o, QBrush(color), rect);
        o->u8(OP_FILL_RECT);
        o->rectf(rect);
    }
    QRasterPaintEngine::fillRect(rect, color);
}

void RecordingEngine::drawRects(const QRect *rects, int rectCount)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && rectCount > 0) {
        QPainterPath p;
        for (int i = 0; i < rectCount; ++i) p.addRect(QRectF(rects[i]));
        sync(o, true, true, p.controlPointRect());
        emitPath(o, OP_DRAW_PATH, p);
    }
    QRasterPaintEngine::drawRects(rects, rectCount);
}

void RecordingEngine::drawRects(const QRectF *rects, int rectCount)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && rectCount > 0) {
        QPainterPath p;
        for (int i = 0; i < rectCount; ++i) p.addRect(rects[i]);
        sync(o, true, true, p.controlPointRect());
        emitPath(o, OP_DRAW_PATH, p);
    }
    QRasterPaintEngine::drawRects(rects, rectCount);
}

void RecordingEngine::drawLines(const QLine *lines, int lineCount)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && lineCount > 0) {
        QPainterPath p;
        for (int i = 0; i < lineCount; ++i) {
            p.moveTo(lines[i].p1());
            p.lineTo(lines[i].p2());
        }
        sync(o, true, false);
        emitPath(o, OP_STROKE_PATH, p);
    }
    QRasterPaintEngine::drawLines(lines, lineCount);
}

void RecordingEngine::drawLines(const QLineF *lines, int lineCount)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && lineCount > 0) {
        QPainterPath p;
        for (int i = 0; i < lineCount; ++i) {
            p.moveTo(lines[i].p1());
            p.lineTo(lines[i].p2());
        }
        sync(o, true, false);
        emitPath(o, OP_STROKE_PATH, p);
    }
    QRasterPaintEngine::drawLines(lines, lineCount);
}

void RecordingEngine::drawPoints(const QPointF *points, int pointCount)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && pointCount > 0) {
        sync(o, true, false);
        o->u8(OP_POINTS);
        o->u32(quint32(pointCount));
        for (int i = 0; i < pointCount; ++i) { o->f32(points[i].x()); o->f32(points[i].y()); }
    }
    QRasterPaintEngine::drawPoints(points, pointCount);
}

void RecordingEngine::drawPoints(const QPoint *points, int pointCount)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && pointCount > 0) {
        sync(o, true, false);
        o->u8(OP_POINTS);
        o->u32(quint32(pointCount));
        for (int i = 0; i < pointCount; ++i) { o->f32(points[i].x()); o->f32(points[i].y()); }
    }
    QRasterPaintEngine::drawPoints(points, pointCount);
}

// ------------------------------------------------------------ images

bool RecordingEngine::defineImage(Encoder *o, quint64 key, const QImage &image)
{
    DrawnWindow *w = m_store->drawn();
    if (!w || image.isNull()) return false;
    if (w->images.contains(key)) {
        // Mark as recently used.
        w->imageOrder.removeOne(key);
        w->imageOrder.append(key);
        return true;
    }
    const QImage rgba = image.convertToFormat(QImage::Format_RGBA8888_Premultiplied);
    QByteArray raw;
    raw.reserve(rgba.width() * rgba.height() * 4);
    for (int y = 0; y < rgba.height(); ++y)
        raw.append(reinterpret_cast<const char *>(rgba.constScanLine(y)), rgba.width() * 4);
    o->u8(OP_IMAGE_DEF);
    o->u64(key);
    o->u32(quint32(rgba.width()));
    o->u32(quint32(rgba.height()));
    o->bytes(qCompress(raw, 1));
    const qint64 size = qint64(rgba.width()) * rgba.height() * 4;
    w->images.insert(key, size);
    w->imageOrder.append(key);
    w->imageBytes += size;
    while (w->imageBytes > IMAGE_BUDGET && w->imageOrder.size() > 1) {
        const quint64 old = w->imageOrder.takeFirst();
        w->imageBytes -= w->images.take(old);
        o->u8(OP_IMAGE_FREE);
        o->u64(old);
    }
    return true;
}

/** Key of a pixmap's pixels; bitmaps (1 bit) are drawn in the pen colour, so the colour is part of it. */
quint64 RecordingEngine::pixmapKey(const QPixmap &pm, QImage *image)
{
    quint64 key = quint64(pm.cacheKey()) | (1ull << 63);
    if (pm.depth() == 1) {
        const QColor c = state()->pen.color();
        key ^= (quint64(c.rgba()) << 20) | 0x5bd1e995ull;
        if (!image) return key;
        QImage mono = pm.toImage().convertToFormat(QImage::Format_MonoLSB);
        QImage argb(mono.size(), QImage::Format_ARGB32_Premultiplied);
        argb.fill(state()->bgMode == Qt::OpaqueMode ? state()->bgBrush.color() : QColor(Qt::transparent));
        const QRgb fg = qPremultiply(c.rgba());
        for (int y = 0; y < mono.height(); ++y) {
            const uchar *src = mono.constScanLine(y);
            auto *dst = reinterpret_cast<QRgb *>(argb.scanLine(y));
            for (int x = 0; x < mono.width(); ++x)
                if (src[x >> 3] & (1 << (x & 7))) dst[x] = fg;
        }
        *image = argb;
    } else if (image) {
        *image = pm.toImage();
    }
    return key;
}

void RecordingEngine::emitImage(Encoder *o, quint64 key, const QImage &image, const QRectF &target, const QRectF &source)
{
    sync(o, false, false);
    if (!defineImage(o, key, image)) return;
    o->u8(OP_IMAGE);
    o->u64(key);
    o->rectf(target);
    o->rectf(source);
}

void RecordingEngine::drawPixmap(const QPointF &p, const QPixmap &pm)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && !pm.isNull()) {
        QImage image;
        const quint64 key = pixmapKey(pm, &image);
        emitImage(o, key, image, QRectF(p, pm.deviceIndependentSize()), QRectF(QPointF(), QSizeF(pm.size())));
    }
    QRasterPaintEngine::drawPixmap(p, pm);
}

void RecordingEngine::drawPixmap(const QRectF &r, const QPixmap &pm, const QRectF &sr)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && !pm.isNull()) {
        QImage image;
        const quint64 key = pixmapKey(pm, &image);
        emitImage(o, key, image, r, sr);
    }
    QRasterPaintEngine::drawPixmap(r, pm, sr);
}

void RecordingEngine::drawImage(const QPointF &p, const QImage &img)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && !img.isNull())
        emitImage(o, quint64(img.cacheKey()) & ~(1ull << 63), img, QRectF(p, img.deviceIndependentSize()),
                  QRectF(QPointF(), QSizeF(img.size())));
    QRasterPaintEngine::drawImage(p, img);
}

void RecordingEngine::drawImage(const QRectF &r, const QImage &img, const QRectF &sr, Qt::ImageConversionFlags flags)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && !img.isNull())
        emitImage(o, quint64(img.cacheKey()) & ~(1ull << 63), img, r, sr);
    QRasterPaintEngine::drawImage(r, img, sr, flags);
}

void RecordingEngine::drawTiledPixmap(const QRectF &r, const QPixmap &pm, const QPointF &sr)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && !pm.isNull()) {
        QImage image;
        const quint64 key = pixmapKey(pm, &image);
        sync(o, false, false);
        if (defineImage(o, key, image)) {
            const QSizeF tile = pm.deviceIndependentSize();
            o->u8(OP_TILED);
            o->u64(key);
            o->rectf(r);
            o->f32(sr.x()); o->f32(sr.y());
            o->f32(tile.width()); o->f32(tile.height());
        }
    }
    QRasterPaintEngine::drawTiledPixmap(r, pm, sr);
}

// ------------------------------------------------------------ text

void RecordingEngine::emitGlyphs(Encoder *o, QFontEngine *fe, int n, const glyph_t *glyphs, const QFixedPoint *positions)
{
    if (n <= 0 || !fe) return;
    const QFontEngine::FaceId face = fe->faceId();
    QFileInfo file(QString::fromLocal8Bit(face.filename));
    const QPen &pen = state()->pen;
    if (face.filename.isEmpty() || !file.isFile()) {
        // No font file the device could load (a box engine, an in-memory font): send outlines.
        QPainterPath path;
        QVarLengthArray<QFixedPoint> pos(positions, positions + n);
        fe->addGlyphsToPath(const_cast<glyph_t *>(glyphs), pos.data(), n, &path, {});
        sync(o, false, false);
        emitBrush(o, pen.brush(), path.controlPointRect());
        emitPath(o, OP_FILL_PATH, path);
        return;
    }
    sync(o, true, false);
    DrawnWindow *w = m_store->drawn();
    QByteArray fontKey = face.filename + '#' + QByteArray::number(face.index);
    for (auto it = face.variableAxes.cbegin(); it != face.variableAxes.cend(); ++it)
        fontKey += ',' + QByteArray::number(it.key().value()) + '=' + QByteArray::number(it.value());
    quint32 id = w->fonts.value(fontKey);
    if (!id) {
        id = w->nextFont++;
        w->fonts.insert(fontKey, id);
        o->u8(OP_FONT);
        o->u32(id);
        o->bytes(face.filename);
        o->u32(quint32(face.index));
        o->u64(quint64(file.size()));
        o->u64(quint64(file.lastModified().toMSecsSinceEpoch()));
        o->u32(quint32(face.variableAxes.size()));
        for (auto it = face.variableAxes.cbegin(); it != face.variableAxes.cend(); ++it) {
            o->u32(it.key().value());
            o->f32(it.value());
        }
    }
    const int synth = fe->synthesized();
    o->u8(OP_TEXT);
    o->u32(id);
    o->f32(fe->fontDef.pixelSize);
    o->u8(quint8(((synth & QFontEngine::SynthesizedItalic) ? 1 : 0) | ((synth & QFontEngine::SynthesizedBold) ? 2 : 0)));
    o->f32((synth & QFontEngine::SynthesizedStretch) && fe->fontDef.stretch > 0 ? fe->fontDef.stretch / 100.0 : 1.0);
    o->u32(quint32(n));
    for (int i = 0; i < n; ++i) o->u32(glyphs[i]);
    for (int i = 0; i < n; ++i) { o->f32(positions[i].x.toReal()); o->f32(positions[i].y.toReal()); }
}

void RecordingEngine::drawTextItem(const QPointF &p, const QTextItem &textItem)
{
    Top t(m_depth);
    const QTextItemInt &ti = static_cast<const QTextItemInt &>(textItem);
    if (Encoder *o = t.top ? out() : nullptr; o && ti.glyphs.numGlyphs > 0 && ti.fontEngine) {
        QVarLengthArray<QFixedPoint> positions;
        QVarLengthArray<glyph_t> glyphs;
        ti.fontEngine->getGlyphPositions(ti.glyphs, QTransform::fromTranslate(p.x(), p.y()), ti.flags, glyphs, positions);
        emitGlyphs(o, ti.fontEngine, int(glyphs.size()), glyphs.constData(), positions.constData());
    }
    QRasterPaintEngine::drawTextItem(p, textItem);
}

void RecordingEngine::drawStaticTextItem(QStaticTextItem *item)
{
    Top t(m_depth);
    if (Encoder *o = t.top ? out() : nullptr; o && item->numGlyphs > 0)
        emitGlyphs(o, item->fontEngine(), item->numGlyphs, item->glyphs, item->glyphPositions);
    QRasterPaintEngine::drawStaticTextItem(item);
}

// ------------------------------------------------------------ image + backing store

RecordingImage::RecordingImage(QImage *buffer, RecordingBackingStore *store)
    : QImage(buffer->bits(), buffer->width(), buffer->height(), buffer->bytesPerLine(), buffer->format()),
      m_source(buffer->constBits()), m_store(store)
{
    setDevicePixelRatio(buffer->devicePixelRatio());
}

RecordingImage::~RecordingImage() = default;

QPaintEngine *RecordingImage::paintEngine() const
{
    if (!m_engine) m_engine = std::make_unique<RecordingEngine>(const_cast<RecordingImage *>(this), m_store);
    return m_engine.get();
}

RecordingBackingStore::RecordingBackingStore(QWindow *window, QtWaylandClient::QWaylandDisplay *display)
    : QWaylandShmBackingStore(window, display)
{
    m_drawn = registerWindow(window, this);
}

RecordingBackingStore::~RecordingBackingStore()
{
    unregisterWindow(m_drawn);
    m_drawn = nullptr;
}

QPaintDevice *RecordingBackingStore::paintDevice()
{
    QPaintDevice *base = QWaylandShmBackingStore::paintDevice();
    if (!m_recording || !base || base->devType() != QInternal::Image) return base;
    auto *image = static_cast<QImage *>(base);
    for (auto &ri : m_images) {
        if (ri->source() == image->constBits() && ri->size() == image->size() &&
            ri->bytesPerLine() == image->bytesPerLine() && ri->format() == image->format() &&
            ri->devicePixelRatio() == image->devicePixelRatio())
            return ri.get();
    }
    if (m_images.size() >= 4) m_images.erase(m_images.begin());
    m_images.push_back(std::make_unique<RecordingImage>(image, this));
    return m_images.back().get();
}

void RecordingBackingStore::beginPaint(const QRegion &region)
{
    m_recording = m_drawn && m_drawn->subscribed && !m_drawn->needsFull;
    if (m_recording) {
        QImage *image = static_cast<QImage *>(QWaylandShmBackingStore::paintDevice());
        const qreal dpr = image ? image->devicePixelRatio() : 1.0;
        const QSize size = image ? image->size() : QSize();
        // The region in device pixels (rounded outwards).
        QRegion device;
        for (const QRect &r : region) {
            const QRectF f(r.x() * dpr, r.y() * dpr, r.width() * dpr, r.height() * dpr);
            device += f.toAlignedRect();
        }
        device &= QRect(QPoint(), size);
        m_region = device;
        const bool full = device.rectCount() == 1 && device.boundingRect() == QRect(QPoint(), size);
        m_frame.buf.clear();
        m_frame.u8(1);
        m_frame.u32(quint32(size.width()));
        m_frame.u32(quint32(size.height()));
        m_frame.f32(dpr);
        m_frame.u8(quint8((window()->format().hasAlpha() ? 1 : 0) | (full ? 2 : 0)));
        m_frame.region(device);
    }
    QWaylandShmBackingStore::beginPaint(region);
}

void RecordingBackingStore::endPaint()
{
    QWaylandShmBackingStore::endPaint();
    if (!m_recording) return;
    m_recording = false;
    m_frame.u8(OP_END);
    QImage *image = static_cast<QImage *>(QWaylandShmBackingStore::paintDevice());
    const bool full = image && m_region.rectCount() == 1 && m_region.boundingRect() == QRect(QPoint(), image->size());
    if (!sendFrame(m_drawn, full, m_frame.buf)) m_drawn->needsFull = true;
    m_frame.buf.clear();
    // Tests: the pixels Qt drew for each recorded frame, to compare with the device's rendering.
    static const QString dump = qEnvironmentVariable("CONNPOSITOR_QPA_DUMP");
    if (!dump.isEmpty() && image) {
        static int n = 0;
        image->save(QStringLiteral("%1/win%2-%3.png").arg(dump).arg(m_drawn->id).arg(n++, 4, 10, QLatin1Char('0')));
    }
}

bool RecordingBackingStore::scroll(const QRegion &region, int dx, int dy)
{
    // Moving pixels does not record any drawing: let Qt repaint the area instead.
    if (m_drawn && m_drawn->subscribed) return false;
    return QWaylandShmBackingStore::scroll(region, dx, dy);
}

void RecordingBackingStore::resize(const QSize &size, const QRegion &staticContents)
{
    m_images.clear();
    QWaylandShmBackingStore::resize(size, staticContents);
    if (m_drawn) windowChanged(m_drawn);
}

QPlatformBackingStore::FlushResult RecordingBackingStore::rhiFlush(QWindow *window, qreal sourceDevicePixelRatio,
    const QRegion &region, const QPoint &offset, QPlatformTextureList *textures, bool translucentBackground,
    qreal sourceTransformFactor)
{
    // Parts drawn on the GPU (QOpenGLWidget, QQuickWidget) are composited here, never painted
    // through the engine: the host shows such windows as video instead.
    if (m_drawn && textures && !textures->isEmpty() && !m_drawn->gpu) {
        m_drawn->gpu = true;
        windowChanged(m_drawn);
    }
    return QWaylandShmBackingStore::rhiFlush(window, sourceDevicePixelRatio, region, offset, textures,
                                             translucentBackground, sourceTransformFactor);
}

QImage RecordingBackingStore::snapshot()
{
    QImage *image = contentSurface();
    return image ? image->copy() : QImage();
}

} // namespace connpositor
