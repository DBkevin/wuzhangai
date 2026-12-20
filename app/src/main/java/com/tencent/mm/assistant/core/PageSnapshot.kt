package com.tencent.mm.assistant.core

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/** 文本统一归一化：trim 后空串归 null。 */
private fun normalizeSnapshotText(value: CharSequence?): String? {
    if (value == null) return null
    val trimmed = value.toString().trim()
    return if (trimmed.isEmpty()) null else trimmed
}

/**
 * 一次快照中的单个节点（纯数据、只读标量，不持有 AccessibilityNodeInfo 引用）。
 *
 * [subtreeEnd] 为一次先序遍历结束后该节点子树最后一个节点的下标，
 * 因此遍历任意容器的子树只需 `for (i in containerIndex..node.subtreeEnd)`，
 * 零递归、零 wrapper 分配、O(子树大小)。
 */
data class SnapshotNode(
    val index: Int,
    val parentIndex: Int,
    val depth: Int,
    val childCount: Int,
    val className: String?,
    val viewId: String?,
    val text: String?,
    val contentDescription: String?,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isVisibleToUser: Boolean,
    val packageName: String?,
    val subtreeEnd: Int = index,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmptyBounds: Boolean get() = left >= right || top >= bottom
}

/**
 * 整棵无障碍节点树的一遍快照。
 *
 * 采集只发生一次（[fromAccessibilityRoot] / [fromNodeTree]），之后所有判定/提取
 * （找容器、检测输入栏、找标题、头像方向、群聊证据、消息提取）都在本对象的
 * 线性数组上完成，不再触发任何 `getChild` IPC。
 */
