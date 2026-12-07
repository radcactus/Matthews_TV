package app.marquee.tv.data

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * so no Stremio app lists it). Whichever TV changed something last wins;
 * each TV checks for a newer copy when it starts, wakes up, or refreshes.
 */
object CloudSync {
    private const val TAG = "CloudSync"
    const val ITEM_ID = "matthewstv:sync"
    private const val PREFIX = "MTV1:"
    private val pushPending = AtomicBoolean(false)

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

    private suspend fun push() {
        val key = Repo.prefs.authKey ?: return
        val stamp = Dates.iso(WatchStore.changedAt.takeIf { it > 0 } ?: System.currentTimeMillis())
        val item = Repo.newLibraryItem(
            id = ITEM_ID, type = "other", name = PREFIX + pack(WatchStore.exportJson()), poster = null, nowIso = stamp,
        )
        runCatching { StremioApi.putLibrary(key, listOf(item)) }.onFailure { Log.w(TAG, "push failed", it) }
    }

    /** Looks at the library just downloaded: takes a newer copy from another TV, or sends ours if it's newer. */
    fun pull(library: List<LibItem>) {
        val remote = library.firstOrNull { it.id == ITEM_ID }
        if (remote == null) {
            if (WatchStore.changedAt > 0) schedulePush()
            return
        }
        val remoteAt = remote.mtime
        when {
            remoteAt > WatchStore.changedAt + 1_000 -> {
                val json = remote.name.removePrefix(PREFIX).let { runCatching { unpack(it) }.getOrNull() } ?: return
                if (WatchStore.importJson(json, remoteAt)) Repo.refreshPersonalRows()
            }
            WatchStore.changedAt > remoteAt + 1_000 -> schedulePush()
        }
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
