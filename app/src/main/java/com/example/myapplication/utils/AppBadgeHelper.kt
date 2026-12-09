package com.example.myapplication.utils

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.example.myapplication.SplashActivity

/**
 * Syncs the unread messages count to the launcher app icon badge across Android OEM launchers
 * (Xiaomi/MIUI/HyperOS, Samsung One UI, Huawei EMUI, OPPO/Realme ColorOS, Vivo, Sony, HTC, Asus, Apex/Nova).
 */
object AppBadgeHelper {

    @Volatile
    var lastKnownCount: Int = 0
        private set

    fun updateBadge(context: Context, count: Int, notification: Notification? = null) {
        val safeCount = count.coerceAtLeast(0)
        lastKnownCount = safeCount
        val appContext = context.applicationContext
        val launcherClass = getLauncherClassName(appContext)

        // 1. Xiaomi / MIUI / HyperOS reflection on Notification.extraNotification.setMessageCount(count)
        if (notification != null) {
            applyXiaomiNotificationBadge(notification, safeCount)
        }

        // 2. Samsung / LG / standard badge_count_update broadcast
        runCatching {
            val intent = Intent("android.intent.action.BADGE_COUNT_UPDATE").apply {
                putExtra("badge_count", safeCount)
                putExtra("badge_count_package_name", appContext.packageName)
                putExtra("badge_count_class_name", launcherClass)
            }
            appContext.sendBroadcast(intent)
        }

        // 3. Huawei / Honor EMUI
        if (Build.MANUFACTURER.equals("Huawei", ignoreCase = true) ||
            Build.MANUFACTURER.equals("HONOR", ignoreCase = true)
        ) {
            runCatching {
                val bundle = Bundle().apply {
                    putString("package", appContext.packageName)
                    putString("class", launcherClass)
                    putInt("badgenumber", safeCount)
                }
                appContext.contentResolver.call(
                    Uri.parse("content://com.huawei.android.launcher.settings/badge/"),
                    "change_badge",
                    null,
                    bundle
                )
            }
        }

        // 4. OPPO / Realme / OnePlus (ColorOS)
        if (Build.MANUFACTURER.equals("OPPO", ignoreCase = true) ||
            Build.MANUFACTURER.equals("Realme", ignoreCase = true) ||
            Build.MANUFACTURER.equals("OnePlus", ignoreCase = true)
        ) {
            runCatching {
                val bundle = Bundle().apply {
                    putInt("app_badge_count", safeCount)
                }
                appContext.contentResolver.call(
                    Uri.parse("content://com.android.badge/badge"),
                    "setAppBadgeCount",
                    null,
                    bundle
                )
            }
            runCatching {
                val intent = Intent("com.oppo.unsettledevent").apply {
                    putExtra("pakeageName", appContext.packageName)
                    putExtra("number", safeCount)
                    putExtra("upgradeNumber", safeCount)
                }
                appContext.sendBroadcast(intent)
            }
        }

        // 5. Vivo
        if (Build.MANUFACTURER.equals("vivo", ignoreCase = true)) {
            runCatching {
                val intent = Intent("launcher.action.CHANGE_APPLICATION_NOTIFICATION_NUM").apply {
                    putExtra("packageName", appContext.packageName)
                    putExtra("className", launcherClass)
                    putExtra("notificationNum", safeCount)
                    addFlags(0x01000000) // FLAG_RECEIVER_INCLUDE_BACKGROUND
                }
                appContext.sendBroadcast(intent)
            }
        }

        // 6. Sony Xperia
        if (Build.MANUFACTURER.equals("Sony", ignoreCase = true)) {
            runCatching {
                val intent = Intent("com.sonyericsson.home.action.UPDATE_BADGE").apply {
                    putExtra("com.sonyericsson.home.intent.extra.badge.ACTIVITY_NAME", launcherClass)
                    putExtra("com.sonyericsson.home.intent.extra.badge.SHOW_MESSAGE", safeCount > 0)
                    putExtra("com.sonyericsson.home.intent.extra.badge.MESSAGE", safeCount.toString())
                    putExtra("com.sonyericsson.home.intent.extra.badge.PACKAGE_NAME", appContext.packageName)
                }
                appContext.sendBroadcast(intent)
            }
        }

        // 7. HTC / Asus / Apex / Nova
        runCatching {
            val componentName = ComponentName(appContext.packageName, launcherClass)
            val htcIntent = Intent("com.htc.launcher.action.SET_NOTIFICATION").apply {
                putExtra("com.htc.launcher.extra.COMPONENT", componentName.flattenToShortString())
                putExtra("com.htc.launcher.extra.COUNT", safeCount)
            }
            appContext.sendBroadcast(htcIntent)
        }

        // 8. Infinix (XOS Launcher), Tecno (HiOS), Itel, and MediaTek launchers (TranssionHomeBadger)
        runCatching {
            val componentName = ComponentName(appContext.packageName, launcherClass)
            val mtkIntent = Intent("com.mediatek.action.UNREAD_CHANGED").apply {
                putExtra("com.mediatek.intent.extra.UNREAD_COMPONENT", componentName)
                putExtra("com.mediatek.intent.extra.UNREAD_NUMBER", safeCount)
                addFlags(0x01000000) // FLAG_RECEIVER_INCLUDE_BACKGROUND
            }
            appContext.sendBroadcast(mtkIntent)
        }
        for (transsionPkg in listOf(
            "com.transsion.XOSLauncher",
            "com.transsion.hilauncher",
            "com.transsion.itel.launcher"
        )) {
            runCatching {
                val componentName = ComponentName(appContext.packageName, launcherClass)
                val explicitIntent = Intent("com.mediatek.action.UNREAD_CHANGED").apply {
                    setPackage(transsionPkg)
                    putExtra("com.mediatek.intent.extra.UNREAD_COMPONENT", componentName)
                    putExtra("com.mediatek.intent.extra.UNREAD_NUMBER", safeCount)
                    addFlags(0x01000000)
                }
                appContext.sendBroadcast(explicitIntent)
            }
        }
        for (uriStr in listOf(
            "content://com.transsion.XOSLauncher.provider/badge/",
            "content://com.transsion.hilauncher.provider/badge/"
        )) {
            runCatching {
                val bundle = Bundle().apply {
                    putString("package", appContext.packageName)
                    putString("class", launcherClass)
                    putInt("badgenumber", safeCount)
                }
                appContext.contentResolver.call(Uri.parse(uriStr), "change_badge", null, bundle)
            }
        }
    }

    fun applyXiaomiNotificationBadge(notification: Notification, count: Int) {
        runCatching {
            val field = notification.javaClass.getDeclaredField("extraNotification")
            val extraNotification = field.get(notification) ?: return
            val method = extraNotification.javaClass.getDeclaredMethod(
                "setMessageCount",
                Int::class.javaPrimitiveType
            )
            method.invoke(extraNotification, count.coerceAtLeast(0))
        }
    }

    private fun getLauncherClassName(context: Context): String {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        return launchIntent?.component?.className ?: SplashActivity::class.java.name
    }
}
