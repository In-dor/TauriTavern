package com.tauritavern.client

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.ProgressStyle
import androidx.core.graphics.drawable.IconCompat

class AiGenerationForegroundService : Service() {
  private val notificationManager: NotificationManager by lazy {
    getSystemService(NOTIFICATION_SERVICE) as NotificationManager
  }

  private val activeTasks = LinkedHashMap<String, TaskState>()
  private var lastUpdatedTaskId: String? = null
  private var detachedCompletionOnStop: Boolean = false
  private var latestStartId: Int = -1
  private val detachHandler = Handler(Looper.getMainLooper())
  private var pendingDetachRunnable: Runnable? = null

  @Volatile
  private var hasActiveTasksFlag: Boolean = false

  override fun onCreate() {
    super.onCreate()
    detachedCompletionOnStop = false
    latestStartId = -1
    cancelPendingDetach()
    runningInstance = this
    drainFallbackTasksInto(activeTasks)
    hasActiveTasksFlag = activeTasks.isNotEmpty()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    latestStartId = startId
    AndroidAiGenerationNotifier.ensureNotificationChannels(this)

    when (intent?.action) {
      null -> {
        if (activeTasks.isEmpty() && pendingDetachRunnable == null) {
          stopSelf(startId)
        }
      }
      ACTION_GENERATION_START -> handleGenerationStart(requireNotNull(intent.extras))
      ACTION_GENERATION_PROGRESS ->
        handleGenerationProgress(requireNotNull(intent.extras), startId)
      ACTION_GENERATION_METADATA ->
        handleGenerationMetadata(intent.extras ?: Bundle.EMPTY, startId)
      ACTION_GENERATION_FINISH ->
        handleGenerationFinish(requireNotNull(intent.extras), startId)
      ACTION_GENERATION_DISMISS -> handleGenerationDismiss(intent.extras, startId)
      else -> {
        Log.w(LOG_TAG, "Ignoring unknown AI service action: ${intent.action}")
        if (activeTasks.isEmpty() && pendingDetachRunnable == null) {
          stopSelf(startId)
        }
      }
    }

    return START_NOT_STICKY
  }

  override fun onDestroy() {
    cancelPendingDetach()
    detachHandler.removeCallbacksAndMessages(null)
    activeTasks.clear()
    hasActiveTasksFlag = false
    if (runningInstance === this) {
      runningInstance = null
    }
    if (!detachedCompletionOnStop) {
      stopForeground(STOP_FOREGROUND_REMOVE)
    }
    super.onDestroy()
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    Log.w(LOG_TAG, "AI generation foreground service reached the Android time limit")
    cancelPendingDetach()
    detachedCompletionOnStop = false
    activeTasks.clear()
    hasActiveTasksFlag = false
    stopForegroundAndSelf(startId)
  }

  internal fun hasActiveTasks(): Boolean = hasActiveTasksFlag

  private fun cancelPendingDetach() {
    pendingDetachRunnable?.let { detachHandler.removeCallbacks(it) }
    pendingDetachRunnable = null
  }

  internal fun cancelPendingDetachAndDismissNowIfIdle() {
    val action = {
      if (activeTasks.isEmpty()) {
        val hadPendingDetach = pendingDetachRunnable != null
        cancelPendingDetach()
        if (hadPendingDetach || !detachedCompletionOnStop) {
          detachedCompletionOnStop = false
          stopForeground(STOP_FOREGROUND_REMOVE)
          notificationManager.cancel(NOTIFICATION_ID)
          stopSelf()
        }
      }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      action()
    } else {
      detachHandler.post(action)
    }
  }

