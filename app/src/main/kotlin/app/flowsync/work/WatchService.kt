package app.flowsync.work

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.flowsync.FlowSyncApp
import app.flowsync.R
import app.flowsync.model.Protocol
import app.flowsync.model.SyncProfile
import app.flowsync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Auto-sync: while at least one profile has its "Auto-sync" switch on, this foreground service watches the
 * source folder and starts the normal sync worker a few seconds after the last change.
 *  - local source  → inotify / SAF observer (instant)
 *  - remote source → cannot be watched, so it is re-checked every [REMOTE_POLL_MS]
 * It stops itself when the last switch is turned off.
 */
class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val jobs = HashMap<String, Pair<Any, Job>>()   // profile id -> (watch signature, coroutine)
    private var observing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground(0)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(jobs.size)
        if (intent?.action == ACTION_STOP) {
            scope.launch {
                val repo = (applicationContext as FlowSyncApp).repo
                repo.profiles.value.filter { it.autoWatch }.forEach { repo.setAutoWatch(it.id, false) }
            }
        }
        if (!observing) {
            observing = true
            val repo = (applicationContext as FlowSyncApp).repo
            scope.launch { repo.profiles.collect { reconcile(it) } }
        }
        return START_STICKY
    }

    @Synchronized
    private fun reconcile(all: List<SyncProfile>) {
        val wanted = all.filter { it.enabled && it.autoWatch }
        if (wanted.isEmpty()) {
            jobs.values.forEach { it.second.cancel() }
            jobs.clear()
            stopForegroundCompat()
            stopSelf()
            return
        }
        val ids = wanted.map { it.id }.toSet()
        jobs.keys.filter { it !in ids }.forEach { jobs.remove(it)?.second?.cancel() }
        for (p in wanted) {
            val sig = Triple(p.source, p.includeSubfolders, p.needsNetwork)
            val cur = jobs[p.id]
            if (cur == null || cur.first != sig) {
                cur?.second?.cancel()
                jobs[p.id] = sig to watch(p)
            }
        }
        updateNotification(jobs.size)
    }

    private fun watch(p: SyncProfile): Job = scope.launch {
        val id = p.id
        val app = applicationContext as FlowSyncApp
        val signal = Channel<Unit>(Channel.CONFLATED)
        var watcher: FolderWatcher? = null
        var instant = false
        val local = p.source.protocol == Protocol.LOCAL && p.source.localUri.isNotBlank()
        try {
            if (local) {
                watcher = FolderWatcher(applicationContext, Uri.parse(p.source.localUri), p.includeSubfolders) {
                    signal.trySend(Unit)
                }
                instant = watcher.start()
            }
            val pollMs = when {
                !local -> REMOTE_POLL_MS
                instant -> SAFETY_POLL_MS
                else -> FALLBACK_POLL_MS
            }
            signal.trySend(Unit)   // catch-up run when watching starts (changes made while the app was off)
            while (isActive) {
                withTimeoutOrNull(pollMs) { signal.receive() }                     // change, or poll timer
                while (withTimeoutOrNull(DEBOUNCE_MS) { signal.receive() } != null) { /* still changing – wait */ }
                while (SyncCenter.isRunning(id)) delay(2_000)                      // never overlap with a running sync
                delay(500)
                val cur = app.repo.get(id) ?: break
                if (!cur.enabled || !cur.autoWatch) break
                Scheduler.runAuto(applicationContext, cur)
                delay(2_000)
                while (SyncCenter.isRunning(id)) delay(2_000)                      // changes during the run stay queued
            }
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException) Log.w("FlowSync", "Watcher for $id failed: ${e.message}")
        } finally {
            watcher?.close()
            signal.close()
        }
    }

    // ---------- notification ----------

    private fun buildNotification(count: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val off = PendingIntent.getService(
            this, 2, Intent(this, WatchService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (count <= 0) "Starting…" else "Watching $count profile${if (count == 1) "" else "s"} – syncs when files change"
        return NotificationCompat.Builder(this, Notifications.CHANNEL_WATCH)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle("Auto-sync is on")
            .setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Turn off", off)
            .build()
    }

    private fun goForeground(count: Int) {
        val n = buildNotification(count)
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIF_ID, n)
        } catch (e: Exception) { Log.w("FlowSync", "Watch foreground refused: ${e.message}") }
    }

    private fun updateNotification(count: Int) {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification(count))
        } catch (_: SecurityException) {}
    }

    private fun stopForegroundCompat() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "app.flowsync.watch.STOP"
        private const val NOTIF_ID = 4343
        const val DEBOUNCE_MS = 5_000L
        /** inotify covers everything – the poll is only a safety net. */
        const val SAFETY_POLL_MS = 15 * 60_000L
        /** No inotify (no "All files access"): look again every 2 minutes. */
        const val FALLBACK_POLL_MS = 2 * 60_000L
        /** Remote sources cannot be watched. */
        const val REMOTE_POLL_MS = 5 * 60_000L

        /** Starts the service if any profile wants auto-sync. Safe to call from anywhere; never throws. */
        fun ensureRunning(ctx: Context) {
            try {
                val app = ctx.applicationContext as? FlowSyncApp ?: return
                if (app.repo.profiles.value.none { it.enabled && it.autoWatch }) return
                ContextCompat.startForegroundService(app, Intent(app, WatchService::class.java))
            } catch (e: Exception) {
                Log.w("FlowSync", "Cannot start watch service now: ${e.message}")
            }
        }
    }
}
