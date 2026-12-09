package com.autosquare.zcode.mobile.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.RenderProcessGoneDetail
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.viewinterop.AndroidView
import com.autosquare.zcode.mobile.R
import com.autosquare.zcode.mobile.data.BindingStore
import com.autosquare.zcode.mobile.notify.Notifier
import com.autosquare.zcode.mobile.notify.TaskAlert
import com.autosquare.zcode.mobile.service.BackgroundRun
import com.autosquare.zcode.mobile.service.ConnectionService
import com.autosquare.zcode.mobile.web.AuthAssets
import com.autosquare.zcode.mobile.web.NativeBridge
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume

private const val TAG = "ZCodeWeb"

// 进程被系统冻结后刚解冻时，中继连接的关闭事件可能略晚于 onResume 送达。
private const val RESUME_GRACE_MS = 10_000L

/**
 * 工作区屏：系统 WebView（Chrome 内核）加载移动页。
 * - 无外壳：无地址栏/无标签页；window.open 由独立授权窗口承载（OAuth 全程 App 内完成）
 * - 白名单：仅放行 ZCode/OAuth 相关域的导航，zcode:// 深链拦截
 * - 通知：inject.js 观察页面通知载体 → NativeBridge → Notifier
 * - 后台断连：中继连接在退后台期间关闭时，回到前台提示一次
 * - 引导卡片：华为首次使用时主动引导后台设置；检测到后台运行受限（中继在后台关闭、进程被系统强制结束）、
 *   通知不能发送或任务提醒不能弹横幅时，弹出可操作的卡片，见 [GuideCard]
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(url: String, alert: TaskAlert?, onAlertHandled: (TaskAlert) -> Unit, onNeedRescan: () -> Unit) {
    val context = LocalContext.current
    val injectJs = remember {
        try {
            context.assets.open("inject.js").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            ""
        }
    }

    var webView by remember { mutableStateOf<WebView?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var mainFrameError by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var kicked by remember { mutableStateOf(false) }


    // 菜单唤出：长按屏幕任意处（无悬浮按钮，不与页面 UI 重叠）
    var menuOpen by remember { mutableStateOf(false) }

    // 首帧加载态：页面 onPageFinished 前显示 logo + 转圈，替代白屏
    var pageLoaded by remember { mutableStateOf(false) }
    var alertDetail by remember { mutableStateOf<TaskAlert?>(null) }
    LaunchedEffect(alert, webView, pageLoaded) {
        val target = alert ?: return@LaunchedEffect
        val view = webView ?: return@LaunchedEffect
        if (!pageLoaded) return@LaunchedEffect
        alertDetail = null
        val args = listOf(target.token, target.taskId, target.body).joinToString(",") { JSONObject.quote(it) }
        for (attempt in 0 until 90) {
            if (!target.sameBinding) break
            val page = Uri.parse(view.url.orEmpty())
            if (page.scheme == "https" && page.host == Uri.parse(url).host &&
                page.path?.startsWith("/remote/v4") == true) {
                val result = suspendCancellableCoroutine<String> { continuation ->
                    view.evaluateJavascript("window.__zcOpenAlert && window.__zcOpenAlert($args)") {
                        if (continuation.isActive) continuation.resume(it.orEmpty())
                    }
                }
                if (result == "\"opened\"") {
                    onAlertHandled(target)
                    return@LaunchedEffect
                }
                if (result == "\"detail\"" && (attempt >= 10 || !target.body.startsWith("任务："))) break
            }
            delay(500)
        }
        alertDetail = target
        onAlertHandled(target)
    }

    alertDetail?.let { message ->
        AlertDialog(onDismissRequest = { alertDetail = null }, title = { Text(message.title) },
            text = { Text(message.body.ifBlank { "这条提醒没有提供可打开的任务。" }) },
            confirmButton = { TextButton(onClick = { alertDetail = null }) { Text("关闭") } })
    }

    // 中继在后台关闭只记一次，回到前台再提示；每次进程生命周期最多提示一次。
    var inForeground by remember { mutableStateOf(true) }
    var resumedAt by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var relayClosedInBackground by remember { mutableStateOf(false) }
    var disconnectHintShown by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf<Guide?>(null) }
    // 任务提醒通道的重要性被用户调低后，应用无法把它调回 HIGH，只能引导用户去打开。
    // 华为另有应用级的「横幅通知」开关：默认关闭，应用既改不了也读不到，只能按机型引导。
    var channelLowered by remember { mutableStateOf(!Notifier.canShowBanner(context)) }
    // 当前这张横幅卡片是否因通道被调低而出现；只有这种情况在用户调回后自动消失。
    var bannerGuideFromChannel by remember { mutableStateOf(false) }
    // 通知被整体关闭：Android 13 起是运行时权限未授予，也可能是用户在系统设置里关闭了本应用的通知。
    // 应用无法代为打开，只能引导。
    var notificationsOff by remember { mutableStateOf(!Notifier.canNotify(context)) }
    // 本次进程里系统的权限对话框是否已有结果；对话框还没回答时不提示。
    var permissionResolved by remember { mutableStateOf(Notifier.hasNotificationPermission(context)) }
    fun showDisconnectHint() {
        relayClosedInBackground = false
        if (guide != null) return
        Log.i(TAG, "relay closed in background; show reconnect hint")
        // 华为上这通常是系统限制后台运行，改为可操作的引导卡片；卡片关闭后 24 小时内只提示文字。
        if (isHuawei() && BackgroundRun.noticeAllowed(context)) {
            BackgroundRun.markNoticed(context)
            guide = Guide.Interrupted
        } else if (!disconnectHintShown) {
            disconnectHintShown = true
            Toast.makeText(context, R.string.hint_background_disconnect, Toast.LENGTH_LONG).show()
        }
    }
    fun noteRelayClosed() {
        val inBackground = !inForeground || SystemClock.elapsedRealtime() - resumedAt < RESUME_GRACE_MS
        // 未开启后台提醒时页面按自身逻辑在后台断开；被踢已有专门引导。两种情况都不提示。
        if (inBackground && !kicked && BindingStore.keepaliveEnabled(context)) {
            relayClosedInBackground = true
            if (inForeground) showDisconnectHint()
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    inForeground = true
                    resumedAt = SystemClock.elapsedRealtime()
                    // 用户可能刚从系统通知设置返回。
                    channelLowered = !Notifier.canShowBanner(context)
                    notificationsOff = !Notifier.canNotify(context)
                    if (relayClosedInBackground) showDisconnectHint()
                }
                Lifecycle.Event.ON_PAUSE -> inForeground = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 引导卡片。华为首次使用时主动引导后台设置，此后只在后台运行受限时提示：进程被系统强制结束会连同
    // WebView 一起消失，只能在下次启动时从退出记录得知。通知未开启、任务提醒不能弹横幅时引导去打开，各只引导一次。
    LaunchedEffect(pageLoaded, channelLowered, notificationsOff, permissionResolved) {
        if (!pageLoaded) return@LaunchedEffect
        if (guide == Guide.NoBanner && bannerGuideFromChannel && !channelLowered) {
            guide = null
            return@LaunchedEffect
        }
        // 用户刚从系统通知设置里打开通知
        if (guide == Guide.NotificationsOff && !notificationsOff) {
            guide = null
            return@LaunchedEffect
        }
        if (guide != null || !BindingStore.keepaliveEnabled(context)) return@LaunchedEffect
        if (!permissionResolved) return@LaunchedEffect
        val next = pickGuide(
            killedBySystem = BackgroundRun.shouldNoticeKill(context),
            huawei = isHuawei(),
            huaweiGuideShown = BackgroundRun.guideShown(context),
            canNotify = !notificationsOff,
            notifyGuideShown = BindingStore.notifyGuideShown(context),
            bannerGuideShown = BindingStore.bannerGuideShown(context),
            channelLowered = channelLowered,
        ) ?: return@LaunchedEffect
        guide = next
        bannerGuideFromChannel = next == Guide.NoBanner && channelLowered
        Log.i(TAG, "show guide: $next")
        // 后台受限的卡片才计入 24 小时冷却；通知未开启和横幅与后台运行无关。
        if (next != Guide.NoBanner && next != Guide.NotificationsOff) BackgroundRun.markNoticed(context)
        if (isHuawei()) BackgroundRun.markGuideShown(context)
        when (next) {
            Guide.NoBanner -> BindingStore.markBannerGuideShown(context)
            Guide.NotificationsOff -> BindingStore.markNotifyGuideShown(context)
            else -> Unit
        }
    }

    // 授权窗口始终独立承载，主页面保留发起授权时的轮询与状态。
    fun openAuthDialog(): WebView {
        val dialog = android.app.Dialog(context, android.R.style.Theme_Material_Light_NoActionBar)
        val dp = context.resources.displayMetrics.density
        val pad = (14 * dp).toInt()
        val status = android.widget.TextView(context).apply {
            visibility = android.view.View.GONE
            setTextColor(android.graphics.Color.DKGRAY)
            setPadding(pad, pad, pad, pad)
        }
        val retry = android.widget.Button(context).apply {
            text = "重新加载"
            visibility = android.view.View.GONE
        }
        val progress = android.widget.ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            contentDescription = "正在加载授权页面"
        }
        var failed = false
        val aw = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            setBackgroundColor(android.graphics.Color.WHITE)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        }
        fun showError(message: String) {
            failed = true
            progress.visibility = android.view.View.GONE
            status.text = message
            status.visibility = android.view.View.VISIBLE
            retry.visibility = android.view.View.VISIBLE
        }
        aw.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest) =
                AuthAssets.load(context, request)

            override fun onPageCommitVisible(v: WebView, url: String) {
                if (!failed) progress.visibility = android.view.View.GONE
            }

            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val allowed = u.scheme == "https" && BindingStore.isAllowedHost(u.host ?: "")
                if (!allowed && request.isForMainFrame) showError("无法打开此授权链接，请关闭窗口后重新登录。")
                return !allowed
            }

            override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                failed = false
                progress.visibility = android.view.View.VISIBLE
                status.visibility = android.view.View.GONE
                retry.visibility = android.view.View.GONE
                // 日志不记录授权码、state 或其它查询参数。
                val uri = Uri.parse(url)
                Log.d(TAG, "auth page: ${uri.host}${uri.path}")
            }

            override fun onPageFinished(v: WebView, url: String) {
                progress.visibility = android.view.View.GONE
                if (failed) return
                status.visibility = android.view.View.GONE
                retry.visibility = android.view.View.GONE
                CookieManager.getInstance().flush()
                if (isOAuthCallbackUrl(Uri.parse(url))) {
                    // 回调由服务端处理；主页面自己轮询、落盘会话，不能在这里刷新主页面。
                    v.postDelayed({ if (dialog.isShowing) dialog.dismiss() }, 800)
                }
            }

            override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame || AuthAssets.matches(request.url)) Log.w(TAG, "auth load error ${error.errorCode} ${request.url.host}${request.url.path} main=${request.isForMainFrame}")
                if (request.isForMainFrame || AuthAssets.matches(request.url)) showError("登录页面未能加载，请重试。")
            }

            override fun onReceivedHttpError(v: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (request.isForMainFrame || AuthAssets.matches(request.url)) showError("授权服务暂时无法访问（${response.statusCode}），请稍后重试。")
            }
        }
        aw.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView) { dialog.dismiss() }
        }
        val root = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.WHITE)
        }
        val mkBtn = { label: String ->
            android.widget.TextView(context).apply {
                text = label
                textSize = 18f
                setTextColor(android.graphics.Color.DKGRAY)
                setPadding(pad, pad, pad, pad)
            }
        }
        val back = mkBtn("←")
        val close = mkBtn("✕")
        val bar = android.widget.FrameLayout(context).apply {
            addView(back, android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.START))
            addView(close, android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.END))
        }
        root.addView(bar, android.widget.LinearLayout.LayoutParams(-1, -2))
        root.addView(progress, android.widget.LinearLayout.LayoutParams(-1, (3 * dp).toInt()))
        root.addView(status, android.widget.LinearLayout.LayoutParams(-1, -2))
        root.addView(retry, android.widget.LinearLayout.LayoutParams(-1, -2))
        root.addView(aw, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        retry.setOnClickListener { aw.reload() }
        back.setOnClickListener { if (aw.canGoBack()) aw.goBack() else dialog.dismiss() }
        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                if (aw.canGoBack()) aw.goBack() else dialog.dismiss()
                true
            } else false
        }
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            aw.stopLoading()
            root.removeView(aw)
            aw.destroy()
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        return aw
    }

    // 请求权限后的前后台切换统一由 Activity 管理。
    val notifLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            // 结果写入 notificationsOff（由 onResume 刷新）；这里只记录对话框已有结果。
            permissionResolved = true
        }
    LaunchedEffect(Unit) {
        Notifier.ensureChannels(context)
        if (!Notifier.hasNotificationPermission(context)) {
            notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // 前台使用期间不挂任何常驻通知：保活服务由 MainActivity 在 onPause 时启动、onResume 时停止
    LaunchedEffect(Unit) {
        // 首次使用提示长按手势（只提示一次）
        val prefs = context.getSharedPreferences("zcode_binding", android.content.Context.MODE_PRIVATE)
        if (!prefs.getBoolean("hint_longpress", false)) {
            prefs.edit().putBoolean("hint_longpress", true).apply()
            android.widget.Toast.makeText(context, "长按屏幕任意位置可打开菜单", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    BackHandler(enabled = webView?.canGoBack() == true) {
        webView?.goBack()
    }

    // 自绘覆盖层不是 Dialog，不拦截返回键：覆盖层打开时按返回会退到桌面，或让页面后退。
    // 此时返回只关闭覆盖层。必须写在上一条之后，分发器把返回交给最后登记的那个。
    BackHandler(enabled = menuOpen || settingsOpen || guide != null || kicked) {
        when {
            menuOpen -> menuOpen = false
            settingsOpen -> settingsOpen = false
            guide != null -> guide = null
            else -> kicked = false
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // 常驻工具栏（状态栏与页面之间，自绘条不与页面内容重叠）：扫码 / 刷新 / 设置
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "ZCode",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).padding(start = 12.dp),
            )
            TextButton(onClick = onNeedRescan) { Text(stringResource(R.string.menu_rescan)) }
            IconButton(onClick = { webView?.reload() }) {
                Icon(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_refresh),
                    contentDescription = stringResource(R.string.menu_reload),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { settingsOpen = true }) {
                Icon(
                    painter = androidx.compose.ui.res.painterResource(R.drawable.ic_settings),
                    contentDescription = stringResource(R.string.menu_settings),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box(modifier = Modifier.weight(1f)) {
        key(url, reloadKey) {
        AndroidView(
            // 裁剪到自身边界：容器默认不裁剪，WebView 首次绘制会把页面底色刷到上方的工具栏区域，
            // 页面随后静止不再出帧时工具栏就一直不显示（Android 16 上冷启动多次复现）。
            modifier = Modifier.fillMaxSize().clipToBounds(),
            factory = { ctx ->
                createWebView(
                    ctx = ctx,
                    initialUrl = url,
                    injectJs = injectJs,
                    onPageStartedInject = { w -> w.evaluateJavascript(injectJs, null) },
                    onMainFrameError = { mainFrameError = true },
                    onNotify = { _, title, body, key, taskId ->
                        Notifier.alert(ctx, title, body, key, !BindingStore.soundEnabled(ctx), taskId)
                    },
                    onKicked = {
                        kicked = true
                        // 被踢=另一设备占用本配对（relay 单页面规则）。
                        // 停掉保活防止本机后台继续自动重连抢占，把对方反复踢下线。
                        ConnectionService.setNeeded(context, false)
                    },
                    onRelayClosed = { noteRelayClosed() },
                    onWebViewRecreated = { pageLoaded = false; reloadKey++ },
                    onLongPress = { menuOpen = true },
                    onPageReady = { pageLoaded = true },
                    onCreateAuthWindow = { openAuthDialog() },
                ).also { webView = it }
            },
            onRelease = { view ->
                if (webView === view) webView = null
                view.destroy()
            },
            update = { /* URL 变化不重建；由调用方控制 */ },
        )
        }

        // 首帧加载层：主题色背景 + logo + 转圈，避免加载期间白屏
        if (!pageLoaded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    androidx.compose.foundation.Image(
                        painter = androidx.compose.ui.res.painterResource(R.drawable.logo_mark),
                        contentDescription = null,
                        modifier = Modifier.size(96.dp),
                    )
                    androidx.compose.material3.CircularProgressIndicator(
                        modifier = Modifier.padding(top = 20.dp).size(28.dp),
                        strokeWidth = 2.5.dp,
                    )
                }
            }
        }

        // 无悬浮按钮（会与页面 header 重叠挡点击）——长按屏幕唤出底部菜单
        if (menuOpen) {
            // 自绘覆盖菜单：Compose 弹层（DropdownMenu/BottomSheet）在 WebView 混合层级坐标错乱，
            // 用同层级 Surface 覆盖，从底部滑入，点击遮罩关闭
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable { menuOpen = false },
            ) {
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surface,
                    shape = MaterialTheme.shapes.large,
                ) {
                    Column(
                        modifier = Modifier.padding(vertical = 18.dp, horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            stringResource(R.string.menu_rescan),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { menuOpen = false; onNeedRescan(); Unit }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                        Text(
                            stringResource(R.string.menu_reload),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { menuOpen = false; webView?.reload(); Unit }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                        Text(
                            stringResource(R.string.menu_settings),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { menuOpen = false; settingsOpen = true; Unit }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                        )
                    }
                }
            }
        }

        if (mainFrameError) {
            ErrorOverlay(onRetry = { mainFrameError = false; webView?.reload() })
        }

        if (kicked) {
            KickBanner(
                onRescan = { kicked = false; onNeedRescan() },
                onDismiss = { kicked = false },
            )
        }

        if (settingsOpen) {
            SettingsDialog(onDismiss = { settingsOpen = false }, channelLowered = channelLowered,
                notificationsOff = notificationsOff)
        }

        guide?.let { current ->
            GuideCard(current, onDismiss = { guide = null })
        }
        } // Box(weight(1f)) —— WebView 容器
    } // Column —— 工具栏 + 页面
}

