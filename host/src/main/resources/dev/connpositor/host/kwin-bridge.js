// Connpositor KWin bridge.
//
// Pushes window state to the host daemon (D-Bus `event`) and executes window
// commands it receives by long-polling the daemon (`nextCommand`), because a
// KWin script cannot export D-Bus methods of its own.

const BUS = "dev.connpositor.Host";
const PATH = "/Bridge";
const IFACE = "dev.connpositor.Bridge";
// Which time the host loaded this script (it fills it in): a reloaded script starts its seq at 1
// again, and the host must not take its events for old ones.
const LOAD = 0;

let seq = 0;
// Tracked windows and their ids (kept, because a window KWin already destroyed has none).
const tracked = new Map();
// Windows waiting for a title before they count (see interesting()).
const untitled = new Set();

function rect(g) {
    return { x: Math.round(g.x), y: Math.round(g.y), w: Math.round(g.width), h: Math.round(g.height) };
}

function send(type, payload) {
    payload.type = type;
    payload.seq = ++seq;
    payload.load = LOAD;
    callDBus(BUS, PATH, IFACE, "event", JSON.stringify(payload));
}

// Plasma panels, and popups: applet popups (Kickoff, calendar, tray), menus of any app,
// notifications. Shown on the tablet without decoration, above the normal windows.
function layer(w) {
    if (w.dock) return 1;
    if (w.appletPopup || w.popupMenu || w.dropdownMenu || w.comboBox || w.notification ||
        w.criticalNotification || (w.popupWindow && !w.tooltip && !w.onScreenDisplay)) return 2;
    return 0;
}

// Application windows: normal ones in the taskbar, and dialogs (Save As, "unsaved changes",
// preferences), tool windows and splash screens, which usually skip the taskbar. Without its
// dialogs an application looks frozen on the tablet: a modal dialog takes every click.
function appWindow(w) {
    return (w.normalWindow && !w.skipTaskbar) || w.dialog || w.utility || w.splash;
}

function interesting(w) {
    if (!w) return false;
    if (layer(w) !== 0) return true;
    // Windows without an app id and without a title are KWin/Plasma internals such as the
    // desktop-switch popup; they would otherwise flash up on the tablet (and start a stream).
    return appWindow(w) && !!(w.resourceClass || w.caption);
}

// Whether the window is on the current virtual desktop and activity, i.e. visible on the laptop's
// screen right now (unless minimized). Clients only see these windows.
function shown(w) {
    const d = workspace.currentDesktop;
    const desks = w.desktops || [];
    const onDesk = w.onAllDesktops || desks.length === 0 || !d || desks.some(x => x && x.id === d.id);
    const acts = w.activities || [];
    const onAct = acts.length === 0 || acts.indexOf(workspace.currentActivity) >= 0;
    return onDesk && onAct;
}

function info(w) {
    return {
        shown: shown(w),
        id: w.internalId.toString(),
        cls: w.resourceClass || "",
        desktopFile: w.desktopFileName || "",
        caption: w.caption || "",
        pid: w.pid,
        frame: rect(w.frameGeometry),
        client: rect(w.clientGeometry),
        minimized: !!w.minimized,
        active: w === workspace.activeWindow,
        opacity: w.opacity,
        stack: workspace.stackingOrder.indexOf(w),
        layer: layer(w),
        // An auto-hiding panel that is slid away: it still renders, but input goes past it.
        hidden: !!w.hidden,
        // What the tablet's window menu and title bar show (KWin's window operations).
        state: {
            keepAbove: !!w.keepAbove, keepBelow: !!w.keepBelow, fullScreen: !!w.fullScreen,
            maximized: w.maximizeMode === undefined ? 0 : w.maximizeMode, noBorder: !!w.noBorder,
            attention: !!w.demandsAttention, modal: !!w.modal,
            transientFor: w.transientFor && w.transientFor.internalId ? w.transientFor.internalId.toString() : "",
            skipTaskbar: !!w.skipTaskbar, closeable: w.closeable !== false, minimizable: w.minimizable !== false,
            maximizable: w.maximizable !== false, resizeable: w.resizeable !== false, fullScreenable: w.fullScreenable !== false,
            onAllDesktops: !!w.onAllDesktops, desktops: desktopIndices(w),
        },
    };
}

function desktopIndices(w) {
    const ds = workspace.desktops || [];
    const out = [];
    for (let i = 0; i < ds.length; i++) if ((w.desktops || []).some(d => d && d.id === ds[i].id)) out.push(i);
    return out;
}

function upsert(w) {
    if (!tracked.has(w)) return;
    // A window KWin destroyed without windowRemoved: drop it. One bad window must not stop the
    // others' updates (a desktop switch updates every window in one loop).
    if (!w || w.internalId === undefined || w.internalId === null) { forget(w); return; }
    try {
        send("upsert", info(w));
    } catch (e) {
        print("connpositor: upsert failed " + e);
    }
}

