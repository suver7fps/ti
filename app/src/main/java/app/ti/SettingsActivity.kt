package app.ti

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Daily reminder: on/off and time. */
class SettingsActivity : ComponentActivity() {

    private lateinit var toggle: Switch
    private lateinit var timeRow: View
    private lateinit var timeText: TextView
    private lateinit var blocked: View

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        refresh() // the user may be back from the system settings
    }

    private fun refresh() {
        val on = Reminder.isOn(this)
        toggle.isChecked = on
        timeText.text = "%02d:%02d".format(Reminder.time(this) / 60, Reminder.time(this) % 60)
        timeRow.isEnabled = on
        timeRow.alpha = if (on) 1f else 0.4f
        blocked.visibility = if (on && !Reminder.allowed(this)) View.VISIBLE else View.GONE
    }

    private fun setOn(on: Boolean) {
        if (on == Reminder.isOn(this)) return // refresh() also lands here
        Reminder.set(this, on = on)
        if (on && Build.VERSION.SDK_INT >= 33 && !Reminder.allowed(this)) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        refresh()
    }

    private fun pickTime() {
        val now = Reminder.time(this)
        TimePickerDialog(this, { _, h, m -> Reminder.set(this, time = h * 60 + m); refresh() }, now / 60, now % 60, true).show()
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, sp: Float, color: Int = Color.WHITE) =
        TextView(this).apply { this.text = text; textSize = sp; setTextColor(color) }

    private fun row() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56); setPadding(dp(20), 0, dp(20), 0)
    }

    private fun buildUi(): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        column.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        val wide = { LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT) }
        val stretch = { LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) }

        column.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(12), dp(4))
            addView(label("←", 20f).apply {
                contentDescription = "Назад"; gravity = Gravity.CENTER; minWidth = dp(48); minHeight = dp(48)
                setOnClickListener { finish() }
            })
            addView(label("Настройки", 18f).apply { setPadding(dp(8), 0, 0, 0) }, stretch())
        }, wide())

        toggle = Switch(this).apply {
            text = "Напоминать о селфи"; textSize = 17f; setTextColor(Color.WHITE)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(ImageUtils.YELLOW, 0xFFB0B0B0.toInt()))
            trackTintList = ColorStateList(states, intArrayOf(ImageUtils.YELLOW, 0xFF808080.toInt()))
            setOnCheckedChangeListener { _, on -> setOn(on) }
        }
        column.addView(row().apply { addView(toggle, LinearLayout.LayoutParams(0, dp(56), 1f)) }, wide())

        timeText = label("", 20f, ImageUtils.YELLOW)
        timeRow = row().apply {
            addView(label("Время", 17f), stretch())
            addView(timeText)
            setOnClickListener { pickTime() }
        }
        column.addView(timeRow, wide())

        column.addView(label("Если сегодняшний снимок уже есть, напоминания не будет. Сутки начинаются в 5 утра.", 14f, 0xFFB0B0B0.toInt())
            .apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }, wide())

        blocked = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), 0)
            addView(label("Уведомления приложения выключены в настройках телефона, поэтому напоминание не появится.", 15f))
            addView(label("Включить уведомления", 15f, Color.BLACK).apply {
                background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(ImageUtils.YELLOW) }
                setPadding(dp(18), dp(10), dp(18), dp(10))
                setOnClickListener {
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        }
        column.addView(blocked, wide())
        return column
    }
}
