package com.tauritavern.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat

class TtsMediaForegroundService : Service() {
  private val notificationManager: NotificationManager by lazy {
    getSystemService(NOTIFICATION_SERVICE) as NotificationManager
  }

  private var mediaSession: MediaSession? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    ensureNotificationChannel(this)

    when (intent?.action) {
      ACTION_UPDATE -> handleUpdate(intent)
      ACTION_STOP -> stopPlaybackAndSelf()
      else -> stopSelf(startId)
    }

    return START_NOT_STICKY
  }

  override fun onDestroy() {
    releaseMediaSession()
    stopForeground(STOP_FOREGROUND_REMOVE)
    notificationManager.cancel(NOTIFICATION_ID)
    super.onDestroy()
  }

  private fun handleUpdate(intent: Intent) {
    val isPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, true)
    val rawTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().trim()
    val rawArtist = intent.getStringExtra(EXTRA_ARTIST).orEmpty().trim()
    val positionMs = intent.getLongExtra(EXTRA_POSITION_MS, 0L).coerceAtLeast(0L)
    val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, -1L)
    val canPause = intent.getBooleanExtra(EXTRA_CAN_PAUSE, true)
    TtsMediaControlBus.currentCanPause = canPause

    val title = rawTitle.ifEmpty { getString(R.string.notification_tts_default_title) }
    val artist = rawArtist.ifEmpty { getString(R.string.notification_tts_default_artist) }

    val session = ensureMediaSession()

    val metadataBuilder =
      MediaMetadata.Builder()
        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
        .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
    if (durationMs >= 0L) {
      metadataBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
    }
    session.setMetadata(metadataBuilder.build())

    val actions =
      if (canPause) {
        PlaybackState.ACTION_PLAY or
          PlaybackState.ACTION_PAUSE or
          PlaybackState.ACTION_PLAY_PAUSE or
          PlaybackState.ACTION_STOP
      } else {
        PlaybackState.ACTION_STOP
      }

    val playbackState =
      PlaybackState.Builder()
        .setState(
          if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
          positionMs,
          if (isPlaying) 1.0f else 0.0f,
        )
        .setActions(actions)
        .addCustomAction(
          PlaybackState.CustomAction.Builder(
            CUSTOM_ACTION_STOP,
            getString(R.string.notification_tts_stop),
            android.R.drawable.ic_menu_close_clear_cancel,
          ).build(),
        )
        .build()

    session.setPlaybackState(playbackState)
    session.isActive = true

    val notification = buildMediaNotification(session, isPlaying, title, artist, canPause)
    if (isPlaying) {
      postForegroundOrNotify(notification)
    } else {
      stopForeground(STOP_FOREGROUND_DETACH)
      runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
    }
  }

  private fun ensureMediaSession(): MediaSession {
    mediaSession?.let { return it }
    return MediaSession(this, SESSION_TAG).apply {
      setSessionActivity(AndroidAiGenerationNotifier.buildLaunchIntent(this@TtsMediaForegroundService))
      setCallback(
        object : MediaSession.Callback() {
          override fun onPlay() {
            TtsMediaControlBus.dispatchControl("play")
          }

          override fun onPause() {
            TtsMediaControlBus.dispatchControl("pause")
          }

          override fun onStop() {
            TtsMediaControlBus.dispatchControl("stop")
            stopPlaybackAndSelf()
          }

          override fun onCustomAction(action: String, extras: Bundle?) {
            if (action == CUSTOM_ACTION_STOP) {
              TtsMediaControlBus.dispatchControl("stop")
              stopPlaybackAndSelf()
            }
          }
        },
      )
      mediaSession = this
    }
  }

  private fun releaseMediaSession() {
    mediaSession?.let { session ->
      runCatching {
        session.setPlaybackState(
          PlaybackState.Builder()
            .setState(PlaybackState.STATE_STOPPED, 0L, 0.0f)
            .build(),
        )
        session.isActive = false
        session.release()
      }
    }
    mediaSession = null
  }

  private fun stopPlaybackAndSelf() {
    releaseMediaSession()
    stopForeground(STOP_FOREGROUND_REMOVE)
    notificationManager.cancel(NOTIFICATION_ID)
    stopSelf()
  }

  private fun buildMediaNotification(
    session: MediaSession,
    isPlaying: Boolean,
    title: String,
    artist: String,
    canPause: Boolean,
  ): Notification {
    val builder =
      Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(title)
        .setContentText(artist)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setOngoing(isPlaying)
        .setOnlyAlertOnce(true)
        .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(this))

    val compactIndices =
      if (canPause) {
        val toggleAction =
          if (isPlaying) TtsMediaActionReceiver.ACTION_PAUSE else TtsMediaActionReceiver.ACTION_PLAY
        val toggleIcon =
          if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val toggleLabel =
          if (isPlaying) {
            getString(R.string.notification_tts_pause)
          } else {
            getString(R.string.notification_tts_play)
          }

        builder.addAction(
          Notification.Action.Builder(
            Icon.createWithResource(this, toggleIcon),
            toggleLabel,
            buildActionPendingIntent(toggleAction, REQUEST_CODE_TOGGLE),
          ).build(),
        )
        builder.addAction(
          Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(R.string.notification_tts_stop),
            buildActionPendingIntent(TtsMediaActionReceiver.ACTION_STOP, REQUEST_CODE_STOP),
          ).build(),
        )
        intArrayOf(0, 1)
      } else {
        builder.addAction(
          Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            getString(R.string.notification_tts_stop),
            buildActionPendingIntent(TtsMediaActionReceiver.ACTION_STOP, REQUEST_CODE_STOP),
          ).build(),
        )
        intArrayOf(0)
      }

    builder.setStyle(
      Notification.MediaStyle()
        .setMediaSession(session.sessionToken)
        .setShowActionsInCompactView(*compactIndices),
    )

    return builder.build()
  }

  private fun buildActionPendingIntent(action: String, requestCode: Int): PendingIntent {
    val intent =
      Intent(this, TtsMediaActionReceiver::class.java).apply {
        this.action = action
        setPackage(packageName)
      }
    return PendingIntent.getBroadcast(
      this,
      requestCode,
      intent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
  }

  private fun postForegroundOrNotify(notification: Notification) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
    } catch (error: Throwable) {
      Log.w(LOG_TAG, "TTS startForeground rejected, falling back to notify()", error)
      runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
    }
  }

  companion object {
    private const val LOG_TAG = "TauriTavernTTS"
    private const val SESSION_TAG = "TauriTavernTtsSession"
    internal const val CHANNEL_ID = "tauritavern_tts_media_playback"
    const val NOTIFICATION_ID = 42010

    private const val ACTION_UPDATE = "com.tauritavern.client.action.TTS_SERVICE_UPDATE"
    private const val ACTION_STOP = "com.tauritavern.client.action.TTS_SERVICE_STOP"
    private const val CUSTOM_ACTION_STOP = "com.tauritavern.client.action.TTS_CUSTOM_STOP"

    private const val EXTRA_IS_PLAYING = "com.tauritavern.client.extra.TTS_IS_PLAYING"
    private const val EXTRA_TITLE = "com.tauritavern.client.extra.TTS_TITLE"
    private const val EXTRA_ARTIST = "com.tauritavern.client.extra.TTS_ARTIST"
    private const val EXTRA_POSITION_MS = "com.tauritavern.client.extra.TTS_POSITION_MS"
    private const val EXTRA_DURATION_MS = "com.tauritavern.client.extra.TTS_DURATION_MS"
    private const val EXTRA_CAN_PAUSE = "com.tauritavern.client.extra.TTS_CAN_PAUSE"

    private const val REQUEST_CODE_TOGGLE = 42011
    private const val REQUEST_CODE_STOP = 42012

    internal fun ensureNotificationChannel(context: Context) {
      val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      val channel =
        NotificationChannel(
          CHANNEL_ID,
          context.getString(R.string.notification_channel_tts_media_name),
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = context.getString(R.string.notification_channel_tts_media_description)
          setSound(null, null)
          enableVibration(false)
          setShowBadge(false)
        }
      notificationManager.createNotificationChannel(channel)
    }

    fun update(
      context: Context,
      isPlaying: Boolean,
      title: String,
      artist: String,
      positionMs: Long,
      durationMs: Long,
      canPause: Boolean,
    ) {
      val appContext = context.applicationContext
      val intent =
        Intent(appContext, TtsMediaForegroundService::class.java).apply {
          action = ACTION_UPDATE
          putExtra(EXTRA_IS_PLAYING, isPlaying)
          putExtra(EXTRA_TITLE, title)
          putExtra(EXTRA_ARTIST, artist)
          putExtra(EXTRA_POSITION_MS, positionMs)
          putExtra(EXTRA_DURATION_MS, durationMs)
          putExtra(EXTRA_CAN_PAUSE, canPause)
        }
      try {
        if (isPlaying) {
          ContextCompat.startForegroundService(appContext, intent)
        } else {
          appContext.startService(intent)
        }
      } catch (error: Throwable) {
        Log.w(LOG_TAG, "Failed to dispatch TTS media update to foreground service", error)
      }
    }

    fun stop(context: Context) {
      val appContext = context.applicationContext
      val intent =
        Intent(appContext, TtsMediaForegroundService::class.java).apply {
          action = ACTION_STOP
        }
      try {
        appContext.stopService(intent)
      } catch (error: Throwable) {
        Log.d(LOG_TAG, "Ignoring error stopping TTS media service", error)
      }
      val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
      notificationManager?.cancel(NOTIFICATION_ID)
    }
  }
}
