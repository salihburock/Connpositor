// SPDX-License-Identifier: GPL-2.0-or-later
//
// Connpositor plugin for Konsole.
//
// Lets connpositor-host mirror any Konsole session natively on the tablet (text with colours,
// cursor and scrollback) and type into it, without tmux and without touching the Konsole window.
// Konsole only loads plugins at startup, so sessions of Konsole processes started before the plugin
// was installed are not covered.
//
// The plugin listens on $XDG_RUNTIME_DIR/connpositor/konsole-<pid>.sock (directory mode 0700).
// Frames in both directions: u32 length (big endian, of type + body), u8 type, body.
//   host -> plugin   'l' list sessions            body: -
//                    'a' attach to a session      body: u32 session id
//                    'd' detach                   body: u32 session id
//                    'i' input (bytes to the pty) body: u32 session id, bytes
//   plugin -> host   'L' session list             body: JSON
//                    'A' attached / resized       body: u32 session id, JSON {cols, rows, title, profile}
//                    'O' terminal output          body: u32 session id, VT bytes
//                    'X' session gone             body: u32 session id
// After 'A' the first 'O' is a full snapshot (scrollback, screen, modes, cursor); later ones only
// repaint what changed. The output is generated from Konsole's screen state rather than copied
// from the pty, so it is always consistent with what Konsole shows, however the program drew it.

#include <pluginsystem/IKonsolePlugin.h>

#include <Emulation.h>
#include <Screen.h>
#include <characters/Character.h>
#include <session/Session.h>
#include <session/SessionManager.h>
#include <terminalDisplay/TerminalDisplay.h>
#include <ScreenWindow.h>

#include <KPluginFactory>

#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QHash>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocalServer>
#include <QLocalSocket>
#include <QPointer>
#include <QTextBoundaryFinder>
#include <QTimer>
#include <QVector>
#include <QtEndian>

#include <dlfcn.h>
#include <sys/stat.h>
#include <unistd.h>

#include <memory>
#include <vector>

using namespace Konsole;

