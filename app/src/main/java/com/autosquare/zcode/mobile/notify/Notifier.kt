package com.autosquare.zcode.mobile.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.autosquare.zcode.mobile.MainActivity
import com.autosquare.zcode.mobile.R
import com.autosquare.zcode.mobile.data.BindingStore
import java.util.UUID

data class TaskAlert(val token: String, val taskId: String, val title: String, val body: String, val sameBinding: Boolean)

/**
 * 通知中枢。三个 channel：
 * - keepalive：前台服务常驻通知，IMPORTANCE_MIN 静默（模式平移自 01-GeoBuild-Mobile/AssistService.kt）
 * - alerts：任务提醒，IMPORTANCE_HIGH，弹出横幅，带 ZCode 桌面端的 task-notification-pop 提示音和震动
 * - alerts_silent：关闭「提醒声音」后的任务通知，弹出横幅，无声无震动
 *
 * 提醒通道的 ID 带版本号：通道创建后应用只能调低它的重要性，删掉重建会恢复原设置，
 * 要改变默认行为只能换新 ID，再删除旧通道。
 *
 * 华为（EMUI 10 及以上）是例外：未取得消息自分类权益的应用，本机通知被系统按 DEFAULT 处理，
 * 类别的重要性显示为“高”也不弹横幅，要由用户在 应用信息 → 通知管理 → 提醒方式 里勾选「横幅通知」。
 * 这个开关应用读不到，由界面层按机型引导，见 WebScreen 的 Guide.NoBanner。
 */
object Notifier {

    /** v2：IMPORTANCE_MIN —— 不显示状态栏图标，仅在通知栏底部折叠（前台服务必需的最小存在感）。 */
    const val CHANNEL_KEEPALIVE = "keepalive_v2"

    /** v2：IMPORTANCE_HIGH，任务提醒默认弹出横幅。v1 是 IMPORTANCE_DEFAULT，只响铃不弹横幅。 */
    const val CHANNEL_ALERTS = "alerts_v2"
    const val CHANNEL_ALERTS_SILENT = "alerts_silent_v2"
    private const val CHANNEL_ALERTS_V1 = "alerts"
    private const val CHANNEL_ALERTS_SILENT_V1 = "alerts_silent"

    const val KEEPALIVE_NOTIFICATION_ID = 7
    const val ACTION_RESCAN = "com.autosquare.zcode.mobile.RESCAN"
    const val ACTION_TASK = "com.autosquare.zcode.mobile.OPEN_TASK"

    private const val DEDUPE_WINDOW_MS = 10_000L
    private val recentKeys = LinkedHashMap<String, Long>()

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val keepalive = NotificationChannel(
            CHANNEL_KEEPALIVE,
            context.getString(R.string.notif_channel_keepalive),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
        }

