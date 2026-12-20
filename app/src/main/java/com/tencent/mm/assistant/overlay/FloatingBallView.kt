package com.tencent.mm.assistant.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.hypot

/**
 * 悬浮球四态角标的纯函数判定（WP-27）。
 *
 * 抽成 object 是为了让 JVM 单测可覆盖，不依赖任何 Android API：
 *   * `撞` —— 撞单/重名/其他开发保护期；
 *   * `号` —— 聊天中识别到可补录岚时的手机号；
 *   * `档` —— 已关联岚时正式档案；
 *   * 空   —— 未建档新客，安静待命。
 */
object FloatingBallBadge {
    const val NONE = ""
    const val CONFLICT = "conflict"
    const val PHONE = "phone"
    const val ARCHIVED = "archived"
    const val PENDING = "pending"

    private val KNOWN = setOf(CONFLICT, PHONE, ARCHIVED, PENDING)

    fun normalize(raw: String?): String {
        val value = raw?.trim()?.lowercase().orEmpty()
        return if (value in KNOWN) value else NONE
    }

    fun textFor(raw: String?): String = when (normalize(raw)) {
        CONFLICT -> "撞"
        PHONE -> "号"
        ARCHIVED -> "档"
        PENDING -> "待"
        else -> ""
    }

    fun colorFor(raw: String?): Int = when (normalize(raw)) {
        CONFLICT -> 0xFFE64A19.toInt()
        PHONE -> 0xFF1976D2.toInt()
        ARCHIVED -> 0xFF2E7D32.toInt()
        PENDING -> 0xFF546E7A.toInt()
        else -> 0xFF9E9E9E.toInt()
    }

    /** 闲置 4 秒后仅在「无角标」时降到 45% 不透明度；有角标保持醒目。 */
    fun alphaFor(idle: Boolean, panelOpen: Boolean, hasBadge: Boolean): Float = when {
        panelOpen -> 0f
        idle && !hasBadge -> 0.45f
        else -> 1f
    }
}

/**
 * WP-28：档案号展示规则（纯函数，供 View 与 JVM 单测共用）。
 * 仅微信本地预占（his_bound=false）时，岚时后台并无此人，绝不能展示/复制占坑号。
 */
object ArchiveRules {
    const val UNBOUND_KEYWORD = "岚时未建档"

    fun canShowDossierNo(hisBound: Boolean): Boolean = hisBound

    fun canCopyDossierNo(hisBound: Boolean): Boolean = hisBound
}

/**
 * 44dp 可拖拽磁吸贴边半透明悬浮球（纯原生 View，零微信操控）。
 *
 * 只接收员工对自己悬浮窗的触摸：拖动改的是本应用 WindowManager 的位置，
 * 绝不向微信派发任何 action / 手势 / 输入事件。
 */