namespace
{
// Modes kept by Vt102Emulation (see Vt102Emulation.h; MODES_SCREEN comes from Screen.h).
constexpr int MODE_AppCuKeys = MODES_SCREEN + 0;
constexpr int MODE_AppKeyPad = MODES_SCREEN + 1;
constexpr int MODE_Mouse1000 = MODES_SCREEN + 2;
constexpr int MODE_Mouse1002 = MODES_SCREEN + 4;
constexpr int MODE_Mouse1003 = MODES_SCREEN + 5;
constexpr int MODE_Mouse1006 = MODES_SCREEN + 7;
constexpr int MODE_BracketedPaste = MODES_SCREEN + 14;

// Scrollback sent with a snapshot, and history lines forwarded per update at most.
constexpr int SNAPSHOT_HISTORY = 3000;
constexpr int MAX_PUSH = 2000;
// Coalesce bursts of output; do not queue more than this for a slow reader.
constexpr int FLUSH_MS = 12;
constexpr qint64 MAX_BACKLOG = 2 * 1024 * 1024;

// Emulation keeps its screens protected; a pointer to member reads them without layout guesses.
struct EmulationAccess : Emulation {
    static Screen *current(Emulation *e)
    {
        return e->*(&EmulationAccess::_currentScreen);
    }
    static Screen *primary(Emulation *e)
    {
        return (e->*(&EmulationAccess::_screen))[0];
    }
};

// Vt102Emulation::getMode is private but exported; call it through its symbol.
using GetModeFn = bool (*)(void *, int);
GetModeFn getModeFn()
{
    static GetModeFn fn = reinterpret_cast<GetModeFn>(dlsym(RTLD_DEFAULT, "_ZN7Konsole14Vt102Emulation7getModeEi"));
    return fn;
}

bool emulationMode(Emulation *e, int mode)
{
    GetModeFn fn = getModeFn();
    if (!fn || qstrcmp(e->metaObject()->className(), "Konsole::Vt102Emulation") != 0)
        return false;
    return fn(e, mode);
}

constexpr RenditionFlags VISUAL_MASK = static_cast<RenditionFlags>(~(RE_CURSOR | RE_SELECTED | RE_TRANSPARENT));

struct Color {
    quint8 space;
    int u, v, w;
};

Color colorOf(CharacterColor c)
{
    Color out{c.colorSpace(), 0, 0, 0};
    c.termColor(&out.u, &out.v, &out.w);
    return out;
}

bool sameCell(const Character &a, const Character &b)
{
    return a.character == b.character && (a.rendition.all & VISUAL_MASK) == (b.rendition.all & VISUAL_MASK)
        && a.foregroundColor == b.foregroundColor && a.backgroundColor == b.backgroundColor;
}

bool sameLine(const Character *a, const Character *b, int cols)
{
    for (int i = 0; i < cols; ++i)
        if (!sameCell(a[i], b[i]))
            return false;
    return true;
}

bool isDefaultBackground(const Character &c)
{
    const Color bg = colorOf(c.backgroundColor);
    return bg.space == COLOR_SPACE_UNDEFINED || (bg.space == COLOR_SPACE_DEFAULT && bg.u == 1);
}

bool isBlank(const Character &c)
{
    const RenditionFlags r = c.rendition.all;
    return c.character == ' ' && !(r & RE_EXTENDED_CHAR) && isDefaultBackground(c)
        && !(r & (RE_REVERSE | RE_UNDERLINE_MASK | RE_STRIKEOUT | RE_OVERLINE));
}

// Characters whose width terminal emulators commonly disagree on: after them the column is set
// explicitly, so one disagreement cannot shift the rest of the line on the tablet.
bool uncertainWidth(char32_t ch)
{
    return (ch >= 0x2300 && ch <= 0x23FF) || (ch >= 0x2600 && ch <= 0x27BF) || (ch >= 0x2B00 && ch <= 0x2BFF)
        || (ch >= 0x1F000 && ch <= 0x1FAFF) || ch >= 0xE0000;
}

void appendUtf8(QByteArray &out, char32_t ch)
{
    if (ch < 0x80) {
        out.append(char(ch));
    } else if (ch < 0x800) {
        out.append(char(0xC0 | (ch >> 6)));
        out.append(char(0x80 | (ch & 0x3F)));
    } else if (ch < 0x10000) {
        out.append(char(0xE0 | (ch >> 12)));
        out.append(char(0x80 | ((ch >> 6) & 0x3F)));
        out.append(char(0x80 | (ch & 0x3F)));
    } else {
        out.append(char(0xF0 | (ch >> 18)));
        out.append(char(0x80 | ((ch >> 12) & 0x3F)));
        out.append(char(0x80 | ((ch >> 6) & 0x3F)));
        out.append(char(0x80 | (ch & 0x3F)));
    }
}

void appendColor(QByteArray &sgr, const Color &c, bool fg)
{
    switch (c.space) {
    case COLOR_SPACE_SYSTEM:
        sgr += ';' + QByteArray::number((c.v == 1 ? (fg ? 90 : 100) : (fg ? 30 : 40)) + (c.u & 7));
        break;
    case COLOR_SPACE_256:
        sgr += (fg ? ";38;5;" : ";48;5;") + QByteArray::number(c.u);
        break;
    case COLOR_SPACE_RGB:
        sgr += (fg ? ";38;2;" : ";48;2;") + QByteArray::number(c.u) + ';' + QByteArray::number(c.v) + ';' + QByteArray::number(c.w);
        break;
    default: // default colours: SGR 0 already selected them
        break;
    }
}

void appendSgr(QByteArray &out, const Character &c)
{
    const RenditionFlags r = c.rendition.all;
    QByteArray sgr = "\x1b[0";
    if (r & RE_BOLD)
        sgr += ";1";
    if (r & RE_FAINT)
        sgr += ";2";
    if (r & RE_ITALIC)
        sgr += ";3";
    if (r & RE_UNDERLINE_MASK)
        sgr += ";4";
    if (r & RE_BLINK)
        sgr += ";5";
    if (r & RE_REVERSE)
        sgr += ";7";
    if (r & RE_CONCEAL)
        sgr += ";8";
    if (r & RE_STRIKEOUT)
        sgr += ";9";
    appendColor(sgr, colorOf(c.foregroundColor), true);
    appendColor(sgr, colorOf(c.backgroundColor), false);
    out += sgr + 'm';
}

QByteArray cup(int row, int col)
{
    return "\x1b[" + QByteArray::number(row + 1) + ';' + QByteArray::number(col + 1) + 'H';
}

// The text of one screen line as Konsole renders it (resolves extended characters, which the
// plugin cannot look up itself), or an empty string when that line is not in a view right now.
QString viewLineText(Session *session, int absoluteLine)
{
    const auto views = session->views();
    if (views.isEmpty() || !views.first())
        return {};
    ScreenWindow *w = views.first()->screenWindow();
    if (!w)
        return {};
    const int offset = absoluteLine - w->currentLine();
    if (offset < 0 || offset >= w->windowLines())
        return {};
    const QStringList list = session->getDisplayedTextList(offset, offset);
    return list.isEmpty() ? QString() : list.first();
}

// For the extended cells of a line, the grapheme clusters they show (column -> text).
QHash<int, QString> resolveExtended(Session *session, int absoluteLine, const Character *cells, int cols)
{
    QHash<int, QString> out;
    const QString text = viewLineText(session, absoluteLine);
    if (text.isEmpty())
        return out;
    QTextBoundaryFinder graphemes(QTextBoundaryFinder::Grapheme, text);
    int pos = 0;
    for (int i = 0; i < cols && pos < text.size(); ++i) {
        const Character &c = cells[i];
        if (c.rendition.f.extended) {
            graphemes.setPosition(pos);
            const int next = graphemes.toNextBoundary();
            if (next <= pos)
                break;
            out.insert(i, text.mid(pos, next - pos));
            pos = next;
        } else if (c.isRightHalfOfDoubleWide()) {
            continue;
        } else {
            const char32_t ch = c.character;
            const int units = ch > 0xFFFF ? 2 : 1;
            const char32_t actual = units == 2 ? QChar::surrogateToUcs4(text.at(pos), pos + 1 < text.size() ? text.at(pos + 1) : QChar())
                                               : text.at(pos).unicode();
            if (actual != ch)
                break; // out of step (e.g. trailing non-real cells): keep what we have
            pos += units;
        }
    }
    return out;
}

// Encode one line from column 0. Returns the number of columns written.
int appendLine(QByteArray &out, const Character *cells, int cols, const QHash<int, QString> &extended)
{
    int end = cols;
    while (end > 0 && isBlank(cells[end - 1]))
        --end;
    const Character *prev = nullptr;
    bool fixColumn = false;
    for (int i = 0; i < end; ++i) {
        const Character &c = cells[i];
        if (c.isRightHalfOfDoubleWide() && !c.rendition.f.extended)
            continue;
        if (fixColumn) {
            out += "\x1b[" + QByteArray::number(i + 1) + 'G';
            fixColumn = false;
        }
        if (!prev || (c.rendition.all & VISUAL_MASK) != (prev->rendition.all & VISUAL_MASK) || c.foregroundColor != prev->foregroundColor
            || c.backgroundColor != prev->backgroundColor) {
            appendSgr(out, c);
            prev = &c;
        }
        const bool wide = i + 1 < cols && cells[i + 1].isRightHalfOfDoubleWide() && !cells[i + 1].rendition.f.extended;
        if (c.rendition.f.extended) {
            const QString s = extended.value(i);
            out += s.isEmpty() ? QByteArray("\xEF\xBF\xBD") : s.toUtf8();
            fixColumn = true;
        } else {
            const char32_t ch = c.character < 0x20 || (c.character >= 0x7F && c.character < 0xA0) ? U' ' : c.character;
            appendUtf8(out, ch);
            if (wide || uncertainWidth(ch))
                fixColumn = true;
        }
    }
    if (prev)
        out += "\x1b[0m";
    if (fixColumn && end < cols)
        out += "\x1b[" + QByteArray::number(end + 1) + 'G';
    return end;
}

struct Modes {
    bool appCursor = false, appKeypad = false, bracketedPaste = false;
    bool mouse1000 = false, mouse1002 = false, mouse1003 = false, mouse1006 = false;
    bool cursorVisible = true, alternate = false;
    bool operator==(const Modes &o) const
    {
        return appCursor == o.appCursor && appKeypad == o.appKeypad && bracketedPaste == o.bracketedPaste && mouse1000 == o.mouse1000
            && mouse1002 == o.mouse1002 && mouse1003 == o.mouse1003 && mouse1006 == o.mouse1006 && cursorVisible == o.cursorVisible
            && alternate == o.alternate;
    }
    bool operator!=(const Modes &o) const
    {
        return !(*this == o);
    }
};

void appendModes(QByteArray &out, const Modes &m, const Modes *old)
{
    auto set = [&](bool now, bool before, const char *on, const char *off) {
        if (!old || now != before)
            out += now ? on : off;
    };
    set(m.appCursor, old && old->appCursor, "\x1b[?1h", "\x1b[?1l");
    set(m.appKeypad, old && old->appKeypad, "\x1b=", "\x1b>");
    set(m.bracketedPaste, old && old->bracketedPaste, "\x1b[?2004h", "\x1b[?2004l");
    set(m.mouse1000, old && old->mouse1000, "\x1b[?1000h", "\x1b[?1000l");
    set(m.mouse1002, old && old->mouse1002, "\x1b[?1002h", "\x1b[?1002l");
    set(m.mouse1003, old && old->mouse1003, "\x1b[?1003h", "\x1b[?1003l");
    set(m.mouse1006, old && old->mouse1006, "\x1b[?1006h", "\x1b[?1006l");
}

void writeFrame(QLocalSocket *sock, char type, const QByteArray &body)
{
    QByteArray frame(5, Qt::Uninitialized);
    qToBigEndian<quint32>(quint32(body.size() + 1), frame.data());
    frame[4] = type;
    sock->write(frame);
    sock->write(body);
}

QByteArray idPrefix(quint32 id)
{
    QByteArray b(4, Qt::Uninitialized);
    qToBigEndian<quint32>(id, b.data());
    return b;
}

// --------------------------------------------------------------------------------------------
// One attached session on one host connection.
class Tap : public QObject
{
public:
    Tap(Session *session, QLocalSocket *sock)
        : _session(session)
        , _emulation(session->emulation())
        , _sock(sock)
        , _id(quint32(session->sessionId()))
    {
        _timer.setSingleShot(true);
        _timer.setInterval(FLUSH_MS);
        connect(&_timer, &QTimer::timeout, this, &Tap::flush);
        connect(_emulation.data(), &Emulation::outputChanged, this, &Tap::onOutputChanged);
        connect(_emulation.data(), &Emulation::imageSizeChanged, this, [this] {
            _needSnapshot = true;
            schedule();
        });
        connect(session, &Session::finished, this, [this] {
            writeFrame(_sock, 'X', idPrefix(_id));
            _dead = true;
        });
        _needSnapshot = true;
        flush();
    }

