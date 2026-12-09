# ZCode Mobile（Android 壳应用）

个人用 Android 壳应用：内置扫码绑定 + 无外壳 WebView + 任务提醒（提示音/系统通知/后台保活）。
包名 `com.autosquare.zcode.mobile`，显示名 `ZCode`。

## 它是什么 / 不是什么

- **是**：ZCode 桌面端「手机扫码连接」（Web Remote Control，`https://zcode.z.ai/remote/v4`）的原生壳。
  把浏览器扫二维码的流程收进 App：首次启动扫码绑定，之后点图标直达工作区。
- **是**：补齐浏览器壳没有的「消息提醒」——任务完成/失败/需要确认时响铃 + 系统通知，锁屏可见。
- **不是**：修改 ZCode 页面任何内容。页面对壳完全透明，登录（OAuth BigModel/Z.AI、API Key）全部按页面原样走，且全程在 App 内跳转完成（不开新标签、不外跳浏览器）。
  - **例外（用户要求的登录页原生化改造）**：`inject.js` 中
    - `TEXT_REPLACEMENTS`：按钮「通过浏览器授权登录」→「登录」；标题「登录后继续使用 Web 远程控制」→「登录 ZCode」；副标题 →「使用与桌面端相同的账号继续」（文本节点就地替换，React 重渲染后持续生效）。
    - `beautifyLogin()`：给登录卡片打 `data-zc-login` 标记并注入 `zc-style`——去卡片边框/投影、Logo 放大居中、区域选择做成分段控件、登录按钮加高加大圆角、淡入动画。选择器锚定页面的稳定钩子（`data-app-logo` / `role=group` / `data-slot=button`），不依赖动态类名。

## 应用图标

| 项 | 说明 |
|---|---|
| 设计稿归档 | `docs/assets/app-icon-source.png`（方形）、`docs/assets/app-icon-round-source.png`（圆形） |
| 普通图标 | `ic_launcher.xml` 使用铺满图层的深灰底色，由系统裁出圆形或方形轮廓。透明前景取自方形稿，白色 Z 居中，机器人位于右下角。 |
| 圆形入口 | `android:roundIcon` 指向 `ic_launcher_round`，在同色实底上叠加圆稿。部分圆形桌面及系统设置页会直接裁切普通图标。 |
| 生成脚本 | 在仓库根目录运行 `scripts/build-launcher-icons.ps1`，从方形原稿生成各密度的普通图标和自适应前景。 |
| 启动闪屏 | 浅色和深色主题均通过 `android:windowSplashScreenAnimatedIcon` 使用带透明留白的完整圆标位图 `@mipmap/ic_launcher_background`。窗口底色随 `@color/window_bg` 切换。桌面图标的深色底板独立于透明的 Z 和机器人前景。 |
| 加载层 | WebView `onPageFinished` 前显示主题底色 + logo + 转圈，替代加载期白屏 |
| 位图回退 | 各密度的 `ic_launcher.png` 使用方稿，`ic_launcher_round.png` 使用圆稿。 |

## 架构

```
MainActivity (singleTask)
 ├─ ScanScreen   相机权限 → CameraX 预览 + ML Kit QR → BindingStore 校验/存储 → 进工作区
 │               相册选图：Photo Picker（API<33 自动降级）→ InputImage.fromFilePath → 同一 ML Kit 校验
 │               （无相机权限也可从相册绑定；截图识别实测通过）
 └─ WebScreen    系统 WebView (Chrome 内核)
     ├─ 白名单导航：zcode.z.ai / zcode.chatglm.site / bigmodel.cn / dev.bigmodel.cn / chat.z.ai / zchat.z.ai / api.z.ai
     ├─ OAuth 登录：WebChromeClient.onCreateWindow 把独立授权窗口内的 WebView 交给 Chromium。
     │    服务端处理回调，主页面保持打开并轮询登录结果。
     ├─ zcode:// 深链拦截（桌面 OAuth 回调，壳内不放行）
     ├─ WebView 容器裁剪到自身边界（clipToBounds）：否则首帧较慢时页面底色会盖住上方工具栏，见「原生 Android 适配」
     ├─ inject.js（只读观察，零改动页面）
     │    ├─ ⓪-b **WebSocket 帧嗅探（任务完成/失败主通道，已实测闭环）**：
     │    │   relay 帧为明文信封 {"type":"data","payload":{"dataBase64":...}}，内层是
     │    │   二进制帧头 + JSON。解码后 topic=controller/tasks-index，
     │    │   deltas[].task.meta{taskId,title} + task.activity.phase（running/completedSuccess/error）。
     │    │   维护 taskId→phase，相位跃迁到完成/失败 → 原生通知（首见只做基线，避免历史任务刷屏）。
    │    │   同一任务优先使用任务索引的活动时间与状态，忽略滞后的旧版会话状态。
    │    │   任务仍在 running 时，单独读取待处理交互，向 Android 上报提问、计划审批和权限确认。
     │    │   中继连接（URL 含 /remote/ws2）存活满 15 秒后关闭时调用 ZCodeNative.relayClosed，供界面层判断后台断连。
     │    │   页面冷启动时会建一条连接并在约半秒后关闭重载，属于启动流程，不算中断。
     │    ├─ ⓪ window.Notification 垫片（兜底）：页面 web 模式 showTaskNotification 的实现是
     │    │   `if (!document.hasFocus() && Notification.permission==='granted') new Notification(title,{body})`，
     │    │   WebView 里该 API 恒为 denied → 页面通知永不触发。垫片伪装 granted 并把
     │    │   new Notification(...) 转交 ZCodeNative → 系统通知 + 官方提示音。
     │    │   注意：官方 HTTP 推送（/remote/notification/events，给官方 App 的系统推送）
     │    │   对网页客户端回执 rejected——网页端通知只能走页面内 Notification 路径。
     │    ├─ 在媒体 play() 时识别并静音网页的 task-notification-pop 音频，任务铃声由 Android 通知通道负责。
     │    ├─ MutationObserver（childList + characterData）：
     │    │     data-testid="v4-user-input-dialog"           → 权限/输入请求
     │    │     v4-workspace-hook/mcp-pending-unread          → 待审批未读徽标
     │    │     文本命中 任务已完成/任务出错/需要你的确认/…/任务：{title} → 任务通知
     │    │     文本命中 重新生成二维码/被踢出 → onKicked（引导重扫）
     │    └─ TEXT_REPLACEMENTS 文案替换 + 登录页原生化（见下）
     └─ NativeBridge (window.ZCodeNative) → Notifier
          └─ relayClosed → WebScreen 结合 Activity 生命周期判断是否在后台关闭 → 回到前台提示一次
             （华为为可操作的引导卡片，其他系统为 Toast）

顶部工具栏的刷新与设置使用 24dp 线框矢量图标，随主题着色。两个按钮保留 Material 的触控区域，并分别向读屏服务提供“刷新页面”和“设置”标签。

菜单交互（重要设计）：**无悬浮按钮**——页面是全屏沉浸 SPA，任何悬浮元素都会与页面 header 重叠挡点击。
菜单=长按屏幕任意处唤出（WebView.setOnLongClickListener 拦截，替换默认文本选择）；
首次使用 Toast 提示一次。菜单/设置/被踢提示全部为自绘覆盖层（Compose 弹层组件在
WebView 混合层级坐标错乱，不可用）。覆盖层打开时返回键只关闭覆盖层，卡片内的点击不触发
遮罩的关闭手势，见「原生 Android 适配（2026-12-09，Android 17 模拟器，16 KB 内存页）」。
ConnectionService (前台服务 specialUse)
 └─ 仅保进程（WS 连接活在主进程 WebView 里）；常驻静默通知 + 「重新扫码」动作
 └─ onTaskRemoved 自动停止（划掉任务即断连接，防止后台「幽灵占用」抢配对）
 └─ 检测到「被踢」时 WebScreen 主动停服务（被踢=另一设备占用，不反抢）
BackgroundRun (service/BackgroundRun.kt) 后台受限识别与引导状态
 └─ 读取 ApplicationExitInfo：主进程带着前台服务被华为电源管理整包结束 → 下次启动时引导
 └─ 引导卡片（WebScreen.GuideCard）：「去设置」/「知道了」；24 小时内不重复弹出
 └─ 通知未开启、横幅引导卡片：各只出现一次，「去开启」打开系统通知设置，见「通知横幅」「原生 Android 适配」
```

