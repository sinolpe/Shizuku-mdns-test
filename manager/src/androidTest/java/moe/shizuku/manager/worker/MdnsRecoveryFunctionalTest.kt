package moe.shizuku.manager.worker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.testing.TestListenableWorkerBuilder
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.EnvironmentUtils
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Functional tests of the EXACT v0.2 recovery function, not a copy/model.
 * Only installed on an ephemeral Android 16 emulator. The method is invoked
 * reflectively to avoid adding test-only hooks to production source.
 *
 * These tests do not simulate the 15-second upstream mDNS discovery timeout.
 */
@RunWith(AndroidJUnit4::class)
class MdnsRecoveryFunctionalTest {

    private lateinit var context: Context
    private lateinit var prefs: android.content.SharedPreferences
    private var priorWifi = 0
    private var priorTcpMode = false

    @Before
    fun setup() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        ShizukuSettings.initialize(context)
        priorWifi = Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0)
        priorTcpMode = ShizukuSettings.getTcpMode()

        prefs = context.getSharedPreferences("adb_mdns_recovery_v02", Context.MODE_PRIVATE)
        assertTrue("Cannot reset isolated test preferences", prefs.edit().clear().commit())
        ShizukuSettings.setTcpMode(false)

        assertEquals("WRITE_SECURE_SETTINGS not granted on emulator",
            PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS))
        assertTrue("BOOT_COUNT unavailable", boot() >= 0)
        assertTrue("Emulator is unexpectedly in ADB TCP mode", EnvironmentUtils.getAdbTcpPort() <= 0)
    }

    @After
    fun cleanup() {
        // Never touch a physical phone; reset emulator-only test state.
        Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", priorWifi)
        ShizukuSettings.setTcpMode(priorTcpMode)
        prefs.edit().clear().commit()
    }

    private fun boot(): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun wifi(): Int =
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0)

    private fun enableWifiDebugging() {
        assertTrue("Unable to request wireless ADB on test emulator",
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1))
        assertEquals("Wireless ADB setting was not enabled", 1, wifi())
    }

    /** Invoke production v0.2 logic (not a reimplementation). */
    private fun runActualRecovery(): Boolean {
        val worker = TestListenableWorkerBuilder<AdbStartWorker>(context).build()
        val method = AdbStartWorker::class.java
            .getDeclaredMethod("recoverWirelessAdbAfterMdnsTimeout")
        method.isAccessible = true
        return method.invoke(worker) as Boolean
    }

    @Test
    fun firstTimedOutRecoveryTurnsOffWirelessAdbAndPersistsCounter() {
        enableWifiDebugging()
        assertTrue(runActualRecovery())
        assertEquals(0, wifi())
        assertEquals(boot(), prefs.getInt("boot_count", -1))
        assertEquals(1, prefs.getInt("resets", 0))
    }

    @Test
    fun twoAttemptsOnlyEvenWithFreshWorkerObjects() {
        enableWifiDebugging()
        assertTrue(runActualRecovery())
        assertEquals(0, wifi())
        enableWifiDebugging()
        assertTrue(runActualRecovery())
        assertEquals(0, wifi())
        assertEquals(2, prefs.getInt("resets", 0))

        enableWifiDebugging()
        assertFalse("Third recovery should be blocked", runActualRecovery())
        assertEquals("Third recovery must leave wifi debugging enabled", 1, wifi())
        assertEquals(2, prefs.getInt("resets", 0))
    }

    @Test
    fun previousBootCounterAllowsNewBootBudget() {
        assertTrue(prefs.edit()
            .putInt("boot_count", boot() - 1)
            .putInt("resets", 2)
            .commit())
        enableWifiDebugging()
        assertTrue(runActualRecovery())
        assertEquals(0, wifi())
        assertEquals(boot(), prefs.getInt("boot_count", -1))
        assertEquals(1, prefs.getInt("resets", 0))
    }

    @Test
    fun alreadyDisabledWirelessAdbDoesNotConsumeBudget() {
        assertTrue(Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0))
        assertEquals(0, wifi())
        assertFalse(runActualRecovery())
        assertEquals(0, wifi())
        assertEquals(0, prefs.getInt("resets", 0))
    }

    @Test
    fun tcpModePreventsResetAndBudgetConsumption() {
        ShizukuSettings.setTcpMode(true)
        enableWifiDebugging()
        assertFalse(runActualRecovery())
        assertEquals(1, wifi())
        assertEquals(0, prefs.getInt("resets", 0))
    }
}