private val OAUTH_CALLBACK_PATH = Regex("^/api/v1/oauth/.*/callback(/.*)?$")

/** 服务端 OAuth 回调 URL（zcode.z.ai/api/v1/oauth/&lt;provider&gt;/callback?code&state…）。 */
private fun isOAuthCallbackUrl(u: Uri): Boolean =
    u.scheme == "https" && u.host?.lowercase() in setOf("zcode.z.ai", "zcode.chatglm.site") &&
        OAUTH_CALLBACK_PATH.matches(u.path ?: "") &&
        (u.getQueryParameter("code") != null || u.getQueryParameter("error") != null)

private fun createWebView(
    ctx: android.content.Context,
    initialUrl: String,
    injectJs: String,
    onPageStartedInject: (WebView) -> Unit,
    onMainFrameError: () -> Unit,
    onNotify: (kind: String, title: String, body: String, key: String, taskId: String) -> Unit,
    onKicked: () -> Unit,
    onRelayClosed: () -> Unit,
    onWebViewRecreated: () -> Unit,
    onLongPress: () -> Unit,
    onPageReady: () -> Unit,
    onCreateAuthWindow: () -> WebView,
): WebView {
    if (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
        WebView.setWebContentsDebuggingEnabled(true)
    }
    val main = object : WebView(ctx) {
        override fun onWindowVisibilityChanged(visibility: Int) {
            // 工作区收到 hidden 后会主动暂停 relay 心跳。后台提醒开启时维持当前会话。
            val page = Uri.parse(url.orEmpty())
            val keepConnected = visibility != VISIBLE && page.host == Uri.parse(initialUrl).host &&
                BindingStore.keepaliveEnabled(context) &&
                page.path?.startsWith("/remote/v4") == true
            super.onWindowVisibilityChanged(if (keepConnected) VISIBLE else visibility)
        }
    }.apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        // 页面自带 width=device-width viewport 声明；关闭 overview 缩放，
        // 避免 WebView 按「总览」把响应式页面缩小渲染（登录卡片变小一圈的元凶）
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = false
        // 壳是 App 形态：禁掉捏合缩放，防止误手势把页面缩小后 WebView 记住缩放状态
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.databaseEnabled = true

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

        addJavascriptInterface(
            NativeBridge(
                onNotify = onNotify,
                onKicked = onKicked,
                onRelayClosed = onRelayClosed,
            ),
            "ZCodeNative",
        )

        // 长按唤出菜单（替换 WebView 默认的文本选择长按）；无悬浮按钮不挡页面 UI
        setOnLongClickListener { onLongPress(); true }

        webViewClient = object : WebViewClient() {
            // 部分移动端会在当前窗口导航至授权站点，资源策略须与授权弹窗一致。
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                AuthAssets.load(ctx, request)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val scheme = u.scheme?.lowercase()
                return when {
                    // 白名单域：页面内部加载（含 OAuth 授权页跳转）
                    (scheme == "https" || scheme == "http") &&
                        BindingStore.isAllowedHost(u.host ?: "") -> false
                    // 桌面 OAuth 深链回调：壳内不放行（页面侧等待/轮询逻辑自行收尾）
                    scheme == "zcode" -> {
                        Log.d(TAG, "block deep link: $u")
                        true
                    }
                    else -> {
                        Log.d(TAG, "blocked navigation to $u")
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                Log.d(TAG, "page started: ${Uri.parse(url).host}${Uri.parse(url).path}")
                // 尽早注入（抢 Audio 构造器包装时机）
                onPageStartedInject(view)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                onPageReady()
                // 兜底注入（observer 保证存活）+ 持久化 Cookie
                view.evaluateJavascript(injectJs, null)
                CookieManager.getInstance().flush()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) onMainFrameError()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // 渲染进程崩溃：销毁重建（AndroidView factory 重新执行）
                Handler(Looper.getMainLooper()).post { onWebViewRecreated() }
                return true
            }
        }

        webChromeClient = object : WebChromeClient() {
            // 把真实授权 WebView 交给 Chromium，保留 window.open / closed / close 的窗口语义。
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                (resultMsg.obj as WebView.WebViewTransport).webView = onCreateAuthWindow()
                resultMsg.sendToTarget()
                return true
            }

            // 相机/麦克风/定位一律拒绝（扫码用原生实现，不依赖页面权限）
            override fun onPermissionRequest(request: PermissionRequest) {
                request.deny()
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: android.webkit.GeolocationPermissions.Callback?) {
                callback?.invoke(origin, false, false)
            }

            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                Log.d(TAG, consoleMessage?.message() ?: "")
                return true
            }
        }

        loadUrl(initialUrl)
    }
    return main
}

