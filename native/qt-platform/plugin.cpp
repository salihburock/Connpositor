// The recorder: Qt's own Wayland backend (QWaylandIntegration) whose raster backing stores also
// record what the application draws, for connpositor-host to show on a device. Loaded by the front
// plugin (shim.cpp) only into the Qt version it was built for: it uses Qt's private API.
#include "drawn.h"
#include "recorder.h"

#include <QtWaylandClient/private/qwaylandintegration_p.h>


namespace connpositor {

class Integration : public QtWaylandClient::QWaylandIntegration
{
public:
    using QWaylandIntegration::QWaylandIntegration;

    QPlatformBackingStore *createPlatformBackingStore(QWindow *window) const override
    {
        return new RecordingBackingStore(window, display());
    }

    void initialize() override
    {
        QWaylandIntegration::initialize();
        serverStart();
    }
};

} // namespace connpositor

// Entry points for the front plugin (shim.cpp), which loads this library only into the exact Qt
// version it was built for.
extern "C" Q_DECL_EXPORT const char connpositor_qt_version[] = QT_VERSION_STR;

extern "C" Q_DECL_EXPORT QPlatformIntegration *connpositor_create(const QString &system)
{
    auto *integration = new connpositor::Integration(system);
    if (!integration->init()) {
        delete integration;
        return nullptr;
    }
    return integration;
}
