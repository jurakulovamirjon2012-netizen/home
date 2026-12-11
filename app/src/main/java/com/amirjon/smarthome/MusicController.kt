package com.amirjon.smarthome

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Music playback with two legitimate sources:
 *
 *  1. Built-in internet radio: free, public stations from the community-run radio-browser.info
 *     directory, played with Android's MediaPlayer (audio focus, ducking, pause/resume/next/previous).
 *  2. YouTube Music: opens the official YouTube Music app through its public web links. With a
 *     YouTube Data API key the exact track is found and opened; pause/next/previous are sent to the
 *     active media app as standard media-key events. Nothing is scraped and no DRM is bypassed.
 *
 * All state lives on the main thread. Public functions are safe to call from any coroutine.
 */
class MusicController(private val app: Context, private val prefs: Prefs) {

    enum class Source { RADIO, YOUTUBE, YOUTUBE_MUSIC }

    data class Station(val name: String, val url: String, val tags: String, val country: String)
    data class State(val source: Source?, val title: String, val subtitle: String, val playing: Boolean, val error: String? = null)
    data class YtVideo(val id: String, val title: String)

    interface Listener {
        fun onMusicState(state: State)

        /** Short progress text while something is starting ("Searching..."); empty when done. */
        fun onMusicStage(text: String) {}
    }

    companion object {
        private const val TAG = "SmartHomeMusic"
        private const val YT_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"
        private val DIRECTORY = listOf("de1", "nl1", "at1")
    }

    @Volatile var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val audio: AudioManager get() = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var player: MediaPlayer? = null
    private var stations: List<Station> = emptyList()
    private var index = 0
    private var failures = 0
    private var radioPlaying = false
    private var radioPausedByUser = false
    private var pausedByFocus = false
    private var starting: CompletableDeferred<Boolean>? = null
    private var prepareTimeout: Runnable? = null

    private var active: Source? = null
    private var ytTitle = ""

    private var duckedByAssistant = false
    private var duckedByFocus = false
    private var focusRequest: AudioFocusRequest? = null
    private var noisyRegistered = false

    // ------------------------------------------------------------------ in-app YouTube state

    private var yt: YoutubePlayerView? = null
    private var ytList: List<YtVideo> = emptyList()
    private var ytIndex = 0
    private var ytInTitle = ""
    private var ytInPlaying = false
    private var ytErrors = 0
    private var ytError: String? = null

    /** True while the user wants the video to play. Only an explicit pause/stop clears it. */
    private var ytWantPlaying = false
    /** The assistant is listening or speaking: Android's speech recognizer may pause the player; we resume it. */
    private var assistantBusy = false
    private var busyUntil = 0L

    /** Tells the player the assistant is using the microphone, so a pause caused by that is undone at once. */
    fun assistantBusy(on: Boolean) {
        main.post {
            assistantBusy = on
            if (!on) busyUntil = System.currentTimeMillis() + 3_000L
        }
    }

    /** The screen went away: pausing the player is intended, so never auto-resume it. */
    fun hostStopped() { main.post { assistantBusy = false; busyUntil = 0L } }

    private fun shouldAutoResume() = ytWantPlaying && (assistantBusy || System.currentTimeMillis() < busyUntil)

    /** Connects the on-screen player. Call from the activity; pass null (or [detachYoutube]) when it goes away. */
    fun attachYoutube(view: YoutubePlayerView) {
        yt = view
        view.listener = ytListener
        view.prewarm()
    }

    fun detachYoutube(view: YoutubePlayerView) {
        if (yt === view) {
            view.listener = null
            yt = null
            if (active == Source.YOUTUBE) {
                active = null
                ytInPlaying = false
                ytWantPlaying = false
                notifyState()
            }
        }
    }

    private fun stage(text: String) {
        main.post { listener?.onMusicStage(text) }
    }

