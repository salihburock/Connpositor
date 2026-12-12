// The plugin's side of the host connection: this process listens on
// $XDG_RUNTIME_DIR/connpositor/qt-<pid>.sock; connpositor-host connects when it sees a window of
// this process. Messages are `u32 length (little-endian, type + body) | u8 type | body`.
//
//   plugin -> host  'H' JSON {pid, app, qt}          hello, then every window
//                   'W' JSON {id, title, w, h, dpr, type, visible, alpha, gpu, widget}
//                   'X' u32 id                        window gone
//                   'F' u32 id, u8 full, frame        a recorded frame (format in drawn.h)
//   host -> plugin  'S' u32 id                        send this window's frames (a full one first)
//                   'U' u32 id                        stop
//                   'K' u32 id                        repaint everything (the device lost frames)
#include "drawn.h"
#include "recorder.h"

#include <QCoreApplication>
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSocketNotifier>
#include <QTimer>
#include <QDir>

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

namespace connpositor {

/** Bytes queued for the host beyond which frames are dropped (and repainted in full later). */
static constexpr qsizetype MAX_QUEUED = 24 * 1024 * 1024;
static constexpr qsizetype RESUME_BELOW = 2 * 1024 * 1024;

class Server : public QObject
{
public:
    QHash<quint32, DrawnWindow *> windows;
    quint32 nextId = 1;
    int listenFd = -1;
    int clientFd = -1;
    QByteArray path;
    QSocketNotifier *acceptNotifier = nullptr;
    QSocketNotifier *readNotifier = nullptr;
    QSocketNotifier *writeNotifier = nullptr;
    QByteArray in;
    QByteArray out;
    bool backedUp = false;

    void start()
    {
        QByteArray runtime = qgetenv("XDG_RUNTIME_DIR");
        if (runtime.isEmpty()) return;
        const QByteArray dir = runtime + "/connpositor";
        ::mkdir(dir.constData(), 0700);
        path = dir + "/qt-" + QByteArray::number(::getpid()) + ".sock";
        ::unlink(path.constData());
        listenFd = ::socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (listenFd < 0) return;
        sockaddr_un addr {};
        addr.sun_family = AF_UNIX;
        if (size_t(path.size()) >= sizeof(addr.sun_path)) return stop();
        memcpy(addr.sun_path, path.constData(), size_t(path.size()));
        const mode_t old = ::umask(0077);
        const int bound = ::bind(listenFd, reinterpret_cast<sockaddr *>(&addr), sizeof(addr));
        ::umask(old);
        if (bound < 0 || ::listen(listenFd, 2) < 0) return stop();
        acceptNotifier = new QSocketNotifier(listenFd, QSocketNotifier::Read, this);
        QObject::connect(acceptNotifier, &QSocketNotifier::activated, this, [this] { accept(); });
    }

    void stop()
    {
        dropClient();
        delete acceptNotifier;
        acceptNotifier = nullptr;
        if (listenFd >= 0) ::close(listenFd);
        listenFd = -1;
        if (!path.isEmpty()) ::unlink(path.constData());
        path.clear();
    }

    void accept()
    {
        const int fd = ::accept4(listenFd, nullptr, nullptr, SOCK_CLOEXEC | SOCK_NONBLOCK);
        if (fd < 0) return;
        // Only processes of the same user (the host) may watch this application's windows.
        ucred cred {};
        socklen_t len = sizeof(cred);
        if (::getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) < 0 || cred.uid != ::getuid()) {
            ::close(fd);
            return;
        }
        dropClient();
        clientFd = fd;
        readNotifier = new QSocketNotifier(fd, QSocketNotifier::Read, this);
        writeNotifier = new QSocketNotifier(fd, QSocketNotifier::Write, this);
        writeNotifier->setEnabled(false);
        QObject::connect(readNotifier, &QSocketNotifier::activated, this, [this] { readable(); });
        QObject::connect(writeNotifier, &QSocketNotifier::activated, this, [this] { flush(); });
        QJsonObject hello {
            {QStringLiteral("pid"), int(::getpid())},
            {QStringLiteral("app"), QCoreApplication::applicationName()},
            {QStringLiteral("qt"), QString::fromLatin1(qVersion())},
        };
        send('H', QJsonDocument(hello).toJson(QJsonDocument::Compact));
        for (DrawnWindow *w : std::as_const(windows)) announce(w);
    }

