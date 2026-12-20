package com.tencent.mm.assistant.util

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * 设置持久化。
 *
 * 只保存"配置"，不保存任何聊天内容：
 *  中控地址 / 客服账号别名 / N / OCR 开关 / 本地日志开关 / device_id 派生值。
 *  当前会话消息永远只在内存中，会话切换即清空。
 *
 * 性能：所有高频 getter 直接读取内存不可变快照 [SettingsSnapshot]，
 * 热路径 0 次 SharedPreferences 锁、0 次 URI 解析；写入或外部偏好变化时刷新快照。
 */
class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 不可变设置快照：feedbackUrl 在刷新时一次性预计算。 */
    internal data class SettingsSnapshot(
        val centerUrl: String,
        val feedbackUrlOverride: String,
        val feedbackUrl: String,
        val serviceAlias: String,
        val cachedWechatId: String,
        val serviceAccountId: String,
        val maxMessages: Int,
        val ocrFallbackEnabled: Boolean,
        val localLogEnabled: Boolean,
        val profileReadEnabled: Boolean,
        val overlayOpacityPercent: Int,
        val floatingBallY: Int,
        val lastChannelRaw: String,
        val lastOperatorRaw: String,
    )

    private val snapshotRef = AtomicReference<SettingsSnapshot>()

    /** 强引用监听器：SharedPreferences 内部只持弱引用，必须由本对象保活。 */
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        refreshSnapshot()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        refreshSnapshot()
    }

    private fun refreshSnapshot() {
        snapshotRef.set(readSnapshot())
    }

    private fun readSnapshot(): SettingsSnapshot {
        val center = prefs.getString(KEY_CENTER_URL, "").orEmpty().trim()
        val override = prefs.getString(KEY_FEEDBACK_URL, "").orEmpty().trim()
        val alias = prefs.getString(KEY_SERVICE_ALIAS, "").orEmpty().trim()
        val cachedId = prefs.getString(KEY_CACHED_WECHAT_ID, "").orEmpty().trim()
        val feedback = if (override.isNotBlank()) override else deriveFeedbackUrl(center)
        return SettingsSnapshot(
            centerUrl = center,
            feedbackUrlOverride = override,
            feedbackUrl = feedback,
            serviceAlias = alias,
            cachedWechatId = cachedId,
            serviceAccountId = cachedId.ifBlank { alias },
            maxMessages = prefs.getInt(KEY_MAX_MESSAGES, DEFAULT_MAX_MESSAGES)
                .coerceIn(MIN_MESSAGES, MAX_MESSAGES),
            ocrFallbackEnabled = prefs.getBoolean(KEY_OCR_ENABLED, false),
            localLogEnabled = prefs.getBoolean(KEY_LOCAL_LOG, false),
            profileReadEnabled = prefs.getBoolean(KEY_PROFILE_READ, true),
            overlayOpacityPercent = prefs.getInt(KEY_OVERLAY_OPACITY, DEFAULT_OPACITY)
                .coerceIn(MIN_OPACITY, MAX_OPACITY),
            floatingBallY = prefs.getInt(KEY_FLOATING_BALL_Y, -1),
            lastChannelRaw = prefs.getString(KEY_LAST_CHANNEL, "").orEmpty(),
            lastOperatorRaw = prefs.getString(KEY_LAST_OPERATOR, "").orEmpty(),
        )
    }

    private fun snapshot(): SettingsSnapshot = snapshotRef.get()

    // ------------------------------------------------------------ 中控

    /** 上报接口地址，例如 http://10.0.0.5:8080/ingest 。 */
    var centerUrl: String
        get() = snapshot().centerUrl
        set(value) {
            val trimmed = value.trim()
            prefs.edit().putString(KEY_CENTER_URL, trimmed).apply()
            refreshSnapshot()
        }

    /**
     * 反馈接口地址。
     * 默认从中控地址派生：同源 + /feedback；也允许显式覆盖。
     */
    var feedbackUrlOverride: String
        get() = snapshot().feedbackUrlOverride
        set(value) {
            val trimmed = value.trim()
            prefs.edit().putString(KEY_FEEDBACK_URL, trimmed).apply()
            refreshSnapshot()
        }

    val feedbackUrl: String
        get() = snapshot().feedbackUrl

    // ------------------------------------------------------------ 客服账号

    /**
     * 客服账号别名（设备上手动填写一次）。
     * 微信号可从微信「我」页读取并缓存，见 [cachedWechatId]。
     */
    var serviceAlias: String
        get() = snapshot().serviceAlias
        set(value) {
            val trimmed = value.trim()
            prefs.edit().putString(KEY_SERVICE_ALIAS, trimmed).apply()
            refreshSnapshot()
        }

    /** 从微信「我」页读取到的微信号缓存（仅此一个标识，非聊天内容）。 */
    var cachedWechatId: String
        get() = snapshot().cachedWechatId
        set(value) {
            val trimmed = value.trim()
            prefs.edit().putString(KEY_CACHED_WECHAT_ID, trimmed).apply()
            refreshSnapshot()
        }

    /**
     * 回传给中控的 service_account_id。
     * 优先级：微信「我」页微信号 > 设备上配置的别名。
     */
    val serviceAccountId: String
        get() = snapshot().serviceAccountId

    // ------------------------------------------------------------ 采集参数

    /** 最近 N 条可见消息，默认 20。 */
    var maxMessages: Int
        get() = snapshot().maxMessages
        set(value) {
            prefs.edit()
                .putInt(KEY_MAX_MESSAGES, value.coerceIn(MIN_MESSAGES, MAX_MESSAGES))
                .apply()
            refreshSnapshot()
        }

    /** OCR 降级开关：默认关闭。 */
    var ocrFallbackEnabled: Boolean
        get() = snapshot().ocrFallbackEnabled
        set(value) {
            prefs.edit().putBoolean(KEY_OCR_ENABLED, value).apply()
            refreshSnapshot()
        }

    /** 本地日志开关。开启后也只记录时间戳/包名/read_status/HTTP 状态码。 */
    var localLogEnabled: Boolean
        get() = snapshot().localLogEnabled
        set(value) {
            prefs.edit().putBoolean(KEY_LOCAL_LOG, value).apply()
            refreshSnapshot()
        }

    /**
     * 个人资料页微信号读取开关（默认开启）。
     *
     * 说明：这是对原始"只回传四类字段"边界的一次**显式扩展**，
     * 仅在人工打开某个人的资料页时读取其微信号，用于中控做跨客服同一人匹配。
     * 关闭后完全不读取资料页。
     */
    var profileReadEnabled: Boolean
        get() = snapshot().profileReadEnabled
        set(value) {
            prefs.edit().putBoolean(KEY_PROFILE_READ, value).apply()
            refreshSnapshot()
        }

    /**
     * 悬浮窗背景不透明度（百分比，30~100，默认 78）。
     *
     * 100 = 完全不透明；数值越小越透，越能看清下面的微信界面。
     */
    var overlayOpacityPercent: Int
        get() = snapshot().overlayOpacityPercent
        set(value) {
            prefs.edit()
                .putInt(KEY_OVERLAY_OPACITY, value.coerceIn(MIN_OPACITY, MAX_OPACITY))
                .apply()
            refreshSnapshot()
        }

    // ------------------------------------------------------------ WP-27 悬浮球记忆（零聊天隐私）

    /** 悬浮球停靠的 Y 坐标（px）；-1 表示尚未拖动过，使用默认 35% 高度。 */
    var floatingBallY: Int
        get() = snapshot().floatingBallY
        set(value) {
            prefs.edit().putInt(KEY_FLOATING_BALL_Y, value).apply()
            refreshSnapshot()
        }

    /** 上次所选渠道（`sourceOne\u0001sourceTwo`，只记渠道名，不含任何聊天内容）。 */
    var lastChannelRaw: String
        get() = snapshot().lastChannelRaw
        set(value) {
            prefs.edit().putString(KEY_LAST_CHANNEL, value).apply()
            refreshSnapshot()
        }

    /** 上次所选引流运营（`id\u0001name`，id 可为空表示无运营）。 */
    var lastOperatorRaw: String
        get() = snapshot().lastOperatorRaw
        set(value) {
            prefs.edit().putString(KEY_LAST_OPERATOR, value).apply()
            refreshSnapshot()
        }

    // ------------------------------------------------------------ 批量保存

    /**
     * 设置页批量保存：所有字段合并为单次 `prefs.edit()...apply()`，
     * 避免多次磁盘提交与多次快照刷新。
     */
    fun saveAll(
        centerUrl: String,
        serviceAlias: String,
        maxMessages: Int,
        ocrFallbackEnabled: Boolean,
        localLogEnabled: Boolean,
        profileReadEnabled: Boolean,
        overlayOpacityPercent: Int,
    ) {
        prefs.edit()
            .putString(KEY_CENTER_URL, centerUrl.trim())
            .putString(KEY_SERVICE_ALIAS, serviceAlias.trim())
            .putInt(KEY_MAX_MESSAGES, maxMessages.coerceIn(MIN_MESSAGES, MAX_MESSAGES))
            .putBoolean(KEY_OCR_ENABLED, ocrFallbackEnabled)
            .putBoolean(KEY_LOCAL_LOG, localLogEnabled)
            .putBoolean(KEY_PROFILE_READ, profileReadEnabled)
            .putInt(KEY_OVERLAY_OPACITY, overlayOpacityPercent.coerceIn(MIN_OPACITY, MAX_OPACITY))
            .apply()
        refreshSnapshot()
    }

    // ------------------------------------------------------------ device_id

    /**
     * device_id = android_id 的 SHA-256 哈希（不持久化明文 android_id）。
     */
    val deviceId: String by lazy { hashAndroidId() }

    private fun hashAndroidId(): String {
        val raw = try {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) {
            null
        } ?: return UNKNOWN_DEVICE_ID
        return sha256Hex(raw)
    }

    private fun sha256Hex(input: String): String = try {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        digest.joinToString(separator = "") { b -> "%02x".format(b) }
    } catch (_: Exception) {
        UNKNOWN_DEVICE_ID
    }

    companion object {
        const val PREFS_NAME = "kf_settings"

        private const val KEY_CENTER_URL = "center_url"
        private const val KEY_FEEDBACK_URL = "feedback_url"
        private const val KEY_SERVICE_ALIAS = "service_alias"
        private const val KEY_CACHED_WECHAT_ID = "cached_wechat_id"
        private const val KEY_MAX_MESSAGES = "max_messages"
        private const val KEY_OCR_ENABLED = "ocr_fallback_enabled"
        private const val KEY_LOCAL_LOG = "local_log_enabled"
        private const val KEY_PROFILE_READ = "profile_read_enabled"
        private const val KEY_OVERLAY_OPACITY = "overlay_opacity_percent"
        private const val KEY_FLOATING_BALL_Y = "floating_ball_y"
        private const val KEY_LAST_CHANNEL = "last_channel_choice"
        private const val KEY_LAST_OPERATOR = "last_operator_choice"

        /** 悬浮窗不透明度默认值（百分比）。65% 兼顾可读性与"能看清背后微信"的需求。 */
        const val DEFAULT_OPACITY = 65
        const val MIN_OPACITY = 30
        const val MAX_OPACITY = 100

        // 默认 20：手机号等关键信息常在最近几条之前，N=5 会漏掉顾客刚发的手机号，
        // 导致中控无法做手机号自动匹配/补录。
        const val DEFAULT_MAX_MESSAGES = 20
        const val MIN_MESSAGES = 1
        const val MAX_MESSAGES = 20

        const val UNKNOWN_DEVICE_ID = "unknown_device"

        /**
         * 由上报地址派生反馈地址：同 scheme+authority，路径替换为 /feedback（或追加）。
         *
         *  * 丢弃 query / fragment；
         *  * 归一化尾斜杠（`.../ingest/` -> `.../feedback`）；
         *  * 仅允许 http / https scheme，其余返回空串。
         */
        fun deriveFeedbackUrl(centerUrl: String): String {
            val url = centerUrl.trim()
            if (url.isBlank()) return ""
            return try {
                val parsed = java.net.URI(url)
                val scheme = parsed.scheme?.lowercase() ?: return ""
                if (scheme != "http" && scheme != "https") return ""
                val authority = parsed.authority ?: return ""
                if (authority.isBlank()) return ""
                var normalizedPath = parsed.path.orEmpty()
                while (normalizedPath.endsWith("/")) {
                    normalizedPath = normalizedPath.dropLast(1)
                }
                val base = normalizedPath.substringBeforeLast('/', "")
                val feedbackPath = if (base.isEmpty() || base == "/") "/feedback" else "$base/feedback"
                "$scheme://$authority$feedbackPath"
            } catch (_: Exception) {
                ""
            }
        }
    }
}

/**
 * 上次所选渠道 / 引流运营的纯函数编解码（WP-27），便于 JVM 单测。
 *
 * 只保存渠道与运营名称，**绝不**保存聊天内容、会话标题或对方微信号明文（本地零隐私落盘铁律）。
 */
object LastChoiceMemory {
    private const val SEP = "\u0001"

    data class Channel(val sourceOne: String, val sourceTwo: String)

    data class Operator(val id: String, val name: String)

    fun encodeChannel(sourceOne: String, sourceTwo: String): String =
        sourceOne.trim() + SEP + sourceTwo.trim()

    fun decodeChannel(raw: String?): Channel? {
        val parts = split(raw) ?: return null
        if (parts[0].isEmpty()) return null
        return Channel(parts[0], parts[1])
    }

    fun encodeOperator(id: String?, name: String?): String =
        (id?.trim().orEmpty()) + SEP + (name?.trim().orEmpty())

    fun decodeOperator(raw: String?): Operator? {
        val parts = split(raw) ?: return null
        if (parts[1].isEmpty()) return null
        return Operator(parts[0], parts[1])
    }

    private fun split(raw: String?): List<String>? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val parts = text.split(SEP)
        if (parts.size != 2) return null
        return parts
    }
}
