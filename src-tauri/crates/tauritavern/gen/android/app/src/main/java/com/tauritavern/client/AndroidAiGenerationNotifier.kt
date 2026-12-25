package com.tauritavern.client

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

class AndroidAiGenerationNotifier(
  private val context: Context,
) {
  private val appContext: Context = context.applicationContext

  fun onGenerationStart(
    taskId: String,
    kind: String = AiGenerationForegroundService.KIND_CHAT,
    title: String? = null,
    model: String? = null,
    phase: String? = null,
  ) {
    val normalizedKind = normalizeKind(kind)
    val (resolvedTitle, resolvedModel) = resolveMetadataForStart(normalizedKind, title, model)

    val intent =
      Intent(appContext, AiGenerationForegroundService::class.java).apply {
        action = AiGenerationForegroundService.ACTION_GENERATION_START
        putExtra(AiGenerationForegroundService.EXTRA_TASK_ID, taskId)
        putExtra(AiGenerationForegroundService.EXTRA_KIND, normalizedKind)
        if (!resolvedTitle.isNullOrBlank()) {
          putExtra(AiGenerationForegroundService.EXTRA_TITLE, resolvedTitle)
        }
        if (!resolvedModel.isNullOrBlank()) {
          putExtra(AiGenerationForegroundService.EXTRA_MODEL, resolvedModel)
        }
        if (!phase.isNullOrBlank()) {
          putExtra(AiGenerationForegroundService.EXTRA_PHASE, phase)
        }
      }

    try {
      ContextCompat.startForegroundService(appContext, intent)
    } catch (error: Throwable) {
      Log.w(LOG_TAG, "Background FGS start rejected, posting direct promoted fallback", error)
      AiGenerationForegroundService.handleFallbackStart(
        context = appContext,
        taskId = taskId,
        kind = normalizedKind,
        title = resolvedTitle,
        model = resolvedModel,
        phase = phase,
      )
    }
  }

  fun acknowledgeCompletionNotification() {
    val notificationManager =
      appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    notificationManager?.cancel(AiGenerationForegroundService.COMPLETION_NOTIFICATION_ID)
    AiGenerationForegroundService.cancelPendingDetachAndDismissIfIdle()
    if (!AiGenerationForegroundService.hasActiveOrFallbackTasks()) {
      notificationManager?.cancel(AiGenerationForegroundService.NOTIFICATION_ID)
    }
  }

  fun onGenerationProgress(outputTokens: Long) {
    val intent =
      Intent(appContext, AiGenerationForegroundService::class.java).apply {
        action = AiGenerationForegroundService.ACTION_GENERATION_PROGRESS
        putExtra(AiGenerationForegroundService.EXTRA_OUTPUT_TOKENS, outputTokens)
      }
    try {
      appContext.startService(intent)
    } catch (error: IllegalStateException) {
      Log.d(LOG_TAG, "Progress startService rejected; updating fallback if active", error)
      AiGenerationForegroundService.handleFallbackProgress(
        context = appContext,
        taskId = null,
        kind = null,
        phase = null,
        outputTokens = outputTokens,
        step = -1,
        totalSteps = -1,
        detail = null,
        title = null,
      )
    }
  }

  fun onGenerationProgressUpdate(
    taskId: String,
    kind: String? = null,
    phase: String? = null,
    outputTokens: Long = -1L,
    step: Int = -1,
    totalSteps: Int = -1,
    detail: String? = null,
    title: String? = null,
  ) {
    val intent =
      Intent(appContext, AiGenerationForegroundService::class.java).apply {
        action = AiGenerationForegroundService.ACTION_GENERATION_PROGRESS
        putExtra(AiGenerationForegroundService.EXTRA_TASK_ID, taskId)
        if (!kind.isNullOrBlank()) {
          putExtra(AiGenerationForegroundService.EXTRA_KIND, normalizeKind(kind))
        }
        if (!phase.isNullOrBlank()) {
          putExtra(AiGenerationForegroundService.EXTRA_PHASE, phase)
        }
        putExtra(AiGenerationForegroundService.EXTRA_OUTPUT_TOKENS, outputTokens)
        putExtra(AiGenerationForegroundService.EXTRA_STEP, step)
        putExtra(AiGenerationForegroundService.EXTRA_TOTAL_STEPS, totalSteps)
        if (!detail.isNullOrBlank()) {
          putExtra(AiGenerationForegroundService.EXTRA_DETAIL, detail)
        }
        if (!title.isNullOrBlank()) {
          putExtra(AiGenerationForegroundService.EXTRA_TITLE, title)
        }
      }
    try {
      appContext.startService(intent)
    } catch (error: IllegalStateException) {
      Log.d(LOG_TAG, "Rich progress startService rejected; updating fallback if active", error)
      AiGenerationForegroundService.handleFallbackProgress(
        context = appContext,
        taskId = taskId,
        kind = kind?.let(::normalizeKind),
        phase = phase,
        outputTokens = outputTokens,
        step = step,
        totalSteps = totalSteps,
        detail = detail,
        title = title,
      )
    }
  }

  fun setGenerationMetadata(title: String?, model: String?) {
    val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
    val cleanModel = model?.trim()?.takeIf { it.isNotEmpty() }
    pendingMetaTitle = cleanTitle
    pendingMetaModel = cleanModel
    pendingMetaAtMs = System.currentTimeMillis()

    if (!AiGenerationForegroundService.hasActiveOrFallbackTasks()) {
      return
    }

    val intent =
      Intent(appContext, AiGenerationForegroundService::class.java).apply {
        action = AiGenerationForegroundService.ACTION_GENERATION_METADATA
        if (cleanTitle != null) {
          putExtra(AiGenerationForegroundService.EXTRA_TITLE, cleanTitle)
        }
        if (cleanModel != null) {
          putExtra(AiGenerationForegroundService.EXTRA_MODEL, cleanModel)
        }
      }
    try {
      appContext.startService(intent)
    } catch (error: IllegalStateException) {
      Log.d(LOG_TAG, "Metadata startService rejected; applying to fallback if active", error)
      AiGenerationForegroundService.handleFallbackMetadata(appContext, cleanTitle, cleanModel)
    }
  }

  fun onGenerationFinish(
    taskId: String,
    outcome: String,
    statusCode: Int,
    notifyCompletion: Boolean,
  ) {
    val intent =
      Intent(appContext, AiGenerationForegroundService::class.java).apply {
        action = AiGenerationForegroundService.ACTION_GENERATION_FINISH
        putExtra(AiGenerationForegroundService.EXTRA_TASK_ID, taskId)
        putExtra(AiGenerationForegroundService.EXTRA_OUTCOME, outcome)
        putExtra(AiGenerationForegroundService.EXTRA_STATUS_CODE, statusCode)
        putExtra(
          AiGenerationForegroundService.EXTRA_SHOW_COMPLETION_NOTIFICATION,
          notifyCompletion,
        )
      }
    try {
      appContext.startService(intent)
    } catch (error: Throwable) {
      Log.w(LOG_TAG, "Finish startService rejected; handling completion fallback directly", error)
      AiGenerationForegroundService.handleFallbackFinish(
        context = appContext,
        taskId = taskId,
        outcome = outcome,
        statusCode = statusCode,
        showCompletionNotification = notifyCompletion,
      )
    }
  }

  fun dismissActive(taskId: String) {
    AiGenerationForegroundService.dismissActiveOrFallback(appContext, taskId)
  }

  private fun resolveMetadataForStart(
    kind: String,
    title: String?,
    model: String?,
  ): Pair<String?, String?> {
    val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
    val cleanModel = model?.trim()?.takeIf { it.isNotEmpty() }
    if (kind == AiGenerationForegroundService.KIND_AGENT || kind == AiGenerationForegroundService.KIND_IMAGE) {
      return cleanTitle to cleanModel
    }
    val fresh = System.currentTimeMillis() - pendingMetaAtMs <= METADATA_TTL_MS
    val resolvedTitle = cleanTitle ?: if (fresh) pendingMetaTitle else null
    val resolvedModel = cleanModel ?: if (fresh) pendingMetaModel else null
    return resolvedTitle to resolvedModel
  }

  private fun normalizeKind(raw: String): String {
    return when (raw.trim().lowercase()) {
      AiGenerationForegroundService.KIND_AGENT -> AiGenerationForegroundService.KIND_AGENT
      AiGenerationForegroundService.KIND_IMAGE -> AiGenerationForegroundService.KIND_IMAGE
      AiGenerationForegroundService.KIND_TEXT -> AiGenerationForegroundService.KIND_TEXT
      AiGenerationForegroundService.KIND_HORDE -> AiGenerationForegroundService.KIND_HORDE
      else -> AiGenerationForegroundService.KIND_CHAT
    }
  }

  companion object {
    private const val LOG_TAG = "TauriTavernAI"
    private const val METADATA_TTL_MS = 15_000L

    @Volatile
    private var pendingMetaTitle: String? = null

    @Volatile
    private var pendingMetaModel: String? = null

    @Volatile
    private var pendingMetaAtMs: Long = 0L

    internal const val KEEPALIVE_CHANNEL_ID = "tauritavern_ai_generation_keepalive"
    internal const val LIVE_UPDATE_CHANNEL_ID = "tauritavern_ai_generation_live_updates"
    internal const val COMPLETION_CHANNEL_ID = "tauritavern_ai_generation_completion"

    internal fun ensureNotificationChannels(context: Context) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        return
      }

      val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

      val keepAliveChannel =
        NotificationChannel(
          KEEPALIVE_CHANNEL_ID,
          context.getString(R.string.notification_channel_ai_generation_name),
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = context.getString(R.string.notification_channel_ai_generation_description)
          setSound(null, null)
          enableVibration(false)
          setShowBadge(false)
        }

      val liveUpdateChannel =
        NotificationChannel(
          LIVE_UPDATE_CHANNEL_ID,
          context.getString(R.string.notification_channel_ai_live_updates_name),
          NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
          description =
            context.getString(R.string.notification_channel_ai_live_updates_description)
          setSound(null, null)
          enableVibration(false)
          setShowBadge(false)
        }

      val completionChannel =
        NotificationChannel(
          COMPLETION_CHANNEL_ID,
          context.getString(R.string.notification_channel_ai_completion_name),
          NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
          description =
            context.getString(R.string.notification_channel_ai_completion_description)
          setShowBadge(true)
        }

      notificationManager.createNotificationChannel(keepAliveChannel)
      notificationManager.createNotificationChannel(liveUpdateChannel)
      notificationManager.createNotificationChannel(completionChannel)
    }

    internal fun buildLaunchIntent(context: Context): PendingIntent {
      val intent =
        Intent(context, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

      return PendingIntent.getActivity(
        context,
        0,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    }
  }
}
