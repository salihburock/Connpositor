# Commercial products and platform features for per-window / per-app / semantic (non-pixel) remote display and cross-device app projection

Target idea for comparison: a KDE Plasma 6 Wayland host that classifies each window by app type and streams *structured data* (terminal text, file lists + icons + thumbnails, code-server for VS Code, DOM for browsers) to an Android tablet client that re-renders natively, with per-window video fallback, remote window management and touch.

Research date: 2026-12-07. Scope: commercial products and platform features. Open-source/academic prior art is covered by other researchers.

Legend for "closeness": High = sends app-semantic data rendered natively, per window; Medium = per-window or non-pixel, but not app-semantic; Low = full-screen pixels/video.

---

## Q1. Remote browser isolation (RBI): DOM reconstruction and vector rendering

### Takeaway
RBI is the most mature commercial category that streams *non-pixel* representations of an app. It shows three layers you can intercept: (1) pixels/video ("pixel pushing"), (2) the DOM or compositor layer tree, rebuilt as a DOM in the client browser (Menlo "Smart DOM"), and (3) the Skia draw-command stream, replayed by a WASM Skia in the client (Cloudflare NVR, from the S2 Systems acquisition). Vendors moved away from pixels for bandwidth and user-experience reasons and away from raw DOM for security and site breakage. Even so, Cloudflare still falls back to bitmaps for WebGL/3D in 2026, which supports the idea's "semantic first, video fallback" design.

### Cited Findings