### 通知三通道（notify/Notifier.kt）

开启后台提醒后，主工作区 WebView 在窗口隐藏时保持可见性，避免移动页主动暂停中继心跳。授权窗口保持系统默认行为。Activity 在退后台时请求连接服务，服务收到启动命令后先调用 `startForeground`，再核对当前是否仍须运行。快速切回前台或关闭提醒时，待投递的启动命令仍能完成系统要求的前台服务登记。进程被系统终止后，单独重建服务无法恢复 WebView 会话。

华为 JEF-AN00 上曾出现短时间切换正常、长时间后台后需要重连。重新打开应用前，先用 `adb shell dumpsys activity exit-info com.autosquare.zcode.mobile` 检查主进程的退出时间和 description，再用 `adb shell dumpsys usagestats` 对照退后台时间。2026-11-22 的 `iAwareF[SystemManager]` 记录发生在切走约一秒后，检查时包状态为 `stopped=true`。此前还有两次独立的 `iAwareF[LowMem](fg-service)` 记录。只有退出时间和故障时间吻合，才能据此判断那一次断连的原因。

`WebScreen.kt` 的设置面板通过 Android 的 `ACTION_APPLICATION_DETAILS_SETTINGS` 打开本包应用信息。华为机型显示「耗电详情 → 启动管理」路径，用户可以单独为 ZCode 开启「允许后台活动」。复测时把已连接的工作区退到后台，在原先会断开的时长之后，从桌面端完成一条任务；回到手机应用之前先检查任务通知，单凭常驻服务或进程仍在无法确认消息送达。

2026-11-22 在 JEF-AN00 上单独为 ZCode 开启「允许后台活动」后，使用带上述入口的 Release 测试包复测。系统记录工作区于 18:07:30 退到后台，18:39:02 在任务通知通道 `alerts` 发出提醒，18:39:13 才回到前台。该次提醒在连续后台约 31 分半时送达。这次验证与 2026-11-20、11-26 的验证一样，都是通过 adb 在 USB 连接（充电）状态下进行的，不覆盖未充电场景，见下文「后台断连的排查结论」。

任务事件从中继帧携带 `taskId` 到 Android，系统通知各自持有独立的不可变 PendingIntent。点击后等待工作区就绪，按任务 ID 打开列表项。目标行折叠时，通过工作区搜索按 ID 核对结果；已打开其他会话时先返回任务列表。页面显示匹配的会话 ID 后结束定位。无目标或目标不可用时显示原通知内容。静默的连接通知仍用于返回应用。

回归检查可运行 `node tests/task-notifications.mjs`。真机验收时先打开任务 A，再回到 Android 桌面，让电脑完成任务 B。先在手机通知栏确认收到 B 的提醒，再点通知核对会话标题及最新回复。2026-11-20 已在华为 JEF-AN00 的 Release 包跑通这条路径。

通道的重要性在创建时一次定好：通道建好后应用只能调低它的重要性，删掉重建会恢复原设置，要改变默认行为只能换新 ID 再删除旧通道。

| Channel | 用途 | 重要性 | 声音 |
|---|---|---|---|
| `keepalive_v2` | 前台服务常驻 | MIN，不在状态栏显示图标 | 无 |
| `alerts_v2` | 任务提醒，默认弹出横幅 | HIGH | `res/raw/task_notification_pop.mp3`（提取自 ZCode 桌面端安装包，官方同款提示音）+ 震动 |
| `alerts_silent_v2` | App 内关闭「提醒声音」时的任务通知，系统设置里显示为「任务提醒（静音）」 | HIGH | 无 |

