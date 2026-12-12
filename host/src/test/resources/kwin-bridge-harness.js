// Runs kwin-bridge.js the way KWin would, with a made-up workspace (no KWin, no D-Bus).
// Usage: node kwin-bridge-harness.js <kwin-bridge.js> <commands JSON>; prints what the script did.
const fs = require("fs");
const vm = require("vm");
const signal = () => { const fns = []; return { connect: f => fns.push(f), fire: (...a) => fns.forEach(f => f(...a)) }; };
const desktops = [{ id: "d1", name: "Main" }, { id: "d2", name: "Work" }];
function win(id, extra) {
    const w = Object.assign({
        internalId: { toString: () => id }, resourceClass: "org.kde.kate", caption: "notes.txt", desktopFileName: "org.kde.kate",
        pid: 42, normalWindow: true, skipTaskbar: false, frameGeometry: { x: 10, y: 20, width: 800, height: 600 },
        clientGeometry: { x: 10, y: 50, width: 800, height: 570 }, minimized: false, opacity: 1, desktops: [desktops[0]],
        activities: [], keepAbove: false, keepBelow: false, fullScreen: false, noBorder: false, demandsAttention: false,
        modal: false, maximizeMode: 0, closeable: true, minimizable: true, maximizable: true, resizeable: true, fullScreenable: true,
    }, extra);
    for (const s of ["frameGeometryChanged", "captionChanged", "minimizedChanged", "opacityChanged", "fullScreenChanged",
                     "maximizedChanged", "desktopsChanged", "activitiesChanged", "hiddenChanged", "keepAboveChanged",
                     "keepBelowChanged", "demandsAttentionChanged", "noBorderChanged", "quickTileModeChanged", "captionChanged"]) w[s] = signal();
    return w;
}
const main = win("w1");
const dialog = win("w2", { normalWindow: false, dialog: true, skipTaskbar: true, caption: "Save As", modal: true, transientFor: main, keepAbove: true });
const tiled = [];
const workspace = {
    desktops, currentDesktop: desktops[0], currentActivity: "", stackingOrder: [main, dialog], activeWindow: null,
    virtualScreenSize: { width: 2560, height: 1440 },
    windowAdded: signal(), windowRemoved: signal(), windowActivated: signal(), currentDesktopChanged: signal(),
    desktopsChanged: signal(), currentActivityChanged: signal(), stackingOrderChanged: signal(), virtualScreenSizeChanged: signal(),
};
for (const m of ["Left", "Right", "Top", "Bottom", "TopLeft", "TopRight", "BottomLeft", "BottomRight"])
    workspace["slotWindowQuickTile" + m] = () => tiled.push(m + ":" + (workspace.activeWindow && workspace.activeWindow.internalId.toString()));
const events = [];
let commands = process.argv[3];
global.workspace = workspace;
global.print = () => {};
global.callDBus = (bus, path, iface, method, arg) => {
    if (method === "event") events.push(JSON.parse(arg));
    if (method === "nextCommand" && typeof arg === "function" && commands) { const c = commands; commands = null; arg(c); }
};
vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));
console.log(JSON.stringify({
    events: events.filter(e => e.type === "upsert"),
    main: { keepAbove: main.keepAbove, fullScreen: main.fullScreen, desktops: main.desktops.map(d => d.id), evil: main.evil },
    tiled,
}));