@Composable
private fun ErrorOverlay(onRetry: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.web_offline), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onRetry, modifier = Modifier.padding(top = 16.dp)) {
                Text(stringResource(R.string.web_retry))
            }
        }
    }
}

@Composable
private fun KickBanner(onRescan: () -> Unit, onDismiss: () -> Unit) {
    // 自绘居中卡片（AlertDialog 弹层在 WebView 混合层级坐标错乱）
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f))
            .clickable { onDismiss(); Unit },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.padding(32.dp).fillMaxWidth().absorbClicks(),
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text(stringResource(R.string.menu_rescan), style = MaterialTheme.typography.titleMedium)
                Text(
                    "配对已被其他页面占用或已失效。请在桌面端重新打开「手机扫码连接」并重新扫码。",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onRescan) { Text(stringResource(R.string.menu_rescan)) }
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
            }
        }
    }
}

/**
 * 自绘卡片的点击吸收。卡片本身不可点，不吸收时点击会交给遮罩的关闭手势，
 * 点到卡片上的文字（如设置面板的开关标签）就关掉卡片。
 */
@Composable
private fun Modifier.absorbClicks(): Modifier = clickable(
    interactionSource = remember { MutableInteractionSource() },
    indication = null,
) {}

/** 引导卡片的来源，决定文案与「去设置」打开的页面。 */
internal enum class Guide { Killed, Interrupted, Huawei, NoBanner, NotificationsOff }