v1 的 `alerts`、`alerts_silent` 建成的是 DEFAULT，只响铃不弹横幅，应用启动时删除；下文 2026-11-20 至 11-26 的送达验证都发生在 v1 通道上。

中继状态变化和网页 Notification 都可能报告一次任务结束。`inject.js` 按任务 ID 和完成／失败结果在 10 秒内合并，重新进入 running 后开启下一轮。网页只给出标题时短暂等待中继，再用 ID 或未配对的同名结果匹配。两个不同 ID 的同名任务分别提醒。Android 端仍按 `dedupeKey` 在 10 秒内去重；关闭提醒声音时使用静默通道。

**提问和审批**。工作区列表从任务索引的 `meta.pendingInteraction` 或会话摘要的 `pendingInteraction` 读取未处理请求。会话详情从 `pendingInteractions` 快照和 `conversation/<sessionId>` 的 `state.updated` 增量读取。普通 `userInput` 提醒「需要你的回复」，`ExitPlanMode` 或带 `plan_approval` 标记的请求提醒「计划等待确认」，权限请求提醒「需要你的确认」。这些提醒使用原有任务通知通道，点击后进入对应任务。

同一页面内按任务 ID 和请求 ID 识别重复同步，下一次提问使用新的请求 ID。只有分类计数时，在待处理数量增加时生成对应类别的通用提醒。回归用例覆盖停留在列表、会话内增量、同名任务、连续提问及重复帧。Android 设备允许测试应用发送通知后，可用 `InteractionNotificationTest` 检查 WebView 到系统任务通知通道的投递。

2026-11-26 的 Android 模拟器测试在工作区外使用测试数据，依次送入用户提问、计划批准和同一计划批准的重放。系统 `alerts` 通道最终出现两条通知，标题分别为「需要你的回复」和「计划等待确认」。

同日使用华为 JEF-AN00 和签名 Release 包验证桌面端实际请求。结束模拟器占用的配对并让真机重新连接后，手机在 23:28:24 退到后台。23:30:20 的计划审批触发「计划等待确认」，23:31:37 的新提问触发「需要你的回复」。两条通知均进入 `alerts` 通道，期间系统没有记录 ZCode 界面回到前台。

熄屏验收时，同时检查 Android 的 `notification_enqueue` 事件和 `dumpsys audio` 的音频焦点记录。华为真机曾在同一条提醒后先出现系统的 `USAGE_NOTIFICATION`，约一秒后又出现 WebView 的 `USAGE_MEDIA`。修复后，同轮实测只有一次任务通知入队和一次系统通知音频请求。

### 通知横幅（2026-12-09，华为 JEF-AN00）

系统只在通知重要性不低于 HIGH 时弹出横幅，应用能自动做的只是把通道建成 HIGH。v1 的 `alerts` 建成的是 DEFAULT，所以此前只响铃不弹横幅；换成 `alerts_v2` 后，按 Android 的规则非华为系统默认弹出横幅，已在 Android 16 模拟器上实测（见「原生 Android 适配」）。

**华为上通道重要性不起作用**。`alerts_v2` 存储的重要性是 4，系统实际按 3 处理：`dumpsys notification` 里每条任务提醒的 `stats` 是 `requestedImportance=4, naturalImportance=3`，`effectiveNotificationChannel` 的 `mImportance=3`，SystemUI 记 `No heads up: unimportant notification`。原因是华为的消息分类：未申请「自分类权益」的应用，本机通知按资讯营销处理（华为《本地通知频次及分类管控通知》：developer.huawei.com/consumer/cn/doc/hmscore-common-Guides/push_notice_local-0000001615143510；《消息分类标准》：developer.huawei.com/consumer/cn/doc/HMSCore-Guides/message-classification-0000001149358835）。2026-12-09 的 10 组对照全部不弹：通知类别（`EVENT`、`REMINDER`、`MESSAGE`、`ALARM`）、`PRIORITY_MAX`、`VISIBILITY_PRIVATE`，以及新建的默认铃声、自定义铃声、静音、重要性 5、带描述的通道。

**决定横幅的是应用级开关**。应用信息 → 通知管理（`com.huawei.systemmanager/.notificationmanager.ui.NotificationAllChannelSettingsActivity`）的「提醒方式」里有「锁屏通知」和「横幅通知」两个勾选框，ZCode 的「横幅通知」默认未勾选。00:42 勾选后，同一条测试通知立即弹出横幅（`isHeadsup=true`）。熄屏时点亮屏幕显示横幅的情况没有测。00:50 用去掉调试入口的最终包经正式桥接口 `notifyTask` 复测，同样弹出。

两处相似的位置都不是它。「应用通知」页（`ACTION_APP_NOTIFICATION_SETTINGS`）里类别「任务提醒」的「重要性」本来就显示“高：在屏幕上短暂显示，并允许发出提示音”，把它降为一般再调回高也不弹横幅；`ACTION_CHANNEL_NOTIFICATION_SETTINGS` 打开的类别页没有横幅开关，铃声一栏显示的是资源编号而不是名称。

**应用既改不了也读不到**。直接拉起通知管理页的动作 `huawei.intent.action.NOTIFICATIONALLCHANNELSETTINGS` 对 adb 和应用都是 `SecurityException: Permission Denial`。开关打开前后通道的读数完全相同；`userLockedFields` 等字段是 `@TestApi`，应用读不到。应用能打开的最近页面是应用信息（`ACTION_APPLICATION_DETAILS_SETTINGS`），它的第一项就是「通知管理」。

**引导**。`WebScreen.kt` 的 `Guide.NoBanner` 在两种情况下出现，都只引导一次（`banner_guide_shown`）：

- 任务提醒通道的重要性被调到 HIGH 以下（`Notifier.canShowBanner` 读通道存储的重要性）。回到前台发现用户调回后，卡片自动消失。适用于用户在系统设置里调低，或部分系统默认关闭新应用横幅的情况。
- 华为设备：按机型判断，不看通道读数。文案指明 应用信息 → 通知管理 → 提醒方式 → 横幅通知，「去开启」打开应用信息。

