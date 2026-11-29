package com.dani.cineflow.tv

import android.content.Intent

import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The native player: plays the stream Stremio picked (MKV, HEVC, HDR and surround sound included,
 * as far as the TV's hardware can), with the addons' subtitles. Reports its position back so the
 * watch progress is kept.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var titleBar: View
    private lateinit var clock: TextView
    private var showClock = true
    private var isLive = false
    private lateinit var seekFlash: TextView
    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var closed = false
    private var lastError: String? = null
    private var lastText: List<String?> = emptyList()

    private val reportProgress = object : Runnable {
        override fun run() {
            report()
            handler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }
    private val hideFlash = Runnable { seekFlash.visibility = View.GONE }

    // Skip intro / recap / credits: the episode's times (seconds; end -1 = to the end), whether CineFlow
    // skips by itself ("intro": intros and recaps, "all": credits too), and which were skipped already
    data class SkipSegment(val type: String, val start: Double, val end: Double)
    private var segments: List<SkipSegment> = emptyList()
    private var imdbId: String? = null
    private var episodeSeason = 0
    private var episodeNumber = 0
    private var currentVideoId: String? = null
    private var autoSkip = "off"
    private val autoSkipped = mutableSetOf<SkipSegment>()
    private var showing: SkipSegment? = null
    private lateinit var skipButton: TextView
    private lateinit var episodeLabel: TextView
    private var progressBar: View? = null
    private var streamJson: String? = null
    private var openDetailOnBack = false
    private var nativeMetaId: String? = null
    private var nativeMetaType: String? = null
    private var nextVideoId: String? = null
    private var nextSeason = 0
    private var nextEpisode = 0
    private var nextTitle: String? = null
    private var metaName: String? = null
    private var metaPoster: String? = null
    private var nextPending = false
    private var retryCount = 0
    private var retrying = false
    private var lastProgressAt = 0L
    private var lastPosition = 0L
    private var bufferingSince = 0L
    // A torrent played on the TV itself: how it's going, while the picture waits for it
    private var torrent = false
    private val torrentStatus = object : Runnable {
        override fun run() {
            val exo = player
            val waiting = exo == null || exo.playbackState == Player.STATE_BUFFERING || exo.playbackState == Player.STATE_IDLE
            val text = if (torrent && waiting) TorrentEngine.status() else null
            if (text != null) {
                seekFlash.text = text
                seekFlash.visibility = View.VISIBLE
            } else if (seekFlash.text.contains("peer") || seekFlash.text.startsWith("Finding")) {
                seekFlash.visibility = View.GONE
            }
            handler.postDelayed(this, 700)
        }
    }
    private val updateClock = object : Runnable {
        override fun run() {
            val exo = player
            if (exo != null) {
                val format = android.text.format.DateFormat.getTimeFormat(this@PlayerActivity)
                val left = if (exo.duration > 0) ((exo.duration - exo.currentPosition) / exo.playbackParameters.speed).toLong() else 0L
                val now = System.currentTimeMillis()
                clock.text = format.format(now) + if (left > 0) " · Ends at ${format.format(now + left)}" else ""
            }
            handler.postDelayed(this, 1000)
        }
    }
    private val checkSkip = object : Runnable {
        override fun run() {
            updateSkip()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        titleBar = findViewById(R.id.title_bar)
        clock = findViewById(R.id.clock)
        seekFlash = findViewById(R.id.seek_flash)
        skipButton = findViewById(R.id.skip_button)
        episodeLabel = findViewById(R.id.episode_label)
        // The Skip chip must never steal D-pad focus from the playback controls. OK still
        // activates it while the controls are hidden, and Up opens the normal controls.
        skipButton.isFocusable = false
        skipButton.isFocusableInTouchMode = false
        skipButton.setOnClickListener { doSkip() }
        skipButton.onFocusChangeListener = View.OnFocusChangeListener { v, has ->
            v.setBackgroundResource(if (has) R.drawable.skip_focus_bg else R.drawable.skip_bg)
            v.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f).setDuration(100).start()
        }
        // While the controls are up, Skip is part of the controller. Down/Left returns
        // to the normal play bar; OK activates the skip.
        skipButton.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_LEFT)) {
                playerView.showController()
                progressBar?.requestFocus() ?: playerView.requestFocus()
                true
            } else false
        }
        progressBar = playerView.findViewById(androidx.media3.ui.R.id.exo_progress)
        progressBar?.let { bar ->
            bar.isFocusable = true
            bar.isFocusableInTouchMode = true
            bar.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    seek(if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
                    true
                } else false
            }
        }
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            if (visibility == View.VISIBLE) {
                if (skipButton.visibility == View.VISIBLE) {
                    skipButton.isFocusable = true
                    skipButton.isFocusableInTouchMode = true
                    skipButton.nextFocusDownId = progressBar?.id ?: playerView.id
                    progressBar?.nextFocusUpId = skipButton.id
                }
                // Start on the timeline: from there Up reaches Skip and Down the subtitles.
                progressBar?.requestFocus() ?: skipButton.takeIf { it.visibility == View.VISIBLE }?.requestFocus()
            } else {
                skipButton.isFocusable = false
                skipButton.isFocusableInTouchMode = false
                if (skipButton.hasFocus() || progressBar?.hasFocus() == true) playerView.requestFocus()
            }
        })

        streamJson = intent.getStringExtra(EXTRA_STREAM)
        val stream = JSONObject(streamJson ?: "{}")
        openDetailOnBack = stream.optBoolean("openDetailOnBack", false)
        nativeMetaId = stream.optString("metaId").takeIf { it.isNotBlank() }
        nativeMetaType = stream.optString("metaType", "movie")
        imdbId = stream.optString("imdbId").takeIf { it.isNotBlank() }
        episodeSeason = stream.optInt("season", 0)
        episodeNumber = stream.optInt("episode", 0)
        currentVideoId = stream.optString("videoId").takeIf { it.isNotBlank() }
        nextVideoId = stream.optString("nextVideoId").takeIf { it.isNotBlank() }
        retryCount = stream.optInt("retryCount", 0)
        nextSeason = stream.optInt("nextSeason", 0)
        nextEpisode = stream.optInt("nextEpisode", 0)
        nextTitle = stream.optString("nextTitle").takeIf { it.isNotBlank() }
        val episodeTitle = stream.optString("episodeTitle").takeIf { it.isNotBlank() }
        metaName = stream.optString("name").takeIf { it.isNotBlank() }
        metaPoster = stream.optString("poster").takeIf { it.isNotBlank() }
        segments = stream.optJSONArray("skips")?.let { list ->
            (0 until list.length()).mapNotNull { i ->
                val o = list.optJSONObject(i) ?: return@mapNotNull null
                val type = o.optString("type")
                if (type !in setOf("intro", "recap", "credits")) return@mapNotNull null
                SkipSegment(type, o.optDouble("start", 0.0), if (o.isNull("end")) -1.0 else o.optDouble("end", -1.0))
            }
        } ?: emptyList()
        autoSkip = stream.optString("autoSkip", "off")
        showClock = stream.optBoolean("clock", true)
        torrent = stream.optBoolean("torrent", false)
        findViewById<TextView>(R.id.title).text = stream.optString("title")
        if (episodeSeason > 0 && episodeNumber > 0) {
            episodeLabel.text = listOfNotNull(
                "T$episodeSeason E$episodeNumber",
                episodeTitle,
            ).joinToString("  ·  ")
            episodeLabel.visibility = View.VISIBLE
        } else {
            episodeLabel.visibility = View.GONE
        }
        findViewById<TextView>(R.id.subtitle).apply {
            text = stream.optString("subtitle")
            visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }

        stream.optJSONObject("subtitleStyle")?.let { styleSubtitles(it) }

        val url = stream.optString("url")
        isLive = stream.optBoolean("live", false) || url.contains(".m3u8", ignoreCase = true) || url.contains("/ace/getstream") || url.startsWith("acestream://")
        if (url.isEmpty()) {
            finishWith(error = "no stream address")
            return
        }

        // The AceStream engine on the TV starts buffering peers before it answers with the stream.
        val aceStream = url.startsWith("acestream://") || url.contains("/ace/getstream")
        // Addons can ask for headers on their links (Stremio's proxyHeaders)
        val headers = mutableMapOf<String, String>()
        stream.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
        val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            // a torrent's first bytes wait for its details and first pieces to come from peers
            .readTimeout(if (torrent || aceStream) 150L else 30L, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        // (an addon's own User-Agent replaces ours: Media3 would send both)
        val ownAgent = headers.keys.any { it.equals("User-Agent", ignoreCase = true) }
        val dataSource = OkHttpDataSource.Factory(http)
            .setUserAgent(if (ownAgent) null else "cineflow-tv/${CineFlowVersion.name(this)}")
            .setDefaultRequestProperties(headers)

        // The TV's own decoders first, falling back to software ones when a format isn't supported
        val renderers = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        val mediaSourceFactory = DefaultMediaSourceFactory(dataSource)
            .setLoadErrorHandlingPolicy(androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(6))
        val exo = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(SEEK_STEP_MS)
            .setSeekForwardIncrementMs(SEEK_STEP_MS)
            .build()
        player = exo
        playerView.player = exo
        // Animated, the controls never fully go: they shrink to a thin bar, and the title (which
        // follows them) stayed on screen over the film
        playerView.setControllerAnimationEnabled(false)
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            titleBar.visibility = visibility
            clock.visibility = if (showClock) visibility else View.GONE
            // The remote starts on play/pause, and the arrows move between the controls from there
            if (visibility == View.VISIBLE) playerView.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
        })

        // Subtitles start off, like Netflix (and CineFlow's default): pick one from the subtitles button.
        // Files with several audio tracks (dual-audio releases) start in Stremio's audio language
        // (Settings → Player), when they have it
        val audioLanguage = stream.optString("audioLanguage").ifEmpty { null }
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguage(null)
            .setSelectUndeterminedTextLanguage(false)
            .apply { if (audioLanguage != null) setPreferredAudioLanguage(audioLanguage) }
            .build()

        val subtitles = mutableListOf<MediaItem.SubtitleConfiguration>()
        stream.optJSONArray("subtitles")?.let { list ->
            for (i in 0 until list.length()) {
                val s = list.optJSONObject(i) ?: continue
                val subUrl = s.optString("url").takeIf { it.isNotEmpty() } ?: continue
                subtitles += MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                    .setMimeType(subtitleMime(subUrl))
                    .setLanguage(s.optString("lang").ifEmpty { null })
                    .setLabel(s.optString("label").ifEmpty { s.optString("lang") })
                    .setSelectionFlags(0)
                    .build()
            }
        }

        val item = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setSubtitleConfigurations(subtitles)
            .build()
        exo.setMediaItem(item, stream.optLong("startMs", 0L).coerceAtLeast(0L))
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED) return
                val upNext = NativeSettings.value(this@PlayerActivity, "upNext", "10")
                if (upNext == "0" || !startNextEpisode()) finishWith(ended = true)
            }

            // A subtitle switched on mid-line only shows from its next line: a seek to where we are
            // brings the current one up straight away
            override fun onTracksChanged(tracks: Tracks) {
                val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { i -> g.getTrackFormat(i).id } }
                if (text.isNotEmpty() && text != lastText) exo.seekTo(exo.currentPosition)
                lastText = text
            }

            override fun onPlayerError(error: PlaybackException) {
                lastError = (if (torrent) TorrentEngine.failed() else null) ?: describe(error)
                retryOrFinish(lastError ?: "error de reproducción")
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    lastProgressAt = android.os.SystemClock.elapsedRealtime()
                    lastPosition = exo.currentPosition
                    bufferingSince = 0L
                }
            }
        })
        exo.prepare()
        exo.playWhenReady = true
        handler.postDelayed(reportProgress, PROGRESS_INTERVAL_MS)
        if (showClock) handler.post(updateClock)
        if (segments.isNotEmpty()) handler.postDelayed(checkSkip, 500)
        if (imdbId != null && episodeSeason > 0 && episodeNumber > 0) {
            thread(name = "cineflow-introdb", isDaemon = true) {
                val extra = IntroDb.segments(imdbId!!, episodeSeason, episodeNumber)
                if (extra.isNotEmpty()) runOnUiThread {
                    if (closed || isFinishing || isDestroyed) return@runOnUiThread
                    segments = segments + extra
                    handler.post(checkSkip)
                }
            }
        }
        if (torrent) handler.post(torrentStatus)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            // Back leaves the player straight away, like Netflix (the position is kept)
            override fun handleOnBackPressed() = finishWith()
        })
    }

    /**
     * With the controls hidden, the remote works like Netflix's: left/right skip 10 seconds, OK
     * pauses or plays. With the controls showing, the arrows move between them as usual.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) return true
        val exo = player ?: return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { exo.playWhenReady = !exo.playWhenReady; playerView.showController(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { exo.play(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { exo.pause(); playerView.showController(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seek(+1); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { seek(-1); return true }
            }
            // OK presses Skip while it's up (and the controls aren't)
            if (showing != null && !playerView.isControllerFullyVisible && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
                doSkip()
                return true
            }
            if (!playerView.isControllerFullyVisible) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { seek(-1); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { seek(+1); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        exo.playWhenReady = !exo.playWhenReady
                        playerView.showController()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { playerView.showController(); return true }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun segmentEnd(s: SkipSegment, durationMs: Long): Long =
        if (s.end < 0) durationMs else (s.end * 1000).toLong()

    private fun updateSkip() {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: return
        val now = exo.currentPosition
        // (not the last second of a part: pressing then would skip nothing)
        val seg = segments.firstOrNull { now >= (it.start * 1000).toLong() && now < segmentEnd(it, duration) - 1000 }
        val auto = seg != null && (autoSkip == "all" || (autoSkip == "intro" && seg.type != "credits"))
        if (seg != null && auto && seg !in autoSkipped) {
            autoSkipped += seg
            doSkip(seg)
            return
        }
        if (seg == showing) return
        showing = seg
        if (seg == null) {
            skipButton.visibility = View.GONE
            skipButton.isFocusable = false
            skipButton.isFocusableInTouchMode = false
            if (skipButton.hasFocus()) playerView.requestFocus()
            return
        }
        skipButton.text = when (seg.type) {
            "intro" -> "Saltar intro"
            "recap" -> "Saltar resumen"
            else -> "Saltar créditos"
        }
        skipButton.visibility = View.VISIBLE
        skipButton.isFocusable = true
        skipButton.isFocusableInTouchMode = true
        skipButton.nextFocusDownId = progressBar?.id ?: playerView.id
        progressBar?.nextFocusUpId = skipButton.id
        if (seg.type == "credits") {
            playerView.showController()
            skipButton.postDelayed({
                if (skipButton.visibility == View.VISIBLE && !isFinishing && !isDestroyed) skipButton.requestFocus()
            }, 180L)
        } else if (playerView.isControllerFullyVisible) {
            progressBar?.requestFocus()
        }
    }

    private fun nextEpisodeId(): String? {
        val explicit = nextVideoId
        if (!explicit.isNullOrBlank()) return explicit
        val current = currentVideoId ?: return null
        val parts = current.split(':')
        if (parts.size < 3) return null
        val season = parts[parts.size - 2].toIntOrNull() ?: return null
        val episode = parts[parts.size - 1].toIntOrNull() ?: return null
        if (season <= 0 || episode <= 0) return null
        return parts.dropLast(2).joinToString(":") + ":$season:${episode + 1}"
    }

    /** Starts the next episode directly; true means the current player will close when it starts. */
    private fun startNextEpisode(): Boolean {
        val nextId = nextEpisodeId() ?: return false
        val metaId = nativeMetaId ?: currentVideoId?.substringBefore(':') ?: return false
        nextPending = true
        seekFlash.text = "Abriendo siguiente episodio…"
        seekFlash.visibility = View.VISIBLE
        DirectPlayback.play(
            this,
            DirectPlayback.Target(
                id = metaId,
                type = nativeMetaType ?: "series",
                name = metaName ?: "",
                poster = metaPoster,
                videoId = nextId,
                startMs = 0L,
                season = nextSeason.takeIf { it > 0 } ?: nextId.split(':').getOrNull(1)?.toIntOrNull() ?: 0,
                episode = nextEpisode.takeIf { it > 0 } ?: nextId.split(':').getOrNull(2)?.toIntOrNull() ?: 0,
                episodeTitle = nextTitle,
                imdbId = imdbId,
            ),
            onError = { message ->
                seekFlash.text = message
                seekFlash.visibility = View.VISIBLE
                nextPending = false
            },
            onStarted = { finishWith(ended = true) },
        )
        return true
    }

    private fun doSkip(seg: SkipSegment? = showing) {
        val exo = player ?: return
        val s = seg ?: return
        if (s.type == "credits" && startNextEpisode()) {
            showing = null
            skipButton.visibility = View.GONE
            return
        }
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: return
        exo.seekTo(segmentEnd(s, duration).coerceAtMost(duration))
        showing = null
        skipButton.visibility = View.GONE
        skipButton.isFocusable = false
        skipButton.isFocusableInTouchMode = false
        playerView.requestFocus()
    }

    private fun seek(direction: Int) {
        val exo = player ?: return
        if (direction > 0) exo.seekForward() else exo.seekBack()
        seekFlash.text = if (direction > 0) "+10 s   ${clock(exo.currentPosition)}" else "−10 s   ${clock(exo.currentPosition)}"
        seekFlash.visibility = View.VISIBLE
        handler.removeCallbacks(hideFlash)
        handler.postDelayed(hideFlash, 900)
    }

    private fun report() {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        PlaybackBus.listener?.onProgress(exo.currentPosition, duration, !exo.isPlaying)

        if (closed || retrying) return
        val now = android.os.SystemClock.elapsedRealtime()
        val playing = exo.isPlaying
        if (playing && exo.currentPosition > lastPosition + 500L) {
            lastPosition = exo.currentPosition
            lastProgressAt = now
            bufferingSince = 0L
        }
        if (isLive) {
            // A live HLS stream can pause briefly between segments or ad breaks. ExoPlayer
            // recovers on its own; restarting the Activity here is what caused constant
            // "Reconectando" banners. Keep the player attached and only let real errors retry.
            bufferingSince = 0L
            return
        }
        if (exo.playbackState == Player.STATE_BUFFERING) {
            if (bufferingSince == 0L) bufferingSince = now
            if (now - bufferingSince > 20_000L) retryOrFinish("el canal dejó de responder")
        } else {
            bufferingSince = 0L
        }
        if (playing && lastProgressAt > 0L && now - lastProgressAt > 15_000L) {
            retryOrFinish("la reproducción se ha quedado congelada")
        }
    }

    private fun retryOrFinish(reason: String) {
        if (closed || retrying) return
        if (retryCount >= 2) {
            finishWith(error = reason)
            return
        }
        val json = try { JSONObject(streamJson ?: "{}") } catch (_: Exception) { return finishWith(error = reason) }
        val url = json.optString("url")
        val live = isLive || url.contains("/ace/getstream") || url.startsWith("acestream://")
        if (!live) {
            json.put("startMs", player?.currentPosition ?: 0L)
        } else {
            json.put("startMs", 0L)
        }
        json.put("retryCount", retryCount + 1)
        retrying = true
        handler.removeCallbacksAndMessages(null)
        seekFlash.text = "Reconectando…"
        seekFlash.visibility = View.VISIBLE
        player?.pause()

        fun launch() {
            handler.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                val intent = Intent(this, PlayerActivity::class.java)
                    .putExtra(EXTRA_STREAM, json.toString())
                startActivity(intent)
                finish()
            }, 900L)
        }

        if (url.contains(":${OutpaceEngine.PORT}/")) {
            thread(name = "cineflow-engine-retry", isDaemon = true) {
                val ok = OutpaceEngine.ensureStarted(applicationContext)
                runOnUiThread { if (ok) launch() else finishWith(error = reason) }
            }
        } else {
            launch()
        }
    }

    private fun finishWith(ended: Boolean = false, error: String? = null) {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        val exo = player
        val duration = exo?.duration?.takeIf { it != C.TIME_UNSET } ?: 0L
        val position = if (ended) duration else exo?.currentPosition ?: 0L
        NativeProgressStore.record(this, streamJson, position, duration, ended)
        if (ended) currentVideoId?.let { NativeProgressStore.markWatched(this, it) }
        val syncJson = streamJson
        if (syncJson != null) thread(isDaemon = true) { StremioSession.syncProgress(this, syncJson, position, duration, ended) }
        PlaybackBus.closed(position, duration, ended, error)
        if (torrent) TorrentEngine.close()
        // Opened directly from Continue Watching: Back must land on the title's ficha, not Home.
        if (openDetailOnBack && !nextPending && nativeMetaId != null && !isFinishing) {
            startActivity(Intent(this, NativeDetailActivity::class.java)
                .putExtra(NativeDetailActivity.EXTRA_ID, nativeMetaId)
                .putExtra(NativeDetailActivity.EXTRA_TYPE, nativeMetaType ?: "movie"))
        }
        finish()
    }

    override fun onPause() {
        super.onPause()
        // Leaving the app (Home button) pauses, and the progress so far is kept
        player?.pause()
        val p = player
        if (p != null) {
            NativeProgressStore.record(this, streamJson, p.currentPosition, if (p.duration > 0) p.duration else 0L, false)
            val syncJson = streamJson
            val syncPos = p.currentPosition
            val syncDur = if (p.duration > 0) p.duration else 0L
            if (syncJson != null) thread(isDaemon = true) { StremioSession.syncProgress(this, syncJson, syncPos, syncDur, false) }
        }
        report()
    }

    override fun onDestroy() {
        if (!closed && !retrying) finishWith()
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    /**
     * Stremio's subtitle settings (size, colours, outline, position) instead of the player's white
     * text on black boxes. Colours come as #RRGGBB or #RRGGBBAA.
     */
    private fun styleSubtitles(style: JSONObject) {
        val view = playerView.subtitleView ?: return
        fun color(key: String, fallback: Int): Int {
            val hex = style.optString(key).removePrefix("#")
            val v = hex.toLongOrNull(16) ?: return fallback
            return when (hex.length) {
                6 -> (0xFF000000 or v).toInt()
                8 -> ((v and 0xFF) shl 24 or (v ushr 8)).toInt()
                else -> fallback
            }
        }
        val opacity = (style.optDouble("opacity", 100.0) / 100).coerceIn(0.0, 1.0)
        val text = color("text", Color.WHITE).let { Color.argb((Color.alpha(it) * opacity).toInt(), Color.red(it), Color.green(it), Color.blue(it)) }
        val outline = color("outline", Color.BLACK)
        val typeface = if (style.optBoolean("bold")) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        view.setStyle(CaptionStyleCompat(
            text,
            color("background", Color.TRANSPARENT),
            Color.TRANSPARENT,
            if (Color.alpha(outline) > 0) CaptionStyleCompat.EDGE_TYPE_OUTLINE else CaptionStyleCompat.EDGE_TYPE_NONE,
            outline,
            typeface,
        ))
        // the file's own colours and sizes would win over these otherwise
        view.setApplyEmbeddedStyles(false)
        view.setApplyEmbeddedFontSizes(false)
        val size = style.optDouble("size", 100.0).coerceIn(50.0, 300.0) / 100
        view.setFractionalTextSize((SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * size).toFloat())
        // Stremio's offset is how far up from the bottom of the picture the lines sit
        val offset = style.optDouble("offset", 5.0).coerceIn(0.0, 40.0) / 100
        view.setBottomPaddingFraction(0f)
        view.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val pad = ((bottom - top) * offset).toInt()
            if (v.paddingBottom != pad) v.post { v.setPadding(0, 0, 0, pad) }
        }
    }

    private fun subtitleMime(url: String): String {
        val path = Uri.parse(url).lastPathSegment?.lowercase() ?: ""
        return when {
            path.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            path.endsWith(".ass") || path.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            path.endsWith(".ttml") || path.endsWith(".dfxp") -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    private fun describe(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "the server refused it"
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "the connection failed"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
            // No software decoders are bundled: DTS and TrueHD audio (common in BluRay rips) only play
            // on TVs that decode them
            "this TV can't decode its video or audio format (DTS and TrueHD audio often can't play: pick a release with AAC, AC3 or DD+ audio)"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "its file format isn't supported"
        else -> error.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' ')
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    companion object {
        const val EXTRA_STREAM = "stream"
        private const val PROGRESS_INTERVAL_MS = 5000L
        private const val SEEK_STEP_MS = 10_000L
    }
}