/**
 * 页面加载后应当出现的引导卡片，按优先级排列；不需要引导时为 null。
 * [Guide.Interrupted] 由中继在后台关闭触发，不在这里判断。各项由界面层读取后传入，便于覆盖各机型与状态。
 */
internal fun pickGuide(
    killedBySystem: Boolean,
    huawei: Boolean,
    huaweiGuideShown: Boolean,
    canNotify: Boolean,
    notifyGuideShown: Boolean,
    bannerGuideShown: Boolean,
    channelLowered: Boolean,
): Guide? = when {
    killedBySystem -> Guide.Killed
    huawei && !huaweiGuideShown -> Guide.Huawei
    !canNotify && !notifyGuideShown -> Guide.NotificationsOff
    // 华为的横幅开关读不到（默认关闭），所以华为不看通道读数，只引导一次
    canNotify && !bannerGuideShown && (channelLowered || huawei) -> Guide.NoBanner
    else -> null
}

private fun isHuawei() = Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true)

/**
 * 打开与后台运行相关的系统设置页。华为把「应用启动管理」限制为签名级权限，应用最多打开到下面两页：
 * 全新安装的应用还没有耗电统计，「应用信息」里的「耗电详情」不可点击，此时只能打开设置首页，
 * 由用户进入「应用和服务 → 应用启动管理」。
 */
