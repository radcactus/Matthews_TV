package app.marquee.tv.data

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Keeps your ratings, watched marks and Watch later list the same on every TV.
 *
 * They're stored in your Stremio account as one hidden library entry (removed,
 * so no Stremio app lists it). Changes from different TVs are merged item by
 * item (see WatchStore.mergeRemote); only if two TVs change the same title does
 * the later upload win. Each TV checks for changes when it starts, wakes up, or
 * refreshes, and again just before it uploads.
 */
object CloudSync {
    private const val TAG = "CloudSync"
    const val ITEM_ID = "matthewstv:sync"
    private const val PREFIX = "MTV1:"
    private val pushPending = AtomicBoolean(false)
    private val lock = Mutex()

    fun init() {
        WatchStore.onChanged = { schedulePush() }
    }

    private fun schedulePush() {
        if (!pushPending.compareAndSet(false, true)) return
        Repo.scope.launch {
            delay(4_000)        // gather quick changes into one upload
            pushPending.set(false)
            push()
        }
    }

    private suspend fun push() = lock.withLock {
        val key = Repo.prefs.authKey ?: return@withLock
        runCatching {
            // Look first: another TV may have changed something since our last download.
            val remote = StremioApi.libraryItem(key, ITEM_ID)?.let(::LibItem)
            if (remote != null) {
                merge(remote)
                if (!WatchStore.hasUnsent()) return@runCatching
            }
            val json = WatchStore.exportJson()
            // Always later than the copy it replaces, even if this TV's clock is behind.
            val at = maxOf(System.currentTimeMillis(), WatchStore.syncedAt + 1, (remote?.mtime ?: 0L) + 1)
            val item = Repo.newLibraryItem(
                id = ITEM_ID, type = "other", name = PREFIX + pack(json), poster = null, nowIso = Dates.iso(at),
            )
            StremioApi.putLibrary(key, listOf(item))
            WatchStore.markSent(json, at)
        }.onFailure { Log.w(TAG, "push failed", it) }     // still unsent: goes out after the next download
    }

    /** Looks at the library just downloaded: takes in other TVs' changes, and sends ours if they're missing. */
    suspend fun pull(library: List<LibItem>) = lock.withLock {
        library.firstOrNull { it.id == ITEM_ID }?.let(::merge)
        if (WatchStore.hasUnsent()) schedulePush()
    }

    private fun merge(remote: LibItem) {
        val json = runCatching { unpack(remote.name.removePrefix(PREFIX)) }.getOrNull() ?: return
        if (WatchStore.mergeRemote(json, remote.mtime) == true) Repo.refreshPersonalRows()
    }

    private fun pack(s: String): String {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(s.toByteArray()) }
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun unpack(s: String): String =
        GZIPInputStream(ByteArrayInputStream(Base64.decode(s, Base64.NO_WRAP))).use { it.readBytes().toString(Charsets.UTF_8) }

    @Suppress("unused")
    private fun JsonObject.withName(n: String) = JsonObject(toMutableMap().apply { put("name", JsonPrimitive(n)) })
}
