package com.nova.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import android.util.Log

class PlaybackService : Service() {
    private lateinit var mediaSession: MediaSession
    private lateinit var notificationManager: NotificationManager
    private var foregroundStarted = false
    private var title = "Nova Player"
    private var artist = ""
    private var album = ""
    private var playing = false
    private var duration = 0L
    private var position = 0L
    private var artwork: Bitmap? = null
    private var playbackWakeLock: PowerManager.WakeLock? = null
    private var mediaSessionReleased = false

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        playbackWakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:media-playback")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Media playback", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Playback controls and current track"
                    setShowBadge(false)
                }
            )
        }
        createMediaSession()
    }

    private fun createMediaSession() {
        mediaSession = MediaSession(this, "NovaPlayer").apply {
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = sendControl(ACTION_PLAY)
                override fun onPause() = sendControl(ACTION_PAUSE)
                override fun onSkipToPrevious() = sendControl(ACTION_PREVIOUS)
                override fun onSkipToNext() = sendControl(ACTION_NEXT)
                override fun onSeekTo(pos: Long) {
                    sendControl(ACTION_SEEK, pos)
                }
            })
        }
        mediaSessionReleased = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_UPDATE && mediaSessionReleased) createMediaSession()
        var notificationChanged = true
        when (intent?.action) {
            ACTION_UPDATE -> notificationChanged = updatePlayback(intent)
            ACTION_CLEAR -> {
                stopPlaybackAndReleaseSession(notifyWebView = false)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_PLAY, ACTION_PAUSE, ACTION_PREVIOUS, ACTION_NEXT -> {
                sendControl(intent.action!!)
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
        if (!foregroundStarted) {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } else if (notificationChanged) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
        return START_NOT_STICKY
    }

    private fun updatePlayback(intent: Intent): Boolean {
        val nextTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Nova Player" }
        val nextArtist = intent.getStringExtra(EXTRA_ARTIST).orEmpty()
        val nextAlbum = intent.getStringExtra(EXTRA_ALBUM).orEmpty()
        val nextPlaying = intent.getBooleanExtra(EXTRA_PLAYING, false)
        val nextDuration = (intent.getDoubleExtra(EXTRA_DURATION, 0.0) * 1000).toLong().coerceAtLeast(0)
        val metadataChanged = nextTitle != title || nextArtist != artist || nextAlbum != album ||
            nextDuration != duration || intent.getBooleanExtra(EXTRA_ARTWORK_UPDATED, false)
        val notificationChanged = nextTitle != title || nextArtist != artist || nextAlbum != album ||
            nextPlaying != playing || intent.getBooleanExtra(EXTRA_ARTWORK_UPDATED, false)
        title = nextTitle
        artist = nextArtist
        album = nextAlbum
        playing = nextPlaying
        duration = nextDuration
        position = (intent.getDoubleExtra(EXTRA_POSITION, 0.0) * 1000).toLong().coerceAtLeast(0)
        updateWakeLock()

        if (intent.getBooleanExtra(EXTRA_ARTWORK_UPDATED, false)) {
            artwork = decodeArtwork(
                intent.getStringExtra(EXTRA_ARTWORK).orEmpty()
            )
        }

        if (metadataChanged) {
            val metadata = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration)
            artwork?.let {
                metadata.putBitmap(MediaMetadata.METADATA_KEY_ART, it)
                metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
            }
            mediaSession.setMetadata(metadata.build())
        }

        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SEEK_TO
        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    position,
                    if (playing) 1f else 0f
                )
                .build()
        )
        mediaSession.isActive = true
        return notificationChanged
    }

    private fun updateWakeLock() {
        val wakeLock = playbackWakeLock ?: return
        if (playing && !wakeLock.isHeld) wakeLock.acquire()
        else if (!playing && wakeLock.isHeld) wakeLock.release()
    }

    private fun decodeArtwork(base64: String): Bitmap? {
        if (base64.isNotBlank()) {
            return try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (error: IllegalArgumentException) {
                Log.w(TAG, "Unable to decode track artwork", error)
                null
            }
        }
        return null
    }

    private fun sendControl(action: String, seekPosition: Long? = null) {
        sendBroadcast(Intent(ACTION_MEDIA_CONTROL).setPackage(packageName).apply {
            putExtra(EXTRA_CONTROL, action)
            seekPosition?.let { putExtra(EXTRA_SEEK_POSITION, it) }
        })
    }

    private fun controlIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val playPauseAction = if (playing) ACTION_PAUSE else ACTION_PLAY
        val playPauseIcon = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(artist.ifBlank { album })
            .setSubText(album.takeIf { it.isNotBlank() })
            .setLargeIcon(artwork)
            .setContentIntent(openApp)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "Previous", controlIntent(ACTION_PREVIOUS, 1)).build())
            .addAction(Notification.Action.Builder(playPauseIcon, if (playing) "Pause" else "Play", controlIntent(playPauseAction, 2)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "Next", controlIntent(ACTION_NEXT, 3)).build())
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopPlaybackAndReleaseSession()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopPlaybackAndReleaseSession()
        super.onDestroy()
    }

    private fun stopPlaybackAndReleaseSession(notifyWebView: Boolean = true) {
        if (mediaSessionReleased) return
        if (notifyWebView) sendControl(ACTION_STOP_PLAYBACK)
        playing = false
        updateWakeLock()
        mediaSession.setPlaybackState(
            PlaybackState.Builder().setState(PlaybackState.STATE_NONE, 0, 0f).build()
        )
        mediaSession.setMetadata(MediaMetadata.Builder().build())
        mediaSession.isActive = false
        mediaSession.release()
        mediaSessionReleased = true
        if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIFICATION_ID)
        foregroundStarted = false
        title = "Nova Player"
        artist = ""
        album = ""
        duration = 0L
        position = 0L
        artwork = null
    }

    companion object {
        const val ACTION_UPDATE = "com.nova.player.UPDATE_MEDIA"
        const val ACTION_CLEAR = "com.nova.player.CLEAR_MEDIA"
        const val ACTION_MEDIA_CONTROL = "com.nova.player.MEDIA_CONTROL"
        const val ACTION_PLAY = "com.nova.player.PLAY"
        const val ACTION_PAUSE = "com.nova.player.PAUSE"
        const val ACTION_PREVIOUS = "com.nova.player.PREVIOUS"
        const val ACTION_NEXT = "com.nova.player.NEXT"
        const val ACTION_SEEK = "com.nova.player.SEEK"
        const val ACTION_STOP_PLAYBACK = "com.nova.player.STOP_PLAYBACK"
        const val EXTRA_CONTROL = "control"
        const val EXTRA_SEEK_POSITION = "seekPosition"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_ARTWORK = "artwork"
        const val EXTRA_ARTWORK_UPDATED = "artworkUpdated"
        const val EXTRA_PLAYING = "playing"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_POSITION = "position"

        private const val CHANNEL_ID = "nova_media_playback"
        private const val NOTIFICATION_ID = 42
        private const val TAG = "PlaybackService"
    }
}