private fun openBackgroundSettings(context: android.content.Context, fromSettingsRoot: Boolean) {
    val intent = if (fromSettingsRoot) {
        Intent(Settings.ACTION_SETTINGS)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null))
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.settings_background_manual, Toast.LENGTH_LONG).show()
    }
}

/**
 * 打开任务提醒的横幅设置。华为的「横幅通知」是应用级开关，所在页面（通知管理）只允许系统应用打开
 * （`huawei.intent.action.NOTIFICATIONALLCHANNELSETTINGS` 对第三方应用和 adb 都是 Permission Denial），
 * 所以打开应用信息，由用户点第一项「通知管理」。其他系统打开通道设置页。
 */
private fun openBannerSettings(context: android.content.Context) {
    if (isHuawei()) {
        openBackgroundSettings(context, fromSettingsRoot = false)
        return
    }
    val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .putExtra(Settings.EXTRA_CHANNEL_ID, Notifier.alertChannel(context))
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        openBackgroundSettings(context, fromSettingsRoot = false)
    }
}

private fun openGuideSettings(context: android.content.Context, guide: Guide) {
    when (guide) {
        Guide.Huawei -> openBackgroundSettings(context, fromSettingsRoot = true)
        Guide.NoBanner -> openBannerSettings(context)
        Guide.NotificationsOff -> openNotificationSettings(context)
        else -> openBackgroundSettings(context, fromSettingsRoot = false)
    }
}