设置面板里的「通知横幅」入口在其他系统只在通道被调低时出现，打开通道设置页；华为上始终保留（读不到开关状态），打开应用信息。通知不可用时由「通知权限」入口取代，见下节。卸载重装后系统设置和引导状态一起重置。

真机验证（2026-12-09，debug 包）：启动后日志为 `show guide: NoBanner`，卡片的标题、说明、路径和两个按钮显示完整；「去开启」打开 `InstalledAppDetails`，返回后点「知道了」卡片消失；设置面板显示「通知横幅 / 由系统设置决定… / 去开启」，按钮同样打开应用信息。

**没能做到的**。华为上无法让横幅默认打开。华为文档给出的途径是在 AppGallery Connect 申请「自分类权益」（审核 5 个工作日），但文档里最高一档的提醒方式只写了锁屏、铃声、振动，不含横幅。同机的 WePass 调高类别重要性后弹过横幅，之后又不再弹出，原因未查明。官方规则还写了未申请权益的本机通知限频（每天 2 条或 5 条），这台手机上一分钟内发的 12 条通知全部进了通知栏，没有观察到限频。以上只在这一台 HarmonyOS 4.2 设备上验证，其他华为版本和其他厂商系统没有测过。

### 原生 Android 适配（2026-12-09，Android 16 模拟器）

华为之外的系统此前没有实测。以下在一台 Android 16（API 36）模拟器上验证：系统镜像与 `Pixel_9_Pro_API_36` 相同，WebView 157.0.8103.50，系统语言简体中文。其他 Android 版本和其他厂商系统没有测过。

**冷启动后顶部工具栏不显示**。已提交的 1.0.3 在 `Pixel_9_Pro_API_36` 上冷启动 16 次，其中 14 次工具栏所在的区域只有页面的白色底，直到下一次触摸或切出再切回才出现；页面内容本身的位置正常。

- 触发条件是首帧耗时。`AndroidView` 的 factory 在首帧内创建 WebView，这台虚拟机上首帧耗时 2–2.6 秒。新建的虚拟机首帧 1.2 秒，10 次冷启动没有复现；在 factory 里人为延迟 1.5 秒后 10 次全部复现。
- 原因是 WebView 首次绘制超出了自身边界。容器默认不裁剪，WebView 把页面底色刷到了整个 Compose 区域的顶部，盖住它上方的工具栏；空白区域是纯白（`FFFFFF`），连工具栏自己的底色（`FFFBFE`）都没有。之后页面静止不再出帧，没有新的帧把工具栏补回来；通过远程调试把网页背景改成红色，那一行仍是白色，说明盖住工具栏的是首次绘制的底色而不是后续的页面内容。
- 修复是在 `WebScreen.kt` 的 `AndroidView` 上加 `Modifier.clipToBounds()`。同样延迟 1.5 秒的条件下，修复版 10 次冷启动都显示了工具栏（3–5 秒时），基线 10 次都不显示。长按菜单、设置面板和引导卡片的覆盖层仍显示在页面之上。
- 华为 JEF-AN00 没有装这个版本（测试时手机未连接）。此前在该机上的多次截图中工具栏均正常显示。

**通知权限未开启**。Android 13 起 `POST_NOTIFICATIONS` 是运行时权限。用户在系统对话框里拒绝两次后，系统不再弹出对话框，应用也无法再次请求。此前的实现没有任何提示：「后台提醒」保持开启但收不到通知，设置面板里也没有入口。

- `Notifier.canNotify` 表示应用当前能否发通知：运行时权限已授予，且 `areNotificationsEnabled()` 为真。后者对应没有运行时权限的系统（Android 12）上被用户整体关闭的情况。`Notifier.alert` 发通知前用它判断。
- 页面加载后通知不可用时出现「通知未开启」卡片，只出现一次（`notify_guide_shown`），「去开启」打开本应用的通知设置页（`ACTION_APP_NOTIFICATION_SETTINGS`）。系统权限对话框还没有结果时不出现。
- 通知不可用期间，设置面板显示「通知权限 / 未开启，任务提醒不会送达 / 去开启」；恢复后该行自动消失，「通知横幅」入口恢复原有规则。
- 卡片的选择集中在 `pickGuide`，顺序为：进程被系统结束 → 华为首次引导 → 通知未开启 → 横幅。`app/src/test/java/com/autosquare/zcode/mobile/ui/GuideSelectionTest.kt` 覆盖原生与华为的各条分支，华为分支的结果与 1.0.3 相同。

验证（debug 包）：首次启动在系统对话框选「不允许」，页面加载后出现卡片，日志为 `show guide: NotificationsOff`；「去开启」打开「所有 ZCode 通知」页面，打开总开关后回到应用，卡片自动消失。连续拒绝两次后再次启动，系统不再弹框，应用没有卡片，设置面板显示「通知权限」行；从这里打开总开关并返回后，该行消失。Android 13 及以上，系统的通知总开关和运行时权限是同一项，关掉总开关就撤销权限，「权限已授予但通知被整体关闭」只出现在 Android 12 及以下的设备上，没有对应设备，未验证。

**横幅引导文案**。原生系统从 Android 13 起，通道设置页里的开关叫「在屏幕上弹出」，页面上没有「横幅」字样。`Guide.NoBanner` 在非华为设备上按版本选用 `guide_banner_pop`（Android 13 起）或 `guide_banner`（Android 12，只有重要性级别）。`alerts_v2`、`alerts_silent_v2` 在默认的高重要性下都弹出了横幅。

**验证方法**。

