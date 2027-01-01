package com.coorlay.coolray

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.coorlay.AirPlayPersistence
import com.coorlay.UiText.tr
import java.io.File
import java.util.concurrent.Executors

/**
 * Settings, journal and log-export screens of coorlay. The session itself stays in
 * [CoolrayActivity]; these panels reach it only through [Host].
 */
internal class SettingsScreens(private val activity: Activity, private val host: Host, private val journal: ConnectionJournal) {
    /** What the screens need from the running activity. */
    interface Host {
        val prefs: SharedPreferences
        val destroyed: Boolean
        val videoActive: Boolean
        var bluetoothSnapshot: BluetoothSnapshot?
        fun log(message: String, display: Boolean = true)
        /** Cancels Bluetooth/hotspot preparation still running for a connection. */
        fun cancelPreflight()
        fun stopSession()
        fun probeBluetooth(done: (BluetoothSnapshot) -> Unit)
        fun cancelBluetoothProbe()
        /** A separate probe, so a journal refresh or log export does not cancel a connection's probe. */
        fun probeBluetoothForDiagnostics(done: (BluetoothSnapshot) -> Unit)
        fun displaySelection(): CarPlayResolution.Selection
        fun recordUsbDiagnostics()
        /** The background picture changed; redraw the home screen. */
        fun wallpaperChanged()
        fun vehicleSettingsChanged()
        fun pairNewIphone()
        fun restoreFactoryBluetooth()
        val carPlayActive: Boolean
        fun refreshCarPlayResolution()
        fun reconnectCarPlay()
    }

    // Off the journal worker: a 3 MB export must not delay journal writes or the folder picker.
    private val exportTasks = Executors.newSingleThreadExecutor()
    private val storageTasks = Executors.newSingleThreadExecutor()
    @Volatile private var exportRunning = false

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    fun close() {
        exportTasks.shutdown(); storageTasks.shutdownNow()
    }

