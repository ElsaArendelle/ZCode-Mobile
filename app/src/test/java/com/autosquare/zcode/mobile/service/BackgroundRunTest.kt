package com.autosquare.zcode.mobile.service

import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import com.autosquare.zcode.mobile.service.BackgroundRun.isPowerKill
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 退出记录样例取自华为 JEF-AN00 的 `dumpsys activity exit-info`。 */
class BackgroundRunTest {

    private val main = "com.autosquare.zcode.mobile"

    @Test
    fun foregroundServiceStoppedByPowerManagement_isRecognized() {
        assertTrue(isPowerKill(
            main, main,
            ApplicationExitInfo.REASON_USER_REQUESTED, RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE,
            "stop com.autosquare.zcode.mobile due to from pid 1800 iAwareF[SystemManager] 479ms",
        ))
    }

    @Test
    fun cachedProcessCleaned_isIgnored() {
        // 主进程已退到缓存态，被电源管理清理。
        assertFalse(isPowerKill(
            main, main,
            ApplicationExitInfo.REASON_USER_REQUESTED, RunningAppProcessInfo.IMPORTANCE_CACHED,
            "stop cn.autosquare.wepass due to from pid 1800 iAwareF[SystemManager] -1ms",
        ))
        assertFalse(isPowerKill(
            main, main,
            ApplicationExitInfo.REASON_OTHER, RunningAppProcessInfo.IMPORTANCE_CACHED,
            "iAwareF[SmartClean] 12ms",
        ))
    }

    @Test
    fun lowMemoryKill_isIgnored() {
        assertFalse(isPowerKill(
            main, main,
            ApplicationExitInfo.REASON_SIGNALED, RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE,
            "iAwareF[LowMem](service) 3ms",
        ))
    }

    @Test
    fun stopRequestedThroughAdb_isIgnored() {
        assertFalse(isPowerKill(
            main, main,
            ApplicationExitInfo.REASON_USER_REQUESTED, RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE,
            "stop com.autosquare.zcode.mobile due to from pid 32749by app",
        ))
    }

    @Test
    fun webViewSandboxProcess_isIgnored() {
        assertFalse(isPowerKill(
            "com.huawei.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0", main,
            ApplicationExitInfo.REASON_USER_REQUESTED, RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE,
            "stop com.autosquare.zcode.mobile due to from pid 1800 iAwareF[SystemManager] 479ms",
        ))
    }
}