- `Pixel_9_Pro_API_36` 的 `/data` 只剩约 400 MB。系统要求安装后仍保留分区的 10%（约 594 MB）才允许安装，这台虚拟机上装不了新的包。另行建了数据分区 10 GB 的临时虚拟机 `ZCode_Test_API_36`：复制原虚拟机的 `config.ini` 并改 `disk.dataPartition.size`；`settings put system system_locales zh-CN` 后重启，系统语言变为中文；WebView 用 `adb pull` 从原虚拟机取出后 `adb install -r`。镜像自带的 WebView 是 133 版。
- 空间紧张时可以用只含 x86_64 库的包测试：init 脚本里设置 `defaultConfig.ndk.abiFilters`，构建时加 `-I`，项目文件不变。`android.injected.build.abi` 在没有开启 ABI 分包时不生效。
- 重置权限的询问状态：`pm revoke <包名> android.permission.POST_NOTIFICATIONS`，再 `pm clear-permission-flags <包名> android.permission.POST_NOTIFICATIONS user-set user-fixed`。
- 不触摸屏幕触发一次重绘：`cmd uimode night yes`，再 `cmd uimode night no`。
- debug 包可以通过 WebView 远程调试调用 `window.ZCodeNative.notifyTask('task', 标题, 正文, 去重键, 任务ID)` 和 `relayClosed()`，分别触发任务通知和后台断连提示。
- Git Bash 下 `adb push`、`adb pull` 的设备路径以 `/data` 开头时会被转换成 Windows 路径，需要 `MSYS_NO_PATHCONV=1`，本地路径写成 `C:/...`。
- 新建虚拟机上没有复现的问题，先对比两边的首帧耗时（`logcat` 的 `Displayed` 和 `Davey!`），再考虑用延迟制造同样的条件做对照。

### 原生 Android 适配（2026-12-09，Android 17 模拟器，16 KB 内存页）

在一台新建的 Android 17（API 37，16 KB 内存页）模拟器上验证 1.0.5：AVD 为 `Pixel_10_Pro`，位于 `D:\android-avd`（用户级环境变量 `ANDROID_AVD_HOME`），Google Play 镜像，WebView 149.0.7827.5，系统语言简体中文，分辨率 1280×2856。此前测试用的 `Pixel_9_Pro_API_36` 和临时虚拟机 `ZCode_Test_API_36` 已删除，上一节的存储空间问题在这台虚拟机上不存在。

**16 KB 内存页**。1.0.4 在这台虚拟机上每次冷启动都弹出系统对话框「Android 应用兼容性：此应用不符合 16 KB 对齐要求……将以页面大小兼容模式运行」，`dumpsys package` 中本包为 `pageSizeCompat=4`。

- 原因是 CameraX 1.3.4 的 `libimage_processing_util_jni.so` 仍按 4 KB 对齐。对话框同时列出 ML Kit 的 `libbarhopper_v3.so` 并标注「未知错误」，该库本身已按 16 KB 对齐，升级 CameraX 后不再出现。
- 修复是把 `gradle/libs.versions.toml` 中的 CameraX 由 1.3.4 升到 1.4.2。1.4.2 的 `libimage_processing_util_jni.so`、`libsurface_util_jni.so` 已按 16 KB 对齐，`minCompileSdk` 仍为 34，不需要改动 compileSdk、AGP 或 SDK Platform；1.5.x 要求 compileSdk 35，没有采用。`ScanScreen.kt` 用到的 `Preview`、`ImageAnalysis`、`ProcessCameraProvider` 接口与 1.3.4 相同，代码没有改动。
- 1.0.5 的 debug 与 release 安装包各有 12 个原生库（`libbarhopper_v3.so`、`libimage_processing_util_jni.so`、`libsurface_util_jni.so` × 4 个 ABI），其中 `arm64-v8a` 与 `x86_64` 的全部通过下面对齐检查；两份安装到虚拟机后均为 `pageSizeCompat=0`，冷启动不再弹出对话框。32 位的 `libbarhopper_v3.so` 未按 16 KB 对齐，16 KB 页的设备只运行 64 位代码，不受影响。

检查方法：

- `adb shell dumpsys package <包名> | grep pageSizeCompat`：`4` 为页面大小兼容模式，`0` 为正常。
- `logcat` 中搜 `PageSizeMismatch`（`AppWarnings` 的 `Showing PageSizeMismatchDialog`）。
- 安装包内每个 64 位 `.so` 的每个 LOAD 段都应满足 `p_align ≥ 16384` 且 `p_offset % 16384 == p_vaddr % 16384`，这是系统的判定条件。
- `zipalign -c -P 16 -v 4 <apk>` 检查包内 `.so` 文件的对齐。

**覆盖层的返回键与点击**。长按菜单、设置面板、引导卡片和被踢提示是与页面同层级的自绘覆盖层，不是 Dialog，此前不处理返回键：覆盖层打开时按返回会退到桌面，页面可以后退时则让页面后退。卡片的点击也没有被吸收，点设置面板里的开关标签或说明文字会触发遮罩的关闭手势，面板随即关闭。修复都在 `WebScreen.kt`：

- 新增一个 `BackHandler`，菜单、设置面板、引导卡片或被踢提示打开时，返回只关闭该覆盖层。它必须写在页面后退用的 `BackHandler` 之后，分发器把返回交给最后登记的回调。
- 新增 `Modifier.absorbClicks()`（无涟漪的 `clickable`），加在设置面板、引导卡片、被踢提示的卡片上。遮罩和「知道了」「完成」等按钮的关闭行为不变。

**界面测试**。`app/src/androidTest/java/com/autosquare/zcode/mobile/OverlayDismissTest.kt` 覆盖上面两点：打开设置面板后点开关标签，面板仍在；返回后面板关闭、工具栏仍可访问；长按打开菜单后返回，菜单关闭。写法上有几处约束：

- 不使用 Espresso 和 Compose 测试规则。项目固定的 Espresso 3.6.1 在 Android 17 上初始化输入注入器时报 `NoSuchMethodException: android.hardware.input.InputManager.getInstance`，`createComposeRule` 的测试在规则阶段就会失败，测试体不会执行。更高版本的 Espresso 能否解决没有验证，项目 compileSdk 为 34，升级测试库前要先核对其 compileSdk 要求。测试改为用无障碍节点定位，用 `Instrumentation.sendPointerSync` 和 `sendKeyDownUpSync` 输入真实的触摸和按键。
- 长按须按下后等到菜单出现再抬起。按固定时长等待在主线程忙时不可靠，系统的长按判定尚未触发，抬起事件就先到了。
- 测试期间临时改写绑定地址并关闭「后台提醒」（界面退到前台之外时 `MainActivity` 会启动保活服务），结束时恢复。`BindingStore` 的写入是异步落盘的，测试进程随即结束会丢失，恢复后须在同一偏好文件上执行一次 `edit().commit()`；跑完后核对 `shared_prefs/zcode_binding.xml`。