    quint32 id() const
    {
        return _id;
    }
    bool dead() const
    {
        return _dead || !_session || !_emulation;
    }

    void input(const QByteArray &bytes)
    {
        if (_emulation && !_dead)
            _emulation->sendString(bytes);
    }

private:
    void onOutputChanged()
    {
        if (!_emulation)
            return;
        // Read before Emulation resets them (right after this signal).
        if (Screen *s = EmulationAccess::current(_emulation))
            _dropped += s->droppedLines();
        schedule();
    }

    void schedule()
    {
        if (!_timer.isActive())
            _timer.start();
    }

    Modes currentModes(Screen *s) const
    {
        Modes m;
        m.appCursor = emulationMode(_emulation, MODE_AppCuKeys);
        m.appKeypad = emulationMode(_emulation, MODE_AppKeyPad);
        m.bracketedPaste = emulationMode(_emulation, MODE_BracketedPaste);
        m.mouse1000 = emulationMode(_emulation, MODE_Mouse1000);
        m.mouse1002 = emulationMode(_emulation, MODE_Mouse1002);
        m.mouse1003 = emulationMode(_emulation, MODE_Mouse1003);
        m.mouse1006 = emulationMode(_emulation, MODE_Mouse1006);
        m.cursorVisible = s->getMode(MODE_Cursor);
        m.alternate = s != EmulationAccess::primary(_emulation);
        return m;
    }

