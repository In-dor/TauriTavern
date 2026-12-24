package com.tauritavern.client

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import java.lang.ref.WeakReference

object TtsMediaControlBus {
  @Volatile
  private var webViewRef: WeakReference<WebView>? = null

  @Volatile
  private var webViewHandler: Handler? = null

  @Volatile
  private var systemTtsStopper: (() -> Unit)? = null

  @Volatile
  var currentCanPause: Boolean = true

  fun attachWebView(webView: WebView, mainHandler: Handler) {
    webViewRef = WeakReference(webView)
    webViewHandler = mainHandler
  }

  fun detachWebView(webView: WebView?) {
    if (webView == null || webViewRef?.get() === webView) {
      webViewRef = null
      webViewHandler = null
    }
  }

  fun registerSystemTtsStopper(stopper: (() -> Unit)?) {
    systemTtsStopper = stopper
  }

  fun dispatchControl(action: String) {
    if (action != "play" && action != "pause" && action != "stop") {
      return
    }

    if (action == "stop" || (action == "pause" && !currentCanPause)) {
      runCatching { systemTtsStopper?.invoke() }
    }

    val handler = webViewHandler ?: Handler(Looper.getMainLooper())
    handler.post {
      val webView = webViewRef?.get() ?: return@post
      runCatching {
        webView.evaluateJavascript(
          "window.__TAURITAVERN_TTS_MEDIA_CONTROL__?.('$action')",
          null,
        )
      }
    }
  }
}