同一目录下 `ExampleInstrumentedTest` 的断言原本是建项目时的模板包名，已改为 `com.autosquare.zcode.mobile`。设备测试共 3 条，运行方式：`adb -s emulator-5554 shell am instrument -w -r com.autosquare.zcode.mobile.test/androidx.test.runner.AndroidJUnitRunner`。

**其余验证**（1.0.5 debug 包，结果与 Android 16 一致）：

- 相机权限对话框选「使用应用时」后预览出现，ML Kit 识别库加载成功（日志 `barhopper::deep_learning::OnedDecoderClient is created successfully`）。
- 相册识别：Android 17 的 Photo Picker 先勾选再点「完成」。一张自制二维码和一张包含二维码的整屏截图都能识别并绑定。相机实拍没有测，虚拟机的相机是模拟画面。
- 通知权限：首次拒绝后出现卡片（`show guide: NotificationsOff`），「去开启」打开本应用的通知设置页；连续拒绝两次后再次启动不再弹系统对话框（权限标志为 `USER_SET|USER_FIXED`），设置面板显示「通知权限」行，打开总开关并返回后该行消失。
- 横幅：`alerts_v2` 重要性为 4 时任务通知弹出横幅（SystemUI 日志 `HeadsUpNotificationVisibilityChange(isVisible=true)`）。在通道设置页关闭「在屏幕上弹出」后通道重要性变为 3，回到应用出现横幅引导卡片，文案含「在屏幕上弹出」；调回后卡片自动消失。第二次调低不再出卡片，设置面板显示「通知横幅」行，此时通知重要性为 3，不弹横幅。
- 设置面板：关闭「提醒声音」后任务通知走 `alerts_silent_v2`，仍弹横幅；关闭「后台提醒」后说明文字和「打开 ZCode 系统应用信息」按钮隐藏；该按钮打开的应用信息页在 Android 17 上是 `com.android.settings.spa.SpaActivity`。
- 前台服务：按 Home 后 `ConnectionService` 为前台服务，通知在 `keepalive_v2`、重要性 2；回到应用后服务停止。
- 后台断连提示：在后台调用 `relayClosed()`，回到前台后日志为 `relay closed in background; show reconnect hint` 并显示 Toast。文案超过两行，系统在「允许 ZCode」之后截断（Android 12 起文字 Toast 最多显示两行），文案未改。
- 冷启动 10 次（`am start -W` 的 `TotalTime` 为 1.6–3.8 秒），工具栏全部显示。
- `node tests/oauth-webview.mjs` 的两条断言通过。

release 包另外做了冒烟：安装后无兼容性对话框，相机、相册绑定、设置面板的返回键与点击、前台服务的启停均正常。

没有验证的：华为 JEF-AN00 没有安装 1.0.5，CameraX 1.4.2 和覆盖层的改动没有在该机上实测；Android 12 及以下没有设备。

### 后台断连的排查结论（2026-12-08，华为 JEF-AN00）

未充电时把应用切到后台，连接在 3–15 秒内断开，回到前台后页面自动重连。以下事实来自桌面端日志的 `web-remote-control` 记录、`dumpsys usagestats`、`dumpsys batterystats --history` 和注入页面的定时器探针，各方时间戳相互对齐：

- 断开时刻与切后台或熄屏相隔 3–15 秒，且只出现在未充电时：拔掉 USB 后 8–9 秒断开，插回后 3–8 秒恢复。USB 供电期间切后台 13 分钟以上连接保持。
- 断开期间进程没有执行。页面内每秒触发的定时器在 59 分 49 秒内一次都没有运行，解冻时积压的 socket close 与 online/offline 事件同时到达。同一时段 `document.visibilityState` 保持 `visible`，桌面日志里没有 `hiddenDurationMs`，即移动页没有执行自身的挂起逻辑。
- 系统的处理方式有两种：冻结进程，以及由 `iAwareF[SystemManager]` 直接结束进程（见 `dumpsys activity exit-info` 的 description）。未充电时按 Home 回到桌面，2.7 秒后主进程即被结束（2026-12-08 20:50:28 退后台，20:50:30 结束，退出时 importance=125）。
- 华为「启动管理」中本应用原为「自动管理」开启、「允许后台活动」关闭。该设置不能由应用写入，原因见下文「不能自动打开的原因」。应用卸载后重新安装会把它重置为默认；2026-11-26 23:34 的全新安装（`firstInstallTime`）之后才开始出现本节描述的现象。覆盖安装（`adb install -r`）不会重置，2026-12-08 三次覆盖安装后保持不变。
- 刚安装的应用在「应用信息」里没有耗电统计，「耗电详情」入口为禁用状态，无法从该入口进入「启动管理」。应用有耗电统计后入口恢复可点击，此时 应用信息 → 耗电详情 → 启动管理 直接进入本应用的手动管理面板；此前只能从 设置 → 应用和服务 → 应用启动管理 进入。
- 2026-12-08 21:55 为本应用关闭「自动管理」、单独打开「允许后台活动」后，`dumpsys powergenius -a` 中本应用从 `mSmartOptimizeApps` 移到 `mNeverOptimizeApps`，手动管理面板的读数是三个开关里只有「允许后台活动」开启。随后拔线复测未再断连，见下文「拔线复测」。

`dumpsys battery unplug` 不能模拟真实断电：PowerGenius 的 `DeviceStateService` 仍报告 `UsbConnected=true`，后台连接照常保持。未充电场景只能拔掉 USB 线验证。

**不能自动打开的原因**。「允许后台活动」只能由用户在系统设置里手动打开，应用一侧能做的只有检测和引导：

