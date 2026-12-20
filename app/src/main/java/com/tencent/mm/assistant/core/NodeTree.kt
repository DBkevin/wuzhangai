package com.tencent.mm.assistant.core

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** 纯 JVM 可用的边界值（不依赖 Android Rect，供快照与单测使用）。 */
data class NodeBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/**
 * 无障碍节点树的一层极薄抽象。
 *
 * 存在的唯一理由：让「单聊判定 + 标题/消息提取」这段纯逻辑可以在 JVM 单测里跑，
 * 不需要真机、不需要 Robolectric。生产代码用 [AccessibilityNodeTree] 包装真实节点。
 *
 * 再次强调：本抽象只有读取能力（text / viewId / bounds / 子节点遍历），
 * 刻意不提供任何 click / action / 输入相关方法，从类型层面杜绝写入微信的可能。
 */
interface NodeTree {
    val text: CharSequence?
    val contentDescription: CharSequence?
    val viewIdResourceName: String?
    val className: String?
    val bounds: Rect
    val childCount: Int
    val isVisibleToUser: Boolean
    fun child(index: Int): NodeTree?

    /**
     * 纯 JVM 友好的边界读取：默认从 [bounds] 读取标量。
     * JVM 单测可覆写为纯内存值，避免实例化 Android Rect。
     */
    val nodeBounds: NodeBounds
        get() {
            val b = bounds
            return NodeBounds(b.left, b.top, b.right, b.bottom)
        }
}

/** 真实无障碍节点 -> NodeTree 的适配器。 */
class AccessibilityNodeTree(
    private val node: AccessibilityNodeInfo,
) : NodeTree {

    private val rect = Rect()

    override val text: CharSequence?
        get() = node.text

    override val contentDescription: CharSequence?
        get() = node.contentDescription

    override val viewIdResourceName: String?
        get() = node.viewIdResourceName

    override val className: String?
        get() = node.className?.toString()

    override val bounds: Rect
        get() {
            node.getBoundsInScreen(rect)
            return rect
        }

    override val nodeBounds: NodeBounds
        get() {
            node.getBoundsInScreen(rect)
            return NodeBounds(rect.left, rect.top, rect.right, rect.bottom)
        }

    override val childCount: Int
        get() = node.childCount

    override val isVisibleToUser: Boolean
        get() = node.isVisibleToUser

    override fun child(index: Int): NodeTree? {
        val c = node.getChild(index) ?: return null
        return AccessibilityNodeTree(c)
    }
}

/**
 * 深度受限的前序遍历，避免微信极深布局导致遍历耗时失控（不能阻塞微信）。
 * 收集过程中不再持有 AccessibilityNodeInfo 引用，只取需要的标量值。
 */
fun NodeTree.forEachNode(
    maxDepth: Int = DEFAULT_MAX_DEPTH,
    maxNodes: Int = DEFAULT_MAX_NODES,
    action: (NodeTree, Int) -> Unit,
) {
    forEachNodeWhile(maxDepth, maxNodes) { node, depth ->
        action(node, depth)
        true
    }
}

/**
 * 带早停的前序遍历：visitor 返回 false 时立即中断整棵树遍历。
 */
fun NodeTree.forEachNodeWhile(
    maxDepth: Int = DEFAULT_MAX_DEPTH,
    maxNodes: Int = DEFAULT_MAX_NODES,
    visitor: (NodeTree, Int) -> Boolean,
) {
    val budget = NodeBudget(maxNodes)
    walkWhile(this, 0, maxDepth, budget, visitor)
}

class NodeBudget(private var remaining: Int) {
    fun tryConsume(): Boolean {
        if (remaining <= 0) return false
        remaining--
        return true
    }

    val exhausted: Boolean get() = remaining <= 0
}

const val DEFAULT_MAX_DEPTH = 40
const val DEFAULT_MAX_NODES = 600

private fun walkWhile(
    node: NodeTree,
    depth: Int,
    maxDepth: Int,
    budget: NodeBudget,
    visitor: (NodeTree, Int) -> Boolean,
): Boolean {
    if (depth > maxDepth || budget.exhausted) return true
    if (!budget.tryConsume()) return true
    if (!visitor(node, depth)) return false
    val n = node.childCount
    for (i in 0 until n) {
        if (budget.exhausted) return true
        val c = node.child(i) ?: continue
        if (!walkWhile(c, depth + 1, maxDepth, budget, visitor)) return false
    }
    return true
}