    void dropClient()
    {
        delete readNotifier;
        delete writeNotifier;
        readNotifier = writeNotifier = nullptr;
        if (clientFd >= 0) ::close(clientFd);
        clientFd = -1;
        in.clear();
        out.clear();
        backedUp = false;
        for (DrawnWindow *w : std::as_const(windows)) {
            w->subscribed = false;
            w->needsFull = false;
        }
    }

    void send(char type, const QByteArray &body)
    {
        if (clientFd < 0) return;
        const quint32 len = quint32(body.size() + 1);
        out.append(reinterpret_cast<const char *>(&len), 4);
        out.append(type);
        out.append(body);
        flush();
    }

    void flush()
    {
        while (clientFd >= 0 && !out.isEmpty()) {
            const ssize_t n = ::send(clientFd, out.constData(), size_t(out.size()), MSG_NOSIGNAL);
            if (n < 0) {
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                if (errno == EINTR) continue;
                dropClient();
                return;
            }
            out.remove(0, n);
        }
        if (writeNotifier) writeNotifier->setEnabled(!out.isEmpty());
        if (backedUp && out.size() < RESUME_BELOW) {
            backedUp = false;
            for (DrawnWindow *w : std::as_const(windows)) {
                if (w->subscribed && w->needsFull) {
                    w->needsFull = false;
                    requestFullRepaint(w);
                }
            }
        }
    }

    void readable()
    {
        char buf[4096];
        for (;;) {
            const ssize_t n = ::recv(clientFd, buf, sizeof(buf), 0);
            if (n > 0) {
                in.append(buf, n);
                continue;
            }
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            if (n < 0 && errno == EINTR) continue;
            dropClient(); // closed or failed
            return;
        }
        while (in.size() >= 5) {
            quint32 len;
            memcpy(&len, in.constData(), 4);
            if (len < 1 || len > 1024 * 1024) {
                dropClient();
                return;
            }
            if (quint32(in.size()) < 4 + len) break;
            const char type = in.at(4);
            const QByteArray body = in.mid(5, len - 1);
            in.remove(0, 4 + len);
            command(type, body);
            if (clientFd < 0) return;
        }
    }

    void command(char type, const QByteArray &body)
    {
        if (body.size() < 4) return;
        quint32 id;
        memcpy(&id, body.constData(), 4);
        DrawnWindow *w = windows.value(id);
        if (!w) return;
        switch (type) {
        case 'S':
            w->subscribed = true;
            w->needsFull = false;
            w->resetResources();
            requestFullRepaint(w);
            break;
        case 'U':
            w->subscribed = false;
            break;
        case 'K':
            if (w->subscribed) requestFullRepaint(w);
            break;
        }
    }

    void announce(DrawnWindow *w)
    {
        QWindow *win = w->window;
        if (!win || clientFd < 0) return;
        const Qt::WindowType t = win->type();
        const char *type = t == Qt::Popup ? "popup" : t == Qt::ToolTip ? "tooltip" : t == Qt::Dialog ? "dialog"
            : t == Qt::Tool ? "tool" : t == Qt::SplashScreen ? "splash" : "normal";
        QJsonObject o {
            {QStringLiteral("id"), qint64(w->id)},
            {QStringLiteral("title"), win->title()},
            {QStringLiteral("w"), win->width()},
            {QStringLiteral("h"), win->height()},
            {QStringLiteral("dpr"), win->devicePixelRatio()},
            {QStringLiteral("type"), QString::fromLatin1(type)},
            {QStringLiteral("visible"), win->isVisible()},
            {QStringLiteral("alpha"), win->format().hasAlpha()},
            {QStringLiteral("gpu"), w->gpu},
            {QStringLiteral("widget"), QString::fromLatin1(win->metaObject()->className()) == QLatin1String("QWidgetWindow")},
        };
        send('W', QJsonDocument(o).toJson(QJsonDocument::Compact));
    }
};

static Server *s_server = nullptr;

Server *server()
{
    return s_server;
}

void serverStart()
{
    if (s_server) return;
    s_server = new Server;
    s_server->start();
    qAddPostRoutine([] { serverStop(); });
}

void serverStop()
{
    if (!s_server) return;
    s_server->stop();
}