- 「应用启动管理」页（`com.huawei.systemmanager/.appcontrol.activity.StartupAppControlActivity`）要求 `com.huawei.permission.external_app_settings.USE_COMPONENT`，设置搜索页（`com.android.settings/.Settings$HwSettingsSearchActivity`）要求 `huawei.android.permission.HW_SIGNATURE_OR_SYSTEM`，都是华为签名级权限，`adb shell` 直接打开同样被拒。应用能打开的最近两页是本应用的「应用信息」（`ACTION_APPLICATION_DETAILS_SETTINGS`）和设置首页（`ACTION_SETTINGS`）。
- 请求忽略电池优化（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）在华为上不解决问题。同机的 WePass 已获该项授权（列在 `dumpsys deviceidle whitelist`），仍在 2026-12-07 被强制停止 6 次，每次连前台服务进程一起结束。它的提醒不依赖自身进程存活，是因为另有华为推送通道。

**后台断连提示**。`inject.js` 创建 URL 含 `/remote/ws2` 的 WebSocket 时，除页面自身的回调外另行注册 `open`、`close` 监听，连接存活满 15 秒后关闭才调用 `ZCodeNative.relayClosed()`。页面冷启动时会建立一条中继连接，打开后约 0.45 秒即关闭并重新加载，这是启动流程而不是中断，短于该时长的关闭不上报。`WebScreen.kt` 通过 Activity 生命周期跟踪前后台：连接在后台关闭，或在回到前台 10 秒内关闭（进程解冻后关闭事件可能晚于 `onResume` 送达），记为一次后台中断。「后台提醒」关闭或处于被踢状态时不记。`node tests/background-connection.mjs` 覆盖存活时长过滤、上报、非中继过滤和重复注入。

**后台受限引导**。`service/BackgroundRun.kt` 保存引导状态，`WebScreen.kt` 的 `GuideCard` 是带「去设置」「知道了」的自绘卡片（横幅引导和通知未开启的引导也用它，见「通知横幅」「原生 Android 适配」）。华为设备上后台中断改用这张卡片，其他系统仍用每次进程生命周期一次的 Toast。后台受限的卡片在三种情况下出现：

- 华为首次使用：工作区首次加载后出现一次。此时「耗电详情」多半还不可点击，「去设置」打开设置首页，文案给出 应用和服务 → 应用启动管理 的路径。状态记在 `guide_shown`，卸载重装后重新出现，与被重置的系统设置对应。
- 中继在后台关闭：回到前台时出现，判断方式同上。
- 进程被电源管理结束：进程结束时 WebView 随之消失，收不到关闭事件。下次启动时用 `getHistoricalProcessExitReasons` 读取本包的退出记录，命中后出现卡片。「去设置」打开应用信息，走 耗电详情 → 启动管理。

每次卡片出现都记录时刻，24 小时内不再弹卡片，期间的后台中断只给 Toast；间隔满后若有新的强制结束记录仍会提示。

退出记录的筛选（`BackgroundRun.isPowerKill`）同时要求主进程、reason 为 `USER_REQUESTED`、退出时 importance 低于 `IMPORTANCE_SERVICE`、description 含 `iAware`。这台手机 3675 条退出记录中有 1121 条带 `iAware`，除电源管理整包结束（`SystemManager`、`PowerGenie`）外还有缓存进程清理（`CachedClean`、`CacheEx`、`SmartClean`，退出时 importance=400）和内存不足杀进程（`LowMem`，reason=2）。后两类不代表后台运行受限：用户从最近任务划掉应用后，残留的缓存进程被清理时不应提示。划掉应用本身不产生退出记录，adb 强制停止的记录 description 为 `… by app`，都不命中。`app/src/test/java/com/autosquare/zcode/mobile/service/BackgroundRunTest.kt` 用真实记录覆盖这些情况，运行 `./gradlew.bat testDebugUnitTest`。

2026-12-08 在 JEF-AN00 的 debug 包上逐项验证：

- 冷启动三次：启动时的中继关闭（存活约 0.45 秒）不再被判为后台中断，没有提示。
- 切后台后断网：断网 3 秒内中继连接关闭（存活 18.3 秒），回到前台弹出卡片，「去设置」打开应用信息。
- 冷却期内再次断网：没有卡片，日志走 Toast 分支。
- 强制结束：按 20:50:30 的真实退出记录，下次启动时弹出卡片；点「知道了」后重启不再出现。
- 华为首次引导：三种文案显示完整，「去设置」打开 `com.android.settings/.HWSettings`，关闭后重启不再出现。
- 从最近任务划掉应用：不产生退出记录。

非华为机型的 Toast 分支已在 Android 16 模拟器上验证：切到后台后经远程调试调用 `relayClosed()`，回到前台时日志走 Toast 分支，同一次进程里第二次不再提示；强制停止后重新启动没有卡片。

2026-12-09 在 Android 16 模拟器上核对：退到后台后 `ConnectionService` 进入前台服务，回到前台后停止，没有崩溃。

**拔线复测**。应用已配对时拔掉 USB 线，按 Home 回到桌面等待约 1 分钟，再锁屏 5 分钟以上，最后插回。对照桌面端日志里 `waiting_terminal` 与 `paired` 的时间：亮屏后台与锁屏期间都保持 `paired`，说明未充电场景通过；只有锁屏期间断开，属于系统休眠导致心跳停发，是否在前台服务中持有唤醒锁需要单独评估耗电后决定。

2026-12-08 的复测结果：23:15:04 拔线，23:22:18 插回，共 7 分 14 秒，应用一直在后台。期间亮灭屏三次，最长连续锁屏 4 分 42 秒，系统进入过休眠。进程 pid 自始至终是 3919，没有退出记录，插回后连接保持服务仍是前台服务；桌面端中继状态全程没有离开 `paired`。修复前未充电切后台 3–15 秒即断，对照说明「允许后台活动」消除了冻结和结束进程。