    private fun openBluetoothPairing(snapshot: BluetoothSnapshot) {
        if (snapshot.backend.startsWith("ANW") || snapshot.backend == OemBluetoothDiagnostics.NFORETEK_BACKEND) try {
            val native = activity.packageManager.getLaunchIntentForPackage(OemBluetoothDiagnostics.UI_PACKAGE)
                ?: activity.packageManager.getLaunchIntentForPackage(OemBluetoothDiagnostics.PACKAGE)
                ?: throw IllegalStateException("The built-in Bluetooth has no separate screen for apps")
            host.log("OEM Bluetooth opening ${native.component}", display = false)
            activity.startActivity(native)
        } catch (error: Exception) { host.log("Built-in Bluetooth: ${error.message}. Save the log.") }
        else try {
            host.log("Opening the Android Bluetooth list to pair the iPhone", display = false)
            activity.startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (error: Exception) { host.log("Could not open Bluetooth" + ": ${error.javaClass.simpleName}: ${error.message}") }
    }
    private enum class Section(val title: String, val description: String, val symbol: Int) {
        CONNECTION("Connection", "Autostart and connection", 2),
        DISPLAY("Display", "Full screen and application display", 5),
        AUDIO("Audio", "Music, navigation, Siri and microphone", 3),
        VEHICLE("Vehicle", "Steering wheel, instrument panel and quick actions", 6),
        GENERAL("General", "Startup, appearance and language", 0),
        DIAGNOSTICS("Diagnostics", "Journal, log saving and checks", 4),
        ABOUT("About", "Version, compatibility and acknowledgments", 2);
    }

    private val sections get() = Section.values().filter {
        when (it) {
            else -> true
        }
    }

    companion object {
        const val SETTINGS_FULL_SCREEN = "settingsFullScreen"
    }

    fun settingsMenu(): Unit {
        CoorlayPanel.applyWindowFullscreen(
            activity,
            host.prefs.getBoolean(SETTINGS_FULL_SCREEN, true),
        )
        openSettings(null)
    }

    private fun open(section: Section) = openSettings(section)

    private fun openSettings(initial: Section?) {
        val panel = CoorlayPanel(
            activity,
            "",
            cockpit = true,
            fullScreen = host.prefs.getBoolean(SETTINGS_FULL_SCREEN, true),
        )
        var current: Section? = null
        fun render(section: Section?) {
            if (current == Section.CONNECTION && section != Section.CONNECTION) {
                host.cancelBluetoothProbe()
                panel.dialog.setOnDismissListener(null)
            }
            current = section
            panel.clearContent()
            panel.setHeading(section?.title ?: "Settings",
                section?.description ?: "Choose a section")
            panel.backToInPlace(if (section == null) null else ({ render(null) }))
            val entries = listOf("Overview" to { if (current != null) render(null) }) +
                sections.map { item -> item.title to { if (current != item) render(item) } }
            panel.navigation(entries, if (section == null) 0 else sections.indexOf(section) + 1)
            when (section) {
                null -> overview(panel) { render(it) }
                Section.CONNECTION -> connectionSettings(panel)
                Section.VEHICLE -> vehicleSettings(panel)
                Section.DISPLAY -> displaySettings(panel)
                Section.AUDIO -> audioSettings(panel)
                Section.GENERAL -> generalSettings(panel)
                Section.DIAGNOSTICS -> diagnosticsSettings(panel)
                Section.ABOUT -> aboutSettings(panel)
            }
        }
        render(initial)
        panel.show()
    }

    private fun overview(panel: CoorlayPanel, select: (Section) -> Unit) {
        sections.chunked(2).forEach { sections ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            sections.forEachIndexed { index, section ->
                val card = panel.card(section.title, section.description, section.symbol, close = false) { select(section) }
                row.addView(card, LinearLayout.LayoutParams(0, -1, 1f).apply { if (index > 0) leftMargin = dp(14) })
            }
            panel.body.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        }
        panel.action("Export connection log") { chooseLogDirectory() }
        if (host.videoActive) panel.action("Disconnect CarPlay", danger = true) {
            host.stopSession(); host.log("Disconnected")
        }
    }

    private fun vehicleSettings(panel: CoorlayPanel) {
        val vehicle = panel.section("Vehicle integration")
        setting(panel, vehicle, "e01WheelKeys", true, "Steering-wheel media keys",
            "Track controls, play/pause and Siri during CarPlay") {
            host.vehicleSettingsChanged()
        }
        setting(panel, vehicle, "e01ClusterMedia", true, "Instrument music card",
            "Track, artist and playback state") {
            host.vehicleSettingsChanged()
        }
        setting(panel, vehicle, "e01BtAudio", true, "BTAudio",
            "Temporarily adjust and restore the factory setting for the music card") {
            host.vehicleSettingsChanged()
        }
        setting(panel, vehicle, "e01QuickBar", true, "Three-finger quick bar",
            "Swipe down with three fingers during CarPlay") {
            host.vehicleSettingsChanged()
        }
        val experimental = panel.section("Experimental")
        panel.note(
            experimental,
            "Instrument-cluster navigation and album artwork are preserved but paused for VF12LQJ development.",
        )
    }

    /**
     * Wireless step the driver must do: no phone is paired. [opened] runs when the head unit's Bluetooth screen
     * opens, so the connection goes on by itself when the driver comes back to coorlay.
     */
    fun pairingStep(snapshot: BluetoothSnapshot, opened: () -> Unit, cancel: () -> Unit) {
        val panel = CoorlayPanel(activity, "Pair the iPhone",
            "Once: after that the iPhone connects by itself")
        panel.backTo(cancel)
        val steps = panel.section("What to do")
        panel.note(steps, "1. On the iPhone, turn on Bluetooth and Wi-Fi.")
        panel.note(steps, "2. Press «Open Bluetooth» and find your iPhone.")
        panel.note(steps, "3. Confirm the same code on both screens and come back to CarPlay.")
        panel.action("Open Bluetooth", primary = true) { opened(); openBluetoothPairing(snapshot) }
        panel.show()
    }

    /**
     * Several phones could be meant: the driver picks one for this connection within [seconds], otherwise [fallback]
     * (the phone that connected last) is used. Phones linked to the head unit right now come first and say so.
     */
    fun phoneChoice(phones: List<PairedPhone>, connected: Set<String>, fallback: String, seconds: Int,
        picked: (PairedPhone) -> Unit, timedOut: () -> Unit, cancel: () -> Unit) {
        val fallbackLabel = phones.firstOrNull { it.address.equals(fallback, true) }?.label.orEmpty()
        val panel = CoorlayPanel(activity, "Which phone to connect?", "")
        var done = false
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        fun finish(action: () -> Unit) { if (!done) { done = true; handler.removeCallbacksAndMessages(null); panel.close(); action() } }
        panel.backTo { finish(cancel) }
        val list = panel.section("Paired phones")
        val countdown = panel.label("", 17f)
        list.addView(countdown)
        phones.forEach { phone ->
            val state = if (phone.address in connected) "connected to the head unit" else ""
            panel.choice(list, phone.label, state, phone.address.equals(fallback, true), markText = "last") {
                finish { picked(phone) }
            }
        }
        var left = seconds
        val tick = object : Runnable {
            override fun run() {
                if (done) return
                if (left <= 0) { finish(timedOut); return }
                countdown.text = "In $left s $fallbackLabel connects"
                left--
                handler.postDelayed(this, 1000)
            }
        }
        panel.dialog.setOnDismissListener { if (!done) { done = true; handler.removeCallbacksAndMessages(null); cancel() } }
        panel.show()
        tick.run()
    }

    /** A switch stored in preferences as soon as it changes. */
    private fun setting(panel: CoorlayPanel, card: LinearLayout, key: String, default: Boolean, title: String,
        description: String, changed: (Boolean) -> Unit = {}) =
        panel.toggle(card, title, description, host.prefs.getBoolean(key, default)).apply {
            setOnCheckedChangeListener { _, checked ->
                host.prefs.edit().putBoolean(key, checked).apply()
                host.log("Setting «$title»: ${if (checked) "on" else "off"}", display = false)
                changed(checked)
            }
        }

    private fun backgroundSettings(panel: CoorlayPanel) {
        val background = panel.section("Home screen background")
        // Only a chosen picture is mentioned; the standard background says nothing (user, 2026-10-13).
        if (CoorlayWallpaper.isCustom(activity)) panel.note(background, "Now: your own picture")
        if (CoorlayWallpaper.isCustom(activity)) panel.buttons(background,
            "Choose a picture" to { panel.close(); chooseWallpaper() },
            "Standard background" to { panel.close(); resetWallpaper(); open(Section.GENERAL) })
        else panel.buttons(background, "Choose a picture" to { panel.close(); chooseWallpaper() })
    }

    /** Bluetooth and the paired phones are read first; the section is shown at once and filled in when they arrive. */
    private fun phoneSettings(panel: CoorlayPanel) {
        host.cancelPreflight()
        val radio = panel.section("Head-unit Bluetooth")
        val state = panel.label("Reading the state…", 16f).apply { setLineSpacing(0f, 1.1f) }
        radio.addView(state, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(8) })
        val phone = panel.section("iPhone for wireless CarPlay")
        var ready = false
        panel.dialog.setOnDismissListener { if (!ready) host.cancelBluetoothProbe() }
        host.log("Reading Bluetooth state and paired devices…", display = false)
        host.probeBluetooth { snapshot ->
            if (host.destroyed || !panel.dialog.isShowing || radio.parent !== panel.body) return@probeBluetooth
            ready = true
            host.bluetoothSnapshot = snapshot; host.log(snapshot.describe(), display = false)
            fillPhoneSettings(panel, radio, state, phone, snapshot)
        }
    }

