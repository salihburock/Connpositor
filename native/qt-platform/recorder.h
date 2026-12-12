#pragma once

#include "drawn.h"

#include <QImage>
#include <QtGui/private/qpaintengine_raster_p.h>
#include <QtWaylandClient/private/qwaylandshmbackingstore_p.h>

#include <memory>

namespace connpositor {

/**
 * Qt's raster engine (so the laptop's pixels are exactly what they would be without the plugin)
 * that also records each top-level drawing call while its window's frame is being recorded.
 */
class RecordingEngine : public QRasterPaintEngine
{
public:
    RecordingEngine(QPaintDevice *device, RecordingBackingStore *store);

    bool begin(QPaintDevice *device) override;
    void setState(QPainterState *s) override;
    void clipEnabledChanged() override;
    void clip(const QVectorPath &path, Qt::ClipOperation op) override;
    void clip(const QRect &rect, Qt::ClipOperation op) override;
    void clip(const QRegion &region, Qt::ClipOperation op) override;

    void drawPolygon(const QPointF *points, int pointCount, PolygonDrawMode mode) override;
    void drawPolygon(const QPoint *points, int pointCount, PolygonDrawMode mode) override;
    void drawEllipse(const QRectF &rect) override;
    void fillRect(const QRectF &rect, const QBrush &brush) override;
    void fillRect(const QRectF &rect, const QColor &color) override;
    void drawRects(const QRect *rects, int rectCount) override;
    void drawRects(const QRectF *rects, int rectCount) override;
    void drawPixmap(const QPointF &p, const QPixmap &pm) override;
    void drawPixmap(const QRectF &r, const QPixmap &pm, const QRectF &sr) override;
    void drawImage(const QPointF &p, const QImage &img) override;
    void drawImage(const QRectF &r, const QImage &img, const QRectF &sr, Qt::ImageConversionFlags flags) override;
    void drawTiledPixmap(const QRectF &r, const QPixmap &pm, const QPointF &sr) override;
    void drawTextItem(const QPointF &p, const QTextItem &textItem) override;
    void drawStaticTextItem(QStaticTextItem *textItem) override;
    void drawLines(const QLine *lines, int lineCount) override;
    void drawLines(const QLineF *lines, int lineCount) override;
    void drawPoints(const QPointF *points, int pointCount) override;
    void drawPoints(const QPoint *points, int pointCount) override;
    void stroke(const QVectorPath &path, const QPen &pen) override;
    void fill(const QVectorPath &path, const QBrush &brush) override;

private:
    struct Top;
    Encoder *out() const;
    void sync(Encoder *o, bool pen, bool brush, const QRectF &bounds = QRectF());
    void emitPen(Encoder *o, const QPen &pen);
    void emitBrush(Encoder *o, const QBrush &brush, const QRectF &bounds);
    void encodeBrush(Encoder *o, const QBrush &brush, const QRectF &bounds);
    void emitClip(Encoder *o);
    void emitPath(Encoder *o, quint8 op, const QPainterPath &path);
    void emitVectorPath(Encoder *o, quint8 op, const QVectorPath &path);
    void emitImage(Encoder *o, quint64 key, const QImage &image, const QRectF &target, const QRectF &source);
    bool defineImage(Encoder *o, quint64 key, const QImage &image);
    /** Key of a pixmap's pixels and, with [image], the pixels to send. */
    quint64 pixmapKey(const QPixmap &pm, QImage *image);
    quint64 textureKey(const QBrush &brush, QImage *image);
    void defineTexture(Encoder *o, const QBrush &brush);
    void emitGlyphs(Encoder *o, QFontEngine *fe, int n, const glyph_t *glyphs, const QFixedPoint *positions);

    RecordingBackingStore *m_store;
    int m_depth = 0;
    quint64 m_clipGen = 1;
    quint64 m_emittedClipGen = 0;
    bool m_haveMatrix = false;
    QTransform m_matrix;
    bool m_havePen = false;
    QPen m_pen;
    bool m_haveBrush = false;
    QBrush m_brush;
    QRectF m_brushBounds;
    bool m_haveOrigin = false;
    QPointF m_origin;
    bool m_haveOpacity = false;
    qreal m_opacity = 1;
    int m_composition = -1;
    int m_hints = -1;
};

/** The backing store's buffer image, painted through a [RecordingEngine]. Shares the buffer's memory. */
class RecordingImage : public QImage
{
public:
    RecordingImage(QImage *buffer, RecordingBackingStore *store);
    ~RecordingImage() override;
    QPaintEngine *paintEngine() const override;
    const uchar *source() const { return m_source; }

private:
    const uchar *m_source;
    mutable std::unique_ptr<RecordingEngine> m_engine;
    RecordingBackingStore *m_store;
};

class RecordingBackingStore : public QtWaylandClient::QWaylandShmBackingStore
{
public:
    RecordingBackingStore(QWindow *window, QtWaylandClient::QWaylandDisplay *display);
    ~RecordingBackingStore() override;

    QPaintDevice *paintDevice() override;
    void beginPaint(const QRegion &region) override;
    void endPaint() override;
    bool scroll(const QRegion &region, int dx, int dy) override;
    void resize(const QSize &size, const QRegion &staticContents) override;
    FlushResult rhiFlush(QWindow *window, qreal sourceDevicePixelRatio, const QRegion &region, const QPoint &offset,
                         QPlatformTextureList *textures, bool translucentBackground, qreal sourceTransformFactor) override;

    DrawnWindow *drawn() const { return m_drawn; }
    /** The frame being recorded, or null. */
    Encoder *frame() { return m_recording ? &m_frame : nullptr; }
    /** The current buffer as an image (for snapshots). */
    QImage snapshot();

private:
    DrawnWindow *m_drawn = nullptr;
    bool m_recording = false;
    Encoder m_frame;
    QRegion m_region;
    std::vector<std::unique_ptr<RecordingImage>> m_images;
};

} // namespace connpositor
