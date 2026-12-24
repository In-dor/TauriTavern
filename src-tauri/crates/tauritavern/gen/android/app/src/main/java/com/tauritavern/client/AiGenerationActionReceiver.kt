package com.tauritavern.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class AiGenerationActionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    if (intent?.action != ACTION_STOP_GENERATION) {
      return
    }

    val taskId = intent.getStringExtra(AiGenerationForegroundService.EXTRA_TASK_ID).orEmpty()
    val cancelled =
      runCatching { AiGenerationNativeBridge.cancelTask(taskId) }
        .onFailure { error ->
          Log.w(LOG_TAG, "Native AI task cancellation failed for taskId=$taskId", error)
        }
        .getOrDefault(false)

    if (!cancelled) {
      AndroidAiGenerationNotifier(context.applicationContext).dismissActive(taskId)
    }
  }

  companion object {
    private const val LOG_TAG = "TauriTavernAI"
    const val ACTION_STOP_GENERATION = "com.tauritavern.client.action.AI_GENERATION_STOP"
  }
}
