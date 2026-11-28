/*
 * PlaybackService.kt
 * Copyright (C) 2009-2023 Ultrasonic developers
 *
 * Distributed under terms of the GNU GPLv3 license.
 */
package org.moire.ultrasonic.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PendingIntent.FLAG_IMMUTABLE
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.TaskStackBuilder
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.C.USAGE_MEDIA
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.base.Predicate
import io.reactivex.rxjava3.disposables.CompositeDisposable
import java.util.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.moire.ultrasonic.R
import org.moire.ultrasonic.activity.NavigationActivity
import org.moire.ultrasonic.api.subsonic.allowSelfSignedCertificates
import org.moire.ultrasonic.app.UApp
import org.moire.ultrasonic.audiofx.EqualizerController
import org.moire.ultrasonic.data.ActiveServerProvider
import org.moire.ultrasonic.data.CachedDataSource
import org.moire.ultrasonic.domain.Track
import org.moire.ultrasonic.imageloader.ArtworkBitmapLoader
import org.moire.ultrasonic.service.MusicServiceFactory.getMusicService
import org.moire.ultrasonic.util.Constants
import org.moire.ultrasonic.util.PerfMetrics
import org.moire.ultrasonic.util.Settings
import org.moire.ultrasonic.util.Util
import org.moire.ultrasonic.util.Util.stopForegroundRemoveNotification
import org.moire.ultrasonic.util.toTrack
import timber.log.Timber