DrawnWindow *registerWindow(QWindow *window, RecordingBackingStore *store)
{
    if (!s_server) return nullptr;
    auto *w = new DrawnWindow;
    w->id = s_server->nextId++;
    w->window = window;
    w->store = store;
    s_server->windows.insert(w->id, w);
    // Keep the host's view of the window current (title, size, shown or hidden).
    auto changed = [id = w->id] {
        if (DrawnWindow *d = s_server ? s_server->windows.value(id) : nullptr) s_server->announce(d);
    };
    QObject::connect(window, &QWindow::windowTitleChanged, s_server, changed);
    QObject::connect(window, &QWindow::widthChanged, s_server, changed);
    QObject::connect(window, &QWindow::heightChanged, s_server, changed);
    QObject::connect(window, &QWindow::visibleChanged, s_server, changed);
    s_server->announce(w);
    return w;
}

void unregisterWindow(DrawnWindow *w)
{
    if (!w || !s_server) return;
    s_server->windows.remove(w->id);
    if (s_server->clientFd >= 0) s_server->send('X', QByteArray(reinterpret_cast<const char *>(&w->id), 4));
    if (w->window) QObject::disconnect(w->window, nullptr, s_server, nullptr);
    delete w;
}

void windowChanged(DrawnWindow *w)
{
    if (s_server && w) s_server->announce(w);
}

bool sendFrame(DrawnWindow *w, bool full, const QByteArray &payload)
{
    if (!s_server || s_server->clientFd < 0 || !w) return false;
    if (s_server->out.size() > MAX_QUEUED) {
        s_server->backedUp = true;
        return false;
    }
    QByteArray body;
    body.reserve(payload.size() + 5);
    body.append(reinterpret_cast<const char *>(&w->id), 4);
    body.append(char(full ? 1 : 0));
    body.append(payload);
    s_server->send('F', body);
    return true;
}

/** QWidget::find(WId), looked up at run time: the plugin does not link Qt Widgets. */
using FindWidget = QObject *(*)(WId);

void requestFullRepaint(DrawnWindow *w)
{
    QWindow *win = w ? w->window.data() : nullptr;
    if (!win) return;
    static FindWidget find = reinterpret_cast<FindWidget>(::dlsym(RTLD_DEFAULT, "_ZN7QWidget4findEy"));
    if (find && QString::fromLatin1(win->metaObject()->className()) == QLatin1String("QWidgetWindow")) {
        if (QObject *widget = find(win->winId())) {
            // QWidget::update() on the window and on every widget in it: Qt leaves out opaque
            // children that are not dirty themselves, and the device needs all of it.
            QMetaObject::invokeMethod(widget, "update");
            const QList<QObject *> children = widget->findChildren<QObject *>();
            for (QObject *child : children)
                if (child->isWidgetType()) QMetaObject::invokeMethod(child, "update");
            return;
        }
    }
    // Not a widget window (Qt Quick with the software renderer, a plain QRasterWindow): send what
    // is on screen now as one image; what the application paints from now on arrives as drawing.
    const QImage image = w->store->snapshot();
    if (image.isNull()) return;
    Encoder e;
    e.u8(1);
    e.u32(quint32(image.width()));
    e.u32(quint32(image.height()));
    e.f32(image.devicePixelRatio());
    e.u8(quint8((win->format().hasAlpha() ? 1 : 0) | 2));
    e.region(QRegion(QRect(QPoint(), image.size())));
    e.u8(OP_PAINTER_BEGIN);
    e.u32(0);
    e.u8(OP_MATRIX);
    e.matrix(QTransform());
    e.u8(OP_COMPOSITION);
    e.u8(quint8(QPainter::CompositionMode_Source));
    const quint64 key = 0x7fffffff00000000ull | w->id;
    const QImage rgba = image.convertToFormat(QImage::Format_RGBA8888_Premultiplied);
    QByteArray raw;
    raw.reserve(rgba.width() * rgba.height() * 4);
    for (int y = 0; y < rgba.height(); ++y) raw.append(reinterpret_cast<const char *>(rgba.constScanLine(y)), rgba.width() * 4);
    e.u8(OP_IMAGE_DEF);
    e.u64(key);
    e.u32(quint32(rgba.width()));
    e.u32(quint32(rgba.height()));
    e.bytes(qCompress(raw, 1));
    e.u8(OP_IMAGE);
    e.u64(key);
    e.rectf(QRectF(0, 0, image.width(), image.height()));
    e.rectf(QRectF(0, 0, image.width(), image.height()));
    e.u8(OP_IMAGE_FREE);
    e.u64(key);
    e.u8(OP_END);
    sendFrame(w, true, e.buf);
}

} // namespace connpositor