**Cloudflare Browser Isolation: Network Vector Rendering (NVR)**
- Cloudflare announced that it "has purchased S2 Systems Corporation", a Seattle-area startup whose patented NVR technology is built on Chromium (post dated January 2020; price not disclosed). — [Cloudflare blog](https://blog.cloudflare.com/cloudflare-and-remote-browser-isolation/)
- Hook layer: NVR "intercepts the remote Chromium browser's Skia draw commands". The commands are tokenized, compressed and encrypted, and they are "pre-rasterization which means they are highly compact." — [Cloudflare blog](https://blog.cloudflare.com/cloudflare-and-remote-browser-isolation/)
- Client rendering: a WebAssembly library with Skia is pushed to an ordinary HTML5 browser, which caches it. The library unpacks, decrypts and "replays" the draw commands locally at near-native speed. — [Cloudflare blog](https://blog.cloudflare.com/cloudflare-and-remote-browser-isolation/)
- Cloudflare's argument against pixels: "Even when highly optimized, pushing pixels is bandwidth intensive." Against DOM reconstruction, which sanitizes HTML/CSS: "Attempting to remove malicious content or code is like washing mosquitos", and it breaks sites. — [Cloudflare blog](https://blog.cloudflare.com/cloudflare-and-remote-browser-isolation/)
- Bandwidth claim: NVR "requires less bandwidth than local browsing for most websites" (no numbers given). — [Cloudflare blog](https://blog.cloudflare.com/cloudflare-and-remote-browser-isolation/)
- 2026 status: current docs still describe NVR as sending "lightweight drawing instructions to the user's browser, rather than streaming rendered pixels or video". An April 10, 2026 changelog entry added "Canvas Remoting", which sends 2D Canvas as vector commands instead of bitmaps, with a claimed 10x bandwidth cut. WebGL/3D still uses bitmap rendering. — [Cloudflare changelog 2026-04-10](https://developers.cloudflare.com/changelog/post/2026-04-10-canvas-remoting-performance/); [Canvas remoting docs](https://developers.cloudflare.com/cloudflare-one/remote-browser-isolation/canvas-remoting/index.md)
- Known limitation: sites that use WebGL "may not function". — [Cloudflare known limitations](https://developers.cloudflare.com/cloudflare-one/remote-browser-isolation/known-limitations/)
- Assessment: per-tab browser remoting, rendered "natively" by a client-side Skia, but the data is drawing commands, not semantic content. Closeness: **Medium**. It is the strongest precedent for a "draw-command" tier between DOM and video.

**Menlo Security: DOM Mirroring, then Smart DOM / Adaptive Clientless Rendering**
- Smart DOM mirrors the page's compositor-level **Layer Tree** to the endpoint. A JavaScript thin client converts it back into a "safe DOM", and the endpoint browser's own GPU renderer draws the pixels. No active content, JS, session tokens or original data reaches the endpoint. Because it works at the compositor layer, Shadow DOM needs no special handling. — [Menlo blog: The mobile isolation era begins](https://www.menlosecurity.com/blog/the-mobile-isolation-era-begins)
- Smart DOM grew out of Menlo's earlier "DOM Mirroring" (mirroring safe DOM elements and resources). It was used first in Adaptive Clientless Rendering for desktop browsers and then extended to mobile. — [Menlo blog](https://www.menlosecurity.com/blog/the-mobile-isolation-era-begins); [Menlo Adaptive Clientless Rendering WP](https://info.menlosecurity.com/rs/281-OWV-899/images/Menlo-Adaptive-Clientless-Rendering-WP.pdf)
- Caveat: these details come mostly from Menlo's own marketing. I found no independent technical verification. — (search finding; see Menlo sources above)
- Third-party criticism of DOM reconstruction in general: it "can inadvertently strip necessary scripts or introduce rendering discrepancies". — [CrowdStrike RBI explainer](https://www.crowdstrike.com/en-au/cybersecurity-101/browser-security/remote-browser-isolation/)
- Pixel pushing's "high bandwidth requirements ... makes it near-impossible to implement for many of today's mobile devices". — [LayerX: challenges of RBI](https://layerxsecurity.com/learn/browser-isolation/challenges-of-rbi)
- Assessment: per-tab, client-native rendering of a structural representation (layer tree turned into DOM). Closeness: **Medium-High** for the idea's "browser as DOM" path.

**Ericom (now "Ericom Security by Cradlepoint", part of Ericsson)**
- Cradlepoint (Ericsson) acquired Ericom. Ericom now sits in Ericsson's Enterprise Wireless Solutions division and sells RBI as cloud or on-prem. — [Ericom overview](https://www.ericom.com/overview/); [Wikipedia: Ericom Software](https://wikipedia.com/wiki/Ericom)
- Ericom's model: the site opens in a cloud container, "all active website code remains within the cloud container", and "only safe re-rendered content" reaches the endpoint. — [Ericom Web Isolation solution brief](https://www.ericom.com/wp-content/uploads/2024/01/Solution-Brief-Web-Isolation.pdf)

**Mighty (cloud-streamed Chromium, shut down 2022)**
- Announced April 2021. It streamed an entire Chromium browser from the cloud, claimed "4K and 60 frames per second", and cost $30/month. Critics noted it "works by streaming 4K, 60 fps video to your device". — [9to5Google](https://9to5google.com/2021/04/27/mighty-browser/); [TechSpot](https://www.techspot.com/news/89498-mighty-wants-stream-cloud-powered-chrome-browser-pc.html)
- Shut down November 2022 after about 3.5 years. Founder Suhail Doshi's reasons: "Much of the web is bound by single core performance of JS"; "The headwinds of the semi conductor industry are too strong to succeed at providing enough benefit for users"; "We could improve things by 2x but not 5-10x"; "Ok business, not mass market changing." — [Michael Tsai blog quoting Doshi](https://mjtsai.com/blog/2022/11/14/sunsetting-mighty)
- Commentary blamed fast local machines (Apple M1/M2) and the $30/month price. A quoted post (Chase Lambert) lists churn causes: "networking stutters, stability issues, missing features like webcam support", and cases where it was slower than local Chrome. — [Michael Tsai blog](https://mjtsai.com/blog/2022/11/14/sunsetting-mighty)
- The company pivoted to AI image tools (Playground AI). — [HackerNoon](https://hackernoon.com/suhail-doshi-pivots-mightyapp-startup-into-playgroundai); [Browsertech Digest](https://buttondown.com/browsertech/archive/browsertech-digest-mighty-the-neobrowsers/)
- Assessment: full-window video. Closeness: **Low**. The lesson is that video streaming of a whole browser costs a lot of server money and network jitter for little benefit when the client is capable. That supports moving the rendering *to* the client.

**Hyperbeam**
- Sells an API for embedding a "virtual computer"/browser in a web app (backend session API plus frontend client). Its docs give bandwidth guidance for streaming. — [Hyperbeam FAQ](https://docs.hyperbeam.com/home/faq.md); [third-party troubleshooting blog](https://blog.send.win/hyperbeam-not-working-fix-the-embed-before-you-rebuild/?amp=1)
- Assessment: video stream of a whole remote browser. Closeness: **Low**.

### Inferences
- The RBI market has already done the same layer analysis as the target idea: video (universal, expensive), DOM/layer-tree (native rendering, but fidelity and compatibility risk), and draw commands (high fidelity, compact, but they need a renderer such as Skia/WASM on the client). The idea's "browser as DOM" tier will hit Menlo's problems (site breakage, discrepancies). A Skia/draw-command tier (Cloudflare NVR) or simply per-window video is a sensible fallback for complex pages.
- Even the best vector vendor keeps a bitmap fallback for WebGL/3D in 2026. A mixed-representation design per window, or per region, is industry practice and not a compromise.
- Mighty's failure is a *pixel-streaming business* failure (server GPU cost, little gain over fast local machines). It is not evidence against semantic remoting. For a self-hosted LAN tablet use case, those economics do not apply.

### Gaps
- Authentic8 Silo: I found no source describing its rendering method (pixels vs DOM) in this session.
- Neverinstall: I found no source confirming its current status or technology.
- Hyperbeam: no confirmation of whether it uses WebRTC specifically, or of its 2026 business status.
- Ericom: its exact rendering method ("re-rendered content": pixels, DOM, or vector?) is not stated in the sources found.

---

## Q2. Enterprise seamless app remoting (per-window, but pixel-based)

### Takeaway
All the major enterprise "published app" stacks (Microsoft RemoteApp/RAIL, Citrix HDX seamless, Omnissa Horizon published apps) are **per-window**. The server sends window *metadata* (geometry, title, icons, z-order, state), and the client builds one native local window per remote window. Window *contents* are still pixels or drawing orders. The semantic parts are bolted on as special-case "redirection" channels: Citrix Browser Content Redirection renders the web page on the client with a local Chromium engine, and Teams optimization and multimedia redirection decode and render media locally. These redirections are the closest enterprise analogues to the idea's per-app-type semantic channels.

### Cited Findings

**Microsoft RemoteApp / RAIL (MS-RDPERP), used by RDS, Azure Virtual Desktop RemoteApp and Windows 365**
- "The RAIL client ... creates one local window or notification icon for every window or notification icon running on the RAIL server. These local windows/icons ... exactly mimic the appearance of their corresponding remote windows/icons." — [MS-RDPERP Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba)
- RAIL extends RDP with "drawing orders from the server to the client describing individual windows and notification icons", so the client can match their geometry. Window contents travel over core RDP graphics. — [MS-RDPERP Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba)
- A client-to-server virtual channel carries non-keyboard/mouse window-management actions (taskbar right-click, minimize/maximize/restore-all, notification-icon interaction, remote program launch) and supports "local move/resize". — [MS-RDPERP Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba)
- The spec is still maintained (page updated 2026-07-15). — [MS-RDPERP Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba)
- AVD semantic offloads: Teams media optimization "redirects audio and video to the local client machine". If it fails, "all multimedia is processed on the virtual machine". — [Microsoft Tech Community](https://techcommunity.microsoft.com/t5/azure-virtual-desktop-blog/teams-media-optimizations-now-in-public-preview-on-azure-virtual/ba-p/3165276)
- AVD Multimedia Redirection "redirects media content from Azure Virtual Desktop to your local machine for faster processing and rendering" (Edge/Chrome, Windows client). DRM content falls back to normal playback. — [MS Learn: Multimedia redirection](https://learn.microsoft.com/azure/virtual-desktop/multimedia-redirection-intro)
- Teams optimization in RemoteApp is limited and inconsistently documented: Windows App for Windows only (one page says preview, another says VDI 1.0 only), and not supported on non-Windows endpoints. The WebRTC-based stack is being deprecated in favor of SlimCore. — [MS Learn: Teams on AVD](https://learn.microsoft.com/azure/virtual-desktop/teams-on-avd); [MS Learn: New VDI solution for Teams](https://learn.microsoft.com/microsoftteams/vdi-2)
- Assessment: per-window metadata plus pixel content, native local window management. Closeness: **Medium**. MS-RDPERP is the closest documented protocol for the idea's "remote window management" part (window list, geometry, icons, activate/minimize/move commands).

**Citrix HDX (Citrix Virtual Apps and Desktops / DaaS)**
- Seamless apps get their own window/viewport on the endpoint. "Windowed" sessions instead composite all app windows into one local window. — [Citrix Virtual Channel SDK programming guide (Windows)](https://developer-docs.citrix.com/en-us/citrix-workspace-app-for-windows/citrix-virtual-channel-sdk-for-citrix-workspace-app-for-windows/programming-guide)
- The client-side seamless driver is `vdtwin.dll` ("Seamless"). The Linux SDK exposes a function to tell whether the current viewport is in seamless app mode. — [Citrix ICA virtual channels](https://docs.citrix.com/en-us/citrix-virtual-apps-desktops/2203-ltsr/technical-overview/virtual-channels.html); [Citrix Linux VC SDK guide](https://developer-docs.citrix.com/en-us/citrix-workspace-app-for-linux/citrix-virtual-channel-sdk-for-citrix-workspace-app-for-linux/programming-guide)
- Browser Content Redirection (BCR): an "overlay web layout engine runs on the endpoint device instead of on the VDA and uses the endpoint CPU, GPU, RAM, and Network". On Windows it uses the Chromium Embedded Framework. By default the client fetches the page directly; a server-fetch mode goes through a virtual channel. On failure it renders on the VDA and remotes pixels via Thinwire, with high CPU, RAM and bandwidth cost. — [Citrix BCR docs 2407](https://docs.citrix.com/us/en/citrix-virtual-apps-desktops/2407/multimedia/browser-content-redirection.html); [Citrix Workspace app BCR](https://docs.citrix.com/en-us/citrix-workspace-app-for-windows/2402-ltsr/browser-content-redirection.html)
- BCR has a known DPI-scaling bug above 100%, and it is not supported on Workspace app LTSR 1912 and 2203.1. — [Citrix Workspace app BCR](https://docs.citrix.com/en-us/citrix-workspace-app-for-windows/2402-ltsr/browser-content-redirection.html)
- The Citrix DaaS virtual channel allow-list policy controls which custom channels can open. Third parties can add semantic channels through the Virtual Channel SDK. — [Citrix DaaS virtual channels](https://docs.citrix.com/us/en/citrix-daas/virtual-channels.html)
- Assessment: per-window pixels plus a semantic "re-render the web page on the client" channel with pixel fallback. Closeness: **Medium-High**. BCR is commercial precedent for app-type detection that triggers native client rendering, with graceful fallback to pixels.

**Omnissa (ex-VMware) Horizon published apps (Blast)**
- Linux hosts can serve published desktops and apps from instant-clone farms, with multiple sessions per app. — [Omnissa Horizon 8 release notes](https://docs.omnissa.com/horizon8-rn-V2606/Horizon8-ReleaseNotes)
- Recent additions: app-based URL redirection for the Linux Agent (links clicked in remote apps open on the client), "Isolated App Launch" (one RDSH session per launch), and Browser Content Redirection extended to published Chrome/Edge on Linux clients. The last item comes from a page marked "not an official set of Omnissa release notes", so it is unverified. — [Omnissa Horizon 8 release notes](https://docs.omnissa.com/horizon8-rn-V2506-testing/Horizon8-ReleaseNotes)
- Parallels RAS also documents support for AVD multimedia redirection. — [Parallels KB 129385](https://kb.parallels.com/nl/129385/)

### Inferences
- Enterprise vendors standardized on "per-window metadata + pixel content + opt-in semantic redirections" because it is app-agnostic. Every unmodified Win32 app works, and semantics are added only for the few high-value, high-bandwidth content types (web pages, video, Teams calls). The idea inverts the default (semantic first, video as fallback). The enterprise precedent suggests keeping the fallback robust and automatic, as BCR and Teams optimization do.
- URL redirection (Horizon, Citrix) is a cheap "semantic" trick that fits the idea's browser path: open the URL in the tablet's native browser instead of remoting the host browser.
- RAIL's message set is a ready model for the window-management sub-protocol.

### Gaps
- Citrix HDX seamless: I found no documentation of the exact seamless window-info wire format (the equivalent of RAIL window orders) in this session.
- Amazon AppStream 2.0 / WorkSpaces (NICE DCV), Parallels RAS native protocol, NoMachine, Teradici/HP Anyware (PCoIP), Parsec, Splashtop, Chrome Remote Desktop: no sources gathered in this session. They are generally understood to be full-desktop or per-app video/pixel codecs, but that is unverified here.

---

## Q3. Cross-device projection (phone/tablet/PC ecosystems)

### Takeaway
Consumer cross-device features split cleanly into two kinds. (a) **Pixel/video projection** of one app or a whole screen: Phone Link app streaming, iPhone Mirroring, Sidecar, Huawei Multi-screen Collaboration windows, and the now-dead Samsung DeX for PC. (b) **State/data handoff**, where the app runs natively on the target and only state moves: Apple Handoff (NSUserActivity), HarmonyOS app continuation, and Huawei's "open phone file in PC app". None of the shipping products found re-renders a *foreign* app's UI natively from structured data. Native rendering on the target only happens when the same developer's app exists on both devices.

### Cited Findings

**Microsoft Phone Link (Link to Windows) app streaming**
- Apps "run from your Android device" and Phone Link mirrors them to the PC over Wi-Fi (same network, paired). Requires Android 10+ (Android 11 for multiple apps). Apps that block casting do not work. — [Microsoft Support: Use apps from your Android device on your PC](https://support.microsoft.com/en-US/Windows/Apps/mobileapps/use-apps-from-your-android-device-on-your-pc)
- Microsoft moved to Android's **Companion App Streaming API** (also used by ChromeOS Phone Hub), with "Always allow / Only this time / Don't allow" consent after Android 14 required a prompt each time. — [Windows Central](https://www.windowscentral.com/software-apps/streaming-apps-from-your-phone-to-your-windows-11-pc-just-got-easier-if-youre-lucky-enough-to-have-the-right-phone)
- Assessment: per-app windows, video stream of each phone app. Closeness: **Low-Medium**. It is a per-window projection, but pixels only.

**Samsung DeX for PC / Link to Windows**
- DeX for PC (Windows app) "is no longer supported on Galaxy devices running One UI 7 or later". Samsung points users to Microsoft's Link to Windows, which lacks full-screen mode, USB connection and the Android desktop on the PC. — [Samsung support (AU)](https://www.samsung.com/au/support/apps-services/changes-to-the-way-you-connect-samsung-galaxy-mobile-devices-to-pcs/); [Thurrott](https://www.thurrott.com/?p=313957)
- DeX itself continues for TVs and monitors. Low usage is the suspected reason for dropping the Windows app. — [Android Authority](https://www.androidauthority.com/samsung-dex-support-ends-3504306/); [Yahoo Tech](https://tech.yahoo.com/computing/articles/samsung-dex-windows-dead-220644193.html)

**Apple: iPhone Mirroring, Sidecar, Universal Control, Handoff**
- iPhone Mirroring: iPhone video plays in the Mirroring window, audio goes through the Mac, camera/mic are unavailable, and it is unavailable in the EU. — [Apple Support 120421](https://support.apple.com/120421)
- A third-party explainer says apps keep running on the phone and only compressed video plus input events cross (Bluetooth for discovery, Wi-Fi for video). This is not confirmed by Apple docs. — [webiano knowledge base](https://webiano.digital/knowledge-base/macos/continuity-icloud/iphone-mirroring/)
- Sidecar makes an iPad a second display that extends or mirrors the Mac desktop, plus Pencil input. Universal Control shares only keyboard/mouse between Mac and iPad (no display remoting). — [Apple Continuity features](https://support.apple.com/en-ca/102418); [Apple Mac Help](https://support.apple.com/en-sg/guide/mac-help/mchl1d734309)
- Handoff (state transfer, not pixels): an `NSUserActivity` carries resumable state in `userInfo` (Foundation types only: NSString, NSNumber, NSData, NSURL, ...). The target app must declare the activity type in `NSUserActivityTypes` and share the source app's Team ID. The app then reconstructs its own native UI. — [Apple: About Handoff](https://developer.apple.com/library/ios/documentation/UserExperience/Conceptual/Handoff/HandoffFundamentals/HandoffFundamentals.html); [Apple: NSUserActivity](https://developer.apple.com/documentation/foundation/nsuseractivity.md)
- Assessment: Mirroring and Sidecar are **Low** (video). Handoff is **High** on the "native rendering from data" axis, but it needs a cooperating app on both ends. It is not a generic remoting system.

**Huawei Multi-screen Collaboration / HarmonyOS "Super Device" and app continuation**
- Multi-screen Collaboration shows phone apps as windows on a Huawei PC: up to three independent app windows, plus a "Landscape Window" mode for supported apps (not over USB). PC keyboard and mouse control the apps, and copy/paste works. — [Huawei support: multiple apps](https://consumer.huawei.com/en/support/content/en-us15894557); [Huawei support: Landscape Window](https://consumer.huawei.com/en/support/content/en-us15928276)
- A semantic-ish path: files opened from the phone's Files or Email apps open "directly on your PC" in PC apps for viewing and editing. The data is handed to a native app rather than projected. It works only between Huawei devices. — [Huawei support: Access phone apps and files](https://consumer.huawei.com/en/support/content/en-us15964997/); [Huawei Share](https://consumer.huawei.com/en/support/huaweishare/)
- HarmonyOS developer docs describe cross-device "hopping"/continuation, e.g. a CollaborationService component for continuing an editing page on another device, and remote capability invocation (calling another device's camera, gallery or scanner and returning the result). These are state and capability transfer, not remote UI rendering. — [Huawei developer: bpta-continue](https://developer.huawei.com/consumer/cn/doc/doccenter-multi-device/bpta-continue); [Huawei best practices: content creation](https://developer.huawei.com/consumer/en/doc/best-practices/bpta-content-creation)
- A Huawei patent describes point-to-point migration of a *UI component* between devices over a distributed service with no central server. It is a patent, not a confirmed shipping feature. — [US12047445B2](https://patents.google.com/patent/US12047445)
- HarmonyOS cross-device features rest on distributed data management, a Distributed Scheduler that starts and migrates apps across devices, and device virtualization. OpenHarmony supplies only basic distributed interfaces; vendors build the cross-device features themselves. Mirrored and extended screen projection are listed as OpenHarmony capabilities. — [Wikipedia: OpenHarmony](https://en.wikipedia.org/wiki/OpenHarmony); [Harmony-developers.com](https://www.harmony-developers.com/p/differences-and-commonalities-between); [Baidu wiki: OpenHarmony](https://baike.baidu.com/en/item/OpenHarmony/1469227)
- Warning: several dev.to posts claim HarmonyOS distributed rendering APIs (`@DistributedShared`, `@DistributedState`) and sub-10 ms cross-device rendering. These could not be verified against official docs and may be AI-generated or wrong. — e.g. [dev.to post](https://dev.to/xun_wang_6384a403f9817c2/harmonyos-next-distributed-runtime-revealing-seamless-synergy-across-devices-5440)
- Assessment: the PC app windows are per-app projection (very likely video; the mechanism is not documented in the sources found). App continuation is native-on-target state migration. The "same ArkUI app on both devices" model is closest to "native re-render", but it needs HarmonyOS apps on both ends. Closeness: **Medium** (concept), **Low** (applicability to a Linux host).

**Google: Cross Device SDK, ChromeOS Phone Hub / app streaming**
- Google's Cross Device SDK page still calls it a "Developer Preview". It says it is open source and will reach non-Android surfaces (ChromeOS, Windows, iOS). I found no deprecation notice. — [Android Developers: Cross device SDK](https://developer.android.com/guide/topics/connectivity/cross-device-sdk/overview)
- ChromeOS Phone Hub and app streaming run through "translation layers and secure containers", which made the features "incredibly complex to maintain" (Chrome Unboxed commentary). Google's new "Googlebook" support page lists access to apps started on the phone. — [Chrome Unboxed](https://chromeunboxed.com/why-i-cannot-wait-for-better-together-features-on-googlebook-this-fall/); [Google support: cross-device services on Googlebook](https://support.google.com/chrome/answer/16945063?hl=en-PT)
- Phone Link and ChromeOS app streaming share Android's Companion App Streaming API (see the Phone Link entry). — [Windows Central](https://www.windowscentral.com/software-apps/streaming-apps-from-your-phone-to-your-windows-11-pc-just-got-easier-if-youre-lucky-enough-to-have-the-right-phone)

### Inferences
- The industry-wide pattern: **generic remoting = pixels; native rendering = same app installed on both sides plus state sync** (Handoff, HarmonyOS continuation). The idea sits between the two: generic host apps, but app-type-specific *client renderers* (terminal emulator, file browser, code-server webview, browser) that the idea's author writes once per app *category*. No commercial product found does this for arbitrary desktop apps. That gap is the idea's novelty.
- Huawei's "open the phone's file in a PC-native app" and Horizon/Citrix URL redirection are the closest shipping examples of the idea's file-manager and browser paths: they hand off a *resource* (file, URL) rather than the UI.
- The Phone Link and Samsung history shows these per-app video projections are fragile commercially (DeX for PC killed for low usage, Android 14 consent friction, apps blocking casting).

### Gaps
- Huawei Multi-screen Collaboration transport: no official source found confirming video encoding vs. distributed UI rendering for the PC windows.
- HarmonyOS "distributed UI" / remote ArkUI rendering: no official doc found showing that one device renders another device's ArkUI natively. The official app-continuation overview URL returned HTTP 503 during this session.
- Samsung Multi Control, Spacedesk, Duet Display, Luna Display, Splashtop, Parsec, Chrome Remote Desktop: no sources gathered in this session. They are believed to be full-screen video/second-display products, but that is unverified here.
- Google Cross Device SDK: whether it is still maintained in late 2026 is unclear (the page still reads "Developer Preview").

---

## Q4. Products using accessibility/UI-automation trees or app-specific data channels to render remote apps natively

### Takeaway
I found no commercial remote-display product that walks an OS accessibility tree (UIA / AT-SPI / Android AccessibilityNodeInfo) and re-renders remote windows natively. Commercial "semantic" remoting happens only through (a) app- or content-specific redirection channels (Citrix BCR, AVD multimedia redirection, Teams optimization, URL redirection) and (b) cooperative app-state transfer APIs (Apple Handoff, HarmonyOS continuation). Menlo's layer-tree-to-DOM and Cloudflare's Skia replay are the only generic "re-render natively from structure" systems found, and both are limited to browsers.

### Cited Findings
- Citrix BCR: client-side Chromium renders the actual web page; the server only coordinates. — [Citrix BCR docs](https://docs.citrix.com/us/en/citrix-virtual-apps-desktops/2407/multimedia/browser-content-redirection.html)
- AVD multimedia redirection and Teams optimization: media decoded and rendered on the client. — [MS Learn MMR](https://learn.microsoft.com/azure/virtual-desktop/multimedia-redirection-intro); [MS Tech Community](https://techcommunity.microsoft.com/t5/azure-virtual-desktop-blog/teams-media-optimizations-now-in-public-preview-on-azure-virtual/ba-p/3165276)
- Horizon Linux Agent URL redirection: URLs clicked in remote apps open on the client. — [Omnissa Horizon 8 release notes](https://docs.omnissa.com/horizon8-rn-V2606/Horizon8-ReleaseNotes)
- Apple Handoff: structured state (`userInfo`) is transferred and the native app re-renders. — [Apple: About Handoff](https://developer.apple.com/library/ios/documentation/UserExperience/Conceptual/Handoff/HandoffFundamentals/HandoffFundamentals.html)
- Menlo Smart DOM: the compositor layer tree is mirrored and rebuilt as DOM in the client browser. — [Menlo blog](https://www.menlosecurity.com/blog/the-mobile-isolation-era-begins)
- Cloudflare NVR: Skia draw commands are replayed by WASM Skia on the client. — [Cloudflare blog](https://blog.cloudflare.com/cloudflare-and-remote-browser-isolation/)

### Inferences
- An accessibility-tree-based generic re-renderer would have no commercial precedent found here. That is either white space or a sign of the known difficulty (incomplete a11y trees, custom-drawn widgets). The idea's per-app-type adapters (PTY text for terminals, filesystem API for the file manager, code-server for VS Code) avoid relying on a11y trees and mirror the enterprise "redirect the content, not the UI" approach.

### Gaps
- Microsoft Phone Link notifications/messages sync (data, not pixels) and the Windows App SDK cross-device features were not researched in this session.
- Patents on accessibility-tree-based remote rendering were not searched.

---

## Q5. Lessons: why vendors chose pixels/video vs semantic; failures and shutdowns

### Takeaway
Pixels win commercially because they are app-agnostic and good enough. Semantic or structured approaches survive only where bandwidth, security or UX gains are large and the content type is narrow and standardized (web pages, media, calls). Shutdowns (Mighty, Samsung DeX for PC) came from economics or low usage, not from technical failure of the remoting layer.

### Cited Findings
- Pixel pushing is bandwidth-intensive even when optimized; DOM sanitization leaves attack surface and breaks sites (Cloudflare's rationale for draw commands). — [Cloudflare blog](https://blog.cloudflare.com/cloudflare-and-remote-browser-isolation/)
- Pixel pushing is near-impossible on many mobile devices because of bandwidth. — [LayerX](https://layerxsecurity.com/learn/browser-isolation/challenges-of-rbi)
- DOM reconstruction can strip needed scripts or create rendering discrepancies. — [CrowdStrike](https://www.crowdstrike.com/en-au/cybersecurity-101/browser-security/remote-browser-isolation/)
- Vector rendering still falls back to bitmaps for WebGL/3D (2026). — [Cloudflare changelog](https://developers.cloudflare.com/changelog/post/2026-04-10-canvas-remoting-performance/)
- Citrix BCR falls back to server rendering plus Thinwire pixels, at high resource cost. Teams optimization falls back to server-side media processing. — [Citrix BCR](https://docs.citrix.com/us/en/citrix-virtual-apps-desktops/2407/multimedia/browser-content-redirection.html); [MS Tech Community](https://techcommunity.microsoft.com/t5/azure-virtual-desktop-blog/teams-media-optimizations-now-in-public-preview-on-azure-virtual/ba-p/3165276)
- Mighty shut down because the gains were capped at about 2x ("not 5-10x"), the market was not mass, and semiconductor trends worked against it; users churned over network stutter and missing features. — [Michael Tsai blog](https://mjtsai.com/blog/2022/11/14/sunsetting-mighty)
- Samsung DeX for PC was discontinued with One UI 7 (low usage suspected) in favor of Microsoft Link to Windows. — [Samsung support](https://www.samsung.com/au/support/apps-services/changes-to-the-way-you-connect-samsung-galaxy-mobile-devices-to-pcs/); [Android Authority](https://www.androidauthority.com/samsung-dex-support-ends-3504306/)
- ChromeOS cross-device features were described as "incredibly complex to maintain" because of translation layers. — [Chrome Unboxed](https://chromeunboxed.com/why-i-cannot-wait-for-better-together-features-on-googlebook-this-fall/)
- Citrix BCR has DPI-scaling bugs and missing LTSR support, which shows the maintenance cost of client-side renderers. — [Citrix Workspace app BCR](https://docs.citrix.com/en-us/citrix-workspace-app-for-windows/2402-ltsr/browser-content-redirection.html)

### Inferences
- Lessons for the target idea:
  1. Every semantic channel in commercial products has an automatic pixel fallback. The idea's per-window video fallback is essential, not optional.
  2. Keep semantic channels for narrow, standardized content where the gain is large: terminal text (huge bandwidth and readability gain on a tablet), file listings, web (URL/DOM), code-server (already a web app).
  3. Client-side renderers are a long-term maintenance burden (Citrix BCR DPI bugs, Menlo discrepancies, ChromeOS complexity). Reusing existing native or web renderers (an Android terminal emulator, a WebView for code-server) is cheaper than inventing new ones.
  4. Window-management metadata (RAIL-style: create/destroy, geometry, title, icon, activate, minimize) is a solved, documented problem worth copying.
  5. The single-user, LAN, self-hosted setting removes the economics that killed Mighty (cloud GPU cost per user).

### Gaps
- No vendor post-mortem found that explicitly weighs "semantic app remoting" against pixels as a strategic decision (e.g., why Microsoft never shipped UIA-based remoting). Such reasoning is not publicly documented in the sources found.
- No quantitative bandwidth comparisons (NVR vs pixels) with numbers were found apart from Cloudflare's "10x" Canvas Remoting claim.