        val alerts = NotificationChannel(
            CHANNEL_ALERTS,
            context.getString(R.string.notif_channel_alerts),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_channel_alerts_desc)
            setSound(popSoundUri(context), notificationAudioAttributes())
            enableVibration(true)
        }

        // 与带铃声的通道区分开：两个通道在系统设置里各占一行，同名时用户分不清该改哪一个
        val alertsSilent = NotificationChannel(
            CHANNEL_ALERTS_SILENT,
            context.getString(R.string.notif_channel_alerts_silent),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_channel_alerts_desc)
            setSound(null, null)
            enableVibration(false)
        }

        nm.createNotificationChannels(listOf(keepalive, alerts, alertsSilent))
        // 清理旧的高打扰 channel 和不弹横幅的 v1 提醒 channel
        runCatching { nm.deleteNotificationChannel("keepalive") }
        runCatching { nm.deleteNotificationChannel(CHANNEL_ALERTS_V1) }
        runCatching { nm.deleteNotificationChannel(CHANNEL_ALERTS_SILENT_V1) }
    }

    /** 当前承载任务提醒的通道，由「提醒声音」开关决定。 */
    fun alertChannel(context: Context): String =
        if (BindingStore.soundEnabled(context)) CHANNEL_ALERTS else CHANNEL_ALERTS_SILENT

    /**
     * 任务提醒通道的重要性是否不低于 HIGH：不低于时系统才会在屏幕顶部弹出横幅。
     * 新建的通道默认满足；用户在系统设置里调低后会低于该级别。应用无法把已有的通道调回 HIGH，
     * 只能在检测到时引导用户去打开。
     *
     * 这只反映通道存储的重要性，不代表实际效果：华为上读数为 HIGH 时通知仍可能不弹横幅，
     * 系统实际采用的重要性应用读不到，见类说明。
     */
    fun canShowBanner(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return true
        val channel = nm.getNotificationChannel(alertChannel(context)) ?: return true
        return channel.importance >= NotificationManager.IMPORTANCE_HIGH
    }

    /** 提取自 ZCode 桌面端安装包的 task-notification-pop-qiQ1Ge3C.mp3。 */
    private fun popSoundUri(context: Context): Uri =
        Uri.parse("android.resource://${context.packageName}/${R.raw.task_notification_pop}")

    private fun notificationAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

    /**
     * 发任务提醒。silent=true 时使用静默通道。
     * 按 dedupeKey 在 [DEDUPE_WINDOW_MS] 内去重。
     */
    fun alert(context: Context, title: String, body: String, dedupeKey: String, silent: Boolean, taskId: String) {
        if (title.isBlank() && body.isBlank()) return
        val now = System.currentTimeMillis()
        synchronized(recentKeys) {
            recentKeys.entries.removeAll { now - it.value > DEDUPE_WINDOW_MS }
            if (recentKeys.containsKey(dedupeKey)) return
            recentKeys[dedupeKey] = now
            if (recentKeys.size > 300) {
                val drop = recentKeys.size - 200
                val iter = recentKeys.entries.iterator()
                repeat(drop) { _ ->
                    iter.next()
                    iter.remove()
                }
            }
        }
        if (!canNotify(context)) return

        val channel = if (silent) CHANNEL_ALERTS_SILENT else CHANNEL_ALERTS
        val token = UUID.randomUUID().toString()
        val open = Intent(context, MainActivity::class.java).apply {
            action = ACTION_TASK
            identifier = token
            putExtra("taskId", taskId)
            putExtra("title", title)
            putExtra("body", body)
            putExtra("binding", BindingStore.boundUrl(context)?.hashCode() ?: 0)
        }
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title.ifBlank { context.getString(R.string.app_name) })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body.ifBlank { title }))
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(token, 0, notification)
        } catch (_: SecurityException) {
            // 通知权限可能在构建通知期间被撤回。
        }
    }

    fun taskFrom(context: Context, intent: Intent): TaskAlert? {
        if (intent.action != ACTION_TASK || intent.identifier == null) return null
        val sameBinding = intent.getIntExtra("binding", 0) == BindingStore.boundUrl(context)?.hashCode()
        return TaskAlert(intent.identifier!!, if (sameBinding) intent.getStringExtra("taskId").orEmpty() else "",
            intent.getStringExtra("title").orEmpty(), intent.getStringExtra("body").orEmpty(), sameBinding)
    }

    /** 前台服务常驻通知（静默 + ongoing），带「重新扫码」动作。 */
    fun keepaliveNotification(context: Context): Notification {
        val open = mainActivityIntent(context, null)
        val rescan = mainActivityIntent(context, Intent().setAction(ACTION_RESCAN))
        return NotificationCompat.Builder(context, CHANNEL_KEEPALIVE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notif_keepalive_title))
            .setContentText(context.getString(R.string.notif_keepalive_text))
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.notif_action_rescan), rescan)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun mainActivityIntent(context: Context, extra: Intent?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            extra?.let { putExtra(EXTRA_RESCAN, true) }
        }
        return PendingIntent.getActivity(
            context,
            if (extra == null) 0 else 1,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    const val EXTRA_RESCAN = "extra_rescan"

    fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * 应用当前能否发出通知：Android 13 起要求运行时权限；任何版本上，用户都可以在系统设置里整体关闭
     * 本应用的通知。两种情况应用都无法代为打开，只能由界面层引导，见 WebScreen 的 Guide.NotificationsOff。
     */
    fun canNotify(context: Context): Boolean {
        if (!hasNotificationPermission(context)) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return true
        return nm.areNotificationsEnabled()
    }
}

/** 供 ServiceCompat.startForeground 使用（API 34 要求显式传 type）。 */
internal fun startForegroundCompat(service: android.app.Service, id: Int, notification: Notification) {
    ServiceCompat.startForeground(
        service,
        id,
        notification,
        if (Build.VERSION.SDK_INT >= 34) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        },
    )
}
