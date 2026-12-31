package app.marquee.tv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import app.marquee.tv.data.Progress
import app.marquee.tv.data.Repo
import app.marquee.tv.data.Stream
import app.marquee.tv.data.StreamChecker
import app.marquee.tv.data.StreamRank
import app.marquee.tv.data.SubtitleFile
import app.marquee.tv.ui.Accent
import app.marquee.tv.ui.ActionButton
import app.marquee.tv.ui.MarqueeTheme
import app.marquee.tv.ui.Panel
import app.marquee.tv.ui.Pill
import app.marquee.tv.ui.PlayerIcons
import app.marquee.tv.ui.Raised
import app.marquee.tv.ui.TextDim
import app.marquee.tv.ui.TextFaint
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.Locale

/**
 * The built-in player, powered by VLC's engine (libVLC) inside Matthews TV.
 * Plays nearly any format (MKV, HEVC, AV1, DTS, TrueHD, embedded subtitles)
 * without leaving the app.
 */
class VlcPlayerActivity : ComponentActivity() {

    private lateinit var libVlc: LibVLC
    private lateinit var mp: MediaPlayer
    private lateinit var videoLayout: VLCVideoLayout
    private var attached = false
    private var saver: Job? = null
    private var saved = false
    private var everPlayed = false
    private var handedOff = false

    private lateinit var url: String
    private lateinit var target: PlayTarget
    private var headers: Map<String, String> = emptyMap()

    // UI state
    private var position by mutableLongStateOf(0L)
    private var length by mutableLongStateOf(0L)
    private var playing by mutableStateOf(false)
    private var buffering by mutableFloatStateOf(100f)
    private var controlsVisible by mutableStateOf(true)
    private var picker by mutableStateOf<String?>(null)    // "audio" | "subs"
    private var interaction by mutableIntStateOf(0)        // bumps keep the controls up
    private var seekFocused by mutableStateOf(false)       // focus is on the progress bar

    // Hold-to-scrub: 0 = not scrubbing, otherwise the speed (2x, 4x, …).
    private var scrubSpeed by mutableIntStateOf(0)
    private var scrubDir by mutableIntStateOf(0)
    private var scrubPos by mutableLongStateOf(0L)
    private var scrubJob: Job? = null
    private var pausedAt = 0L
    private var lastTickAt = 0L
    private var lastBufferLevel = -1f
    private var stallTries = 0
    private var recovering by mutableStateOf(false)
    private var dropTries = 0          // reconnects since the stream last ended early
    private var dropPos = 0L
    private var dropJob: Job? = null
    private var resumeAfterScrub = false
    /** Previewing a spot (after holding left/right); OK jumps there, Back cancels. */
    private var previewMode by mutableStateOf(false)
    private var previewStart = 0L
    private var thumbReady by mutableStateOf(false)

    // ---- subtitles (Stremio-style: grouped by language, from the file and from addons)
    /** One choice in the subtitle menu. */
    private data class SubOption(
        val key: String,
        val language: String,
        val label: String,
        val trackId: Int? = null,       // subtitle track inside the file
        val url: String? = null,        // subtitle file from an addon
    )

    private var embeddedSubs by mutableStateOf<List<Pair<Int, String>>>(emptyList())
    private var audioList by mutableStateOf<List<Pair<Int, String>>>(emptyList())
    private var currentAudio by mutableIntStateOf(-1)
    private var audioDefaulted = false
    /** Audio track you picked (id, name), put back when the player is rebuilt. */
    private var chosenAudio: Pair<Int, String>? = null
    private var restoreAudio: Pair<Int, String>? = null
    private var eqBass by mutableIntStateOf(0)
    private var eqMid by mutableIntStateOf(0)
    private var eqTreble by mutableIntStateOf(0)
    private var leveling by mutableStateOf(false)
    private var addonSubs by mutableStateOf<List<Pair<String, SubtitleFile>>>(emptyList())
    private var addonSubsLoaded by mutableStateOf(false)
    private var selectedSub by mutableStateOf<String?>(null)     // SubOption.key, null = off
    private var subDelayMs by mutableLongStateOf(0L)
    private var subSize by mutableIntStateOf(1)
    private var subColor by mutableIntStateOf(0)
    private var subBackground by mutableStateOf(false)
    private val slaveTracks = mutableMapOf<String, Int>()         // addon subtitle url -> VLC track id
    private var pendingSlaveUrl: String? = null
    private var restoreSub: String? = null
    private var autoPicked = false

    // ---- next episode / autoplay
    private var autoplay = true
    private var nextTarget by mutableStateOf<PlayTarget?>(null)
    private var creditsAt = Long.MAX_VALUE
    private var nextUpShown by mutableStateOf(false)
    private var nextUpDismissed = false
    private var countdown by mutableIntStateOf(COUNTDOWN_SECONDS)
    private var switching by mutableStateOf(false)
    private var nextStream: Deferred<Stream?>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        url = intent.getStringExtra(EXTRA_URL) ?: return finish()
        target = runCatching {
            app.marquee.tv.data.Http.json.decodeFromString(PlayTarget.serializer(), intent.getStringExtra(EXTRA_TARGET)!!)
        }.getOrNull() ?: return finish()
        val keys = intent.getStringArrayExtra(EXTRA_HEADER_KEYS).orEmpty()
        val values = intent.getStringArrayExtra(EXTRA_HEADER_VALUES).orEmpty()
        headers = keys.zip(values).toMap()

        val prefs = Repo.prefs
        subSize = prefs.subtitleSize
        subColor = prefs.subtitleColor
        subBackground = prefs.subtitleBackground
        autoplay = prefs.autoplayNext
        eqBass = prefs.eqBass
        eqMid = prefs.eqMid
        eqTreble = prefs.eqTreble
        leveling = prefs.volumeLeveling
        if (target.nextVideoId != null) {
            lifecycleScope.launch { nextTarget = runCatching { buildNextTarget() }.getOrNull() }
        }