    void lines(Screen *s, int first, int count, std::vector<Character> &dest) const
    {
        dest.assign(size_t(count) * size_t(s->getColumns()), Character());
        if (count > 0)
            s->getImage(dest.data(), int(dest.size()), first, first + count - 1);
    }

    void appendRow(QByteArray &out, Screen *s, int absoluteLine, const Character *cells, int cols) const
    {
        QHash<int, QString> ext;
        for (int i = 0; i < cols; ++i) {
            if (cells[i].rendition.f.extended) {
                ext = resolveExtended(_session, absoluteLine, cells, cols);
                break;
            }
        }
        Q_UNUSED(s)
        if (appendLine(out, cells, cols, ext) < cols)
            out += "\x1b[K";
    }

    void sendAttached(Screen *s)
    {
        QJsonObject o;
        o[QStringLiteral("cols")] = s->getColumns();
        o[QStringLiteral("rows")] = s->getLines();
        o[QStringLiteral("title")] = _session->title(Session::DisplayedTitleRole);
        o[QStringLiteral("profile")] = _session->profile();
        writeFrame(_sock, 'A', idPrefix(_id) + QJsonDocument(o).toJson(QJsonDocument::Compact));
    }

    // Everything: scrollback and screen of the primary screen, then the alternate screen if in use.
    QByteArray snapshot(Screen *s)
    {
        QByteArray out = "\x1b[?1049l\x1b[0m\x1b[r\x1b[H\x1b[2J\x1b[3J";
        Screen *primary = EmulationAccess::primary(_emulation);
        const int cols = primary->getColumns();
        const int rows = primary->getLines();
        const int hist = primary->getHistLines();
        const int from = qMax(0, hist - SNAPSHOT_HISTORY);
        std::vector<Character> buf;
        lines(primary, from, hist - from + rows, buf);
        const int total = hist - from + rows;
        for (int i = 0; i < total; ++i) {
            const Character *cells = buf.data() + size_t(i) * size_t(cols);
            QHash<int, QString> ext;
            for (int c = 0; c < cols; ++c) {
                if (cells[c].rendition.f.extended) {
                    ext = s == primary ? resolveExtended(_session, from + i, cells, cols) : QHash<int, QString>();
                    break;
                }
            }
            appendLine(out, cells, cols, ext);
            if (i + 1 < total)
                out += "\r\n";
        }
        if (s != primary) {
            out += "\x1b[?1049h\x1b[H\x1b[2J";
            std::vector<Character> alt;
            lines(s, s->getHistLines(), s->getLines(), alt);
            for (int r = 0; r < s->getLines(); ++r) {
                out += cup(r, 0);
                appendRow(out, s, s->getHistLines() + r, alt.data() + size_t(r) * size_t(s->getColumns()), s->getColumns());
            }
        }
        const Modes m = currentModes(s);
        appendModes(out, m, nullptr);
        out += cup(s->getCursorY(), s->getCursorX());
        out += m.cursorVisible ? "\x1b[?25h" : "\x1b[?25l";
        _modes = m;
        _screen = s;
        _hist = s->getHistLines();
        _dropped = 0;
        lines(s, s->getHistLines(), s->getLines(), _model);
        _rows = s->getLines();
        _cols = s->getColumns();
        _cursor = QPoint(s->getCursorX(), s->getCursorY());
        return out;
    }