    private val ytListener = object : YoutubePlayerView.Listener {
        override fun onState(state: Int) {
            when (state) {
                1 -> { ytWantPlaying = true; ytInPlaying = true; ytErrors = 0; ytError = null; starting?.complete(true); stage("") }
                3 -> { starting?.complete(true); stage("Loading video...") }
                2 -> { ytInPlaying = false; if (shouldAutoResume()) yt?.play() }
                0 -> { ytInPlaying = false; if (ytList.size <= 1) ytWantPlaying = false; if (ytList.size > 1) advanceYoutube(+1) }
            }
            notifyState()
        }

        override fun onTitle(title: String) {
            ytInTitle = title
            notifyState()
        }

        override fun onError(code: Int) {
            Log.w(TAG, "youtube player error $code")
            ytErrors++
            if (ytList.size > 1 && ytErrors < ytList.size) {
                advanceYoutube(+1)
                return
            }
            ytInPlaying = false
            ytWantPlaying = false
            ytError = when (code) {
                101, 150, 152, 153 -> "YouTube would not play this video inside the app (the owner restricts embedding, error $code)."
                100 -> "That video is unavailable or private."
                else -> "YouTube could not play this video (error $code)."
            }
            starting?.complete(false)
            notifyState()
        }
    }

    private fun advanceYoutube(dir: Int) {
        if (ytList.isEmpty()) return
        ytIndex = Math.floorMod(ytIndex + dir, ytList.size)
        ytInTitle = ytList[ytIndex].title
        yt?.playVideo(ytList[ytIndex].id)
        notifyState()
    }

    // ------------------------------------------------------------------ public API

    val isActive: Boolean get() = active != null

