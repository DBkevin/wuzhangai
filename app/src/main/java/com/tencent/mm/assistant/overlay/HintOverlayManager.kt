package com.tencent.mm.assistant.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.tencent.mm.assistant.R
import com.tencent.mm.assistant.net.Candidate
import com.tencent.mm.assistant.net.CandidateFeedback
import com.tencent.mm.assistant.net.CenterAction
import com.tencent.mm.assistant.net.CenterClient
import com.tencent.mm.assistant.net.CenterResponse
import com.tencent.mm.assistant.net.ChannelOption
import com.tencent.mm.assistant.net.OperatorOption
import com.tencent.mm.assistant.util.LastChoiceMemory
import com.tencent.mm.assistant.util.SafeLogger
import com.tencent.mm.assistant.util.SettingsStore

/**
 * WP-29 T3：非运营渠道统一硬锁（与后端 isOperatorForbiddenChannel 同源）。
 * 医美APP 全系 / 抖音团购 / 新氧 / 老带新等渠道一律不挂引流运营。
 */
object OperatorChannelRules {
    private val forbiddenOne = setOf(
        "医美APP", "老带新/新带新", "员工介绍", "三方转诊", "自然上门", "线下",
    )

    private val forbiddenTwo = listOf(
        "美团", "点评", "抖音团购", "抖音医美", "抖音生美",
        "新氧", "更美", "悦美", "老带新", "新带新", "自然上门",
    )

    fun isOperatorForbidden(channel: ChannelOption): Boolean {
        val one = channel.sourceOne.trim()
        val two = channel.sourceTwo.trim()
        return forbiddenOne.contains(one) || forbiddenTwo.any { two.contains(it) || one.contains(it) }
    }

    /** 非运营渠道一律返回 null（建档反馈的 belongServiceId 随之置空）。 */
    fun effectiveOperator(channel: ChannelOption, operator: OperatorOption?): OperatorOption? =
        if (isOperatorForbidden(channel)) null else operator
}

/**
 * WP-29 T3：补录按钮只允许展示脱敏号；回传中控的哨兵值绝不渲染成按钮文案。
 */
object SupplementPhoneUi {
    private const val SESSION_SENTINEL = "session_cached"

    fun displayMask(response: CenterResponse): String? {
        val raw = response.pendingPhone?.takeIf { it.isNotBlank() } ?: return null
        val provided = response.pendingMask?.takeIf { it.isNotBlank() && it != SESSION_SENTINEL }
        if (provided != null) return provided
        // 只有哨兵、没有脱敏值时不渲染按钮文案，避免把 session_cached 暴露成掩码。
        if (raw == SESSION_SENTINEL) return null
        return maskPhone(raw)
    }

    fun feedbackPhone(response: CenterResponse): String? =
        response.pendingPhone?.takeIf { it.isNotBlank() }

    private fun maskPhone(phone: String): String =
        if (phone.length >= 7) phone.take(3) + "****" + phone.takeLast(4) else phone
}

/**
 * 待补录微信号按钮的纯展示逻辑：
 *   * 只在 `pending_wx` 存在时可用；
 *   * 文案只展示 `pending_wx_mask`，绝不把 `session_cached` 哨兵渲染成可见文本；
 *   * 回传时才原样携带 `pending_wx`（哨兵或明文）供服务端解析。
 */
object SupplementWxUi {
    private const val SESSION_SENTINEL = "session_cached"

    fun displayMask(response: CenterResponse): String? {
        if (response.pendingWx.isNullOrBlank()) return null
        return response.pendingWxMask
            ?.takeIf { it.isNotBlank() && it != SESSION_SENTINEL }
    }

    fun feedbackWx(response: CenterResponse): String? =
        response.pendingWx?.takeIf { it.isNotBlank() }
}

/** 待补录岚时开发人：提取可安全展示的 `pending_developer`。 */
object SupplementDeveloperUi {
    private const val SESSION_SENTINEL = "session_cached"

    fun displayName(response: CenterResponse): String? =
        response.pendingDeveloper
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != SESSION_SENTINEL }
}

/**
 * 最近一次资料页上下文（WP-26）：员工点「一键建入岚时」渠道按钮时随 /feedback 回传。
 * 只保存当前已打开资料页上人工可见的信息，不做任何后台遍历。
 */
data class ProfileContext(
    val contactWechatId: String?,
    val profileNickname: String?,
    val linkedTitle: String?,
    val profileTags: List<String>,
    val profileRegion: String?,
    /** WP-28：资料页电话/备注里读到的手机号（仅内存，建档时回传）。 */
    val phone: String? = null,
    /** T5-P0-1：该上下文所属会话键；仅当与当前面板 sessionKey 一致时才允许回传。 */
    val sessionKey: String = "",
)

/**
 * WP-28：面板自动收起的纯判定逻辑（与 Android API 解耦，JVM 与 Instrumentation 共用）。
 */
object PanelLifecycle {

    /** 离开受支持页面：已展开面板且不在建档成功展示期 → 立即收起。 */
    fun shouldCollapseOnLeave(panelVisible: Boolean, nowMs: Long, holdUntilMs: Long): Boolean =
        panelVisible && nowMs >= holdUntilMs

    /** 页面类型/会话切换：面板不属于新页面 → 收起；跨会话立即收起，仅保留建档成功资料页→单聊展示期。 */
    fun shouldCollapseOnContextChange(
        panelVisible: Boolean,
        nowMs: Long,
        holdUntilMs: Long,
        expandedPageType: String?,
        currentSessionKey: String?,
        newPageType: String,
        newSessionKey: String,
    ): Boolean {
        if (!panelVisible) return false
        val pageChanged = expandedPageType != newPageType
        val sessionChanged = currentSessionKey != null && currentSessionKey != newSessionKey
        if (!pageChanged && !sessionChanged) return false
        // 切到另一位顾客（会话键变化）立即收起，绝不残留上一位顾客面板；
        // 建档成功 1.5s 展示期仅保留「资料页 → 单聊」过渡不打断（兼容 WP-28 既有单测）。
        if (nowMs < holdUntilMs && expandedPageType == "profile" && newPageType == "chat") {
            return false
        }
        return true
    }
}

/**
 * 悬浮窗管理。
 *
 * 布局（按使用反馈调整）：
 *   * **满屏宽**，贴在屏幕**顶部 1/3** 处；
 *   * 内容是**一条条的列表**，每条右侧一个「复制」按钮；
 *   * 列表可上下滚动；底部一条小字说明。
 *
 * 边界（PRD 模块 3）：
 *   * 仅在收到中控响应且 action != none 时显示；
 *   * TYPE_APPLICATION_OVERLAY + FLAG_NOT_FOCUSABLE：绝不抢占微信输入焦点；
 *   * 只占顶部 1/3，不遮挡底部输入框；
 *   * 同一会话同时只存在一个悬浮窗，新响应到来时替换旧窗口，不叠加；
 *   * 复制只写系统剪贴板，不向微信注入任何输入事件，也不触发粘贴。
 */
