package app.flowsync.work

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import java.io.File

/**
 * Watches one local (SAF) folder and calls [onChange] when a file has been completely written (CLOSE_WRITE),
 * moved in/out or deleted, or a folder appears. Bursts of events are fine – the caller debounces.
 *
 * Two strategies:
 *  1. inotify (FileObserver) on the real path – instant and recursive. Needs "All files access".
 *  2. ContentObserver on the SAF tree – works without extra permission, but many storage providers
 *     do not notify for changes made by other apps, so the caller keeps a short poll as a safety net.
 */
class FolderWatcher(
    private val ctx: Context,
    private val tree: Uri,
    private val recursive: Boolean,
    private val accept: (String) -> Boolean,
    private val onChange: () -> Unit
) {
    private val observers = HashMap<String, FileObserver>()
    private var contentObserver: ContentObserver? = null
    @Volatile private var closed = false
    @Volatile private var truncated = false

    /** Starts watching. Returns true when every folder is covered by inotify (= instant & reliable). */
    fun start(): Boolean {
        val root = if (instantSupported()) resolvePath(tree) else null
        if (root != null) {
            watchTree(root)
            if (observers.isNotEmpty() && !truncated) return true
        }
        // Fallback: SAF change notifications
        try {
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val co = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) { if (!closed) onChange() }
            }
            ctx.contentResolver.registerContentObserver(uri, true, co)
            contentObserver = co
        } catch (_: Exception) {}
        return false
    }

    fun close() {
        closed = true
        synchronized(observers) {
            observers.values.forEach { try { it.stopWatching() } catch (_: Exception) {} }
            observers.clear()
        }
        contentObserver?.let { try { ctx.contentResolver.unregisterContentObserver(it) } catch (_: Exception) {} }
        contentObserver = null
    }

    private fun watchTree(dir: File) {
        if (closed) return
        val path = dir.absolutePath
        synchronized(observers) {
            if (observers.containsKey(path)) return
            if (observers.size >= MAX_DIRS) { truncated = true; return }
            @Suppress("DEPRECATION")
            val obs = object : FileObserver(path, MASK) {
                override fun onEvent(event: Int, name: String?) {
                    if (closed) return
                    val e = event and FileObserver.ALL_EVENTS
                    if (name != null && IGNORED_PREFIXES.any { name.startsWith(it) }) return
                    val child = if (name != null) File(dir, name) else null
                    val isDir = child?.isDirectory == true
                    if (recursive && isDir && (e and (FileObserver.CREATE or FileObserver.MOVED_TO)) != 0) watchTree(child!!)
                    if ((e and (FileObserver.DELETE_SELF or FileObserver.MOVE_SELF)) != 0) unwatch(path)
                    // A new file is only being created – its writer is not done. CLOSE_WRITE says "write complete".
                    if (e == FileObserver.CREATE && !isDir) return
                    if (e == FileObserver.CLOSE_WRITE && name != null && !accept(name)) return
                    onChange()
                }
            }
            observers[path] = obs
            obs.startWatching()
        }
        if (recursive) {
            dir.listFiles()?.forEach { if (it.isDirectory) watchTree(it) }
        }
    }

    private fun unwatch(path: String) {
        synchronized(observers) { observers.remove(path)?.let { try { it.stopWatching() } catch (_: Exception) {} } }
    }

    companion object {
        private const val MAX_DIRS = 4000
        private const val MASK = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or
            FileObserver.CREATE or FileObserver.DELETE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
        /** Android's MediaStore writes ".pending-…" / ".trashed-…" temp files; the real event comes on rename. */
        private val IGNORED_PREFIXES = listOf(".pending-", ".trashed-")

        /** inotify on shared storage needs "All files access" (Android 11+). */
        fun instantSupported(): Boolean =
            Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

        /** Maps a SAF tree of the internal storage / SD card to its real folder, or null. */
        fun resolvePath(tree: Uri): File? {
            if (tree.authority != "com.android.externalstorage.documents") return null
            val docId = try { DocumentsContract.getTreeDocumentId(tree) } catch (_: Exception) { return null }
            val volume = docId.substringBefore(':')
            val rel = docId.substringAfter(':', "")
            val base = if (volume.equals("primary", ignoreCase = true)) Environment.getExternalStorageDirectory()
            else File("/storage/$volume")
            val f = if (rel.isEmpty()) base else File(base, rel)
            return if (f.isDirectory && f.canRead()) f else null
        }
    }
}
