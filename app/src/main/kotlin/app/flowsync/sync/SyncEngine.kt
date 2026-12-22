package app.flowsync.sync

import app.flowsync.fs.CancellableInputStream
import app.flowsync.fs.Endpoint
import app.flowsync.fs.PathUtil
import app.flowsync.fs.RemoteFile
import app.flowsync.fs.SyncCancelledException
import app.flowsync.model.SyncMode
import app.flowsync.model.SyncProfile
import app.flowsync.util.Format
import java.io.IOException

/** The source file changed while it was being copied – the copy is incomplete. */
class SourceChangedException(msg: String) : IOException(msg)

class SyncStats {
    @Volatile var copied = 0
    @Volatile var skipped = 0
    @Volatile var deleted = 0
    @Volatile var failed = 0
    /** Files skipped because they are still being written (or changed while copying). */
    @Volatile var unstable = 0
    @Volatile var bytes = 0L
}

/**
 * One-way sync source -> destination.
 * A file is copied when it is missing, its size differs, or the source is newer than the destination.
 * (Not "different mtime": many back-ends can't preserve mtime, so only "source newer" is reliable.)
 */
class SyncEngine(
    private val profile: SyncProfile,
    private val src: Endpoint,
    private val dst: Endpoint,
    private val isCancelled: () -> Boolean,
    private val log: (String) -> Unit,
    private val progress: (String, SyncStats) -> Unit
) {
    val stats = SyncStats()
    private val matcher = FileMatcher(profile.filter)
    private val mode = profile.mode

    fun run(): SyncStats {
        src.checkAvailable()
        dst.checkAvailable()
        dst.mkdirs("")
        syncDir("")
        return stats
    }

    private fun check() { if (isCancelled()) throw SyncCancelledException() }

    private fun syncDir(rel: String) {
        check()
        progress(if (rel.isEmpty()) "Scanning…" else "Scanning $rel", stats)
        var srcList = src.list(rel)
        val dstMap = dst.list(rel).associateBy { it.name }

        // Safety net: never wipe a destination because the source was momentarily unreadable/empty.
        if (rel.isEmpty() && mode == SyncMode.MIRROR && srcList.isEmpty() && dstMap.isNotEmpty()) {
            throw IOException("Source is empty – Mirror refused to delete the destination")
        }

        // An empty sub-folder listing next to a non-empty destination could be a read hiccup: look twice before Mirror deletes.
        if (rel.isNotEmpty() && mode == SyncMode.MIRROR && srcList.isEmpty() && dstMap.isNotEmpty()) {
            Thread.sleep(2000)
            srcList = src.list(rel)
        }

        val seen = HashSet<String>()
        for (f in srcList) {
            check()
            seen += f.name
            if (profile.filter.skipHidden && f.name.startsWith(".")) continue
            val childRel = PathUtil.join(rel, f.name)

            if (f.isDir) {
                if (!profile.includeSubfolders) continue
                val d = dstMap[f.name]
                try {
                    if (d != null && !d.isDir) dst.delete(childRel, false)
                    if (d == null || !d.isDir) dst.mkdirs(childRel)   // empty folders are copied too
                    syncDir(childRel)
                    if (mode == SyncMode.MOVE && src.list(childRel).isEmpty()) src.delete(childRel, true)
                } catch (e: SyncCancelledException) { throw e }
                catch (e: Exception) {
                    stats.failed++
                    log("FAILED folder $childRel: ${e.message ?: e.javaClass.simpleName}")
                }
                continue
            }

            if (!matcher.accepts(f)) continue
            val d = dstMap[f.name]
            try {
                val needsCopy = d == null || d.isDir || d.size != f.size || f.modified > d.modified + TOLERANCE_MS
                // Only transfer a file once its write is complete: untouched for QUIET_MS, and unchanged after the copy.
                if ((needsCopy || mode == SyncMode.MOVE) && stillWriting(f)) {
                    stats.unstable++
                    log("WAIT    $childRel  (still being written)")
                    continue
                }
                if (needsCopy) {
                    if (d != null && d.isDir) deleteTree(dst, childRel, true)
                    copy(childRel, f)
                } else {
                    stats.skipped++
                }
                if (mode == SyncMode.MOVE) {
                    verifyDestination(childRel, f)   // never delete the source unless the copy is proven complete
                    src.delete(childRel, false)
                    stats.deleted++
                    log("MOVED   $childRel")
                }
            } catch (e: SyncCancelledException) { throw e }
            catch (e: SourceChangedException) {
                check()
                stats.unstable++
                log("WAIT    $childRel  (${e.message})")
            }
            catch (e: Exception) {
                check()
                stats.failed++
                log("FAILED  $childRel: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        if (mode == SyncMode.MIRROR) {
            for ((name, d) in dstMap) {
                check()
                if (name in seen) continue
                if (!d.isDir && !matcher.accepts(d)) continue // not part of the filtered set -> leave alone
                val childRel = PathUtil.join(rel, name)
                try {
                    deleteTree(dst, childRel, d.isDir)
                    log("DELETED $childRel")
                } catch (e: SyncCancelledException) { throw e }
                catch (e: Exception) {
                    stats.failed++
                    log("FAILED delete $childRel: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun stillWriting(f: RemoteFile): Boolean {
        if (f.modified <= 0) return false
        val age = System.currentTimeMillis() - f.modified
        return age in 0 until QUIET_MS          // a time in the future (other clock) is left to the after-copy check
    }

    private fun parentOf(rel: String) = rel.substringBeforeLast('/', "")

    private fun copy(rel: String, f: RemoteFile) {
        progress("Copying $rel", stats)
        var read = 0L
        src.read(rel).use { raw ->
            val ins = CancellableInputStream(raw, isCancelled) { n -> stats.bytes += n; read += n }
            dst.write(rel, ins, f.size, f.modified)
        }
        // The file must be exactly as it was when we started: same size, same time, all bytes read.
        val after = src.list(parentOf(rel)).firstOrNull { it.name == f.name }
        val changed = after == null || after.size != f.size ||
            (f.modified > 0 && after.modified > 0 && after.modified != f.modified) ||
            (f.size > 0 && read != f.size)
        if (changed) throw SourceChangedException("changed while copying")
        stats.copied++
        log("COPIED  $rel  (${Format.bytes(f.size)})")
    }

    private fun verifyDestination(rel: String, f: RemoteFile) {
        val d = dst.list(parentOf(rel)).firstOrNull { it.name == f.name }
        if (d == null || d.isDir || (f.size > 0 && d.size != f.size))
            throw IOException("copy of $rel not verified on the destination – source kept")
    }

    private fun deleteTree(ep: Endpoint, rel: String, isDir: Boolean) {
        check()
        if (isDir) {
            for (c in ep.list(rel)) deleteTree(ep, PathUtil.join(rel, c.name), c.isDir)
            ep.delete(rel, true)
        } else {
            ep.delete(rel, false)
            stats.deleted++
        }
    }

    companion object {
        const val TOLERANCE_MS = 2000L
        /** A file untouched for this long counts as completely written. */
        const val QUIET_MS = 5_000L
    }
}
