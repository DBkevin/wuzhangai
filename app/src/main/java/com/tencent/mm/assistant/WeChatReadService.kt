package com.tencent.mm.assistant

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.tencent.mm.assistant.R
import com.tencent.mm.assistant.core.ChatMessage
import com.tencent.mm.assistant.core.ChatScreenDetector
import com.tencent.mm.assistant.core.ExtractResult
import com.tencent.mm.assistant.core.PageSnapshot
import com.tencent.mm.assistant.core.ProfileInfo
import com.tencent.mm.assistant.core.ProfilePageReader
import com.tencent.mm.assistant.core.ReadStatus
import com.tencent.mm.assistant.core.ReportGate
import com.tencent.mm.assistant.net.ReadReport
import com.tencent.mm.assistant.overlay.FloatingBallBadge
import com.tencent.mm.assistant.overlay.ProfileContext

/**
 * WP-29 T3：离开微信前台（回桌面/切其它 App）时的纯生命周期判定。
 * 主号与分身切换时绝不允许复用上一账号残留的本人昵称。
 */
object WechatLifecycleRules {
    @Suppress("UNUSED_PARAMETER")
    fun selfNicknameAfterLeavingWechat(last: String?): String? = null
}

/**
 * 只读无障碍服务（业务实现）。
 *
 * ============================ 硬性边界声明 ============================
 * 本类及其调用的所有代码：
 *   * 不向任何节点派发 action（点击/输入/滚动/粘贴一律不调用）
 *   * 不做任何手势注入
 *   * 不注入微信进程、不读微信数据库、不 hook 微信
 *   * 不自动发送任何消息；发送永远由人工在微信内完成
 * 它只做三件事：读当前前台单聊窗口的有限信息 -> 回传中控 -> 交由悬浮窗展示提示。
 * =====================================================================
 *
 * 为什么用"轮询 + 事件"双通道：
 *   在 MIUI/HyperOS 上实测，系统对第三方无障碍服务的 TYPE_WINDOW_* 事件投递不可靠
 *   （服务已绑定、无崩溃、但回调长期不触发）。而节点树本身可读（uiautomator 可导出
 *   完整文本），因此以 2 秒定时轮询为主通道，事件到达时作为加速通道。
 *   两条通道共享最近扫描时间戳与同一 ReportGate，不会重复回传。
 *
 * 性能：每轮 pollOnce / openPanel 只采集一次 [PageSnapshot]，
 * 微信号识别、资料页识别、单聊识别与消息提取全部复用同一份快照。
 */
