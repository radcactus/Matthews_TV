package app.marquee.tv.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap

object Repo {
    private const val TAG = "Marquee"
    const val CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    lateinit var prefs: Prefs
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val addons = MutableStateFlow<List<Addon>>(emptyList())
    val library = MutableStateFlow<List<LibItem>>(emptyList())
    val progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    val home = MutableStateFlow<List<HomeRow>>(emptyList())
    val loading = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val signedIn = MutableStateFlow(false)

    /** A title to open, set when the app is launched from the TV home screen. */
    val deepLink = MutableStateFlow<MetaPreview?>(null)

    private val metaCache = ConcurrentHashMap<String, MetaDetail>()
    private val catalogCache = ConcurrentHashMap<String, Pair<Long, List<MetaPreview>>>()
    private val gate = Semaphore(8)
    private val homeSlots = ConcurrentSkipListMap<Int, HomeRow>()
    private var refreshJob: Job? = null

    // Slot order on the home screen.
    private const val SLOT_CONTINUE = 0
    /** Titles per row on Home. */
    const val ROW_SIZE = 50
    private const val SLOT_LATER = 2
    const val SLOT_HOLIDAY = 5
    const val SLOT_PICKS = 10
    const val SLOT_BECAUSE = 20      // 20..29
    const val SLOT_GENRE = 40        // 40..59
    const val SLOT_BLENDS = 60       // 60..79, themed rows (see Blends)
    private const val SLOT_WATCHED = 90
    private const val SLOT_LIBRARY = 95
    // Your Stremio addons' catalogs come after all of your own rows.
    private const val SLOT_CATALOGS = 1_000

    /** Rows that may repeat titles shown elsewhere (they're your own lists). */
    private val exemptFromDedupe = setOf("continue", "later", "library", "watched")

    private lateinit var homeFile: java.io.File
    @Volatile private var firstLoadDone = false
    private val publishPending = java.util.concurrent.atomic.AtomicBoolean(false)

    fun init(context: Context) {
        homeFile = java.io.File(context.filesDir, "home.json")
        prefs = Prefs(context)
        Tmdb.init(context)
        scope.launch { DeviceCaps.init(context) }     // lists the TV's decoders; slow-ish, off the main thread
        WatchStore.init(context)
        CloudSync.init()
        Seasonal.init(context)
        WatchNext.init(context)
        signedIn.value = prefs.authKey != null
        progress.value = prefs.loadProgress()
        prefs.addonsJson?.let { json ->
            runCatching { addons.value = parseCollection(Http.json.parseToJsonElement(json) as JsonArray) }
        }
        // While the app is open, check every 30 minutes (catches midnight and long sessions).
        scope.launch {
            while (true) {
                delay(30 * 60_000L)
                refreshIfStale()
            }
        }
        scope.launch {
            // Show last time's Home straight away while fresh rows load.
            runCatching {
                val saved = Http.json.decodeFromString(ListSerializer(HomeRow.serializer()), homeFile.readText())
                home.value = listOf(continueWatching()).filter { it.items.isNotEmpty() } + saved.filter { it.key != "continue" }
            }
            refresh()
        }
    }

    // ---- account & sync ---------------------------------------------------

    suspend fun login(email: String, password: String) {
        val key = StremioApi.login(email.trim(), password)
        prefs.authKey = key
        prefs.email = email.trim()
        signedIn.value = true
        homeSlots.clear()
        refresh()
    }

    fun logout() {
        val key = prefs.authKey
        prefs.authKey = null
        prefs.email = null
        prefs.addonsJson = null
        WatchNext.clearAll()
        WatchStore.forgetSync()
        signedIn.value = false
        library.value = emptyList()
        homeSlots.clear()
        home.value = emptyList()
        scope.launch { key?.let { StremioApi.logout(it) } }
        refresh()
    }

    @Volatile private var lastRefresh = 0L
    @Volatile private var lastRefreshDay = -1