        videoLayout = VLCVideoLayout(this)
        previewLayout = VLCVideoLayout(this)
        // Keep VLC's picture sized to the screen. Without this, a pause, a seek,
        // or a stream that switches the TV into HDR or changes audio format
        // could leave the picture in a small box in the lower-left corner.
        videoLayout.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) refreshSurface()
        }
        buildPlayer(target.startMs)

        setContent {
            MarqueeTheme {
                PlayerScreen()
            }
        }

        if (target.startMs > 0) {
            Toast.makeText(this, "Resuming from ${app.marquee.tv.ui.formatTime(target.startMs)}", Toast.LENGTH_SHORT).show()
        }

        // Subtitles from your subtitle addons (OpenSubtitles etc.), like Stremio.
        lifecycleScope.launch {
            addonSubs = runCatching { Repo.subtitles(target.type, target.videoId) }.getOrDefault(emptyList())
                .map { (addon, f) -> addon.name to f }
            addonSubsLoaded = true
            maybeAutoPickSubtitle()
        }

        // Save locally every 15s; send to your Stremio account (and so your
        // other TVs) every minute.
        saver = lifecycleScope.launch {
            var tick = 0
            while (isActive) {
                delay(15_000)
                tick++
                save(sync = tick % 4 == 0)
            }
        }

        // Watchdog: if the picture stops moving for 10s while it should be
        // playing, reconnect at the same spot, then rebuild the player if needed.
        // A buffer that is still filling counts as progress (see Event.Buffering):
        // reconnecting then would throw away what a slow connection just loaded.
        lifecycleScope.launch {
            while (isActive) {
                delay(2_000)
                val now = android.os.SystemClock.uptimeMillis()
                val shouldMove = playing && everPlayed && !previewMode && !switching && picker == null
                if (!shouldMove || lastTickAt == 0L || now - lastTickAt < 10_000) continue
                stallTries++
                lastTickAt = now
                recovering = true
                when (stallTries) {
                    1 -> runCatching { mp.setTime(position) }               // fresh connection at the same spot
                    2 -> restartWithNewSubtitleStyle()                       // whole new player at the same spot
                    else -> {
                        stallTries = 0
                        Toast.makeText(this@VlcPlayerActivity, "The stream stopped responding. Try another link.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** Tells VLC the real size of the screen area and re-fits the picture to it. */
    private fun refreshSurface() {
        if (!::mp.isInitialized || !attached) return
        val w = videoLayout.width
        val h = videoLayout.height
        if (w <= 0 || h <= 0) return
        runCatching {
            mp.vlcVout.setWindowSize(w, h)
            mp.setVideoScale(MediaPlayer.ScaleType.SURFACE_BEST_FIT)
            mp.updateVideoSurfaces()
        }
    }

    /** Creates the VLC engine with the current subtitle style and loads the video at [startMs]. */
    private fun buildPlayer(startMs: Long) {
        // VLC sizes subtitles relative to the screen: a smaller number is bigger text.
        val relSize = intArrayOf(20, 16, 13, 10)[subSize.coerceIn(0, 3)]
        val color = if (subColor == 1) 0xFFFF00 else 0xFFFFFF
        libVlc = LibVLC(
            this,
            ArrayList(listOf(
                "--http-reconnect",
                "--audio-time-stretch",
                "--avcodec-skiploopfilter=1",   // smoother playback of heavy H.264 in software
                "--freetype-rel-fontsize=$relSize",
                "--freetype-color=$color",
                "--freetype-outline-thickness=4",
                "--freetype-background-color=0",
                "--freetype-background-opacity=${if (subBackground) 170 else 0}",
            ) + if (leveling) listOf(
                // Dynamic range compression: quieter explosions, louder dialogue.
                "--audio-filter=compressor",
                "--compressor-rms-peak=0.2",
                "--compressor-attack=25",
                "--compressor-release=100",
                "--compressor-threshold=-20",
                "--compressor-ratio=4",
                "--compressor-knee=4.5",
                "--compressor-makeup-gain=7",
            ) else emptyList()),
        )
        mp = MediaPlayer(libVlc)

        val media = Media(libVlc, Uri.parse(url)).apply {
            setHWDecoderEnabled(true, false)
            addOption(":network-caching=$NETWORK_CACHE_MS")
            addOption(":prefetch-buffer-size=${readAheadKb()}")
            addOption(":audio-language=en,eng,english")     // English audio by default
            if (startMs > 0) addOption(":start-time=${startMs / 1000.0}")
            headers.forEach { (k, v) ->
                when (k.lowercase()) {
                    "user-agent" -> addOption(":http-user-agent=$v")
                    "referer", "referrer" -> addOption(":http-referrer=$v")
                }
            }
        }
        mp.setMedia(media)
        media.release()

        mp.setEventListener { e ->
            when (e.type) {
                MediaPlayer.Event.Playing -> {
                    playing = true
                    everPlayed = true
                    buffering = 100f
                    if (subDelayMs != 0L) mp.setSpuDelay(subDelayMs * 1000)
                    applyEqualizer()
                    videoLayout.postDelayed({ refreshSurface() }, 300)
                }
                MediaPlayer.Event.Paused -> {
                    playing = false
                    buffering = 100f
                    pausedAt = android.os.SystemClock.uptimeMillis()
                    if (!previewMode && !switching) save(sync = true)   // so another TV can pick up here
                }
                MediaPlayer.Event.Stopped -> { playing = false; buffering = 100f }
                MediaPlayer.Event.Vout -> refreshSurface()      // video output (re)created, e.g. HDR switch
                MediaPlayer.Event.TimeChanged -> {
                    position = e.timeChanged
                    lastTickAt = android.os.SystemClock.uptimeMillis()
                    stallTries = 0
                    recovering = false
                    if (dropTries > 0 && position > dropPos + 30_000) dropTries = 0
                    if (buffering < 100f) buffering = 100f
                    onTick(position)
                }
                MediaPlayer.Event.LengthChanged -> length = e.lengthChanged
                MediaPlayer.Event.Buffering -> {
                    buffering = e.buffering
                    if (e.buffering != lastBufferLevel) {
                        // Data is still arriving, just slowly: not a stall.
                        lastBufferLevel = e.buffering
                        lastTickAt = android.os.SystemClock.uptimeMillis()
                        recovering = false
                    }
                }
                MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted -> onTracksChanged()
                MediaPlayer.Event.EndReached -> {
                    playing = false
                    if (endedEarly()) {
                        onStreamDropped()
                    } else if (nextTarget != null && autoplay && !nextUpDismissed) {
                        goToNext(ended = true)
                    } else {
                        save(finishedOverride = true)
                        finish()
                    }
                }
                MediaPlayer.Event.EncounteredError -> onPlaybackError()
            }
        }
    }

    /**
     * How much of the file VLC downloads ahead in the background, in KB. This
     * rides out Wi-Fi dips without making the video start later. Smaller on
     * TVs with little memory.
     */
    private fun readAheadKb(): Int {
        val info = android.app.ActivityManager.MemoryInfo()
        (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(info)
        return if (info.totalMem < 1_600_000_000L) 32 * 1024 else 64 * 1024
    }

    override fun onStart() {
        super.onStart()
        if (!attached) {
            mp.attachViews(videoLayout, null, true, false)
            attached = true
            refreshSurface()
            mp.play()
        }
    }

    override fun onStop() {
        super.onStop()
        save()
        saver?.cancel()
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        releasePreviewPlayer()
        if (::mp.isInitialized) releasePlayer()
    }

    private fun releasePlayer() {
        mp.setEventListener(null)
        runCatching { mp.stop() }
        if (attached) runCatching { mp.detachViews() }
        attached = false
        mp.release()
        libVlc.release()
    }

    /** Subtitle size/colour/background need a fresh VLC engine; restart at the same spot. */
    private fun restartWithNewSubtitleStyle() = rebuildPlayer(currentPos(), mp.isPlaying)

    /** Where playback is; VLC reports nothing useful once a stream has ended, so fall back to the last tick. */
    private fun currentPos(): Long = runCatching { mp.time }.getOrDefault(0L).takeIf { it > 0 } ?: position

    private fun rebuildPlayer(pos: Long, wasPlaying: Boolean) {
        lastTickAt = android.os.SystemClock.uptimeMillis()     // give it time to connect before the watchdog looks
        restoreAudio = chosenAudio
        restoreSub = selectedSub
        releasePlayer()
        slaveTracks.clear()
        pendingSlaveUrl = null
        embeddedSubs = emptyList()
        buildPlayer(pos)
        mp.attachViews(videoLayout, null, true, false)
        attached = true
        mp.play()
        if (!wasPlaying) lifecycleScope.launch { delay(800); if (mp.isPlaying) mp.pause() }
    }

    /**
     * VLC reports a lost connection the same way as the end of the file.
     * Before the 92% mark (where a title counts as finished) it's a dropout.
     */
    private fun endedEarly() = length > 0 && !switching && position < length * 0.92

    /** The stream cut out: reconnect at the same spot a few times, then leave with your place saved. */
    private fun onStreamDropped() {
        if (dropJob?.isActive == true) return      // already about to reconnect
        if (dropTries == 0) dropPos = position
        if (dropTries >= 3) {
            position = dropPos
            save()
            Toast.makeText(this, "The connection dropped. Your place is saved.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        dropTries++
        recovering = true
        dropJob = lifecycleScope.launch {
            delay(3_000L * dropTries)
            if (!isFinishing) rebuildPlayer(dropPos, wasPlaying = true)
        }
    }

    private fun onPlaybackError() {
        if (handedOff) return
        if (dropTries > 0) return onStreamDropped()      // still offline: keep trying
        handedOff = true
        // If VLC couldn't even start, give the other built-in engine one try.
        if (!everPlayed && !intent.getBooleanExtra(EXTRA_IS_FALLBACK, false)) {
            Toast.makeText(this, "Trying the other built-in player…", Toast.LENGTH_SHORT).show()
            startActivity(PlayerActivity.intent(this, url, headers, target, isFallback = true))
        } else {
            StreamChecker.markBroken(url, "Failed to play")
            Toast.makeText(this, "Can't play this stream. Try another one.", Toast.LENGTH_LONG).show()
        }
        saved = true    // nothing worth saving
        finish()
    }

    private fun save(sync: Boolean = true, finishedOverride: Boolean = false) {
        if (handedOff || !::mp.isInitialized) return
        if (switching && !finishedOverride) return     // moving on to the next episode
        val pos = currentPos()
        val dur = runCatching { mp.length }.getOrDefault(0L).takeIf { it > 0 } ?: length
        if (dur <= 0 && !finishedOverride) return
        if (pos < 5_000 && !finishedOverride) return
        val finished = finishedOverride || pos.toFloat() / dur >= 0.92f
        if (finished && saved) return
        if (finished) saved = true
        Repo.saveProgress(
            Progress(
                id = target.id, type = target.type, videoId = target.videoId, name = target.name,
                poster = target.poster, position = pos, duration = dur.coerceAtLeast(0), label = target.label,
            ),
            finished = finished,
            nextVideoId = target.nextVideoId,
            nextLabel = target.nextLabel,
            sync = sync || finished,
        )
    }

    // ---- subtitles ------------------------------------------------------------

    private fun onTracksChanged() {
        val spu = runCatching { mp.spuTracks }.getOrNull()?.filter { it.id != -1 }.orEmpty()
        // A subtitle file we just added from an addon shows up as a new track.
        pendingSlaveUrl?.let { u ->
            val known = embeddedSubs.map { it.first }.toSet() + slaveTracks.values
            spu.firstOrNull { it.id !in known }?.let { slaveTracks[u] = it.id; pendingSlaveUrl = null }
        }
        embeddedSubs = spu.filter { it.id !in slaveTracks.values }.map { it.id to it.name.orEmpty() }
        audioList = runCatching { mp.audioTracks }.getOrNull()?.filter { it.id != -1 }?.map { it.id to it.name.orEmpty() }.orEmpty()
        currentAudio = runCatching { mp.audioTrack }.getOrDefault(-1)
        restoreAudio?.let { want ->
            (audioList.firstOrNull { it == want } ?: audioList.firstOrNull { it.second == want.second })?.let {
                restoreAudio = null
                mp.setAudioTrack(it.first)
                currentAudio = it.first
            }
        }
        // Default to English audio when the file has it and something else was picked.
        if (!audioDefaulted && audioList.isNotEmpty()) {
            audioDefaulted = true
            val currentLang = audioList.firstOrNull { it.first == currentAudio }?.let { embeddedLanguage(it.second) }
            val english = audioList.firstOrNull { embeddedLanguage(it.second) == "English" }
            if (english != null && currentLang != "English") {
                mp.setAudioTrack(english.first)
                currentAudio = english.first
            }
        }
        restoreSub?.let { key ->
            subOptions().firstOrNull { it.key == key }?.let { restoreSub = null; selectSub(it, remember = false) }
        }
        maybeAutoPickSubtitle()
    }

    private fun subOptions(): List<SubOption> {
        val embedded = embeddedSubs.map { (id, name) ->
            SubOption("e$id", embeddedLanguage(name), "In the video · ${name.ifBlank { "Track $id" }}", trackId = id)
        }
        val counters = mutableMapOf<String, Int>()
        val fromAddons = addonSubs.map { (addon, f) ->
            val lang = languageName(f.lang)
            val n = (counters[lang] ?: 0) + 1
            counters[lang] = n
            SubOption("a:${f.url}", lang, "$addon · #$n", url = f.url)
        }
        return embedded + fromAddons
    }

    /** Turns on subtitles in the language you used last time, preferring ones inside the file. */
    private fun maybeAutoPickSubtitle() {
        if (autoPicked || restoreSub != null) return
        val lang = Repo.prefs.subtitleLanguage ?: run { autoPicked = true; return }
        val options = subOptions().filter { it.language.equals(lang, ignoreCase = true) }
        val pick = options.firstOrNull { it.trackId != null } ?: options.firstOrNull { it.url != null && addonSubsLoaded }
        if (pick != null) {
            autoPicked = true
            selectSub(pick, remember = false)
        }
    }

    private fun selectSub(o: SubOption?, remember: Boolean = true) {
        if (o == null) {
            mp.setSpuTrack(-1)
            selectedSub = null
            if (remember) Repo.prefs.subtitleLanguage = null
            return
        }
        when {
            o.trackId != null -> mp.setSpuTrack(o.trackId)
            o.url != null -> {
                val id = slaveTracks[o.url]
                if (id != null) {
                    mp.setSpuTrack(id)
                } else {
                    pendingSlaveUrl = o.url
                    mp.addSlave(0 /* IMedia.Slave.Type.Subtitle */, Uri.parse(o.url), true)
                }
            }
        }
        selectedSub = o.key
        if (subDelayMs != 0L) mp.setSpuDelay(subDelayMs * 1000)
        if (remember) Repo.prefs.subtitleLanguage = o.language
    }

    private fun changeDelay(deltaMs: Long) {
        subDelayMs += deltaMs
        mp.setSpuDelay(subDelayMs * 1000)
    }

    private fun languageName(code: String): String {
        val c = code.trim()
        when (c.lowercase()) {
            "pob", "pt-br", "ptbr" -> return "Portuguese (Brazil)"
            "", "und" -> return "Unknown"
        }
        if (c.length in 2..3) {
            val n = Locale(c).getDisplayLanguage(Locale.ENGLISH)
            if (n.isNotBlank() && !n.equals(c, ignoreCase = true)) return n
        }
        return c.replaceFirstChar { it.uppercase() }
    }

    /** VLC names embedded tracks like "Track 2 - [English]"; pull the language out. */
    private fun embeddedLanguage(name: String): String {
        Regex("""\[([^\]]+)]""").findAll(name).map { it.groupValues[1].trim() }.forEach { part ->
            val n = languageName(part)
            if (n.isNotBlank() && n != "Unknown" && part.any { it.isLetter() }) return n
        }
        val words = name.split(Regex("""[^\p{L}]+""")).filter { it.length >= 4 }
        val known = Locale.getAvailableLocales().map { it.getDisplayLanguage(Locale.ENGLISH) }.toSet()
        return words.firstOrNull { w -> known.any { it.equals(w, ignoreCase = true) } }
            ?.replaceFirstChar { it.uppercase() } ?: "Other"
    }

    // ---- next episode ---------------------------------------------------------

    /** The episode after this one (with its own next episode), if it's out. */
    private suspend fun buildNextTarget(): PlayTarget? {
        val nid = target.nextVideoId ?: return null
        val eps = Repo.meta(target.type, target.id)?.episodes.orEmpty()
        val i = eps.indexOfFirst { it.id == nid }
        val ep = eps.getOrNull(i)
        val released = ep?.released?.let { app.marquee.tv.data.Dates.parse(it) } ?: 0L
        if (released > System.currentTimeMillis()) return null      // not out yet
        val after = if (i >= 0) eps.getOrNull(i + 1)?.takeIf { (it.season ?: 0) != 0 } else null
        return PlayTarget(
            id = target.id,
            type = target.type,
            videoId = nid,
            name = target.name,
            poster = target.poster,
            label = ep?.label?.ifBlank { null } ?: target.nextLabel,
            nextVideoId = after?.id,
            nextLabel = after?.label,
            startMs = 0,
            episodeTitle = (ep?.title ?: ep?.name)?.takeIf { it.isNotBlank() },
            bingeGroup = target.bingeGroup,
        )
    }

    /**
     * When the credits start. Uses the file's chapter markers when there's a
     * "Credits"/"Ending"/"Outro" chapter near the end (or a final chapter of
     * at most 2 minutes, unless chapters are just evenly spaced); otherwise the
     * last 3% of the episode, between 30 and 90 seconds.
     */
    private fun computeCreditsStart(): Long {
        val len = length
        if (len <= 0) return Long.MAX_VALUE
        val chapters = runCatching { mp.getChapters(-1) }.getOrNull().orEmpty()
        val creditWords = listOf("credit", "ending", "outro", "end title", "closing")
        chapters.firstOrNull { c ->
            val n = c.name.orEmpty().lowercase()
            c.timeOffset > len * 0.8 && (creditWords.any { n.contains(it) } || n == "ed")
        }?.let { return it.timeOffset }
        val last = chapters.lastOrNull()
        // Chapters every 5 or 10 minutes say nothing about where the credits are.
        val gaps = chapters.toList().zipWithNext { a, b -> b.timeOffset - a.timeOffset }
        val even = gaps.isNotEmpty() && gaps.max() - gaps.min() <= gaps.average() * 0.1
        if (chapters.size >= 3 && !even && last != null && (len - last.timeOffset) in 20_000L..120_000L) {
            return last.timeOffset
        }
        return len - (len * 0.03).toLong().coerceIn(30_000L, 90_000L)
    }

    private fun onTick(pos: Long) {
        val nt = nextTarget ?: return
        if (nextUpDismissed || switching || !everPlayed) return
        if (creditsAt == Long.MAX_VALUE && length > 0) creditsAt = computeCreditsStart()
        // Start finding the next episode's stream a bit early so it's ready.
        if (nextStream == null && pos >= creditsAt - 45_000) prefetchNext(nt)
        if (autoplay && !nextUpShown && pos >= creditsAt) {
            countdown = COUNTDOWN_SECONDS
            nextUpShown = true
            controlsVisible = false
            picker = null
        }
    }

    private fun prefetchNext(nt: PlayTarget): Deferred<Stream?> =
        nextStream ?: lifecycleScope.async {
            runCatching { StreamRank.bestStream(nt.type, nt.videoId, target.bingeGroup) }.getOrNull()
        }.also { nextStream = it }

    /** Plays the next episode with the best working link (same release group when possible). */
    private fun goToNext(ended: Boolean = false) {
        if (switching) return
        val nt = nextTarget ?: return
        val pos = runCatching { mp.time }.getOrDefault(position)
        // Count this episode as watched if you were at the credits (or it ended).
        val watchedEnough = ended || (length > 0 && pos >= minOf(creditsAt, (length * 0.92).toLong()) - 60_000)
        switching = true
        nextUpShown = false
        if (watchedEnough) save(finishedOverride = true)
        runCatching { mp.pause() }
        lifecycleScope.launch {
            val s = prefetchNext(nt).await()
            val link = s?.let { Playback.urlFor(it) }
            if (s == null || link == null) {
                Toast.makeText(
                    this@VlcPlayerActivity,
                    "Couldn't find a working link for ${nt.label ?: "the next episode"}. Pick one from the episode list.",
                    Toast.LENGTH_LONG,
                ).show()
                finish()
                return@launch
            }
            startActivity(VlcPlayerActivity.intent(this@VlcPlayerActivity, link.first, link.second, nt.copy(bingeGroup = s.behaviorHints?.bingeGroup ?: nt.bingeGroup)))
            finish()
        }
    }

    // ---- remote control ---------------------------------------------------

    private fun togglePlay() {
        if (mp.isPlaying) {
            mp.pause()
        } else {
            resumeAfterPause()
        }
    }

    /**
     * After a pause the streaming server often closes the connection; the
     * player then plays what it had buffered (about a minute) and freezes.
     * Re-opening at the same spot after a pause of more than 15s avoids that.
     */
    private fun resumeAfterPause() {
        val pausedFor = if (pausedAt > 0) android.os.SystemClock.uptimeMillis() - pausedAt else 0
        if (pausedFor > 15_000) runCatching { mp.setTime(position) }
        pausedAt = 0
        lastTickAt = android.os.SystemClock.uptimeMillis()
        mp.play()
    }

    private fun startOver() {
        mp.setTime(0)
        position = 0
        if (!mp.isPlaying) mp.play()
        showControls()
    }

    /** Quick skip. Resumes playback if paused, so the picture never sits frozen after a skip. */
    private fun seekBy(ms: Long) {
        val len = mp.length
        val t = (mp.time + ms).coerceIn(0L, if (len > 0) len - 1_000 else Long.MAX_VALUE)
        mp.setTime(t)
        position = t
        if (!mp.isPlaying) mp.play()
    }

    private fun showControls() {
        controlsVisible = true
        interaction++
    }

    /**
     * Left/right (and the remote's rewind/fast-forward keys):
     * - a press skips 10 seconds;
     * - holding opens the preview: it scrubs at 2x, then 4x, 8x, 16x, 32x, 64x
     *   (true multiples of real time) with a thumbnail of where you are;
     * - in the preview, presses move it 10 seconds, OK jumps there, Back cancels.
     */
    private fun handleSeekKey(event: KeyEvent, dir: Int): Boolean {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> when {
                event.repeatCount > 0 -> if (scrubSpeed == 0) startScrub(dir)
                previewMode -> {
                    scrubPos = clampPos(scrubPos + dir * 10_000L)
                    requestThumbnail()
                    interaction++
                }
                else -> {
                    seekBy(dir * 10_000L)
                    showControls()
                }
            }
            KeyEvent.ACTION_UP -> if (scrubSpeed != 0) stopScrubHold()
        }
        return true
    }

    private fun clampPos(t: Long): Long = t.coerceIn(0L, if (length > 0) length - 1_000 else Long.MAX_VALUE)

    private fun startScrub(dir: Int) {
        if (!previewMode) {
            previewMode = true
            scrubPos = mp.time
            previewStart = scrubPos
            resumeAfterScrub = mp.isPlaying
            if (resumeAfterScrub) mp.pause()
        }
        scrubDir = dir
        scrubSpeed = SPEEDS[0]
        showControls()
        scrubJob?.cancel()
        scrubJob = lifecycleScope.launch {
            var level = 0
            var levelStarted = android.os.SystemClock.uptimeMillis()
            var last = levelStarted
            while (isActive) {
                delay(50)
                val now = android.os.SystemClock.uptimeMillis()
                // Move by the real time that passed times the speed, so 4x is truly 4x.
                scrubPos = clampPos(scrubPos + dir * scrubSpeed * (now - last))
                last = now
                if (now - levelStarted >= 1_500 && level < SPEEDS.lastIndex) {
                    level++
                    levelStarted = now
                    scrubSpeed = SPEEDS[level]
                }
                interaction++
            }
        }
        thumbnailLoop()
    }

    /** Let go of the button: stop moving but stay in the preview until OK or Back. */
    private fun stopScrubHold() {
        scrubJob?.cancel()
        scrubJob = null
        scrubSpeed = 0
        requestThumbnail()
        interaction++
    }

    /** OK in the preview: jump there and play. */
    private fun commitPreview() {
        scrubJob?.cancel()
        scrubSpeed = 0
        previewMode = false
        mp.setTime(scrubPos)
        position = scrubPos
        releasePreviewPlayer()
        mp.play()
        showControls()
    }

    /** Back in the preview: return to where you were. */
    private fun cancelPreview() {
        scrubJob?.cancel()
        scrubSpeed = 0
        previewMode = false
        releasePreviewPlayer()
        if (resumeAfterScrub) resumeAfterPause()
        interaction++
    }

    // ---- preview thumbnails: a second, silent VLC player that shows the frame at the preview spot

    private var previewPlayer: MediaPlayer? = null
    private var previewLayout: VLCVideoLayout? = null
    private var thumbTarget = -1L
    private var thumbShown = -1L
    private var thumbJob: Job? = null

    private fun requestThumbnail() {
        thumbTarget = scrubPos
        if (thumbJob?.isActive != true) thumbnailLoop()
    }

    /** Keeps the thumbnail following the preview spot, at most a couple of updates a second. */
    private fun thumbnailLoop() {
        thumbJob?.cancel()
        thumbJob = lifecycleScope.launch {
            while (isActive && previewMode) {
                val want = if (scrubSpeed > 0) scrubPos else thumbTarget.takeIf { it >= 0 } ?: scrubPos
                if (kotlin.math.abs(want - thumbShown) > 2_000) {
                    showThumbnailAt(want)
                    thumbShown = want
                    delay(if (scrubSpeed > 0) 700 else 400)
                } else {
                    delay(120)
                }
            }
        }
    }

    private suspend fun showThumbnailAt(t: Long) {
        val pp = previewPlayer ?: createPreviewPlayer() ?: return
        runCatching {
            pp.setTime(t)
            if (!pp.isPlaying) pp.play()
            delay(350)       // long enough to draw the frame at the new spot
            pp.pause()
            thumbReady = true
        }
    }

    private fun createPreviewPlayer(): MediaPlayer? = runCatching {
        val layout = previewLayout ?: VLCVideoLayout(this).also { previewLayout = it }
        val pp = MediaPlayer(libVlc)
        val media = Media(libVlc, Uri.parse(url)).apply {
            setHWDecoderEnabled(true, false)
            addOption(":no-audio")
            addOption(":input-fast-seek")       // jump to the nearest keyframe: fast thumbnails
            addOption(":network-caching=800")
            headers.forEach { (k, v) ->
                when (k.lowercase()) {
                    "user-agent" -> addOption(":http-user-agent=$v")
                    "referer", "referrer" -> addOption(":http-referrer=$v")
                }
            }
        }
        pp.setMedia(media)
        media.release()
        pp.attachViews(layout, null, false, true)
        previewPlayer = pp
        pp
    }.getOrNull()

    private fun releasePreviewPlayer() {
        thumbJob?.cancel()
        thumbReady = false
        thumbShown = -1L
        thumbTarget = -1L
        previewPlayer?.let { pp ->
            runCatching { pp.stop() }
            runCatching { pp.detachViews() }
            runCatching { pp.release() }
        }
        previewPlayer = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (previewMode) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> return handleSeekKey(event, -1)
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> return handleSeekKey(event, 1)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    if (down && event.repeatCount == 0) commitPreview()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (down) cancelPreview()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> return true
            }
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (down && event.repeatCount == 0) { togglePlay(); showControls() }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> return handleSeekKey(event, 1)
            KeyEvent.KEYCODE_MEDIA_REWIND -> return handleSeekKey(event, -1)
        }
        // Left/right skip whenever the controls are hidden or the progress bar
        // has focus. Press down to reach the buttons, where left/right move between them.
        if (switching) return true
        val seekMode = picker == null && !nextUpShown && (!controlsVisible || seekFocused)
        if (seekMode) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> return handleSeekKey(event, -1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> return handleSeekKey(event, 1)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (down && event.repeatCount == 0) { togglePlay(); showControls() }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> if (!controlsVisible) {
                    if (down) showControls()
                    return true
                }
            }
        }
        if (down) interaction++
        return super.dispatchKeyEvent(event)
    }

    // ---- UI -----------------------------------------------------------------

    @Composable
    private fun PlayerScreen() {
        val playFocus = remember { FocusRequester() }
        val seekFocus = remember { FocusRequester() }

        BackHandler(enabled = picker != null || controlsVisible || nextUpShown) {
            when {
                nextUpShown -> { nextUpShown = false; nextUpDismissed = true }
                picker != null -> picker = null
                else -> controlsVisible = false
            }
        }

        // Up Next countdown; pauses while the video is paused.
        LaunchedEffect(nextUpShown) {
            if (!nextUpShown) return@LaunchedEffect
            while (countdown > 0) {
                delay(1_000)
                if (playing) countdown--
            }
            goToNext()
        }

        // Hide the controls after 5 seconds without a key press while playing.
        // While paused they stay up as the pause menu.
        LaunchedEffect(interaction, controlsVisible, playing, picker, scrubSpeed) {
            if (controlsVisible && playing && picker == null && scrubSpeed == 0 && !previewMode) {
                delay(5_000)
                controlsVisible = false
            }
        }
        LaunchedEffect(controlsVisible, picker) {
            if (controlsVisible && picker == null) {
                delay(50)
                runCatching { seekFocus.requestFocus() }
            }
        }

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(factory = { videoLayout }, modifier = Modifier.fillMaxSize())

            if (buffering < 100f && everPlayed || !everPlayed || recovering) {
                Text(
                    when {
                        !everPlayed -> "Loading…"
                        recovering -> "Reconnecting…"
                        else -> "Buffering ${buffering.toInt()}%"
                    },
                    color = Color.White,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color(0x99000000), RoundedCornerShape(8.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }

            if (scrubSpeed > 0) {
                Row(
                    Modifier
                        .align(Alignment.Center)
                        .background(Color(0x99000000), RoundedCornerShape(12.dp))
                        .padding(horizontal = 28.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (scrubDir < 0) PlayerIcons.Rewind else PlayerIcons.Forward,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(40.dp),
                    )
                    Text("${scrubSpeed}x", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 12.dp))
                }
            }

            if (controlsVisible && picker == null) {
                Controls(playFocus, seekFocus)
            }

            when (picker) {
                "subs" -> SubtitlePanel()
                "style" -> SubtitlePanel(styleOnly = true)
                "sound" -> SoundPanel()
                "audio" -> AudioPicker()
            }

            if (nextUpShown) {
                nextTarget?.let { NextUpCard(it, Modifier.align(Alignment.BottomEnd)) }
            }
            if (switching) {
                Text(
                    "Loading ${nextTarget?.label ?: "next episode"}…",
                    color = Color.White,
                    fontSize = 18.sp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color(0xCC000000), RoundedCornerShape(10.dp))
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                )
            }
        }
    }

    /** "S2: E1 \"Last Chance for a Slow Dance\"" for episodes. */
    private fun episodeLine(): String? {
        val parts = target.videoId.split(":")
        val season = parts.getOrNull(parts.size - 2)?.toIntOrNull()
        val episode = parts.lastOrNull()?.toIntOrNull()
        val number = if (target.type != "movie" && parts.size >= 3 && season != null && episode != null) "S$season: E$episode" else target.label
        val title = target.episodeTitle?.let { "\"$it\"" }
        return listOfNotNull(number, title).joinToString(" ").ifBlank { null }
    }

    /**
     * The pause screen, laid out like Netflix's: controls top left, title top
     * right, play state + progress bar at the bottom with quick language
     * choices underneath. The progress bar has focus: left/right skip 10s
     * (hold to scrub), OK pauses, up for the top controls, down for languages.
     */
    @Composable
    private fun Controls(playFocus: FocusRequester, seekFocus: FocusRequester) {
        Box(Modifier.fillMaxSize()) {
            // Darken the picture like Netflix does while paused; lighter edges while playing.
            Box(
                Modifier.fillMaxSize().background(
                    if (!playing) Brush.verticalGradient(listOf(Color(0xB3000000), Color(0x80000000), Color(0xCC000000)))
                    else Brush.verticalGradient(0f to Color(0x99000000), 0.3f to Color.Transparent, 0.65f to Color.Transparent, 1f to Color(0xCC000000)),
                ),
            )

            // Top left: back, start over, rewind, forward, next episode.
            Row(
                Modifier.align(Alignment.TopStart).padding(start = 56.dp, top = 40.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalAlignment = Alignment.Top,
            ) {
                TopIcon(PlayerIcons.OutlineBack, "Back", onClick = { finish() })
                TopIcon(PlayerIcons.OutlineStartOver, "Start over", onClick = { startOver() }, modifier = Modifier.focusRequester(playFocus))
                TopIcon(PlayerIcons.OutlineBack10, "Back 10s", badge = "10", onClick = { seekBy(-10_000); interaction++ })
                TopIcon(PlayerIcons.OutlineForward10, "Forward 10s", badge = "10", onClick = { seekBy(10_000); interaction++ })
                if (nextTarget != null) TopIcon(PlayerIcons.OutlineNext, "Next episode", onClick = { goToNext() })
            }

            // Top right: show and episode.
            Column(
                Modifier.align(Alignment.TopEnd).padding(end = 56.dp, top = 40.dp).width(480.dp),
                horizontalAlignment = Alignment.End,
            ) {
                Text(target.name, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                episodeLine()?.let {
                    Text(it, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFE6E8EC), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            // Bottom: play state, times, progress, languages.
            Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 48.dp, end = 48.dp, bottom = 36.dp)) {
                val shown = if (previewMode) scrubPos else position
                val frac = if (length > 0) (shown.toFloat() / length).coerceIn(0f, 1f) else 0f
                if (previewMode) PreviewThumbnail(frac, shown)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(56.dp)
                            .background(if (seekFocused) Color.White else Color(0xE6FFFFFF), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (playing) PlayerIcons.Pause else PlayerIcons.Play,
                            contentDescription = if (playing) "Playing" else "Paused",
                            tint = Color.Black,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Text(
                        clock(shown),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (previewMode) Accent else Color.White,
                        modifier = Modifier.padding(start = 22.dp, end = 16.dp),
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .height(24.dp)
                            .focusRequester(seekFocus)
                            .onFocusChanged { seekFocused = it.isFocused }
                            .focusable(),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        val h = if (seekFocused) 6.dp else 3.dp
                        Box(Modifier.fillMaxWidth().height(h).background(Color(0x66FFFFFF), RoundedCornerShape(3.dp))) {
                            Box(Modifier.fillMaxWidth(frac).height(h).background(Accent, RoundedCornerShape(3.dp)))
                        }
                        if (seekFocused) {
                            // Playhead knob
                            Row(Modifier.fillMaxWidth()) {
                                Spacer(Modifier.fillMaxWidth(frac.coerceAtMost(0.995f)))
                                Box(Modifier.padding(start = 0.dp).size(16.dp).background(Accent, CircleShape))
                            }
                        }
                    }
                    Text(
                        if (length > 0) clock(length - shown) else "",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                }
                // One button for audio, subtitles and sound.
                Row(Modifier.padding(start = 78.dp, top = 16.dp)) {
                    LangPill("Audio & Subtitles", false, onClick = { picker = "audio" })
                }
            }
        }
    }

    /** Frame at the preview spot, above the progress bar where that spot is. */
    @Composable
    private fun PreviewThumbnail(frac: Float, at: Long) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(232.dp)) {
            val thumbW = 320.dp
            // The bar runs from after the play button and time to before the remaining time.
            val barStart = 154.dp
            val barWidth = maxWidth - barStart - 80.dp
            val x = (barStart + barWidth * frac - thumbW / 2).coerceIn(0.dp, maxWidth - thumbW)
            Column(Modifier.offset(x = x), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier
                        .width(thumbW)
                        .height(180.dp)
                        .background(Color.Black, RoundedCornerShape(8.dp))
                        .border(2.dp, Color.White, RoundedCornerShape(8.dp))
                        .padding(2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    previewLayout?.let { layout -> AndroidView(factory = { layout }, modifier = Modifier.fillMaxSize()) }
                    if (!thumbReady) Text("Loading preview…", color = TextDim, fontSize = 13.sp)
                }
                Text(
                    clock(at) + if (scrubSpeed > 0) "   ${if (scrubDir < 0) "«" else "»"} ${scrubSpeed}x" else "",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Text("OK: jump here   ·   Back: cancel", color = TextDim, fontSize = 12.sp)
            }
        }
    }

    /**
     * Netflix-style top-row button: a thin white outline icon with no
     * background. The highlighted one grows and brightens, and its name
     * appears underneath.
     */
    @Composable
    private fun TopIcon(
        icon: ImageVector,
        label: String,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
        badge: String? = null,
    ) {
        var focused by remember { mutableStateOf(false) }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(44.dp)) {
            Surface(
                onClick = onClick,
                modifier = modifier.size(44.dp).onFocusChanged { focused = it.isFocused },
                shape = ClickableSurfaceDefaults.shape(shape = CircleShape),
                colors = ClickableSurfaceDefaults.colors(
                    containerColor = Color.Transparent,
                    contentColor = Color(0xCCFFFFFF),
                    focusedContainerColor = Color.Transparent,
                    focusedContentColor = Color.White,
                ),
                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.25f),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = label, modifier = Modifier.size(38.dp))
                    if (badge != null) {
                        Text(badge, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
            Text(
                if (focused) label.uppercase() else "",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(top = 10.dp).wrapContentWidth(unbounded = true),
            )
        }
    }

    @Composable
    private fun LangPill(text: String, selected: Boolean, onClick: () -> Unit) {
        Surface(
            onClick = onClick,
            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(50)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = if (selected) Color(0x66FFFFFF) else Color(0x40FFFFFF),
                contentColor = Color.White,
                focusedContainerColor = Color.White,
                focusedContentColor = Color.Black,
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
        ) {
            Text(
                text,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            )
        }
    }

    @Composable
    private fun NextUpCard(nt: PlayTarget, modifier: Modifier = Modifier) {
        val playNow = remember { FocusRequester() }
        LaunchedEffect(Unit) { delay(60); runCatching { playNow.requestFocus() } }
        Column(
            modifier
                .padding(end = 40.dp, bottom = 48.dp)
                .width(380.dp)
                .background(Color(0xE6101216), RoundedCornerShape(14.dp))
                .padding(20.dp),
        ) {
            Text("Up next", color = TextDim, fontSize = 12.sp)
            Text(
                listOfNotNull(nt.label, nt.episodeTitle).joinToString("  ·  ").ifBlank { "Next episode" },
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                if (playing) "Playing in $countdown" else "Paused · $countdown",
                color = Accent,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton("Play now", primary = true, onClick = { goToNext() }, modifier = Modifier.focusRequester(playNow))
                ActionButton("Watch credits", onClick = { nextUpShown = false; nextUpDismissed = true })
            }
        }
    }

    /**
     * Stremio-style subtitle menu: languages on the left, the subtitles for
     * that language on the right (inside the video and from your addons),
     * and delay, size, colour and background underneath.
     */
    @Composable
    private fun SubtitlePanel(styleOnly: Boolean = false) {
        val options = subOptions()
        val byLang = options.groupBy { it.language }
        val preferred = listOfNotNull(
            options.firstOrNull { it.key == selectedSub }?.language,
            Repo.prefs.subtitleLanguage,
            Locale.getDefault().getDisplayLanguage(Locale.ENGLISH),
            "English",
        ).distinct()
        val languages = byLang.keys.sortedWith(
            compareBy<String>({ l -> preferred.indexOfFirst { it.equals(l, true) }.let { if (it < 0) 99 else it } }, { it }),
        )
        var viewLang by remember { mutableStateOf(options.firstOrNull { it.key == selectedSub }?.language ?: languages.firstOrNull()) }
        val firstFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { delay(60); runCatching { firstFocus.requestFocus() } }

        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.CenterEnd) {
            Column(
                Modifier
                    .width(700.dp)
                    .fillMaxHeight()
                    .background(Panel)
                    .padding(horizontal = 28.dp, vertical = 24.dp),
            ) {
                PanelTabs()
                if (!styleOnly && !addonSubsLoaded) {
                    Text("Searching your subtitle addons…", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                }
                if (styleOnly) Spacer(Modifier.height(12.dp))
                if (!styleOnly) Row(Modifier.weight(1f).padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    // Languages
                    LazyColumn(Modifier.width(220.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        item(key = "off") {
                            SubRow(
                                text = "Off",
                                selected = selectedSub == null,
                                onClick = { selectSub(null) },
                                modifier = if (selectedSub == null) Modifier.focusRequester(firstFocus) else Modifier,
                            )
                        }
                        items(languages, key = { "lang/$it" }) { lang ->
                            val isCurrent = options.firstOrNull { it.key == selectedSub }?.language == lang
                            SubRow(
                                text = "$lang (${byLang[lang]?.size ?: 0})",
                                selected = lang == viewLang,
                                accent = isCurrent,
                                onClick = { viewLang = lang },
                                onFocus = { viewLang = lang },
                                modifier = if (isCurrent) Modifier.focusRequester(firstFocus) else Modifier,
                            )
                        }
                    }
                    // Subtitles in the highlighted language
                    LazyColumn(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val list = byLang[viewLang].orEmpty()
                        if (list.isEmpty()) {
                            item {
                                Text(
                                    if (options.isEmpty() && addonSubsLoaded) "No subtitles found for this video." else "",
                                    color = TextDim,
                                    fontSize = 14.sp,
                                )
                            }
                        }
                        items(list, key = { it.key }) { o ->
                            SubRow(
                                text = (if (o.key == selectedSub) "✓  " else "") + o.label,
                                selected = o.key == selectedSub,
                                accent = o.key == selectedSub,
                                onClick = { selectSub(o) },
                            )
                        }
                    }
                }

                // Delay and style
                Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Delay", color = TextDim, fontSize = 13.sp, modifier = Modifier.width(76.dp))
                    Pill("−0.5s", false, { changeDelay(-500) })
                    Text(
                        "%+.1fs".format(Locale.US, subDelayMs / 1000.0),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.width(64.dp),
                    )
                    Pill("+0.5s", false, { changeDelay(500) })
                    if (subDelayMs != 0L) Pill("Reset", false, { changeDelay(-subDelayMs) })
                }
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Size", color = TextDim, fontSize = 13.sp, modifier = Modifier.width(76.dp))
                    listOf("S", "M", "L", "XL").forEachIndexed { i, label ->
                        Pill(label, subSize == i, {
                            if (subSize != i) {
                                subSize = i
                                Repo.prefs.subtitleSize = i
                                restartWithNewSubtitleStyle()
                            }
                        })
                    }
                }
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Style", color = TextDim, fontSize = 13.sp, modifier = Modifier.width(76.dp))
                    Pill("White", subColor == 0, { if (subColor != 0) { subColor = 0; Repo.prefs.subtitleColor = 0; restartWithNewSubtitleStyle() } })
                    Pill("Yellow", subColor == 1, { if (subColor != 1) { subColor = 1; Repo.prefs.subtitleColor = 1; restartWithNewSubtitleStyle() } })
                    Spacer(Modifier.width(12.dp))
                    Pill("No background", !subBackground, {
                        if (subBackground) { subBackground = false; Repo.prefs.subtitleBackground = false; restartWithNewSubtitleStyle() }
                    })
                    Pill("Dark background", subBackground, {
                        if (!subBackground) { subBackground = true; Repo.prefs.subtitleBackground = true; restartWithNewSubtitleStyle() }
                    })
                }
            }
        }
    }

    /** Tabs across the top of the Audio & Subtitles menu. */
    @Composable
    private fun PanelTabs() {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf("audio" to "Audio", "subs" to "Subtitles", "style" to "Subtitle style", "sound" to "Sound").forEach { (k, label) ->
                Pill(label, picker == k, { picker = k })
            }
        }
    }

    /**
     * Sound: a simple equalizer (bass, voices, treble) with presets, plus
     * volume leveling that evens out loud and quiet parts.
     */
    @Composable
    private fun SoundPanel() {
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { delay(60); runCatching { first.requestFocus() } }
        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.CenterEnd) {
            Column(
                Modifier
                    .width(700.dp)
                    .fillMaxHeight()
                    .background(Panel)
                    .padding(horizontal = 28.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PanelTabs()
                // One press back to the sound exactly as it comes in the video.
                val original = eqBass == 0 && eqMid == 0 && eqTreble == 0 && !leveling
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 6.dp)) {
                    ActionButton(
                        if (original) "✓  Original audio" else "Original audio",
                        primary = original,
                        onClick = {
                            setEq(0, 0, 0)
                            if (leveling) changeLeveling(false)
                        },
                        modifier = Modifier.focusRequester(first),
                    )
                    Text("No equalizer, no leveling: the sound as the video has it.", color = TextFaint, fontSize = 12.sp)
                }
                Text("Presets", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    EQ_PRESETS.forEach { (name, v) ->
                        val active = !original && eqBass == v[0] && eqMid == v[1] && eqTreble == v[2]
                        Pill(name, active, { setEq(v[0], v[1], v[2]) })
                    }
                }
                EqRow("Bass (lows)", eqBass) { setEq(it, eqMid, eqTreble) }
                EqRow("Voices (mids)", eqMid) { setEq(eqBass, it, eqTreble) }
                EqRow("Treble (highs)", eqTreble) { setEq(eqBass, eqMid, it) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                    Text("Volume leveling", fontSize = 15.sp, modifier = Modifier.width(150.dp))
                    Pill("Off", !leveling, { if (leveling) changeLeveling(false) })
                    Pill("On", leveling, { if (!leveling) changeLeveling(true) })
                }
                Text(
                    "Leveling evens out loud explosions and quiet dialogue. Turning it on or off briefly restarts the video at the same spot.",
                    color = TextFaint,
                    fontSize = 12.sp,
                )
            }
        }
    }

    @Composable
    private fun EqRow(label: String, value: Int, onChange: (Int) -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label, fontSize = 15.sp, modifier = Modifier.width(150.dp))
            Pill("−", false, { onChange((value - 2).coerceAtLeast(-12)) })
            // A small bar showing the level from -12 to +12 dB.
            Box(Modifier.width(220.dp).height(8.dp).background(Color(0x33FFFFFF), RoundedCornerShape(4.dp))) {
                val f = (value + 12) / 24f
                Box(Modifier.fillMaxWidth(f.coerceIn(0.02f, 1f)).height(8.dp).background(Accent, RoundedCornerShape(4.dp)))
            }
            Pill("+", false, { onChange((value + 2).coerceAtMost(12)) })
            Text("${if (value > 0) "+" else ""}$value dB", fontSize = 14.sp, color = TextDim, modifier = Modifier.width(64.dp))
        }
    }

    private fun setEq(bass: Int, mid: Int, treble: Int) {
        eqBass = bass; eqMid = mid; eqTreble = treble
        Repo.prefs.eqBass = bass
        Repo.prefs.eqMid = mid
        Repo.prefs.eqTreble = treble
        applyEqualizer()
    }

    private fun changeLeveling(on: Boolean) {
        leveling = on
        Repo.prefs.volumeLeveling = on
        restartWithNewSubtitleStyle()
    }

    /** Spreads bass / voices / treble across VLC's 10-band equalizer. */
    private fun applyEqualizer() {
        if (!::mp.isInitialized) return
        runCatching {
            if (eqBass == 0 && eqMid == 0 && eqTreble == 0) {
                mp.setEqualizer(null)
                return
            }
            val eq = MediaPlayer.Equalizer.create()
            for (i in 0 until MediaPlayer.Equalizer.getBandCount()) {
                val f = MediaPlayer.Equalizer.getBandFrequency(i)
                val gain = when {
                    f < 100f -> eqBass.toFloat()
                    f < 250f -> eqBass * 0.7f
                    f < 500f -> eqBass * 0.3f + eqMid * 0.5f
                    f < 4_000f -> eqMid.toFloat()
                    f < 8_000f -> eqMid * 0.3f + eqTreble * 0.7f
                    else -> eqTreble.toFloat()
                }
                eq.setAmp(i, gain)
            }
            // Leave headroom when anything is boosted so it doesn't distort.
            eq.setPreAmp(-maxOf(0, eqBass, eqMid, eqTreble).toFloat())
            mp.setEqualizer(eq)
        }
    }

    @Composable
    private fun SubRow(
        text: String,
        selected: Boolean,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
        accent: Boolean = false,
        onFocus: (() -> Unit)? = null,
    ) {
        Surface(
            onClick = onClick,
            modifier = modifier
                .fillMaxWidth()
                .onFocusChanged { if (it.isFocused) onFocus?.invoke() },
            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(8.dp)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = if (selected) Raised else Color.Transparent,
                contentColor = if (accent) Accent else Color.White,
                focusedContainerColor = Color.White,
                focusedContentColor = Color.Black,
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        ) {
            Text(
                text,
                fontSize = 15.sp,
                fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }

    @Composable
    private fun AudioPicker() {
        val tracks = remember {
            runCatching { mp.audioTracks }.getOrNull()?.filter { it.id != -1 }?.map { it.id to it.name.orEmpty() }.orEmpty()
        }
        var current by remember { mutableIntStateOf(runCatching { mp.audioTrack }.getOrDefault(-1)) }
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { delay(50); runCatching { first.requestFocus() } }

        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.CenterEnd) {
            Column(
                Modifier
                    .width(700.dp)
                    .fillMaxHeight()
                    .background(Panel)
                    .padding(horizontal = 28.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PanelTabs()
                Text("Audio language", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                if (tracks.isEmpty()) Text("No other audio tracks in this video.", color = TextDim)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(tracks, key = { it.first }) { (id, name) ->
                        SubRow(
                            text = (if (id == current) "✓  " else "") + name.ifBlank { "Track $id" },
                            selected = id == current,
                            accent = id == current,
                            onClick = { mp.setAudioTrack(id); current = id; currentAudio = id; chosenAudio = id to name },
                            modifier = if (id == current || (current == -1 && tracks.firstOrNull()?.first == id)) {
                                Modifier.focusRequester(first)
                            } else Modifier,
                        )
                    }
                }
            }
        }
    }

    private fun clock(ms: Long): String {
        val s = (ms.coerceAtLeast(0) / 1000)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    companion object {
        private val SPEEDS = intArrayOf(2, 4, 8, 16, 32, 64)
        private const val COUNTDOWN_SECONDS = 15
        /** Video VLC loads before it starts, and refills after a gap. Higher rides out slow Wi-Fi but starts and skips slower. */
        private const val NETWORK_CACHE_MS = 5_000

        /** Name to (bass, voices, treble) in dB. */
        private val EQ_PRESETS = listOf(
            "Balanced" to intArrayOf(-4, 2, -4),
            "Clear dialogue" to intArrayOf(-6, 4, -2),
            "Night" to intArrayOf(-8, 4, -6),
            "More bass" to intArrayOf(4, 0, 0),
        )
        private const val EXTRA_URL = "url"
        private const val EXTRA_TARGET = "target"
        private const val EXTRA_HEADER_KEYS = "hk"
        private const val EXTRA_HEADER_VALUES = "hv"
        private const val EXTRA_IS_FALLBACK = "fallback"

        fun intent(ctx: Context, url: String, headers: Map<String, String>, t: PlayTarget, isFallback: Boolean = false): Intent =
            Intent(ctx, VlcPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TARGET, app.marquee.tv.data.Http.json.encodeToString(PlayTarget.serializer(), t))
                .putExtra(EXTRA_HEADER_KEYS, headers.keys.toTypedArray())
                .putExtra(EXTRA_HEADER_VALUES, headers.values.toTypedArray())
                .putExtra(EXTRA_IS_FALLBACK, isFallback)
    }
}
