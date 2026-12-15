package moe.shizuku.manager.worker

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.asFlow
import androidx.work.*
import java.io.EOFException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.receiver.ShizukuReceiverStarter.WorkerState
import moe.shizuku.manager.receiver.ShizukuReceiverStarter.updateNotification
import moe.shizuku.manager.settings.BugReportDialogActivity
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuStateMachine

class AdbStartWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try {
            updateNotification(
                applicationContext,
                WorkerState.RUNNING
            )

            val cr = applicationContext.contentResolver

            Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1)
            Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L)

            val tcpPort = EnvironmentUtils.getAdbTcpPort()
            if (tcpPort > 0 && !ShizukuSettings.getTcpMode()) {
                AdbStarter.stopTcp(applicationContext, tcpPort)
            }

            val port = tcpPort.takeIf { !EnvironmentUtils.isWifiRequired() } ?: callbackFlow {
                // E2E TEST BRANCH ONLY. In the debug APK, intentionally suppress
                // positive mDNS results to exercise the REAL 15-second timeout,
                // callbackFlow.close, worker catch/retry, and bounded recovery.
                // Not present in the production fix branch.
                val ignoreMdnsResultForTest = BuildConfig.DEBUG &&
                    applicationContext.getSharedPreferences("mdns_timeout_e2e_fault", Context.MODE_PRIVATE)
                        .getBoolean("ignore_mdns_results", false)
                Log.i("ShizukuE2EFault", "callbackFlow entered; suppressResults=$ignoreMdnsResultForTest; wifi=" +
                    Settings.Global.getInt(cr, "adb_wifi_enabled", 0))
                val adbMdns = AdbMdns(applicationContext, AdbMdns.TLS_CONNECT) { p ->
                    if (p.second > 0 && !ignoreMdnsResultForTest) trySend(p.second)
                }

                var awaitingAuth = false
                var timeoutJob: Job? = null
                var unlockReceiver: BroadcastReceiver? = null

                fun startDiscoveryWithTimeout() {
                    Log.i("ShizukuE2EFault", "mDNS discovery start; wifi=" +
                        Settings.Global.getInt(cr, "adb_wifi_enabled", 0))
                    adbMdns.start()
                    timeoutJob?.cancel()
                    timeoutJob = launch {
                        delay(15_000)
                        Log.i("ShizukuE2EFault", "15-second timer fired; wifi=" +
                            Settings.Global.getInt(cr, "adb_wifi_enabled", 0))
                        if (ignoreMdnsResultForTest) {
                            // E2E TEST ONLY: Android Emulator disables wireless
                            // debugging immediately. Restore the expected on-state
                            // at timeout so the production recovery guard is exercised.
                            Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
                            Log.i("ShizukuE2EFault", "test-only wifi restored at timeout=" +
                                Settings.Global.getInt(cr, "adb_wifi_enabled", 0))
                        }
                        close(TimeoutException("Timed out during mDNS port discovery"))
                    }
                }

                fun handleAuth() {
                    Log.i("ShizukuE2EFault", "handleAuth() called: stopping discovery and timeout")
                    val km = applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                    if (km.isKeyguardLocked) {
                        val notification = ShizukuReceiverStarter.buildNotification(
                            applicationContext,
                            null
                        )
                        val foregroundInfo = ForegroundInfo(
                            ShizukuReceiverStarter.NOTIFICATION_ID,
                            notification
                        )
                        setForegroundAsync(foregroundInfo)

                        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
                        unlockReceiver = object : BroadcastReceiver() {
                            override fun onReceive(context: Context, intent: Intent) {
                                if (intent.action == Intent.ACTION_USER_PRESENT) {
                                    context.unregisterReceiver(this)
                                    unlockReceiver = null
                                    Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
                                }
                            }
                        }
                        applicationContext.registerReceiver(unlockReceiver, filter)
                    } else awaitingAuth = true
                    timeoutJob?.cancel()
                    adbMdns.stop()
                }

                val observer = object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        if (ignoreMdnsResultForTest) {
                            // E2E TEST ONLY: preserve the timer despite the emulator's
                            // spurious off/on authorization transitions.
                            Log.i("ShizukuE2EFault", "ignoring emulator observer value=" +
                                Settings.Global.getInt(cr, "adb_wifi_enabled", 0))
                            return
                        }
                        Log.i("ShizukuE2EFault", "adb_wifi_enabled observer value=" +
                            Settings.Global.getInt(cr, "adb_wifi_enabled", 0) +
                            ", awaitingAuth=" + awaitingAuth)
                        when (Settings.Global.getInt(cr, "adb_wifi_enabled", 0)) {
                            0 -> if (awaitingAuth) {
                                close(SecurityException("Network is not authorized for wireless debugging"))
                            } else handleAuth()
                            1 -> startDiscoveryWithTimeout()
                        }
                    }
                }

                Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
                cr.registerContentObserver(Settings.Global.getUriFor("adb_wifi_enabled"), false, observer)
                startDiscoveryWithTimeout()

                awaitClose {
                    adbMdns.stop()
                    timeoutJob?.cancel()
                    cr.unregisterContentObserver(observer)
                    unlockReceiver?.let { applicationContext.unregisterReceiver(it) }
                }
            }.first()
            
            AdbStarter.startAdb(applicationContext, port)
            Starter.waitForBinder()

            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(ShizukuReceiverStarter.NOTIFICATION_ID)

            return Result.success()
        } catch (e: CancellationException) {
            val state = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                WorkerState.AWAITING_RETRY
            } else {
                when (stopReason) {
                    WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> WorkerState.AWAITING_WIFI
                    WorkInfo.STOP_REASON_CANCELLED_BY_APP -> WorkerState.STOPPED
                    else -> WorkerState.AWAITING_RETRY
                }
            }
            updateNotification(applicationContext, state)

            throw e
        } catch (e: Exception) {
            val ignored = listOf(
                EOFException::class,
                SecurityException::class,
                TimeoutException::class
            )
            if (ignored.none { it.isInstance(e) }) showErrorNotification(applicationContext, e)

            if (ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING) {
                return Result.success()
            } else {
                // Only an mDNS timeout permits recovery. Other failures keep
                // the original retry behavior and never toggle wireless ADB.
                if (e is TimeoutException) {
                    runCatching { recoverWirelessAdbAfterMdnsTimeout() }
                        .onFailure { Log.w(RECOVERY_TAG, "Recovery skipped after error", it) }
                }
                updateNotification(
                    applicationContext,
                    WorkerState.AWAITING_RETRY
                )
                return Result.retry()
            }
        }
    }

    /**
     * Consume at most two wireless-ADB resets per Android boot, even when
     * WorkManager's unique work is REPLACEd (which resets runAttemptCount).
     *
     * The budget is persisted synchronously BEFORE changing adb_wifi_enabled.
     * Any failed read, write, or missing permission fails closed (no toggle).
     */
    private fun recoverWirelessAdbAfterMdnsTimeout(): Boolean {
        val context = applicationContext
        if (ShizukuSettings.getTcpMode() || EnvironmentUtils.getAdbTcpPort() > 0) return false
        if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return false

        val cr = context.contentResolver
        val currentBoot = Settings.Global.getInt(cr, Settings.Global.BOOT_COUNT, -1)
        if (currentBoot < 0) return false

        synchronized(AdbStartWorker::class.java) {
            // The server may have started concurrently with this WorkRequest.
            if (ShizukuStateMachine.update() == ShizukuStateMachine.State.RUNNING) return false
            if (Settings.Global.getInt(cr, "adb_wifi_enabled", 0) != 1) return false

            val prefs = context.getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE)
            val recordedBoot = prefs.getInt("boot_count", -1)
            val resets = if (recordedBoot == currentBoot) prefs.getInt("resets", 0) else 0
            if (resets !in 0 until MAX_RESETS_PER_BOOT) return false

            // Synchronous commit avoids losing the attempt after a process crash.
            // Charging the attempt before the toggle intentionally fails closed.
            if (!prefs.edit()
                    .putInt("boot_count", currentBoot)
                    .putInt("resets", resets + 1)
                    .commit()) return false

            val changed = Settings.Global.putInt(cr, "adb_wifi_enabled", 0)
            Log.i(RECOVERY_TAG, "mDNS timeout: reset wireless ADB=$changed, attempt=${resets + 1}/$MAX_RESETS_PER_BOOT")
            return changed
        }
    }

    private fun showErrorNotification(context: Context, e: Exception) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.wadb_notification_title),
            NotificationManager.IMPORTANCE_LOW
        )
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)

        val nb = NotificationCompat.Builder(context, CHANNEL_ID)

        val msgNotif = "$e. ${context.getString(R.string.wadb_error_notify_dev)}"

        val intent = Intent(context, BugReportDialogActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = nb
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(context.getString(R.string.wadb_error_title))
            .setContentText(msgNotif)
            .setContentIntent(pendingIntent)
            .setSilent(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(msgNotif))
            .build()

        nm.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val RECOVERY_TAG = "ShizukuMdnsRecovery"
        private const val RECOVERY_PREFS = "adb_mdns_recovery_v02"
        private const val MAX_RESETS_PER_BOOT = 2

        fun enqueue(context: Context) {
            val cb = Constraints.Builder()
            if (EnvironmentUtils.isWifiRequired())
                cb.setRequiredNetworkType(NetworkType.UNMETERED)
            val constraints = cb.build()

            val request = OneTimeWorkRequestBuilder<AdbStartWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                "adb_start_worker",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
        const val CHANNEL_ID = "AdbStartWorker"
        const val NOTIFICATION_ID = 1448
    }
}