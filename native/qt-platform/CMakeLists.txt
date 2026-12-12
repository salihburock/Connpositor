cmake_minimum_required(VERSION 3.22)
project(connpositor-qt LANGUAGES CXX)

# Two libraries:
#  - qconnpositor: the platform plugin for "wayland" that Qt finds first (QT_PLUGIN_PATH). Public
#    API only; it loads the recorder when it was built for exactly the running Qt, otherwise Qt's
#    stock Wayland plugin.
#  - connpositor-qt-recorder: Qt's own Wayland backend plus drawing capture for windows a
#    Connpositor device is showing. Uses Qt's private API: rebuilt for every Qt update (build.sh).

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)

find_package(Qt6 6.5 REQUIRED COMPONENTS Core Gui GuiPrivate WaylandClient WaylandClientPrivate)

add_library(qconnpositor MODULE shim.cpp)
target_compile_definitions(qconnpositor PRIVATE QT_NO_KEYWORDS)
# QPA plugin interface headers live in the GuiPrivate include dirs; only stable QPA symbols are used.
target_link_libraries(qconnpositor PRIVATE Qt6::Core Qt6::Gui Qt6::GuiPrivate ${CMAKE_DL_LIBS})
target_link_options(qconnpositor PRIVATE -Wl,--no-undefined)

add_library(connpositor-qt-recorder SHARED plugin.cpp recorder.cpp server.cpp)
target_compile_definitions(connpositor-qt-recorder PRIVATE QT_NO_KEYWORDS)
target_link_libraries(connpositor-qt-recorder PRIVATE
    Qt6::Core Qt6::Gui Qt6::GuiPrivate Qt6::WaylandClient Qt6::WaylandClientPrivate ${CMAKE_DL_LIBS})
target_link_options(connpositor-qt-recorder PRIVATE -Wl,--no-undefined)
set_target_properties(connpositor-qt-recorder PROPERTIES CXX_VISIBILITY_PRESET hidden)
