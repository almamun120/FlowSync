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
import app.flowsync.fs.Endpoints
import app.flowsync.fs.PathUtil
import app.flowsync.model.Protocol
import app.flowsync.model.SyncProfile
import app.flowsync.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * While at least one profile is switched on, this foreground service watches its source and syncs by itself.
 *  - local source with "All files access" → inotify (instant)
 *  - otherwise → the source listing is compared every few seconds / every minute
 * A failed sync is retried automatically. The service stops when the last profile is switched off.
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
        if (!observing) {
            observing = true
            val repo = (applicationContext as FlowSyncApp).repo
            scope.launch { repo.profiles.collect { reconcile(it) } }
        }
        return START_STICKY
    }

    @Synchronized
    private fun reconcile(all: List<SyncProfile>) {
        val wanted = all.filter { it.enabled }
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
            // any settings change restarts the watcher; run results do not
            val sig: Any = p.copy(name = "", lastRunAt = 0, lastResult = "", autoWatch = false)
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
            // No inotify: compare the source listing ourselves and signal only when it really changed
            if (!instant) launch(Dispatchers.IO) {
                var last: Int? = null
                while (isActive) {
                    val now = snapshot(p)
                    if (now != null) {
                        if (last != null && now != last) signal.trySend(Unit)
                        last = now
                    }
                    delay(if (local) LOCAL_SCAN_MS else REMOTE_SCAN_MS)
                }
            }
            var retryMs = RETRY_MIN_MS
            var failed = false
            signal.trySend(Unit)   // catch-up run when watching starts (changes made while the app was off)
            while (isActive) {
                // wait for a change; after a failure retry by itself, otherwise a slow safety check
                withTimeoutOrNull(if (failed) retryMs else SAFETY_POLL_MS) { signal.receive() }
                while (withTimeoutOrNull(DEBOUNCE_MS) { signal.receive() } != null) { /* still changing – wait */ }
                while (SyncCenter.isRunning(id)) delay(2_000)                      // never overlap with a running sync
                val cur = app.repo.get(id) ?: break
                if (!cur.enabled) break
                val before = cur.lastRunAt
                Scheduler.runAuto(applicationContext, cur)
                var waited = 0L
                // until the result is saved; give up after a minute if the run never started (no network yet)
                while (SyncCenter.isRunning(id) || (app.repo.get(id)?.lastRunAt == before && waited < 60_000)) {
                    delay(1_000); waited += 1_000
                }
                val result = app.repo.get(id)?.lastResult.orEmpty()
                val nowFailed = result.startsWith("Failed:") || FAILED_FILES.containsMatchIn(result)
                retryMs = if (failed && nowFailed) minOf(retryMs * 2, RETRY_MAX_MS) else RETRY_MIN_MS
                failed = nowFailed
            }
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException) Log.w("FlowSync", "Watcher for $id failed: ${e.message}")
        } finally {
            coroutineContext.cancelChildren()
            watcher?.close()
        }
    }

    /** Fingerprint of every file (path, size, time) in the source; null if it cannot be read right now. */
    private fun snapshot(p: SyncProfile): Int? = try {
        Endpoints.create(applicationContext, p.source, false).use { ep ->
            var hash = 1
            val dirs = ArrayDeque(listOf(""))
            while (dirs.isNotEmpty()) {
                val dir = dirs.removeFirst()
                for (f in ep.list(dir).sortedBy { it.name }) {
                    val path = PathUtil.join(dir, f.name)
                    hash = 31 * hash + "$path|${f.isDir}|${f.size}|${f.modified}".hashCode()
                    if (f.isDir && p.includeSubfolders) dirs.addLast(path)
                }
            }
            hash
        }
    } catch (e: Exception) { null }

    // ---------- notification ----------

    private fun buildNotification(count: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val text = if (count <= 0) "Starting…" else "Watching $count profile${if (count == 1) "" else "s"} – syncs when files change"
        return NotificationCompat.Builder(this, Notifications.CHANNEL_WATCH)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle("FlowSync is watching")
            .setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open)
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
        private const val NOTIF_ID = 4343
        const val DEBOUNCE_MS = 5_000L
        /** Slow safety net in case a change event is missed. */
        const val SAFETY_POLL_MS = 15 * 60_000L
        const val LOCAL_SCAN_MS = 10_000L
        const val REMOTE_SCAN_MS = 60_000L
        const val RETRY_MIN_MS = 30_000L
        const val RETRY_MAX_MS = 5 * 60_000L
        private val FAILED_FILES = Regex("Failed [1-9]")

        /** Starts the service if any profile is switched on. Safe to call from anywhere; never throws. */
        fun ensureRunning(ctx: Context) {
            try {
                val app = ctx.applicationContext as? FlowSyncApp ?: return
                if (app.repo.profiles.value.none { it.enabled }) return
                ContextCompat.startForegroundService(app, Intent(app, WatchService::class.java))
            } catch (e: Exception) {
                Log.w("FlowSync", "Cannot start watch service now: ${e.message}")
            }
        }
    }
}
