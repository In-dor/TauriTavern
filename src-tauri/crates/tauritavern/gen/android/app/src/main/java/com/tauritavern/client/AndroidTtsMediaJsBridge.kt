package com.tauritavern.client

import android.content.Context
import android.os.Handler
import android.webkit.JavascriptInterface

class AndroidTtsMediaJsBridge(
  private val mainHandler: Handler,
  private val context: Context,
) {
  @JavascriptInterface
  fun updatePlayback(
    state: String,
    title: String,
    artist: String,
    positionMs: Long,
    durationMs: Long,
    canPause: Boolean,
  ) {
    mainHandler.post {
      val normalized = state.trim().lowercase()
      if (normalized == "stopped") {
        TtsMediaForegroundService.stop(context)
        return@post
      }

      val isPlaying = normalized == "playing"
      TtsMediaControlBus.currentCanPause = canPause
      TtsMediaForegroundService.update(
        context = context,
        isPlaying = isPlaying,
        title = title,
        artist = artist,
        positionMs = positionMs,
        durationMs = durationMs,
        canPause = canPause,
      )
    }
  }

  @JavascriptInterface
  fun stopPlayback() {
    mainHandler.post { TtsMediaForegroundService.stop(context) }
  }

  companion object {
    const val INTERFACE_NAME = "TauriTavernAndroidTtsBridge"
  }
}
