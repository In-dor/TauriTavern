package com.tauritavern.client

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings

object HyperOsDetector {
  private val isXiaomiBrand: Boolean by lazy {
    val manufacturer = Build.MANUFACTURER.orEmpty()
    val brand = Build.BRAND.orEmpty()
    manufacturer.equals("Xiaomi", ignoreCase = true) ||
      brand.equals("Xiaomi", ignoreCase = true) ||
      brand.equals("Redmi", ignoreCase = true) ||
      brand.equals("POCO", ignoreCase = true)
  }

  val osVersionName: String by lazy { readProp("ro.mi.os.version.name") }

  val miuiVersionName: String by lazy { readProp("ro.miui.ui.version.name") }

  private val propHasIsland: Boolean by lazy {
    val value = readProp("persist.sys.feature.island")
    value == "1" || value.equals("true", ignoreCase = true)
  }

  fun isXiaomi(): Boolean =
    isXiaomiBrand || osVersionName.isNotEmpty() || miuiVersionName.isNotEmpty()

  /**
   * Xiaomi focus notification protocol version from public Settings.System:
   * 0 = unsupported, 1 = HyperOS 1, 2 = HyperOS 2, 3 = HyperOS 3/4 Super Island.
   */
  fun focusProtocol(context: Context): Int =
    runCatching {
      Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
    }.getOrDefault(0)

  /**
   * True when Xiaomi HyperOS 3/4 Super Island quirks apply (skip ProgressStyle & subText,
   * pack dynamic status into shortCriticalText, hold completion in-place on ID 42000).
   */
  fun isHyperOsIslandDevice(context: Context): Boolean {
    if (!isXiaomi()) {
      return false
    }
    if (propHasIsland || focusProtocol(context) >= 3) {
      return true
    }
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA
  }

  @SuppressLint("PrivateApi")
  private fun readProp(key: String): String =
    runCatching {
      val cls = Class.forName("android.os.SystemProperties")
      cls.getMethod("get", String::class.java, String::class.java)
        .invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")
}
