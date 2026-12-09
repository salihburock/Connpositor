# Academic and Classic-Protocol Prior Art for Semantic / Structured Remote Display

Scope: research systems and classic protocols that send something higher-level than a pixel stream (drawing commands, glyphs, widget/accessibility trees, DOM, per-window metadata) and re-render on the client. Each one is compared against the target design: a KDE Plasma 6 Wayland/KWin host that classifies each window by app type and sends structured data that an Android tablet client renders natively, with per-window video for unknown apps, remote window management and touch input. Status is as of December 2026.

Method note: the THINC (SOSP'05), Lai & Nieh (TOCS'06) and Mosh papers were downloaded and read in full text. The Packard & Gettys (USENIX'03) paper was read in HTML. The other entries rely on official specs, project pages or abstracts, as noted.

---

## Q1. Academic systems: THINC, SLIM/Sun Ray, semantic/UI/widget/accessibility-tree remoting, migratory and distributed UIs, remote DOM, mobile thin clients

### Takeaway
The academic thin-client line (SLIM → THINC → pTHINC) deliberately moved away from high-level application commands to a small set of low-level 2D primitives at the display-driver layer, and measured this as faster than both pixel-only and high-level approaches. Truly semantic remoting appears in three separate lines of work:
- **Accessibility-tree remoting (Sinter, 2016).** The closest research analogue to "re-render natively on the client".
- **Model-based migratory/distributed UIs** (Paternò/CNR-ISTI, CAMELEON-RT, Melchior/Vanderdonckt). These require apps built on UI models and are not transparent to existing apps.
- **Mobile app/UI distribution** (Flux 2015, FLUID 2019). These split or migrate Android UI objects between devices.

None of them matches the target's "per-window app-type detection plus a per-type native renderer plus video fallback" hybrid.

### Cited Findings

**THINC (Columbia, SOSP 2005; active as research ~2004–2010; now dead)**
- Paper: "THINC: A Virtual Display Architecture for Thin-Client Computing", by Ricardo A. Baratto, Leonard N. Kim and Jason Nieh, SOSP'05, Brighton, October 2005 — [SOSP'05 PDF](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)
- **Layer and design.** THINC adds "a simple virtual display driver that intercepts drawing commands at the device layer, packetizes them, and sends them over the network to a client". It deliberately sits below the window system / toolkit and above the framebuffer — [SOSP'05 PDF](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)
- **Wire command set: only five 2D primitives.**
  - RAW: display raw pixel data.
  - COPY: copy a framebuffer area.
  - SFILL: solid fill.
  - PFILL: tile a pattern.
  - BITMAP: fill using a 1-bit stipple. Text drawing is expressed through these fills and bitmaps.
  - The set was modelled on Sun Ray's command set — [SOSP'05 PDF](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)
