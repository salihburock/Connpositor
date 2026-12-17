package dev.connpositor.client

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.connpositor.protocol.DEFAULT_PORT
import dev.connpositor.protocol.Identity
import dev.connpositor.protocol.VideoCodec
import kotlin.concurrent.thread

/** About five minutes of attempts (2 s apart) before giving up and showing the connect screen. */
private const val MAX_RECONNECT_ATTEMPTS = 150

class MainActivity : ComponentActivity() {
    private var connection by mutableStateOf<HostConnection?>(null)
    private var probeResults by mutableStateOf<List<DecoderProbe.Result>?>(null)
    private var probing by mutableStateOf(false)
    private var touchMode by mutableStateOf(TouchMode.POINTER)

    /** > 0 while reconnecting after a connection that had been up was lost (the attempt number). */
    private var reconnectAttempt by mutableIntStateOf(0)

    /** What a reconnect connects to (pinned to the host's key once paired). */
    private var currentParams: ConnectParams? = null

    /** Paired computers (re-read when they change). */
    private var knownHosts by mutableStateOf<List<KnownHost>>(emptyList())

    private val prefs by lazy { getSharedPreferences("connpositor", Context.MODE_PRIVATE) }
    private val discovery by lazy { HostDiscovery(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()
        // Android brings the navigation bar back now and then (another app was in front, a dialog,
        // a keyboard attached on some tablets) and leaves it: hidden again whenever it shows up to
        // stay. Bars swiped in by hand are transient (they do not count as visible) and go by themselves.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { v, insets ->
            if (insets.isVisible(WindowInsetsCompat.Type.navigationBars()) && !insets.isVisible(WindowInsetsCompat.Type.ime())) {
                v.removeCallbacks(rehide)
                v.postDelayed(rehide, 300)
            }
            androidx.core.view.ViewCompat.onApplyWindowInsets(v, insets)
        }
        touchMode = TouchMode.entries.getOrElse(prefs.getInt("touchMode", 0)) { TouchMode.POINTER }
        knownHosts = KnownHosts.load(this)
        DecoderQuirks.init(applicationContext)
        // The first decoder test counted a decoder that refuses low-latency settings as unusable and
        // saved a limit of 1 (a Huawei tablet); such a result is dropped (the default applies).
        if (!prefs.contains("probeVersion") && prefs.getInt("maxDecoders", 4) <= 1) prefs.edit().remove("maxDecoders").apply()
        // Creating the key takes a moment the first time; not on the UI thread.
        thread(name = "identity") { DeviceIdentity.get(this) }

        handleExtras(intent)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = BreezeDark.accent)) {
                val conn = connection
                if (conn == null) {
                    ConnectScreen()
                } else {
                    val state by conn.state.collectAsState()
                    // A connection that was up and dropped (Wi-Fi, laptop asleep, host restarted) is
                    // re-established by itself; a refusal (token, version) is not retried.
                    LaunchedEffect(conn, state) {
                        val s = state
                        if (s is ConnState.Connected) {
                            reconnectAttempt = 0
                            rememberHost(conn, s.hostName)
                        }
                        if (s is ConnState.Failed && !s.fatal && (s.lost || reconnectAttempt > 0)) {
                            if (reconnectAttempt >= MAX_RECONNECT_ATTEMPTS) {
                                reconnectAttempt = 0
                                return@LaunchedEffect
                            }
                            reconnectAttempt++
                            delay(if (reconnectAttempt == 1) 500L else 2000L)
                            currentParams?.let { connect(it.copy(pair = false)) }
                        }
                    }
                    when (val s = state) {
                        is ConnState.Connected -> {
                            // Alt+Tab, Meta and the like go to the computer while it is shown.
                            DisposableEffect(Unit) {
                                KeyboardCapture.set(this@MainActivity, true)
                                KeyTrace.connect(conn)
                                hintKeyCapture()
                                onDispose {
                                    KeyboardCapture.set(this@MainActivity, false)
                                    KeyTrace.connect(null)
                                }
                            }
                            Workspace(
                                conn = conn,
                                maxDecoders = maxDecoders(),
                                touchMode = touchMode,
                                onTouchModeChange = {
                                    touchMode = it
                                    prefs.edit().putInt("touchMode", it.ordinal).apply()
                                },
                                onDisconnect = { disconnect() },
                            )
                        }
                        is ConnState.Pairing -> PairingScreen(s) { conn.confirmPairing(it) }
                        is ConnState.Failed ->
                            if (reconnectAttempt > 0 && !s.fatal) Reconnecting(s.message)
                            else ConnectScreen(error = s, failed = conn.params)
                        else ->
                            if (reconnectAttempt > 0) Reconnecting(null)
                            else Centered("Connecting to ${conn.params.name}…")
                    }
                }
            }
        }
    }

    /**
     * Automation (adb): am start -n dev.connpositor.client/.MainActivity --es host H [--ei port P]
     * [--ez pair true] [--ez probe true]. A paired host is connected to; otherwise pairing starts.
     */
    private fun handleExtras(intent: android.content.Intent?) {
        val x = intent?.extras ?: return
        if (x.getBoolean("probe", false)) runProbe()
        val host = x.getString("host") ?: return
        val port = if (x.containsKey("port")) x.getInt("port") else DEFAULT_PORT
        val known = KnownHosts.load(this).firstOrNull { it.address == host && it.port == port }
        reconnectAttempt = 0
        if (known != null && !x.getBoolean("pair", false)) connect(ConnectParams(host, port, known.fingerprint, name = known.name))
        else connect(ConnectParams(host, port, null))
    }

    /** Saves (or refreshes) the computer just connected to, pinned to the key it presented. */
    private fun rememberHost(conn: HostConnection, hostName: String) {
        val fp = conn.hostFingerprint ?: return
        val p = conn.params
        KnownHosts.upsert(this, KnownHost(fp, hostName, p.host, p.port, System.currentTimeMillis()))
        knownHosts = KnownHosts.load(this)
        currentParams = p.copy(pinned = fp, pair = false, name = hostName)
    }

    private fun forget(fingerprint: String) {
        KnownHosts.remove(this, fingerprint)
        knownHosts = KnownHosts.load(this)
    }

    /** A game controller connected to this device drives the laptop's virtual controller. */
    private fun controllerTarget(): GamepadState? {
        val c = connection ?: return null
        if (!PhysicalGamepad.enabled || c.state.value !is ConnState.Connected) return null
        return c.gamepad
    }

    // Activity.dispatchKeyEvent is public platform API; lint trips over androidx's restricted override.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val pad = controllerTarget()
        if (pad != null && PhysicalGamepad.key(pad, event)) return true
        val handled = super.dispatchKeyEvent(event)
        KeyTrace.note("activity", event, "handled=$handled focus=${currentFocus?.javaClass?.simpleName}")
        // A release the view that saw the press no longer gets (it went away in between) still
        // reaches the laptop; a no-op when the view already sent it.
        if (event.action == android.view.KeyEvent.ACTION_UP) KeyMap.evdev(event)?.let { connection?.releaseKey(it) }
        return handled
    }

    private var hintedKeyCapture = false

    /** Once per run, with a keyboard attached: how to let Alt+Tab and Meta through on older Android. */
    private fun hintKeyCapture() {
        if (hintedKeyCapture || !KeyboardCapture.fallbackMissing) return
        if (resources.configuration.keyboard == android.content.res.Configuration.KEYBOARD_NOKEYS) return
        hintedKeyCapture = true
        android.widget.Toast.makeText(
            this, "For Alt+Tab and the Meta key, turn on “Connpositor keyboard shortcuts” in Settings › Accessibility",
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    private val rehide = Runnable { hideSystemBars() }

    /** Full screen: the status and navigation bars only on a swipe from the edge, for a moment. */
    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
        // A hardware keyboard came: Android's keyboard and its bar go (see SoftKeyboard).
        if (SoftKeyboard.hardware(this)) currentFocus?.let { SoftKeyboard.requested = true; SoftKeyboard.reset(it) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) connection?.releaseAllKeys() else hideSystemBars()
    }

    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        val pad = controllerTarget()
        if (pad != null && PhysicalGamepad.motion(pad, ev)) return true
        return super.dispatchGenericMotionEvent(ev)
    }

    // Also when the app is already running (a second `am start` is delivered here, not to onCreate).
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleExtras(intent)
    }

    private fun maxDecoders(): Int = prefs.getInt("maxDecoders", 4)

    private fun supportedCodecs(): List<VideoCodec> = VideoDecoder.supported().ifEmpty { listOf(VideoCodec.H264) }

    private fun connect(params: ConnectParams) {
        connection?.close()
        currentParams = params
        val dm = resources.displayMetrics
        val conn = HostConnection(
            params, DeviceIdentity.get(this), "${Build.MANUFACTURER} ${Build.MODEL}", dm.widthPixels, dm.heightPixels, dm.density,
            supportedCodecs(), maxDecoders(),
        )
        conn.assets.cacheDir = cacheDir
        conn.audio.value = prefs.getBoolean("audioHere", false) to prefs.getBoolean("audioOnlyHere", false)
        connection = conn
        conn.start()
    }

    private fun disconnect() {
        reconnectAttempt = 0
        connection?.close()
        connection = null
    }

    private fun runProbe() {
        if (probing) return
        probing = true
        thread(name = "decoder-probe") {
            val results = DecoderProbe.run()
            results.forEach { Log.i(HostConnection.TAG, "decoder probe: ${it.summary()}") }
            val usable = DecoderProbe.usableInstances(results)
            Log.i(HostConnection.TAG, "decoder probe: usable concurrent decoders = $usable")
            prefs.edit().putInt("maxDecoders", usable).putInt("probeVersion", 2).apply()
            runOnUiThread {
                probeResults = results
                probing = false
            }
        }
    }

    override fun onDestroy() {
        connection?.close()
        discovery.stop()
        super.onDestroy()
    }

    @Composable
    private fun ConnectScreen(error: ConnState.Failed? = null, failed: ConnectParams? = null) {
        // Pre-pairing versions kept the last address here: offered as the address to pair with.
        var address by remember { mutableStateOf(prefs.getString("host", "") ?: "") }
        var port by remember { mutableStateOf(prefs.getInt("port", DEFAULT_PORT).toString()) }
        DisposableEffect(Unit) {
            discovery.start()
            onDispose { discovery.stop() }
        }
        val found by discovery.found.collectAsState()
        val known = knownHosts
        fun foundFor(h: KnownHost) = found.firstOrNull { it.fingerprintPrefix.isNotEmpty() && h.fingerprint.startsWith(it.fingerprintPrefix) }
        val strangers = found.filter { f -> known.none { f.fingerprintPrefix.isNotEmpty() && it.fingerprint.startsWith(f.fingerprintPrefix) } }

        Column(
            Modifier.fillMaxSize().background(BreezeDark.view).verticalScroll(rememberScrollState()).padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Connpositor", color = BreezeDark.text, fontSize = 32.sp)
            Text("App-aware remote desktop for KDE Plasma", color = BreezeDark.dim, fontSize = 14.sp)
            Spacer(Modifier.height(24.dp))
            Column(Modifier.width(460.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error != null) ErrorBox(error, failed)

                if (known.isNotEmpty()) {
                    SectionTitle("Your computers")
                    for (h in known) {
                        val seen = foundFor(h)
                        HostRow(
                            title = h.name,
                            subtitle = (seen?.let { "${it.address}:${it.port} · on this network" } ?: "${h.address}:${h.port}"),
                        ) {
                            Button(onClick = {
                                reconnectAttempt = 0
                                connect(ConnectParams(seen?.address ?: h.address, seen?.port ?: h.port, h.fingerprint, name = h.name))
                            }) { Text("Connect") }
                            OutlinedButton(onClick = { forget(h.fingerprint) }) { Text("Forget") }
                        }
                    }
                }

                SectionTitle("On this network")
                if (strangers.isEmpty()) {
                    Text(
                        "Looking for computers running connpositor-host… If yours does not show up (some networks block " +
                            "discovery), add it by address below.",
                        color = BreezeDark.dim, fontSize = 13.sp,
                    )
                }
                for (f in strangers) {
                    HostRow(f.name, "${f.address}:${f.port}") {
                        Button(onClick = { reconnectAttempt = 0; connect(ConnectParams(f.address, f.port, null, name = f.name)) }) { Text("Pair") }
                    }
                }

                SectionTitle("Add a computer by address")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(address, { address = it.trim() }, label = { Text("Address") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(
                        port, { port = it.filter(Char::isDigit) }, label = { Text("Port") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(96.dp),
                    )
                    Button(enabled = address.isNotBlank(), onClick = {
                        val p = port.toIntOrNull() ?: DEFAULT_PORT
                        prefs.edit().putString("host", address).putInt("port", p).apply()
                        reconnectAttempt = 0
                        connect(ConnectParams(address, p, null))
                    }) { Text("Pair") }
                }
                Text(
                    "The address is printed by connpositor-host when it starts. Pairing shows a code here and a " +
                        "notification on the computer; accept there if the codes match.",
                    color = BreezeDark.dim, fontSize = 12.sp,
                )

                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { runProbe() }, enabled = !probing) {
                        Text(if (probing) "Testing decoders…" else "Test decoders")
                    }
                    Text(
                        "Decoders: ${supportedCodecs().joinToString { it.name }} · concurrent limit ${maxDecoders()}",
                        color = BreezeDark.dim, fontSize = 12.sp,
                    )
                }
                probeResults?.let { results ->
                    Spacer(Modifier.height(8.dp))
                    for (r in results) Text(r.summary(), color = BreezeDark.text, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
                Text(
                    "This device's key: ${DeviceIdentity.get(this@MainActivity).let { Identity.shortFingerprint(it.fingerprint) }}",
                    color = BreezeDark.dim, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                )
            }
        }
    }

    @Composable
    private fun ErrorBox(error: ConnState.Failed, failed: ConnectParams?) {
        Column(
            Modifier.fillMaxWidth().background(Color(0x33DA4453)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(error.message, color = BreezeDark.text, fontSize = 13.sp)
            if (failed != null) when (error.reason) {
                FailReason.NOT_PAIRED -> Button(onClick = {
                    failed.pinned?.let { forget(it) }
                    connect(ConnectParams(failed.host, failed.port, null, name = failed.name))
                }) { Text("Pair again") }
                FailReason.KEY_CHANGED -> OutlinedButton(onClick = {
                    failed.pinned?.let { forget(it) }
                    connect(ConnectParams(failed.host, failed.port, null, name = failed.name))
                }) { Text("Forget it and pair again") }
                else -> {}
            }
        }
    }

    @Composable
    private fun SectionTitle(text: String) {
        Spacer(Modifier.height(8.dp))
        Text(text, color = BreezeDark.text, fontSize = 15.sp)
    }

    @Composable
    private fun HostRow(title: String, subtitle: String, actions: @Composable () -> Unit) {
        Row(
            Modifier.fillMaxWidth().background(BreezeDark.window).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = BreezeDark.text, fontSize = 15.sp)
                Text(subtitle, color = BreezeDark.dim, fontSize = 12.sp)
            }
            actions()
        }
    }

    @Composable
    private fun Reconnecting(lastError: String?) {
        Column(
            Modifier.fillMaxSize().background(BreezeDark.view).padding(32.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Connection lost — reconnecting…", color = BreezeDark.text, fontSize = 18.sp)
            Spacer(Modifier.height(8.dp))
            Text(
                "Attempt $reconnectAttempt to ${currentParams?.name ?: ""}" + (lastError?.let { " · $it" } ?: ""),
                color = BreezeDark.dim, fontSize = 13.sp,
            )
            Spacer(Modifier.height(16.dp))
            OutlinedButton(onClick = { disconnect() }) { Text("Cancel") }
        }
    }

    @Composable
    private fun Centered(text: String) {
        Column(Modifier.fillMaxSize().background(BreezeDark.view), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text, color = BreezeDark.text)
        }
    }
}

