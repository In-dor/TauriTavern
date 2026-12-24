package com.tauritavern.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class TtsMediaActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    when (intent?.action) {
      ACTION_PLAY -> TtsMediaControlBus.dispatchControl("play")
      ACTION_PAUSE -> TtsMediaControlBus.dispatchControl("pause")
      ACTION_STOP -> {
        TtsMediaControlBus.dispatchControl("stop")
        TtsMediaForegroundService.stop(context.applicationContext)
      }
    }
  }

  companion object {
    const val ACTION_PLAY = "com.tauritavern.client.action.TTS_MEDIA_PLAY"
    const val ACTION_PAUSE = "com.tauritavern.client.action.TTS_MEDIA_PAUSE"
    const val ACTION_STOP = "com.tauritavern.client.action.TTS_MEDIA_STOP"
  }
}
