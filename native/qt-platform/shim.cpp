// Front plugin for the platform name "wayland", found before Qt's own through QT_PLUGIN_PATH
// (~/.local/lib/qt6/plugins/platforms). It uses only Qt's public plugin API, so it loads safely into
// any Qt 6 build, and decides per process:
//
//  - the Connpositor recorder (libconnpositor-qt-recorder.so, Qt's Wayland backend plus drawing
//    capture; private API) when it was built for exactly this Qt version, or else
//  - Qt's stock Wayland plugin, unchanged.
//
// Qt does not fall back to another plugin with the same name when one fails, so this one never
// fails where the stock plugin would work.
#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QLibrary>
#include <QLibraryInfo>
#include <QPluginLoader>
#include <qpa/qplatformintegration.h>
#include <qpa/qplatformintegrationplugin.h>

#include <dlfcn.h>
#include <errno.h>

namespace {

bool debug()
{
    return qEnvironmentVariableIsSet("CONNPOSITOR_QPA_DEBUG");
}

/** Whether to record in this process at all (not in the desktop shell, the lock screen, …). */
bool wanted(QString *why)
{
    if (qEnvironmentVariable("CONNPOSITOR_QPA") == QLatin1String("0")) {
        *why = QStringLiteral("CONNPOSITOR_QPA=0");
        return false;
    }
    const QString config = qEnvironmentVariable("XDG_CONFIG_HOME", QDir::homePath() + QStringLiteral("/.config"));
    if (QFile::exists(config + QStringLiteral("/connpositor/qt-plugin-disabled"))) {
        *why = QStringLiteral("~/.config/connpositor/qt-plugin-disabled exists");
        return false;
    }
    // The desktop shell, the lock screen and session services keep the stock plugin: they are not
    // shown as windows on a device, and must never be at risk.
    static const char *const deny[] = {
        "plasmashell", "kwin_wayland", "kwin_wayland_wrapper", "kwin_x11", "ksmserver", "ksplashqml",
        "kscreenlocker_greet", "startplasma-wayland", "plasma_session", "kded6", "kglobalacceld",
        "xdg-desktop-portal-kde", "polkit-kde-authentication-agent-1", "polkit-kde-auth", "org_kde_powerdevil",
        "kactivitymanagerd", "kaccess", "ksecretd", "kwalletd6", "kwalletd5", "xwaylandvideobridge",
        "plasma-browser-integration-host", "kdeconnectd", "baloorunner", "DiscoverNotifier",
        "drkonqi", "drkonqi-coredump-launcher", "sddm-greeter", "sddm-greeter-qt6", "krunner",
        "kded5", "kioworker", "kiod6", "kiod5", "kscreen_backend_launcher",
    };
    const QByteArray self = program_invocation_short_name;
    for (const char *d : deny) {
        if (self == d) {
            *why = QStringLiteral("not used in %1").arg(QLatin1String(self));
            return false;
        }
    }
    const QStringList extra = qEnvironmentVariable("CONNPOSITOR_QPA_DENY").split(QLatin1Char(','), Qt::SkipEmptyParts);
    if (extra.contains(QLatin1String(self))) {
        *why = QStringLiteral("listed in CONNPOSITOR_QPA_DENY");
        return false;
    }
    return true;
}

/** The recorder library: next to ~/.local/lib/qt6/plugins → ~/.local/lib/connpositor/. */
QString recorderPath()
{
    const QString env = qEnvironmentVariable("CONNPOSITOR_QPA_RECORDER");
    if (!env.isEmpty()) return env;
    Dl_info info {};
    if (!dladdr(reinterpret_cast<void *>(&recorderPath), &info) || !info.dli_fname) return QString();
    // <prefix>/lib/qt6/plugins/platforms/libqconnpositor.so → <prefix>/lib/connpositor/
    QDir dir = QFileInfo(QString::fromLocal8Bit(info.dli_fname)).absoluteDir();
    for (int i = 0; i < 3; ++i) dir.cdUp();
    return dir.filePath(QStringLiteral("connpositor/libconnpositor-qt-recorder.so"));
}

using CreateFn = QPlatformIntegration *(*)(const QString &);

QPlatformIntegration *createRecorder(const QString &system, QString *why)
{
    const QString path = recorderPath();
    if (path.isEmpty() || !QFile::exists(path)) {
        *why = QStringLiteral("no recorder at %1").arg(path);
        return nullptr;
    }
    // Load lazily-bound: an outdated build with a missing private symbol must fail here, before
    // any of its code runs.
    void *handle = ::dlopen(QFile::encodeName(path).constData(), RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        *why = QStringLiteral("cannot load the recorder: %1").arg(QString::fromLocal8Bit(::dlerror()));
        return nullptr;
    }
    const auto *built = static_cast<const char *>(::dlsym(handle, "connpositor_qt_version"));
    if (!built || qstrcmp(built, qVersion()) != 0) {
        *why = QStringLiteral("recorder built for Qt %1, running %2 (rebuild it)")
                   .arg(QLatin1String(built ? built : "?"), QLatin1String(qVersion()));
        ::dlclose(handle);
        return nullptr;
    }
    auto create = reinterpret_cast<CreateFn>(::dlsym(handle, "connpositor_create"));
    if (!create) {
        *why = QStringLiteral("recorder has no entry point");
        ::dlclose(handle);
        return nullptr;
    }
    return create(system); // the library stays loaded for the life of the process
}

QPlatformIntegration *createStock(const QString &system, const QStringList &params, int &argc, char **argv)
{
    const QString path = QLibraryInfo::path(QLibraryInfo::PluginsPath) + QStringLiteral("/platforms/libqwayland.so");
    QPluginLoader loader(path);
    auto *plugin = qobject_cast<QPlatformIntegrationPlugin *>(loader.instance());
    if (!plugin) {
        qWarning("connpositor: cannot load Qt's Wayland plugin %s: %s", qPrintable(path), qPrintable(loader.errorString()));
        return nullptr;
    }
    return plugin->create(system, params, argc, argv);
}

} // namespace

class ConnpositorPlatformPlugin : public QPlatformIntegrationPlugin
{
    Q_OBJECT
    Q_PLUGIN_METADATA(IID QPlatformIntegrationFactoryInterface_iid FILE "connpositor.json")
public:
    QPlatformIntegration *create(const QString &system, const QStringList &params, int &argc, char **argv) override
    {
        QString why;
        if (wanted(&why)) {
            if (QPlatformIntegration *integration = createRecorder(system, &why)) {
                if (debug()) qInfo("connpositor: recording available in this process");
                return integration;
            }
        }
        if (debug()) qInfo("connpositor: stock Wayland plugin (%s)", qPrintable(why));
        return createStock(system, params, argc, argv);
    }

    QPlatformIntegration *create(const QString &system, const QStringList &params) override
    {
        int argc = 0;
        return create(system, params, argc, nullptr);
    }
};

#include "shim.moc"
