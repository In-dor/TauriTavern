package com.tauritavern.client

import android.content.Context
import android.os.Handler
import android.webkit.JavascriptInterface

class AndroidAiGenerationJsBridge(
  private val mainHandler: Handler,
  private val notifier: AndroidAiGenerationNotifier,
  private val context: Context,
) {
  @JavascriptInterface
  fun onGenerationProgress(outputTokens: Long) {
    mainHandler.post { notifier.onGenerationProgress(outputTokens) }
  }

  @JavascriptInterface
  fun supportsLiveUpdates(): Boolean {
    return HyperOsSettingsIntents.supportsLiveUpdates()
  }

  @JavascriptInterface
  fun supportsNativeCompletion(): Boolean {
    return true
  }

  @JavascriptInterface
  fun setGenerationMetadata(title: String?, model: String?) {
    mainHandler.post { notifier.setGenerationMetadata(title, model) }
  }

  @JavascriptInterface
  fun getIslandStatusJson(): String {
    return HyperOsSettingsIntents.buildIslandStatusJson(context)
  }

  @JavascriptInterface
  fun openPromotedNotificationSettings(): Boolean {
    return HyperOsSettingsIntents.openPromotedNotificationSettings(context)
  }

  @JavascriptInterface
  fun openXiaomiAutoStartSettings(): Boolean {
    return HyperOsSettingsIntents.openXiaomiAutoStart(context)
  }

  @JavascriptInterface
  fun openXiaomiBatterySettings(): Boolean {
    return HyperOsSettingsIntents.openXiaomiBatterySettings(context)
  }

  companion object {
    const val INTERFACE_NAME = "TauriTavernAndroidAiBridge"
  }
}