open class WeChatReadService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gate = ReportGate()

    private var app: AssistantApp? = null

    /** 事件加速通道的合并任务（leading/trailing，最小扫描间隔 1 秒）。 */
    private var pendingExtract: Runnable? = null

    /** 最近一次实际全量扫描时间（周期轮询与事件加速共用）。 */
    private var lastScanAtMs = 0L

    /** 静置观察指纹与连续无变化次数（连续 3 次后轮询退避到 4 秒）。 */
    private var lastScanFingerprint: String? = null
    private var idleRounds = 0

    // ---- WP-27：轻量 peek / 主动展开面板的本地上下文（全部只在内存，离开微信即清空） ----
    /** peek 成功去重签名（仅在成功且非 stale 的回调后提交）。 */
    private var lastPeekSignature: String? = null
    /** 最近一次 peek 尝试签名与时间，失败后按 3 秒最小退避允许重试。 */
    private var lastPeekAttemptSignature: String? = null
    private var lastPeekAttemptAtMs = 0L
    /** peek 请求代次：新 peek 或离屏/切账号后，旧回调直接丢弃。 */
    private var peekRequestSeq = 0L
    private var lastNetworkOk = true
    private var lastProfileInfo: ProfileInfo? = null
    private var lastProfileLinkedTitle: String? = null
    /** 最近一次已调用 onChatSeen 的会话标题（仅首次进入或标题变化时刷新时间戳）。 */
    private var lastLinkedChatTitle: String? = null
    private var lastChatTitle: String? = null
    private var lastChatMessages: List<String> = emptyList()
    private var lastChatReadStatus: ReadStatus = ReadStatus.PARTIAL
    private var lastChatSessionKey: String = ""
    private var lastChatWechatId: String? = null
    /** 最近一次单聊里从顾客（other）气泡读到的手机号（内存瞬态，供资料页兜底匹配）。 */
    private var lastChatPhone: String? = null
    /** lastChatPhone 的来源会话标题；资料页仅标题一致时允许兜底。 */
    private var lastChatPhoneTitle: String? = null
    private val phoneRegex = Regex("""(?<!\d)(1[3-9]\d{9})(?!\d)""")

    /** 最近一次读到的本人（员工）昵称，供上报携带 self_nickname（docs/04 §2.2）。 */
    private var lastSelfNickname: String? = null

    /** 账号代次：切换工作微信号或观测到不同本人昵称时递增，驱动防串号清理。 */
    private var accountEpoch: Long = 0L

    /** 诊断：已输出的事件日志条数（限流，避免刷爆 logcat）。 */
    private var eventLogCount = 0
    /** 一次性结构诊断：微信改版导致 no_container 时只记录前 3 次快照统计。 */
    private var noContainerDiagLeft = 3

    /** 轮询是否已启动。 */
    private var polling = false

    /** T5-P1-1：当前是否处于微信前台（异步响应校验用）。 */
    private var isWechatForeground = false

    /** T5-P1-1：递增请求序号；离屏/页面切换/账号切换/新 open 请求都会递增，过期回调据此丢弃。 */
    private var requestSeq = 0L

    /** 当前前台页面会话键（chat/profile），用于异步响应会话一致性校验。 */
    private var currentForegroundSessionKey: String? = null

    /** rootInActiveWindow 连续为 null 次数：连续 2 次即 fail-closed 离屏清理。 */
    private var consecutiveNullRoots = 0

    /** 缓存的屏幕矩形：仅配置/尺寸变化或定时刷新时重新读取，避免每轮分配。 */
    private val screenRect = Rect()
    private var screenRectValid = false
    private var lastScreenRectRefreshAt = 0L

    private val pollTask = object : Runnable {
        override fun run() {
            if (!polling) return
            try {
                val now = SystemClock.uptimeMillis()
                if (now - lastScanAtMs >= MIN_SCAN_INTERVAL_MS) {
                    pollOnce()
                }
            } catch (t: Throwable) {
                android.util.Log.i("KfReadOnly", "POLL err " + t.javaClass.simpleName)
            }
            if (polling) {
                mainHandler.postDelayed(this, currentPollIntervalMs())
            }
        }
    }

    // ---------------------------------------------------------------- 生命周期

    override fun onServiceConnected() {
        super.onServiceConnected()
        android.util.Log.i("KfReadOnly", "RAW onServiceConnected")
        app = AssistantApp.from(this)
        android.util.Log.i("KfReadOnly", "RAW app=" + (app != null))
        app?.logger?.event("service_connected")
        // WP-27：员工点击悬浮球时，按当前页（资料页/单聊）发起一次 open 请求并展开面板。
        app?.overlay?.setOnBallClick { openPanel() }
        // 前台服务保活：避免 MIUI/HyperOS 冻结本进程导致轮询停止
        KeepAliveService.start(this)
        screenRectValid = false
        consecutiveNullRoots = 0
        startPolling()
        android.util.Log.i("KfReadOnly", "RAW polling started")
        // 伪装相关的 serviceInfo 改写放在子类入口类中完成（见 SelectToSpeakService）。
    }

    override fun onInterrupt() {
        cancelPending()
        onLeaveWechat()
        val application = app ?: AssistantApp.global
        application?.overlay?.hideAll()
        application?.centerClient?.cancelPendingReads()
        application?.centerClient?.clearReadCache()
        application?.profileLinker?.reset()
        application?.wechatIdByTitle?.clear()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        polling = false
        mainHandler.removeCallbacks(pollTask)
        cancelPending()
        onLeaveWechat()
        val application = app ?: AssistantApp.global
        application?.overlay?.hideAll()
        application?.centerClient?.cancelPendingReads()
        application?.centerClient?.clearReadCache()
        application?.profileLinker?.reset()
        application?.wechatIdByTitle?.clear()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        polling = false
        mainHandler.removeCallbacks(pollTask)
        cancelPending()
        onLeaveWechat()
        val application = app ?: AssistantApp.global
        // 释放悬浮球点击回调，避免服务销毁后仍持有本实例引用。
        application?.overlay?.setOnBallClick(null)
        application?.overlay?.hideAll()
        application?.centerClient?.cancelPendingReads()
        application?.centerClient?.clearReadCache()
        application?.profileLinker?.reset()
        application?.wechatIdByTitle?.clear()
        KeepAliveService.stop(this)
        app = null
        super.onDestroy()
    }

    /**
     * T5-P0-1：离开微信前台的唯一清理入口（幂等）。
     * 清空全部内存会话快照、资料页绑定、标题映射、本人昵称，取消在途读请求，并收起全部悬浮窗。
     */
    private fun onLeaveWechat() {
        val application = app ?: AssistantApp.global
        // 幂等：已离屏/从未进入微信前台时不重复刷状态与 UI 操作。
        if (!isWechatForeground) return
        isWechatForeground = false
        requestSeq++
        consecutiveNullRoots = 0
        clearSessionMemory()
        idleRounds = 0
        lastScanFingerprint = null
        application?.centerClient?.cancelPendingReads()
        application?.centerClient?.clearReadCache()
        application?.profileLinker?.reset()
        application?.wechatIdByTitle?.clear()
        application?.overlay?.setWechatForeground(false)
        application?.overlay?.hideAll()
        application?.logger?.event("leave_wechat")
    }

    /** 清空全部会话级内存状态（账号切换 / 离屏 / 离开支持页面共用）。 */
    private fun clearSessionMemory() {
        gate.reset()
        lastPeekSignature = null
        lastPeekAttemptSignature = null
        lastPeekAttemptAtMs = 0L
        peekRequestSeq++
        lastProfileInfo = null
        lastProfileLinkedTitle = null
        lastLinkedChatTitle = null
        lastChatTitle = null
        lastChatMessages = emptyList()
        lastChatReadStatus = ReadStatus.PARTIAL
        lastChatSessionKey = ""
        lastChatWechatId = null
        lastChatPhone = null
        lastChatPhoneTitle = null
        lastSelfNickname = WechatLifecycleRules.selfNicknameAfterLeavingWechat(lastSelfNickname)
        currentForegroundSessionKey = null
    }

    /**
     * 双开/分身切换（微信号变化或本人昵称变化）的统一清理入口：
     * 递增代次、取消在途读请求、清空会话/映射/绑定/去重签名，并收起悬浮窗。
     */
    private fun onAccountChanged(application: AssistantApp) {
        accountEpoch++
        requestSeq++
        consecutiveNullRoots = 0
        clearSessionMemory()
        idleRounds = 0
        lastScanFingerprint = null
        application.centerClient.cancelPendingReads()
        application.centerClient.clearReadCache()
        application.wechatIdByTitle.clear()
        application.profileLinker.reset()
        application.overlay.hideAll()
        if (isWechatForeground) {
            application.overlay.setWechatForeground(true)
            application.overlay.showBall(lastNetworkOk)
        }
        application.logger.event("account_changed")
    }

    // ---------------------------------------------------------------- 轮询主通道

    private fun startPolling() {
        if (polling) return
        polling = true
        mainHandler.postDelayed(pollTask, POLL_INTERVAL_MS)
    }

    private fun currentPollIntervalMs(): Long =
        if (idleRounds >= IDLE_BACKOFF_ROUNDS) IDLE_POLL_INTERVAL_MS else POLL_INTERVAL_MS

    private fun recordScanObservation(key: String) {
        if (key != lastScanFingerprint) {
            lastScanFingerprint = key
            idleRounds = 0
        } else if (idleRounds < IDLE_BACKOFF_ROUNDS) {
            idleRounds++
        }
    }

    private fun pollOnce() {
        lastScanAtMs = SystemClock.uptimeMillis()
        val application = app ?: run {
            android.util.Log.i("KfReadOnly", "POLL app_null")
            return
        }
        if (!isScreenInteractive()) {
            android.util.Log.i("KfReadOnly", "POLL screen_off")
            consecutiveNullRoots = 0
            // 熄屏/锁屏不再是可操作前台：与离开微信同样清空内存快照并收起悬浮窗。
            onLeaveWechat()
            recordScanObservation("screen_off")
            return
        }

        val root = safeRoot()
        if (root == null) {
            consecutiveNullRoots++
            if (consecutiveNullRoots >= NULL_ROOT_FAIL_CLOSED_THRESHOLD) {
                android.util.Log.i("KfReadOnly", "POLL root_null fail_closed")
                // 连续 2 次拿不到根节点：fail-closed，清内存并收起悬浮窗，绝不无限期残留旧快照。
                onLeaveWechat()
            }
            recordScanObservation("root_null")
            return
        }
        consecutiveNullRoots = 0

        // 单遍快照：整轮只采集一次，后续微信号/资料页/单聊识别全部复用同一快照。
        val snapshot = try {
            PageSnapshot.fromAccessibilityRoot(root, currentScreenRect())
        } catch (_: Throwable) {
            null
        }
        if (snapshot == null) {
            recordScanObservation("snapshot_null")
            return
        }
        if (!isWechatSnapshot(snapshot)) {
            // 非微信前台：T5-P0-1 唯一清理入口，清空全部内存快照并收起面板与悬浮球。
            onLeaveWechat()
            recordScanObservation("not_wechat")
            return
        }
        // 临时诊断：确认 WeChat 8.0.81 的根节点是否被标记为敏感数据。
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                android.util.Log.i("KfReadOnly", "SNAP rootSensitive=" + root.isAccessibilityDataSensitive)
            }
        } catch (_: Throwable) {}
        try {
            android.util.Log.i(
                "KfReadOnly",
                "SNAP rootFlags important=" + root.isImportantForAccessibility +
                    " visible=" + root.isVisibleToUser +
                    " focusable=" + root.isFocusable +
                    " windowId=" + root.windowId +
                    " pkg=" + (root.packageName?.toString() ?: "-") +
                    " cls=" + shortClass(root.className?.toString()) +
                    " cc=" + root.childCount,
            )
        } catch (_: Throwable) {}

        isWechatForeground = true
        application.overlay.setWechatForeground(true)

        // 1. 双开防串号（docs/04 §2.2）：每次经过「我」页都允许动态刷新活跃微信号，无节流。
        maybeCaptureWechatId(snapshot)
        syncActiveAccount(application)
        // 微信前台常驻悬浮球（含健康指示灯）。
        application.overlay.showBall(lastNetworkOk)

        // 2. 资料页优先：人工点头像进入资料页时，读微信号并上报（不点击、不跳转）。
        if (application.settings.profileReadEnabled && !ChatScreenDetector.hasInputBar(snapshot)) {
            val profile = try {
                ProfilePageReader.find(snapshot)
            } catch (_: Throwable) {
                null
            }
            if (profile != null) {
                handleProfilePage(profile)
                recordScanObservation(profileObservationKey(application, profile))
                return
            }
        }

        // 3. 单聊识别与消息提取：直接复用同一快照，并从结果取 selfNickname（不再额外整树遍历）。
        recordScanObservation(extractAndDispatch(application, snapshot))
    }

    /**
     * 处理个人资料页：只读昵称与微信号，回传中控，由中控决定展示什么提示。
     *
     * 触发方式：**人工**在微信里点头像进入资料页。本服务不点击、不跳转、不返回。
     */
    private fun handleProfilePage(profile: ProfileInfo) {
        val application = app ?: return
        val prepared = applyProfileState(application, profile)
        val wechatId = profile.wechatId
        val nickname = profile.nickname

        application.logger.event(
            "profile id_len=" + (wechatId?.length ?: -1) +
                " nick_len=" + (nickname?.length ?: -1) +
                " linked=" + (prepared.linkedTitle != null),
        )

        // WP-27：资料页只发轻量 peek（不自动展开大面板）。
        peekIfNeeded(
            pageType = ReadReport.PAGE_PROFILE,
            title = prepared.linkedTitle ?: nickname,
            wechatId = wechatId,
            messages = emptyList(),
            readStatus = if (wechatId != null) ReadStatus.FULL else ReadStatus.PARTIAL,
            sessionKey = prepared.sessionKey,
            profile = profile,
            linkedTitle = prepared.linkedTitle,
            customerMessages = emptyList(),
            fallbackChatPhone = prepared.fallbackChatPhone,
        )
    }

    private data class PreparedProfile(
        val sessionKey: String,
        val linkedTitle: String?,
        val fallbackChatPhone: String?,
    )

    /**
     * 更新资料页会话状态。
     *
     * 资料页稳定性校验：只有同一资料页（微信号/昵称稳定一致）持续停留时才复用已有来源绑定；
     * 资料页切换时消费并校验 ProfileLinker 来源标题（必须与当前单聊标题一致），
     * 否则清空旧绑定，绝不把上一客户资料页的会话绑到新资料页。
     */
    private fun applyProfileState(application: AssistantApp, profile: ProfileInfo): PreparedProfile {
        val wechatId = profile.wechatId
        val nickname = profile.nickname
        val sessionKey = "profile:" + (wechatId ?: nickname ?: "unknown")
        val now = System.currentTimeMillis()
        val sameStableProfile = isSameStableProfile(lastProfileInfo, profile)
        val linkedTitle: String?
        if (sameStableProfile) {
            // 同一资料页稳定停留：复用绑定，不重复消费 ProfileLinker / 不跨页刷新。
            linkedTitle = lastProfileLinkedTitle
            if (linkedTitle != null && !wechatId.isNullOrBlank()) {
                putWechatIdByTitle(application, linkedTitle, wechatId)
            }
        } else {
            lastProfileLinkedTitle = null
            val candidate = application.profileLinker.sourceTitleFor(now)
            val validated = candidate?.takeIf { it == lastChatTitle }
            if (validated != null) {
                // 稳定性校验通过：消费绑定，防止后续资料页重复认领同一会话。
                application.profileLinker.consumeSourceTitle(now)
                if (!wechatId.isNullOrBlank()) {
                    putWechatIdByTitle(application, validated, wechatId)
                }
            } else if (candidate != null) {
                // 来源标题与当前单聊上下文不一致：清空旧绑定，绝不跨客户串绑。
                application.profileLinker.reset()
            }
            linkedTitle = validated
            lastProfileLinkedTitle = validated
        }

        if (currentForegroundSessionKey != sessionKey) {
            currentForegroundSessionKey = sessionKey
            requestSeq++
        }
        application.overlay.collapseIfContextChanged("profile", sessionKey)

        // 资料页不是单聊页：清空旧聊天快照与本人昵称，避免切页/双开残留。
        lastChatTitle = null
        lastChatMessages = emptyList()
        lastChatReadStatus = ReadStatus.PARTIAL
        lastChatSessionKey = ""
        lastChatWechatId = null
        lastSelfNickname = null
        lastLinkedChatTitle = null
        lastProfileInfo = profile
        lastProfileLinkedTitle = linkedTitle
        // lastChatPhone 仅在来源标题完全一致时兜底，否则绝不跨客户携带。
        val fallbackChatPhone = if (linkedTitle != null && linkedTitle == lastChatPhoneTitle) {
            lastChatPhone
        } else {
            null
        }
        syncActiveAccount(application)

        // WP-26/27：把资料页上下文交给悬浮窗，员工点「一键建入岚时」时随 feedback 回传。
        application.overlay.rememberProfileContext(
            ProfileContext(
                contactWechatId = wechatId,
                profileNickname = nickname,
                linkedTitle = linkedTitle,
                profileTags = profile.tags,
                profileRegion = profile.region,
                phone = profile.phones.firstOrNull() ?: fallbackChatPhone,
                sessionKey = sessionKey,
            ),
        )
        return PreparedProfile(sessionKey, linkedTitle, fallbackChatPhone)
    }

    /** 同一资料页稳定延续判定：微信号冲突直接否定；否则至少一项稳定标识一致。 */
    private fun isSameStableProfile(previous: ProfileInfo?, current: ProfileInfo): Boolean {
        if (previous == null) return false
        val prevId = previous.wechatId?.takeIf { it.isNotBlank() }
        val curId = current.wechatId?.takeIf { it.isNotBlank() }
        if (prevId != null && curId != null) return prevId == curId
        val prevNick = previous.nickname?.takeIf { it.isNotBlank() }
        val curNick = current.nickname?.takeIf { it.isNotBlank() }
        if (prevNick != null && curNick != null) return prevNick == curNick
        return false
    }

    /**
     * 判断当前快照根节点是否属于微信。
     *
     * 为什么不能只看 packageName：
     *   微信对第三方无障碍服务混淆节点树，rootInActiveWindow.packageName 实测会返回 null，
     *   直接比较包名会导致永远判定"不是微信"。
     * 兜底判据：直接读取已采集快照节点的 viewId 前缀（不再二次遍历 AccessibilityNodeInfo）。
     */
    private fun isWechatSnapshot(snapshot: PageSnapshot): Boolean {
        val pkg = snapshot.rootPackageName
        if (pkg == ChatScreenDetector.WECHAT_PACKAGE) return true
        if (!pkg.isNullOrEmpty()) {
            // 明确是别的应用，直接否定，避免误读其他 App 内容。
            return false
        }
        // packageName 为 null（被混淆）：用快照节点 ID 前缀佐证。
        for (node in snapshot.nodes) {
            val id = node.viewId
            if (id != null && id.startsWith(WECHAT_VIEW_ID_PREFIX)) return true
        }
        return false
    }

    private fun isScreenInteractive(): Boolean {
        return try {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) {
                return false
            }
            // 锁屏亮屏（keyguard 未解锁）同样视为不可交互，立即离屏清理。
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km != null && km.isKeyguardLocked) {
                return false
            }
            true
        } catch (_: Throwable) {
            true
        }
    }

    // ---------------------------------------------------------------- 事件加速通道

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }

        // 事件包名是可靠的（微信混淆的是节点树，不是事件包名）。
        val eventPackage = event.packageName?.toString()
        if (eventPackage != ChatScreenDetector.WECHAT_PACKAGE) return

        if (eventLogCount < MAX_EVENT_LOGS) {
            eventLogCount++
            app?.logger?.event("evt t=" + eventType + " pkg=" + eventPackage)
            if (eventLogCount <= 5) {
                try {
                    val src = event.source
                    val textLens = event.text?.joinToString(",") { it?.length?.toString() ?: "-" } ?: "-"
                    val sensitive = if (android.os.Build.VERSION.SDK_INT >= 34) {
                        event.isAccessibilityDataSensitive.toString()
                    } else "-"
                    val sb = Rect()
                    try { src?.getBoundsInScreen(sb) } catch (_: Throwable) {}
                    val srcTree = if (src != null && src.childCount > 0) {
                        try {
                            val s = PageSnapshot.fromAccessibilityRoot(src, currentScreenRect(), maxNodes = 80)
                            " n=${s.nodes.size} trunc=${s.truncated} maxD=${s.nodes.maxOfOrNull { it.depth } ?: -1}" +
                                " vis=${s.nodes.count { it.isVisibleToUser }} cc2=${s.nodes.count { it.childCount >= 2 }}"
                        } catch (_: Throwable) { " fail" }
                    } else ""
                    android.util.Log.i(
                        "KfReadOnly",
                        "SNAP evt sensitive=$sensitive textCount=${event.text?.size ?: 0} textLens=$textLens" +
                            " change=${event.contentChangeTypes} srcCc=${src?.childCount ?: -1}" +
                            " srcCls=${shortClass(src?.className?.toString())} srcVis=${src?.isVisibleToUser ?: false}" +
                            " srcWid=${src?.windowId ?: -1} srcTxtLen=${src?.text?.length ?: -1}" +
                            " srcDescLen=${src?.contentDescription?.length ?: -1}" +
                            " srcB=${sb.left},${sb.top},${sb.right},${sb.bottom} srcTree=$srcTree",
                    )
                } catch (_: Throwable) {
                    android.util.Log.i("KfReadOnly", "SNAP evt diag_failed")
                }
            }
        }

        // 收到新事件：立刻退出空闲退避，恢复 2 秒轮询节拍。
        idleRounds = 0
        lastScanFingerprint = null
        if (polling) {
            mainHandler.removeCallbacks(pollTask)
            mainHandler.postDelayed(pollTask, currentPollIntervalMs())
        }

        // 事件只作为"加速器"：leading/trailing 合并，最小全量扫描间隔 1 秒。
        scheduleExtraction()
    }

    /**
     * leading/trailing 合并调度：
     *  * 距上次扫描 >= 1000ms 时立即 leading 扫描；
     *  * 窗口内的连续事件合并为一个 trailing 扫描（避免持续打字饿死）；
     *  * 与周期轮询共享 lastScanAtMs，避免叠加重复扫描。
     */
    private fun scheduleExtraction() {
        if (pendingExtract != null) return
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastScanAtMs
        val delay = if (elapsed >= MIN_SCAN_INTERVAL_MS) 0L else MIN_SCAN_INTERVAL_MS - elapsed
        val task = Runnable {
            pendingExtract = null
            try {
                // 与周期轮询共享 lastScanAtMs：若窗口内已有全量扫描，则直接合并跳过。
                if (SystemClock.uptimeMillis() - lastScanAtMs >= MIN_SCAN_INTERVAL_MS) {
                    pollOnce()
                }
            } catch (_: Throwable) {
                // ignore
            }
        }
        pendingExtract = task
        if (delay <= 0L) {
            mainHandler.post(task)
        } else {
            mainHandler.postDelayed(task, delay)
        }
    }

    private fun cancelPending() {
        pendingExtract?.let { mainHandler.removeCallbacks(it) }
        pendingExtract = null
    }

    // ---------------------------------------------------------------- 提取与回传

    private data class ChatPayload(
        val title: String?,
        val messages: List<String>,
        val structured: List<ChatMessage>,
        val readStatus: ReadStatus,
        val sessionKey: String,
        val selfNickname: String?,
    )

    private fun payloadOf(result: ExtractResult): ChatPayload? = when (result) {
        is ExtractResult.Success -> ChatPayload(
            title = result.title,
            messages = result.recentMessages,
            structured = result.messages,
            readStatus = ReadStatus.FULL,
            sessionKey = result.sessionKey,
            selfNickname = result.selfNickname,
        )
        is ExtractResult.TitleUnreadable -> ChatPayload(
            title = null,
            messages = result.recentMessages,
            structured = result.messages,
            readStatus = ReadStatus.PARTIAL,
            sessionKey = result.sessionKey,
            selfNickname = result.selfNickname,
        )
        is ExtractResult.MessagesObfuscated -> ChatPayload(
            title = result.title,
            messages = emptyList(),
            structured = emptyList(),
            readStatus = ReadStatus.PARTIAL,
            sessionKey = result.sessionKey,
            selfNickname = result.selfNickname,
        )
        is ExtractResult.NotSingleChat -> null
    }

    private fun extractAndDispatch(application: AssistantApp, snapshot: PageSnapshot): String {
        val maxMessages = application.settings.maxMessages
        val result = try {
            ChatScreenDetector.detect(snapshot, maxMessages)
        } catch (_: Throwable) {
            // 任何解析异常都不得冒泡（微信版本更新可能改布局）。
            application.logger.skipped("extract_exception")
            return "extract_exception"
        }

        // 诊断：只记录结果分类与长度，不记录任何聊天文本。
        application.logger.event(
            "detect " + when (result) {
                is ExtractResult.NotSingleChat -> "skip:" + result.reason
                is ExtractResult.TitleUnreadable -> "title_null msgs=" + result.recentMessages.size
                is ExtractResult.MessagesObfuscated -> "obfuscated title_len=" + result.title.length
                is ExtractResult.Success ->
                    "ok title_len=" + result.title.length + " msgs=" + result.recentMessages.size
            },
        )

        if (result is ExtractResult.NotSingleChat) {
            if (result.reason == "no_container") {
                logNoContainerSnapshot(snapshot)
            }
            handleNotSingleChat(application)
            return "not_single|${result.reason}"
        }
        val payload = payloadOf(result) ?: return "unknown"
        applyChat(application, payload)
        return chatObservationKey(application, payload)
    }

    /**
     * 临时诊断：仅记录节点数量、类名、坐标、子节点数、可见性等结构数据，
     * 绝不记录 text/contentDescription 原文。no_container 时最多记录 3 次。
     */
    private fun logNoContainerSnapshot(snapshot: PageSnapshot) {
        if (noContainerDiagLeft <= 0) return
        noContainerDiagLeft--
        try {
            val nodes = snapshot.nodes
            var visible = 0
            var child2 = 0
            var tall = 0
            val minHeight = (snapshot.height * 0.35f).toInt()
            var maxDepth = 0
            for (n in nodes) {
                if (n.isVisibleToUser) visible++
                if (n.childCount >= 2) child2++
                if (n.height >= minHeight) tall++
                if (n.depth > maxDepth) maxDepth = n.depth
            }
            val head = "SNAP no_container n=" + nodes.size + " trunc=" + snapshot.truncated +
                " screen=" + snapshot.screenLeft + "," + snapshot.screenTop + "-" +
                snapshot.screenRight + "," + snapshot.screenBottom +
                " vis=" + visible + " cc2=" + child2 + " tall=" + tall + " maxDepth=" + maxDepth
            android.util.Log.i("KfReadOnly", head)
            val roots = nodes.firstOrNull()
            if (roots != null) {
                android.util.Log.i(
                    "KfReadOnly",
                    "SNAP root cls=" + shortClass(roots.className) + " cc=" + roots.childCount +
                        " b=" + roots.left + "," + roots.top + "," + roots.right + "," + roots.bottom +
                        " vis=" + roots.isVisibleToUser + " depth=" + roots.depth,
                )
            }
            if (noContainerDiagLeft == 2) {
                logWindowListDiagnostic()
            }
            val byHeight = nodes.sortedByDescending { it.height }.take(12)
            for (n in byHeight) {
                android.util.Log.i(
                    "KfReadOnly",
                    "SNAP tall i=" + n.index + " d=" + n.depth + " cls=" + shortClass(n.className) +
                        " cc=" + n.childCount + " b=" + n.left + "," + n.top + "," + n.right + "," + n.bottom +
                        " vis=" + (if (n.isVisibleToUser) 1 else 0) +
                        " textLen=" + (n.text?.length ?: -1) + " descLen=" + (n.contentDescription?.length ?: -1),
                )
            }
            val byChildren = nodes.sortedByDescending { it.childCount }.take(8)
            for (n in byChildren) {
                android.util.Log.i(
                    "KfReadOnly",
                    "SNAP kid i=" + n.index + " d=" + n.depth + " cls=" + shortClass(n.className) +
                        " cc=" + n.childCount + " b=" + n.left + "," + n.top + "," + n.right + "," + n.bottom +
                        " vis=" + (if (n.isVisibleToUser) 1 else 0),
                )
            }
        } catch (_: Throwable) {
            android.util.Log.i("KfReadOnly", "SNAP log_failed")
        }
    }

    /** 临时诊断：记录无障碍窗口列表及每个窗口根节点的结构，不记录任何文本/标题。 */
    private fun logWindowListDiagnostic() {
        try {
            val ws = this.windows
            android.util.Log.i("KfReadOnly", "SNAP windows count=" + (ws?.size ?: -1))
            if (ws == null) return
            for ((idx, w) in ws.withIndex()) {
                val r = try { w.root } catch (_: Throwable) { null }
                var titleLen = -1
                try { titleLen = w.title?.length ?: -1 } catch (_: Throwable) {}
                val head = "SNAP win idx=$idx id=${w.id} type=${w.type} active=${w.isActive} focused=${w.isFocused}" +
                    " layer=${w.layer} rootNull=${r == null} titleLen=$titleLen"
                android.util.Log.i("KfReadOnly", head)
                if (r != null) {
                    val b = try {
                        val rect = Rect(); r.getBoundsInScreen(rect); rect
                    } catch (_: Throwable) { null }
                    val pkg = try { r.packageName?.toString() ?: "-" } catch (_: Throwable) { "-" }
                    val cc = try { r.childCount } catch (_: Throwable) { -1 }
                    val vis = try { r.isVisibleToUser } catch (_: Throwable) { false }
                    android.util.Log.i(
                        "KfReadOnly",
                        "SNAP winroot idx=$idx cls=${shortClass(try { r.className?.toString() } catch (_: Throwable) { null })}" +
                            " cc=$cc pkg=$pkg vis=$vis b=${b?.left},${b?.top},${b?.right},${b?.bottom}",
                    )
                    if (cc > 0) {
                        try {
                            val s = PageSnapshot.fromAccessibilityRoot(r, currentScreenRect(), maxNodes = 120)
                            android.util.Log.i(
                                "KfReadOnly",
                                "SNAP winpeek idx=$idx nodes=${s.nodes.size} trunc=${s.truncated} maxDepth=" +
                                    (s.nodes.maxOfOrNull { it.depth } ?: -1) +
                                    " visible=${s.nodes.count { it.isVisibleToUser }} cc2=${s.nodes.count { it.childCount >= 2 }}",
                            )
                        } catch (_: Throwable) {
                            android.util.Log.i("KfReadOnly", "SNAP winpeek idx=$idx failed")
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            android.util.Log.i("KfReadOnly", "SNAP windows failed")
        }
    }

    private fun shortClass(name: String?): String {
        if (name.isNullOrBlank()) return "-"
        val s = name.substringAfterLast('.')
        return if (s.length > 28) s.substring(0, 28) else s
    }

    /**
     * 离开受支持页面（群聊/公众号/聊天列表/我页等）的统一页面清理：
     * 清空会话快照、重置 ProfileLinker、收起残留面板与角标（保留悬浮球）。
     */
    private fun handleNotSingleChat(application: AssistantApp) {
        val hadSession = currentForegroundSessionKey != null
        clearSessionMemory()
        application.profileLinker.reset()
        if (hadSession) requestSeq++
        syncActiveAccount(application)
        // WP-28：退回微信列表/通讯录/发现/我等页面，立即收起残留面板与角标。
        application.overlay.onLeaveSupportedPage(lastNetworkOk)
    }

    private fun applyChat(application: AssistantApp, payload: ChatPayload) {
        applySelfNickname(application, payload.selfNickname)
        val applied = applyChatState(application, payload)
        syncActiveAccount(application)
        peekIfNeeded(
            pageType = ReadReport.PAGE_CHAT,
            title = payload.title,
            wechatId = applied.knownWechatId,
            messages = payload.messages,
            readStatus = payload.readStatus,
            sessionKey = payload.sessionKey,
            profile = null,
            linkedTitle = null,
            customerMessages = applied.customerMessages,
            fallbackChatPhone = null,
        )
    }

    private data class AppliedChat(
        val knownWechatId: String?,
        val customerMessages: List<String>,
    )

    /** 用本次快照的 payload 更新单聊状态（绝不回退上一会话字段）。 */
    private fun applyChatState(application: AssistantApp, payload: ChatPayload): AppliedChat {
        val sessionChanged = currentForegroundSessionKey != payload.sessionKey
        if (sessionChanged) {
            currentForegroundSessionKey = payload.sessionKey
            requestSeq++
        }
        application.overlay.collapseIfContextChanged("chat", payload.sessionKey)
        lastProfileInfo = null
        lastProfileLinkedTitle = null
        lastChatTitle = payload.title
        lastChatMessages = payload.messages
        lastChatReadStatus = payload.readStatus
        lastChatSessionKey = payload.sessionKey
        // 仅扫描 sender=other 的顾客气泡，绝不把客服自己发的手机号当客户号。
        val customerMessages = payload.structured
            .filter { it.sender == "other" }
            .map { it.text }
        lastChatPhone = extractPhone(customerMessages).takeIf { it.isNotBlank() }
        lastChatPhoneTitle = if (lastChatPhone != null) payload.title else null
        val knownWechatId = payload.title?.let { application.wechatIdByTitle[it] }
        lastChatWechatId = knownWechatId
        recordChatSeenIfNeeded(application, payload.title, sessionChanged)
        return AppliedChat(knownWechatId, customerMessages)
    }

    /**
     * 仅在会话首次进入或标题变化时记录 ProfileLinker（避免每 2 秒刷新时间戳）。
     */
    private fun recordChatSeenIfNeeded(application: AssistantApp, title: String?, sessionChanged: Boolean) {
        if (title.isNullOrBlank()) return
        if (!sessionChanged && lastLinkedChatTitle == title) return
        application.profileLinker.onChatSeen(title, System.currentTimeMillis())
        lastLinkedChatTitle = title
    }

    /**
     * 统一处理单聊页观测到的 selfNickname：
     *  * 缺失 -> 立即置 null，绝不沿用上一账号昵称；
     *  * 非空且与已知非空昵称不同 -> 触发 onAccountChanged() 防串号清理。
     */
    private fun applySelfNickname(application: AssistantApp, observed: String?) {
        val normalized = observed?.takeIf { it.isNotBlank() }
        if (normalized == null) {
            lastSelfNickname = null
            syncActiveAccount(application)
            return
        }
        val previous = lastSelfNickname
        if (previous != null && previous != normalized) {
            onAccountChanged(application)
            application.logger.event("self_nickname_account_switch")
        }
        lastSelfNickname = normalized
        if (previous != normalized) {
            application.logger.event("self_nickname_refreshed")
        }
        syncActiveAccount(application)
    }

    /**
     * WP-27 轻量 peek：仅在「会话/资料页切换」或「内容/手机号变化」时发 1 次，
     * 只更新悬浮球角标，绝不自动展开面板遮挡聊天界面。
     */
    private fun peekIfNeeded(
        pageType: String,
        title: String?,
        wechatId: String?,
        messages: List<String>,
        readStatus: ReadStatus,
        sessionKey: String,
        profile: ProfileInfo?,
        linkedTitle: String?,
        customerMessages: List<String>,
        fallbackChatPhone: String?,
    ) {
        val application = app ?: return
        // 手机号提取：资料页优先电话栏；否则仅扫描顾客（other）消息，绝不扫描客服自己气泡。
        val phone = (
            profile?.phones?.firstOrNull()
                ?: fallbackChatPhone
                ?: extractPhone(customerMessages)
            ).orEmpty()
        val lastMsgHash = (messages.lastOrNull() ?: "").hashCode().toString(16)
        val signature = buildString {
            append(accountEpoch).append('|')
            append(pageType).append('|')
            append(wechatId ?: title ?: sessionKey).append('|')
            append(phone).append('|')
            append(messages.size).append('|')
            append(lastMsgHash)
        }
        if (signature == lastPeekSignature) return
        val now = System.currentTimeMillis()
        if (signature == lastPeekAttemptSignature &&
            now >= lastPeekAttemptAtMs &&
            now - lastPeekAttemptAtMs < PEEK_RETRY_BACKOFF_MS
        ) {
            return
        }
        lastPeekAttemptSignature = signature
        lastPeekAttemptAtMs = now
        val epochSnapshot = accountEpoch
        val seqSnapshot = requestSeq
        val peekToken = ++peekRequestSeq

        val report = ReadReport(
            serviceAccountId = application.settings.serviceAccountId,
            deviceId = application.settings.deviceId,
            title = title,
            // 轻量：只为角标判定携带识别到的手机号，不回传聊天原文。
            recentMessages = if (phone.isNotEmpty()) listOf("手机号 $phone") else emptyList(),
            readStatus = readStatus.wireValue,
            ts = now,
            sessionKey = sessionKey,
            pageType = pageType,
            contactWechatId = wechatId,
            linkedTitle = linkedTitle,
            profileNickname = profile?.nickname,
            identityKey = wechatId ?: title ?: profile?.nickname,
            wechatId = application.settings.cachedWechatId.ifBlank { null },
            selfNickname = lastSelfNickname,
            profileTags = profile?.tags ?: emptyList(),
            profileRegion = profile?.region,
            // WP-28：把资料页电话/描述栏读到的手机号一并回传，供中控实时查重。
            contactPhone = phone.takeIf { it.isNotEmpty() },
            mode = "peek",
        )
        application.centerClient.report(report) { response ->
            mainHandler.post {
                if (peekToken != peekRequestSeq ||
                    !isWechatForeground ||
                    seqSnapshot != requestSeq ||
                    epochSnapshot != accountEpoch ||
                    currentForegroundSessionKey != sessionKey
                ) {
                    application.logger.event("peek_response_stale")
                    return@post
                }
                lastNetworkOk = response != null
                application.overlay.showBall(lastNetworkOk)
                // 仅在非 stale 且 response != null 的成功回调后提交去重签名；
                // 失败不锁死，按 3 秒最小退避间隔允许重试。
                if (response != null) {
                    lastPeekSignature = signature
                }
                application.overlay.updateBadge(response?.badge, lastNetworkOk)
            }
        }
    }

    /** 员工主动点击悬浮球：按当前页发一次完整 open 请求并展开场景化二级面板。 */
    private fun openPanel() {
        val application = app ?: return
        // WP-28：再次点球 = 收起当前面板（开闭切换）。
        if (application.overlay.isPanelVisible()) {
            application.overlay.collapsePanel()
            return
        }
        val root = safeRoot()
        if (root == null) {
            onLeaveWechat()
            return
        }
        // 单遍快照：openPanel 同样只采集一次，后续资料页/单聊识别全部复用。
        val snapshot = try {
            PageSnapshot.fromAccessibilityRoot(root, currentScreenRect())
        } catch (_: Throwable) {
            null
        }
        if (snapshot == null) return
        if (!isWechatSnapshot(snapshot)) {
            onLeaveWechat()
            return
        }

        isWechatForeground = true
        application.overlay.setWechatForeground(true)
        maybeCaptureWechatId(snapshot)
        syncActiveAccount(application)

        if (application.settings.profileReadEnabled && !ChatScreenDetector.hasInputBar(snapshot)) {
            val profile = try {
                ProfilePageReader.find(snapshot)
            } catch (_: Throwable) {
                null
            }
            if (profile != null) {
                val prepared = applyProfileState(application, profile)
                val title = prepared.linkedTitle ?: profile.nickname
                val report = ReadReport(
                    serviceAccountId = application.settings.serviceAccountId,
                    deviceId = application.settings.deviceId,
                    title = title,
                    recentMessages = emptyList(),
                    readStatus = if (profile.wechatId != null) ReadStatus.FULL.wireValue else ReadStatus.PARTIAL.wireValue,
                    ts = System.currentTimeMillis(),
                    sessionKey = prepared.sessionKey,
                    pageType = ReadReport.PAGE_PROFILE,
                    contactWechatId = profile.wechatId,
                    linkedTitle = prepared.linkedTitle,
                    profileNickname = profile.nickname,
                    identityKey = profile.wechatId ?: prepared.linkedTitle ?: profile.nickname,
                    wechatId = application.settings.cachedWechatId.ifBlank { null },
                    selfNickname = lastSelfNickname,
                    profileTags = profile.tags,
                    profileRegion = profile.region,
                    contactPhone = profile.phones.firstOrNull() ?: prepared.fallbackChatPhone,
                    mode = "open_profile",
                )
                sendOpenReport(report, prepared.sessionKey, title, "profile")
                return
            }
        }

        val result = try {
            ChatScreenDetector.detect(snapshot, application.settings.maxMessages)
        } catch (_: Throwable) {
            null
        }
        // WP-28：停在微信列表/通讯录等非会话页时，统一走离页清理，绝不拿残留标题发空请求。
        if (result == null || result is ExtractResult.NotSingleChat) {
            if (result is ExtractResult.NotSingleChat) {
                handleNotSingleChat(application)
            }
            Toast.makeText(application, R.string.overlay_need_chat_or_profile, Toast.LENGTH_SHORT).show()
            application.overlay.updateBadge(FloatingBallBadge.NONE, lastNetworkOk)
            return
        }
        val payload = payloadOf(result) ?: return
        // 双开防串号：以本次单聊快照的 selfNickname 为准（缺失则清空，绝不沿用上一账号）。
        applySelfNickname(application, payload.selfNickname)
        val applied = applyChatState(application, payload)
        syncActiveAccount(application)
        // 严禁回退 lastChatTitle / lastChatMessages / lastChatReadStatus / lastChatWechatId / lastChatSessionKey：
        // 所有字段均来自本次快照的 payload。
        val report = ReadReport(
            serviceAccountId = application.settings.serviceAccountId,
            deviceId = application.settings.deviceId,
            title = payload.title,
            recentMessages = payload.messages,
            readStatus = payload.readStatus.wireValue,
            ts = System.currentTimeMillis(),
            sessionKey = payload.sessionKey,
            pageType = ReadReport.PAGE_CHAT,
            contactWechatId = applied.knownWechatId,
            identityKey = applied.knownWechatId ?: payload.title,
            wechatId = application.settings.cachedWechatId.ifBlank { null },
            selfNickname = lastSelfNickname,
            mode = "open_chat",
            messages = payload.structured,
        )
        sendOpenReport(report, payload.sessionKey, payload.title, "chat")
    }

    private fun sendOpenReport(report: ReadReport, sessionKey: String, title: String?, pageType: String) {
        val application = app ?: return
        val seq = ++requestSeq
        val epochSnapshot = accountEpoch
        application.centerClient.report(report) { response ->
            mainHandler.post {
                if (!isWechatForeground || seq != requestSeq ||
                    epochSnapshot != accountEpoch ||
                    currentForegroundSessionKey != sessionKey
                ) {
                    application.logger.event("open_response_stale")
                    return@post
                }
                lastNetworkOk = response != null
                if (response == null) {
                    application.overlay.showBall(false)
                    return@post
                }
                application.overlay.expandPanel(response, sessionKey, title, pageType)
                application.overlay.updateBadge(response.badge, true)
            }
        }
    }

    private fun extractPhone(texts: Iterable<String>): String {
        for (text in texts) {
            phoneRegex.find(text)?.let { return it.groupValues[1] }
        }
        return ""
    }

    // ---------------------------------------------------------------- 微信「我」页

    /**
     * 只在「我」页顺路读取微信号并缓存，用于 service_account_id。
     *
     * 这是 PRD 明确允许的唯一"非当前会话"字段采集；不读取通讯录、不遍历好友列表。
     * 每次经过「我」页都允许立即动态更新（一机双开/分身防串号），不做时间节流；
     * 聊天页因快照含输入栏会被快速拒绝，0 额外整树遍历。
     */
    private fun maybeCaptureWechatId(snapshot: PageSnapshot) {
        val application = app ?: return
        val found = try {
            WechatIdReader.find(snapshot)
        } catch (_: Throwable) {
            null
        }
        if (found.isNullOrBlank()) return
        if (found == application.settings.cachedWechatId) return
        application.settings.cachedWechatId = found
        // 切换工作号后立即走统一账号切换清理，旧账号的会话/绑定/昵称全部失效。
        onAccountChanged(application)
        application.logger.event("wechat_id_refreshed")
        syncActiveAccount(application)
    }

    /** 把当前活跃工作号与本人昵称同步给悬浮窗，供所有 Feedback 显式携带。 */
    private fun syncActiveAccount(application: AssistantApp? = app) {
        val target = application ?: return
        target.overlay.updateAccountIdentity(
            wechatId = target.settings.cachedWechatId.ifBlank { null },
            selfNickname = lastSelfNickname,
        )
    }

    private fun putWechatIdByTitle(application: AssistantApp, title: String, wechatId: String) {
        val map = application.wechatIdByTitle
        if (!map.containsKey(title) && map.size >= MAX_WECHAT_ID_BY_TITLE) {
            map.clear()
        }
        map[title] = wechatId
    }

    // ---------------------------------------------------------------- 观测指纹 / 工具

    private fun profileObservationKey(application: AssistantApp, profile: ProfileInfo): String = buildString {
        append("profile|")
        append(accountEpoch).append('|')
        append(application.settings.cachedWechatId.hashCode()).append('|')
        append((profile.wechatId ?: "").hashCode()).append('|')
        append((profile.nickname ?: "").hashCode()).append('|')
        append(profile.phones.joinToString(",").hashCode()).append('|')
        append(profile.tags.joinToString(",").hashCode()).append('|')
        append((profile.region ?: "").hashCode()).append('|')
        append((lastProfileLinkedTitle ?: "").hashCode())
    }

    private fun chatObservationKey(application: AssistantApp, payload: ChatPayload): String = buildString {
        append("chat|")
        append(accountEpoch).append('|')
        append(application.settings.cachedWechatId.hashCode()).append('|')
        append(payload.sessionKey.hashCode()).append('|')
        append((payload.title ?: "").hashCode()).append('|')
        append(payload.readStatus.wireValue).append('|')
        append(payload.messages.size).append('|')
        append(payload.messages.joinToString("\u0001").hashCode()).append('|')
        append(payload.structured.size).append('|')
        append((payload.selfNickname ?: "").hashCode())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        screenRectValid = false
    }

    private fun safeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (_: Throwable) {
        null
    }

    /** 缓存屏幕矩形：仅配置变化/定时刷新时重新读取，避免每轮分配 DisplayMetrics。 */
    private fun currentScreenRect(): Rect {
        val now = SystemClock.uptimeMillis()
        if (screenRectValid && now - lastScreenRectRefreshAt < SCREEN_RECT_REFRESH_MS) {
            return screenRect
        }
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                screenRect.set(0, 0, metrics.widthPixels, metrics.heightPixels)
            } else {
                screenRect.set(0, 0, 1080, 1920)
            }
        } catch (_: Throwable) {
            screenRect.set(0, 0, 1080, 1920)
        }
        screenRectValid = true
        lastScreenRectRefreshAt = now
        return screenRect
    }

    companion object {
        /** 轮询周期：2 秒，与 PRD 的去抖窗口一致。 */
        private const val POLL_INTERVAL_MS = 2_000L
        /** 静置无变化连续 3 次后的退避轮询周期：4 秒。 */
        private const val IDLE_POLL_INTERVAL_MS = 4_000L
        private const val IDLE_BACKOFF_ROUNDS = 3
        /** 事件加速与周期轮询共享的最小全量扫描间隔（leading/trailing 合并）。 */
        private const val MIN_SCAN_INTERVAL_MS = 1_000L
        /** peek 失败后的最小重试退避间隔。 */
        private const val PEEK_RETRY_BACKOFF_MS = 3_000L
        /** 连续 rootInActiveWindow == null 达此次数即 fail-closed 离屏清理。 */
        private const val NULL_ROOT_FAIL_CLOSED_THRESHOLD = 2
        /** 会话标题 -> 微信号映射上限，超出整体清理。 */
        private const val MAX_WECHAT_ID_BY_TITLE = 64
        /** 诊断日志上限：只记录前若干条事件，避免刷爆 logcat 与环形缓冲。 */
        private const val MAX_EVENT_LOGS = 40
        /** 屏幕矩形缓存定时刷新间隔（配置变化时立即失效）。 */
        private const val SCREEN_RECT_REFRESH_MS = 30_000L
        /** viewId 资源包前缀（用于 packageName 被混淆时判定微信归属）。 */
        private const val WECHAT_VIEW_ID_PREFIX = ChatScreenDetector.WECHAT_PACKAGE + ":"
    }
}