/** 打开本应用的通知设置页（通知总开关）。系统没有这个页面时退回应用信息。 */
private fun openNotificationSettings(context: android.content.Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        openBackgroundSettings(context, fromSettingsRoot = false)
    }
}

@Composable
private fun GuideCard(guide: Guide, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val title = when (guide) {
        Guide.Huawei -> R.string.bg_guide_title
        Guide.NoBanner -> R.string.guide_banner_title
        Guide.NotificationsOff -> R.string.guide_notify_title
        else -> R.string.bg_notice_title
    }
    val body = when (guide) {
        Guide.Killed -> R.string.bg_notice_killed
        Guide.Interrupted -> R.string.bg_notice_interrupted
        Guide.Huawei -> R.string.bg_guide_huawei
        Guide.NotificationsOff -> R.string.guide_notify
        // 原生系统从 Android 13 起通道页里是「在屏幕上弹出」，此前是重要性级别
        Guide.NoBanner -> when {
            isHuawei() -> R.string.guide_banner_huawei
            Build.VERSION.SDK_INT >= 33 -> R.string.guide_banner_pop
            else -> R.string.guide_banner
        }
    }
    val path = when {
        guide == Guide.Huawei -> R.string.bg_path_settings
        guide == Guide.NoBanner && isHuawei() -> R.string.guide_path_banner_huawei
        guide == Guide.NotificationsOff -> R.string.guide_path_notify
        guide == Guide.NoBanner || !isHuawei() -> null
        else -> R.string.bg_path_app_info
    }
    val openLabel =
        if (guide == Guide.NoBanner || guide == Guide.NotificationsOff) R.string.guide_open_channel
        else R.string.bg_notice_open
    // 自绘居中卡片（AlertDialog 弹层在 WebView 混合层级坐标错乱）
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f))
            .clickable { onDismiss(); Unit },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.padding(32.dp).fillMaxWidth().absorbClicks(),
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(body), style = MaterialTheme.typography.bodyMedium)
                if (path != null) {
                    Text(
                        stringResource(path),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { openGuideSettings(context, guide) }) {
                        Text(stringResource(openLabel))
                    }
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.bg_notice_dismiss)) }
                }
            }
        }
    }
}

