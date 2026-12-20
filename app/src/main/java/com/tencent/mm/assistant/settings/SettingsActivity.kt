package com.tencent.mm.assistant.settings

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.tencent.mm.assistant.AssistantApp
import com.tencent.mm.assistant.R
import com.tencent.mm.assistant.util.SettingsStore

/**
 * T5-P1-18：中控 URL 展示/保存安全工具。
 *  * 路径段设备密钥视觉掩码，避免设置页屏幕/截图泄露 token；
 *  * 校验生产 URL 是否使用 https://；
 *  * 本工具及设置页保存流程绝不打印任何 URL / token 日志。
 */
object CenterUrlSecurity {
    private val KF_TOKEN_REGEX = Regex("""(?i)(/kf/)([^/?#]+)""")

    fun maskCenterUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        return trimmed.replace(KF_TOKEN_REGEX, "$1***")
    }

    fun isHttps(url: String): Boolean =
        url.trim().startsWith("https://", ignoreCase = true)

    /** 非空中控地址仅允许 http:// 或 https:// scheme（兼容内网 HTTP 联调）。 */
    fun isHttpOrHttps(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
    }
}

/**
 * 设置页（PRD 模块 4）：
 *  * 中控地址
 *  * 客服账号别名（微信号读不到时的兜底标识）
 *  * N（最近 N 条可见消息，默认 20）
 *  * OCR 降级开关（默认关闭；本版本仅保留开关与占位实现，默认路径始终是无障碍读取）
 *  * 本地日志开关（只记录时间戳/包名/read_status/HTTP 状态码）
 *  * 一键跳转系统无障碍设置与悬浮窗权限
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: SettingsStore
    private lateinit var urlInput: EditText
    private lateinit var aliasInput: EditText
    private lateinit var nInput: EditText
    private lateinit var ocrSwitch: Switch
    private lateinit var logSwitch: Switch
    private lateinit var profileSwitch: Switch
    private lateinit var opacityLabel: TextView
    private lateinit var opacityBar: SeekBar

    /** 打开设置页时的原始中控 URL 与掩码展示值；未编辑保存时必须保留原 token。 */
    private var initialCenterUrl: String = ""
    private var displayedMaskedUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AssistantApp.global?.settings ?: SettingsStore(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(20))
        }

        root.addView(label(getString(R.string.settings_center_url)))
        initialCenterUrl = settings.centerUrl
        val maskedCenterUrl = CenterUrlSecurity.maskCenterUrl(initialCenterUrl)
        displayedMaskedUrl = if (maskedCenterUrl != initialCenterUrl) maskedCenterUrl else null
        urlInput = EditText(this).apply {
            hint = getString(R.string.settings_center_url_hint)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(displayedMaskedUrl ?: initialCenterUrl)
        }
        root.addView(urlInput)
        displayedMaskedUrl?.let { masked ->
            root.addView(TextView(this).apply {
                text = getString(R.string.settings_center_url_masked_note)
                textSize = 11f
                setPadding(0, dp(4), 0, 0)
            })
            // 若用户直接在掩码文本上改动而非重填完整地址，保存时拒绝写入损坏的 URL。
            urlInput.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && urlInput.text.toString() == masked) {
                    urlInput.setSelection(0, urlInput.text.length)
                }
            }
        }

        root.addView(label(getString(R.string.settings_service_alias)))
        aliasInput = EditText(this).apply {
            hint = getString(R.string.settings_service_alias_hint)
            inputType = InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(settings.serviceAlias)
        }
        root.addView(aliasInput)

        root.addView(label(getString(R.string.settings_max_messages)))
        nInput = EditText(this).apply {
            hint = SettingsStore.DEFAULT_MAX_MESSAGES.toString()
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(settings.maxMessages.toString())
        }
        root.addView(nInput)

        ocrSwitch = Switch(this).apply {
            text = getString(R.string.settings_ocr_switch)
            isChecked = settings.ocrFallbackEnabled
        }
        root.addView(ocrSwitch)

        logSwitch = Switch(this).apply {
            text = getString(R.string.settings_log_switch)
            isChecked = settings.localLogEnabled
        }
        root.addView(logSwitch)

        profileSwitch = Switch(this).apply {
            text = getString(R.string.settings_profile_switch)
            isChecked = settings.profileReadEnabled
        }
        root.addView(profileSwitch)

        // 悬浮窗不透明度
        opacityLabel = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(12), 0, dp(4))
            text = getString(R.string.settings_opacity_fmt, settings.overlayOpacityPercent)
        }
        root.addView(opacityLabel)

        opacityBar = SeekBar(this).apply {
            max = SettingsStore.MAX_OPACITY - SettingsStore.MIN_OPACITY
            progress = settings.overlayOpacityPercent - SettingsStore.MIN_OPACITY
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val percent = progress + SettingsStore.MIN_OPACITY
                    opacityLabel.text = getString(R.string.settings_opacity_fmt, percent)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        root.addView(opacityBar)

        root.addView(button(getString(R.string.settings_btn_save)) {
            if (persistInputs()) finish()
        })

        root.addView(button(getString(R.string.settings_btn_accessibility)) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button(getString(R.string.settings_btn_overlay)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName"),
                ),
            )
        })
        root.addView(button(getString(R.string.settings_btn_view_log)) {
            startActivity(Intent(this@SettingsActivity, LocalLogActivity::class.java))
        })

        root.addView(TextView(this).apply {
            text = getString(R.string.settings_readonly_note)
            textSize = 12f
            setPadding(0, dp(16), 0, 0)
        })

        setContentView(root)
    }

    private fun persistInputs(): Boolean {
        val entered = urlInput.text.toString().trim()
        val masked = displayedMaskedUrl
        val resolvedUrl = when {
            masked != null && entered == masked -> initialCenterUrl
            entered.contains("***") -> {
                Toast.makeText(this, getString(R.string.settings_center_url_masked_error), Toast.LENGTH_LONG).show()
                return false
            }
            else -> entered
        }
        if (resolvedUrl.isNotBlank() && !CenterUrlSecurity.isHttpOrHttps(resolvedUrl)) {
            Toast.makeText(this, getString(R.string.settings_center_url_scheme_error), Toast.LENGTH_LONG).show()
            return false
        }
        // 注意：此处保存 URL 不打印任何日志（含路径段设备密钥，遵守零日志泄露）。
        settings.saveAll(
            centerUrl = resolvedUrl,
            serviceAlias = aliasInput.text.toString(),
            maxMessages = nInput.text.toString().toIntOrNull() ?: SettingsStore.DEFAULT_MAX_MESSAGES,
            ocrFallbackEnabled = ocrSwitch.isChecked,
            localLogEnabled = logSwitch.isChecked,
            profileReadEnabled = profileSwitch.isChecked,
            overlayOpacityPercent = opacityBar.progress + SettingsStore.MIN_OPACITY,
        )
        initialCenterUrl = resolvedUrl
        displayedMaskedUrl = null
        if (resolvedUrl.isNotBlank() && !CenterUrlSecurity.isHttps(resolvedUrl)) {
            Toast.makeText(this, getString(R.string.settings_center_url_https_warning), Toast.LENGTH_LONG).show()
        }
        return true
    }

    private fun label(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setPadding(0, dp(12), 0, dp(4))
        }

    private fun button(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