    fun state(): State = when (active) {
        Source.RADIO -> {
            val st = stations.getOrNull(index)
            State(Source.RADIO, st?.name ?: "Radio", listOfNotNull(st?.tags?.split(',')?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }, st?.country?.takeIf { it.isNotEmpty() }).joinToString(" · "), radioPlaying)
        }
        Source.YOUTUBE -> State(Source.YOUTUBE, ytInTitle.ifBlank { "YouTube" }, "YouTube", ytInPlaying, ytError)
        Source.YOUTUBE_MUSIC -> State(Source.YOUTUBE_MUSIC, ytTitle.ifBlank { "YouTube Music" }, "YouTube Music", true)
        null -> State(null, "", "", false)
    }

    fun nowPlayingJson(): JSONObject {
        val s = state()
        return JSONObject().put("active", s.source != null).put("source", s.source?.name?.lowercase() ?: "none")
            .put("title", s.title).put("playing", s.playing)
    }

    suspend fun play(host: PhoneHost, query: String?, sourceArg: String?): ToolResult {
        val source = when (sourceArg?.lowercase()) {
            "radio" -> Source.RADIO
            "youtube_music", "yt_music", "ytmusic" -> Source.YOUTUBE_MUSIC
            "youtube", "yt" -> Source.YOUTUBE
            else -> when (prefs.musicSource) {
                "radio" -> Source.RADIO
                "youtube_music" -> Source.YOUTUBE_MUSIC
                else -> Source.YOUTUBE
            }
        }
        return withContext(Dispatchers.Main.immediate) {
            // Only one source at a time.
            if (source != Source.RADIO && active == Source.RADIO) stopRadio()
            if (source != Source.YOUTUBE && active == Source.YOUTUBE) { ytWantPlaying = false; yt?.stop(); ytInPlaying = false }
            if (source == Source.RADIO && active == Source.YOUTUBE_MUSIC) sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            when (source) {
                Source.RADIO -> playRadio(query)
                Source.YOUTUBE -> playYoutubeInApp(query)
                Source.YOUTUBE_MUSIC -> playYoutube(host, query)
            }
        }
    }

    suspend fun pause(): ToolResult = withContext(Dispatchers.Main.immediate) {
        when (active) {
            Source.RADIO -> {
                val p = player
                if (p == null || !radioPlaying) ToolResult.fail("Nothing is playing.")
                else {
                    try { p.pause() } catch (_: IllegalStateException) {}
                    radioPlaying = false
                    radioPausedByUser = true
                    notifyState()
                    ToolResult.ok("Music paused.")
                }
            }
            Source.YOUTUBE -> {
                ytWantPlaying = false
                yt?.pause()
                ytInPlaying = false
                notifyState()
                ToolResult.ok("Sent a pause command to the video player.")
            }
            Source.YOUTUBE_MUSIC -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                ToolResult.ok("Sent a pause command to YouTube Music. I cannot confirm that it paused.")
            }
            null -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                ToolResult.ok("Sent a pause command to the active media app. I cannot confirm that anything was playing.")
            }
        }
    }

    suspend fun resume(): ToolResult = withContext(Dispatchers.Main.immediate) {
        when (active) {
            Source.RADIO -> {
                val p = player
                if (p == null) ToolResult.fail("There is nothing to resume.")
                else if (!requestFocus()) ToolResult.fail("Another app is using the audio right now.")
                else {
                    try { p.start() } catch (e: IllegalStateException) { return@withContext ToolResult.fail("The stream cannot be resumed. Ask me to play it again.") }
                    radioPlaying = true
                    radioPausedByUser = false
                    applyVolume()
                    notifyState()
                    ToolResult.ok("Music resumed.")
                }
            }
            Source.YOUTUBE -> {
                ytWantPlaying = true
                yt?.play()
                ToolResult.ok("Sent a play command to the video player.")
            }
            else -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                ToolResult.ok("Sent a play command to the active media app. I cannot confirm that it resumed.")
            }
        }
    }

    suspend fun stop(): ToolResult = withContext(Dispatchers.Main.immediate) {
        when (active) {
            Source.RADIO -> { stopRadio(); ToolResult.ok("Music stopped.") }
            Source.YOUTUBE -> {
                ytWantPlaying = false
                yt?.stop()
                active = null
                ytInPlaying = false
                ytList = emptyList()
                ytError = null
                notifyState()
                ToolResult.ok("Video stopped and the player closed.")
            }
            Source.YOUTUBE_MUSIC -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                active = null
                ytTitle = ""
                notifyState()
                ToolResult.ok("Sent a stop command to YouTube Music. I cannot confirm that it stopped.")
            }
            null -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                ToolResult.ok("Sent a pause command to the active media app.")
            }
        }
    }

    suspend fun next(): ToolResult = skip(+1)
    suspend fun previous(): ToolResult = skip(-1)

    private suspend fun skip(dir: Int): ToolResult = withContext(Dispatchers.Main.immediate) {
        when (active) {
            Source.RADIO -> {
                if (stations.size < 2) return@withContext ToolResult.fail("There is only one station loaded. Ask me for a different kind of music.")
                failures = 0
                val ok = awaitStart { startStation(Math.floorMod(index + dir, stations.size)) }
                if (ok == false) ToolResult.fail("That station could not be played.")
                else ToolResult.ok("Now playing ${stations.getOrNull(index)?.name ?: "the next station"}.")
            }
            Source.YOUTUBE -> {
                if (ytList.size < 2) return@withContext ToolResult.fail("There is no ${if (dir > 0) "next" else "previous"} video queued. Ask me to play something else.")
                ytErrors = 0
                advanceYoutube(dir)
                ToolResult.ok("Switching to ${ytList[ytIndex].title}.")
            }
            else -> {
                sendMediaKey(if (dir > 0) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                ToolResult.ok("Sent a ${if (dir > 0) "next" else "previous"} track command to the active media app. I cannot confirm the change.")
            }
        }
    }

    /** Lowers the music while the assistant listens or speaks. */
    fun duck(on: Boolean) {
        main.post {
            duckedByAssistant = on && prefs.musicVolumeDuck
            applyVolume()
            if (active == Source.YOUTUBE) yt?.setVolume(if (duckedByAssistant) 15 else 100)
        }
    }

    fun release() {
        main.post {
            stopRadio()
            yt?.stop()
        }
    }

    // ------------------------------------------------------------------ YouTube (in the app)

    private suspend fun playYoutubeInApp(query: String?): ToolResult {
        val view = yt ?: return ToolResult.fail("The video player is only available while the assistant screen is open.")
        val q = (query ?: "").trim()

        val direct = extractVideoId(q)
        val list: List<YtVideo>
        if (direct != null) {
            list = listOf(YtVideo(direct, "YouTube video"))
        } else {
            if (q.isEmpty()) {
                if (ytList.isEmpty()) return ToolResult.fail("Tell me what to play.")
                view.play()
                return ToolResult.ok("Resumed the video player.")
            }
            val key = prefs.youtubeKey.ifBlank { prefs.geminiKey }
            if (key.isBlank()) {
                return ToolResult.fail("To search YouTube I need a YouTube Data API key in Settings. Alternatively the user can paste a YouTube link.")
            }
            stage("Searching YouTube...")
            val found = searchYoutubeVideos(key, q)
            if (found.error != null) return ToolResult.fail(found.error)
            if (found.videos.isEmpty()) return ToolResult.fail("I found no playable YouTube video for \"$q\".")
            list = found.videos
        }

        ytList = list
        ytIndex = 0
        ytErrors = 0
        ytError = null
        ytInTitle = list[0].title
        ytInPlaying = false
        active = Source.YOUTUBE
        notifyState()          // shows the player panel

        stage("Opening video...")
        val ok = awaitStart { view.playVideo(list[0].id) }
        stage("")
        val title = ytInTitle
        return when (ok) {
            true -> ToolResult.ok("Playing \"$title\" in the app" + if (list.size > 1) ", with ${list.size - 1} more queued." else ".", nowPlayingJson())
            false -> {
                val why = ytError ?: "YouTube could not play it."
                ToolResult.fail("$why I can open it in the YouTube app instead if the user wants.")
            }
            null -> ToolResult.ok("Loading \"$title\". It should start in a few seconds.", nowPlayingJson())
        }
    }

    private fun extractVideoId(text: String): String? =
        Regex("(?:v=|youtu\\.be/|embed/|shorts/|live/)([A-Za-z0-9_-]{11})").find(text)?.groupValues?.get(1)

    private class YtSearch(val videos: List<YtVideo>, val error: String?)

    /** Official YouTube Data API search, restricted to videos the owner allows to be embedded. */
    private suspend fun searchYoutubeVideos(key: String, query: String): YtSearch = withContext(Dispatchers.IO) {
        suspend fun once(musicOnly: Boolean): YtSearch {
            return try {
                val b = "https://www.googleapis.com/youtube/v3/search".toHttpUrl().newBuilder()
                    .addQueryParameter("part", "snippet")
                    .addQueryParameter("type", "video")
                    .addQueryParameter("videoEmbeddable", "true")
                    .addQueryParameter("videoSyndicated", "true")
                    .addQueryParameter("maxResults", "6")
                    .addQueryParameter("q", query)
                if (musicOnly) b.addQueryParameter("videoCategoryId", "10")
                val req = Request.Builder().url(b.build()).header("x-goog-api-key", key).build()
                http.newCall(req).execute().use { r ->
                    val raw = r.body?.string().orEmpty()
                    if (!r.isSuccessful) {
                        return YtSearch(emptyList(), when (r.code) {
                            400 -> "YouTube rejected the API key."
                            403 -> "YouTube search is not enabled for this API key. In Google Cloud Console enable \"YouTube Data API v3\" for the key's project, or paste a YouTube API key in Settings. The daily quota may also be used up."
                            else -> "YouTube search failed (HTTP ${r.code})."
                        })
                    }
                    val items = JSONObject(raw).optJSONArray("items") ?: JSONArray()
                    val out = ArrayList<YtVideo>()
                    for (i in 0 until items.length()) {
                        val it = items.optJSONObject(i) ?: continue
                        val id = it.optJSONObject("id")?.optString("videoId").orEmpty()
                        if (id.isBlank()) continue
                        val t = android.text.Html.fromHtml(it.optJSONObject("snippet")?.optString("title").orEmpty(), android.text.Html.FROM_HTML_MODE_LEGACY).toString()
                        out += YtVideo(id, t.ifBlank { query })
                    }
                    YtSearch(out, null)
                }
            } catch (e: Exception) {
                YtSearch(emptyList(), if (!isOnline()) "There is no internet connection." else "YouTube could not be reached.")
            }
        }
        val first = once(musicOnly = true)
        if (first.error == null && first.videos.isEmpty()) once(musicOnly = false) else first
    }

    // ------------------------------------------------------------------ YouTube Music

    private suspend fun playYoutube(host: PhoneHost, query: String?): ToolResult {
        val q = (query ?: "").trim()
        val installed = isInstalled(YT_MUSIC_PACKAGE)
        var uri: Uri
        var title = ""
        var direct = false

        if (q.isEmpty()) {
            // No request: just continue whatever YouTube Music was playing.
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            active = Source.YOUTUBE_MUSIC
            notifyState()
            return ToolResult.ok("Sent a play command to YouTube Music. I cannot confirm it started; if nothing plays, tell me what to play.")
        }

        val key = prefs.youtubeKey
        val found = if (key.isNotBlank()) searchYoutube(key, q) else null
        if (found is YtResult.Hit) {
            uri = Uri.parse("https://music.youtube.com/watch?v=${found.videoId}&list=RDAMVM${found.videoId}")
            title = found.title
            direct = true
        } else {
            uri = Uri.parse("https://music.youtube.com/search?q=" + Uri.encode(q))
        }

        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (installed) intent.setPackage(YT_MUSIC_PACKAGE)
        if (!host.launch(intent)) {
            return ToolResult.fail("I could not open YouTube Music or a browser on this device.")
        }
        active = Source.YOUTUBE_MUSIC
        ytTitle = if (direct) title else q
        notifyState()

        val where = if (installed) "YouTube Music" else "the browser (YouTube Music is not installed)"
        return when {
            direct -> ToolResult.ok("Opened \"$title\" in $where, with similar songs queued after it. Playback starts there; I cannot confirm it from here.",
                JSONObject().put("title", title))
            found is YtResult.Error -> ToolResult.ok("Opened YouTube Music search for \"$q\" in $where. Direct playback was not possible: ${found.message}")
            key.isBlank() -> ToolResult.ok("Opened YouTube Music search for \"$q\" in $where. To start the song automatically, add a YouTube Data API key in Settings.")
            else -> ToolResult.ok("Opened YouTube Music search for \"$q\" in $where; no exact match was found.")
        }
    }

    private sealed class YtResult {
        data class Hit(val videoId: String, val title: String) : YtResult()
        data class Error(val message: String) : YtResult()
        object None : YtResult()
    }

    private suspend fun searchYoutube(key: String, query: String): YtResult = withContext(Dispatchers.IO) {
        try {
            val url = "https://www.googleapis.com/youtube/v3/search".toHttpUrl().newBuilder()
                .addQueryParameter("part", "snippet")
                .addQueryParameter("type", "video")
                .addQueryParameter("videoCategoryId", "10")
                .addQueryParameter("maxResults", "3")
                .addQueryParameter("q", query)
                .build()
            val req = Request.Builder().url(url).header("x-goog-api-key", key).build()
            http.newCall(req).execute().use { r ->
                val raw = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    return@withContext YtResult.Error(
                        when (r.code) {
                            400, 403 -> "the YouTube API key was rejected or its quota is used up"
                            else -> "YouTube API error ${r.code}"
                        }
                    )
                }
                val items = JSONObject(raw).optJSONArray("items") ?: JSONArray()
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    val id = it.optJSONObject("id")?.optString("videoId").orEmpty()
                    if (id.isNotBlank()) {
                        val sn = it.optJSONObject("snippet")
                        val title = android.text.Html.fromHtml(sn?.optString("title").orEmpty(), android.text.Html.FROM_HTML_MODE_LEGACY).toString()
                        return@withContext YtResult.Hit(id, title.ifBlank { query })
                    }
                }
                YtResult.None
            }
        } catch (e: Exception) {
            YtResult.Error("YouTube could not be reached")
        }
    }

    /** Standard media-key events: handled by whichever media app currently owns the session. */
    private fun sendMediaKey(code: Int) {
        try {
            val am = audio
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        } catch (e: Exception) {
            Log.w(TAG, "media key failed: ${e.javaClass.simpleName}")
        }
    }

    private fun isInstalled(pkg: String): Boolean = try {
        app.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    // ------------------------------------------------------------------ radio

    private suspend fun playRadio(query: String?): ToolResult {
        val list = withContext(Dispatchers.IO) { fetchStations(query) }
        if (list.isEmpty()) {
            return if (!isOnline()) ToolResult.fail("There is no internet connection for streaming music.")
            else ToolResult.fail("I could not find a working radio stream for \"${query ?: "music"}\". Try another genre.")
        }
        stations = list
        failures = 0
        val ok = awaitStart { startStation(0) }
        return when (ok) {
            true -> ToolResult.ok("Playing ${stations[index].name}.", nowPlayingJson())
            false -> ToolResult.fail(if (!isOnline()) "The music stream stopped because the internet connection was lost." else "None of the radio streams I found would play. Try again or another genre.")
            null -> ToolResult.ok("Connecting to ${stations[index].name}. It should start in a few seconds.", nowPlayingJson())
        }
    }

    /** Runs [begin] and waits until playback really started (true), failed (false) or is still buffering (null). */
    private suspend fun awaitStart(begin: () -> Unit): Boolean? {
        val d = CompletableDeferred<Boolean>()
        starting?.cancel()
        starting = d
        begin()
        return withTimeoutOrNull(9000) { d.await() }
    }

    private fun startStation(i: Int) {
        releasePlayer()
        val st = stations.getOrNull(i)
        if (st == null) { giveUp(); return }
        index = i
        radioPausedByUser = false
        pausedByFocus = false
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            mp.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setOnPreparedListener { p ->
                if (player !== p) return@setOnPreparedListener
                cancelPrepareTimeout()
                if (!requestFocus()) { giveUp(); return@setOnPreparedListener }
                applyVolume()
                try { p.start() } catch (_: IllegalStateException) { onStreamProblem(); return@setOnPreparedListener }
                radioPlaying = true
                failures = 0
                active = Source.RADIO
                startKeepAlive(st.name)
                registerNoisy()
                notifyState()
                starting?.complete(true)
            }
            mp.setOnErrorListener { p, what, extra ->
                if (player === p) {
                    Log.w(TAG, "player error what=$what extra=$extra")
                    onStreamProblem()
                }
                true
            }
            mp.setOnCompletionListener { p -> if (player === p) onStreamProblem() }
            mp.setDataSource(st.url)
            mp.prepareAsync()
            prepareTimeout = Runnable { if (player === mp && !radioPlaying) onStreamProblem() }
            main.postDelayed(prepareTimeout!!, 10_000)
            active = Source.RADIO
            notifyState()
        } catch (e: Exception) {
            onStreamProblem()
        }
    }

    private fun onStreamProblem() {
        cancelPrepareTimeout()
        failures++
        if (!isOnline()) { giveUp(); return }
        if (failures >= 4 || stations.size < 2) { giveUp(); return }
        startStation((index + 1) % stations.size)
    }

    private fun giveUp() {
        starting?.complete(false)
        stopRadio()
    }

    private fun stopRadio() {
        cancelPrepareTimeout()
        releasePlayer()
        radioPlaying = false
        radioPausedByUser = false
        pausedByFocus = false
        abandonFocus()
        unregisterNoisy()
        stopKeepAlive()
        if (active == Source.RADIO) active = null
        notifyState()
    }

    private fun releasePlayer() {
        val p = player ?: return
        player = null
        try { p.setOnPreparedListener(null); p.setOnErrorListener(null); p.setOnCompletionListener(null) } catch (_: Exception) {}
        try { p.reset() } catch (_: Exception) {}
        try { p.release() } catch (_: Exception) {}
    }

    private fun cancelPrepareTimeout() {
        prepareTimeout?.let { main.removeCallbacks(it) }
        prepareTimeout = null
    }

    private fun applyVolume() {
        val v = when {
            duckedByAssistant -> 0.12f
            duckedByFocus -> 0.3f
            else -> 1f
        }
        try { player?.setVolume(v, v) } catch (_: Exception) {}
    }

    private fun fetchStations(query: String?): List<Station> {
        val tags = MusicQuery.tagsFor(query)
        val name = MusicQuery.nameFor(query)
        val attempts = ArrayList<Map<String, String>>()
        for (t in tags.take(3)) attempts += mapOf("tag" to t)
        if (name.isNotBlank()) attempts += mapOf("name" to name)
        for (params in attempts) {
            val r = queryDirectory(params)
            if (r.size >= 2 || (r.isNotEmpty() && params === attempts.last())) return r
        }
        return emptyList()
    }

    private fun queryDirectory(params: Map<String, String>): List<Station> {
        for (host in DIRECTORY) {
            try {
                val b = "https://$host.api.radio-browser.info/json/stations/search".toHttpUrl().newBuilder()
                    .addQueryParameter("limit", "40")
                    .addQueryParameter("hidebroken", "true")
                    .addQueryParameter("order", "clickcount")
                    .addQueryParameter("reverse", "true")
                for ((k, v) in params) b.addQueryParameter(k, v)
                val req = Request.Builder().url(b.build()).header("User-Agent", "SmartHomePro/8.0").build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val arr = JSONArray(r.body?.string().orEmpty())
                    val out = ArrayList<Station>()
                    for (i in 0 until arr.length()) {
                        val s = arr.optJSONObject(i) ?: continue
                        val url = s.optString("url_resolved").ifBlank { s.optString("url") }
                        val codec = s.optString("codec").uppercase()
                        // HTTPS only (cleartext is blocked) and formats MediaPlayer plays on every Android version.
                        if (!url.startsWith("https://")) continue
                        if (s.optInt("hls", 0) == 1) continue
                        if (s.optInt("lastcheckok", 1) != 1) continue
                        if (codec.isNotEmpty() && codec != "MP3" && !codec.startsWith("AAC") && codec != "OGG") continue
                        out += Station(s.optString("name").trim().ifBlank { "Radio" }, url, s.optString("tags"), s.optString("country"))
                        if (out.size >= 15) break
                    }
                    if (out.isNotEmpty()) return out
                }
            } catch (e: Exception) {
                Log.w(TAG, "radio directory $host failed: ${e.javaClass.simpleName}")
            }
        }
        return emptyList()
    }

    // ------------------------------------------------------------------ audio focus

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        main.post {
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    duckedByFocus = false
                    applyVolume()
                    if (pausedByFocus && !radioPausedByUser) {
                        pausedByFocus = false
                        try { player?.start(); radioPlaying = true } catch (_: Exception) {}
                        notifyState()
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    pausedByFocus = false
                    try { player?.pause() } catch (_: Exception) {}
                    radioPlaying = false
                    radioPausedByUser = true
                    notifyState()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (radioPlaying) {
                        pausedByFocus = true
                        try { player?.pause() } catch (_: Exception) {}
                        radioPlaying = false
                        notifyState()
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    duckedByFocus = true
                    applyVolume()
                }
            }
        }
    }

    private fun requestFocus(): Boolean {
        val am = audio
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setOnAudioFocusChangeListener(focusListener, main)
                .build().also { focusRequest = it }
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        val am = audio
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusListener)
        }
    }

    // ------------------------------------------------------------------ headphones unplugged

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && radioPlaying) {
                try { player?.pause() } catch (_: Exception) {}
                radioPlaying = false
                radioPausedByUser = true
                notifyState()
            }
        }
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        try {
            app.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            noisyRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        try { app.unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        noisyRegistered = false
    }

    // ------------------------------------------------------------------ keep-alive service + helpers

    private fun startKeepAlive(title: String) {
        try {
            val i = Intent(app, MusicService::class.java).putExtra(MusicService.EXTRA_TITLE, title)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(i) else app.startService(i)
        } catch (e: Exception) {
            // Starting a foreground service can be refused when the app is in the background; playback still works while the app is open.
            Log.w(TAG, "keep-alive service not started: ${e.javaClass.simpleName}")
        }
    }

    private fun stopKeepAlive() {
        try { app.stopService(Intent(app, MusicService::class.java)) } catch (_: Exception) {}
    }

    private fun isOnline(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun notifyState() {
        val s = state()
        main.post { listener?.onMusicState(s) }
    }
}

/**
 * Keeps the process alive at foreground priority while radio plays, so Android does not stop the
 * music when the screen turns off. It shows the standard "now playing" notification.
 */
class MusicService : Service() {

    companion object {
        const val EXTRA_TITLE = "title"
        private const val CHANNEL = "music"
        private const val NOTIF_ID = 42
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Playing music"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.createNotificationChannel(
                android.app.NotificationChannel(CHANNEL, "Music playback", android.app.NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = android.app.PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = androidx.core.app.NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle("SmartHome Pro")
            .setContentText(title)
            .setOngoing(true)
            .setContentIntent(open)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_TRANSPORT)
            .build()
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            androidx.core.app.ServiceCompat.startForeground(this, NOTIF_ID, n, type)
        } catch (e: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