    private fun dayOfYear() = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_YEAR)

    /**
     * Refreshes when Home is out of date: a new day (new themed rows, holiday
     * row, picks) or more than 3 hours since the last refresh.
     */
    fun refreshIfStale() {
        val stale = System.currentTimeMillis() - lastRefresh > 3 * 60 * 60_000L || dayOfYear() != lastRefreshDay
        if (stale && refreshJob?.isActive != true) refresh()
    }

    fun refresh(): Job {
        lastRefresh = System.currentTimeMillis()
        lastRefreshDay = dayOfYear()
        refreshJob?.cancel()
        val job = scope.launch {
            loading.value = true
            error.value = null
            try {
                val key = prefs.authKey
                if (key != null) {
                    val raw = StremioApi.addonCollection(key)
                    prefs.addonsJson = raw.toString()
                    addons.value = parseCollection(raw)
                    library.value = StremioApi.library(key).map(::LibItem)
                    lastPull = System.currentTimeMillis()
                    WatchStore.setStremioWatched(library.value)
                    CloudSync.pull(library.value)
                } else {
                    addons.value = listOfNotNull(
                        runCatching { AddonClient.manifest(CINEMETA) }.getOrNull() ?: fallbackCinemeta()
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "refresh failed", e)
                error.value = "Couldn't reach Stremio (${e.message}). Showing what's cached."
                if (addons.value.isEmpty()) addons.value = listOf(fallbackCinemeta())
            }
            catalogCache.clear()
            loadHome()
            loading.value = false
        }
        refreshJob = job
        return job
    }

    private fun parseCollection(raw: JsonArray): List<Addon> = raw.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val url = o.str("transportUrl") ?: return@mapNotNull null
        val manifest = o.obj("manifest") ?: return@mapNotNull null
        Addon.parse(url, manifest)
    }

    private fun fallbackCinemeta() = Addon(
        transportUrl = CINEMETA,
        id = "com.linvo.cinemeta",
        name = "Cinemeta",
        types = listOf("movie", "series"),
        idPrefixes = listOf("tt"),
        resources = listOf(ResourceDef("catalog", null, null), ResourceDef("meta", null, null)),
        catalogs = listOf("movie", "series").map {
            CatalogDef(it, "top", "Popular", listOf(ExtraDef("genre", false, emptyList()), ExtraDef("search", false, emptyList()), ExtraDef("skip", false, emptyList())))
        },
    )

    val cinemeta: Addon
        get() = addons.value.firstOrNull { it.id == "com.linvo.cinemeta" } ?: fallbackCinemeta()

    // ---- addon fetches (cached) -------------------------------------------

    suspend fun catalog(addon: Addon, type: String, id: String, extra: Map<String, String> = emptyMap()): List<MetaPreview> {
        val key = "${addon.base}|$type|$id|$extra"
        catalogCache[key]?.let { (t, v) -> if (System.currentTimeMillis() - t < 30 * 60_000) return v }
        val v = gate.withPermit { AddonClient.catalog(addon, type, id, extra) }.distinctBy { it.id }
        catalogCache[key] = System.currentTimeMillis() to v
        return v
    }

    suspend fun meta(type: String, id: String): MetaDetail? {
        metaCache["$type/$id"]?.let { return it }
        val candidates = addons.value.filter { it.supports("meta", type, id) }
            .ifEmpty { if (id.startsWith("tt")) listOf(cinemeta) else emptyList() }
        for (a in candidates) {
            val m = runCatching { gate.withPermit { AddonClient.meta(a, type, id) } }.getOrNull()
            if (m != null) {
                metaCache["$type/$id"] = m
                return m
            }
        }
        return null
    }

    /** Streams from every addon that serves them, emitted as each addon answers. */
    fun streams(type: String, videoId: String): Flow<Pair<Addon, List<Stream>>> = channelFlow {
        val sources = addons.value.filter { it.supports("stream", type, videoId) }
        for (a in sources) {
            launch {
                val s = runCatching { AddonClient.streams(a, type, videoId) }.getOrDefault(emptyList())
                send(a to s)
            }
        }
    }

    /** Stremio's own OpenSubtitles addon, used when none of your addons serve subtitles. */
    private const val OPENSUBTITLES = "https://opensubtitles-v3.strem.io/manifest.json"

    /** Subtitles from every subtitles addon, like Stremio's subtitle menu. */
    suspend fun subtitles(type: String, videoId: String): List<Pair<Addon, SubtitleFile>> = coroutineScope {
        val sources = addons.value.filter { it.supports("subtitles", type, videoId) }.ifEmpty {
            listOfNotNull(runCatching { AddonClient.manifest(OPENSUBTITLES) }.getOrNull())
        }
        sources.map { a ->
            async { runCatching { AddonClient.subtitles(a, type, videoId) }.getOrDefault(emptyList()).map { a to it } }
        }.awaitAll().flatten().distinctBy { it.second.url }
    }

    fun streamSourceCount(type: String, videoId: String) =
        addons.value.count { it.supports("stream", type, videoId) }

    /** One row per catalog that supports search. */
    fun search(query: String): Flow<HomeRow> = channelFlow {
        addons.value.forEach { a ->
            a.catalogs.filter { it.supports("search") }.forEach { c ->
                launch {
                    val items = runCatching { catalog(a, c.type, c.id, mapOf("search" to query)) }.getOrDefault(emptyList())
                    if (items.isNotEmpty()) {
                        send(HomeRow("${a.catalogKey(c)}?q=$query", "${c.name} · ${typeLabel(c.type)} · ${a.name}", items.map { RowItem(it) }))
                    }
                }
            }
        }
    }

    fun typeLabel(type: String) = when (type) {
        "movie" -> "Movies"
        "series" -> "Series"
        "tv" -> "TV"
        "channel" -> "Channels"
        else -> type.replaceFirstChar { it.uppercase() }
    }

    // ---- home -------------------------------------------------------------

    /**
     * Each title appears in only one row: the first one it shows up in, top
     * to bottom. Your own lists (Continue watching, Watch again, Library) are
     * left whole. Rows left with only a handful of titles are dropped.
     */
    /**
     * Rows arrive one by one from many sources; batch them so the screen
     * redraws a few times instead of dozens. Until the first load finishes
     * (or 4 seconds pass), the saved Home from last time stays up.
     */
    private fun publish() {
        if (!publishPending.compareAndSet(false, true)) return
        scope.launch {
            delay(120)
            publishPending.set(false)
            if (firstLoadDone || home.value.isEmpty()) publishNow()
        }
    }

    private fun publishNow() {
        val seen = HashSet<String>()
        val rows = mutableListOf<HomeRow>()
        for (row in homeSlots.values.distinctBy { it.key }) {
            if (row.items.isEmpty()) continue
            if (row.key in exemptFromDedupe) {
                rows += row
                if (row.key == "continue") row.items.forEach { seen += it.meta.id }
                continue
            }
            // Rows get extra titles so they still have up to 50 after repeats are removed.
            val fresh = row.items.filter { it.meta.id !in seen }.take(ROW_SIZE)
            if (fresh.size < minOf(5, row.items.size)) continue
            fresh.forEach { seen += it.meta.id }
            rows += row.copy(items = fresh)
        }
        home.value = rows
    }

    /** Rebuilds the rows that depend on what you've watched and rated. */
    fun refreshPersonalRows() {
        putHomeRow(SLOT_CONTINUE, continueWatching())
        putHomeRow(SLOT_LATER, watchLater())
        putHomeRow(SLOT_WATCHED, watchAgain())
        scope.launch { runCatching { Recommender.build() }.onFailure { Log.w(TAG, "recs failed", it) } }
    }

    private fun watchLater() =
        HomeRow("later", "Watch later", WatchStore.laterTitles().take(ROW_SIZE).map { RowItem(it) })

    private fun watchAgain() =
        HomeRow("watched", "Watch again", WatchStore.watchedTitles().take(ROW_SIZE).map { RowItem(it) })

    /** Drops rows in [from, until) left over from a previous refresh. */
    fun clearSlots(from: Int, end: Int) {
        homeSlots.keys.filter { it in from until end }.forEach { homeSlots.remove(it) }
        publish()
    }

    fun putHomeRow(slot: Int, row: HomeRow?) {
        if (row == null || row.items.isEmpty()) homeSlots.remove(slot) else homeSlots[slot] = row
        publish()
    }

    private suspend fun loadHome() = coroutineScope {
        // Clear catalog slots that may no longer exist (hidden, uninstalled).
        homeSlots.keys.filter { it >= SLOT_CATALOGS }.forEach { homeSlots.remove(it) }
        putHomeRow(SLOT_CONTINUE, continueWatching())

        val jobs = mutableListOf<Job>()
        var slot = SLOT_CATALOGS
        val hidden = prefs.hiddenCatalogs
        val seen = HashSet<String>()
        for (addon in addons.value) for (cat in addon.catalogs) {
            if (cat.needsExtra || addon.catalogKey(cat) in hidden || !seen.add(addon.catalogKey(cat))) continue
            val s = slot++
            jobs += launch {
                val items = runCatching { catalog(addon, cat.type, cat.id) }.getOrDefault(emptyList())
                putHomeRow(s, HomeRow(addon.catalogKey(cat), "${cat.name} · ${typeLabel(cat.type)}", items.map { RowItem(it) }))
            }
        }
        jobs += launch { runCatching { Recommender.build() }.onFailure { Log.w(TAG, "recs failed", it) } }
        jobs += launch { runCatching { Seasonal.build() }.onFailure { Log.w(TAG, "seasonal failed", it) } }
        putHomeRow(SLOT_LATER, watchLater())
        putHomeRow(SLOT_WATCHED, watchAgain())

        val lib = library.value.filter { it.inLibrary }.sortedByDescending { it.mtime }.take(ROW_SIZE)
        putHomeRow(SLOT_LIBRARY, HomeRow("library", "Your library", lib.map { RowItem(it.preview()) }))
        val reveal = launch {
            delay(4_000)
            firstLoadDone = true
            publishNow()
        }
        jobs.joinAll()
        reveal.cancel()
        firstLoadDone = true
        publishNow()
        // Remember this Home for an instant start next time.
        runCatching {
            homeFile.writeText(Http.json.encodeToString(ListSerializer(HomeRow.serializer()), home.value))
        }
    }

    fun catalogsForSettings(): List<Pair<Addon, CatalogDef>> =
        addons.value.flatMap { a -> a.catalogs.filter { !it.needsExtra }.map { a to it } }
            .distinctBy { (a, c) -> a.catalogKey(c) }

    fun setCatalogHidden(key: String, hidden: Boolean) {
        prefs.hiddenCatalogs = if (hidden) prefs.hiddenCatalogs + key else prefs.hiddenCatalogs - key
        scope.launch { loadHome() }
    }

    // ---- watch progress ---------------------------------------------------

    private data class Watch(
        val id: String, val type: String, val name: String, val poster: String?,
        val videoId: String?, val position: Long, val duration: Long, val updated: Long,
        val upNext: Boolean, val done: Boolean, val label: String?,
    )

    private fun watches(): List<Watch> {
        val fromLib = library.value.filter { if (it.timeOffset > 0) !it.removed || it.temp else it.lastWatched > 0 }.map {
            // An offset of 1 ms is how Stremio (and syncToStremio) says "next episode,
            // from the start"; 0 means it was finished, maybe on another TV.
            val upNext = it.timeOffset == 1L && it.type != "movie" && it.videoId != null
            Watch(it.id, it.type, it.name, it.poster, it.videoId, it.timeOffset, it.duration, it.lastWatched, upNext, it.timeOffset <= 0, null)
        }
        val local = progress.value.values.map {
            Watch(it.id, it.type, it.name, it.poster, it.videoId, it.position, it.duration, it.updatedAt, it.upNext, it.done, it.label)
        }
        // Local first: it wins a tie, and knows the episode label.
        return (local + fromLib).groupBy { it.id }.values.map { it.maxBy { w -> w.updated } }
    }

    fun continueWatching(): HomeRow {
        val items = watches()
            .filter { !it.done && (it.upNext || (it.duration > 0 && it.position.toFloat() / it.duration < 0.95f)) }
            .sortedByDescending { it.updated }
            .take(30)
            .map { w ->
                val ep = w.label ?: episodeLabel(w.videoId)
                RowItem(
                    meta = MetaPreview(id = w.id, type = w.type, name = w.name, poster = w.poster),
                    progress = if (w.upNext || w.duration <= 0) null else w.position.toFloat() / w.duration,
                    caption = when {
                        w.upNext -> "Up next · ${ep.orEmpty()}"
                        ep != null -> ep
                        else -> null
                    },
                )
            }
        return HomeRow("continue", "Continue watching", items)
    }

    /** Where to resume a title: (videoId, positionMs). */
    fun resumePoint(id: String): Pair<String?, Long> {
        val w = watches().firstOrNull { it.id == id } ?: return null to 0L
        if (w.done) return null to 0L
        val finished = w.duration > 0 && w.position.toFloat() / w.duration >= 0.95f
        return w.videoId to (if (w.upNext || finished) 0L else w.position)
    }

    fun watchedIds(): Set<String> =
        library.value.filter { it.everWatched || it.inLibrary }.map { it.id }.toSet() + progress.value.keys +
            WatchStore.excludedIds()

    /** Seeds for recommendations: recently watched titles, newest first. */
    fun historySeeds(limit: Int = 25): List<MetaPreview> {
        val lib = library.value.filter { it.everWatched || it.inLibrary }
            .map { it.preview() to maxOf(it.lastWatched, it.mtime) }
        val local = progress.value.values.map { MetaPreview(it.id, it.type, it.name, it.poster) to it.updatedAt }
        return (lib + local).sortedByDescending { it.second }.map { it.first }
            .filter { it.id.startsWith("tt") && (it.type == "movie" || it.type == "series") }
            .distinctBy { it.id }.take(limit)
    }

    fun saveProgress(p: Progress, finished: Boolean, nextVideoId: String?, nextLabel: String?, sync: Boolean) {
        val map = progress.value.toMutableMap()
        val now = System.currentTimeMillis()
        map[p.id] = when {
            finished && nextVideoId != null ->
                p.copy(videoId = nextVideoId, position = 0, upNext = true, label = nextLabel, updatedAt = now)
            finished -> p.copy(done = true, updatedAt = now)
            else -> p.copy(updatedAt = now, upNext = false, done = false)
        }
        progress.value = map
        prefs.saveProgress(map)
        if (finished) {
            WatchStore.markFinished(p.id, p.type, p.videoId, p.name, p.poster)
            putHomeRow(SLOT_WATCHED, watchAgain())
            putHomeRow(SLOT_LATER, watchLater())      // finished titles drop off it
        }
        putHomeRow(SLOT_CONTINUE, continueWatching())
        WatchNext.update(map[p.id]!!)
        if (sync) scope.launch { syncToStremio(p, finished, nextVideoId, now) }
    }

    /**
     * A Stremio library entry for a title that isn't in your library, shaped
     * like the ones Stremio's own apps make when you watch something without
     * adding it: hidden from the library ("temp"), shown in Continue watching.
     */
    fun newLibraryItem(id: String, type: String, name: String, poster: String?, nowIso: String): JsonObject =
        buildJsonObject {
            put("_id", id)
            put("name", name)
            put("type", type)
            if (poster != null) put("poster", poster) else put("poster", JsonNull)
            put("posterShape", "poster")
            put("removed", true)
            put("temp", id != CloudSync.ITEM_ID)
            put("_ctime", nowIso)
            put("_mtime", nowIso)
            putJsonObject("state") {
                put("lastWatched", nowIso)
                put("timeWatched", 0)
                put("timeOffset", 0)
                put("overallTimeWatched", 0)
                put("timesWatched", 0)
                put("flaggedWatched", 0)
                put("duration", 0)
                put("video_id", JsonNull)
                put("watched", JsonNull)
                put("noNotif", false)
            }
            putJsonObject("behaviorHints") {
                put("defaultVideoId", JsonNull)
                put("featuredVideoId", JsonNull)
                put("hasScheduledVideos", false)
            }
        }

    /** "Mark as not watched": clears our own mark and, for movies, Stremio's. */
    fun markUnwatched(id: String) {
        WatchStore.markUnwatched(id)
        refreshPersonalRows()
        val key = prefs.authKey ?: return
        if (!prefs.syncProgress) return
        val item = library.value.firstOrNull { it.id == id && it.type == "movie" } ?: return
        if (item.timesWatched <= 0 && !item.flaggedWatched) return
        val state = JsonObject(
            item.raw.obj("state").orEmpty() + mapOf("timesWatched" to JsonPrimitive(0), "flaggedWatched" to JsonPrimitive(0)),
        )
        val newItem = JsonObject(item.raw + mapOf("state" to state, "_mtime" to JsonPrimitive(Dates.iso(System.currentTimeMillis()))))
        library.value = library.value.map { if (it.id == id) LibItem(newItem) else it }
        scope.launch {
            runCatching { StremioApi.putLibrary(key, listOf(newItem)) }.onFailure { Log.w(TAG, "unwatch failed", it) }
        }
    }

    @Volatile private var lastPull = 0L

    /**
     * Downloads your Stremio library again so this TV picks up where another
     * TV left off (and gets its ratings / Watch later). At most every 30s.
     */
    fun pullLibrary(force: Boolean = false) {
        val key = prefs.authKey ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastPull < 30_000) return
        lastPull = now
        scope.launch {
            runCatching { StremioApi.library(key).map(::LibItem) }
                .onSuccess { lib ->
                    library.value = lib
                    WatchStore.setStremioWatched(lib)
                    CloudSync.pull(lib)
                    putHomeRow(SLOT_CONTINUE, continueWatching())
                }
                .onFailure { Log.w(TAG, "library pull failed", it) }
        }
    }

    /**
     * Writes your place in a title to Stremio, so any TV (or Stremio itself)
     * can resume from it. Titles not in your library get a hidden entry, the
     * way Stremio does it. After an episode ends, the next one is saved as
     * "up next" so the other TVs offer it too.
     */
    private suspend fun syncToStremio(p: Progress, finished: Boolean, nextVideoId: String?, nowMs: Long) {
        val key = prefs.authKey ?: return
        if (!prefs.syncProgress) return
        val now = Dates.iso(nowMs)
        val item = library.value.firstOrNull { it.id == p.id }
            ?: LibItem(newLibraryItem(p.id, p.type, p.name, p.poster, now))
        val state = item.raw.obj("state")?.toMutableMap() ?: return
        val upNext = finished && nextVideoId != null
        state["timeOffset"] = JsonPrimitive(
            when {
                upNext -> 1                 // next episode, from the start
                finished -> 0
                else -> p.position
            },
        )
        state["duration"] = JsonPrimitive(if (upNext) 0 else p.duration)
        state["video_id"] = JsonPrimitive(if (upNext) nextVideoId else p.videoId)
        state["lastWatched"] = JsonPrimitive(now)
        if (finished) {
            state["timesWatched"] = JsonPrimitive((JsonObject(state).long("timesWatched") ?: 0) + 1)
            if (p.type == "movie") state["flaggedWatched"] = JsonPrimitive(1)
        }
        val updated = item.raw.toMutableMap()
        updated["state"] = JsonObject(state)
        updated["_mtime"] = JsonPrimitive(now)
        // Like Stremio: watching something you'd removed from the library makes it
        // a hidden entry again. Otherwise the other TVs skip it as removed.
        if (item.removed) updated["temp"] = JsonPrimitive(true)
        val newItem = JsonObject(updated)
        runCatching { StremioApi.putLibrary(key, listOf(newItem)) }
            .onSuccess { library.value = library.value.filter { it.id != p.id } + LibItem(newItem) }
            .onFailure { Log.w(TAG, "sync failed", it) }
    }
}
