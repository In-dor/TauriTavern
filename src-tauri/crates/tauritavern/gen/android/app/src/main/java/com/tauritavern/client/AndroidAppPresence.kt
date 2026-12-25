package com.tauritavern.client

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager

object AndroidAppPresence {
  @Volatile
  private var activityResumed: Boolean = false

  @Volatile
  private var windowFocused: Boolean = false

  fun setActivityResumed(value: Boolean): Boolean {
    val wasForegroundInteractive = isForegroundInteractive()
    activityResumed = value
    if (!value) {
      windowFocused = false
    }
    return !wasForegroundInteractive && isForegroundInteractive()
  }

  fun setWindowFocused(value: Boolean): Boolean {
    val wasForegroundInteractive = isForegroundInteractive()
    windowFocused = value
    return !wasForegroundInteractive && isForegroundInteractive()
  }

  fun isForegroundInteractive(): Boolean = activityResumed && windowFocused

  fun isForegroundInteractive(context: Context): Boolean {
    if (!isForegroundInteractive()) {
      return false
    }
    val isScreenInteractive =
      runCatching {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        powerManager?.isInteractive ?: true
      }.getOrDefault(true)
    if (!isScreenInteractive) {
      return false
    }
    val isKeyguardLocked =
      runCatching {
        val keyguardManager =
          context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        keyguardManager?.isKeyguardLocked ?: false
      }.getOrDefault(false)
    return !isKeyguardLocked
  }
}