class FloatingBallView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** 点击（非拖动）回调：由悬浮窗管理器转给读屏服务发起 open 请求。 */
    var onTap: (() -> Unit)? = null

    /** 拖动回调：dx/dy 为本次位移，end=true 表示松手（由管理器负责磁吸与持久化）。 */
    var onDrag: ((dx: Float, dy: Float, end: Boolean) -> Unit)? = null

    /** 可选按下回调：用于取消闲置定时器并把透明度恢复 1f。 */
    var onTouchDown: (() -> Unit)? = null

    private val density = resources.displayMetrics.density

    private val circle = View(context)
    private val statusDot = View(context)
    private val badgeView = TextView(context)

    private val circleSize = dp(44)
    private val wrapSize = dp(52)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    /** 稳态 0 分配：健康/异常指示灯与四种角标背景全部预缓存。 */
    private val healthyDrawable = dotDrawable(0xFF2E7D32.toInt())
    private val unhealthyDrawable = dotDrawable(0xFFD32F2F.toInt())
    private val badgeDrawables: Map<String, GradientDrawable> = mapOf(
        FloatingBallBadge.CONFLICT to badgeDrawable(FloatingBallBadge.colorFor(FloatingBallBadge.CONFLICT)),
        FloatingBallBadge.PHONE to badgeDrawable(FloatingBallBadge.colorFor(FloatingBallBadge.PHONE)),
        FloatingBallBadge.ARCHIVED to badgeDrawable(FloatingBallBadge.colorFor(FloatingBallBadge.ARCHIVED)),
        FloatingBallBadge.PENDING to badgeDrawable(FloatingBallBadge.colorFor(FloatingBallBadge.PENDING)),
    )

    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragging = false
    private var currentBadge: String? = FloatingBallBadge.NONE
    private var currentHealthy: Boolean? = true
    private var currentAlpha: Float = 1f

    init {
        layoutParams = LayoutParams(wrapSize, wrapSize)

        circle.layoutParams = LayoutParams(circleSize, circleSize, Gravity.CENTER)
        circle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xCCFFFFFF.toInt())
            setStroke(dp(1), 0x33000000)
        }
        addView(circle)

        statusDot.layoutParams = LayoutParams(dp(8), dp(8), Gravity.END or Gravity.BOTTOM).apply {
            setMargins(0, 0, dp(3), dp(3))
        }
        statusDot.background = healthyDrawable
        addView(statusDot)

        badgeView.layoutParams = LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.TOP,
        )
        badgeView.textSize = 10f
        badgeView.setTextColor(Color.WHITE)
        badgeView.setPadding(dp(4), dp(1), dp(4), dp(1))
        badgeView.background = badgeDrawables[FloatingBallBadge.CONFLICT]
        badgeView.visibility = View.GONE
        addView(badgeView)
    }

    /** 更新角标（空串即隐藏）；值未变化时早退，避免稳态重复设置背景与重绘。 */
    fun setBadge(badge: String?) {
        val normalized = FloatingBallBadge.normalize(badge)
        if (currentBadge == normalized) return
        currentBadge = normalized
        val text = FloatingBallBadge.textFor(normalized)
        if (text.isEmpty()) {
            badgeView.text = ""
            badgeView.visibility = View.GONE
            return
        }
        badgeView.text = text
        badgeView.background = badgeDrawables[normalized] ?: badgeDrawables[FloatingBallBadge.CONFLICT]
        badgeView.visibility = View.VISIBLE
    }

    /** 当前角标文字（Instrumentation 断言用）。 */
    fun badgeText(): String = badgeView.text.toString()

    /** 当前角标枚举值（pending/conflict/phone/archived/空）。 */
    fun badgeValue(): String = currentBadge ?: FloatingBallBadge.NONE

    /** 服务健康指示灯：true=翠绿（正常），false=红色（网络/鉴权异常）。值未变化时早退。 */
    fun setHealthy(healthy: Boolean) {
        if (currentHealthy == healthy) return
        currentHealthy = healthy
        statusDot.background = if (healthy) healthyDrawable else unhealthyDrawable
    }

    /** 闲置半透明：面板展开时隐藏，无角标闲置时降为 45%。值未变化时早退。 */
    fun applyAlpha(idle: Boolean, panelOpen: Boolean) {
        val target = FloatingBallBadge.alphaFor(idle, panelOpen, badgeView.visibility == View.VISIBLE)
        if (currentAlpha == target) return
        currentAlpha = target
        alpha = target
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                dragging = false
                if (currentAlpha != 1f) {
                    currentAlpha = 1f
                    alpha = 1f
                }
                onTouchDown?.invoke()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val rawX = event.rawX
                val rawY = event.rawY
                if (!dragging) {
                    // 相对 ACTION_DOWN 的累计位移超过系统 touchSlop 才进入拖动：
                    // 修复「慢拖变点击」与「手指微抖变拖动」。
                    if (hypot(rawX - downRawX, rawY - downRawY) <= touchSlop) return true
                    dragging = true
                    val totalDx = rawX - downRawX
                    val totalDy = rawY - downRawY
                    lastRawX = rawX
                    lastRawY = rawY
                    onDrag?.invoke(totalDx, totalDy, false)
                    return true
                }
                val dx = rawX - lastRawX
                val dy = rawY - lastRawY
                lastRawX = rawX
                lastRawY = rawY
                if (dx != 0f || dy != 0f) onDrag?.invoke(dx, dy, false)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!dragging) {
                    onTap?.invoke()
                } else {
                    // 补齐松手前最后一小段 float 位移，避免慢拖末段丢失。
                    val dx = event.rawX - lastRawX
                    val dy = event.rawY - lastRawY
                    if (dx != 0f || dy != 0f) {
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        onDrag?.invoke(dx, dy, false)
                    }
                    dragging = false
                    onDrag?.invoke(0f, 0f, true)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                // 普通点按被取消时绝不触发吸附与持久化，只有真正拖动过才收尾。
                if (dragging) {
                    dragging = false
                    onDrag?.invoke(0f, 0f, true)
                }
                return true
            }
        }
        return true
    }

    private fun dotDrawable(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setStroke(dp(1), 0x66FFFFFF)
    }

    private fun badgeDrawable(color: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(7).toFloat()
        setColor(color)
    }

    private fun dp(value: Int): Int = (value * density).toInt()
}