期间页面重连过一次，原因不是系统管控：23:16:02 手机的 Wi-Fi 被关闭、网络切到移动数据，页面在 6 秒内重新认证并配对。网络切换同样会触发「后台断连提示」，这是该提示的已知来源。半小时以上的持续锁屏熄屏没有测过。

**真机回归注意**。`connectedDebugAndroidTest` 在测试结束后会卸载被测应用并清除其数据，包括绑定、登录状态和运行时权限授权。需要保留登录状态的设备上不要运行该任务。

## 依据的关键逆向事实（来自桌面 app.asar，2026-11）

- 扫码内容 = `https://zcode.z.ai/remote/v4?sid=<设备ID>&mid=…&name=…&app_version=…`；
  `sid` 持久化在桌面 `~/.zcode/v2/setting.json` 的 `webRemoteControlRelayV2Device.deviceSid`，稳定不变 → 扫一次即可。
- 桌面 → 手机推送：`POST /api/v1/remote/notification/events`（事件 `task_completed/task_failed/permission_request/elicitation_request/feedback_update`，标题模板 `任务：{title}`），relay 经 ws2 转发给手机页。
- 页面**不用**浏览器 Notification API、不改 title、不震动（asar 全文 0 处）——所以壳内通知只能观察 DOM/页面自身音频，见上表。
- 单配对只允许一个手机页面：同一 sid 在桌面浏览器再开会把 App 踢下线（页面报「重新生成二维码」→ App 弹重扫引导）。

## 构建 / 调试

```bash
# 构建需要 JDK 17–21。本机 Git Bash 无 JAVA_HOME，临时指定已安装的 JDK 21：
JAVA_HOME="C:\Users\<用户名>\.jdks\ms-21.0.13.1" ./gradlew.bat installDebug
```

Android Studio 自带的 JBR 升级到 25 后，Gradle 8.9 内嵌的 Kotlin 无法解析版本号 `25.0.4.1`，构建脚本编译阶段即失败。此时改用 17–21 之间的 JDK，不要修改项目的 Gradle 版本。

- **通知钩子实测**：`chrome://inspect` 远程调试 WebView（debug 构建默认可调试），桌面端跑任务触发真实推送，观察 DOM 与注入脚本命中情况（`adb logcat -s ZCodeWeb` 看 console 转发）。
- **模拟器无相机扫码场景**：可用 `adb shell run-as com.autosquare.zcode.mobile` 直接写 `shared_prefs/zcode_binding.xml` 注入绑定 URL（桌面端二维码旁有「复制链接」按钮）。
- 通知日志：`adb logcat | grep -i notif`；桥接事件走 Notifier（无独立日志），排查时在 `NativeBridge.notify` 加断点。

## 登录与模拟器验证

授权窗口在顶栏下显示加载进度条。主文档或登录所需脚本、样式请求失败时才出现错误提示与「重新加载」。部分网络下载官方 CDN 的入口脚本会出现 HTTP/2 流错误；官方移动页可能在主窗口直接跳转，也可能打开独立授权窗口。两种路径共用 AuthAssets，仅对 z-cdn.chatglm.cn 的公开前端脚本和样式使用 HTTPS 上的 HTTP/1.1，完整读取后交给 WebView。客户端按 HTTP 缓存规则复用资源，读取超时为 30 秒，单次请求上限为 55 秒；失败时回退到 WebView 的网络栈。用户在官方页面确认授权后，客户端关闭授权窗口，主页面继续轮询并保存登录状态。授权过期后可从登录页重新发起。

在已绑定并安装 debug 包的测试模拟器上运行 `node tests/oauth-webview.mjs`，可检查授权返回和重复登录时主页面状态是否保留。测试会重启测试应用。

本机切换 VPN 后若模拟器无法解析域名，可先关闭该 AVD，再运行 `.\scripts\start-emulator.ps1`。脚本使用当前以太网实测可达的 DNS 202.98.18.3。更换网络后可通过 `-DnsServer` 指定新网络可达的 DNS。该选项只对本次模拟器启动生效。

## 已知边界

- **主题跟随系统（重要）**：ZCode 移动页支持深/浅两套主题、跟随系统 `prefers-color-scheme`。
  WebView 的 prefers-color-scheme 继承 App 主题基座——因此 values 用 `Theme.Material.Light.NoActionBar`、
  values-night 用深色基座，状态栏颜色/浅深图标（windowLightStatusBar）同步两套；
  页面、状态栏、窗口背景三者在两种系统模式下均一致（浅色系统=全浅色，深色系统=全深色）。
  坑：主题基座若写死深色，浅色系统用户在 App 里页面会被强制深色（与浏览器行为不一致）。
- **非沉浸式布局（用户要求）**：不用 enableEdgeToEdge，状态栏/导航栏为不透明实底，页面内容从状态栏下方开始——避免页面 header 顶进状态栏重叠。

- **relay 会话粘滞（官方服务端行为）**：配对成功后若手机端异常断开（force-stop/断网），relay 侧旧 terminal 记录未即时清理；短时间内手机重连会触发 `session-conflict` 把桌面端踢下线（桌面日志 `external-relay-kicked`），手机页显示「电脑端离线」。恢复方式=官方引导：桌面端重开「手机扫码连接」面板（waiting_terminal）→ 手机点「重新连接」；若 relay 未清理仍失败，等待数分钟让旧会话超时后重试。调试时避免反复 force-stop。2026-11-18 实测：首次配对/工作区同步/真实推送（mobile-push receipt）/通知铃全链路验证通过。
- WebView 关闭捏合缩放与 overview 总览缩放（页面自带 device-width viewport；App 形态不缩放，防误手势缩小后记忆缩放状态）。
- 白名单外域一律拒绝导航；OAuth 若新增授权域，改 `BindingStore.ALLOWED_SUFFIXES`。
- 相机/麦克风/定位权限页面一律拒绝（扫码用原生 CameraX，不依赖页面权限）。
- 下载文件未处理（DownloadListener 未实现）。
- 前台保活可关（设置 → 后台保活）；关闭后锁屏/后台数分钟进程可能被杀，提醒不保证送达。
