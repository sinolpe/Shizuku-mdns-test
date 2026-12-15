package moe.shizuku.manager.worker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * Only for the temporary E2E TEST branch: debug instrumentation suppresses
 * positive AdbMdns callbacks but executes the ACTUAL 15s timeout in
 * AdbStartWorker.callbackFlow, catch(TimeoutException), budget and Result.retry.
 *
 * This does not reproduce the HyperOS NSD bug or validate real mDNS discovery.
 */
@RunWith(AndroidJUnit4::class)
class MdnsTimeoutEndToEndTest {
    private lateinit var context: Context
    private lateinit var recoveryPrefs: android.content.SharedPreferences
    private lateinit var faultPrefs: android.content.SharedPreferences
    private var wifiBefore = 0
    private var tcpBefore = false

    @Before
    fun setup() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        ShizukuSettings.initialize(context)
        wifiBefore = Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0)
        tcpBefore = ShizukuSettings.getTcpMode()
        ShizukuSettings.setTcpMode(false)

        recoveryPrefs = context.getSharedPreferences("adb_mdns_recovery_v02", Context.MODE_PRIVATE)
        faultPrefs = context.getSharedPreferences("mdns_timeout_e2e_fault", Context.MODE_PRIVATE)
        assertTrue(recoveryPrefs.edit().clear().commit())
        assertTrue(faultPrefs.edit().putBoolean("ignore_mdns_results", true).commit())
        assertEquals(PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS))
        assertTrue("TCP ADB mode unexpectedly active", EnvironmentUtils.getAdbTcpPort() <= 0)
        assertTrue("BOOT_COUNT not available",
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) >= 0)
    }

    @After
    fun cleanup() {
        // Stop real WorkManager job before restoring state. Emulator only.
        try {
            WorkManager.getInstance(context).cancelUniqueWork("adb_start_worker")
                .result.get(20, TimeUnit.SECONDS)
        } finally {
            faultPrefs.edit().clear().commit()
            recoveryPrefs.edit().clear().commit()
            ShizukuSettings.setTcpMode(tcpBefore)
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", wifiBefore)
        }
    }

    private fun wifi() = Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0)

    private fun prepareWirelessAdb() {
        assertTrue(Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1))
        assertEquals("Wireless ADB setting must be enabled before triggering timeout", 1, wifi())
    }

    private fun runRealTimeoutWorker(): Long {
        val worker = TestListenableWorkerBuilder<AdbStartWorker>(context).build()
        val start = SystemClock.elapsedRealtime()
        val result = runBlocking { withTimeout(30_000) { worker.doWork() } }
        val duration = SystemClock.elapsedRealtime() - start
        assertEquals("Worker must return WorkManager retry after real timeout", "Retry",
            result.javaClass.simpleName)
        assertTrue("Worker returned before the 15s timeout: ${duration}ms", duration >= 13_500)
        assertTrue("Worker exceeded allowed timeout: ${duration}ms", duration < 29_000)
        return duration
    }

    @Test
    fun actualFifteenSecondTimeoutReturnsRetryAndDisablesAdb() {
        prepareWirelessAdb()
        val elapsed = runRealTimeoutWorker()
        assertTrue(elapsed >= 13_500)
        assertEquals(0, wifi())
        assertEquals(1, recoveryPrefs.getInt("resets", 0))
        assertEquals(Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1),
            recoveryPrefs.getInt("boot_count", -1))
    }

    @Test
    fun threeTimedOutWorkersStopAfterTwoResetsPerBoot() {
        for (attempt in 1..3) {
            prepareWirelessAdb()
            runRealTimeoutWorker()
            assertEquals("Unexpected persisted recovery count",
                minOf(attempt, 2), recoveryPrefs.getInt("resets", 0))
            assertEquals("Only the third timeout must leave wifi debugging on",
                if (attempt < 3) 0 else 1, wifi())
        }
    }

    @Test
    fun workManagerRunsRealWorkerSchedulesRetryAndUsesBudget() {
        // IMPORTANT: uses real WorkManager, not a TestDriver/mock.
        prepareWirelessAdb()
        AdbStartWorker.enqueue(context)
        val wm = WorkManager.getInstance(context)
        val start = SystemClock.elapsedRealtime()
        var observedRetry = false
        while (SystemClock.elapsedRealtime() - start < 45_000) {
            val info = wm.getWorkInfosForUniqueWork("adb_start_worker")
                .get(8, TimeUnit.SECONDS)
            if (info.any { it.runAttemptCount >= 1 } &&
                recoveryPrefs.getInt("resets", 0) >= 1) {
                observedRetry = true
                break
            }
            Thread.sleep(500)
        }
        assertTrue("WorkManager never recorded a retry after real 15s timeout", observedRetry)
        assertTrue("Recovery count must be capped at 2",
            recoveryPrefs.getInt("resets", 0) in 1..2)
        // After first timeout, recovery writes adb_wifi_enabled = 0.
        // A second timeout (if already scheduled) may set it again; do not
        // assert current wifi state here because retries are concurrent.
    }
}