- **Semantic-preserving optimizations.**
  - Offscreen-drawing awareness: THINC queues commands per offscreen region and replays only the relevant commands when offscreen content is copied onscreen, instead of reducing it to pixels.
  - Shortest-command-first scheduling, non-blocking delivery, native YUV video streams for client-side colour conversion and scaling, and server-side resizing for small screens.
  - Source: [SOSP'05 PDF](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf); [THINC project page](https://systems.cs.columbia.edu/projects/thinc/)
- **Results against Citrix ICA, RDP, GoToMyPC, X, NX, VNC and Sun Ray.**
  - Up to 4.8× faster web page loads.
  - THINC beat Sun Ray by 22% (LAN) and 16% (WAN). The authors attribute this to Sun Ray lacking offscreen translation, so it "lacks semantic information originally present in the application display commands and must attempt to translate back into its protocol from raw pixel data".
  - THINC was faster than VNC on LAN "while sending almost half the data".
  - THINC was "faster than a high-level encoding approach as embodied by NX, even on non-image content".
  - On pages made mostly of one large image, THINC lost to Sun Ray, VNC and NX, because it "resorted primarily to its RAW encoding… given the lack of additional semantic information".
  - Source: [SOSP'05 PDF](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)
- **Authors' critique of X-style high-level remoting.**
  - Tight UI/app coupling forces continuous synchronization, which "causes substantial interactive performance degradation" on high-latency WANs.
  - High-level commands "in practice turns out to be not very bandwidth efficient".
  - The client-side window server is large and costly to maintain.
  - Clients become obsolete as UIs get richer ("as X-based terminals did when web browsers came out").
  - Display state held on the client hurts mobility.
  - Source: [SOSP'05 PDF](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)
- THINC source code was released under the GPL for Linux and a Windows 2003 server — [THINC project page](https://systems.cs.columbia.edu/projects/thinc/)
- **pTHINC (WWW 2006).** A PDA variant that "virtualizes and resizes the display on the server" for handheld screens. This is early mobile thin-client research — [pTHINC paper](https://archives.iw3c2.org/www2006/programme/files/xhtml/52/paper.html)
- Baratto's dissertation extends THINC into a general virtual-display architecture, including continuous desktop recording — [Columbia dissertation](https://academiccommons.columbia.edu/doi/10.7916/D8377GQ7)

**SLIM / Sun Ray (Stanford + Sun Labs, 1999; Sun Ray product line later discontinued by Oracle)**
- **Paper and design.** "The Interactive Performance of SLIM: a Stateless, Thin-Client Architecture", by Brian K. Schmidt, Monica S. Lam (Stanford) and J. Duane Northcutt (Sun Labs). SLIM stands for "Stateless, Low-level Interface Machine". Consoles hold only transient cached state such as framebuffer contents; servers hold the true state — [paper PDF (typeset.io mirror)](https://typeset.io/pdf/the-interactive-performance-of-slim-a-stateless-thin-client-4s3aiaojtj.pdf)
- **Findings.** The pixel-level encoding needs modest network resources ("as little as a 1Mbps home connection"). Interactive performance was noticeably worse than a local workstation even on a fast LAN — [paper PDF](https://typeset.io/pdf/the-interactive-performance-of-slim-a-stateless-thin-client-4s3aiaojtj.pdf)
- **Command set.** Sun Ray uses "simpler 2D drawing primitives", and THINC copied a similar command set. Sun Ray intercepts application commands with a customised X server and sometimes must reduce commands to pixels and then sample them to choose primitives — [THINC SOSP'05](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)

**Sinter: accessibility-tree remote UI (Stony Brook/UNC, EuroSys 2016 + ASSETS 2016; alpha, dormant)**
- **Paper.** "Sinter: Low-Bandwidth Remote Access for the Visually-Impaired", by Syed Masum Billah, Donald E. Porter and I.V. Ramakrishnan, EuroSys 2016 — [Penn State record](https://pure.psu.edu/en/publications/sinter-low-bandwidth-remote-access-for-the-visually-impaired/); [researchr](https://researchr.org/publication/BillahPR16)
- **Architecture.**
  - A remote-side scraper reads platform accessibility APIs and builds a UI model. It converts the model into an intermediate representation, "a generic XML".
  - A client-side proxy turns the IR into native widgets that the local screen reader can use.
  - The proxy sends keystrokes and other input back. The scraper sends incremental UI changes.
  - Source: [ASSETS'16 paper (PMC)](https://pmc.ncbi.nlm.nih.gov/articles/PMC5536099)
- **APIs and apps.**
  - APIs named: Windows MSAA and UI Automation; Apple Accessibility on Mac; GNOME ATK/AT-SPI listed for Linux.
  - Windows apps used from a Mac client: Word, Calculator, Explorer, regedit, the command line.
  - Mac apps used from Windows: Mail, HandBrake, Messages, Calculator, Contacts.
  - Source: [ASSETS'16 paper (PMC)](https://pmc.ncbi.nlm.nih.gov/articles/PMC5536099)
- **Claims and evaluation.**
  - Low bandwidth and latency low enough for practical use, even over slow links — [Penn State record](https://pure.psu.edu/en/publications/sinter-low-bandwidth-remote-access-for-the-visually-impaired/)
  - A preliminary study with 21 blind participants gave a SUS score of about 78. The IR is "sufficiently expressive" only for a majority of standard element types — [ASSETS'16 (PMC)](https://pmc.ncbi.nlm.nih.gov/articles/PMC5536099)
- **Code status.**
  - The code is on GitHub with `windowscraper`/`osxscraper` and a native proxy.
  - Supported directions: Windows↔Windows, Windows→Mac, Mac↔Mac, Mac→Windows.
  - The README calls it "alpha software" and says it plans to become an RDP plug-in.
  - Dual GPL/commercial licence. About 143 commits and 3 stars.
  - Source: [oscarlab/sinter GitHub](https://github.com/oscarlab/sinter)

**Prefab: pixel-based reverse engineering of UI structure (UW, CHI 2010/2011)**
- **What it does.** Prefab recovers widget structure from raw pixels by identifying "pre-fabricated" interface units and modelling their relations. This lets new behaviours be added to existing apps without their cooperation — [dblp](https://dblp.org/rec/conf/chi/DixonF10.html); [researchr](https://researchr.org/publication/DixonF10)
- The CHI 2011 follow-up does real-time interpretation of interface content and hierarchy from pixels — [CHI 2011 PDF](https://homes.cs.washington.edu/~jfogarty/publications/chi2011.pdf)
- Relevance to the target: this is the "semantic from pixels" direction, an option for unknown apps that expose no accessibility tree.

**Migratory and distributed UIs (HCI/model-based-UI community, 1995–2020)**
- **Bharat & Cardelli, "Migratory Applications" (UIST 1995).** User-interface programs move between machines with their UI state intact, and the mechanism can also checkpoint to a file — [UIST'95 abstract](https://uist.acm.org/uist1995/abstracts/Bharat2.html); [DEC SRC RR-138](https://ftp.mirrorservice.org/sites/www.bitsavers.org/pdf/dec/tech_reports/SRC-RR-138.pdf)
- **CNR-ISTI (Paternò et al.).**
  - Device-aware runtime migration of web applications, using a migration/proxy server that generates target-device UIs.
  - Model-based tools: TERESA, and later MARIA models used at runtime, with state mapping during migration.
  - Sources: [Bandelloni & Paternò 2003 PDF](https://openportal.isti.cnr.it/data/2003/160152/2003_160152.pdf); [Ghiani/Paternò/Santoro W3C MBUI slides](https://w3.org/2010/02/mbui/slides/santoro.pdf)
- **Paternò 2020 design-space survey.** Compares responsive, cross-device, distributed and migratory UIs — [2020 preprint](https://openportal.isti.cnr.it/data/2020/405862/2020_%20405862.preprint.pdf)
- **Reference models.** CAMELEON-RT is a reference model for runtime infrastructure for distributed/migratable UIs. Melchior, Vanderdonckt and Van Roy propose model-based DUIs distributed across user, device, platform and environment — [UCLouvain document](https://research.dial.uclouvain.be/bitstreams/14fb590e-e58c-4e1b-88be-544234be2237/download) (cited via search summary; not read in full)

**Mobile UI distribution and migration**
- **Flux (Columbia + IBM, EuroSys 2015).**
  - Migrates unmodified Android apps between phone and tablet using Selective Record/Adaptive Replay plus Checkpoint/Restore in Android (CRIA).
  - Handles apps with 3D-accelerated graphics and is "fast enough for interactive use".
  - Source: [Flux PDF](https://www.cs.columbia.edu/~nieh/pubs/eurosys2015_flux.pdf); [project page](https://systems.cs.columbia.edu/projects/flux/)
- **FLUID (KAIST/Stony Brook, MobiCom 2019).**
  - Migrates or replicates individual UI objects of one unmodified Android app across devices.
  - It analyzes which UI state each object needs, deploys only that state, forwards function calls and syncs replicated objects. Tested on 20 apps.
  - FLUID-XP (MobiCom 2021) extends this to heterogeneous platforms.
  - Source: [FLUID PDF](https://steveyko.github.io/assets/pdf/fluid-mobicom19.pdf); [SKKU record](https://pure.skku.edu/en/publications/fluid-xp-flexible-user-interface-distribution-for-cross-platform-/)
- M2 (MobiSys 2019) extends the idea to multi-mobile computing across devices — [M2 PDF](https://www.cs.columbia.edu/~alduaij/pubs/m2-mobisys2019.pdf)

**Remote DOM / split browsers**
- **Shandian (UW, NSDI 2016).**
  - A proxy loads a page up to the load event and sends the resulting state to a lightly modified Chrome client.
  - The paper contrasts this with Opera Mini and Amazon Silk, which are also split browsers but divide rendering differently.
  - Source: [Shandian PDF](https://syslab.cs.washington.edu/papers/shandian-nsdi16.pdf); [USENIX page](https://www.usenix.org/conference/nsdi16/technical-sessions/presentation/wang); [Morning Paper review](https://blog.acolyer.org/2016/03/28/speeding-up-web-page-loads-with-shandian/)
- **Split-browser architecture (Columbia, 2012).** — [split_browser.pdf](https://www.cs.columbia.edu/~angelos/Papers/2012/split_browser.pdf)
- W3C Cloud Browser TF taxonomy of cloud vs. split browsers, including transforming proxies such as Opera Mini — [W3C wiki](https://www.w3.org/2011/webtv/wiki/Main_Page/Cloud_Browser_TF/cloud_browser_vs_split_browser)
- **Chromium Blimp (Google, about 2015–2016; experimental, abandoned).**
  - An "experimental project for building Chromium as a thin client".
  - The engine serialized compositor layer-tree updates as protobufs over a "remote proto channel". The client ran a remote-client `LayerTreeHost` and re-rasterized locally (`--use-remote-compositing`).
  - This is compositor-level structured remoting of a browser.
  - Sources: [blimp_remote_compositor_bridge.cc](https://chromium.googlesource.com/chromium/src/+/69b378ee1/blimp/engine/renderer/blimp_remote_compositor_bridge.cc); [Running Blimp doc](https://chromium.googlesource.com/chromium/src/+/90d4ea3d/blimp/docs/running.md)

**Consumer-electronics remote-UI standards**
- **CEA-2014 (Web4CE, UPnP Remote UI).** The server sends CE-HTML (an XHTML profile) pages that the client renders; SVG is also covered — [W3C HNTF CEA-2014 overview](https://www.w3.org/2011/webtv/wiki/HNTF/Home_Network_TF_Discussions/CEA-2014_Overview); [ANSI preview](https://webstore.ansi.org/preview-pages/CEA/preview_CEA+2014-A+Final+2013.pdf)
- **RVU (DirecTV-initiated alliance).**
  - A pixel-accurate remote STB UI that sends image elements and simple compositing commands (stretch, cut, alpha-blend) into on- and off-screen buffers.
  - Described as weak when full refreshes are frequent.
  - Source: patent background (secondary source), [US8856651](https://image-ppubs.uspto.gov/dirsearch-public/print/downloadPdf/8856651)

**Modern Android-native structured remote UI (directly relevant to the client side)**
- **Jetpack Remote Compose (AndroidX, alpha in 2025–2026).**
  - "Your app runs your code to create the document, and the player runs the recorded drawing commands on the host."
  - It uses `RemoteCanvas`/`RemoteDrawScope` with "Remote" types so that values can be dynamic expressions evaluated by the player.
  - Aimed at widgets and Wear OS surfaces.
  - Sources: [Android dev: Remote Compose](https://developer.android.com/develop/ui/compose/system/remote-compose); [release notes (1.0.0-alpha23 at time of search)](https://developer.android.com/jetpack/androidx/releases/compose-remote); [API conventions](https://android.googlesource.com/platform/frameworks/support/+/2435c8283887ff3b5fe818c44d03f7fc079e2c87/compose/remote/remote-creation-compose/GEMINI.md)
- A third-party article says the creation side runs on a plain JVM while the player is Android-only. This is not confirmed in the official docs — [ProAndroidDev article](https://proandroiddev.com/remotecompose-another-paradigm-for-server-driven-ui-in-jetpack-compose-92186619ba8f)

### Inferences
- **Closeness to the target, from most to least relevant:**
  1. **Sinter.** Accessibility tree → generic IR → native widgets on another OS, with incremental updates and input forwarding. This is essentially the target's "semantic window" path applied to AT-SPI on KDE. Its limits (IR covers only common widget types; custom-drawn content is lost) predict the target's need for a video fallback.
  2. **FLUID/Flux.** These show how to split or migrate UI objects of unmodified Android apps, but in the opposite direction (Android source).
  3. **Blimp.** Shows browser-at-compositor-level remoting, a precedent for "browser as structured data" below the DOM.
  4. **THINC.** Gives the best measured evidence on where structure helps (text, fills, offscreen composition) and where it doesn't (large images).
- **Jetpack Remote Compose** is an off-the-shelf "drawing-command document + player" format for Android. A Linux host could in principle emit Remote Compose documents for simple UI surfaces such as file-list views. Whether its alpha format is stable or expressive enough for streaming updates is unverified.
- **Migratory/DUI model-based work** almost all requires applications written against abstract UI models (MARIA, TERESA) or a cooperating web proxy. That explains why it never produced a transparent remoting product. The target avoids this by using per-app-type adapters (terminal VT stream, file-manager model, code-server, DOM) instead of a universal UI model.

### Gaps
- I did not obtain Sinter's EuroSys bandwidth or latency numbers against RDP/VNC: the UNC PDF link returned 404, and the GitHub page and ASSETS abstract give no figures.
- The SLIM paper's command table (SET/BITMAP/FILL/COPY/CSCS) and its venue (commonly cited as SOSP'99) were not confirmed in this session.
- No dedicated paper titled "semantic remoting" or "widget-level remoting" was found beyond Sinter and DUI work. Searches for AT-SPI-based remote UI found only Sinter.
- Blimp's exact end date was not confirmed. Code-review activity ends in 2016–2017, and no official shutdown announcement was found.
- Opera Mini's OBML format details were not found.

---

## Q2. Classic protocols with semantic elements (X11, NX, RDP GDI orders and RAIL, Citrix ICA/HDX, SPICE/QXL, PCoIP, VNC/RFB, Display PostScript/NeWS, Berlin/Fresco, Plan 9 draw)

### Takeaway
Most classic protocols began with semantic drawing operations: X requests, RDP GDI orders with glyph caches, SPICE QXL commands, NeWS PostScript, Plan 9 draw messages and Fresco's CORBA scene graph. Over time, modern toolkits (client-side fonts, Render, antialiasing, compositing) and multimedia turned the dominant traffic into images. RDP 8/10, Citrix HDX Thinwire and SPICE all added H.264/AVC or MJPEG video regions, and PCoIP was pixel-only from the start. The parts that survived as structure are window-level metadata: RDP RAIL window orders, ICA seamless windows, and the client-side window per remote window. That is the layer the target also uses for remote window management.

### Cited Findings

**X11 core protocol and its degeneration**
- **X design and costs.** X sends high-level application display commands from the app to the display server, including windowing, graphics state and colour mapping. The UI runs at the display, which requires continuous synchronization — [THINC SOSP'05](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf); [Lai & Nieh TOCS 2006](https://www.cs.columbia.edu/~nieh/pubs/tocs2003_i2thin.pdf)
- **Packard & Gettys, "X Window System Network Performance" (USENIX ATC FREENIX 2003)**, all from the [paper HTML](https://www.usenix.org/legacy/event/usenix03/tech/freenix03/full_papers/packard/packard_html/index.html):
  - Image and glyph data are "often the only significant bandwidth consumers". Image transport is the dominant bandwidth consumer, and 32 bpp is now typical versus 1 or 8 bpp when X was designed.
  - Client-side fonts (Render/Xft model) sent 62 KB of glyphs, versus 64 KB of server-side font data, but removed 40 round trips. The result was a "consistent 25% reductions in total application startup delays".
  - Render replaces high-level geometry with triangles and trapezoids, so drawing becomes rasterized client-side primitives.
  - Nautilus waits on 132 synchronous replies at startup (InternAtom 46, GetInputFocus 20, GetProperty 15). About 10 extensions are initialised per app, at about 20 round trips. Kedit makes 104 atom requests but waits on only 6, because Qt prefetches atoms.
  - Kedit's network delay at 10 Kb/s with 100 ms latency is "slightly more than 250 times" its delay at 10 Mb/s with 0.1 ms. SSH compression fixes bandwidth but not latency.
  - LBX was no better than SSH compression at high latency: "At least as implemented, LBX looks to have been a bad idea."
- LBX "has been shown to have poor performance" against other thin clients — [THINC SOSP'05](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)

**NX / NoMachine (2003 onward; NX 3 core open-sourced; product still sold)**
- **Origins and technique.** NX grew out of DXPC (Differential X Protocol Compressor). Rather than caching bytes, NX tracks extensive X protocol state to compute per-message deltas, and it suppresses most round trips. Pinzari called round-trip suppression the central breakthrough — [Linux Journal, "The Arrival of NX" Part 3](https://www.linuxjournal.com/node/8483); [Part 1](https://www.linuxjournal.com/article/8477); [Wikipedia: NX technology](https://en.wikipedia.org/wiki/NX_technology)
- Claimed compression ratios are 10:1 to 100:1 or more, depending on the application — [NoMachine intro PDF (mirror)](https://ftp.etersoft.ru/pub/Etersoft/OFFICE@Etersoft/distr/NoMachine%20NX/doc/intr-technology.pdf); [NX X protocol compression PDF](https://ftp.etersoft.ru/pub/Etersoft/OFFICE@Etersoft/distr/NoMachine%20NX/doc/NX-XProtocolCompression.pdf)
- Measured by THINC: "NX is much faster than X", but slower than THINC. NX used aggressive compression in WAN mode — [THINC SOSP'05](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)

**Microsoft RDP: GDI drawing orders and glyph caching (MS-RDPEGDI)**
- **Goal and structure.** RDP "aims to reduce the bandwidth associated with graphics remoting by encoding the drawing operations that produce an image instead of encoding the actual image". It has primary, secondary and alternate secondary drawing orders — [MS-RDPEGDI §1.3.1.2 Drawing Orders](https://docs.microsoft.com/en-us/openspecs/windows_protocols/ms-rdpegdi/5b9fca3d-644c-4938-af35-9c54e709f1d3); [Alternate Secondary Orders](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdpegdi/6255b5ec-f77e-49f0-a4bf-77b6c748cd64)
- **Glyph caching.**
  - Cache Glyph Rev1/Rev2 secondary orders fill the client glyph caches. GlyphIndex and FastIndex primary orders draw text by cache index and populate a fragment cache.
  - Glyphs must be delivered before they are referenced.
  - Cache sizes are negotiated in the Glyph Cache Capability Set.
  - Sources: [Cache Glyph Rev2](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdpegdi/ffc80435-136e-442e-9085-40ca1d27a413); [GlyphIndex order](https://msdn.microsoft.com/en-us/ms-rdpegdi/8e906465-a1da-4d06-91db-54beb7827381); [Glyph Cache Capability Set](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdpbcgr/8e292483-9b0f-43b9-be14-dc6cd07e1615)
- **Shift to video codecs.**
  - The newer Graphics Pipeline Extension (MS-RDPEGFX) is a surface/codec-based pipeline with AVC420/AVC444 H.264 bitmap streams. RDPGFX_CODECID_AVC444 (0x000E) was added in Windows Server 2016 — [MS-RDPEGFX](https://learn.microsoft.com/openspecs/windows_protocols/ms-rdpegfx/); [RFX_AVC444V2 stream](https://msdn.microsoft.com/en-us/library/3b337b87-f478-4786-a63b-97794aa72075)
  - RDP 8 added RemoteFX Media Streaming (H.264 for detected video, replacing Multimedia Redirection). RDP 10 added full-screen AVC 444 mode — [Microsoft RDP 10 AVC/H.264 blog](https://techcommunity.microsoft.com/t5/microsoft-security-and/remote-desktop-protocol-rdp-10-avc-h-264-improvements-in-windows/ba-p/249588)
  - Azure Virtual Desktop encodes frequently updated screen regions with H.264 — [AVD graphics encoding](https://learn.microsoft.com/th-th/azure/virtual-desktop/graphics-encoding)

**RDP RemoteApp / RAIL (MS-RDPERP): structured per-window remoting**
- **Client windows.** "The RAIL client… creates one local window or notification icon for every window or notification icon running on the RAIL server". These local windows "exactly mimic the appearance" of the remote windows. Input is captured locally and redirected; display updates are captured on the server and redirected — [MS-RDPERP Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba)
- **Window orders and virtual channel.**
  - Window information orders, carried as Alternate Secondary Drawing Orders, describe individual windows and notification icons so the client can mimic their geometry.
  - A RAIL virtual channel carries system parameters, remote program launch and local move/resize.
  - Non-mouse/keyboard interactions (taskbar right-click, minimize-all, tray icon interactions) travel as RAIL channel messages.
  - Sources: [MS-RDPERP Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba); [MS-RDPEGDI alternate secondary orders](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdpegdi/6255b5ec-f77e-49f0-a4bf-77b6c748cd64)
- **Status.** The spec is still maintained; the page was updated 2026-07-15 — [MS-RDPERP Overview](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/485e6f6d-2401-4a9c-9330-46454f0c5aba)

**Citrix ICA / HDX**
- **Original design.** ICA was characterised as "low-level graphics" with server-push, RLE compression and 8-bit colour in the 2006 study — [Lai & Nieh TOCS 2006, Table I](https://www.cs.columbia.edu/~nieh/pubs/tocs2003_i2thin.pdf)
- **Thinwire today.**
  - Thinwire is the current default display-remoting technology.
  - Its adaptive mode identifies moving regions (video, 3D in motion) and encodes only those with H.264/H.265/AV1. A full-screen video-codec mode also exists.
  - The client negotiates in the order AV1 → H.265 → H.264.
  - Source: [Citrix Thinwire docs (2411)](https://docs.citrix.com/en-us/citrix-virtual-apps-desktops/2411/graphics/thinwire.html)
- Seamless-window internals for published apps were not found (see Gaps).

**SPICE / QXL (Red Hat; active in QEMU/KVM, maintenance mode)**
- **Pipeline.**
  - The guest graphics engine passes commands to the QXL driver, which writes QXL commands to a ring.
  - libspice builds a graphic-commands tree, drops commands hidden by other commands, and translates the rest into SPICE protocol messages.
  - Source: [Spice for Newbies](https://www.spice-space.org/spice-for-newbies.html)
- **Video heuristic.**
  - The server heuristically detects video areas and sends them as an MJPEG stream, which "saves a lot of traffic… especially in a WAN environment".
  - The heuristic can misclassify updating text as video. Red Hat shipped fixes for heuristic failures and an improved video-vs-text heuristic.
  - Sources: [SPICE User Manual](https://spice-space.org/spice-user-manual.html); [RHEL 5.5 qspice notes](https://docs.redhat.com/en/documentation/red_hat_enterprise_linux/5/html/5.5_technical_notes/qspice)

**Teradici / HP Anyware PCoIP (pixel-only by design)**
- Host rendering: the server renders, captures pixels, compresses and sends them — [Teradici Anyware architecture guide](https://teradici.com/web-help/pcoip/anyware-architecture-guide/2023.12/about-pcoip); [Wikipedia: PCoIP](https://Www.wikipedia.org/wiki/PCoIP)
- **Build-to-lossless.**
  - Lossless text compression on LAN. Below about 1 Mb/s, it sends a lossy image first and then refines it to lossless.
  - Uses a reversible colour transform and a layered codec.
  - Sources: [VMware Horizon docs](https://docs.vmware.com/en/VMware-Horizon/2206/horizon-remote-desktop-features/GUID-FB9598F4-EBBD-4CFF-B24E-CF9D18E729CD.html); [HP Teradici blog](https://connect.teradici.com/blog/the-importance-of-lossless-support)

**VNC / RFB (RFC 6143, 2011; ubiquitous and active)**
- RFB works at the framebuffer level and is therefore "applicable to all windowing systems and applications" (X11, Windows, Macintosh). It aims to put minimal requirements on clients — [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143)
- In the 2006 study, VNC was client-pull with Hextile (2D RLE) encoding — [Lai & Nieh TOCS 2006](https://www.cs.columbia.edu/~nieh/pubs/tocs2003_i2thin.pdf)

**NeWS / Display PostScript (Sun, mid-1980s; dead)**
- NeWS (originally "SunDew", by James Gosling and David S. H. Rosenthal) was a network window system that let clients download PostScript code into the window server, where it ran locally. Even window management could live in the server — [Wikipedia: NeWS](https://en.wikipedia.org/wiki/NeWS); [The NeWS Book (1989)](https://ftp.mirrorservice.org/sites/www.bitsavers.org/pdf/sun/NeWS/The_NeWS_Book_1989.pdf); [W3C list post quoting wiki](https://lists.w3.org/Archives/Public/public-web-plugins/2003Sep/0005.html)
- NeWS was Sun's own PostScript dialect with lightweight processes and arbitrarily shaped canvases. Sun licensed Adobe's Display PostScript only later. This comes from practitioner commentary, so it is a secondary source — [TUHS X and NeWS history](https://www.tuhs.org/pipermail/tuhs/2017-September/012118.html)

**Berlin / Fresco (late 1990s–2003; dead)**
- **Design.** Berlin extended the InterViews/Fresco structured-graphics model. It used CORBA, with GGI/Mesa underneath. Widgets lived in a server-side scene graph in which every node was a CORBA object manipulable "in a network transparent way".
- **Scope.** It aimed to supply high-level widgets as well as primitives, replacing X plus the toolkit.
- **Status.** The last stable release was 0.2 (March 2003, LGPL).
- Sources: [Fresco site](https://berlin.sourceforge.net/); [EverybodyWiki: Fresco](https://en.everybodywiki.com/Fresco_(windowing_system)); [Linton, Fresco USENIX C++ '94](https://static.usenix.org/publications/library/proceedings/c++94/full_papers/linton.a)

**Plan 9 draw / rio / drawterm (1990s; still used in 9front)**
- **draw(3) device.** `/dev/draw` is a file system: clients open `/dev/draw/new` and then write messages to `data` to allocate images, fonts and subfonts, read/write image regions, and draw lines and text — [draw(3) man page](https://typewritten.org/Manual/Bell/Plan9/3ed/man3/draw.html)
- **drawterm.** drawterm serves the local keyboard, mouse and screen as a namespace to a remote CPU server, which mounts it on /mnt/term. Remote programs draw by writing draw messages over 9P. The 9front fork adds dp9ik and TLS rcpu — [drawterm(1)](https://dyn.manpages.debian.org/trixie/drawterm/drawterm.1)
- **Other implementations.** The peer only has to "speak the protocol(s)" — [9fans post](https://www.mail-archive.com/9fans@9fans.net/msg37950.html). A Web draw(3) server renders to an HTML5 canvas — [9webdraw](https://github.com/sirnewton01/9webdraw)
- THINC classifies Plan 9 and X together as "pushing all user interface processing to the client" — [THINC SOSP'05](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)

### Inferences
- The protocol layer that survived as structured data in every commercial system is window metadata plus input (RDP RAIL, ICA seamless). This maps directly onto the target's KWin-side work: window list, geometry, title, icon, z-order and window-management actions sent as structure. Window contents are pixels or video unless the app type is known.
- Glyph caching (RDP) and client-side font models (X Render/Xft) show that "send text + font + positions" was efficient for text-heavy content. Its value collapsed once antialiased, subpixel and composited toolkits made glyphs app-specific bitmaps. A terminal-specific VT/text stream avoids this because the client owns the font rasterization: the client renders with the same font family, rather than the server shipping glyph bitmaps.
- SPICE's video heuristic and Citrix/RDP's selective H.264 regions are the industry versions of the target's "per-window video fallback". SPICE's documented misclassification of scrolling text as video is a warning for any automatic per-region or per-window classifier.

### Gaps
- No primary Citrix documentation describing ICA seamless-window protocol internals was found.
- No source was found stating that MS-RDPEGFX formally deprecates or replaces GDI orders. It co-exists in the spec set; Windows behaviour under GFX was not confirmed.
- Display PostScript primary documentation (Adobe) was not retrieved.
- NeWS performance claims on Wikipedia carry citation-needed tags.

---

## Q3. What research found about semantic vs pixel approaches, and why the industry converged on pixel/video codecs

### Takeaway
The best-measured studies (Columbia, 2002–2006) found that higher-level encodings were not reliably more bandwidth-efficient and were often slower over WANs. They tied this to added complexity and synchronous round trips, and to the fact that text, where high-level encodings shine, is a small share of bytes compared with images and video. Simple low-level primitives with good server-side translation (THINC) or pixel encodings (Sun Ray, VNC) won on latency and video. Latency, not bandwidth, was the binding constraint. The industry moved further: from pixels with special cases to hardware H.264/H.265/AV1 everywhere, with structure kept only for window management.

### Cited Findings
- **Lai & Nieh, "On the Performance of Wide-Area Thin-Client Computing" (ACM TOCS 24(2), May 2006).** Tested Citrix ICA, RDP, Tarantella AIP, VNC, Sun Ray and X over Internet2 using slow-motion benchmarking. All findings from the [TOCS PDF](https://www.cs.columbia.edu/~nieh/pubs/tocs2003_i2thin.pdf):
  - "network latency is often the key factor in limiting wide-area thin-client performance". "the same techniques used to improve bandwidth efficiency often result in worse overall performance in wide-area networks."
  - "higher-level display encodings are not necessarily more bandwidth efficient than lower-level primitives". The high-level X encoding "required the highest data transfer on two of the five latency operations". VNC sent less data than X or AIP on the web benchmark.
  - With ICA compression turned off, ICA needed about 100 KB per web page, "only 10 percent less than Sun Ray". Most of ICA's advantage came from compression, not semantics.
  - Main reason: "many of these encodings were optimized for text-based displays… relative to images, graphics, and video, text generally does not require much bandwidth". Text accounted for "much less than half of the data" even on mostly-text web pages. X needs multi-megabyte font libraries on the client.
  - Sun Ray and VNC "outperformed all of the other higher-level encoding platforms". VNC's web latency was 50% better than any higher-level platform, and Sun Ray's video quality was more than 2× better.
  - ICA and RDP response times "balloon to over 400 ms" over Internet2.
  - "When network bandwidth is sufficient and network latency is the primary issue, the simpler pixel-based encoding approaches provide better overall performance."
  - Server-push tolerates WAN latency better than client-pull (VNC).
- **Yang, Nieh, Selsky & Tiwari (USENIX 2002)**, LAN/bandwidth study: thin clients do well on web and multimedia in LANs, but "protocol efficiency varies widely" — [USENIX 2002 paper](https://www.usenix.org/legacy/event/usenix02/full_papers/yang/yang_html/index.html)
- Measurement for these studies used slow-motion benchmarking — [Nieh, Yang, Novik (via SIGMETRICS 2002 mirror)](https://ftp.etersoft.ru/pub/Etersoft/OFFICE@Etersoft/distr/NoMachine%20NX/doc/sigmetrics2002-i2thin.pdf)
- **THINC's nuance.** A small command set plus a semantic translation layer beat both pixel-only (VNC: faster with about half the data) and high-level (NX: faster "even on non-image content"). "These results show the importance of an effective translation layer, not just a good command set." Where no semantic information existed (single large images), raw-plus-compression systems won — [THINC SOSP'05](https://www.cs.columbia.edu/~nieh/pubs/sosp2005_fordist.pdf)
- **X specifically.**
  - Latency dominates: 250× worse delay on 10 Kb/s with 100 ms versus a LAN. Round trips come from toolkits (132 synchronous replies for Nautilus startup). Image and glyph data dominate bandwidth — [Packard & Gettys 2003](https://www.usenix.org/legacy/event/usenix03/tech/freenix03/full_papers/packard/packard_html/index.html)
  - The NX answer was state-aware delta compression plus round-trip suppression — [Linux Journal NX Part 3](https://www.linuxjournal.com/node/8483)
- **Industry convergence on video codecs.**
  - RDP 8: H.264 for detected video. RDP 10: full-screen AVC444 — [Microsoft RDP 10 blog](https://techcommunity.microsoft.com/t5/microsoft-security-and/remote-desktop-protocol-rdp-10-avc-h-264-improvements-in-windows/ba-p/249588); [MS-RDPEGFX](https://learn.microsoft.com/openspecs/windows_protocols/ms-rdpegfx/)
  - Citrix: H.264/H.265/AV1 for moving regions or full-screen — [Citrix Thinwire](https://docs.citrix.com/en-us/citrix-virtual-apps-desktops/2411/graphics/thinwire.html)
  - SPICE: MJPEG for detected video — [SPICE User Manual](https://spice-space.org/spice-user-manual.html)
  - PCoIP: pixels only, with build-to-lossless for text fidelity — [VMware Horizon PCoIP docs](https://docs.vmware.com/en/VMware-Horizon/2206/horizon-remote-desktop-features/GUID-FB9598F4-EBBD-4CFF-B24E-CF9D18E729CD.html)
- **Vendor claims for pixel protocols** stress lossless, bit-exact text for medical and media work. These are not independent benchmarks — [HP Teradici blog](https://connect.teradici.com/blog/the-importance-of-lossless-support)
- **RVU vs. CEA-2014.** The patent literature describes a similar trade-off: image plus compositing-command remoting (RVU) is "especially vulnerable where complete screen refreshes are needed often", while script/markup-based remoting (CEA-2014 CE-HTML) handles such cases "more simply" — [US8856651 background](https://image-ppubs.uspto.gov/dirsearch-public/print/downloadPdf/8856651)

### Inferences
- **Why the industry converged on pixels/video.** The cited evidence supports four reasons:
  1. Generality: framebuffer or compositor capture works for every app without per-toolkit translation (RFC 6143's "applicable to all windowing systems").
  2. Text, the semantic win, is a minority of bytes, and modern antialiased/composited UIs erode it.
  3. High-level protocols add round trips and client complexity that hurt latency, the real WAN bottleneck.
  4. Video content dominates bandwidth and needs a codec anyway.
  
  Ubiquitous hardware H.264/HEVC/AV1 encode and decode (implied by RDP/Citrix codec negotiation) made "everything is video" cheap. This last point is an inference; no paper measuring it was found.
- **What this means for the target.**
  - The research argument against semantic remoting is mostly about general-purpose drawing-command remoting at the toolkit or GDI level. It does not really apply to app-specific semantic channels: a terminal cell grid (Mosh), a file list, or a DOM.
  - In those channels the client does not need the server's UI toolkit, and synchronous round trips can be avoided by design (state sync, not RPC).
  - The target's fallback to per-window video for unknown apps is exactly what the measured evidence recommends for image- and video-heavy content.
- **Main risk the literature predicts.** Every semantic adapter is a "translation layer" (THINC's phrase) that must be maintained per app type and per toolkit version. That is the same maintenance burden that sank X terminals and model-based UIs.

### Gaps
- No post-2010 peer-reviewed head-to-head measurement of semantic vs. H.264-based remoting (for example RDP GFX vs. GDI orders) was found.
- No study measuring energy or battery cost on mobile clients of native re-rendering vs. hardware video decode was found. This is relevant for an Android tablet.
- Microsoft's own published rationale for moving from GDI orders to the GFX pipeline was not located.

---

## Q4. Research on remoting terminals and text natively (Mosh / SSP)

### Takeaway
Mosh (MIT, Winstein & Balakrishnan) is the canonical research system for semantic terminal remoting. The server runs a terminal emulator and synchronizes the screen state (character cells), not the byte stream. It sends logical diffs between numbered states over UDP, and the client speculatively echoes keystrokes. The result was a median keystroke response under 5 ms, versus 503 ms for SSH over 3G. This is the strongest precedent for the target's "terminal as text/VT stream" channel.

### Cited Findings
- **Paper and authors.** "Mosh: An Interactive Remote Shell for Mobile Clients", by Keith Winstein and Hari Balakrishnan (MIT) — [mosh-paper.pdf](https://mosh.org/mosh-paper.pdf); published at USENIX ATC 2012 — [USENIX ATC'12 listing](https://www.usenix.org/conference/atc12/technical-sessions/presentation/winstein) (venue from prior knowledge; the URL was not fetched in this session)
- **SSP.** Mosh "is built on the State Synchronization Protocol (SSP)". SSP synchronizes "a character-cell terminal emulator" from server to client and user input from client to server. The same protocol is instantiated on two object types, one in each direction — [mosh-paper.pdf](https://mosh.org/mosh-paper.pdf)
- **Diffs.** The transport sends Instructions listing source and target state numbers plus a logical "diff" between them, which is type-specific. For the screen it is "only the minimal message that transforms the client's" state to the current one. Because SSP can diff any two states, it can skip intermediate frames — [mosh-paper.pdf](https://mosh.org/mosh-paper.pdf)
- **Timing.**
  - Frame rate adapts to the network.
  - A collection interval waits after the first application write. It was tuned from a guessed 15 ms down to 8 ms, the minimum of the measured curve.
  - The delayed-ACK timeout is 100 ms, sufficient in more than 99.9% of cases.
  - The retransmission timeout is 50 ms instead of SSH's 1 s.
  - Source: [mosh-paper.pdf](https://mosh.org/mosh-paper.pdf)
- **Speculative local echo.**
  - The client predicts echoes in "epochs" and displays a prediction only after the server confirms one prediction in the same epoch.
  - Mispredictions are underlined and repaired within an RTT.
  - A server-side 50 ms "echo ack" timeout evaluates whether predictions were correct.
  - Source: [mosh-paper.pdf](https://mosh.org/mosh-paper.pdf)
- **Results.**
  - Mosh echoed about 70% of keystrokes instantly.
  - Over Sprint EV-DO (3G), median keystroke response was under 5 ms with Mosh versus 503 ms with SSH. Means were 173 ms versus 515 ms.
  - Similar behaviour was seen over a loaded wireless link and a trans-oceanic link.
  - Source: [mosh-paper.pdf](https://mosh.org/mosh-paper.pdf)
- **Roaming.** The client can change IP address; the server re-targets to the latest authenticated source address — [mosh-paper.pdf](https://mosh.org/mosh-paper.pdf)
- **Earlier text-oriented remoting** was the motivation for complexity in X, ICA, RDP and AIP ("optimized for text-based displays"), and that complexity did not pay off for general desktops — [Lai & Nieh TOCS 2006](https://www.cs.columbia.edu/~nieh/pubs/tocs2003_i2thin.pdf)
- **RDP's glyph cache** is the commercial form of text remoting: glyph bitmaps are cached on the client and text is drawn by index — [MS-RDPEGDI Cache Glyph Rev2](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdpegdi/ffc80435-136e-442e-9085-40ca1d27a413)

### Inferences
- **Mosh as a template for the terminal channel.**
  - The target's terminal channel could adopt SSP's model directly: run (or tap) a VT emulator on the host (Konsole/libvterm-style), sync the cell grid with attributes, and diff numbered states.
  - Add the target-specific metadata Mosh lacks: font family/size, palette, cursor shape, background transparency/blur.
  - The Android client then renders cells natively with the same font. This avoids glyph-bitmap shipping (the RDP/X approach) and gets Mosh-style latency hiding.
- **What Mosh leaves out.** Mosh deliberately does not sync scrollback, which it delegates to pagers/tmux; the paper says "future versions… will allow" more. A tablet client that wants native scrolling will need scrollback in its state object, which is a design extension beyond Mosh.
- **Generalization.** The SSP idea of "sync an application-level state object, not drawing commands" generalizes to the target's other channels: a file-manager model, a DOM snapshot plus mutations. This is the pattern that sidesteps the round-trip and latency problems the 2000s studies blamed on high-level drawing protocols.

### Gaps
- The Mosh paper excerpt reviewed did not give the misprediction or erroneous-display rate. The full PDF should be checked if that number is needed.
- No academic paper on remoting a terminal emulator's visual styling (fonts, transparency) natively was found. This appears to be unaddressed in the literature.
- No research was found on DOM-diff remoting to native mobile renderers beyond split browsers (Shandian, Opera Mini/Silk) and Blimp (compositor-level).
