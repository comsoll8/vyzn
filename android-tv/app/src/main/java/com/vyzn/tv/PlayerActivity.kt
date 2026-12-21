package com.vyzn.tv

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Build
import android.provider.Settings
import android.graphics.BitmapFactory
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Native (ExoPlayer-backed) playback, used only so multichannel (5.1+)
 * source audio reaches the TV/AVR intact — see MainActivity.kt's
 * VyznNativePlayer bridge for how the web app hands off to this, and
 * server.js's GET /api/raw/:id for the direct/untranscoded file route this
 * plays. Everything that ISN'T video playback — browsing, detail pages,
 * search, settings — is still the same WebView/web-app screen this
 * Activity sits on top of; closing this (Back) returns to it exactly where
 * it was.
 *
 * v1 scope, deliberately: play/pause/seek, resume position, progress
 * reporting, subtitles (on/off via PlayerView's built-in CC button — see
 * fetchSubtitleInfo()/setUpPlayer()), and "Up Next" episode auto-advance
 * (see startPostPlaybackWatcher()/showUpNext() below — mirrors app.js's
 * own Up Next card, hitting the same GET /api/playback/:mediaId/next).
 * Still deferred (going through the browser player today, which is
 * unaffected by any of this): in-player audio track switching, and the
 * end-of-movie "recommendations" grid (Up Next only covers the TV-episode
 * case — see showUpNext()'s comment for why). See android-tv/README.md.
 */
class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var upNextCard: LinearLayout
    private lateinit var upNextThumb: ImageView
    private lateinit var upNextTitle: TextView
    private lateinit var upNextCountdown: TextView
    private lateinit var upNextPlayBtn: Button
    private lateinit var upNextDismissBtn: Button
    private lateinit var progressExecutor: ExecutorService
    private val mainHandler = Handler(Looper.getMainLooper())
    private var progressRunnable: Runnable? = null
    private var postPlaybackWatcherRunnable: Runnable? = null
    private var countdownRunnable: Runnable? = null

    private var serverBaseUrl: String = ""
    // Session cookie copied from the WebView (VYZN accounts, see src/auth.js).
    // Empty when sign-in is off, in which case no header is sent.
    private var authCookie: String = ""
    // Same login as a Bearer token (from the web app's localStorage) — more
    // reliable than the WebView cookie store, so both are sent.
    private var authToken: String = ""
    private var itemId: Long = -1
    // > 0 when the title lives on a linked server: everything then goes through
    // this server's /api/remote/<id>/... proxy and progress is kept here.
    private var remoteServerId: Long = 0
    // "Now playing" (see src/nowplaying.js): this player reports its state to the
    // server every few seconds and long-polls for commands sent from another
    // device on the account (pause/play/seek/stop from a phone).
    private val sessionId: String = java.util.UUID.randomUUID().toString()
    private var currentTitle: String = ""
    private var sessionRunnable: Runnable? = null
    @Volatile private var commandsActive: Boolean = false
    private var commandThread: Thread? = null
    private var profileId: Long = -1
    private var resumeSeconds: Double = 0.0
    private var knownDurationSeconds: Double = 0.0
    private var postPlaybackTriggered: Boolean = false
    private var pendingNextEpisode: NextEpisode? = null
    private var countdownRemaining: Int = 0
    private var lastInputAt: Long = 0L

    private data class NextEpisode(
        val mediaId: Long,
        val title: String?,
        val overview: String?,
        val episodeNumber: Int,
        val seasonNumber: Int,
        val stillUrl: String?,
        val durationSeconds: Double,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        hideSystemBars()

        playerView = findViewById(R.id.playerView)
        upNextCard = findViewById(R.id.upNextCard)
        upNextThumb = findViewById(R.id.upNextThumb)
        upNextTitle = findViewById(R.id.upNextTitle)
        upNextCountdown = findViewById(R.id.upNextCountdown)
        upNextPlayBtn = findViewById(R.id.upNextPlayBtn)
        upNextDismissBtn = findViewById(R.id.upNextDismissBtn)
        upNextPlayBtn.setOnClickListener { playNextEpisodeNow() }
        upNextDismissBtn.setOnClickListener { hideUpNext() } // let the title just finish on its own, same as the web player's Cancel
        progressExecutor = Executors.newSingleThreadExecutor()

        serverBaseUrl = intent.getStringExtra(EXTRA_SERVER_BASE_URL) ?: ""
        authCookie = intent.getStringExtra(EXTRA_AUTH_COOKIE) ?: ""
        authToken = intent.getStringExtra(EXTRA_AUTH_TOKEN) ?: ""
        itemId = intent.getLongExtra(EXTRA_ITEM_ID, -1)
        remoteServerId = intent.getLongExtra(EXTRA_REMOTE_SERVER_ID, 0)
        profileId = intent.getLongExtra(EXTRA_PROFILE_ID, -1)
        resumeSeconds = intent.getDoubleExtra(EXTRA_RESUME_SECONDS, 0.0)
        knownDurationSeconds = intent.getDoubleExtra(EXTRA_DURATION_SECONDS, 0.0)
        val title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        currentTitle = title

        if (serverBaseUrl.isEmpty() || itemId <= 0) {
            Toast.makeText(this, "Couldn't start playback (missing stream info).", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        title.takeIf { it.isNotBlank() }?.let {
            Toast.makeText(this, it, Toast.LENGTH_SHORT).show()
        }

        // Same couple-seconds-of-grace trade-off the browser player already
        // makes on every /api/stream call (see that route's comment in
        // server.js): worth a short wait so subtitles are there from the
        // first frame, rather than plumbing a mid-playback MediaItem swap
        // for what's usually a sub-second lookup anyway (the .vtt is
        // normally already cached from a previous play of this item).
        progressExecutor.execute {
            val subtitle = fetchSubtitleInfo(serverBaseUrl, itemId)
            mainHandler.post { setUpPlayer(subtitle) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun setUpPlayer(subtitle: SubtitleInfo?) {
        // setSeekBack/ForwardIncrementMs are plain ExoPlayer.Builder
        // methods (part of the base Player API, not a UI resource
        // attribute), so unlike the PlayerView XML attributes below this
        // isn't resolved by AAPT at build time — matches the web player's
        // own 15s "Instant Replay" jump instead of ExoPlayer's 10s/15s-ish
        // defaults, and is what the stock rewind/fast-forward buttons
        // (shown via PlayerView's default controller) actually invoke.
        val httpFactory = DefaultHttpDataSource.Factory().apply {
            val props = HashMap<String, String>()
            if (authCookie.isNotEmpty()) props["Cookie"] = authCookie
            if (authToken.isNotEmpty()) props["Authorization"] = "Bearer $authToken"
            if (props.isNotEmpty()) setDefaultRequestProperties(props)
        }
        // EXTENSION_RENDERER_MODE_ON: use the device's own decoder (or HDMI
        // passthrough) whenever it supports the audio format, and fall back
        // to the bundled FFmpeg decoder (see build.gradle.kts) when it
        // doesn't, e.g. AC-3/E-AC-3/DTS on most phones.
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory))
            .setSeekBackIncrementMs(15000)
            .setSeekForwardIncrementMs(15000)
            .build()
        player = exoPlayer
        playerView.player = exoPlayer
        // ExoPlayer/PlayerView's built-in controller is already D-pad
        // navigable out of the box (real Android focus, not the web app's
        // hand-rolled spatial-nav) — no custom controls needed here, same
        // as the CC button (show_subtitle_button in activity_player.xml)
        // that toggles the subtitle track below.
        playerView.controllerShowTimeoutMs = 4000
        // Without this, momentarily pausing (or any state change that
        // resets the player) flashes a blank black frame behind the
        // controls instead of leaving the last video frame showing —
        // jarring compared to the web player, which never blanks the
        // <video> element under its own controls overlay.
        playerView.setKeepContentOnPlayerReset(true)

        val rawUrl = "$serverBaseUrl${apiPrefix()}/raw/$itemId"
        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(rawUrl))
        if (subtitle != null) {
            val subtitleConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitle.url))
                .setMimeType(MimeTypes.TEXT_VTT)
                .apply { subtitle.language?.let { setLanguage(it) } }
                .build()
            mediaItemBuilder.setSubtitleConfigurations(listOf(subtitleConfig))
        }
        val mediaItem = mediaItemBuilder.build()

        // Off by default, same as the browser player (subtitleUserEnabled
        // starts false there too) — the CC button is what turns it on.
        // Without this, DefaultTrackSelector can auto-select a text track
        // on its own (e.g. one flagged "forced" in the source) the moment
        // it's available, before the person asked for it.
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            // Multi-dub files: prefer English instead of whichever track the
            // file lists first / flags default.
            .setPreferredAudioLanguages("en", "eng")
            .build()

        exoPlayer.addListener(object : Player.Listener {
            // Only the first pick is ours; after that the audio menu decides.
            private var audioPicked = false

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Playback error for item $itemId", error)
                // Surface the HTTP status (401 = not signed in, 404 = file
                // missing...) instead of just the generic error name.
                val http = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()
                val detail = if (http != null) " (HTTP ${http.responseCode})" else ""
                Toast.makeText(
                    this@PlayerActivity,
                    "Playback failed: ${error.errorCodeName}$detail",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }

            // An audio format nothing here can decode isn't a player error:
            // ExoPlayer just plays the picture in silence. Say so instead.
            override fun onTracksChanged(tracks: Tracks) {
                if (!audioPicked && tracks.containsType(C.TRACK_TYPE_AUDIO)) {
                    audioPicked = true
                    preferEnglishAudio(exoPlayer, tracks)
                }
                if (tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO)) {
                    val mime = tracks.groups.first { it.type == C.TRACK_TYPE_AUDIO }.getTrackFormat(0).sampleMimeType
                    Log.w(TAG, "No decoder for audio of item $itemId ($mime)")
                    Toast.makeText(
                        this@PlayerActivity,
                        "This device can't play this title's audio ($mime)",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            // Tell the server straight away on pause/resume so a phone's card
            // doesn't lag behind by up to a reporting interval.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                postSessionOnce()
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && knownDurationSeconds <= 0.0) {
                    // Fall back to ExoPlayer's own duration if the web app
                    // didn't already know it (e.g. a freshly-scanned item)
                    // — reportProgressOnce() needs a non-zero duration or
                    // the server rejects the update (see server.js's
                    // POST /api/profiles/:id/progress).
                    val exoDurationMs = exoPlayer.duration
                    if (exoDurationMs > 0) knownDurationSeconds = exoDurationMs / 1000.0
                }
                // Covers the case post-playback never fired anything (a
                // movie — recommendations aren't built natively yet, see
                // the class doc — or the lookup failed/timed out): rather
                // than sit on a frozen last frame forever, same as the web
                // player just tearing its own player down once `ended`
                // fires with nothing to show, return to the WebView.
                if (state == Player.STATE_ENDED && upNextCard.visibility != View.VISIBLE) {
                    finish()
                }
            }
        })

        exoPlayer.setMediaItem(mediaItem, (resumeSeconds * 1000).toLong())
        exoPlayer.playWhenReady = true
        exoPlayer.prepare()
        lastInputAt = SystemClock.elapsedRealtime()

        postPlaybackTriggered = false
        startProgressReporting()
        startPostPlaybackWatcher()
        startSessionReporting()
    }

    // --- "Up Next" episode auto-advance -------------------------------------
    // Polls playback position the same way the web player's `timeupdate`
    // handler does (see app.js's UP_NEXT_TRIGGER_SECONDS), since there's no
    // equivalent event to hook here — ExoPlayer has no built-in "N seconds
    // from the end" callback. Once within range, asks the same backend
    // endpoint app.js uses (GET /api/playback/:mediaId/next) what comes
    // next.
    private fun startPostPlaybackWatcher() {
        stopPostPlaybackWatcher()
        val runnable = object : Runnable {
            override fun run() {
                hideStuckControls()
                checkForPostPlayback()
                mainHandler.postDelayed(this, POST_PLAYBACK_POLL_MS)
            }
        }
        postPlaybackWatcherRunnable = runnable
        mainHandler.postDelayed(runnable, POST_PLAYBACK_POLL_MS)
    }

    private fun stopPostPlaybackWatcher() {
        postPlaybackWatcherRunnable?.let { mainHandler.removeCallbacks(it) }
        postPlaybackWatcherRunnable = null
    }

    // setPreferredAudioLanguages() only looks at language tags, which are often
    // missing or wrong on multi-dub files. This also uses the track names.
    private fun preferEnglishAudio(exoPlayer: ExoPlayer, tracks: Tracks) {
        val playable = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isTrackSupported(0) }
        if (playable.size < 2) return
        val best = playable.maxByOrNull { englishScore(it.getTrackFormat(0)) } ?: return
        val current = playable.firstOrNull { it.isSelected }
        if (current != null && englishScore(best.getTrackFormat(0)) <= englishScore(current.getTrackFormat(0))) return
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(best.mediaTrackGroup, 0))
            .build()
    }

    // Same ranking as the server's englishScore() in src/streamer.js.
    private fun englishScore(format: Format): Int {
        val lang = format.language?.lowercase() ?: ""
        val name = format.label ?: ""
        val english = lang == "en" || lang == "eng" || lang.startsWith("en-")
        val saysEnglish = ENGLISH_NAME.containsMatchIn(name)
        return when {
            name.contains("comment", ignoreCase = true) -> if (english || saysEnglish) 1 else 0
            english -> 5
            saysEnglish -> 4
            lang.isNotEmpty() && lang != "und" && lang != "unk" -> 0
            FOREIGN_NAME.containsMatchIn(name) -> 0
            ORIGINAL_NAME.containsMatchIn(name) -> 3
            else -> 2
        }
    }

    // PlayerView shows its controls with no timeout while the player is
    // starting or paused, and only restarts the timeout if they have finished
    // fading in when playback begins. When playback starts quicker than that,
    // they stay up until the next key press. So: playing, with no input for a
    // few seconds, means hide them. (No window focus = the CC/settings popup
    // is open; leave the controls alone then.)
    private fun hideStuckControls() {
        val exoPlayer = player ?: return
        if (!exoPlayer.isPlaying || !hasWindowFocus() || !playerView.isControllerFullyVisible) return
        if (SystemClock.elapsedRealtime() - lastInputAt >= CONTROLS_IDLE_MS) playerView.hideController()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        lastInputAt = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(event)
    }

    private fun checkForPostPlayback() {
        if (postPlaybackTriggered) return
        val exoPlayer = player ?: return
        val durationMs = if (knownDurationSeconds > 0.0) (knownDurationSeconds * 1000).toLong() else exoPlayer.duration
        if (durationMs <= 0 || durationMs == C.TIME_UNSET) return
        val remainingMs = durationMs - exoPlayer.currentPosition
        if (remainingMs > UP_NEXT_TRIGGER_SECONDS * 1000L) return

        postPlaybackTriggered = true
        val base = serverBaseUrl
        val id = itemId
        val profile = profileId
        progressExecutor.execute {
            val next = fetchNextEpisode(base, id, profile)
            if (next != null) mainHandler.post { showUpNext(next) }
            // No match (a movie, end of series, lookup failure) — nothing
            // shown; the STATE_ENDED handler above covers the title just
            // finishing naturally from here.
        }
    }

    // Only the `type === "episode"` case is handled — the TV-episode
    // auto-advance this was actually asked for. `type === "recommendations"`
    // (a movie finishing, or the end of a series) is what the web player
    // shows a poster grid for; building that natively (fetching posters,
    // opening a detail page, Watchlist/Play from inside PlayerActivity) is
    // a meaningfully bigger native UI than a single advance-to-next-episode
    // card, so it's left going through the "just return to the WebView"
    // path (the STATE_ENDED handler above) rather than half-building it.
    private fun fetchNextEpisode(base: String, mediaId: Long, profile: Long): NextEpisode? {
        var connection: HttpURLConnection? = null
        try {
            val url = if (profile > 0) {
                URL("$base${apiPrefix()}/playback/$mediaId/next?profile_id=$profile")
            } else {
                URL("$base${apiPrefix()}/playback/$mediaId/next")
            }
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                applyAuth(this)
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
            val json = JSONObject(body)
            if (json.optString("type") != "episode") return null
            val ep = json.getJSONObject("episode")
            return NextEpisode(
                mediaId = ep.getLong("media_id"),
                title = if (ep.isNull("title")) null else ep.getString("title"),
                overview = if (ep.isNull("overview")) null else ep.getString("overview"),
                episodeNumber = ep.optInt("episode_number"),
                seasonNumber = ep.optInt("season_number"),
                stillUrl = if (ep.isNull("still_url")) null else ep.getString("still_url"),
                durationSeconds = if (ep.isNull("duration_seconds")) 0.0 else ep.getDouble("duration_seconds"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Up Next lookup failed for item $mediaId", e)
            return null
        } finally {
            connection?.disconnect()
        }
    }

    private fun showUpNext(episode: NextEpisode) {
        pendingNextEpisode = episode
        val label = "S${episode.seasonNumber}:E${episode.episodeNumber}"
        upNextTitle.text = if (!episode.title.isNullOrBlank()) "$label — ${episode.title}" else label
        upNextThumb.setImageDrawable(null)
        episode.stillUrl?.let { stillUrl ->
            progressExecutor.execute {
                val bitmap = fetchBitmap(stillUrl)
                if (bitmap != null) mainHandler.post {
                    // Still the pending episode? (card may have been
                    // dismissed, or playback torn down, while this was
                    // loading in the background)
                    if (pendingNextEpisode === episode) upNextThumb.setImageBitmap(bitmap)
                }
            }
        }
        upNextCard.visibility = View.VISIBLE
        // Real Android focus (same as the rest of this screen — see
        // PlayerView's own doc comment above) so the D-pad lands somewhere
        // visible the instant the card appears, matching the web player
        // explicitly focusing its own Play/Pause when controls first show.
        upNextPlayBtn.requestFocus()
        startUpNextCountdown()
    }

    private fun startUpNextCountdown() {
        countdownRemaining = UP_NEXT_COUNTDOWN_SECONDS
        renderCountdown()
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                countdownRemaining -= 1
                renderCountdown()
                if (countdownRemaining <= 0) {
                    playNextEpisodeNow()
                } else {
                    mainHandler.postDelayed(this, 1000)
                }
            }
        }
        countdownRunnable = runnable
        mainHandler.postDelayed(runnable, 1000)
    }

    private fun renderCountdown() {
        upNextCountdown.text = "Playing in ${countdownRemaining.coerceAtLeast(0)}s"
    }

    private fun hideUpNext() {
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        countdownRunnable = null
        upNextCard.visibility = View.GONE
    }

    private fun playNextEpisodeNow() {
        val episode = pendingNextEpisode ?: return
        hideUpNext()
        pendingNextEpisode = null

        // Final progress update for the title that's ending, same as a
        // normal close (onDestroy()), before itemId moves on to the next
        // one below.
        stopProgressReporting()
        stopPostPlaybackWatcher()
        reportProgressOnce()

        itemId = episode.mediaId
        currentTitle = "" // let the server describe the new episode
        resumeSeconds = 0.0
        knownDurationSeconds = episode.durationSeconds
        val label = "S${episode.seasonNumber}:E${episode.episodeNumber}"
        Toast.makeText(this, if (!episode.title.isNullOrBlank()) "$label — ${episode.title}" else label, Toast.LENGTH_SHORT).show()

        player?.release()
        player = null

        val base = serverBaseUrl
        val id = itemId
        progressExecutor.execute {
            val subtitle = fetchSubtitleInfo(base, id)
            mainHandler.post { setUpPlayer(subtitle) }
        }
    }

    // Attach the account cookie, but only to requests going to our own
    // server (Up Next thumbnails can come from third-party hosts).
    private fun applyAuth(conn: HttpURLConnection) {
        if (conn.url.toString().startsWith(serverBaseUrl)) {
            if (authCookie.isNotEmpty()) conn.setRequestProperty("Cookie", authCookie)
            if (authToken.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $authToken")
        }
    }

    private fun fetchBitmap(url: String): Bitmap? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                applyAuth(this)
            }
            connection.inputStream.use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Up Next thumbnail fetch failed", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    // Reports playback position to the server on the same ~15s cadence the
    // web player uses (see app.js's reportProgress()/progressTimer), so
    // Continue Watching / resume position stay in sync regardless of which
    // player (native or browser) was actually used.
    private fun startProgressReporting() {
        val runnable = object : Runnable {
            override fun run() {
                reportProgressOnce()
                mainHandler.postDelayed(this, PROGRESS_INTERVAL_MS)
            }
        }
        progressRunnable = runnable
        mainHandler.postDelayed(runnable, PROGRESS_INTERVAL_MS)
    }

    private fun stopProgressReporting() {
        progressRunnable?.let { mainHandler.removeCallbacks(it) }
        progressRunnable = null
    }

    // --- Now playing: state reports + remote commands ----------------------

    private fun deviceName(): String {
        val name = try { Settings.Global.getString(contentResolver, "device_name") } catch (e: Exception) { null }
        return if (!name.isNullOrBlank()) name else Build.MODEL
    }

    private fun startSessionReporting() {
        sessionRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                postSessionOnce()
                mainHandler.postDelayed(this, SESSION_INTERVAL_MS)
            }
        }
        sessionRunnable = r
        mainHandler.post(r)
        startCommandListener()
    }

    private fun stopSessionReporting() {
        sessionRunnable?.let { mainHandler.removeCallbacks(it) }
        sessionRunnable = null
        commandsActive = false
        commandThread?.interrupt()
        commandThread = null
    }

    private fun postSessionOnce() {
        val exoPlayer = player ?: return
        if (profileId <= 0 || serverBaseUrl.isEmpty()) return
        val durationSeconds = if (knownDurationSeconds > 0.0) knownDurationSeconds else (if (exoPlayer.duration > 0) exoPlayer.duration / 1000.0 else 0.0)
        val body = JSONObject().apply {
            put("session_id", sessionId)
            put("kind", "native")
            put("device_name", deviceName())
            put("media_id", itemId)
            if (remoteServerId > 0) put("remote_server_id", remoteServerId)
            if (currentTitle.isNotBlank()) put("title", currentTitle)
            put("position_seconds", exoPlayer.currentPosition / 1000.0)
            put("duration_seconds", durationSeconds)
            put("state", if (exoPlayer.playWhenReady) "playing" else "paused")
        }
        val base = serverBaseUrl
        val profile = profileId
        try {
            progressExecutor.execute { postSessionBody(base, profile, body) }
        } catch (e: Exception) {
            // Executor already shut down (closing) — nothing to report.
        }
    }

    private fun postSessionBody(base: String, profile: Long, body: JSONObject) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("$base/api/profiles/$profile/sessions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 5000
                readTimeout = 5000
                applyAuth(this)
            }
            OutputStreamWriter(connection.outputStream).use { it.write(body.toString()) }
            connection.responseCode
        } catch (e: Exception) {
            Log.w(TAG, "Session report failed", e)
        } finally {
            connection?.disconnect()
        }
    }

    // Long-poll for commands from another device. The server holds each request
    // open until a command arrives (or ~25s), so a tap on a phone reaches the
    // player almost instantly. Ends when the session is gone (HTTP 404 once the
    // player has reported "stopped").
    private fun startCommandListener() {
        if (commandsActive || profileId <= 0 || serverBaseUrl.isEmpty()) return
        commandsActive = true
        val base = serverBaseUrl
        val thread = Thread {
            var after = 0L
            var misses = 0
            while (commandsActive) {
                var connection: HttpURLConnection? = null
                try {
                    connection = (URL("$base/api/sessions/$sessionId/commands?after=$after").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5000
                        readTimeout = 35000
                        applyAuth(this)
                    }
                    val code = connection.responseCode
                    if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                        // Either the first report is still in flight, or the session ended.
                        if (++misses > 5) break
                        Thread.sleep(1500)
                        continue
                    }
                    if (code != HttpURLConnection.HTTP_OK) {
                        Thread.sleep(4000)
                        continue
                    }
                    misses = 0
                    val text = BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
                    val json = JSONObject(text)
                    val cmds = json.optJSONArray("commands")
                    if (cmds != null) {
                        for (i in 0 until cmds.length()) {
                            val c = cmds.getJSONObject(i)
                            after = maxOf(after, c.optLong("seq"))
                            val action = c.optString("action")
                            val delta = c.optDouble("delta", 0.0)
                            val position = c.optDouble("position", 0.0)
                            mainHandler.post { applyRemoteCommand(action, delta, position) }
                        }
                    }
                    after = maxOf(after, json.optLong("seq", after))
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (!commandsActive) break
                    try { Thread.sleep(4000) } catch (ie: InterruptedException) { break }
                } finally {
                    connection?.disconnect()
                }
            }
        }
        thread.isDaemon = true
        thread.name = "vyzn-commands"
        commandThread = thread
        thread.start()
    }

    private fun applyRemoteCommand(action: String, delta: Double, position: Double) {
        val p = player ?: return
        when (action) {
            "play" -> p.playWhenReady = true
            "pause" -> p.playWhenReady = false
            "toggle" -> p.playWhenReady = !p.playWhenReady
            "seek_rel" -> {
                val upper = if (p.duration > 0) p.duration else Long.MAX_VALUE
                p.seekTo((p.currentPosition + (delta * 1000).toLong()).coerceIn(0L, upper))
            }
            "seek" -> p.seekTo((position * 1000).toLong().coerceAtLeast(0L))
            "stop" -> finish()
        }
        mainHandler.postDelayed({ postSessionOnce() }, 200)
    }

    private fun reportProgressOnce() {
        val exoPlayer = player ?: return
        if (profileId <= 0) return // no active profile — nothing to attribute progress to
        val positionSeconds = exoPlayer.currentPosition / 1000.0
        val durationSeconds = if (knownDurationSeconds > 0.0) knownDurationSeconds else exoPlayer.duration / 1000.0
        if (durationSeconds <= 0.0) return // matches server.js's own "!duration" rejection — nothing useful to send yet

        val base = serverBaseUrl
        val id = itemId
        val profile = profileId
        progressExecutor.execute {
            postProgress(base, profile, id, positionSeconds, durationSeconds)
        }
    }

    private fun postProgress(base: String, profile: Long, id: Long, position: Double, duration: Double) {
        var connection: HttpURLConnection? = null
        try {
            val remoteId = remoteServerId
            val url = if (remoteId > 0) URL("$base/api/profiles/$profile/remote-progress")
                      else URL("$base/api/profiles/$profile/progress")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 5000
                readTimeout = 5000
                applyAuth(this)
            }
            val body = JSONObject().apply {
                if (remoteId > 0) put("server_id", remoteId)
                put("media_id", id)
                put("position_seconds", position)
                put("duration_seconds", duration)
            }
            OutputStreamWriter(connection.outputStream).use { it.write(body.toString()) }
            connection.responseCode // triggers the request; response body unused
        } catch (e: Exception) {
            // Best-effort, same as the web player's reportProgress() (a
            // plain unawaited fetch()) — a dropped progress update isn't
            // worth surfacing to the person mid-playback.
            Log.w(TAG, "Progress report failed", e)
        } finally {
            connection?.disconnect()
        }
    }

    // See server.js's GET /api/raw/:id/subtitles — triggers the same ffmpeg
    // text-subtitle extraction /api/stream uses for browser playback (and
    // the same up-to-2s grace period: fast when the .vtt is already
    // cached, otherwise returns null rather than holding up playback).
    // Null language/url fields, a network failure, or non-200 response all
    // just mean "play without subtitles" — never worth failing playback
    // over, same as a dropped progress report elsewhere in this class.
    // "/api" for this server's own library, "/api/remote/<id>" for a linked one.
    private fun apiPrefix(): String = if (remoteServerId > 0) "/api/remote/$remoteServerId" else "/api"

    private fun fetchSubtitleInfo(base: String, id: Long): SubtitleInfo? {
        var connection: HttpURLConnection? = null
        try {
            val url = URL("$base${apiPrefix()}/raw/$id/subtitles")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                applyAuth(this)
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
            val json = JSONObject(body)
            if (json.isNull("subtitleUrl")) return null
            val subtitleUrl = json.getString("subtitleUrl")
            val language = if (json.isNull("language")) null else json.getString("language")
            return SubtitleInfo(url = "$base$subtitleUrl", language = language)
        } catch (e: Exception) {
            Log.w(TAG, "Subtitle lookup failed for item $id", e)
            return null
        } finally {
            connection?.disconnect()
        }
    }

    private data class SubtitleInfo(val url: String, val language: String?)

    // D-pad scrubbing. By default ExoPlayer's controller is hidden, the first
    // Left/Right only wakes it, and then Left/Right just hop between the
    // control buttons — so you could never hold an arrow to wind through the
    // video. Here Left/Right (with the controls hidden, or with the timeline
    // already focused) always goes to the timeline bar, which scrubs on every
    // key repeat; the step grows the longer the key is held, and the seek is
    // committed shortly after you let go. Press Down to reach the buttons
    // (CC, etc.); while one of them is focused, Left/Right navigate between
    // buttons as before.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        lastInputAt = SystemClock.elapsedRealtime()
        val code = event.keyCode
        val isHorizontal = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
        if (isHorizontal && player != null && upNextCard.visibility != View.VISIBLE) {
            val timeBarId = resources.getIdentifier("exo_progress", "id", packageName)
            val timeBar = if (timeBarId != 0) playerView.findViewById<View>(timeBarId) else null
            if (timeBar is DefaultTimeBar) {
                val controlsUp = playerView.isControllerFullyVisible
                if (!controlsUp || timeBar.hasFocus()) {
                    if (!controlsUp) playerView.showController()
                    if (!timeBar.hasFocus()) timeBar.requestFocus()
                    // Longer hold -> bigger jumps (10s, then 20s, then 45s per key repeat).
                    val repeat = event.repeatCount
                    timeBar.setKeyTimeIncrement(
                        when {
                            repeat < 8 -> 10_000L
                            repeat < 25 -> 20_000L
                            else -> 45_000L
                        }
                    )
                    playerView.showController() // keep the bar on screen while scrubbing
                    return timeBar.dispatchKeyEvent(event)
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        stopProgressReporting()
        stopPostPlaybackWatcher()
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        reportProgressOnce() // final update on close, mirroring hidePlayerInternal()'s reportProgress() in app.js
        stopSessionReporting()
        if (profileId > 0 && serverBaseUrl.isNotEmpty()) {
            val stopBody = JSONObject().put("session_id", sessionId).put("kind", "native").put("state", "stopped")
            val base = serverBaseUrl
            val profile = profileId
            try {
                progressExecutor.execute { postSessionBody(base, profile, stopBody) }
            } catch (e: Exception) { /* executor closed */ }
        }
        player?.release()
        player = null
        progressExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VyznPlayer"
        private const val PROGRESS_INTERVAL_MS = 15000L
        // Matches app.js's UP_NEXT_TRIGGER_SECONDS/UP_NEXT_COUNTDOWN_SECONDS
        // exactly, so the native and browser players feel the same.
        private const val UP_NEXT_TRIGGER_SECONDS = 15
        private const val UP_NEXT_COUNTDOWN_SECONDS = 10
        private const val POST_PLAYBACK_POLL_MS = 1000L
        private const val CONTROLS_IDLE_MS = 5000L
        private val ENGLISH_NAME = Regex("\\beng(lish)?\\b", RegexOption.IGNORE_CASE)
        private val ORIGINAL_NAME = Regex("\\borig(inal)?\\b", RegexOption.IGNORE_CASE)
        private val FOREIGN_NAME = Regex(
            "[\\u0400-\\u04FF]|\\b(rus|russian|ukr|ukrainian|dub|dubbed|mvo|dvo|avo)\\b",
            RegexOption.IGNORE_CASE
        )
        private const val SESSION_INTERVAL_MS = 4000L

        const val EXTRA_SERVER_BASE_URL = "server_base_url"
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_REMOTE_SERVER_ID = "remote_server_id"
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_RESUME_SECONDS = "resume_seconds"
        const val EXTRA_DURATION_SECONDS = "duration_seconds"
        const val EXTRA_TITLE = "title"
        const val EXTRA_AUTH_COOKIE = "auth_cookie"
        const val EXTRA_AUTH_TOKEN = "auth_token"
    }
}