class HintOverlayManager(
    private val appContext: Context,
    private val centerClient: CenterClient,
    private val settings: SettingsStore,
    private val logger: SafeLogger,
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = appContext.resources.displayMetrics.density
    private var cachedStatusBarHeight = -1
    private var cachedCardOpacityPercent = Int.MIN_VALUE
    private var cachedCardColor = 0
    private val cardCornerRadius = (8f * density).toInt().toFloat()
    private val cardStrokeWidth = (1f * density).toInt()
    private var windowManager: WindowManager? = null
    private var currentView: View? = null
    private var currentSessionKey: String? = null
    private var autoDismissRunnable: Runnable? = null
    /** T5-P1-2：建档成功自动收起定时器，必须在收起/移除/离屏时统一取消。 */
    private var autoCollapseRunnable: Runnable? = null

    private var lastResponse: CenterResponse? = null
    private var lastTitle: String? = null

    /** 最近一次资料页上下文（微信号/昵称/标签/地区），供一键建档/补录手机号回传。 */
    private var profileContext: ProfileContext? = null

    // ---------------------------------------------------------------- 常驻悬浮球（WP-27）

    /** 员工点击悬浮球：由读屏服务根据当前页发起 open 请求。 */
    private var onBallClick: (() -> Unit)? = null

    /** 测试专用：非空时拦截 /feedback 回传，便于 Instrumentation 断言（生产恒为 null）。 */
    internal var feedbackInterceptor: ((CandidateFeedback) -> Unit)? = null

    /**
     * 测试专用：观察实际写入系统剪贴板的文本。
     * 部分 ROM（如 MagicOS/Android 16）禁止测试进程读回剪贴板内容，
     * 因此用「写入入参 + hasPrimaryClip」双断言证明真实写入了正确备注码。
     */
    internal var clipboardObserverForTest: ((String) -> Unit)? = null

    private var ballView: FloatingBallView? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var ballFloatX = 0f
    private var ballFloatY = 0f
    private var ballLayoutPosted = false
    private val ballFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            ballLayoutPosted = false
            flushBallLayout()
        }
    }
    private var panelVisible = false
    private var lastBadge: String = FloatingBallBadge.NONE
    private var lastHealthy = true
    private var idleRunnable: Runnable? = null

    /**
     * T5-P1-1：当前是否处于微信前台（异步反馈回调校验与展开门禁用）。
     *
     * 读屏服务每次确认微信前台都会同步 true；离屏/销毁必经 hideAll 立即置 false。
     */
    private var isWechatForeground = true

    /** T5-P1-1：递增请求序号，离屏/新面板/新反馈都会递增，过期回调据此丢弃。 */
    private var requestSeq = 0L

    /** P0：全局写操作单飞锁（建档/补录/候选确认共用，防止连点与切 Tab 绕过）。 */
    private var mutationInFlight = false
    private var mutationSeq = 0L
    private val mutationButtons = mutableListOf<View>()
    private val mutationOriginalLabels = HashMap<View, CharSequence>()
    private var buildingCollector: MutationButtonCollector? = null

    /** T5-P0-2：当前活跃工作号微信 ID 与本人昵称（所有 Feedback 显式携带）。 */
    private var activeWechatId: String? = null
    private var activeSelfNickname: String? = null

    /** WP-28：建档成功展示期（1.5s）内禁止自动收起，避免提示一闪而没。 */
    private var autoCollapseUntilMs = 0L

    /** WP-28：当前展开面板所属页面类型（chat / profile），用于切换页面时精准收起。 */
    private var expandedPageType: String? = null

    /** 主线程内立即执行；非主线程投递主线程，避免离屏清理与异步 UI 更新竞态。 */
    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post { action() }
        }
    }

    fun setOnBallClick(action: (() -> Unit)?) {
        onBallClick = action
    }

    /** T5-P1-1：由读屏服务同步当前是否处于微信前台。 */
    fun setWechatForeground(foreground: Boolean) {
        runOnMain { isWechatForeground = foreground }
    }

    /** T5-P0-2：保存当前活跃工作号微信 ID 与本人昵称。 */
    fun updateAccountIdentity(wechatId: String?, selfNickname: String?) {
        val id = wechatId?.takeIf { it.isNotBlank() }
        val nick = selfNickname?.takeIf { it.isNotBlank() }
        runOnMain {
            activeWechatId = id
            activeSelfNickname = nick
        }
    }

    /** 记录最近一次资料页上下文（由 WeChatReadService 在人工打开资料页时调用）。 */
    fun rememberProfileContext(context: ProfileContext) {
        runOnMain { profileContext = context }
    }

    /**
     * T5-P0-1：清空全部会话级内存状态（离开微信/销毁时由 hideAll 调用）。
     * 防止陈旧 profileContext / 角标 / 响应正文/标题/会话键跨顾客残留。
     */
    fun clearSessionState() {
        runOnMain { clearSessionStateInternal() }
    }

    private fun clearSessionStateInternal() {
        cancelAutoCollapse()
        cancelAutoDismiss()
        profileContext = null
        lastBadge = FloatingBallBadge.NONE
        lastResponse = null
        lastTitle = null
        currentSessionKey = null
        expandedPageType = null
        autoCollapseUntilMs = 0L
        activeWechatId = null
        activeSelfNickname = null
    }

    /** 展示/刷新常驻悬浮球（仅在微信前台调用）。 */
    fun showBall(healthy: Boolean) {
        runOnMain {
            if (!isWechatForeground) return@runOnMain
            if (panelVisible) {
                lastHealthy = healthy
                return@runOnMain
            }
            val hadBall = ballView != null
            val healthyChanged = healthy != lastHealthy
            lastHealthy = healthy
            if (!hadBall) {
                // 首次创建：ensureBall 内部已挂载并调度 idle。
                ensureBall()
                return@runOnMain
            }
            // 稳态轮询：状态未变化直接早退（0 setHealthy/setBadge/Handler churn）。
            if (!healthyChanged) return@runOnMain
            ballView?.setHealthy(healthy)
            ballView?.setBadge(lastBadge)
            scheduleIdle()
        }
    }

    /** 更新角标（peek 响应）并保持健康。 */
    fun updateBadge(badge: String?, healthy: Boolean = true) {
        runOnMain {
            if (!isWechatForeground) return@runOnMain
            var normalized = FloatingBallBadge.normalize(badge)
            // 面板可见期间不允许普通 peek 把「档」回退为空角标。
            if (panelVisible &&
                lastBadge == FloatingBallBadge.ARCHIVED &&
                normalized == FloatingBallBadge.NONE
            ) {
                normalized = FloatingBallBadge.ARCHIVED
            }
            val badgeChanged = normalized != lastBadge
            val healthyChanged = healthy != lastHealthy
            lastBadge = normalized
            lastHealthy = healthy
            if (panelVisible) return@runOnMain
            val hadBall = ballView != null
            if (hadBall && !badgeChanged && !healthyChanged) return@runOnMain
            if (!ensureBall()) return@runOnMain
            if (!hadBall) return@runOnMain
            if (badgeChanged) ballView?.setBadge(normalized)
            if (healthyChanged) ballView?.setHealthy(healthy)
            scheduleIdle()
        }
    }

    /** 离开微信前台：立即移除悬浮球与面板（零隐私残留）。 */
    fun hideAll() {
        // 全部状态修改统一在主线程内完成（已在主线程则同步执行），避免离屏清理竞态。
        runOnMain {
            requestSeq++
            isWechatForeground = false
            mutationInFlight = false
            cancelAutoCollapse()
            cancelAutoDismiss()
            removePanelInternal()
            removeBallInternal()
            panelVisible = false
            clearSessionStateInternal()
        }
    }

    fun isPanelVisible(): Boolean = panelVisible

    /** Instrumentation 断言用：当前角标枚举值。 */
    internal fun currentBadgeForTest(): String = lastBadge

    /** Instrumentation 测试专用：直接绑定当前面板会话键（不依赖悬浮窗权限）。 */
    internal fun setSessionForTest(sessionKey: String, pageType: String = "chat") {
        runOnMain {
            currentSessionKey = sessionKey
            expandedPageType = pageType
        }
    }

    /**
     * WP-28：离开受支持页面（退回微信聊天列表/通讯录/发现/我/群聊）时调用。
     * 立即清空角标并收起面板，避免上一位顾客的面板与「撞/档」残留。
     */
    fun onLeaveSupportedPage(healthy: Boolean) {
        val task = Runnable {
            requestSeq++
            resetMutationState(restoreButtons = true)
            profileContext = null
            lastBadge = FloatingBallBadge.NONE
            lastHealthy = healthy
            if (PanelLifecycle.shouldCollapseOnLeave(panelVisible, SystemClock.uptimeMillis(), autoCollapseUntilMs)) {
                collapseInternal()
            } else {
                if (!panelVisible) ensureBall()
                ballView?.setBadge(lastBadge)
                ballView?.setHealthy(healthy)
                scheduleIdle()
            }
        }
        runOnMain { task.run() }
    }

    /**
     * WP-28：页面类型或会话切换时，若已展开的面板不属于新页面则立即收起
     * （跨会话立即收起；仅建档成功 1.5s 展示期内资料页→单聊过渡不打断）。
     */
    fun collapseIfContextChanged(newPageType: String, newSessionKey: String) {
        runOnMain {
            val contextChanged = expandedPageType != newPageType ||
                (currentSessionKey != null && currentSessionKey != newSessionKey)
            if (newPageType != "profile") {
                // 离开资料页进入单聊：清空资料页上下文，避免陈旧身份跨页驻留。
                profileContext = null
            }
            val shouldCollapse = PanelLifecycle.shouldCollapseOnContextChange(
                panelVisible = panelVisible,
                nowMs = SystemClock.uptimeMillis(),
                holdUntilMs = autoCollapseUntilMs,
                expandedPageType = expandedPageType,
                currentSessionKey = currentSessionKey,
                newPageType = newPageType,
                newSessionKey = newSessionKey,
            )
            if (shouldCollapse) {
                if (contextChanged) requestSeq++
                collapseInternal()
            }
        }
    }

    // ---------------------------------------------------------------- 展示

    /** 兼容旧调用：peek 只更新角标；其余动作展开面板。 */
    fun show(response: CenterResponse, sessionKey: String, title: String?, pageType: String = "chat") {
        if (response.action == CenterAction.NONE) {
            if (!response.hint.isNullOrBlank()) expandPanel(response, sessionKey, title, pageType)
            return
        }
        if (response.action == CenterAction.PEEK) {
            updateBadge(response.badge)
            return
        }
        expandPanel(response, sessionKey, title, pageType)
    }

    /** 员工点击悬浮球后展开场景化二级面板。 */
    fun expandPanel(response: CenterResponse, sessionKey: String, title: String?, pageType: String = "chat") {
        runOnMain {
            if (!isWechatForeground) return@runOnMain
            expandInternal(response, sessionKey, title, pageType)
            Unit
        }
    }

    /** 收起面板，回到小悬浮球。 */
    fun collapsePanel() {
        runOnMain { collapseInternal() }
    }

    private fun expandInternal(response: CenterResponse, sessionKey: String, title: String?, pageType: String): Boolean {
        if (!isWechatForeground) return false
        // P1：相同响应已展开时 0 View 重建、0 WMS add/remove。
        if (panelVisible && currentView != null && lastResponse == response &&
            currentSessionKey == sessionKey && expandedPageType == pageType
        ) {
            return true
        }
        val wm = windowManager ?: appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            logger.event("overlay_no_wm")
            return false
        }
        windowManager = wm

        if (!hasOverlayPermission()) {
            logger.event("overlay_no_permission")
            return false
        }

        val metrics = appContext.resources.displayMetrics
        val heightRatio = if (response.action == CenterAction.PREPARE_HIS_CREATE) PREPARE_HEIGHT_RATIO else HEIGHT_RATIO
        val panelHeight = (metrics.heightPixels * heightRatio).toInt()

        // T5-P1-3：先构建视图；PEEK / NONE 无 hint 返回 null，保留现有面板/悬浮球不被破坏。
        val built = buildView(response, panelHeight, pageType)
            ?: run {
                logger.event("overlay_build_failed")
                return false
            }
        val view = built.root

        val params = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            panelHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = statusBarHeight()
        }

        try {
            wm.addView(view, params)
        } catch (_: Throwable) {
            logger.event("overlay_add_failed")
            return false
        }

        // 新视图挂载成功后再移除旧面板/悬浮球，失败时不破坏已有悬浮球。
        cancelAutoCollapse()
        cancelAutoDismiss()
        removePanelInternal()
        removeBallInternal()
        applyMutationButtonRegistry(built.collector)

        currentView = view
        currentSessionKey = sessionKey
        lastResponse = response
        lastTitle = title
        panelVisible = true
        expandedPageType = pageType
        requestSeq++
        logger.event("overlay_shown")

        // 岚时建档成功后中控下发 ` #<档案号>`：自动写入系统剪贴板（粘贴仍由人工完成）。
        // 注意保留前导空格（` #` 是备注分隔符），仅去掉尾部空白。
        response.autoCopyText?.takeIf { it.isNotBlank() }?.let { text ->
            copyToClipboard(
                text,
                appContext.getString(R.string.overlay_copied_remark_code_fmt, text.trim()),
            )
        }

        // 建档成功自动收起面板回到小悬浮球（角标变「档」），保留 1.5s 供员工确认。
        if (!response.autoCopyText.isNullOrBlank()) {
            lastBadge = FloatingBallBadge.ARCHIVED
            autoCollapseUntilMs = SystemClock.uptimeMillis() + AUTO_COLLAPSE_MS
            scheduleAutoCollapse()
            return true
        }

        // 带具体 hint 的错误/失败/未匹配说明不要自动消失，员工需要时间阅读和截图；
        // 只有没有任何说明的空 no_match 才短暂展示后自动收起。
        if (response.action == CenterAction.NO_MATCH && response.hint.isNullOrBlank()) {
            scheduleAutoDismiss()
        }
        return true
    }

    private fun collapseInternal(showBall: Boolean = true) {
        cancelAutoCollapse()
        cancelAutoDismiss()
        removePanelInternal()
        panelVisible = false
        expandedPageType = null
        autoCollapseUntilMs = 0L
        if (!showBall) {
            removeBallInternal()
            return
        }
        if (!ensureBall()) return
        ballView?.setHealthy(lastHealthy)
        ballView?.setBadge(lastBadge)
        scheduleIdle()
    }

    // ---------------------------------------------------------------- 悬浮球生命周期

    private fun ensureBall(): Boolean {
        if (ballView != null) return true
        val wm = windowManager ?: appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        if (!hasOverlayPermission()) {
            logger.event("overlay_no_permission")
            return false
        }
        windowManager = wm
        val ball = FloatingBallView(appContext)
        ball.setBadge(lastBadge)
        ball.setHealthy(lastHealthy)
        ball.onTouchDown = {
            cancelIdle()
            ballView?.applyAlpha(idle = false, panelOpen = panelVisible)
        }
        ball.onTap = {
            resetIdle()
            onBallClick?.invoke()
        }
        ball.onDrag = { dx, dy, end -> moveBall(dx, dy, end) }

        val metrics = appContext.resources.displayMetrics
        val size = dp(BALL_SIZE_DP)
        val defaultY = (metrics.heightPixels * DEFAULT_BALL_Y_RATIO).toInt()
        val y = (if (settings.floatingBallY >= 0) settings.floatingBallY else defaultY)
            .coerceIn(0, (metrics.heightPixels - size).coerceAtLeast(0))
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (metrics.widthPixels - size - dp(4)).coerceAtLeast(0)
            this.y = y
        }
        return try {
            wm.addView(ball, params)
            ballView = ball
            ballParams = params
            ballFloatX = params.x.toFloat()
            ballFloatY = params.y.toFloat()
            ballLayoutPosted = false
            scheduleIdle()
            true
        } catch (_: Throwable) {
            logger.event("ball_add_failed")
            ballView = null
            ballParams = null
            false
        }
    }

    private fun moveBall(dx: Float, dy: Float, end: Boolean) {
        val wm = windowManager
        val ball = ballView
        val params = ballParams
        if (wm == null || ball == null || params == null) {
            if (end) cancelPendingBallLayout()
            return
        }
        val metrics = appContext.resources.displayMetrics
        val size = dp(BALL_SIZE_DP)
        val maxX = (metrics.widthPixels - size).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - size).coerceAtLeast(0)
        if (!end) {
            // 维护 float 累计位置，避免慢拖时每次 dx.toInt() 截断成 0。
            ballFloatX = (ballFloatX + dx).coerceIn(0f, maxX.toFloat())
            ballFloatY = (ballFloatY + dy).coerceIn(0f, maxY.toFloat())
            val newX = ballFloatX.toInt()
            val newY = ballFloatY.toInt()
            if (newX == params.x && newY == params.y) return
            // 连续 ACTION_MOVE 合并到每帧最多一次 updateViewLayout。
            if (!ballLayoutPosted) {
                ballLayoutPosted = true
                Choreographer.getInstance().postFrameCallback(ballFrameCallback)
            }
            return
        }
        // 松手：取消待定帧回调，立即同步磁吸到较近一侧并记住 Y 坐标。
        cancelPendingBallLayout()
        val margin = dp(4)
        val leftX = margin.coerceIn(0, maxX)
        val rightX = (metrics.widthPixels - size - margin).coerceAtLeast(0).coerceAtMost(maxX)
        val snappedX = if (ballFloatX + size / 2f < metrics.widthPixels / 2f) leftX else rightX
        val snappedY = ballFloatY.toInt().coerceIn(0, maxY)
        ballFloatX = snappedX.toFloat()
        ballFloatY = snappedY.toFloat()
        val changed = params.x != snappedX || params.y != snappedY
        params.x = snappedX
        params.y = snappedY
        settings.floatingBallY = params.y
        if (changed) {
            updateBallLayoutSafely(wm, ball, params)
        }
        if (ballView != null) {
            scheduleIdle()
        }
    }

    private fun flushBallLayout() {
        val wm = windowManager ?: return
        val ball = ballView ?: return
        val params = ballParams ?: return
        val metrics = appContext.resources.displayMetrics
        val size = dp(BALL_SIZE_DP)
        val maxX = (metrics.widthPixels - size).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - size).coerceAtLeast(0)
        ballFloatX = ballFloatX.coerceIn(0f, maxX.toFloat())
        ballFloatY = ballFloatY.coerceIn(0f, maxY.toFloat())
        val newX = ballFloatX.toInt()
        val newY = ballFloatY.toInt()
        if (newX == params.x && newY == params.y) return
        params.x = newX
        params.y = newY
        updateBallLayoutSafely(wm, ball, params)
    }

    private fun updateBallLayoutSafely(
        wm: WindowManager,
        ball: FloatingBallView,
        params: WindowManager.LayoutParams,
    ) {
        try {
            wm.updateViewLayout(ball, params)
        } catch (_: WindowManager.BadTokenException) {
            clearZombieBall(ball)
        } catch (_: IllegalArgumentException) {
            clearZombieBall(ball)
        } catch (_: SecurityException) {
            clearZombieBall(ball)
        }
    }

    private fun clearZombieBall(ball: FloatingBallView) {
        cancelPendingBallLayout()
        ballView = null
        ballParams = null
        cancelIdle()
        try {
            windowManager?.removeView(ball)
        } catch (_: Throwable) {
            // 僵尸窗口已被系统移除：忽略
        }
        logger.event("ball_window_invalid")
    }

    private fun cancelPendingBallLayout() {
        if (!ballLayoutPosted) return
        ballLayoutPosted = false
        try {
            Choreographer.getInstance().removeFrameCallback(ballFrameCallback)
        } catch (_: Throwable) {
            // 帧回调已执行或线程已退出：忽略
        }
    }

    private fun removeBallInternal() {
        cancelPendingBallLayout()
        cancelIdle()
        val ball = ballView ?: return
        ballView = null
        ballParams = null
        ballFloatX = 0f
        ballFloatY = 0f
        try {
            windowManager?.removeView(ball)
        } catch (_: Throwable) {
            // 视图已被移除：忽略
        }
    }

    private fun cancelIdle() {
        idleRunnable?.let { mainHandler.removeCallbacks(it) }
        idleRunnable = null
    }

    private fun scheduleIdle() {
        cancelIdle()
        val task = Runnable { ballView?.applyAlpha(idle = true, panelOpen = panelVisible) }
        idleRunnable = task
        mainHandler.postDelayed(task, IDLE_ALPHA_MS)
    }

    private fun resetIdle() {
        cancelIdle()
        ballView?.applyAlpha(idle = false, panelOpen = panelVisible)
        scheduleIdle()
    }

    // ---------------------------------------------------------------- 关闭

    fun dismiss() {
        mainHandler.post { collapseInternal() }
    }

    private fun removePanelInternal() {
        cancelAutoDismiss()
        cancelAutoCollapse()
        currentSessionKey = null
        lastResponse = null
        lastTitle = null
        panelVisible = false
        resetMutationState(restoreButtons = false)
        val view = currentView
        currentView = null
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (_: Throwable) {
                // 视图已被移除或窗口失效：忽略
            }
            logger.event("overlay_dismissed")
        }
    }

    private fun scheduleAutoCollapse() {
        cancelAutoCollapse()
        val task = Runnable { collapseInternal(showBall = true) }
        autoCollapseRunnable = task
        mainHandler.postDelayed(task, AUTO_COLLAPSE_MS)
    }

    private fun scheduleAutoDismiss() {
        cancelAutoDismiss()
        val task = Runnable { collapseInternal(showBall = true) }
        autoDismissRunnable = task
        mainHandler.postDelayed(task, AUTO_DISMISS_MS)
    }

    private fun cancelAutoCollapse() {
        autoCollapseRunnable?.let { mainHandler.removeCallbacks(it) }
        autoCollapseRunnable = null
    }

    private fun cancelAutoDismiss() {
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
    }

    // ---------------------------------------------------------------- 视图构建

    private class MutationButtonCollector {
        val buttons = ArrayList<View>()
        val labels = HashMap<View, CharSequence>()
    }

    private class BuiltPanel(
        val root: View,
        val collector: MutationButtonCollector,
    )

    /** 记录面板内可写按钮，统一在全局 mutation 单飞期间禁用/恢复。 */
    private fun registerMutationButton(button: Button) {
        val collector = buildingCollector
        if (collector != null) {
            collector.buttons.add(button)
            collector.labels[button] = button.text
        } else {
            pruneMutationButtons()
            if (!mutationButtons.contains(button)) {
                mutationButtons.add(button)
                mutationOriginalLabels[button] = button.text
            }
        }
        if (mutationInFlight) button.isEnabled = false
    }

    private fun applyMutationButtonRegistry(collector: MutationButtonCollector) {
        mutationButtons.clear()
        mutationButtons.addAll(collector.buttons)
        mutationOriginalLabels.clear()
        mutationOriginalLabels.putAll(collector.labels)
        val enabled = !mutationInFlight
        for (view in mutationButtons) {
            view.isEnabled = enabled
            if (view is Button) {
                val original = mutationOriginalLabels[view]
                if (original != null && view.text.toString() != original.toString()) {
                    view.text = original
                }
            }
        }
    }

    private fun beginMutation(triggerBtn: Button?, originalLabel: String, submittingText: String?): Long {
        mutationInFlight = true
        val token = ++mutationSeq
        pruneMutationButtons()
        if (triggerBtn != null) {
            if (!mutationButtons.contains(triggerBtn)) mutationButtons.add(triggerBtn)
            if (!mutationOriginalLabels.containsKey(triggerBtn)) {
                val original = originalLabel.takeIf { it.isNotEmpty() } ?: triggerBtn.text
                mutationOriginalLabels[triggerBtn] = original
            }
            if (!submittingText.isNullOrEmpty()) triggerBtn.text = submittingText
        }
        for (view in mutationButtons) view.isEnabled = false
        return token
    }

    private fun finishMutation(token: Long? = null) {
        if (token != null && (!mutationInFlight || token != mutationSeq)) return
        mutationInFlight = false
        mutationSeq++
        restoreMutationButtons()
    }

    private fun resetMutationState(restoreButtons: Boolean) {
        mutationInFlight = false
        mutationSeq++
        if (restoreButtons) {
            restoreMutationButtons()
        } else {
            mutationButtons.clear()
            mutationOriginalLabels.clear()
        }
    }

    private fun restoreMutationButtons() {
        pruneMutationButtons()
        for (view in mutationButtons) {
            view.isEnabled = true
            if (view is Button) {
                val original = mutationOriginalLabels[view]
                if (original != null && view.text.toString() != original.toString()) {
                    view.text = original
                }
            }
        }
    }

    private fun pruneMutationButtons() {
        val panelRoot = currentView
        val iterator = mutationButtons.iterator()
        while (iterator.hasNext()) {
            val view = iterator.next()
            val alive = if (panelRoot != null) {
                isDescendantOf(view, panelRoot)
            } else {
                view.parent != null
            }
            if (!alive) {
                iterator.remove()
                mutationOriginalLabels.remove(view)
            }
        }
    }

    private fun isDescendantOf(view: View, root: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node === root) return true
            node = node.parent as? View
        }
        return false
    }

    /** Instrumentation 测试专用：不申请悬浮窗权限，直接构建真实视图树做同构点击。 */
    internal fun buildViewForTest(response: CenterResponse, pageType: String = "chat"): View? {
        val metrics = appContext.resources.displayMetrics
        val heightRatio = if (response.action == CenterAction.PREPARE_HIS_CREATE) PREPARE_HEIGHT_RATIO else HEIGHT_RATIO
        val built = buildView(response, (metrics.heightPixels * heightRatio).toInt(), pageType) ?: return null
        applyMutationButtonRegistry(built.collector)
        return built.root
    }

    private fun buildView(response: CenterResponse, panelHeight: Int, pageType: String): BuiltPanel? {
        val previousCollector = buildingCollector
        return try {
            // P1：PEEK 或无 hint 的 NONE 直接早退，绝不白建整棵 View 树。
            if (response.action == CenterAction.PEEK) return null
            if (response.action == CenterAction.NONE && response.hint.isNullOrBlank()) return null
            val collector = MutationButtonCollector()
            buildingCollector = collector
            val root = LinearLayout(appContext).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = cardBackground()
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    panelHeight,
                )
            }

            // 顶部标题栏：标题 + 关闭
            val header = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(
                titleView(titleFor(response)),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            // WP-26/27：顶栏固定显示两个独立复制按钮（hint 或结构化 archive 里含档案号时）。
            // WP-28：仅微信预占（his_bound=false）时严禁出现任何档案号复制入口。
            val headerDossierNo = if (response.archive != null && !ArchiveRules.canCopyDossierNo(response.archive.hisBound)) {
                null
            } else {
                HintCopyHelper.extractDossierNo(response.hint)
                    ?: response.archive?.customerNo?.takeIf { it.isNotBlank() }
            }
            headerDossierNo?.let { dossierNo ->
                header.addView(
                    smallButton(appContext.getString(R.string.overlay_btn_copy_dossier_no)) {
                        copyToClipboard(
                            dossierNo,
                            appContext.getString(R.string.overlay_copied_dossier_no_fmt, dossierNo),
                        )
                    },
                )
                header.addView(
                    smallButton(appContext.getString(R.string.overlay_btn_copy_remark_code)) {
                        copyToClipboard(
                            " #$dossierNo",
                            appContext.getString(R.string.overlay_copied_remark_code_fmt, " #$dossierNo"),
                        )
                    },
                )
            }
            header.addView(smallButton(appContext.getString(R.string.overlay_btn_collapse)) { collapsePanel() })
            header.addView(smallButton(appContext.getString(R.string.overlay_btn_close)) { collapsePanel() })
            root.addView(header)

            // 中间：可滚动的条目列表
            val list = LinearLayout(appContext).apply { orientation = LinearLayout.VERTICAL }
            when (response.action) {
                CenterAction.SHOW_HINT -> {
                    when {
                        pageType == "chat" -> list.addView(chatTabs(response))
                        response.archive != null -> {
                            list.addView(assetView(response))
                            appendHintRows(list, response)
                            if (hasAnySupplement(response)) {
                                list.addView(phonePanel(response))
                            }
                        }
                        else -> {
                            appendHintRows(list, response)
                            if (hasAnySupplement(response)) {
                                list.addView(phonePanel(response))
                            }
                        }
                    }
                }

                CenterAction.PREPARE_HIS_CREATE -> {
                    list.addView(prepareHisCreatePanel(response))
                }

                CenterAction.SHOW_CANDIDATES -> {
                    if (response.candidates.isEmpty()) {
                        list.addView(rowView(appContext.getString(R.string.overlay_empty_candidates)))
                    } else {
                        response.candidates.take(CenterResponse.MAX_CANDIDATES).forEachIndexed { index, candidate ->
                            list.addView(candidateRow(candidate, index, response))
                        }
                    }
                }

                CenterAction.NO_MATCH -> {
                    // T5-P1-3：业务失败优先展示中控返回的具体 hint，为空才回退默认文案。
                    if (!response.hint.isNullOrBlank()) {
                        appendHintRows(list, response)
                    } else {
                        list.addView(rowView(appContext.getString(R.string.overlay_no_match_body)))
                    }
                }

                // peek 只更新角标，永不构建面板。
                CenterAction.PEEK -> return null

                CenterAction.NONE -> {
                    // T5-P1-3：NONE 带 hint 时展示提示；无 hint 返回 null 保留现有面板/悬浮球。
                    if (response.hint.isNullOrBlank()) return null
                    appendHintRows(list, response)
                }
            }

            // 条目多时可上下滚动。实测真实手指点击在 ScrollView 内正常
            // （之前"点不动"是 ADB 注入的触摸被 MIUI 安全策略拦截，与 ScrollView 无关）。
            val scroll = ScrollView(appContext).apply {
                isFillViewport = false
                isVerticalScrollBarEnabled = true
                addView(
                    list,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            root.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )

            // 底部说明
            root.addView(footerView())
            BuiltPanel(root, collector)
        } catch (_: Exception) {
            logger.event("overlay_build_error")
            null
        } finally {
            buildingCollector = previousCollector
        }
    }

    // ---------------------------------------------------------------- 二级面板内容（WP-27）

    /** 把 hint 按行拆成可复制条目（话术行只复制正文，状态行无复制按钮）。 */
    private fun appendHintRows(list: LinearLayout, response: CenterResponse) {
        val hint = response.hint
        if (hint == null || hint.isBlank()) {
            // 空提示占位文案不可复制。
            list.addView(rowView(appContext.getString(R.string.overlay_empty_hint), null))
            return
        }
        val rawItems = hint.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        // 2026-12-23 按现场要求不再展示本地中枢归属（首加微信开发）；后端 Hint 仍保留该行，
        // 但只在展示层隐藏，避免“中枢归属不要”后“跟进话术”里又出现同一条本地归属。
        val items = rawItems.filterNot { it.startsWith("归属：") }
        if (rawItems.isEmpty()) {
            list.addView(rowView(hint, null))
            return
        }
        if (items.isEmpty()) {
            list.addView(rowView(appContext.getString(R.string.overlay_empty_hint), null))
            return
        }
        val visibleCount = minOf(items.size, MAX_VISIBLE_HINT_ROWS)
        for (index in 0 until visibleCount) {
            val line = items[index]
            list.addView(rowView(line, HintCopyHelper.copyableRowText(line)))
        }
        val hiddenCount = items.size - visibleCount
        if (hiddenCount > 0) {
            list.addView(
                rowView(
                    appContext.getString(R.string.overlay_more_rows_fmt, hiddenCount),
                    null,
                ),
            )
        }
    }

    /** 单聊页二级 Tab：档案与资产 / 补录手机号 / 跟进话术。 */
    private fun chatTabs(response: CenterResponse): View {
        val wrap = LinearLayout(appContext).apply { orientation = LinearLayout.VERTICAL }
        val tabRow = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(4))
        }
        val content = LinearLayout(appContext).apply { orientation = LinearLayout.VERTICAL }
        fun select(index: Int) {
            content.removeAllViews()
            when (index) {
                0 -> content.addView(assetView(response))
                1 -> content.addView(phonePanel(response))
                else -> content.addView(scriptPanel(response))
            }
        }
        listOf(R.string.overlay_tab_asset, R.string.overlay_tab_phone, R.string.overlay_tab_script)
            .forEachIndexed { index, resId ->
                tabRow.addView(
                    smallButton(appContext.getString(resId)) { select(index) },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
        wrap.addView(tabRow)
        wrap.addView(content)
        select(0)
        return wrap
    }

    /** 档案与资产卡（结构化 archive 优先，缺失时退回 hint 文本）。 */
    private fun assetView(response: CenterResponse): View {
        val wrap = LinearLayout(appContext).apply { orientation = LinearLayout.VERTICAL }
        val archive = response.archive
        if (archive == null) {
            wrap.addView(rowView(appContext.getString(R.string.overlay_asset_no_archive), null))
            appendHintRows(wrap, response)
            return wrap
        }
        if (!ArchiveRules.canShowDossierNo(archive.hisBound)) {
            // WP-28：仅微信预占时，绝不展示本地 12 位占坑号与复制按钮。
            wrap.addView(warningRow(appContext.getString(R.string.overlay_asset_unbound_title)))
            wrap.addView(warningRow(appContext.getString(R.string.overlay_asset_unbound_tip)))
            wrap.addView(rowView(appContext.getString(R.string.overlay_asset_name_fmt, archive.name), null))
            archive.vipGrade?.takeIf { it.isNotBlank() }?.let {
                wrap.addView(rowView(appContext.getString(R.string.overlay_asset_vip_fmt, it), null))
            }
            archive.hisDevelopName?.takeIf { it.isNotBlank() }?.let {
                wrap.addView(rowView(appContext.getString(R.string.overlay_asset_his_develop_fmt, it), null))
            }
            val deposit = archive.depositBalance?.takeIf { it.isNotBlank() } ?: "0"
            wrap.addView(rowView(appContext.getString(R.string.overlay_asset_points_fmt, archive.availablePoints, deposit), null))
            return wrap
        }
        wrap.addView(rowView(appContext.getString(R.string.overlay_asset_no_fmt, archive.customerNo), archive.customerNo))
        wrap.addView(rowView(appContext.getString(R.string.overlay_asset_name_fmt, archive.name), null))
        archive.vipGrade?.takeIf { it.isNotBlank() }?.let {
            wrap.addView(rowView(appContext.getString(R.string.overlay_asset_vip_fmt, it), null))
        }
        archive.hisDevelopName?.takeIf { it.isNotBlank() }?.let {
            wrap.addView(rowView(appContext.getString(R.string.overlay_asset_his_develop_fmt, it), null))
        }
        // 2026-12-23 按现场要求：不再展示本地「中枢归属」（首加微信开发）；
        // 只保留岚时当前开发人，本地 seats 字段仅保留协议兼容，不在 UI 渲染。
        val deposit = archive.depositBalance?.takeIf { it.isNotBlank() } ?: "0"
        wrap.addView(rowView(appContext.getString(R.string.overlay_asset_points_fmt, archive.availablePoints, deposit), null))
        archive.phoneMask?.takeIf { it.isNotBlank() }?.let {
            wrap.addView(rowView(appContext.getString(R.string.overlay_asset_phone_fmt, it), null))
        }
        archive.lastVisitAt?.takeIf { it.isNotBlank() }?.let {
            wrap.addView(rowView(appContext.getString(R.string.overlay_asset_visit_fmt, it), null))
        }
        // TRI-02：岚时待核销余次（1 行紧凑展示，超出省略号，绝不撑爆悬浮窗高度）。
        if (archive.remainDeductSummary.isNotEmpty()) {
            val summary = archive.remainDeductSummary.joinToString(" · ") { item ->
                appContext.getString(R.string.overlay_asset_remain_item_fmt, item.itemName, item.remainCount)
            }
            wrap.addView(
                compactRow(appContext.getString(R.string.overlay_asset_remain_fmt, summary), maxLines = 1),
            )
        }
        // TRI-02：夜间 AI 沟通摘要（最多 2 行，超出省略号；中控已脱敏）。
        val aiSummaryBrief = archive.aiSummaryBrief?.takeIf { it.isNotBlank() }
        if (aiSummaryBrief != null) {
            wrap.addView(
                compactRow(
                    appContext.getString(R.string.overlay_asset_ai_summary_fmt, aiSummaryBrief),
                    maxLines = 2,
                ),
            )
        }
        val actions = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        actions.addView(
            smallButton(appContext.getString(R.string.overlay_btn_copy_dossier_no)) {
                copyToClipboard(
                    archive.customerNo,
                    appContext.getString(R.string.overlay_copied_dossier_no_fmt, archive.customerNo),
                )
            },
        )
        actions.addView(
            smallButton(appContext.getString(R.string.overlay_btn_copy_remark_code)) {
                copyToClipboard(
                    " #${archive.customerNo}",
                    appContext.getString(R.string.overlay_copied_remark_code_fmt, " #${archive.customerNo}"),
                )
            },
        )
        wrap.addView(actions)
        return wrap
    }

    private fun hasAnySupplement(response: CenterResponse): Boolean =
        SupplementPhoneUi.displayMask(response) != null ||
            SupplementWxUi.feedbackWx(response) != null ||
            SupplementDeveloperUi.displayName(response) != null

    private fun supplementActionButton(
        label: String,
        background: Int,
        onClick: (Button) -> Unit,
    ): Button = Button(appContext).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setTextColor(Color.WHITE)
        setBackgroundColor(background)
        setOnClickListener { onClick(this) }
    }.also { registerMutationButton(it) }

    /** 三类缺失项一键补录（手机号 / 微信号 / 岚时开发人；仅员工显式点击触发）。 */
    private fun phonePanel(response: CenterResponse): View {
        val wrap = LinearLayout(appContext).apply { orientation = LinearLayout.VERTICAL }
        val phoneMask = SupplementPhoneUi.displayMask(response)
        val wxPending = SupplementWxUi.feedbackWx(response)
        val wxMask = SupplementWxUi.displayMask(response)
        val developerName = SupplementDeveloperUi.displayName(response)
        if (phoneMask == null && wxPending == null && developerName == null) {
            wrap.addView(rowView(appContext.getString(R.string.overlay_phone_none), null))
            return wrap
        }
        if (phoneMask != null) {
            val mainSlot = response.phoneSlot != "spare"
            val label = appContext.getString(
                if (mainSlot) R.string.overlay_btn_supplement_main_fmt else R.string.overlay_btn_supplement_spare_fmt,
                phoneMask,
            )
            wrap.addView(
                supplementActionButton(label, if (mainSlot) 0xFF1565C0.toInt() else 0xFF6A1B9A.toInt()) { button ->
                    sendSupplementFeedback(response, EVENT_SUPPLEMENT_PHONE, button, label)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        if (wxPending != null) {
            val label = if (wxMask != null) {
                appContext.getString(R.string.overlay_btn_supplement_wx_fmt, wxMask)
            } else {
                appContext.getString(R.string.overlay_btn_supplement_wx)
            }
            wrap.addView(
                supplementActionButton(label, 0xFF00695C.toInt()) { button ->
                    sendSupplementFeedback(response, EVENT_SUPPLEMENT_WX, button, label)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        if (developerName != null) {
            val label = appContext.getString(R.string.overlay_btn_supplement_developer_fmt, developerName)
            wrap.addView(
                supplementActionButton(label, 0xFF4527A0.toInt()) { button ->
                    sendSupplementFeedback(response, EVENT_SUPPLEMENT_DEVELOPER, button, label)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        if (phoneMask != null) {
            wrap.addView(rowView(appContext.getString(R.string.overlay_phone_conflict_tip), null))
        }
        return wrap
    }

    /** 跟进话术（只读，纯话术正文复制）。 */
    private fun scriptPanel(response: CenterResponse): View {
        val wrap = LinearLayout(appContext).apply { orientation = LinearLayout.VERTICAL }
        appendHintRows(wrap, response)
        return wrap
    }

    private fun sendSupplementFeedback(
        response: CenterResponse,
        event: String,
        triggerBtn: Button? = null,
        originalLabel: String = "",
    ) {
        if (mutationInFlight) return
        val mutationToken = beginMutation(triggerBtn, originalLabel, appContext.getString(R.string.overlay_btn_submitting))
        val sessionKeySnapshot = currentSessionKey
        val titleSnapshot = lastTitle
        val pageTypeSnapshot = expandedPageType ?: "chat"
        // T5-P0-1：仅使用与当前面板 sessionKey 完全一致的资料页上下文，绝不回传陈旧上下文。
        val context = profileContext?.takeIf {
            sessionKeySnapshot != null && it.sessionKey == sessionKeySnapshot
        }
        val feedback = CandidateFeedback(
            requestId = response.requestId,
            serviceAccountId = settings.serviceAccountId,
            deviceId = settings.deviceId,
            title = titleSnapshot,
            label = event,
            candidateIndex = 0,
            accepted = true,
            ts = System.currentTimeMillis(),
            event = event,
            linkedTitle = context?.linkedTitle,
            contactWechatId = if (event == EVENT_SUPPLEMENT_WX) {
                context?.contactWechatId?.takeIf { it.isNotBlank() }
                    ?: SupplementWxUi.feedbackWx(response)
            } else {
                context?.contactWechatId
            },
            profileNickname = context?.profileNickname,
            profileTags = context?.profileTags ?: emptyList(),
            profileRegion = context?.profileRegion,
            phone = if (event == EVENT_SUPPLEMENT_PHONE) {
                SupplementPhoneUi.feedbackPhone(response).orEmpty()
            } else {
                null
            },
            wechatId = activeWechatId ?: settings.cachedWechatId.ifBlank { null },
            selfNickname = activeSelfNickname,
        )
        feedbackInterceptor?.let {
            it(feedback)
            finishMutation(mutationToken)
            return
        }
        val seq = ++requestSeq
        centerClient.feedbackWithResponse(feedback) { resp ->
            mainHandler.post {
                if (!isWechatForeground || seq != requestSeq ||
                    sessionKeySnapshot == null || sessionKeySnapshot != currentSessionKey
                ) {
                    logger.event("supplement_response_stale")
                    finishMutation(mutationToken)
                    return@post
                }
                if (resp == null) {
                    finishMutation(mutationToken)
                    toastSafely("网络请求超时或失败，请重试")
                    return@post
                }
                // T5-P1-3：仅 SHOW_HINT 才标记「档」角标，失败响应绝不伪造已建档状态。
                if (resp.action == CenterAction.SHOW_HINT) {
                    lastBadge = FloatingBallBadge.ARCHIVED
                }
                val shown = expandInternal(resp, sessionKeySnapshot, titleSnapshot, pageTypeSnapshot)
                finishMutation(mutationToken)
                if (!shown) logger.event("supplement_expand_failed")
            }
        }
    }

    private fun roleLabel(role: String): String = when (role) {
        "develop" -> "开发"
        "traffic_ops" -> "运营"
        "counselor" -> "顾问"
        "doctor" -> "医生"
        "butler" -> "管家"
        "nurse" -> "护士"
        else -> role
    }


    private fun titleFor(response: CenterResponse): String = when (response.action) {
        CenterAction.SHOW_HINT -> appContext.getString(R.string.overlay_title_hint)
        CenterAction.SHOW_CANDIDATES -> appContext.getString(R.string.overlay_title_candidates)
        CenterAction.NO_MATCH -> appContext.getString(R.string.overlay_title_no_match)
        CenterAction.PREPARE_HIS_CREATE -> appContext.getString(R.string.overlay_title_prepare_his)
        CenterAction.PEEK -> ""
        CenterAction.NONE -> if (response.hint.isNullOrBlank()) "" else appContext.getString(R.string.overlay_title_hint)
    }

    /**
     * 一条文本 + 右侧「复制」按钮。
     * [copyText] 为 null 时表示状态行（归属/资产/来源等），不渲染复制按钮、整行不可点。
     */
    private fun rowView(text: String, copyText: String? = text): View {
        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        if (copyText != null) {
            row.isClickable = true
            row.setOnClickListener { copyToClipboard(copyText) }
        }
        val content = TextView(appContext).apply {
            this.text = text
            setTextColor(0xFFE8E8E8.toInt())
            textSize = 13f
            setPadding(0, 0, dp(8), 0)
        }
        row.addView(
            content,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (copyText != null) {
            row.addView(copyButton(copyText))
        }
        return row
    }

    /**
     * TRI-02：档案卡紧凑信息行（不可复制、不弹剪贴板），最多 [maxLines] 行，超出用省略号收尾。
     *
     * 仅内存渲染：文本既不写 `SharedPreferences`，也不进 `SafeLogger`，离开微信随悬浮窗一起销毁。
     */
    private fun compactRow(text: String, maxLines: Int): TextView = TextView(appContext).apply {
        this.text = text
        setTextColor(0xFFE8E8E8.toInt())
        textSize = 12f
        setPadding(0, dp(2), 0, dp(2))
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
    }

    /** 琥珀色警示行：用于「岚时未建档」等不可复制的强提醒。 */
    private fun warningRow(text: String): View = TextView(appContext).apply {
        this.text = text
        setTextColor(0xFFFFB74D.toInt())
        textSize = 13f
        setPadding(0, dp(4), 0, dp(4))
    }

    /** 候选：文本（label + 置信度 + evidence）+ 右侧复制 + 下方两个决策按钮。 */
    private fun candidateRow(candidate: Candidate, index: Int, response: CenterResponse): View {
        val wrap = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }

        val meta = appContext.getString(
            R.string.overlay_candidate_meta_fmt,
            (candidate.confidence * 100).toInt(),
            candidate.evidence,
        )
        val fullText = candidate.label + "\n" + meta

        val top = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val content = TextView(appContext).apply {
            text = fullText
            setTextColor(0xFFE8E8E8.toInt())
            textSize = 13f
            setPadding(0, 0, dp(8), 0)
        }
        top.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(copyButton(fullText))
        wrap.addView(top)

        val actions = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, 0)
        }
        val confirmButton = smallButton(appContext.getString(R.string.overlay_btn_confirm)) {
            sendFeedback(response, index, candidate, accepted = true)
        }
        registerMutationButton(confirmButton)
        actions.addView(
            confirmButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val rejectButton = smallButton(appContext.getString(R.string.overlay_btn_reject)) {
            sendFeedback(response, index, candidate, accepted = false)
        }
        registerMutationButton(rejectButton)
        actions.addView(
            rejectButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        wrap.addView(actions)
        return wrap
    }

    /**
     * 「待建岚时」面板（WP-26）：
     *   * 顶部紧凑预览（姓名/备注、脱敏微信号、开发人、识别到的项目标签）；
     *   * 预匹配渠道渲染为醒目绿色主按钮「✅ 立即建入岚时【医美APP / 美团】」；
     *   * 其余常用渠道每行 2 个紧凑胶囊按钮，点任一渠道即按该渠道建档。
     * 点击后按钮立即变为「建档中...」并禁用，防止连点重复建档。
     */
    private fun prepareHisCreatePanel(response: CenterResponse): View {
        val wrap = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }
        val draft = response.hisDraft
        val preview = StringBuilder()
        preview.append("姓名/备注：").append(draft?.customerName?.takeIf { it.isNotBlank() } ?: "-")
        draft?.wechatMask?.takeIf { it.isNotBlank() }?.let { preview.append("\n微信号：").append(it) }
        draft?.phoneMask?.takeIf { it.isNotBlank() }?.let { preview.append("\n手机号：").append(it) }
        draft?.developerName?.takeIf { it.isNotBlank() }?.let { preview.append("\n开发人：").append(it) }
        draft?.wxAddedAt?.takeIf { it.isNotBlank() }?.let { preview.append("\n微信首加：").append(it) }
        if (!draft?.matchedTags.isNullOrEmpty()) {
            preview.append("\n识别项目：").append(draft!!.matchedTags.joinToString("、"))
        }
        if (!draft?.matchedSourceOne.isNullOrBlank()) {
            preview.append("\n预匹配渠道：").append(draft!!.matchedSourceOne)
            draft.matchedSourceTwo?.takeIf { it.isNotBlank() }?.let { preview.append(" / ").append(it) }
        }
        wrap.addView(
            TextView(appContext).apply {
                text = preview.toString()
                setTextColor(0xFFE8E8E8.toInt())
                textSize = 13f
                setPadding(0, 0, 0, dp(6))
            },
        )

        val options = response.channelOptions
        if (options.isEmpty()) {
            wrap.addView(
                TextView(appContext).apply {
                    text = appContext.getString(R.string.overlay_prepare_empty)
                    setTextColor(0xFFFFB74D.toInt())
                    textSize = 12f
                },
            )
            return wrap
        }

        val primary = options.firstOrNull { it.recommended } ?: options.first()
        // WP-27：引流运营选择（默认「无运营」，优先恢复本机上次选择）。
        val operators = response.operatorOptions
        var selectedOperator: OperatorOption? = operators.firstOrNull()
        LastChoiceMemory.decodeOperator(settings.lastOperatorRaw)?.let { last ->
            operators.firstOrNull { it.id == last.id && it.name == last.name }?.let { selectedOperator = it }
        }
        val primaryLabel = appContext.getString(R.string.overlay_btn_create_his_fmt, primary.label)
        val primaryButton = Button(appContext).apply {
            text = primaryLabel
            textSize = 13f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setTextColor(Color.WHITE)
            setBackgroundColor(0xFF2E7D32.toInt())
            setOnClickListener {
                sendCreateFeedback(response, primary, options.indexOf(primary), selectedOperator, this, primaryLabel)
            }
        }
        registerMutationButton(primaryButton)
        wrap.addView(
            primaryButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        // 其余渠道：每行 2 个紧凑按钮。
        val rest = options.filter { it != primary }
        var index = 0
        while (index < rest.size) {
            val row = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(3), 0, 0)
            }
            for (slot in 0..1) {
                val position = index + slot
                if (position >= rest.size) {
                    row.addView(View(appContext), LinearLayout.LayoutParams(0, 1, 1f))
                    continue
                }
                val channel = rest[position]
                val button = Button(appContext).apply {
                    text = channel.label
                    textSize = 11f
                    isAllCaps = false
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(4), dp(2), dp(4), dp(2))
                    setOnClickListener {
                        sendCreateFeedback(response, channel, options.indexOf(channel), selectedOperator, this, channel.label)
                    }
                }
                registerMutationButton(button)
                row.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            wrap.addView(row)
            index += 2
        }

        // 引流运营（写入岚时 belongServiceId + 中枢 traffic_ops 席位）。
        wrap.addView(
            TextView(appContext).apply {
                text = appContext.getString(R.string.overlay_operator_title)
                setTextColor(0xFFE8E8E8.toInt())
                textSize = 12f
                setPadding(0, dp(6), 0, dp(2))
            },
        )
        val operatorStatus = TextView(appContext).apply {
            text = appContext.getString(
                R.string.overlay_operator_selected_fmt,
                selectedOperator?.name ?: appContext.getString(R.string.overlay_operator_none),
            )
            setTextColor(0xFFB0BEC5.toInt())
            textSize = 11f
        }
        wrap.addView(operatorStatus)
        val chips = operators.take(9)
        var chipIndex = 0
        while (chipIndex < chips.size) {
            val row = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(2), 0, 0)
            }
            for (slot in 0..2) {
                val position = chipIndex + slot
                if (position >= chips.size) {
                    row.addView(View(appContext), LinearLayout.LayoutParams(0, 1, 1f))
                    continue
                }
                val operator = chips[position]
                val label = operator.name.ifBlank { appContext.getString(R.string.overlay_operator_none) }
                val button = Button(appContext).apply {
                    text = label
                    textSize = 10f
                    isAllCaps = false
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                    setOnClickListener {
                        selectedOperator = operator
                        operatorStatus.text = appContext.getString(R.string.overlay_operator_selected_fmt, label)
                    }
                }
                registerMutationButton(button)
                row.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            wrap.addView(row)
            chipIndex += 3
        }
        wrap.addView(
            TextView(appContext).apply {
                text = appContext.getString(R.string.overlay_operator_meituan_locked)
                setTextColor(0xFFFFB74D.toInt())
                textSize = 10f
                setPadding(0, dp(2), 0, 0)
            },
        )
        return wrap
    }

    /** 员工点选渠道后发送建档反馈（唯一会触发岚时建档的入口）。 */
    private fun sendCreateFeedback(
        response: CenterResponse,
        channel: ChannelOption,
        index: Int,
        operator: OperatorOption?,
        triggerBtn: Button? = null,
        originalLabel: String = "",
    ) {
        if (mutationInFlight) return
        val mutationToken = beginMutation(
            triggerBtn,
            originalLabel,
            appContext.getString(R.string.overlay_btn_creating_his),
        )
        val sessionKeySnapshot = currentSessionKey
        val pageTypeSnapshot = expandedPageType ?: "profile"
        val context = profileContext?.takeIf {
            sessionKeySnapshot != null && it.sessionKey == sessionKeySnapshot
        }
        val draft = response.hisDraft
        val titleSnapshot = lastTitle
        // 记忆上次所选渠道/运营（只存名称，不存任何聊天内容）。
        settings.lastChannelRaw = LastChoiceMemory.encodeChannel(channel.sourceOne, channel.sourceTwo)
        // WP-29 T3：抖音团购/新氧/老带新等非运营渠道强制置空，且不写坏 lastOperatorRaw。
        val effectiveOperator = OperatorChannelRules.effectiveOperator(channel, operator)
        if (effectiveOperator != null) {
            settings.lastOperatorRaw = LastChoiceMemory.encodeOperator(effectiveOperator.id, effectiveOperator.name)
        }
        val feedback = CandidateFeedback(
            requestId = response.requestId,
            serviceAccountId = settings.serviceAccountId,
            deviceId = settings.deviceId,
            title = titleSnapshot,
            label = channel.label,
            candidateIndex = index,
            accepted = true,
            ts = System.currentTimeMillis(),
            event = "create_his_dossier",
            linkedTitle = context?.linkedTitle,
            sourceOne = channel.sourceOne,
            sourceTwo = channel.sourceTwo,
            contactWechatId = context?.contactWechatId ?: draft?.contactWechatId,
            profileNickname = context?.profileNickname ?: draft?.customerName,
            profileTags = context?.profileTags ?: draft?.matchedTags ?: emptyList(),
            profileRegion = context?.profileRegion,
            // WP-28：建档必须携带资料页/备注里的手机号，否则老客会被微信号重复建档。
            phone = context?.phone ?: extractFirstPhone(context?.profileNickname, titleSnapshot) ?: draft?.phone,
            belongServiceId = effectiveOperator?.id?.takeIf { it.isNotBlank() },
            belongServiceName = effectiveOperator?.name?.takeIf { it.isNotBlank() },
            wechatId = activeWechatId ?: settings.cachedWechatId.ifBlank { null },
            selfNickname = activeSelfNickname,
        )
        feedbackInterceptor?.let {
            it(feedback)
            finishMutation(mutationToken)
            return
        }
        val seq = ++requestSeq
        centerClient.feedbackWithResponse(feedback) { resp ->
            mainHandler.post {
                if (!isWechatForeground || seq != requestSeq ||
                    sessionKeySnapshot == null || sessionKeySnapshot != currentSessionKey
                ) {
                    logger.event("create_response_stale")
                    finishMutation(mutationToken)
                    return@post
                }
                if (resp == null) {
                    finishMutation(mutationToken)
                    toastSafely("建档请求超时或失败，请核实网络后重试")
                    return@post
                }
                val shown = expandInternal(resp, sessionKeySnapshot, titleSnapshot, pageTypeSnapshot)
                finishMutation(mutationToken)
                if (!shown) logger.event("create_expand_failed")
            }
        }
    }

    /** 非运营渠道不挂运营（与后端硬锁一致，避免渠道业绩串档）。 */
    private fun isMeituanChannel(channel: ChannelOption): Boolean =
        OperatorChannelRules.isOperatorForbidden(channel)

    /** 从备注/标题中提取首个 11 位手机号（仅内存使用，绝不落盘）。 */
    private fun extractFirstPhone(vararg texts: String?): String? {
        val regex = Regex("""(?<!\d)(1[3-9]\d{9})(?!\d)""")
        for (text in texts) {
            regex.find(text.orEmpty())?.let { return it.value }
        }
        return null
    }


    private fun copyButton(text: String): Button =
        Button(appContext).apply {
            this.text = appContext.getString(R.string.overlay_btn_copy)
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(2), dp(10), dp(2))
            setOnClickListener {
                copyToClipboard(text)
            }
        }

    private fun sendFeedback(
        response: CenterResponse,
        index: Int,
        candidate: Candidate,
        accepted: Boolean,
    ) {
        if (mutationInFlight) return
        val mutationToken = beginMutation(triggerBtn = null, originalLabel = "", submittingText = null)
        // 只回传用户的选择与候选标识；绝不包含微信输入框内容，也不触发任何自动发送。
        val sessionKeySnapshot = currentSessionKey
        val titleSnapshot = lastTitle
        val pageTypeSnapshot = expandedPageType ?: "chat"
        val feedback = CandidateFeedback(
            requestId = response.requestId,
            serviceAccountId = settings.serviceAccountId,
            deviceId = settings.deviceId,
            title = titleSnapshot,
            label = candidate.label,
            candidateIndex = index,
            accepted = accepted,
            ts = System.currentTimeMillis(),
            wechatId = activeWechatId ?: settings.cachedWechatId.ifBlank { null },
            selfNickname = activeSelfNickname,
        )
        val seq = ++requestSeq
        centerClient.feedbackWithResponse(feedback) { resp ->
            mainHandler.post {
                if (!isWechatForeground || seq != requestSeq ||
                    sessionKeySnapshot == null || sessionKeySnapshot != currentSessionKey
                ) {
                    logger.event("candidate_feedback_stale")
                    finishMutation(mutationToken)
                    return@post
                }
                if (resp == null) {
                    finishMutation(mutationToken)
                    toastSafely("网络请求超时或失败，请重试")
                    return@post
                }
                // T5-P1-3：候选确认/否定收到 SHOW_HINT 时刷新面板，而非直接消失。
                val shown = expandInternal(resp, sessionKeySnapshot, titleSnapshot, pageTypeSnapshot)
                finishMutation(mutationToken)
                if (!shown && resp.action == CenterAction.NONE) {
                    collapseInternal()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 复制

    /**
     * 复制到系统剪贴板。
     *
     * 只写剪贴板，不向任何应用注入输入事件，也不触发粘贴。
     * 粘贴永远由人工完成。
     */
    private fun copyToClipboard(text: String, toastMessage: String? = null) {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            logger.event("clipboard_unavailable")
            toastSafely(appContext.getString(R.string.overlay_copy_failed))
            return
        }
        val copied = try {
            cm.setPrimaryClip(ClipData.newPlainText("kf_hint", text))
            true
        } catch (_: Throwable) {
            logger.event("clipboard_failed")
            false
        }
        if (!copied) {
            toastSafely(appContext.getString(R.string.overlay_copy_failed))
            return
        }
        clipboardObserverForTest?.invoke(text)
        logger.event("overlay_copied")
        toastSafely(toastMessage ?: appContext.getString(R.string.overlay_copied))
    }

    /** Toast 与 ClipboardManager 异常分离：某些 ROM 禁止后台弹 Toast 时不影响已写入内容。 */
    private fun toastSafely(message: String) {
        try {
            Toast.makeText(
                appContext,
                message,
                Toast.LENGTH_SHORT,
            ).show()
        } catch (_: Throwable) {
            // 忽略 Toast 窗口异常，不影响剪贴板/主流程。
        }
    }

    // ---------------------------------------------------------------- 视图工具

    private fun titleView(text: String): TextView =
        TextView(appContext).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, dp(4))
        }

    private fun footerView(): TextView =
        TextView(appContext).apply {
            text = appContext.getString(R.string.overlay_list_hint)
            setTextColor(0xFF888888.toInt())
            textSize = 10f
            setPadding(0, dp(2), 0, 0)
        }

    private fun smallButton(text: String, onClick: () -> Unit): Button =
        Button(appContext).apply {
            this.text = text
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(2), dp(10), dp(2))
            setOnClickListener { onClick() }
        }

    /**
     * 面板背景：半透明深色，不透明度由设置页控制（默认 78%）。
     *
     * 100% = 完全不透明；数值越小越透，越能看清下面的微信界面。
     */
    private fun cardBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = cardCornerRadius
        setColor(cardColor())
        setStroke(cardStrokeWidth, 0x40FFFFFF)
    }

    private fun cardColor(): Int {
        val percent = settings.overlayOpacityPercent
        if (percent != cachedCardOpacityPercent) {
            val alpha = (percent * 255 / 100).coerceIn(0, 255)
            cachedCardColor = (alpha shl 24) or 0x101010
            cachedCardOpacityPercent = percent
        }
        return cachedCardColor
    }

    private fun statusBarHeight(): Int {
        if (cachedStatusBarHeight >= 0) return cachedStatusBarHeight
        val resId = appContext.resources.getIdentifier("status_bar_height", "dimen", "android")
        cachedStatusBarHeight = if (resId > 0) {
            appContext.resources.getDimensionPixelSize(resId)
        } else {
            dp(24)
        }
        return cachedStatusBarHeight
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private fun dp(value: Float): Int = (value * density).toInt()

    private fun hasOverlayPermission(): Boolean =
        android.provider.Settings.canDrawOverlays(appContext)

    companion object {
        /** 面板高度：屏高 1/3（贴顶部）。 */
        const val HEIGHT_RATIO = 1f / 3f

        /** 待建岚时面板需要展示渠道 + 运营，给到 52% 屏高。 */
        const val PREPARE_HEIGHT_RATIO = 0.52f

        /** 悬浮球窗口尺寸（内部圆球 44dp，外层留角标空间）。 */
        const val BALL_SIZE_DP = 52

        /** 悬浮球默认停在屏幕右侧 35% 高度，避开输入法与发送键。 */
        const val DEFAULT_BALL_Y_RATIO = 0.35f

        /** 无角标闲置 4 秒后降为 45% 不透明度。 */
        const val IDLE_ALPHA_MS = 4_000L

        /** 建档成功后展示 1.5 秒再自动收起面板回到小悬浮球。 */
        const val AUTO_COLLAPSE_MS = 1_500L

        /** no_match 自动关闭延时。 */
        const val AUTO_DISMISS_MS = 5_000L

        /** 单面板 hint 最大渲染行数，超出以「还有 X 条未显示」收尾。 */
        const val MAX_VISIBLE_HINT_ROWS = 40

        private const val EVENT_SUPPLEMENT_PHONE = "supplement_his_phone"
        private const val EVENT_SUPPLEMENT_WX = "supplement_his_wx"
        private const val EVENT_SUPPLEMENT_DEVELOPER = "supplement_his_developer"
    }
}
