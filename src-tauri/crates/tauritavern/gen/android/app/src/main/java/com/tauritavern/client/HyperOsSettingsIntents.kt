package com.tauritavern.client

import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject

object HyperOsSettingsIntents {
  fun supportsLiveUpdates(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA

  fun canPostPromoted(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
      return false
    }
    val notificationManager =
      context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        ?: return false
    return runCatching { notificationManager.canPostPromotedNotifications() }.getOrDefault(false)
  }

  fun areNotificationsEnabled(context: Context): Boolean {
    val notificationManager =
      context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        ?: return false
    return runCatching { notificationManager.areNotificationsEnabled() }.getOrDefault(false)
  }

  fun buildIslandStatusJson(context: Context): String {
    val versionName =
      HyperOsDetector.osVersionName.ifEmpty { HyperOsDetector.miuiVersionName }
    return JSONObject()
      .put("isAndroid", true)
      .put("sdkInt", Build.VERSION.SDK_INT)
      .put("isXiaomi", HyperOsDetector.isXiaomi())
      .put("isHyperOsIsland", HyperOsDetector.isHyperOsIslandDevice(context))
      .put("osVersionName", versionName)
      .put("focusProtocol", HyperOsDetector.focusProtocol(context))
      .put("supportsLiveUpdates", supportsLiveUpdates())
      .put("canPostPromotedNotifications", canPostPromoted(context))
      .put("notificationsEnabled", areNotificationsEnabled(context))
      .toString()
  }

  fun openPromotedNotificationSettings(context: Context): Boolean {
    val candidates = buildList {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
        add(
          Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
          },
        )
      }
      add(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
          putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        },
      )
      add(appDetailsIntent(context))
    }
    return launchFirst(context, candidates)
  }

  fun openXiaomiAutoStart(context: Context): Boolean =
    launchFirst(
      context,
      listOf(
        Intent().setComponent(
          ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity",
          ),
        ),
        appDetailsIntent(context),
      ),
    )

  fun openXiaomiBatterySettings(context: Context): Boolean {
    val candidates = buildList {
      if (HyperOsDetector.isXiaomi()) {
        val label =
          runCatching {
            context.applicationInfo.loadLabel(context.packageManager).toString()
          }.getOrDefault(context.packageName)
        add(
          Intent()
            .setComponent(
              ComponentName(
                "com.miui.powerkeeper",
                "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
              ),
            )
            .apply {
              putExtra("package_name", context.packageName)
              putExtra("package_label", label)
            },
        )
      }
      add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
      add(appDetailsIntent(context))
    }
    return launchFirst(context, candidates)
  }

  private fun appDetailsIntent(context: Context): Intent =
    Intent(
      Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
      Uri.fromParts("package", context.packageName, null),
    )

  private fun launchFirst(context: Context, intents: List<Intent>): Boolean {
    for (intent in intents) {
      try {
        if (context !is Activity) {
          intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
      } catch (_: Throwable) {
        // Try next fallback intent.
      }
    }
    return false
  }
}