class PageSnapshot(
    val nodes: List<SnapshotNode>,
    val screenLeft: Int,
    val screenTop: Int,
    val screenRight: Int,
    val screenBottom: Int,
    val truncated: Boolean,
    val rootPackageName: String?,
) {
    val width: Int get() = (screenRight - screenLeft).coerceAtLeast(0)
    val height: Int get() = (screenBottom - screenTop).coerceAtLeast(0)
    val size: Int get() = nodes.size
    val isEmpty: Boolean get() = nodes.isEmpty()

    operator fun get(index: Int): SnapshotNode = nodes[index]

    /**
     * 左右半屏分界：若 root bounds 有效且比屏幕窄（分屏/小窗），用 root 中心；
     * 否则使用屏幕水平中心。
     */
    val contentCenterX: Int
        get() {
            val screenWidth = screenRight - screenLeft
            val screenCenter = screenLeft + screenWidth / 2
            val root = nodes.firstOrNull() ?: return screenCenter
            return if (screenWidth > 0 && root.width > 0 && root.height > 0 && root.width < screenWidth) {
                root.centerX
            } else {
                screenCenter
            }
        }

    /** 返回节点 [index] 子树最后一个节点下标（非法下标返回 -1）。 */
    fun subtreeEndOf(index: Int): Int {
        if (index !in nodes.indices) return -1
        val node = nodes[index]
        val stored = node.subtreeEnd.coerceIn(index, nodes.lastIndex)
        if (stored > index) return stored
        // 兼容手工构造且未填写 subtreeEnd 的快照：先序序列中按 depth 推导子树末尾。
        var i = index + 1
        while (i < nodes.size && nodes[i].depth > node.depth) i++
        return i - 1
    }

    companion object {

        /**
         * 从真实无障碍根节点单遍采集快照：
         *  * 只复用同一个 [tmpRect] 读取标量；
         *  * 同步计算每个节点的 `subtreeEnd`；
         *  * Android 13（TIRAMISU）以下安全回收子节点，绝不回收传入的 [root]。
         */
        @Suppress("DEPRECATION")
        fun fromAccessibilityRoot(
            root: AccessibilityNodeInfo,
            screenRect: Rect,
            maxDepth: Int = DEFAULT_MAX_DEPTH,
            maxNodes: Int = DEFAULT_MAX_NODES,
        ): PageSnapshot {
            val screenLeft = screenRect.left
            val screenTop = screenRect.top
            val screenRight = screenRect.right
            val screenBottom = screenRect.bottom
            val rootPackageName = try {
                root.packageName?.toString()
            } catch (_: Throwable) {
                null
            }
            if (maxNodes <= 0) {
                return PageSnapshot(
                    nodes = emptyList(),
                    screenLeft = screenLeft,
                    screenTop = screenTop,
                    screenRight = screenRight,
                    screenBottom = screenBottom,
                    truncated = true,
                    rootPackageName = rootPackageName,
                )
            }

            val out = ArrayList<SnapshotNode>(minOf(maxNodes, 256))
            val tmpRect = Rect()
            val depthLimit = maxDepth.coerceAtLeast(0)
            var truncated = false

            fun visit(node: AccessibilityNodeInfo, parentIndex: Int, depth: Int) {
                if (depth > depthLimit || out.size >= maxNodes) {
                    truncated = true
                    return
                }
                val index = out.size
                tmpRect.setEmpty()
                try {
                    node.getBoundsInScreen(tmpRect)
                } catch (_: Throwable) {
                    tmpRect.setEmpty()
                }
                val childCount = try {
                    node.childCount
                } catch (_: Throwable) {
                    0
                }.coerceAtLeast(0)
                val className = try {
                    node.className?.toString()
                } catch (_: Throwable) {
                    null
                }
                val viewId = try {
                    node.viewIdResourceName
                } catch (_: Throwable) {
                    null
                }
                val text = try {
                    normalizeSnapshotText(node.text)
                } catch (_: Throwable) {
                    null
                }
                val desc = try {
                    normalizeSnapshotText(node.contentDescription)
                } catch (_: Throwable) {
                    null
                }
                val visible = try {
                    node.isVisibleToUser
                } catch (_: Throwable) {
                    false
                }
                val pkg = try {
                    node.packageName?.toString()
                } catch (_: Throwable) {
                    null
                }
                out.add(
                    SnapshotNode(
                        index = index,
                        parentIndex = parentIndex,
                        depth = depth,
                        childCount = childCount,
                        className = className,
                        viewId = viewId,
                        text = text,
                        contentDescription = desc,
                        left = tmpRect.left,
                        top = tmpRect.top,
                        right = tmpRect.right,
                        bottom = tmpRect.bottom,
                        isVisibleToUser = visible,
                        packageName = pkg,
                        subtreeEnd = index,
                    ),
                )
                if (depth < depthLimit && childCount > 0) {
                    for (i in 0 until childCount) {
                        if (out.size >= maxNodes) {
                            truncated = true
                            break
                        }
                        val child = try {
                            node.getChild(i)
                        } catch (_: Throwable) {
                            null
                        } ?: continue
                        try {
                            visit(child, index, depth + 1)
                        } finally {
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                try {
                                    child.recycle()
                                } catch (_: Throwable) {
                                    // 某些 ROM 上不可回收：忽略
                                }
                            }
                        }
                    }
                } else if (depth >= depthLimit && childCount > 0) {
                    truncated = true
                }
                if (out.lastIndex > index) {
                    out[index] = out[index].copy(subtreeEnd = out.lastIndex)
                }
            }

            visit(root, -1, 0)
            return PageSnapshot(
                nodes = out,
                screenLeft = screenLeft,
                screenTop = screenTop,
                screenRight = screenRight,
                screenBottom = screenBottom,
                truncated = truncated,
                rootPackageName = rootPackageName,
            )
        }

        /**
         * 从 [NodeTree] 采集快照，纯 JVM 兼容（不依赖 Android Rect 构造），
         * 供 `ChatScreenDetector.detect(NodeTree, ...)` 与 JVM 单测使用。
         */
        fun fromNodeTree(
            root: NodeTree,
            screenLeft: Int,
            screenTop: Int,
            screenRight: Int,
            screenBottom: Int,
            maxDepth: Int = DEFAULT_MAX_DEPTH,
            maxNodes: Int = DEFAULT_MAX_NODES,
        ): PageSnapshot {
            if (maxNodes <= 0) {
                return PageSnapshot(
                    nodes = emptyList(),
                    screenLeft = screenLeft,
                    screenTop = screenTop,
                    screenRight = screenRight,
                    screenBottom = screenBottom,
                    truncated = true,
                    rootPackageName = null,
                )
            }

            val out = ArrayList<SnapshotNode>(minOf(maxNodes, 256))
            val depthLimit = maxDepth.coerceAtLeast(0)
            var truncated = false

            fun visit(node: NodeTree, parentIndex: Int, depth: Int) {
                if (depth > depthLimit || out.size >= maxNodes) {
                    truncated = true
                    return
                }
                val index = out.size
                val bounds = node.nodeBounds
                val childCount = node.childCount.coerceAtLeast(0)
                out.add(
                    SnapshotNode(
                        index = index,
                        parentIndex = parentIndex,
                        depth = depth,
                        childCount = childCount,
                        className = node.className,
                        viewId = node.viewIdResourceName,
                        text = normalizeSnapshotText(node.text),
                        contentDescription = normalizeSnapshotText(node.contentDescription),
                        left = bounds.left,
                        top = bounds.top,
                        right = bounds.right,
                        bottom = bounds.bottom,
                        isVisibleToUser = node.isVisibleToUser,
                        packageName = null,
                        subtreeEnd = index,
                    ),
                )
                if (depth < depthLimit && childCount > 0) {
                    for (i in 0 until childCount) {
                        if (out.size >= maxNodes) {
                            truncated = true
                            break
                        }
                        val child = node.child(i) ?: continue
                        visit(child, index, depth + 1)
                    }
                } else if (depth >= depthLimit && childCount > 0) {
                    truncated = true
                }
                if (out.lastIndex > index) {
                    out[index] = out[index].copy(subtreeEnd = out.lastIndex)
                }
            }

            visit(root, -1, 0)
            return PageSnapshot(
                nodes = out,
                screenLeft = screenLeft,
                screenTop = screenTop,
                screenRight = screenRight,
                screenBottom = screenBottom,
                truncated = truncated,
                rootPackageName = null,
            )
        }
    }
}
