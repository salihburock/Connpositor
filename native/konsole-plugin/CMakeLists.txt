# Konsole plugin that lets connpositor-host mirror Konsole sessions natively.
#
# It is compiled against the headers of exactly the Konsole version that is installed and links
# to the installed libkonsoleprivate/libkonsoleapp (their soname carries the full version, so a
# Konsole update simply stops loading a stale plugin). Use build.sh, which fetches the matching
# source and configures it for the generated headers.
cmake_minimum_required(VERSION 3.20)
project(konsole_connpositorplugin CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(KONSOLE_SOURCE_DIR "" CACHE PATH "Konsole source tree of the installed version")
set(KONSOLE_BUILD_DIR "" CACHE PATH "Configured Konsole build tree (generated headers)")
set(KONSOLE_VERSION "" CACHE STRING "Installed Konsole version, e.g. 26.08.3")
set(KONSOLE_LIBDIR "/usr/lib" CACHE PATH "Where libkonsoleprivate.so.<version> is installed")
if(NOT KONSOLE_SOURCE_DIR OR NOT KONSOLE_BUILD_DIR OR NOT KONSOLE_VERSION)
    message(FATAL_ERROR "set KONSOLE_SOURCE_DIR, KONSOLE_BUILD_DIR and KONSOLE_VERSION (see build.sh)")
endif()

find_package(ECM REQUIRED NO_MODULE)
list(APPEND CMAKE_MODULE_PATH ${ECM_MODULE_PATH})
find_package(Qt6 REQUIRED COMPONENTS Core Gui Widgets Network DBus Xml PrintSupport Multimedia)
find_package(KF6 REQUIRED COMPONENTS CoreAddons Config ConfigWidgets XmlGui Notifications WindowSystem TextWidgets
    GuiAddons IconThemes Bookmarks I18n KIO NewStuff Pty DBusAddons GlobalAccel Parts Service)

configure_file(konsole_connpositor.json.in ${CMAKE_CURRENT_BINARY_DIR}/konsole_connpositor.json @ONLY)

add_library(konsole_connpositorplugin MODULE connpositorplugin.cpp)
set_target_properties(konsole_connpositorplugin PROPERTIES PREFIX "")
target_include_directories(konsole_connpositorplugin PRIVATE
    ${CMAKE_CURRENT_BINARY_DIR}
    ${KONSOLE_SOURCE_DIR}/src
    # Some headers include "../characters/…", relative to a subdirectory of src.
    ${KONSOLE_SOURCE_DIR}/src/session
    ${KONSOLE_SOURCE_DIR}/src/characters
    ${KONSOLE_BUILD_DIR}/src
    ${KONSOLE_BUILD_DIR}/src/characters
    ${KONSOLE_BUILD_DIR}/src/colorscheme
    ${KONSOLE_BUILD_DIR}/src/keyboardtranslator
    ${KONSOLE_BUILD_DIR}/src/decoders
    ${KONSOLE_BUILD_DIR}/src/containers
)
target_link_libraries(konsole_connpositorplugin PRIVATE
    ${KONSOLE_LIBDIR}/libkonsoleprivate.so.${KONSOLE_VERSION}
    ${KONSOLE_LIBDIR}/libkonsoleapp.so.${KONSOLE_VERSION}
    Qt6::Core Qt6::Gui Qt6::Widgets Qt6::Network Qt6::DBus Qt6::Xml Qt6::PrintSupport Qt6::Multimedia
    KF6::CoreAddons KF6::ConfigCore KF6::ConfigGui KF6::ConfigWidgets KF6::XmlGui KF6::Notifications KF6::WindowSystem
    KF6::TextWidgets KF6::GuiAddons KF6::IconThemes KF6::Bookmarks KF6::I18n KF6::KIOWidgets KF6::NewStuffCore
    KF6::Pty KF6::DBusAddons KF6::GlobalAccel KF6::Parts KF6::Service
    ${CMAKE_DL_LIBS}
)
# Every Konsole symbol the plugin uses must exist in the installed libraries.
target_link_options(konsole_connpositorplugin PRIVATE -Wl,--no-undefined)
