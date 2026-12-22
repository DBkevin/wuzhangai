package com.google.android.accessibility.selecttospeak

import android.view.accessibility.AccessibilityEvent
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Region
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.tencent.mm.assistant.WeChatReadService

/**
 * 无障碍服务入口 —— 类名伪装层。
 *
 * ============================ 伪装目的与边界 ============================
 * 目的（PRD 模块 1.1）：
 *   微信会对"第三方无障碍服务"做节点混淆，导致 canRetrieveWindowContent 只能拿到
 *   空文本节点。把服务类名与 serviceInfo.packageName 呈现为系统级"选择朗读
 *   （Select to Speak）"，可以让微信按系统朗读服务对待，从而拿到真实 View 树，
 *   使标题栏与消息列表的 text 可读。
 *
 * 边界（PRD 第一章第 6、7 条）：
 *   * 伪装只服务于"读取"，不服务于"操作微信"。
 *   * 本服务在 accessibility_service_config.xml 中不声明 canPerformGestures，
 *     也不声明任何写入/手势能力。
 *   * 全工程不存在任何写入类调用：无障碍 action 注入（点击/输入/滚动/粘贴）、
 *     手势注入、SET_TEXT/INPUT 类事件 action，一律为零。
 *   * 本类只覆写 onServiceConnected 以设置伪装包名，其余行为完全继承只读实现。
 * =======================================================================
 */
class SelectToSpeakService : WeChatReadService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        applyDisguisePackageName()
        allowNormalTouchWhileExploring()
    }

    /**
     * 保留系统触摸探索状态（微信 8.0.81 靠它判断无障碍可用），同时把全屏设为
     * 触摸探索透传区域：单击/滑动按原生触摸事件交给微信，不需要“两次触摸”。
     * 这是把系统的手势探索截流排除掉，不发送任何手势、点击或输入 action。
     */
    private fun allowNormalTouchWhileExploring() {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            val wm = getSystemService(WindowManager::class.java) ?: return
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                val fullScreen = Region(0, 0, metrics.widthPixels, metrics.heightPixels)
                setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, fullScreen)
            }
        } catch (_: Throwable) {
            // 透传区域设置失败不应影响只读识别本身
        }
    }

    /**
     * 将 serviceInfo 的包名标识呈现为 com.google.android.accessibility.selecttospeak。
     *
     * 关键说明（踩坑记录）：
     *   AccessibilityServiceInfo.packageNames 有两个语义叠在一起 —— 它既是"服务身份标识"，
     *   也是系统投递事件的"包名过滤器"。若只填伪装包名，微信（com.tencent.mm）的事件会被
     *   系统全部过滤掉，服务收不到任何回调（表现为：服务已绑定、但永远不读取、无浮窗）。
     *
     *   因此这里同时保留两个条目：
     *     [0] com.google.android.accessibility.selecttospeak  —— 伪装身份（PRD 1.1 要求）
     *     [1] com.tencent.mm                                  —— 事件来源，必须保留才能只读微信
     *
     *   这不扩大任何能力：仍然只有 canRetrieveWindowContent + 两种窗口事件，
     *   依旧没有任何写入/手势能力。
     */
    private fun applyDisguisePackageName() {
        try {
            val info = serviceInfo ?: return
            info.packageNames = arrayOf(DISGUISED_PACKAGE_NAME, WECHAT_PACKAGE)
            // WeChat 8.0.81 起：未被其无障碍白名单放行时，微信会通过
            // MMAccessibilityDelegateWrap.onInitializeAccessibilityNodeInfo 清空节点。
            // 系统处于触摸探索模式时微信 AccUtil.isAccessibilityEnabled() 为真，
            // 不再清空节点。本服务只声明并请求触摸探索，不实现手势发送/点击/输入能力。
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
            serviceInfo = info
        } catch (_: Throwable) {
            // 伪装失败不影响只读能力本身，静默降级。
        }
    }

    /**
     * 显式声明：本服务不消费任何"操作类"事件。
     * 保留空实现只是为了把边界写在最显眼的位置，便于审计。
     */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 事件处理全部在父类只读实现中；此处不添加任何交互逻辑。
        super.onAccessibilityEvent(event)
    }

    companion object {
        /** 伪装包名（PRD 硬性要求，不得修改、不得移除）。 */
        const val DISGUISED_PACKAGE_NAME = "com.google.android.accessibility.selecttospeak"

        /** 事件来源包名：必须留在 packageNames 里，否则收不到微信事件。 */
        const val WECHAT_PACKAGE = "com.tencent.mm"
    }
}