    private fun fillPhoneSettings(panel: CoorlayPanel, radio: LinearLayout, state: android.widget.TextView, phone: LinearLayout,
        snapshot: BluetoothSnapshot) {
        state.text = snapshot.error ?: when (snapshot.state) {
            BluetoothAdapter.STATE_ON -> "Bluetooth is on · paired devices: ${snapshot.phones.size}"
            BluetoothAdapter.STATE_OFF -> "Bluetooth is off"
            else -> "Bluetooth state unavailable"
        }
        // One button for the state Bluetooth is in (agreed 2026-10-13).
        panel.buttons(radio, "Open Bluetooth" to { panel.close(); openBluetoothPairing(snapshot) })

        val phones = snapshot.phones.filter { it.label.contains("iphone", ignoreCase = true) }
        if (phones.isEmpty()) {
            panel.note(phone, "No paired phones. Press «Open Bluetooth» and pair the iPhone.")
            return
        }
        val chosen = host.prefs.getString(CHOSEN_PHONE, null)?.takeIf { address -> phones.any { it.address == address } }
        // null is Automatic; rows are marked in place to preserve scroll position.
        val rows = mutableMapOf<String?, View>()
        fun choose(address: String?, label: String) {
            host.prefs.edit().putString(CHOSEN_PHONE, address).apply()
            host.log("Phone for wireless CarPlay" + ": $label")
            rows.forEach { (option, row) -> panel.chosen(row, option == address) }
        }
        rows[null] = panel.choice(phone, "Automatic",
            "Prefers the connected iPhone or the last successful one",
            chosen == null) { choose(null, "automatic") }
        phones.forEach { candidate ->
            rows[candidate.address] = panel.choice(phone, candidate.label, "", chosen == candidate.address) { choose(candidate.address, candidate.label) }
        }
    }

    private fun connectionSettings(panel: CoorlayPanel) {
        // Firmware Wi-Fi diagnostics go to the journal; the form shows only the settings.
        if (BuildConfig.DEBUG) {
            journal.execute { ConnectionDiagnostics.wifi(activity.applicationContext).forEach { host.log(it, display = false) } }
        }
        if (BuildConfig.WIRELESS_ENABLED) {
            val wireless = panel.section("Wireless CarPlay")
            panel.note(wireless, "Pair the iPhone in factory Bluetooth and enable the head-unit hotspot.")
            setting(panel, wireless, AUTO_WIRELESS, true, "Reconnect automatically",
                "Reconnect the iPhone after a successful wireless session.")
            setting(
                panel,
                wireless,
                "gocPersistent",
                false,
                "Keep Bluetooth transport ready",
                "Experimental: reuse a healthy candidate until failure or head-unit shutdown",
            ) {
                panel.note(
                    wireless,
                    "Factory HFP/A2DP/AVRCP coexistence must be validated on this head unit before enabling this.",
                )
            }
            panel.action("Hotspot setup", primary = true) {
                hotspotSetup()
            }
            panel.action("Pair New iPhone") {
                panel.close()
                host.pairNewIphone()
            }
            panel.action("Restore Factory Bluetooth") {
                panel.close()
                host.restoreFactoryBluetooth()
            }
        }

        val usb = panel.section("USB connection")
        if (!BuildConfig.OMIT_POWER_SOURCE_UPDATE) setting(panel, usb, USB_CHARGING_LIMIT, defaultUsbChargingLimit(), "iPhone charging at 1 A",
            "Advertise 1 A to the iPhone instead of 2.4 A. Applies at the next USB connection.")
        else panel.note(usb, "USB current advertisement is disabled.")
        if (BuildConfig.WIRELESS_ENABLED) phoneSettings(panel)
    }