@SuppressLint("UnsafeOptInUsageError")
class PlaybackService :
    MediaLibraryService(),
    KoinComponent,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private lateinit var player: Player
    private lateinit var mediaLibrarySession: MediaLibrarySession
    private var equalizer: EqualizerController? = null
    private val activeServerProvider: ActiveServerProvider by inject()
    private val mediaPlayerManager: MediaPlayerManager by inject()

    private lateinit var librarySessionCallback: MediaLibrarySessionCallback

    // Tracks which allowSelfSignedCertificate value the current local player's OkHttpClient was
    // built with, so updateBackend() can tell whether a server switch actually requires
    // rebuilding it.
    private var localPlayerAllowsSelfSignedCert = false

    private var rxBusSubscription = CompositeDisposable()

    private var isStarted = false

    override fun onCreate() {
        Timber.i("onCreate called")
        super.onCreate()
        // Without this, the media notification (and the icon Android shows for it in the
        // notification shade's Quick Settings media card / output switcher) falls back to
        // Media3's own default small icon, a generic headphones glyph
        // (androidx.media3.session:R.drawable.media3_notification_small_icon) - other apps
        // (Spotify, Symfonium) set their own icon there, Taki wasn't setting one at all.
        val notificationProvider = DefaultMediaNotificationProvider.Builder(this).build()
        notificationProvider.setSmallIcon(R.drawable.ic_launcher_monochrome)
        setMediaNotificationProvider(notificationProvider)
        initializeSessionAndPlayer()
        setListener(MediaSessionServiceListener())
        instance = this
    }

    private fun getWakeModeFlag(): Int =
        if (ActiveServerProvider.isOffline()) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK

    override fun onDestroy() {
        Timber.i("onDestroy called")
        releasePlayerAndSession()
        super.onDestroy()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession =
        mediaLibrarySession

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping Taki out of Recents is not an order to stop the music (#36). The Media3 default
        // would pause everything unless Player.isPlaying(), which is false while buffering.
        if (shouldContinuePlaybackAfterTaskRemoved(
                playWhenReady = player.playWhenReady,
                playbackState = player.playbackState,
                mediaItemCount = player.mediaItemCount,
                networkRecoveryPending = mediaPlayerManager.isNetworkRecoveryPending
            )
        ) {
            Timber.i("Task removed, but playback is wanted: keeping the session running")
            return
        }
        Timber.i("Task removed and nothing is playing: finishing the session")
        releasePlayerAndSession()
        super.onTaskRemoved(rootIntent)
    }

    private fun releasePlayerAndSession() {
        Timber.i("Releasing player and session")
        mediaPlayerManager.serializeCurrentSessionSync()
        // Broadcast that the service is being shutdown
        RxBus.stopServiceCommandPublisher.onNext(Unit)

        player.removeListener(listener)
        player.release()
        mediaLibrarySession.release()
        // Cancel browse/resolution requests still in flight; they must not outlive the session.
        librarySessionCallback.release()
        rxBusSubscription.dispose()
        isStarted = false
        stopForegroundRemoveNotification()
        stopSelf()
        instance = null
    }

    private var resolveCallCount = 0
    private val resolvedTrackIds = HashSet<String>()

    /**
     * Rejects stream responses whose body is a Subsonic error envelope (or a proxy error page)
     * rather than audio. Navidrome answers HTTP 200 with an `<subsonic-response status="failed">`
     * XML body when a track id no longer resolves to a file (renamed on disk, library not
     * rescanned); without this check Media3 hands the XML to its extractors and fails with an
     * opaque "Source error" / UnrecognizedInputFormatException. A non-audio content type instead
     * raises ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE, which is diagnosable and actionable.
     */
    private val audioStreamContentTypePredicate = Predicate<String> { contentType ->
        val normalized = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        normalized.isEmpty() || normalized !in NON_AUDIO_STREAM_CONTENT_TYPES
    }

    private val resolver: ResolvingDataSource.Resolver = ResolvingDataSource.Resolver {
        val callIndex = ++resolveCallCount
        val components = it.uri.toString().split('|')
        val id = components[0]
        val isNewTrack = resolvedTrackIds.add(id)
        PerfMetrics.mark(
            "stream_url_resolve:$callIndex:" +
                (if (isNewTrack) "new_track" else "repeat_track") +
                ":pos=${it.position}:len=${it.length}"
        )
        val perfToken = PerfMetrics.start("stream_url_resolve:$callIndex")
        val bitrate = components[1].toInt()
        val uri = getMusicService().getStreamUrl(id, bitrate, null)!!
        PerfMetrics.end("stream_url_resolve:$callIndex", perfToken)

        val headers = HashMap<String, String>()
        val httpUrl = uri.toHttpUrl()
        if (httpUrl.username.isNotEmpty() &&
            httpUrl.password.isNotEmpty()
        ) {
            headers["Authorization"] =
                Credentials.basic(
                    httpUrl.username,
                    httpUrl.password
                )
        }

        // Set request headers to:
        // 1. Remove icy-metadata headers set by media3 (for AirSonic to stream correctly)
        // 2. Add the Authorization header for streaming with HTTP basic auth to work
        it.buildUpon().setUri(uri).setHttpRequestHeaders(headers).build()
    }

    private fun initializeSessionAndPlayer() {
        if (isStarted) return
        val perfToken = PerfMetrics.start("playback_service_init")

        val desiredBackend = if (activeServerProvider.getActiveServer().jukeboxByDefault) {
            Timber.i("Jukebox enabled by default")
            MediaPlayerManager.PlayerBackend.JUKEBOX
        } else {
            MediaPlayerManager.PlayerBackend.LOCAL
        }

        player = createNewBackend(desiredBackend)

        actualBackend = desiredBackend

        // Create browser interface
        librarySessionCallback = MediaLibrarySessionCallback()

        // This will need to use the AutoCalls
        mediaLibrarySession = MediaLibrarySession.Builder(this, player, librarySessionCallback)
            .setSessionActivity(getPendingIntentForContent())
            .setBitmapLoader(ArtworkBitmapLoader())
            .build()

        // Send custom layout to legacy session.
        mediaLibrarySession.setCustomLayout(librarySessionCallback.defaultCustomCommands)

        // Set a listener to update the API client when the active server has changed
        rxBusSubscription += RxBus.activeServerChangedObservable.subscribe {
            // Recreate the player to ensure we use the correct OkHttpClient and settings
            actualBackend?.let { updateBackend(it) }
            // Set the player wake mode
            (player as? ExoPlayer)?.setWakeMode(getWakeModeFlag())
            // Tell Android Auto (and other browsers) to reload the catalog of the new server
            librarySessionCallback.notifyCatalogChanged(mediaLibrarySession)
        }

        // Another music folder shows other artists and albums: reload the catalog as well
        rxBusSubscription += RxBus.musicFolderChangedEventObservable.subscribe {
            librarySessionCallback.notifyCatalogChanged(mediaLibrarySession)
        }

        // Set a listener to reset the ShuffleOrder
        rxBusSubscription += RxBus.shufflePlayObservable.subscribe { event ->
            // This only applies for local playback
            val exo = if (player is ExoPlayer) {
                player as ExoPlayer
            } else {
                return@subscribe
            }
            val len = player.currentTimeline.windowCount

            // Whatever was waiting for its queue is out of date now
            dropPendingShuffleOrder()

            // A queue that is being put back (a restored session, a rebuilt queue) brings the play order it
            // had. It is given to the player as it is, once the player holds that very queue: the
            // controller's changes reach the player a moment after they were made, so the order may have
            // to wait for them. Meanwhile the player keeps the order it has.
            if (event.enabled && event.order != null) {
                val order = explicitShuffleOrder(event, player.currentTimeline)
                if (order != null) {
                    applyShuffleOrder(exo, order)
                } else {
                    Timber.i(
                        "Waiting for the queue the given shuffle order is for (order of %d, player holds %d)",
                        event.order.size,
                        len
                    )
                    pendingShuffleOrder.hold(event)
                    mainHandler.postDelayed(dropPendingShuffleOrderRunnable, PENDING_SHUFFLE_ORDER_TIMEOUT_MS)
                }
                return@subscribe
            }

            Timber.i(
                "Resetting shuffle order, isShuffled: %s, reshuffleAll: %s",
                event.enabled,
                event.reshuffleAll
            )

            // If disabling Shuffle return early
            if (!event.enabled) {
                return@subscribe exo.setShuffleOrder(
                    ShuffleOrder.UnshuffledShuffleOrder(len)
                )
            }

            // A whole-queue shuffle (Album / collection "Shuffle") uses anchor = -1 so every
            // position is shuffled and the first window is random. Otherwise keep everything up
            // to and including the current track in place and only shuffle what comes after it.
            val anchor = if (event.reshuffleAll) -1 else player.currentMediaItemIndex
            val seed = System.currentTimeMillis()
            val random = Random(seed)

            val list = createShuffleListFromAnchor(anchor, len, random)
            Timber.i("New Shuffle order: %s", list.joinToString { it.toString() })
            exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(list, seed)
        }

        // Listen to the shutdown command
        rxBusSubscription += RxBus.shutdownCommandObservable.subscribe {
            Timber.i("Received destroy command via Rx")
            onDestroy()
        }

        player.addListener(listener)
        isStarted = true
        PerfMetrics.end("playback_service_init", perfToken)
    }

    private fun updateBackend(newBackend: MediaPlayerManager.PlayerBackend) {
        // The active-server-changed subscriber (see initializeSessionAndPlayer) calls this with
        // the backend that's already active, on every server switch including going in/out of
        // Offline -- but nothing about a LOCAL backend actually depends on which server is
        // active beyond this flag: stream URLs are resolved fresh per request (see `resolver`),
        // not baked into the player. Skip tearing down a perfectly good ExoPlayer/OkHttpClient
        // (which recreates the OkHttp SSLContext, a main-thread-blocking call StrictMode flags)
        // when there is nothing to actually change.
        val allowSelfSignedCert = activeServerProvider.getActiveServer().allowSelfSignedCertificate
        if (newBackend == actualBackend &&
            newBackend == MediaPlayerManager.PlayerBackend.LOCAL &&
            localPlayerAllowsSelfSignedCert == allowSelfSignedCert
        ) {
            Timber.i("Active server changed, but local playback backend is unaffected")
            return
        }

        Timber.i("Switching player backends")
        // Remove old listeners
        player.removeListener(listener)
        player.release()

        player = createNewBackend(newBackend)

        // Add fresh listeners
        player.addListener(listener)

        mediaLibrarySession.player = player

        actualBackend = newBackend
    }

    private fun createNewBackend(newBackend: MediaPlayerManager.PlayerBackend): Player =
        if (newBackend == MediaPlayerManager.PlayerBackend.JUKEBOX) {
            getJukeboxPlayer()
        } else {
            getLocalPlayer()
        }

    private fun getJukeboxPlayer(): Player = JukeboxMediaPlayer()

    private fun getLocalPlayer(): Player {
        // Create a new plain OkHttpClient
        val allowSelfSignedCert = activeServerProvider.getActiveServer().allowSelfSignedCertificate
        localPlayerAllowsSelfSignedCert = allowSelfSignedCert
        val builder = OkHttpClient.Builder()
        if (allowSelfSignedCert) {
            builder.allowSelfSignedCertificates()
        }
        val client = builder.build()

        // Create the wrapped data sources:
        // CachedDataSource is the first. If it cannot find a file,
        // it will forward to ResolvingDataSource, which will create a URL through the resolver
        // and pass it onto the OkHttpDataSource.
        val okHttpDataSource = OkHttpDataSource.Factory(client)
            .setContentTypePredicate(audioStreamContentTypePredicate)
        val resolvingDataSource = ResolvingDataSource.Factory(okHttpDataSource, resolver)
        val cacheDataSourceFactory: DataSource.Factory =
            CachedDataSource.Factory(resolvingDataSource)

        // Create the player
        val player = ExoPlayer.Builder(this, TakiRenderersFactory(this))
            .setAudioAttributes(getAudioAttributes(), true)
            .setWakeMode(getWakeModeFlag())
            .setHandleAudioBecomingNoisy(true)
            .setLoadControl(createPlaybackLoadControl())
            .setMediaSourceFactory(
                // #35: transient HTTP statuses (502/503/504/429) are retried for a bounded time
                DefaultMediaSourceFactory(cacheDataSourceFactory)
                    .setLoadErrorHandlingPolicy(PlaybackLoadErrorPolicy())
            )
            .setSeekBackIncrementMs(Settings.SEEK_INTERVAL.toLong())
            .setSeekForwardIncrementMs(Settings.SEEK_INTERVAL.toLong())
            .build()

        // Enable audio offload
        if (Settings.useHwOffload) {
            player.enableOffload()
        }

        // Setup Equalizer
        equalizer = EqualizerController.create(player.audioSessionId)

        return player
    }

    private fun ExoPlayer.enableOffload() {
        trackSelectionParameters = trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(
                TrackSelectionParameters.AudioOffloadPreferences
                    .Builder()
                    .setAudioOffloadMode(
                        TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                    )
                    .build()
            ).build()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingShuffleOrder = PendingShuffleOrder()
    private val dropPendingShuffleOrderRunnable = Runnable { dropPendingShuffleOrder() }

    private fun dropPendingShuffleOrder() {
        if (pendingShuffleOrder.isHolding) Timber.w("Dropping a shuffle order whose queue never arrived")
        pendingShuffleOrder.clear()
        mainHandler.removeCallbacks(dropPendingShuffleOrderRunnable)
    }

    private fun applyShuffleOrder(exo: ExoPlayer, order: IntArray) {
        Timber.i("Applying the given shuffle order of %d items", order.size)
        exo.shuffleOrder = ShuffleOrder.DefaultShuffleOrder(order, System.currentTimeMillis())
    }

    private val listener: Player.Listener = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            // A shuffle order that was waiting for its queue: apply it as soon as the queue is in
            val order = pendingShuffleOrder.take(timeline) ?: return
            mainHandler.removeCallbacks(dropPendingShuffleOrderRunnable)
            // Not from inside the callback: the player is changing its own timeline here
            mainHandler.post { (player as? ExoPlayer)?.let { applyShuffleOrder(it, order) } }
        }

        override fun onTracksChanged(tracks: Tracks) {
            updateReplayGain(tracks)
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            // Repeat can change from any controller; keep the buttons shown by the others in step.
            librarySessionCallback.refreshCustomLayout(mediaLibrarySession)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // Since we cannot update the metadata of the media item after creation,
            // we cannot set change the rating on it
            // Therefore the track must be our source of truth
            val track = mediaItem?.toTrack()
            if (track != null) {
                updateCustomHeartButton(track.starred)
            }
        }
    }

    private fun updateCustomHeartButton(isHeart: Boolean) {
        librarySessionCallback.updateCustomHeartButton(mediaLibrarySession, isHeart)
    }

    private fun updateReplayGain(tracks: Tracks) {
        // Always reset the volume to the default in case we fail to set replaygain for some reason.
        player.volume = 1f
        val context = UApp.applicationContext()
        var replayGainType = ReplayGainType.TrackGainWithFallback
        when (Settings.replayGain) {
            context.getString(R.string.setting_key_replaygain_disabled) -> return

            context.getString(R.string.setting_key_replaygain_dynamic) -> {
                if (isSingleAlbumPlaylist(player)) {
                    replayGainType = ReplayGainType.AlbumGainWithFallback
                } else {
                    replayGainType = ReplayGainType.TrackGainWithFallback
                }
            }

            context.getString(R.string.setting_key_replaygain_prefer_track) -> {
                replayGainType = ReplayGainType.TrackGainWithFallback
            }

            context.getString(R.string.setting_key_replaygain_prefer_album) -> {
                replayGainType = ReplayGainType.AlbumGainWithFallback
            }

            context.getString(R.string.setting_key_replaygain_track_only) -> {
                replayGainType = ReplayGainType.TrackGain
            }

            context.getString(R.string.setting_key_replaygain_album_only) -> {
                replayGainType = ReplayGainType.AlbumGain
            }
        }
        val volume = getReplayGainVolume(replayGainType, tracks)
        Timber.d("Applying ReplayGain %s adjustment: %f", replayGainType, volume)
        player.volume = volume
    }

    private fun getPendingIntentForContent(): PendingIntent {
        val intent = Intent(this, NavigationActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE
        intent.action = Intent.ACTION_MAIN
        intent.putExtra(Constants.INTENT_SHOW_PLAYER, true)
        return PendingIntent.getActivity(this, 0, intent, flags)
    }

    private fun getAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    private inner class MediaSessionServiceListener : Listener {

        /**
         * This method is only required to be implemented on Android 12 or above when an attempt is made
         * by a media controller to resume playback when the {@link MediaSessionService} is in the
         * background.
         */
        override fun onForegroundServiceStartNotAllowedException() {
            val notificationManagerCompat = NotificationManagerCompat.from(this@PlaybackService)
            Util.ensureNotificationChannel(
                id = NOTIFICATION_CHANNEL_ID,
                name = NOTIFICATION_CHANNEL_NAME,
                notificationManager = notificationManagerCompat
            )
            val pendingIntent =
                TaskStackBuilder.create(this@PlaybackService).run {
                    addNextIntent(Intent(this@PlaybackService, NavigationActivity::class.java))

                    val immutableFlag = FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT
                    getPendingIntent(0, immutableFlag)
                }
            val builder =
                NotificationCompat.Builder(this@PlaybackService, NOTIFICATION_CHANNEL_ID)
                    .setContentIntent(pendingIntent)
                    .setSmallIcon(R.drawable.media3_notification_small_icon)
                    .setContentTitle(getString(R.string.foreground_exception_title))
                    .setStyle(
                        NotificationCompat.BigTextStyle().bigText(
                            getString(R.string.foreground_exception_text)
                        )
                    )
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setAutoCancel(true)

            Util.postNotificationIfPermitted(
                notificationManagerCompat,
                NOTIFICATION_ID,
                builder.build()
            )
        }
    }

    companion object {
        var actualBackend: MediaPlayerManager.PlayerBackend? = null

        private var desiredBackend: MediaPlayerManager.PlayerBackend? = null
        fun setBackend(playerBackend: MediaPlayerManager.PlayerBackend) {
            desiredBackend = playerBackend
            instance?.updateBackend(playerBackend)
        }

        var instance: PlaybackService? = null

        private const val NOTIFICATION_CHANNEL_ID = "org.moire.ultrasonic.error"
        private const val NOTIFICATION_CHANNEL_NAME = "Ultrasonic error messages"
        const val CUSTOM_COMMAND_TOGGLE_HEART_ON =
            "org.moire.ultrasonic.HEART_ON"
        const val CUSTOM_COMMAND_TOGGLE_HEART_OFF =
            "org.moire.ultrasonic.HEART_OFF"
        const val CUSTOM_COMMAND_SHUFFLE =
            "org.moire.ultrasonic.SHUFFLE"
        const val CUSTOM_COMMAND_PLACEHOLDER =
            "org.moire.ultrasonic.PLACEHOLDER"
        const val CUSTOM_COMMAND_REPEAT_MODE =
            "org.moire.ultrasonic.REPEAT_MODE"
        private const val NOTIFICATION_ID = 3009

        /**
         * Content types a Subsonic-family server (or a reverse proxy in front of it) returns
         * *instead of* audio when a stream request fails. Compared case-insensitively against the
         * response content type with any `;charset=` parameter stripped.
         */
        private val NON_AUDIO_STREAM_CONTENT_TYPES = setOf(
            "application/xml",
            "text/xml",
            "application/json",
            "text/html",
        )
    }
}

/**
 * Builds a Media3 [ShuffleOrder] index array by Fisher-Yates-swapping the entries **after**
 * [anchorIndex] and leaving `0..anchorIndex` in natural order.
 *
 * - `anchorIndex = currentMediaItemIndex` keeps the current track (and everything before it) put
 *   and only shuffles what comes next - the Now Playing shuffle toggle / session restore.
 * - `anchorIndex = -1` shuffles every position, so `result[0]` (the first window Media3 will
 *   play) is random - a fresh Album / collection "Shuffle".
 *
 * The result is always a permutation of `0 until length`.
 */
internal fun createShuffleListFromAnchor(
    anchorIndex: Int,
    length: Int,
    random: Random
): IntArray {
    val list = IntArray(length) { it }
    for (i in anchorIndex + 1 until length) {
        val swapIndex = (anchorIndex + 1) + random.nextInt(i - anchorIndex)
        val swapItem = list[i]
        list[i] = list[swapIndex]
        list[swapIndex] = swapItem
    }
    return list
}
