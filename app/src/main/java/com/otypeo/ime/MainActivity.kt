package com.otypeo.ime

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/** Setup guide and in-app test field for the OtypeO input method. */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var statusView: TextView
    private lateinit var overlayButton: TextView
    private lateinit var chineseSwitch: Switch
    private lateinit var largeTextSwitch: Switch
    private lateinit var editTest: EditText

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(Prefs.NAME, MODE_PRIVATE)

        val root = ScrollView(this).apply { setBackgroundColor(COLOR_BG) }
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(0, bars.top, 0, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            }
            insets
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22f), dp(18f), dp(22f), dp(32f))
        }
        root.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        content.addView(TextView(this).apply {
            text = "OtypeO"
            textSize = 34f
            setTextColor(COLOR_ACCENT)
            typeface = Typeface.DEFAULT_BOLD
        })
        content.addView(margin(TextView(this).apply {
            text = "手柄友好的环形输入法"
            textSize = 14f
            setTextColor(COLOR_MUTED)
        }, top = 2))

        statusView = margin(TextView(this).apply {
            textSize = 14f
            setTextColor(COLOR_TEXT)
            setLineSpacing(dp(3f).toFloat(), 1f)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = rounded(COLOR_CARD, 12f, COLOR_STROKE)
        }, top = 18)
        content.addView(statusView)

        content.addView(margin(makeButton("① 启用 OtypeO 输入法", primary = true) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }, top = 18))

        content.addView(margin(makeButton("② 设为当前输入法", primary = false) {
            val imm = getSystemService(InputMethodManager::class.java)
            imm.showInputMethodPicker()
        }, top = 10))

        overlayButton = margin(makeButton("③ 授予「显示在其他应用的上层」权限", primary = false) {
            openOverlayPermissionSettings()
        }, top = 10)
        content.addView(overlayButton)

        content.addView(margin(makeButton("④ 在下方测试框唤起输入法", primary = false) {
            editTest.requestFocus()
            val imm = getSystemService(InputMethodManager::class.java)
            editTest.postDelayed({ imm.showSoftInput(editTest, InputMethodManager.SHOW_IMPLICIT) }, 120)
        }, top = 10))

        editTest = margin(EditText(this).apply {
            hint = "在这里用环形键盘输入…"
            textSize = 18f
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_MUTED)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            background = rounded(COLOR_CARD, 14f, COLOR_STROKE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            minLines = 3
            typeface = Typeface.DEFAULT
        }, top = 18)
        content.addView(editTest, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        chineseSwitch = margin(Switch(this).apply {
            text = "中文拼音模式"
            textSize = 15f
            setTextColor(COLOR_TEXT)
            isChecked = prefs.getBoolean(Prefs.KEY_CHINESE, true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(Prefs.KEY_CHINESE, checked).apply()
            }
        }, top = 14)
        content.addView(chineseSwitch)

        largeTextSwitch = margin(Switch(this).apply {
            text = "大字模式（老花眼更友好）"
            textSize = 15f
            setTextColor(COLOR_TEXT)
            isChecked = prefs.getBoolean(Prefs.KEY_LARGE_TEXT, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(Prefs.KEY_LARGE_TEXT, checked).apply()
            }
        }, top = 8)
        content.addView(largeTextSwitch)

        content.addView(margin(TextView(this).apply {
            text = "手柄操作\n" +
                "• 左摇杆：在外环转动选择字母 / 功能键\n" +
                "• 按下左摇杆（L3）或 A：确认\n" +
                "• 中文模式下确认字母后，内环弹出备选字\n" +
                "• 右摇杆：在内环转动选择备选字，按下右摇杆（R3）上屏\n" +
                "• 候选超过 12 个自动分页：L1/R1 翻页；PageUp/PageDown 逐格转到底会滚到下一页\n" +
                "• 点中间圆弹出四向气泡：上=上一页，下=下一页，左=删除（有拼音先删字母，否则删文本），右=空格（中心无拼音时才能打）\n" +
                "• 长按中间圆不动 3 秒：按下时中心圆外侧是满圈进度条，随后倒着缩短，走完收起键盘\n" +
                "• B 退格 · X 空格 · Y 回车 · 十字键逐格移动\n" +
                "• 触摸：在环上滑动选择（像转盘电话），中心圆同步显示当前字母并加下划线，抬手确认后下划线消失\n" +
                "• 齿轮 ⚙：切换中/英、灵敏度、候选气泡浓淡、震动、大字模式、隐藏键盘"
            textSize = 13.5f
            setTextColor(COLOR_MUTED)
            setLineSpacing(dp(3f).toFloat(), 1f)
        }, top = 22))

        content.addView(margin(TextView(this).apply {
            text = "提示：OtypeO 的环形键盘以悬浮窗形式画在光标周围，这样才能在手柄操控时不遮挡、不挤压你正在使用的 App。请完成上面 ①～③ 三步，然后在任意输入框点一下即可弹出环形键盘。"
            textSize = 12.5f
            setTextColor(COLOR_MUTED)
        }, top = 16))

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        val saved = prefs.getBoolean(Prefs.KEY_CHINESE, true)
        if (chineseSwitch.isChecked != saved) {
            chineseSwitch.isChecked = saved
        }
        val savedLarge = prefs.getBoolean(Prefs.KEY_LARGE_TEXT, false)
        if (largeTextSwitch.isChecked != savedLarge) {
            largeTextSwitch.isChecked = savedLarge
        }
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun updateStatus() {
        val imm = getSystemService(InputMethodManager::class.java)
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val isCurrent = current?.startsWith("$packageName/") == true
        val imeLine = when {
            isCurrent -> "输入法：OtypeO ✓ 已就绪"
            enabled -> "输入法：已启用，但还不是当前输入法（请点 ② 选择 OtypeO）"
            else -> "输入法：尚未启用（请点 ① 在系统设置中启用 OtypeO）"
        }
        val overlayGranted = Settings.canDrawOverlays(this)
        val overlayLine = if (overlayGranted) {
            "悬浮窗权限：✓ 已授予"
        } else {
            "悬浮窗权限：未授予（请点 ③ 开启，否则环形键盘无法接收手柄摇杆输入）"
        }
        statusView.text = "$imeLine\n$overlayLine"
        statusView.setTextColor(if (isCurrent && overlayGranted) COLOR_CYAN else COLOR_TEXT)
        overlayButton.text = if (overlayGranted) {
            "③ 悬浮窗权限已授予 ✓（点此可修改）"
        } else {
            "③ 授予「显示在其他应用的上层」权限"
        }
    }

    private fun <T : View> margin(view: T, top: Int = 0): T {
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(top.toFloat())
        view.layoutParams = lp
        return view
    }

    private fun rounded(fill: Int, radiusDp: Float, stroke: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1f), stroke)
        }
    }

    private fun makeButton(label: String, primary: Boolean, onClick: () -> Unit): TextView {
        val bg = if (primary) rounded(COLOR_ACCENT, 14f, COLOR_ACCENT) else rounded(COLOR_CARD, 14f, COLOR_STROKE)
        val ripple = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, null)
        return TextView(this).apply {
            text = label
            textSize = 16f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (primary) COLOR_BG else COLOR_TEXT)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            background = ripple
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    companion object {
        private val COLOR_BG = 0xFF10131C.toInt()
        private val COLOR_CARD = 0xFF171C28.toInt()
        private val COLOR_STROKE = 0xFF2E3850.toInt()
        private val COLOR_ACCENT = 0xFFFFC857.toInt()
        private val COLOR_CYAN = 0xFF4DD0E1.toInt()
        private val COLOR_TEXT = 0xFFF4F6FA.toInt()
        private val COLOR_MUTED = 0xFF9AA4B8.toInt()
    }
}