    private fun generalSettings(panel: CoorlayPanel) {
        val startup = panel.section("Startup")
        setting(panel, startup, "autoConnect", true, "Launch with vehicle",
            "Launch CarPlay automatically when the head unit starts")
        setting(
            panel,
            startup,
            "autoOpenOnConnection",
            true,
            "Open on connection",
            "Bring the app forward after CarPlay connects",
        )
        backgroundSettings(panel)
        panel.note(
            panel.section("Language"),
            "Uses the vehicle system language.",
        )
    }

    private fun aboutSettings(panel: CoorlayPanel) {
        val packageInfo = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0)
        } catch (_: Throwable) {
            null
        }
        val app = panel.section("Application")
        panel.note(app, "Okavango CarPlay ${packageInfo?.versionName ?: "unknown"}")
        panel.note(
            app,
            "Compatibility: VF12LQJ / Android 5.1.1 / MT6735 GOC",
        )
        panel.note(
            panel.section("Credits"),
            "Coorlay, xcertplay and MarioZero99/DiPlay-Geely-E01. " +
                "VF12LQJ native work is stock-derived and build-specific.",
        )
    }

    private fun hotspotSetup() {
        val panel = CoorlayPanel(
            activity,
            "Hotspot setup",
            "Factory E01 Wi-Fi details",
        )
        panel.backTo { open(Section.CONNECTION) }
        val detected = runCatching {
            LegacySoftAp.configuredFactorySettings(activity.applicationContext)
        }.getOrNull()
        val saved = HotspotSettings(
            AirPlayPersistence.loadManualHotspotSsid(activity),
            AirPlayPersistence.loadManualHotspotPassphrase(activity),
        )
        val settings = panel.section("Status and details")
        val active = LegacySoftAp.isEnabled(activity.applicationContext) == true
        panel.note(
            settings,
            if (active) "The factory hotspot is enabled."
            else "The hotspot is off. Okavango will try to enable it automatically when connecting.",
        )
        val initial = detected ?: saved
        val ssid = panel.field(settings, "SSID", initial.ssid)
        val password = panel.field(
            settings,
            "Password",
            initial.credential,
            password = true,
        )
        var visible = false
        panel.action("Show password", close = false) {
            visible = !visible
            password.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                if (visible) android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                else android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            password.setSelection(password.text?.length ?: 0)
        }
        panel.note(
            settings,
            "Band: selected automatically by the factory controller. The live hostapd channel is detected and is never hardcoded.",
        )
        panel.buttons(
            settings,
            "Detect factory hotspot" to {
                val current = runCatching {
                    LegacySoftAp.configuredFactorySettings(activity.applicationContext)
                }.getOrNull()
                if (current == null) {
                    host.log(
                        "Enable the factory hotspot, then detect it again.",
                    )
                } else {
                    ssid.setText(current.ssid)
                    password.setText(current.credential)
                }
            },
            "Save and verify" to {
                val entered = HotspotSettings(ssid.text.toString(), password.text.toString())
                try {
                    entered.validate()
                    AirPlayPersistence.saveManualHotspotSsid(activity, entered.ssid)
                    AirPlayPersistence.saveManualHotspotPassphrase(activity, entered.credential)
                    AirPlayPersistence.saveManualHotspotSecurity(
                        activity,
                        com.coorlay.orchestration.ManualHotspotSecurity.WPA2,
                    )
                    if (active) LegacySoftAp.verify(
                        runCatching {
                            val wifi = activity.applicationContext
                                .getSystemService(android.content.Context.WIFI_SERVICE)
                                as android.net.wifi.WifiManager
                            wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi)
                                as? android.net.wifi.WifiConfiguration
                        }.getOrNull(),
                        entered,
                    )
                    host.log("Hotspot details saved and verified.")
                } catch (error: Throwable) {
                    host.log(error.message ?: "Invalid hotspot settings")
                }
            },
        )
        panel.note(
            settings,
            "On VF12LQJ automatic hotspot activation depends on firmware permission. If unavailable, enable it in factory Wi-Fi settings.",
        )
        panel.show()
    }

    private fun displaySettings(panel: CoorlayPanel) {
        val display = panel.section("Application screen")
        setting(
            panel,
            display,
            SETTINGS_FULL_SCREEN,
            true,
            "Full screen",
            "Hide the vehicle bottom navigation bar across all app screens",
        ) { enabled ->
            panel.setFullScreen(enabled)
            host.refreshCarPlayResolution()
            if (host.carPlayActive) {
                val reconnect = CoorlayPanel(activity,
                    "Reconnect required",
                    "The screen size changed. Reconnect CarPlay to apply the new resolution.",
                )
                reconnect.action("Reconnect now", primary = true) {
                    reconnect.close()
                    host.reconnectCarPlay()
                }
                reconnect.action("Later", primary = false) { }
                reconnect.modal()
                reconnect.show()
            }
        }

        val appearance = panel.section("Day / Night")
        val mode = host.prefs.getString(DayNightMode.MODE, "auto") ?: "auto"
        val modeRows = mutableMapOf<String, View>()
        fun chooseMode(value: String) {
            host.prefs.edit().putString(DayNightMode.MODE, value).apply()
            modeRows.forEach { (candidate, row) -> panel.chosen(row, candidate == value) }
            host.vehicleSettingsChanged()
        }
        modeRows["auto"] = panel.choice(
            appearance,
            "Auto",
            "Follow verified factory day/night state; local time is fallback",
            mode == "auto",
        ) { chooseMode("auto") }
        modeRows["day"] = panel.choice(
            appearance,
            "Always Day",
            "Keep CarPlay in day appearance",
            mode == "day",
        ) { chooseMode("day") }
        modeRows["night"] = panel.choice(
            appearance,
            "Always Night",
            "Keep CarPlay in night appearance",
            mode == "night",
        ) { chooseMode("night") }
        modeRows["scheduled"] = panel.choice(
            appearance,
            "Scheduled",
            "Use local head-unit time",
            mode == "scheduled",
        ) { chooseMode("scheduled") }
        val dayStart = panel.field(
            appearance,
            "Day starts",
            host.prefs.getString(DayNightMode.DAY_START, DayNightMode.DEFAULT_DAY_START)
                ?: DayNightMode.DEFAULT_DAY_START,
        )
        val nightStart = panel.field(
            appearance,
            "Night starts",
            host.prefs.getString(DayNightMode.NIGHT_START, DayNightMode.DEFAULT_NIGHT_START)
                ?: DayNightMode.DEFAULT_NIGHT_START,
        )
        panel.action("Save schedule", close = false) {
            host.prefs.edit()
                .putString(DayNightMode.DAY_START, DayNightMode.parseTime(dayStart.text.toString()))
                .putString(DayNightMode.NIGHT_START, DayNightMode.parseTime(nightStart.text.toString()))
                .apply()
            host.vehicleSettingsChanged()
            host.log("Day/night schedule saved", display = false)
        }

        val zoom = panel.section("CarPlay interface zoom")
        val selected = host.prefs.getString("carPlayZoom", "medium") ?: "medium"
        val zoomRows = mutableMapOf<String, View>()
        fun choose(key: String, label: String) {
            host.prefs.edit().putString("carPlayZoom", key).apply()
            host.log("Interface zoom: $label", display = false)
            zoomRows.forEach { (value, row) -> panel.chosen(row, value == key) }
            host.refreshCarPlayResolution()
            if (host.carPlayActive) host.reconnectCarPlay()
        }
        zoomRows["small"] = panel.choice(zoom, "Small", "Larger CarPlay UI elements",
            selected == "small") { choose("small", "small") }
        zoomRows["medium"] = panel.choice(zoom, "Medium", "Current CarPlay UI size",
            selected == "medium") { choose("medium", "medium") }
        zoomRows["large"] = panel.choice(zoom, "Large", "Smaller UI, more content",
            selected == "large") { choose("large", "large") }
        panel.note(
            zoom,
            "Zoom changes physical display density while preserving the native 1920 × 720 video resolution.",
        )

        val fps = AirPlayPersistence.loadFps(activity)
        val frameRate = panel.section("Frame rate")
        val fpsRows = mutableMapOf<Int, View>()
        listOf(30, 40, 50, 60).forEach { value ->
            fpsRows[value] = panel.choice(
                frameRate,
                "$value fps",
                if (value == 30) "Recommended for stability" else "",
                fps == value,
            ) {
                AirPlayPersistence.saveFps(activity, value)
                fpsRows.forEach { (candidate, row) -> panel.chosen(row, candidate == value) }
                host.log("Frame rate preference=$value", display = false)
                if (host.carPlayActive) host.reconnectCarPlay()
            }
        }
        panel.note(
            frameRate,
            "Resolution is selected automatically for 1920 × 720. Video remains compatibility H.264.",
        )
    }

    private fun audioSettings(panel: CoorlayPanel) {
        val audio = panel.section("Volume")
        panel.range(audio, "Music", "Songs and media",
            "audioMediaVolume", 100, 0, 150) {}
        panel.range(audio, "Navigation", "Navigation voice prompts",
            "audioNavigationVolume", 100, 0, 150) {}
        panel.range(audio, "Siri and voice", "Siri replies and voice prompts",
            "audioSiriVolume", 100, 0, 150) {}
        panel.range(audio, "Phone calls", "Call speech and earpiece",
            "audioCallVolume", 100, 0, 150) {}
        panel.range(audio, "Ringtone", "Incoming call sound",
            "audioRingtoneVolume", 100, 0, 150) {}
        panel.range(
            audio,
            "Navigation ducking",
            "Music level during guidance",
            "audioNavigationDuckPercent",
            35,
            10,
            100,
        ) {}

        val microphone = panel.section("Microphone")
        panel.range(microphone, "Microphone gain",
            "Increase for quiet calls and Siri",
            "audioMicGain", 100, 50, 250) { gain ->
                host.log("Microphone gain: $gain%", display = false)
            }
        panel.note(microphone, "Changes take effect on the next call, Siri or recording session.",)
    }

    private fun diagnosticsSettings(panel: CoorlayPanel) {
        val logs = panel.section("Journal")
        panel.buttons(logs,
            "Open journal" to { panel.close(); showJournal() },
            "Save log to USB stick" to { panel.close(); chooseLogDirectory() },
            "Clear journal" to { panel.close(); confirmClearPreviousJournal() }, primary = 1)
        val goc = panel.section("GOC/serial readiness")
        panel.note(goc, "Read-only: gocsdk process, SerialPort, reserved sockets and Binder availability. No commands are sent.",)
        panel.action("Probe GOC/serial", primary = true) {
            journal.execute {
                val report = OemBluetoothDiagnostics.gocRuntimeReport(activity.applicationContext)
                report.lineSequence().forEach { host.log(it, display = false) }
                host.log("GOC/serial probe complete; native activation remains disabled", display = true)
            }
        }
        panel.action("Read factory Bluetooth state", primary = false) {
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "coorlay-bt-read").apply { isDaemon = true }
            }
            executor.execute {
                val result = OemBluetoothControl.readSnapshot(activity.applicationContext)
                host.log("FACTORY BT READ " + result.describe(), display = true)
                android.util.Log.i("coorlay-bt", "FACTORY BT READ " + result.describe())
                executor.shutdown()
            }
        }
        val wireless = panel.section("Wireless transport")
        panel.note(
            wireless,
            E01GocLifecycle.diagnostic(),
        )
        panel.action("Restore factory Bluetooth", primary = false) {
            E01GocLifecycle.requestRestore(activity.applicationContext)
            host.log(
                "Factory Bluetooth restoration requested.",
            )
        }
        panel.action("Export Bluetooth test results", primary = false) {
            chooseLogDirectory()
        }
        val details = panel.section("Details")
        setting(panel, details, DETAILED_LOGS, BuildConfig.DETAILED_LOGS_DEFAULT, "Detailed journal",
            "Packets, FPS, Wi-Fi counters and the built-in Bluetooth log. Turn on only to find a failure; applies from the next connection")
        val selected = host.displaySelection()
        panel.note(details, "Now" + ": CarPlay ${selected.video.width} × ${selected.video.height}, " +
            "${AirPlayPersistence.loadFps(activity)} fps (screen ${selected.viewport.width} × ${selected.viewport.height})",)
    }
    /** Folders with pictures: the remembered one and the storage roots (USB sticks first). */
    private fun chooseWallpaper() {
        storageTasks.execute {
            val roots = DiagnosticLogExporter.storageRoots()
            activity.runOnUiThread {
                if (host.destroyed) return@runOnUiThread
                val remembered = host.prefs.getString("wallpaperDirectory", null)?.let(::File)
                val locations = (listOfNotNull(remembered) + roots).distinctBy { it.absolutePath }
                val panel = CoorlayPanel(activity, "Background picture",
                    "Picture for the home screen and menus: JPG, PNG, WEBP, BMP")
                panel.backTo { open(Section.GENERAL) }
                locations.forEach { location -> panel.item(location.absolutePath, "Open folder") { browseWallpapers(location) } }
                panel.item("Choose another folder", "Browse device storage") { browseWallpapers(File("/mnt")) }
                if (CoorlayWallpaper.isCustom(activity)) panel.action("Standard background") { resetWallpaper() }
                panel.show()
            }
        }
    }
    private fun browseWallpapers(directory: File) {
        storageTasks.execute {
            val entries = directory.listFiles().orEmpty()
            val images = entries.filter(CoorlayWallpaper::isImage).sortedBy { it.name.lowercase() }
            val folders = entries.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
            activity.runOnUiThread {
                if (host.destroyed) return@runOnUiThread
                val parent = directory.parentFile
                val panel = CoorlayPanel(activity, "Background picture", directory.absolutePath)
                panel.backTo { chooseWallpaper() }
                if (parent != null) panel.item("‹  Up one level") { browseWallpapers(parent) }
                images.forEach { image -> panel.item(image.name, "${image.length() / 1024} KB · set as background") { applyWallpaper(image) } }
                folders.forEach { folder -> panel.item(folder.name, "Open folder") { browseWallpapers(folder) } }
                if (images.isEmpty() && folders.isEmpty()) panel.message("No JPG, PNG, WEBP or BMP pictures or subfolders here.")
                panel.action("Enter path") {
                    val entry = CoorlayPanel(activity, "Picture folder")
                    entry.backTo { browseWallpapers(directory) }
                    val card = entry.section("Folder path")
                    val path = entry.field(card, "Location", directory.absolutePath)
                    entry.action("Open", primary = true) { browseWallpapers(File(path.text.toString())) }
                    entry.show()
                }
                panel.show()
            }
        }
    }
    /** On success the picker is already closed: the driver sees the new background on the home screen. */
    private fun applyWallpaper(image: File) {
        host.log("Background: installing ${image.name}…")
        val metrics = activity.resources.displayMetrics
        val width = metrics.widthPixels; val height = metrics.heightPixels
        storageTasks.execute {
            val error = try {
                CoorlayWallpaper.install(activity.applicationContext, image, width, height)
                null
            } catch (failure: Exception) { failure.message ?: failure.javaClass.simpleName }
            // A huge photo can still exhaust the head unit's memory; the old background stays.
            catch (_: OutOfMemoryError) { "the picture is too large for the head unit's memory" }
            activity.runOnUiThread {
                if (error == null) {
                    host.prefs.edit().putString("wallpaperDirectory", image.parent).apply()
                    CoorlayWallpaper.changed()
                    host.wallpaperChanged()
                    host.log("Background changed" + ": ${image.name}")
                } else {
                    host.log("Could not set background ${image.name}: $error")
                    if (!host.destroyed) CoorlayPanel(activity, "Background picture", "Background not changed").apply {
                        message("${image.absolutePath}\n$error\n" + "Choose another JPG or PNG picture.")
                        backTo { image.parentFile?.let(::browseWallpapers) }
                        action("OK", primary = true) { }; show()
                    }
                }
            }
        }
    }
    private fun resetWallpaper() {
        CoorlayWallpaper.reset(activity)
        host.wallpaperChanged()
        host.log("Standard background restored")
    }
    fun showJournal() {
        val text = journal.text()
        val panel = CoorlayPanel(activity, "Connection journal", "Recent CarPlay events")
        panel.backTo { open(Section.DIAGNOSTICS) }
        val view = panel.label(text, 14f).apply {
            setTextIsSelectable(true); typeface = android.graphics.Typeface.MONOSPACE
            background = CoorlayStyle.surface(activity); setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        panel.body.addView(view)
        panel.action("Refresh", close = false) {
            host.recordUsbDiagnostics()
            host.probeBluetoothForDiagnostics { snapshot -> if (!host.destroyed && panel.dialog.isShowing) {
                host.bluetoothSnapshot = snapshot; host.log(snapshot.describe())
                view.text = journal.text()
            } }
        }
        panel.action("Save log", primary = true) { chooseLogDirectory() }
        panel.scrollToEnd()
        panel.show()
    }
    /** Deletes only the rotated journal; the current run's journal stays for the next saved report. */
    private fun confirmClearPreviousJournal() {
        journal.execute {
            val previous = journal.previousFile
            val size = if (previous.exists()) previous.length() else 0L
            activity.runOnUiThread {
                if (host.destroyed) return@runOnUiThread
                val panel = CoorlayPanel(activity, "Clear journal", "Entries of earlier CarPlay runs")
                panel.backTo { open(Section.DIAGNOSTICS) }
                if (size == 0L) {
                    panel.message("The previous journal is empty.")
                    panel.action("Done", primary = true) { }
                } else {
                    panel.message("${size / 1024} KB of entries from earlier runs will be deleted. " +
                        "The current run's journal is kept. This cannot be undone.")
                    panel.action("Clear", danger = true) {
                        // On the journal worker, so a concurrent rotation cannot recreate the file midway.
                        journal.execute {
                            val deleted = !previous.exists() || previous.delete()
                            host.log(if (deleted) "Previous journal cleared (${size / 1024} KB)"
                                else "Could not clear the previous journal")
                        }
                    }
                }
                panel.show()
            }
        }
    }
    private fun chooseLogDirectory() {
        host.log("Choosing a folder for the log")
        if (exportRunning) {
            CoorlayPanel(activity, "Save log", "Saving is already in progress").apply {
                message("The previous log is still being written to the USB stick. Wait for «Log saved» and try again.")
                action("OK", primary = true) { }; show()
            }
            return
        }
        storageTasks.execute {
            val roots = DiagnosticLogExporter.storageRoots()
            activity.runOnUiThread {
                if (host.destroyed) return@runOnUiThread
                val remembered = host.prefs.getString("logDirectory", null)?.let(::File)
                val locations = (listOfNotNull(remembered) + roots).distinctBy { it.absolutePath }
                val panel = CoorlayPanel(activity, "Save log", "Choose a USB stick or internal storage")
                panel.backTo { settingsMenu() }
                locations.forEach { location -> panel.item(location.absolutePath, "Open folder") { browseLogDirectory(location) } }
                panel.item("Choose another folder", "Browse device storage") { browseLogDirectory(File("/mnt")) }
                panel.show()
            }
        }
    }
    private fun browseLogDirectory(directory: File) {
        storageTasks.execute {
            val folders = directory.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
            activity.runOnUiThread {
                if (host.destroyed) return@runOnUiThread
                val parent = directory.parentFile
                val panel = CoorlayPanel(activity, "Log folder", directory.absolutePath)
                panel.backTo { chooseLogDirectory() }
                if (parent != null) panel.item("‹  Up one level") { browseLogDirectory(parent) }
                folders.forEach { folder -> panel.item(folder.name, "Open folder") { browseLogDirectory(folder) } }
                if (folders.isEmpty()) panel.message("This folder has no subfolders. The log can be saved here.")
                panel.action("Enter path") {
                    val entry = CoorlayPanel(activity, "USB stick or storage folder")
                    entry.backTo { browseLogDirectory(directory) }
                    val card = entry.section("Folder path")
                    val path = entry.field(card, "Location", directory.absolutePath)
                    entry.action("Open", primary = true) { browseLogDirectory(File(path.text.toString())) }
                    entry.show()
                }
                panel.action("Save here", primary = true) { saveLog(directory) }
                panel.show()
            }
        }
    }
    /** The firmware's own KC2Log next to the report; a failure here never fails the report itself. */
    private fun copyHeadUnitLogs(report: File): List<File> {
        val sources = try { DiagnosticLogExporter.headUnitLogs() } catch (error: Exception) {
            host.log("KC2Log listing failed: ${error.javaClass.simpleName}: ${error.message}", display = false); return emptyList()
        }
        if (sources.isEmpty()) host.log("KC2Log: no *_KC2Log_*.txt in ${DiagnosticLogExporter.HEAD_UNIT_LOG_DIR}", display = false)
        return sources.mapIndexedNotNull { index, source ->
            try {
                val copied = DiagnosticLogExporter.copyHeadUnitLog(source, report, index + 1)
                host.log("KC2Log copied: ${source.name} (${copied.sourceBytes} bytes) -> ${copied.output.absolutePath} " +
                    "(${copied.output.length()} bytes)" + (if (copied.skipped > 0) "; first ${copied.skipped} bytes skipped" else ""),
                    display = false)
                copied.output
            } catch (error: Exception) {
                host.log("KC2Log copy failed: ${source.name} (${source.length()} bytes): ${error.javaClass.simpleName}: ${error.message}",
                    display = false)
                null
            }
        }
    }
    /** While the stick is written: a turning mark and «do not remove the stick»; Back closes it, the writing goes on. */
    private fun savingPanel(): CoorlayPanel = CoorlayPanel(activity, "Saving the log…").apply {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(BusySpinner(activity), LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(16) })
        row.addView(label("Do not remove the USB stick", 20f, true))
        body.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        show()
    }
    private fun saveLog(directory: File, quiet: Boolean = false) {
        host.log("Saving log: ${directory.absolutePath}… Do not remove the USB stick until «Log saved».", display = !quiet)
        val progress = if (quiet) null else savingPanel()
        fun finished(show: () -> Unit) = activity.runOnUiThread {
            progress?.close()
            if (!quiet && !host.destroyed) show()
        }
        host.probeBluetoothForDiagnostics { snapshot ->
            if (host.destroyed) return@probeBluetoothForDiagnostics
            host.bluetoothSnapshot = snapshot
            host.log(snapshot.describe(), display = false)
            exportRunning = true
            exportTasks.execute {
                try {
                    // The exporter reads the journal file: write out lines the writer still buffers.
                    journal.flush(3000)
                    val started = SystemClock.uptimeMillis()
                    val file = DiagnosticLogExporter.save(activity.applicationContext, directory, snapshot)
                    host.prefs.edit().putString("logDirectory", directory.absolutePath).apply()
                    val reportMs = SystemClock.uptimeMillis() - started
                    host.log("Log report written: ${file.absolutePath} (${file.length()} bytes) tookMs=$reportMs", display = false)
                    val headUnit = copyHeadUnitLogs(file)
                    // Show saved only after KC2Log copies finish writing.
                    host.log("Log saved: ${file.absolutePath} (${file.length()} bytes)" +
                        " reportMs=$reportMs totalMs=${SystemClock.uptimeMillis() - started}", display = !quiet || !host.videoActive)
                    finished {
                        CoorlayPanel(activity, "Log saved", "The files are ready to copy").apply {
                            message((listOf(file.absolutePath) + headUnit.map { it.absolutePath }).joinToString("\n"))
                            action("Done", primary = true) { }; show()
                        }
                    }
                } catch (error: Exception) {
                    host.log("Could not save the log" + ": ${error.javaClass.simpleName}: ${error.message}")
                    finished {
                        CoorlayPanel(activity, "Could not save the log").apply {
                            message("${directory.absolutePath}\n${error.message}\n" + "Choose a writable folder on the USB stick or internal storage.")
                            action("OK", primary = true) { }; show()
                        }
                    }
                } finally {
                    exportRunning = false
                }
            }
        }
    }
}

/** A phone the driver picked in settings; the old "phone" key also held automatic picks and is ignored. */
internal const val CHOSEN_PHONE = "chosenPhone"
/** Wireless attempts without a press; separate from vehicle autostart. */
internal const val AUTO_WIRELESS = "autoWireless"
/**
 * Wireless CarPlay over Wi-Fi Direct (on by default since 2026-10-13) or, when off, over the head-unit hotspot. A new key:
 * the old "manual" switch (hotspot, on by default) is no longer read.
 */
internal const val WIFI_DIRECT = "wifiDirect"
internal fun hotspotMode(prefs: SharedPreferences) = BuildConfig.WIRELESS_ENABLED || !prefs.getBoolean(WIFI_DIRECT, true)
internal const val USB_CHARGING_LIMIT = "usbChargingLimit"
internal fun defaultUsbChargingLimit(firmware: String = android.os.Build.DISPLAY.orEmpty()) =
    firmware.contains(".H50.", ignoreCase = true)