@Composable
private fun SettingsDialog(onDismiss: () -> Unit, channelLowered: Boolean, notificationsOff: Boolean) {
    val context = LocalContext.current
    var keepalive by remember { mutableStateOf(BindingStore.keepaliveEnabled(context)) }
    var sound by remember { mutableStateOf(BindingStore.soundEnabled(context)) }
    // 「提醒声音」决定任务提醒走哪个通道，两个通道的重要性各自独立。
    val bannerOn = remember(channelLowered, sound) { Notifier.canShowBanner(context) }

    // 自绘居中卡片（AlertDialog 弹层在 WebView 混合层级坐标错乱）
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f))
            .clickable { onDismiss(); Unit },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.padding(32.dp).fillMaxWidth().absorbClicks(),
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
        ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.menu_settings), style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_keepalive))
                        Text(
                            stringResource(R.string.settings_keepalive_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = keepalive,
                        onCheckedChange = { on ->
                            keepalive = on
                            BindingStore.setKeepalive(context, on)
                            // 前台期间不启动服务（无通知）；开启后会在下次退到后台时生效
                            if (!on) {
                                ConnectionService.setNeeded(context, false)
                            }
                        },
                    )
                }
                if (keepalive) {
                    val hint = if (isHuawei()) {
                        R.string.settings_background_huawei
                    } else {
                        R.string.settings_background_system
                    }
                    Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { openBackgroundSettings(context, fromSettingsRoot = false) }) {
                        Text(stringResource(R.string.settings_background_open))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_sound))
                    }
                        Switch(
                        checked = sound,
                        onCheckedChange = { on ->
                            sound = on
                            BindingStore.setSound(context, on)
                        },
                    )
                }
                // 通知被整体关闭时保留入口。其余情况下：华为的横幅开关应用读不到（默认关闭），所以华为上始终保留；
                // 其他系统只在通道被调低时出现。
                if (notificationsOff) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_notify))
                            Text(
                                stringResource(R.string.settings_notify_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { openNotificationSettings(context) }) {
                            Text(stringResource(R.string.settings_notify_open))
                        }
                    }
                }
                if (!notificationsOff && (isHuawei() || !bannerOn)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_banner))
                            Text(
                                stringResource(if (bannerOn) R.string.settings_banner_huawei else R.string.settings_banner_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { openBannerSettings(context) }) {
                            Text(stringResource(R.string.settings_banner_open))
                        }
                    }
                }
                TextButton(onClick = onDismiss) { Text("完成") }
            }
        }
    }
}