    void flush()
    {
        if (dead() || _sock->state() != QLocalSocket::ConnectedState)
            return;
        if (_sock->bytesToWrite() > MAX_BACKLOG) {
            _timer.start(50); // let the host catch up; changes accumulate in the diff
            return;
        }
        Screen *s = EmulationAccess::current(_emulation);
        if (!s)
            return;
        const int rows = s->getLines();
        const int cols = s->getColumns();
        if (_needSnapshot || rows != _rows || cols != _cols) {
            _needSnapshot = false;
            sendAttached(s);
            writeFrame(_sock, 'O', idPrefix(_id) + snapshot(s));
            return;
        }

        QByteArray out;
        const Modes m = currentModes(s);
        if (s != _screen) {
            // The program switched between the normal and the alternate screen.
            out += m.alternate ? "\x1b[?1049h" : "\x1b[?1049l";
            out += "\x1b[H\x1b[2J";
            _model.assign(size_t(rows) * size_t(cols), Character());
            _screen = s;
            _hist = s->getHistLines();
            _dropped = 0;
        }

        // Lines that went into the scrollback since the last flush scroll the tablet's screen up
        // the same way, so its scrollback matches Konsole's.
        const int hist = s->getHistLines();
        int added = hist - _hist + _dropped;
        _hist = hist;
        _dropped = 0;
        if (!m.alternate && added > 0) {
            added = qMin(qMin(added, hist), MAX_PUSH);
            std::vector<Character> pushed;
            lines(s, hist - added, added, pushed);
            bool plainScroll = added <= rows;
            for (int i = 0; plainScroll && i < added; ++i)
                plainScroll = sameLine(pushed.data() + size_t(i) * size_t(cols), _model.data() + size_t(i) * size_t(cols), cols);
            if (!plainScroll) {
                // Paint the lines at the top in chunks and scroll each chunk away.
                for (int done = 0; done < added;) {
                    const int n = qMin(rows, added - done);
                    for (int r = 0; r < n; ++r) {
                        out += cup(r, 0);
                        appendRow(out, s, hist - added + done + r, pushed.data() + size_t(done + r) * size_t(cols), cols);
                    }
                    out += cup(rows - 1, 0) + QByteArray(n, '\n');
                    done += n;
                }
                // The tablet's screen now holds leftovers; repaint all of it below.
                _model.assign(size_t(rows) * size_t(cols), Character(0));
            } else {
                out += cup(rows - 1, 0) + QByteArray(added, '\n');
                _model.erase(_model.begin(), _model.begin() + qsizetype(added) * cols);
                _model.resize(size_t(rows) * size_t(cols), Character());
            }
        }

        std::vector<Character> now;
        lines(s, hist, rows, now);
        for (int r = 0; r < rows; ++r) {
            const Character *line = now.data() + size_t(r) * size_t(cols);
            if (sameLine(line, _model.data() + size_t(r) * size_t(cols), cols))
                continue;
            out += cup(r, 0);
            appendRow(out, s, hist + r, line, cols);
        }
        _model.swap(now);

        if (m != _modes) {
            appendModes(out, m, &_modes);
            if (m.cursorVisible != _modes.cursorVisible)
                out += m.cursorVisible ? "\x1b[?25h" : "\x1b[?25l";
            _modes = m;
        }
        const QPoint cursor(s->getCursorX(), s->getCursorY());
        if (!out.isEmpty() || cursor != _cursor) {
            out += cup(cursor.y(), cursor.x());
            _cursor = cursor;
        }
        if (!out.isEmpty())
            writeFrame(_sock, 'O', idPrefix(_id) + out);
    }

