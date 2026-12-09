package dev.connpositor.client

import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The connect and pairing screens on the 20:9 phone (screenshots: build/outputs/roborazzi/connect-*.png),
 * and the paired-computer list.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1778dp-h800dp-land-hdpi")
class ConnectScreensTest {
    @get:Rule
    val compose = createComposeRule()
    private val out = "build/outputs/roborazzi"
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun knownHostsRoundTripNewestFirst() {
        KnownHosts.upsert(context, KnownHost("a".repeat(64), "old-pc", "192.168.1.2", 47700, 1000))
        KnownHosts.upsert(context, KnownHost("b".repeat(64), "workstation", "192.168.1.3", 47701, 2000))
        KnownHosts.upsert(context, KnownHost("a".repeat(64), "old-pc", "192.168.1.9", 47700, 3000)) // moved
        val hosts = KnownHosts.load(context)
        assertEquals(listOf("old-pc", "workstation"), hosts.map { it.name })
        assertEquals("192.168.1.9", hosts[0].address)
        KnownHosts.remove(context, "a".repeat(64))
        assertEquals(listOf("workstation"), KnownHosts.load(context).map { it.name })
    }

    @Test
    fun deviceIdentityIsStable() {
        val a = DeviceIdentity.get(context)
        assertEquals(64, a.fingerprint.length)
        assertEquals(a.fingerprint, DeviceIdentity.get(context).fingerprint)
    }

    @Test
    fun connectScreenListsPairedComputers() {
        KnownHosts.upsert(context, KnownHost("c".repeat(64), "workstation", "192.168.1.20", 47700, 1))
        ActivityScenario.launch(MainActivity::class.java).use {
            shadowOf(Looper.getMainLooper()).idle()
            captureScreenRoboImage("$out/connect-screen.png")
        }
    }

    @Test
    fun pairingScreenShowsTheCode() {
        var answer: Boolean? = null
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = BreezeDark.accent)) {
                PairingScreen(ConnState.Pairing("workstation", "042 917", hostAccepted = true, confirmed = false)) { answer = it }
            }
        }
        compose.waitForIdle()
        captureScreenRoboImage("$out/connect-pairing.png")
        compose.onNodeWithText("Same code").performClick()
        assertTrue(answer == true)
    }
}
