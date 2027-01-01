// SPDX-License-Identifier: AGPL-3.0-only
// Cockpit layout and palette adapted from DiPlay/DiAuto; see docs/OKAVANGO-DEVELOPMENT.md.
package com.coorlay.coolray

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.coorlay.UiText.tr

/** E01 cockpit home; the connection actions remain owned by the activity. */
class CoorlayHomeView(
    context: Context,
    private val actions: List<() -> Unit>,
    private val autoConnectChanged: (Boolean) -> Unit = {},
    private val fullscreenChanged: (Boolean) -> Unit = {},
    private val zoomChanged: (String) -> Unit = {},
) : FrameLayout(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val status: TextView
    private val headline: TextView
    private val detail: TextView
    private val connect: Button
    private var wirelessButton: Button? = null
    private val bluetoothDot = View(context)
    private val bluetoothText = label("", 15f, TEXT, true)
    private val phoneText = label("", 14f, MUTED)
    private val hotspotDot = View(context)
    private val hotspotText = label("", 15f, TEXT, true)
    private val autoSwitch: Switch
    private val fullscreenSwitch: Switch
    private val zoomButtons = mutableMapOf<String, Button>()
    private var updatingQuickControls = false
    private var runningWireless: Boolean? = null

    init {
        require(actions.size == 4)
        setWillNotDraw(false)
        val root = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        addView(root, LayoutParams(-1, -1))

        val rail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(DOCK)
            setPadding(dp(8), dp(18), dp(8), dp(18))
        }
        root.addView(rail, LinearLayout.LayoutParams(dp(82), -1))
        rail.addView(ImageView(context).apply {
            setImageResource(R.mipmap.ic_carplay)
            contentDescription = "CarPlay"
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        rail.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
        rail.addView(railButton("Settings", R.drawable.ic_rail_settings, actions[2]),
            LinearLayout.LayoutParams(-1, dp(54)))
        rail.addView(railButton("Exit", R.drawable.ic_rail_exit, actions[3]),
            LinearLayout.LayoutParams(-1, dp(54)).apply { topMargin = dp(8) })

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        root.addView(content, LinearLayout.LayoutParams(0, -1, 1f))
        val hero = column().apply {
            background = surface(CARD)
            setPadding(dp(26), dp(20), dp(26), dp(20))
        }
        content.addView(hero, LinearLayout.LayoutParams(0, -1, 3f).apply { rightMargin = dp(16) })
        status = label("", 13f, ACCENT, true).apply {
            background = surface(ACCENT_SOFT, 6)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        hero.addView(status, LinearLayout.LayoutParams(-2, -2))
        headline = label("", 28f, TEXT, true)
        hero.addView(headline, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        detail = label("", 15f, MUTED)
        hero.addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        hero.addView(FrameLayout(context).apply {
            addView(ImageView(context).apply {
                setImageResource(R.mipmap.ic_carplay)
                contentDescription = "CarPlay"
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LayoutParams(dp(90), dp(90), Gravity.CENTER))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        hero.addView(actionsRow, LinearLayout.LayoutParams(-1, dp(54)))
        if (BuildConfig.WIRELESS_ENABLED) {
            wirelessButton = button(
                "Wireless connection",
                false,
                actions[0],
            )
            actionsRow.addView(wirelessButton, LinearLayout.LayoutParams(0, -1, 1f).apply {
                rightMargin = dp(8)
            })
        }
        connect = button("", true) { actions[if (runningWireless == true) 0 else 1]() }
        actionsRow.addView(connect, LinearLayout.LayoutParams(0, -1, 1f))

        val side = column()
        content.addView(side, LinearLayout.LayoutParams(0, -1, 2f))
        val statusCard = column().apply {
            background = surface(CARD)
            setPadding(dp(22), dp(16), dp(22), dp(16))
        }
        statusCard.addView(label("Connection status", 20f, TEXT, true))
        statusCard.addView(statusRow(
            android.R.drawable.stat_sys_data_bluetooth,
            "Bluetooth",
            bluetoothText,
            bluetoothDot,
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        statusCard.addView(statusRow(
            android.R.drawable.stat_sys_phone_call,
            "iPhone",
            phoneText,
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        statusCard.addView(statusRow(
            R.drawable.ic_settings_wifi,
            "Hotspot",
            hotspotText,
            hotspotDot,
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        side.addView(statusCard, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            bottomMargin = dp(12)
        })

        val controls = column().apply {
            background = surface(CARD)
            setPadding(dp(22), dp(14), dp(22), dp(14))
        }
        controls.addView(label("Quick controls", 20f, TEXT, true))
        autoSwitch = switchRow(
            controls,
            "Auto Connect",
            AUTO_WIRELESS,
        ) { enabled ->
            autoConnectChanged(enabled)
        }
        fullscreenSwitch = switchRow(
            controls,
            "Fullscreen",
            SettingsScreens.SETTINGS_FULL_SCREEN,
        ) { enabled ->
            fullscreenChanged(enabled)
        }
        controls.addView(label(
            "Display Zoom",
            15f,
            TEXT,
            true,
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        controls.addView(zoomSelector(), LinearLayout.LayoutParams(-1, dp(42)).apply {
            topMargin = dp(6)
        })
        side.addView(controls, LinearLayout.LayoutParams(-1, 0, 1f))
        side.addView(label(
            "Version ${installedVersion()}",
            12f,
            MUTED,
        ),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        carPlayRunning(null)
    }

    enum class BluetoothStatus {
        OFF, PREPARING, READY, CONNECTED, UNAVAILABLE, STANDBY, FACTORY_RESTORED
    }
    enum class HotspotStatus { OFF, STARTING, STANDBY, ACTIVE }

    fun updateConnectionStatus(
        bluetooth: BluetoothStatus,
        phoneName: String?,
        hotspot: HotspotStatus,
    ) {
        bluetoothDot.background = dot(when (bluetooth) {
            BluetoothStatus.OFF, BluetoothStatus.STANDBY, BluetoothStatus.FACTORY_RESTORED -> GRAY
            BluetoothStatus.PREPARING -> AMBER
            BluetoothStatus.READY -> GREEN
            BluetoothStatus.CONNECTED -> BLUE
            BluetoothStatus.UNAVAILABLE -> RED
        })
        bluetoothText.text = when (bluetooth) {
            BluetoothStatus.OFF -> "Off"
            BluetoothStatus.PREPARING -> "Preparing Bluetooth…"
            BluetoothStatus.READY -> "Ready"
            BluetoothStatus.CONNECTED -> "Connected"
            BluetoothStatus.UNAVAILABLE -> "Unavailable"
            BluetoothStatus.STANDBY -> "On"
            BluetoothStatus.FACTORY_RESTORED -> "Factory Bluetooth Restored"
        }
        phoneText.text = phoneName?.let {
            it
        } ?: "iPhone not connected"
        hotspotDot.background = dot(when (hotspot) {
            HotspotStatus.OFF, HotspotStatus.STANDBY -> GRAY
            HotspotStatus.STARTING -> AMBER
            HotspotStatus.ACTIVE -> GREEN
        })
        hotspotText.text = when (hotspot) {
            HotspotStatus.OFF -> "Off"
            HotspotStatus.STARTING -> "Starting"
            HotspotStatus.STANDBY -> "Standby"
            HotspotStatus.ACTIVE -> "Active"
        }
    }

    fun refreshQuickControls() {
        val prefs = context.getSharedPreferences("coolray43", Context.MODE_PRIVATE)
        updatingQuickControls = true
        autoSwitch.isChecked = prefs.getBoolean(AUTO_WIRELESS, true)
        fullscreenSwitch.isChecked = prefs.getBoolean(
            SettingsScreens.SETTINGS_FULL_SCREEN,
            true,
        )
        selectZoom(prefs.getString("carPlayZoom", "medium") ?: "medium")
        updatingQuickControls = false
    }

    fun carPlayRunning(wireless: Boolean?) {
        runningWireless = wireless
        val live = wireless != null
        status.text = if (live) "CONNECTED" else "NOT CONNECTED"
        headline.text = if (live) "CarPlay connected" else "CarPlay"
        detail.text = if (live) "Your session is active"
            else if (BuildConfig.WIRELESS_ENABLED) "Connect your iPhone over USB or wirelessly"
            else "Connect your iPhone by USB"
        connect.text = if (live) "Back to CarPlay"
            else "Connect via USB"
        wirelessButton?.visibility = if (live) View.GONE else View.VISIBLE
        connect.layoutParams = (connect.layoutParams as LinearLayout.LayoutParams).apply {
            weight = if (live) 1f else 1f
            width = 0
            leftMargin = if (live) 0 else 0
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(SCREEN)
        val wallpaper = CoorlayStyle.wallpaper(context)
        if (CoorlayWallpaper.showingCustom && wallpaper != null && width > 0 && height > 0) {
            val scale = maxOf(width.toFloat() / wallpaper.width, height.toFloat() / wallpaper.height)
            val w = wallpaper.width * scale
            val h = wallpaper.height * scale
            canvas.drawBitmap(wallpaper, null, RectF((width - w) / 2, (height - h) / 2,
                (width + w) / 2, (height + h) / 2), paint)
        }
    }

    private fun statusRow(
        icon: Int,
        titleText: String,
        value: TextView,
        dotView: View? = null,
    ) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(context).apply { setImageResource(icon) },
            LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(10) })
        addView(label(titleText, 15f, MUTED), LinearLayout.LayoutParams(0, -2, 1f))
        if (dotView != null) {
            dotView.layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply {
                rightMargin = dp(8)
            }
            dotView.background = dot(GRAY)
            addView(dotView)
        }
        addView(value)
    }

    private fun switchRow(
        parent: LinearLayout,
        titleText: String,
        preference: String,
        changed: (Boolean) -> Unit,
    ): Switch {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(label(titleText, 15f, TEXT), LinearLayout.LayoutParams(0, -2, 1f))
        val toggle = CoorlayStyle.switch(
            context,
            context.getSharedPreferences("coolray43", Context.MODE_PRIVATE)
                .getBoolean(preference, true),
            ACCENT,
        ).apply {
            setOnCheckedChangeListener { _, enabled ->
                if (!updatingQuickControls) {
                    changed(enabled)
                }
            }
        }
        row.addView(toggle)
        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        return toggle
    }

    private fun zoomSelector() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        listOf(
            "small" to "Small",
            "medium" to "Medium",
            "large" to "Large",
        ).forEachIndexed { index, (key, title) ->
            addView(Button(context).apply {
                text = title
                isAllCaps = false
                textSize = 13f
                background = pressable(CARD_INNER)
                setTextColor(TEXT)
                setOnClickListener {
                    if (!updatingQuickControls) {
                        zoomChanged(key)
                        selectZoom(key)
                    }
                }
                zoomButtons[key] = this
            }, LinearLayout.LayoutParams(0, -1, 1f).apply {
                if (index > 0) leftMargin = dp(6)
            })
        }
        selectZoom(
            context.getSharedPreferences("coolray43", Context.MODE_PRIVATE)
                .getString("carPlayZoom", "medium") ?: "medium",
        )
    }

    private fun selectZoom(selected: String) {
        zoomButtons.forEach { (key, button) ->
            button.background = pressable(if (key == selected) ACCENT else CARD_INNER)
            button.setTextColor(if (key == selected) Color.BLACK else TEXT)
        }
    }

    private fun railButton(text: String, icon: Int, action: () -> Unit) = column().apply {
        gravity = Gravity.CENTER
        background = pressable(CARD_INNER)
        isClickable = true
        isFocusable = true
        contentDescription = text
        addView(ImageView(context).apply { setImageResource(icon) },
            LinearLayout.LayoutParams(dp(26), dp(26)))
        setOnClickListener { action() }
    }

    private fun button(text: String, primary: Boolean, action: () -> Unit) = Button(context).apply {
        this.text = text
        textSize = 16f
        isAllCaps = false
        setTextColor(if (primary) Color.BLACK else TEXT)
        background = pressable(if (primary) TEXT else CARD_INNER)
        setOnClickListener { action() }
    }

    private fun label(text: String, size: Float, color: Int, strong: Boolean = false) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (strong) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun surface(color: Int, radius: Int = 16) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun dot(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
    @Suppress("DEPRECATION")
    private fun installedVersion(): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.versionName ?: BuildConfig.VERSION_NAME
    } catch (_: Exception) {
        BuildConfig.VERSION_NAME
    }
    private fun pressable(color: Int) = StateListDrawable().apply {
        val pressed = if (color == TEXT) 0xffcbd5e1.toInt() else 0xff2a3444.toInt()
        addState(intArrayOf(android.R.attr.state_pressed), surface(pressed))
        addState(intArrayOf(android.R.attr.state_focused), surface(pressed))
        addState(intArrayOf(), surface(color))
    }

    private companion object {
        const val SCREEN = 0xff0b0e14.toInt()
        const val DOCK = 0xff11141c.toInt()
        const val CARD = 0xff141923.toInt()
        const val CARD_INNER = 0xff1a202c.toInt()
        const val TEXT = 0xfff8fafc.toInt()
        const val MUTED = 0xff94a3b8.toInt()
        const val ACCENT = 0xff35d566.toInt()
        const val ACCENT_SOFT = 0x2d35d566
        const val GRAY = 0xff64748b.toInt()
        const val AMBER = 0xfff59e0b.toInt()
        const val GREEN = 0xff22c55e.toInt()
        const val BLUE = 0xff3b82f6.toInt()
        const val RED = 0xffef4444.toInt()
    }
}