    QPointer<Session> _session;
    QPointer<Emulation> _emulation;
    QLocalSocket *_sock;
    quint32 _id;
    QTimer _timer;
    bool _needSnapshot = true;
    bool _dead = false;

    // What the tablet shows (as far as this tap has told it).
    Screen *_screen = nullptr;
    std::vector<Character> _model;
    int _rows = 0, _cols = 0, _hist = 0, _dropped = 0;
    QPoint _cursor;
    Modes _modes;
};

// --------------------------------------------------------------------------------------------
// One host connection.
class Connection : public QObject
{
public:
    explicit Connection(QLocalSocket *sock)
        : _sock(sock)
    {
        sock->setParent(this);
        connect(sock, &QLocalSocket::readyRead, this, &Connection::read);
        connect(sock, &QLocalSocket::disconnected, this, &QObject::deleteLater);
    }

private:
    void read()
    {
        _buffer += _sock->readAll();
        while (_buffer.size() >= 5) {
            const quint32 len = qFromBigEndian<quint32>(_buffer.constData());
            if (len < 1 || len > 16 * 1024 * 1024) {
                _sock->abort();
                return;
            }
            if (quint32(_buffer.size()) < 4 + len)
                return;
            const char type = _buffer.at(4);
            const QByteArray body = _buffer.mid(5, len - 1);
            _buffer.remove(0, 4 + len);
            handle(type, body);
        }
    }

