package com.autosquare.zcode.mobile

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.autosquare.zcode.mobile.data.BindingStore
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 自绘覆盖层的关闭方式（长按菜单、设置面板不是 Dialog）：返回键只关闭覆盖层，不退出界面；
 * 点击面板内的文字不关闭。用无障碍节点定位，触摸和返回键走真实输入。
 *
 * 不使用 Espresso 和 Compose 测试规则：项目固定的 Espresso 3.6.1 在 Android 17 上初始化输入注入器时
 * 找不到 InputManager.getInstance，界面测试会在规则阶段报错。
 */
@RunWith(AndroidJUnit4::class)
class OverlayDismissTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun backClosesOverlaysAndKeepsActivity() {
        val context = instrumentation.targetContext
        val settings = context.getString(R.string.menu_settings)
        val sound = context.getString(R.string.settings_sound)
        val previousUrl = BindingStore.boundUrl(context)
        val previousKeepalive = BindingStore.keepaliveEnabled(context)
        // 界面会请求通知权限；未授予时系统对话框先接住返回键
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName, Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        // 后台提醒开启时，界面退到前台之外会启动保活服务，测试不留下常驻服务
        BindingStore.setKeepalive(context, false)
        BindingStore.save(context, "https://zcode.z.ai/remote/v4?sid=overlay-test")
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                tap(waitNode(description = settings))
                // 点开关旁的标签：关闭手势在遮罩上，不应由卡片内的文字触发
                tap(waitNode(text = sound))
                waitNode(text = sound)

                pressBack()
                waitGone(text = sound)
                waitNode(description = settings)

                longPress(windowCenter()) { waitNode(text = settings) }

                pressBack()
                waitGone(text = settings)
                waitNode(description = settings)
            }
        } finally {
            BindingStore.setKeepalive(context, previousKeepalive)
            if (previousUrl == null) BindingStore.clear(context) else BindingStore.save(context, previousUrl)
            // BindingStore 的写入异步落盘；测试结束后进程随即结束，异步写入会丢失，把用户的绑定留在测试值上
            assertTrue(
                "设置写盘失败",
                context.getSharedPreferences("zcode_binding", Context.MODE_PRIVATE).edit().commit(),
            )
        }
    }

    private fun findNode(text: String? = null, description: String? = null): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (!queue.isEmpty()) {
            val node = queue.removeFirst()
            val hit = (text != null && node.text?.toString() == text) ||
                (description != null && node.contentDescription?.toString() == description)
            if (hit) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return null
    }

    private fun waitNode(timeoutMs: Long = 10_000, text: String? = null, description: String? = null): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            findNode(text, description)?.let { return it }
            SystemClock.sleep(100)
        }
        throw AssertionError("等待界面元素超时：text=$text description=$description")
    }

    private fun waitGone(timeoutMs: Long = 10_000, text: String? = null) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (findNode(text = text) == null) return
            SystemClock.sleep(100)
        }
        throw AssertionError("界面元素没有消失：text=$text")
    }

    private fun tap(node: AccessibilityNodeInfo) = tap(center(node))

    private fun tap(point: Pair<Int, Int>) {
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, point.first.toFloat(), point.second.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            instrumentation.sendPointerSync(event)
            event.recycle()
        }
    }

    /** 按住不放，执行 [held]（通常是等菜单出现）后再抬起。WebView 的长按由 View 按真实时间计时。 */
    private fun longPress(point: Pair<Int, Int>, held: () -> Unit) {
        val downAt = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downAt, downAt, MotionEvent.ACTION_DOWN, point.first.toFloat(), point.second.toFloat(), 0)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        instrumentation.sendPointerSync(down)
        try {
            held()
        } finally {
            val up = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, point.first.toFloat(), point.second.toFloat(), 0)
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            instrumentation.sendPointerSync(up)
            up.recycle()
        }
        down.recycle()
    }

    private fun pressBack() = instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun center(node: AccessibilityNodeInfo): Pair<Int, Int> {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        assertTrue("控件不可见", !bounds.isEmpty)
        return Pair(bounds.centerX(), bounds.centerY())
    }

    /** 应用窗口的中心，位于页面区域内（工具栏在顶部）。 */
    private fun windowCenter(): Pair<Int, Int> {
        // 工具栏出现后窗口才稳定
        waitNode(description = instrumentation.targetContext.getString(R.string.menu_settings))
        val root = instrumentation.uiAutomation.rootInActiveWindow
        assertTrue("读不到应用窗口", root != null)
        return center(root)
    }
}
