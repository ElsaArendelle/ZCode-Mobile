package com.autosquare.zcode.mobile.service

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import android.content.Context

/**
 * 后台运行受限的识别与引导状态。
 *
 * 华为系统在未充电时会冻结或结束后台应用，而「允许后台活动」只能由用户在系统设置中打开：
 * 系统把「应用启动管理」页面限制为华为签名级权限，应用无法代为设置，也无法直接打开该页面。
 * 应用能做的是识别出受限并引导用户去设置。冻结使中继连接在后台关闭，由 WebScreen 从中继关闭事件得知；
 * 进程被结束则连同 WebView 一起消失，只能在下一次启动时从系统记录的退出原因得知。
 */
object BackgroundRun {

    private const val PREFS = "zcode_background_run"
    private const val KEY_KILL_SEEN = "system_kill_seen"
    private const val KEY_NOTICE_AT = "notice_at"
    private const val KEY_GUIDE_SHOWN = "guide_shown"

    /** 一次引导之后，再次因后台受限而提示的最短间隔。 */
    private const val NOTICE_INTERVAL_MS = 24 * 60 * 60 * 1000L

    /**
     * 是否为「主进程带着前台服务时被华为电源管理整包结束」。
     * 电源管理的强制停止记录 reason 为 USER_REQUESTED 且 description 含 `iAware`（如 `iAwareF[SystemManager]`）。
     * 同样带 `iAware` 的还有缓存进程清理和内存不足杀进程：前者退出时进程已是缓存态，后者 reason 不是 USER_REQUESTED，
     * 都不代表后台运行受限。
     */
    internal fun isPowerKill(
        processName: String,
        mainProcess: String,
        reason: Int,
        importance: Int,
        description: String?,
    ): Boolean =
        processName == mainProcess &&
            reason == ApplicationExitInfo.REASON_USER_REQUESTED &&
            importance < RunningAppProcessInfo.IMPORTANCE_SERVICE &&
            description?.contains("iAware", ignoreCase = true) == true

    /** 主进程最近一次被电源管理强制结束的时刻，没有则为 0。 */
    fun systemKilledAt(context: Context): Long {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return 0L
        val main = context.packageName
        return manager.getHistoricalProcessExitReasons(main, 0, 16)
            .filter { isPowerKill(it.processName, main, it.reason, it.importance, it.description) }
            .maxOfOrNull { it.timestamp } ?: 0L
    }

    /** 上次引导之后又有强制结束记录，且已过提示间隔。 */
    fun shouldNoticeKill(context: Context): Boolean =
        noticeAllowed(context) && systemKilledAt(context) > prefs(context).getLong(KEY_KILL_SEEN, 0L)

    /** 距上次引导是否已超过 [NOTICE_INTERVAL_MS]。 */
    fun noticeAllowed(context: Context): Boolean =
        System.currentTimeMillis() - prefs(context).getLong(KEY_NOTICE_AT, 0L) >= NOTICE_INTERVAL_MS

    /** 记录本次引导：此后只对更新的强制结束记录提示，并在 [NOTICE_INTERVAL_MS] 内不再弹卡片。 */
    fun markNoticed(context: Context) {
        prefs(context).edit()
            .putLong(KEY_NOTICE_AT, System.currentTimeMillis())
            .putLong(KEY_KILL_SEEN, systemKilledAt(context))
            .apply()
    }

    /** 华为设备首次使用时的主动引导是否已经出现过。卸载重装会清除该状态，对应系统设置也被重置。 */
    fun guideShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GUIDE_SHOWN, false)

    fun markGuideShown(context: Context) {
        prefs(context).edit().putBoolean(KEY_GUIDE_SHOWN, true).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