    static Session *findSession(quint32 id)
    {
        const auto sessions = SessionManager::instance()->sessions();
        for (Session *s : sessions)
            if (quint32(s->sessionId()) == id)
                return s;
        return nullptr;
    }

    void handle(char type, const QByteArray &body)
    {
        const quint32 id = body.size() >= 4 ? qFromBigEndian<quint32>(body.constData()) : 0;
        switch (type) {
        case 'l': {
            QJsonArray list;
            const auto sessions = SessionManager::instance()->sessions();
            for (Session *s : sessions) {
                Emulation *e = s->emulation();
                Screen *scr = e ? EmulationAccess::current(e) : nullptr;
                QJsonObject o;
                o[QStringLiteral("id")] = s->sessionId();
                o[QStringLiteral("pid")] = s->processId();
                o[QStringLiteral("running")] = s->isRunning();
                o[QStringLiteral("title")] = s->title(Session::DisplayedTitleRole);
                o[QStringLiteral("profile")] = s->profile();
                o[QStringLiteral("cols")] = scr ? scr->getColumns() : 0;
                o[QStringLiteral("rows")] = scr ? scr->getLines() : 0;
                list.append(o);
            }
            QJsonObject reply;
            reply[QStringLiteral("version")] = QCoreApplication::applicationVersion();
            reply[QStringLiteral("pid")] = int(getpid());
            reply[QStringLiteral("sessions")] = list;
            writeFrame(_sock, 'L', QJsonDocument(reply).toJson(QJsonDocument::Compact));
            break;
        }
        case 'a': {
            if (_taps.contains(id))
                delete _taps.take(id);
            Session *s = findSession(id);
            if (!s || !s->emulation()) {
                writeFrame(_sock, 'X', idPrefix(id));
                break;
            }
            _taps.insert(id, new Tap(s, _sock));
            break;
        }
        case 'd':
            delete _taps.take(id);
            break;
        case 'i':
            if (Tap *t = _taps.value(id); t && !t->dead())
                t->input(body.mid(4));
            break;
        default:
            break;
        }
    }

public:
    ~Connection() override
    {
        qDeleteAll(_taps);
    }

private:
    QLocalSocket *_sock;
    QByteArray _buffer;
    QHash<quint32, Tap *> _taps;
};
} // namespace

// --------------------------------------------------------------------------------------------
class ConnpositorPlugin : public IKonsolePlugin
{
    Q_OBJECT
public:
    ConnpositorPlugin(QObject *parent, const QVariantList &args)
        : IKonsolePlugin(parent, args)
    {
        setName(QStringLiteral("Connpositor"));
        QString runtime = qEnvironmentVariable("XDG_RUNTIME_DIR");
        if (runtime.isEmpty())
            runtime = QDir::tempPath();
        const QString dir = runtime + QStringLiteral("/connpositor");
        QDir().mkpath(dir);
        ::chmod(QFile::encodeName(dir).constData(), 0700);
        // Sockets of Konsoles that were killed (no clean exit) are left behind; drop those.
        const auto stale = QDir(dir).entryList({QStringLiteral("konsole-*.sock")}, QDir::System | QDir::Files);
        for (const QString &name : stale) {
            const QString pid = name.mid(8, name.size() - 8 - 5);
            if (!QFile::exists(QStringLiteral("/proc/") + pid))
                QFile::remove(dir + QLatin1Char('/') + name);
        }
        _path = dir + QStringLiteral("/konsole-%1.sock").arg(getpid());
        QLocalServer::removeServer(_path);
        _server.setSocketOptions(QLocalServer::UserAccessOption);
        connect(&_server, &QLocalServer::newConnection, this, [this] {
            while (QLocalSocket *sock = _server.nextPendingConnection())
                new Connection(sock);
        });
        _server.listen(_path);
    }

    ~ConnpositorPlugin() override
    {
        _server.close();
        QFile::remove(_path);
    }

    void createWidgetsForMainWindow(MainWindow *) override
    {
    }
    void activeViewChanged(SessionController *, MainWindow *) override
    {
    }

private:
    QLocalServer _server;
    QString _path;
};

K_PLUGIN_CLASS_WITH_JSON(ConnpositorPlugin, "konsole_connpositor.json")

#include "connpositorplugin.moc"