/** The code to compare, and where the pairing stands; [onAnswer] = "same code" (true) or cancel. */
@Composable
fun PairingScreen(s: ConnState.Pairing, onAnswer: (Boolean) -> Unit) {
    Column(
        Modifier.fillMaxSize().background(BreezeDark.view).verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Pairing with ${s.hostName}", color = BreezeDark.text, fontSize = 22.sp)
        Spacer(Modifier.height(16.dp))
        if (s.code == null) {
            Text("Exchanging keys…", color = BreezeDark.dim)
        } else {
            Text(s.code, color = BreezeDark.text, fontSize = 48.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(12.dp))
            Text(
                "A notification on ${s.hostName} shows a code too. If it is the same, accept it there and tap " +
                    "“Same code” here. If it differs, cancel: something else is answering in its place.",
                color = BreezeDark.dim, fontSize = 14.sp, modifier = Modifier.width(460.dp),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                when {
                    s.hostAccepted && s.confirmed -> "Paired — connecting…"
                    s.hostAccepted -> "Accepted on ${s.hostName} ✓"
                    s.confirmed -> "Waiting for someone to accept on ${s.hostName}…"
                    else -> "Waiting for both of you…"
                },
                color = if (s.hostAccepted) Color(0xFF27AE60) else BreezeDark.text, fontSize = 14.sp,
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = s.code != null && !s.confirmed, onClick = { onAnswer(true) }) { Text("Same code") }
            OutlinedButton(onClick = { onAnswer(false) }) { Text("Cancel") }
        }
    }
}