  private fun handleGenerationStart(extras: Bundle) {
    val taskId = requireTaskId(extras)
    val kind = normalizeKind(extras.getString(EXTRA_KIND))
    val title = extras.getString(EXTRA_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
    val model = extras.getString(EXTRA_MODEL)?.trim()?.takeIf { it.isNotEmpty() }
    val phase = extras.getString(EXTRA_PHASE)?.trim()?.takeIf { it.isNotEmpty() }

    cancelPendingDetach()
    detachedCompletionOnStop = false
    notificationManager.cancel(COMPLETION_NOTIFICATION_ID)

    val existing = activeTasks[taskId]
    if (existing == null) {
      activeTasks[taskId] =
        TaskState(
          taskId = taskId,
          kind = kind,
          title = title,
          model = model,
          phase = phase,
          startedAtMs = System.currentTimeMillis(),
        )
    } else {
      existing.kind = kind
      if (title != null) existing.title = title
      if (model != null) existing.model = model
      if (phase != null) existing.phase = phase
    }
    hasActiveTasksFlag = activeTasks.isNotEmpty()
    lastUpdatedTaskId = taskId

    renderActiveNotification(startForeground = true)
  }

  private fun handleGenerationProgress(extras: Bundle, startId: Int) {
    if (activeTasks.isEmpty()) {
      if (pendingDetachRunnable == null) {
        stopSelf(startId)
      }
      return
    }

    val explicitTaskId = extras.getString(EXTRA_TASK_ID)?.trim()?.takeIf { it.isNotEmpty() }
    val targetTask =
      if (explicitTaskId != null) {
        activeTasks[explicitTaskId]
      } else {
        selectLlmTask(activeTasks, lastUpdatedTaskId) ?: selectPrimaryTask(activeTasks, lastUpdatedTaskId)
      }

    if (targetTask == null) {
      return
    }

    applyProgressExtras(targetTask, extras)
    lastUpdatedTaskId = targetTask.taskId

    if (!supportsLiveUpdates()) {
      return
    }

    renderActiveNotification(startForeground = false)
  }

  private fun handleGenerationMetadata(extras: Bundle, startId: Int) {
    if (activeTasks.isEmpty()) {
      if (pendingDetachRunnable == null) {
        stopSelf(startId)
      }
      return
    }

    val title = extras.getString(EXTRA_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
    val model = extras.getString(EXTRA_MODEL)?.trim()?.takeIf { it.isNotEmpty() }
    if (title == null && model == null) {
      return
    }

    var updated = false
    for (task in activeTasks.values) {
      if (task.kind == KIND_CHAT || task.kind == KIND_TEXT || task.kind == KIND_HORDE) {
        if (title != null) task.title = title
        if (model != null) task.model = model
        updated = true
      }
    }

    if (updated && supportsLiveUpdates()) {
      renderActiveNotification(startForeground = false)
    }
  }

  private fun handleGenerationFinish(extras: Bundle, startId: Int) {
    val taskId = requireTaskId(extras)
    check(extras.containsKey(EXTRA_OUTCOME)) { "Missing generation outcome extra" }
    check(extras.containsKey(EXTRA_STATUS_CODE)) { "Missing status code extra" }
    check(extras.containsKey(EXTRA_SHOW_COMPLETION_NOTIFICATION)) {
      "Missing show completion notification extra"
    }

    val outcome = requireNotNull(extras.getString(EXTRA_OUTCOME))
    require(outcome == OUTCOME_SUCCEEDED || outcome == OUTCOME_FAILED || outcome == OUTCOME_CANCELLED) {
      "Invalid generation outcome: $outcome"
    }
    val statusCode = extras.getInt(EXTRA_STATUS_CODE)
    val showCompletionNotification = extras.getBoolean(EXTRA_SHOW_COMPLETION_NOTIFICATION)

    val removed = activeTasks.remove(taskId)
    hasActiveTasksFlag = activeTasks.isNotEmpty()
    if (removed == null) {
      Log.w(LOG_TAG, "Ignoring completion for unknown AI generation task: $taskId")
    }
    if (activeTasks.isNotEmpty()) {
      if (supportsLiveUpdates()) {
        renderActiveNotification(startForeground = false)
      }
      return
    }

    val finishedKind = removed?.kind ?: KIND_CHAT
    val finishedTitle = removed?.title

    if (
      showCompletionNotification &&
        outcome != OUTCOME_CANCELLED &&
        !AndroidAppPresence.isForegroundInteractive(this)
    ) {
      val success = outcome == OUTCOME_SUCCEEDED
      if (supportsLiveUpdates()) {
        val doneIslandNotification =
          buildLiveUpdateCompletionIslandNotification(
            context = this,
            success = success,
            statusCode = statusCode,
            kind = finishedKind,
            title = finishedTitle,
          )
        cancelPendingDetach()
        detachedCompletionOnStop = false
        postForegroundOrNotify(doneIslandNotification)
        vibrateCompletionIfAllowed(this)
        val detachRunnable =
          object : Runnable {
            override fun run() {
              if (pendingDetachRunnable !== this || activeTasks.isNotEmpty()) {
                return
              }
              pendingDetachRunnable = null
              detachedCompletionOnStop = true
              stopForeground(STOP_FOREGROUND_DETACH)
              runCatching { notificationManager.notify(NOTIFICATION_ID, doneIslandNotification) }
              stopSelfResult(if (latestStartId > 0) latestStartId else startId)
            }
          }
        pendingDetachRunnable = detachRunnable
        detachHandler.postDelayed(detachRunnable, COMPLETION_DETACH_DELAY_MS)
        return
      }

      notificationManager.cancel(COMPLETION_NOTIFICATION_ID)
      notificationManager.notify(
        COMPLETION_NOTIFICATION_ID,
        buildShadeCompletionNotification(
          context = this,
          success = success,
          statusCode = statusCode,
          kind = finishedKind,
          title = finishedTitle,
        ),
      )
    }

    cancelPendingDetach()
    detachedCompletionOnStop = false
    stopForegroundAndSelf(startId)
  }

  private fun handleGenerationDismiss(extras: Bundle?, startId: Int) {
    val taskId = extras?.getString(EXTRA_TASK_ID)?.trim().orEmpty()
    if (taskId.isEmpty()) {
      activeTasks.clear()
    } else {
      activeTasks.remove(taskId)
    }
    hasActiveTasksFlag = activeTasks.isNotEmpty()

    if (activeTasks.isNotEmpty()) {
      if (supportsLiveUpdates()) {
        renderActiveNotification(startForeground = false)
      }
      return
    }

    cancelPendingDetach()
    detachedCompletionOnStop = false
    notificationManager.cancel(COMPLETION_NOTIFICATION_ID)
    stopForegroundAndSelf(startId)
  }

  private fun renderActiveNotification(startForeground: Boolean) {
    val primary = selectPrimaryTask(activeTasks, lastUpdatedTaskId) ?: return
    val notification =
      if (supportsLiveUpdates()) {
        buildLiveUpdateGeneratingNotification(this, primary)
      } else {
        buildKeepAliveNotification(this, primary)
      }
    if (startForeground) {
      postForegroundOrNotify(notification)
    } else {
      runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
    }
  }

  private fun postForegroundOrNotify(notification: Notification) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
    } catch (error: Throwable) {
      Log.w(LOG_TAG, "AI startForeground rejected, falling back to notify()", error)
      runCatching { notificationManager.notify(NOTIFICATION_ID, notification) }
    }
  }