function forget(w) {
    const id = tracked.get(w);
    if (!tracked.delete(w)) return;
    send("removed", { id: id });
}

function upsertAll() {
    for (const w of Array.from(tracked.keys())) upsert(w);
}

function track(w) {
    if (!w || tracked.has(w)) return;
    if (!interesting(w)) {
        // A real window may get its title only after it is mapped.
        if (appWindow(w) && !w.resourceClass && !w.caption && w.captionChanged && !untitled.has(w)) {
            untitled.add(w);
            w.captionChanged.connect(() => track(w));
        }
        return;
    }
    untitled.delete(w);
    tracked.set(w, w.internalId.toString());
    const update = () => upsert(w);
    for (const sig of ["frameGeometryChanged", "captionChanged", "minimizedChanged", "opacityChanged",
                       "fullScreenChanged", "maximizedChanged", "desktopsChanged", "activitiesChanged", "hiddenChanged",
                       "keepAboveChanged", "keepBelowChanged", "demandsAttentionChanged", "noBorderChanged", "quickTileModeChanged"]) {
        if (w[sig]) w[sig].connect(update);
    }
    upsert(w);
}

function screen() {
    const s = workspace.virtualScreenSize;
    send("screen", { w: s.width, h: s.height });
}

// Virtual desktops in KWin's order and the index of the current one.
function desktops() {
    const ds = workspace.desktops || [];
    const cur = workspace.currentDesktop;
    let index = -1;
    for (let i = 0; i < ds.length; i++) if (cur && ds[i].id === cur.id) index = i;
    send("desktops", { current: index, names: ds.map(d => d.name || "") });
}

function refresh() {
    screen();
    desktops();
    for (const w of workspace.stackingOrder) track(w);
    upsertAll();
}

workspace.windowAdded.connect(track);
workspace.windowRemoved.connect(w => {
    untitled.delete(w);
    forget(w);
});
workspace.windowActivated.connect(upsertAll);
if (workspace.currentDesktopChanged) workspace.currentDesktopChanged.connect(() => { desktops(); upsertAll(); });
if (workspace.desktopsChanged) workspace.desktopsChanged.connect(desktops);
if (workspace.currentActivityChanged) workspace.currentActivityChanged.connect(upsertAll);
if (workspace.stackingOrderChanged) {
    workspace.stackingOrderChanged.connect(() => {
        const ids = workspace.stackingOrder.filter(w => tracked.has(w)).map(w => tracked.get(w));
        send("stack", { ids: ids });
    });
}
if (workspace.virtualScreenSizeChanged) workspace.virtualScreenSizeChanged.connect(screen);

function find(id) {
    for (const [w, wid] of tracked) if (wid === id) return w;
    return null;
}

function execute(cmd) {
    if (cmd.op === "refresh") { refresh(); return; }
    if (cmd.op === "showdesktop") { workspace.showingDesktop = !workspace.showingDesktop; return; }
    if (cmd.op === "desktop") {
        const ds = workspace.desktops || [];
        if (cmd.index >= 0 && cmd.index < ds.length) workspace.currentDesktop = ds[cmd.index];
        return;
    }
    const w = find(cmd.id);
    if (!w) return;
    switch (cmd.op) {
    case "activate": workspace.activeWindow = w; break;
    case "close": w.closeWindow(); break;
    case "minimize": w.minimized = true; break;
    case "unminimize": w.minimized = false; workspace.activeWindow = w; break;
    case "maximize": workspace.activeWindow = w; workspace.slotWindowMaximize(); break;
    case "set":
        // Only the window operations of KWin's menu, and only as booleans.
        if (["keepAbove", "keepBelow", "fullScreen", "noBorder", "onAllDesktops"].indexOf(cmd.prop) >= 0) w[cmd.prop] = !!cmd.value;
        upsert(w);
        break;
    case "todesktop": {
        const ds = workspace.desktops || [];
        if (cmd.index >= 0 && cmd.index < ds.length) w.desktops = [ds[cmd.index]];
        upsert(w);
        break;
    }
    case "quicktile": {
        const modes = ["Left", "Right", "Top", "Bottom", "TopLeft", "TopRight", "BottomLeft", "BottomRight"];
        if (modes.indexOf(cmd.mode) >= 0) {
            workspace.activeWindow = w;
            workspace["slotWindowQuickTile" + cmd.mode]();
        }
        break;
    }
    case "geometry":
        w.frameGeometry = { x: cmd.x, y: cmd.y, width: cmd.w, height: cmd.h };
        break;
    }
}

// KWin never calls back when the call fails (a timeout across the laptop's sleep, say), which ends
// this loop; the host then notices that no call comes and loads the script again.
function poll() {
    callDBus(BUS, PATH, IFACE, "nextCommand", reply => {
        if (reply) {
            try {
                for (const cmd of JSON.parse(reply)) execute(cmd);
            } catch (e) {
                print("connpositor: bad command " + e);
            }
        }
        poll();
    });
}

refresh();
poll();