  private fun requireTaskId(extras: Bundle): String {
    val taskId = requireNotNull(extras.getString(EXTRA_TASK_ID)).trim()
    require(taskId.isNotEmpty()) { "Missing generation task id extra" }
    return taskId
  }

  private fun stopForegroundAndSelf(startId: Int) {
    detachedCompletionOnStop = false
    stopForeground(STOP_FOREGROUND_REMOVE)
    notificationManager.cancel(NOTIFICATION_ID)
    stopSelfResult(startId)
  }

  internal data class TaskState(
    val taskId: String,
    var kind: String,
    var title: String? = null,
    var model: String? = null,
    var phase: String? = null,
    var outputTokens: Long = 0L,
    var step: Int = -1,
    var totalSteps: Int = -1,
    var detail: String? = null,
    val startedAtMs: Long = System.currentTimeMillis(),
  )

  companion object {
    private const val LOG_TAG = "TauriTavernAI"
    private const val COMPLETION_VIBRATION_MS = 180L
    private const val COMPLETION_DETACH_DELAY_MS = 350L
    private const val MAX_PILL_CHARS = 11
    private const val REQUEST_CODE_STOP_GENERATION = 42002
    private const val REQUEST_CODE_DISMISS_COMPLETION = 42003

    const val ACTION_GENERATION_START = "com.tauritavern.client.action.AI_GENERATION_START"
    const val ACTION_GENERATION_PROGRESS = "com.tauritavern.client.action.AI_GENERATION_PROGRESS"
    const val ACTION_GENERATION_METADATA = "com.tauritavern.client.action.AI_GENERATION_METADATA"
    const val ACTION_GENERATION_FINISH = "com.tauritavern.client.action.AI_GENERATION_FINISH"
    const val ACTION_GENERATION_DISMISS = "com.tauritavern.client.action.AI_GENERATION_DISMISS"

    const val EXTRA_TASK_ID = "com.tauritavern.client.extra.TASK_ID"
    const val EXTRA_KIND = "com.tauritavern.client.extra.KIND"
    const val EXTRA_TITLE = "com.tauritavern.client.extra.TITLE"
    const val EXTRA_MODEL = "com.tauritavern.client.extra.MODEL"
    const val EXTRA_PHASE = "com.tauritavern.client.extra.PHASE"
    const val EXTRA_OUTPUT_TOKENS = "com.tauritavern.client.extra.OUTPUT_TOKENS"
    const val EXTRA_STEP = "com.tauritavern.client.extra.STEP"
    const val EXTRA_TOTAL_STEPS = "com.tauritavern.client.extra.TOTAL_STEPS"
    const val EXTRA_DETAIL = "com.tauritavern.client.extra.DETAIL"
    const val EXTRA_OUTCOME = "com.tauritavern.client.extra.OUTCOME"
    const val EXTRA_STATUS_CODE = "com.tauritavern.client.extra.STATUS_CODE"
    const val EXTRA_SHOW_COMPLETION_NOTIFICATION =
      "com.tauritavern.client.extra.SHOW_COMPLETION_NOTIFICATION"

    const val KIND_CHAT = "chat"
    const val KIND_TEXT = "text"
    const val KIND_HORDE = "horde"
    const val KIND_AGENT = "agent"
    const val KIND_IMAGE = "image"

    const val PHASE_THINKING = "thinking"
    const val PHASE_GENERATING = "generating"
    const val PHASE_TOOL = "tool"
    const val PHASE_RENDERING = "rendering"

    const val OUTCOME_SUCCEEDED = "succeeded"
    const val OUTCOME_FAILED = "failed"
    const val OUTCOME_CANCELLED = "cancelled"

    const val NOTIFICATION_ID = 42000
    const val COMPLETION_NOTIFICATION_ID = 42001

    @Volatile
    private var runningInstance: AiGenerationForegroundService? = null

    private val fallbackLock = Any()
    private val fallbackTasks = LinkedHashMap<String, TaskState>()
    private var fallbackLastUpdatedTaskId: String? = null

    internal fun supportsLiveUpdates(): Boolean =
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA

    internal fun hasActiveOrFallbackTasks(): Boolean {
      if (runningInstance?.hasActiveTasks() == true) {
        return true
      }
      synchronized(fallbackLock) {
        return fallbackTasks.isNotEmpty()
      }
    }

    internal fun cancelPendingDetachAndDismissIfIdle() {
      runningInstance?.cancelPendingDetachAndDismissNowIfIdle()
    }

    internal fun vibrateCompletionIfAllowed(context: Context) {
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
      val interruptionFilter = runCatching { nm?.currentInterruptionFilter }.getOrNull()
      if (
        interruptionFilter != null &&
          interruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
          interruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
      ) {
        return
      }

      val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      val ringerMode = runCatching { audioManager?.ringerMode }.getOrNull()
      if (ringerMode == AudioManager.RINGER_MODE_SILENT) {
        return
      }

      runCatching {
        val effect =
          VibrationEffect.createOneShot(
            COMPLETION_VIBRATION_MS,
            VibrationEffect.DEFAULT_AMPLITUDE,
          )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          val vibratorManager =
            context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
              ?: return@runCatching
          val vibrator = vibratorManager.defaultVibrator
          if (!vibrator.hasVibrator()) return@runCatching
          val attributes =
            VibrationAttributes.Builder()
              .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
              .build()
          vibrator.vibrate(effect, attributes)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          val vibratorManager =
            context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
              ?: return@runCatching
          val vibrator = vibratorManager.defaultVibrator
          if (!vibrator.hasVibrator()) return@runCatching
          val audioAttributes =
            AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_NOTIFICATION)
              .build()
          @Suppress("DEPRECATION")
          vibrator.vibrate(effect, audioAttributes)
        } else {
          @Suppress("DEPRECATION")
          val vibrator =
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return@runCatching
          if (!vibrator.hasVibrator()) return@runCatching
          val audioAttributes =
            AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_NOTIFICATION)
              .build()
          @Suppress("DEPRECATION")
          vibrator.vibrate(effect, audioAttributes)
        }
      }
    }

    private fun drainFallbackTasksInto(target: LinkedHashMap<String, TaskState>) {
      synchronized(fallbackLock) {
        if (fallbackTasks.isEmpty()) {
          return
        }
        fallbackTasks.forEach { (id, state) ->
          target.putIfAbsent(id, state)
        }
        fallbackTasks.clear()
        fallbackLastUpdatedTaskId = null
      }
    }

    internal fun handleFallbackStart(
      context: Context,
      taskId: String,
      kind: String,
      title: String?,
      model: String?,
      phase: String?,
    ) {
      AndroidAiGenerationNotifier.ensureNotificationChannels(context)
      val primary =
        synchronized(fallbackLock) {
          val existing = fallbackTasks[taskId]
          if (existing == null) {
            fallbackTasks[taskId] =
              TaskState(
                taskId = taskId,
                kind = normalizeKind(kind),
                title = title,
                model = model,
                phase = phase,
                startedAtMs = System.currentTimeMillis(),
              )
          } else {
            existing.kind = normalizeKind(kind)
            if (!title.isNullOrBlank()) existing.title = title
            if (!model.isNullOrBlank()) existing.model = model
            if (!phase.isNullOrBlank()) existing.phase = phase
          }
          fallbackLastUpdatedTaskId = taskId
          selectPrimaryTask(fallbackTasks, fallbackLastUpdatedTaskId)
        } ?: return

      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      val notif =
        if (supportsLiveUpdates()) {
          buildLiveUpdateGeneratingNotification(context, primary)
        } else {
          buildKeepAliveNotification(context, primary)
        }
      runCatching { nm.notify(NOTIFICATION_ID, notif) }
    }

    internal fun handleFallbackProgress(
      context: Context,
      taskId: String?,
      kind: String?,
      phase: String?,
      outputTokens: Long,
      step: Int,
      totalSteps: Int,
      detail: String?,
      title: String?,
    ) {
      if (!supportsLiveUpdates()) {
        return
      }
      val primary =
        synchronized(fallbackLock) {
          if (fallbackTasks.isEmpty()) {
            return
          }
          val target =
            if (!taskId.isNullOrBlank()) {
              fallbackTasks[taskId]
            } else {
              selectLlmTask(fallbackTasks, fallbackLastUpdatedTaskId)
                ?: selectPrimaryTask(fallbackTasks, fallbackLastUpdatedTaskId)
            } ?: return
          if (!kind.isNullOrBlank()) target.kind = normalizeKind(kind)
          if (!phase.isNullOrBlank()) target.phase = phase
          if (outputTokens >= 0L) target.outputTokens = maxOf(target.outputTokens, outputTokens)
          if (step >= 0) target.step = step
          if (totalSteps >= 0) target.totalSteps = totalSteps
          if (!detail.isNullOrBlank()) target.detail = detail
          if (!title.isNullOrBlank()) target.title = title
          fallbackLastUpdatedTaskId = target.taskId
          selectPrimaryTask(fallbackTasks, fallbackLastUpdatedTaskId)
        } ?: return

      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      runCatching { nm.notify(NOTIFICATION_ID, buildLiveUpdateGeneratingNotification(context, primary)) }
    }

    internal fun handleFallbackMetadata(context: Context, title: String?, model: String?) {
      if (!supportsLiveUpdates() || (title == null && model == null)) {
        return
      }
      val primary =
        synchronized(fallbackLock) {
          if (fallbackTasks.isEmpty()) {
            return
          }
          var updated = false
          for (task in fallbackTasks.values) {
            if (task.kind == KIND_CHAT || task.kind == KIND_TEXT || task.kind == KIND_HORDE) {
              if (title != null) task.title = title
              if (model != null) task.model = model
              updated = true
            }
          }
          if (!updated) return
          selectPrimaryTask(fallbackTasks, fallbackLastUpdatedTaskId)
        } ?: return

      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      runCatching { nm.notify(NOTIFICATION_ID, buildLiveUpdateGeneratingNotification(context, primary)) }
    }

    internal fun handleFallbackFinish(
      context: Context,
      taskId: String,
      outcome: String,
      statusCode: Int,
      showCompletionNotification: Boolean,
    ) {
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
      var remainingPrimary: TaskState? = null
      var removedTask: TaskState? = null
      synchronized(fallbackLock) {
        removedTask = fallbackTasks.remove(taskId)
        if (fallbackTasks.isNotEmpty()) {
          remainingPrimary = selectPrimaryTask(fallbackTasks, fallbackLastUpdatedTaskId)
        }
      }

      val stillActive = remainingPrimary
      if (stillActive != null) {
        if (supportsLiveUpdates()) {
          runCatching { nm.notify(NOTIFICATION_ID, buildLiveUpdateGeneratingNotification(context, stillActive)) }
        }
        return
      }

      val kind = removedTask?.kind ?: KIND_CHAT
      val title = removedTask?.title
      if (
        showCompletionNotification &&
          outcome != OUTCOME_CANCELLED &&
          !AndroidAppPresence.isForegroundInteractive(context)
      ) {
        AndroidAiGenerationNotifier.ensureNotificationChannels(context)
        val success = outcome == OUTCOME_SUCCEEDED
        if (supportsLiveUpdates()) {
          runCatching {
            nm.notify(
              NOTIFICATION_ID,
              buildLiveUpdateCompletionIslandNotification(context, success, statusCode, kind, title),
            )
          }
          vibrateCompletionIfAllowed(context)
          return
        }

        nm.cancel(COMPLETION_NOTIFICATION_ID)
        nm.notify(
          COMPLETION_NOTIFICATION_ID,
          buildShadeCompletionNotification(context, success, statusCode, kind, title),
        )
      }

      nm.cancel(NOTIFICATION_ID)
    }

    internal fun dismissActiveOrFallback(context: Context, taskId: String) {
      synchronized(fallbackLock) {
        if (taskId.isBlank()) {
          fallbackTasks.clear()
        } else {
          fallbackTasks.remove(taskId)
        }
      }

      val intent =
        Intent(context, AiGenerationForegroundService::class.java).apply {
          action = ACTION_GENERATION_DISMISS
          if (taskId.isNotBlank()) {
            putExtra(EXTRA_TASK_ID, taskId)
          }
        }
      val dispatched =
        runCatching {
          context.startService(intent)
          true
        }.getOrDefault(false)

      if (!dispatched || runningInstance == null) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(NOTIFICATION_ID)
        nm?.cancel(COMPLETION_NOTIFICATION_ID)
        runCatching { context.stopService(Intent(context, AiGenerationForegroundService::class.java)) }
      }
    }

    private fun applyProgressExtras(task: TaskState, extras: Bundle) {
      extras.getString(EXTRA_KIND)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        task.kind = normalizeKind(it)
      }
      extras.getString(EXTRA_PHASE)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        task.phase = it
      }
      if (extras.containsKey(EXTRA_OUTPUT_TOKENS)) {
        val incoming = extras.getLong(EXTRA_OUTPUT_TOKENS, -1L)
        if (incoming >= 0L) {
          task.outputTokens = maxOf(task.outputTokens, incoming)
        }
      }
      if (extras.containsKey(EXTRA_STEP)) {
        val step = extras.getInt(EXTRA_STEP, -1)
        if (step >= 0) {
          task.step = step
        }
      }
      if (extras.containsKey(EXTRA_TOTAL_STEPS)) {
        val total = extras.getInt(EXTRA_TOTAL_STEPS, -1)
        if (total >= 0) {
          task.totalSteps = total
        }
      }
      extras.getString(EXTRA_DETAIL)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        task.detail = it
      }
      extras.getString(EXTRA_TITLE)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        task.title = it
      }
    }

    private fun selectPrimaryTask(
      tasks: LinkedHashMap<String, TaskState>,
      lastUpdatedId: String?,
    ): TaskState? {
      if (tasks.isEmpty()) return null
      tasks.values.firstOrNull { it.kind == KIND_AGENT }?.let { return it }
      tasks.values.firstOrNull { it.kind == KIND_IMAGE }?.let { return it }
      if (lastUpdatedId != null) {
        tasks[lastUpdatedId]?.let { return it }
      }
      return tasks.values.lastOrNull()
    }

    private fun selectLlmTask(
      tasks: LinkedHashMap<String, TaskState>,
      lastUpdatedId: String?,
    ): TaskState? {
      if (lastUpdatedId != null) {
        val candidate = tasks[lastUpdatedId]
        if (candidate != null && (candidate.kind == KIND_CHAT || candidate.kind == KIND_TEXT || candidate.kind == KIND_HORDE)) {
          return candidate
        }
      }
      return tasks.values.lastOrNull {
        it.kind == KIND_CHAT || it.kind == KIND_TEXT || it.kind == KIND_HORDE
      }
    }

    private fun normalizeKind(raw: String?): String {
      return when (raw?.trim()?.lowercase()) {
        KIND_AGENT -> KIND_AGENT
        KIND_IMAGE -> KIND_IMAGE
        KIND_TEXT -> KIND_TEXT
        KIND_HORDE -> KIND_HORDE
        else -> KIND_CHAT
      }
    }

    private fun truncatePillText(raw: String, maxChars: Int = MAX_PILL_CHARS): String {
      val clean = raw.replace(Regex("\\s+"), " ").trim()
      if (clean.length <= maxChars) {
        return clean
      }
      return clean.take((maxChars - 1).coerceAtLeast(1)) + "…"
    }

    private fun buildActiveShortText(context: Context, task: TaskState): String {
      val raw =
        when (task.kind) {
          KIND_AGENT -> {
            val detail = task.detail?.trim().orEmpty()
            when {
              task.phase == PHASE_TOOL && detail.isNotEmpty() ->
                context.getString(R.string.notification_ai_agent_tool_short, detail)
              task.step > 0 && task.totalSteps > 0 ->
                context.getString(R.string.notification_ai_agent_steps_short, task.step, task.totalSteps)
              task.step > 0 ->
                context.getString(R.string.notification_ai_agent_step_short, task.step)
              task.phase == PHASE_THINKING ->
                context.getString(R.string.notification_ai_thinking_short)
              else ->
                context.getString(R.string.notification_ai_agent_short)
            }
          }
          KIND_IMAGE -> {
            if (task.step > 0 && task.totalSteps > 0) {
              context.getString(R.string.notification_ai_image_steps_short, task.step, task.totalSteps)
            } else {
              context.getString(R.string.notification_ai_image_short)
            }
          }
          else -> {
            when {
              task.phase == PHASE_THINKING && task.outputTokens <= 0L ->
                context.getString(R.string.notification_ai_thinking_short)
              task.outputTokens > 0L ->
                context.getString(R.string.notification_ai_generating_tokens_short, task.outputTokens)
              else ->
                context.getString(R.string.notification_ai_live_short)
            }
          }
        }
      return truncatePillText(raw)
    }

    private fun buildActiveTitle(context: Context, task: TaskState): String {
      val customTitle = task.title?.trim().orEmpty()
      if (customTitle.isNotEmpty()) {
        return customTitle
      }
      return when (task.kind) {
        KIND_AGENT -> context.getString(R.string.notification_ai_agent_title)
        KIND_IMAGE -> context.getString(R.string.notification_ai_image_title)
        else -> context.getString(R.string.notification_ai_live_title)
      }
    }

    private fun buildActiveBody(context: Context, task: TaskState): String {
      val parts = mutableListOf<String>()
      when (task.kind) {
        KIND_AGENT -> {
          val detail = task.detail?.trim().orEmpty()
          when {
            task.phase == PHASE_TOOL && detail.isNotEmpty() ->
              parts.add(context.getString(R.string.notification_ai_phase_tool, detail))
            task.phase == PHASE_THINKING ->
              parts.add(context.getString(R.string.notification_ai_phase_thinking))
          }
          if (task.step > 0 && task.totalSteps > 0) {
            parts.add("${task.step}/${task.totalSteps}")
          } else if (task.step > 0) {
            parts.add("#${task.step}")
          }
          if (task.outputTokens > 0L) {
            parts.add(context.getString(R.string.notification_ai_live_body, task.outputTokens))
          }
          if (parts.isEmpty()) {
            parts.add(context.getString(R.string.notification_ai_agent_title))
          }
        }
        KIND_IMAGE -> {
          if (task.step > 0 && task.totalSteps > 0) {
            parts.add("${task.step}/${task.totalSteps}")
          } else {
            parts.add(context.getString(R.string.notification_ai_image_body))
          }
          task.detail?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        }
        else -> {
          if (task.phase == PHASE_THINKING && task.outputTokens <= 0L) {
            parts.add(context.getString(R.string.notification_ai_phase_thinking))
          } else {
            parts.add(context.getString(R.string.notification_ai_live_body, task.outputTokens))
          }
          task.model?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        }
      }
      return parts.joinToString(" · ")
    }

    private fun buildStopPendingIntent(context: Context, taskId: String): PendingIntent {
      val stopIntent =
        Intent(context, AiGenerationActionReceiver::class.java).apply {
          action = AiGenerationActionReceiver.ACTION_STOP_GENERATION
          setPackage(context.packageName)
          putExtra(EXTRA_TASK_ID, taskId)
        }
      return PendingIntent.getBroadcast(
        context,
        REQUEST_CODE_STOP_GENERATION,
        stopIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
    }

    private fun buildDismissCompletionPendingIntent(context: Context): PendingIntent {
      val dismissIntent =
        Intent(context, AiGenerationActionReceiver::class.java).apply {
          action = AiGenerationActionReceiver.ACTION_DISMISS_COMPLETION
          setPackage(context.packageName)
        }
      return PendingIntent.getBroadcast(
        context,
        REQUEST_CODE_DISMISS_COMPLETION,
        dismissIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
    }

    internal fun buildKeepAliveNotification(context: Context, task: TaskState): Notification {
      return NotificationCompat.Builder(context, AndroidAiGenerationNotifier.KEEPALIVE_CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(
          task.title?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.notification_ai_keepalive_title),
        )
        .setContentText(context.getString(R.string.notification_ai_keepalive_body))
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setOngoing(true)
        .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(context))
        .addAction(
          android.R.drawable.ic_menu_close_clear_cancel,
          context.getString(R.string.notification_action_stop),
          buildStopPendingIntent(context, task.taskId),
        )
        .build()
    }

    internal fun buildLiveUpdateGeneratingNotification(
      context: Context,
      task: TaskState,
    ): Notification {
      val isHyperOs = HyperOsDetector.isHyperOsIslandDevice(context)
      val title = buildActiveTitle(context, task)
      val body = buildActiveBody(context, task)
      val shortText = buildActiveShortText(context, task)
      val hasDeterminateProgress = task.step > 0 && task.totalSteps > 0

      val builder =
        NotificationCompat.Builder(context, AndroidAiGenerationNotifier.LIVE_UPDATE_CHANNEL_ID)
          .setSmallIcon(if (isHyperOs) R.mipmap.ic_launcher else R.mipmap.ic_launcher_monochrome)
          .setContentTitle(title)
          .setContentText(body)
          .setShortCriticalText(shortText)
          .setCategory(NotificationCompat.CATEGORY_STATUS)
          .setPriority(NotificationCompat.PRIORITY_DEFAULT)
          .setOnlyAlertOnce(true)
          .setSilent(true)
          .setOngoing(true)
          .setRequestPromotedOngoing(true)
          .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
          .setShowWhen(true)
          .setWhen(task.startedAtMs)
          .setUsesChronometer(true)
          .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(context))
          .addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            context.getString(R.string.notification_action_stop),
            buildStopPendingIntent(context, task.taskId),
          )

      if (isHyperOs) {
        // HyperOS 4 Super Island partially implements AOSP ProgressStyle (renders a stray black
        // tracker dot and overlapping layout in expanded/lock-screen cards). Use Standard layout +
        // classic setProgress() and never set subText (avoids duplicate lines on expanded card).
        if (hasDeterminateProgress) {
          builder.setProgress(task.totalSteps, task.step.coerceAtMost(task.totalSteps), false)
        } else {
          builder.setProgress(0, 0, true)
        }
      } else {
        val pointColor = 0xFFECB7FF.toInt()
        val segmentColor = 0xFF86F7FA.toInt()
        val progressStyle = ProgressStyle()
        if (hasDeterminateProgress) {
          val max = task.totalSteps.coerceAtLeast(1)
          val current = task.step.coerceIn(0, max)
          progressStyle
            .setProgressTrackerIcon(
              IconCompat.createWithResource(context, R.mipmap.ic_launcher_monochrome),
            )
            .setProgressIndeterminate(false)
            .setProgressSegments(listOf(ProgressStyle.Segment(max).setColor(segmentColor)))
            .setProgressPoints(listOf(ProgressStyle.Point(max).setColor(pointColor)))
            .setProgress(current)
        } else {
          progressStyle.setProgressIndeterminate(true)
        }
        builder.setStyle(progressStyle)
      }

      return builder.build()
    }

    private fun buildDoneTitle(
      context: Context,
      success: Boolean,
      kind: String,
      title: String?,
    ): String {
      if (!success) {
        return context.getString(R.string.notification_ai_failed_title)
      }
      if (!title.isNullOrBlank()) {
        return title
      }
      return when (kind) {
        KIND_AGENT -> context.getString(R.string.notification_ai_done_agent_title)
        KIND_IMAGE -> context.getString(R.string.notification_ai_done_image_title)
        else -> context.getString(R.string.notification_ai_done_title)
      }
    }

    private fun buildDoneBody(context: Context, success: Boolean, statusCode: Int): String {
      if (success) {
        return context.getString(R.string.notification_ai_done_body)
      }
      return if (statusCode > 0) {
        context.getString(R.string.notification_ai_failed_body_with_code, statusCode)
      } else {
        context.getString(R.string.notification_ai_failed_body)
      }
    }

    private fun buildDoneShortText(context: Context, success: Boolean, statusCode: Int): String {
      val raw =
        if (success) {
          context.getString(R.string.notification_ai_done_short)
        } else if (statusCode > 0) {
          context.getString(R.string.notification_ai_failed_short_with_code, statusCode)
        } else {
          context.getString(R.string.notification_ai_failed_short)
        }
      return truncatePillText(raw)
    }

    internal fun buildLiveUpdateCompletionIslandNotification(
      context: Context,
      success: Boolean,
      statusCode: Int,
      kind: String,
      title: String?,
    ): Notification {
      val isHyperOs = HyperOsDetector.isHyperOsIslandDevice(context)
      val builder =
        NotificationCompat.Builder(context, AndroidAiGenerationNotifier.LIVE_UPDATE_CHANNEL_ID)
          .setSmallIcon(if (isHyperOs) R.mipmap.ic_launcher else R.mipmap.ic_launcher_monochrome)
          .setContentTitle(buildDoneTitle(context, success, kind, title))
          .setContentText(buildDoneBody(context, success, statusCode))
          .setShortCriticalText(buildDoneShortText(context, success, statusCode))
          .setCategory(
            if (success) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_ERROR,
          )
          .setPriority(NotificationCompat.PRIORITY_DEFAULT)
          .setOnlyAlertOnce(true)
          .setSilent(true)
          .setOngoing(true)
          .setRequestPromotedOngoing(true)
          .setShowWhen(true)
          .setWhen(System.currentTimeMillis())
          .setUsesChronometer(false)
          .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(context))
          .addAction(
            0,
            context.getString(R.string.notification_ai_action_dismiss),
            buildDismissCompletionPendingIntent(context),
          )

      if (!isHyperOs && success) {
        val segmentColor = 0xFF86F7FA.toInt()
        builder.setStyle(
          ProgressStyle()
            .setProgressTrackerIcon(
              IconCompat.createWithResource(context, R.mipmap.ic_launcher_monochrome),
            )
            .setProgressSegments(listOf(ProgressStyle.Segment(100).setColor(segmentColor)))
            .setProgress(100),
        )
      }

      return builder.build()
    }

    internal fun buildShadeCompletionNotification(
      context: Context,
      success: Boolean,
      statusCode: Int,
      kind: String,
      title: String?,
    ): Notification {
      val isHyperOs = HyperOsDetector.isHyperOsIslandDevice(context)
      return NotificationCompat.Builder(context, AndroidAiGenerationNotifier.COMPLETION_CHANNEL_ID)
        .setSmallIcon(if (isHyperOs) R.mipmap.ic_launcher else R.mipmap.ic_launcher_monochrome)
        .setContentTitle(buildDoneTitle(context, success, kind, title))
        .setContentText(buildDoneBody(context, success, statusCode))
        .setCategory(
          if (success) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_ERROR,
        )
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .setOngoing(false)
        .setContentIntent(AndroidAiGenerationNotifier.buildLaunchIntent(context))
        .build()
    }
  }
}
