package com.coorlay.coolray

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.*
import android.widget.*
import com.coorlay.AirPlayPersistence
import com.coorlay.CoorlayBootstrap
import com.coorlay.UiText.tr
import com.coorlay.airplay.*
import com.coorlay.media.AndroidMediaSink
import com.coorlay.media.CarPlayTouchMapper
import com.coorlay.network.CarPlayVpnService
import com.coorlay.network.WifiP2pGroupManager
import com.coorlay.orchestration.*
import com.coorlay.transport.Iap2IdentificationConfig
import com.coorlay.transport.LegacyUsbNative
import com.shilapi.xcertplay.ui.ThreeFingerSwipeDetector
import com.shilapi.xcertplay.ui.component.QuickHudView
import java.util.concurrent.Executors

/** Native API-18 shell for the measured Neusoft/Coolray head unit. */
class CoolrayActivity : Activity(), SurfaceHolder.Callback {
    companion object {
        const val EXTRA_AUTOSTART = "autostart"
        fun autoConnectEnabled(context: Context) =
            BuildConfig.AUTOMATIC_CONNECTION_ENABLED &&
                context.getSharedPreferences("coolray43", Context.MODE_PRIVATE).getBoolean("autoConnect", true)
    }
    private val tasks = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val bluetoothTasks = Executors.newSingleThreadExecutor { action ->
        Thread(action, "coolray-bluetooth-probe").apply { isDaemon = true }
    }
    private val bluetoothProbe = BluetoothProbe(handler, bluetoothTasks, read = ::readBluetooth)
    private val diagnosticBluetoothProbe = BluetoothProbe(handler, bluetoothTasks, read = ::readBluetooth)
    private val bluetoothEnableTasks = Executors.newSingleThreadExecutor { action ->
        Thread(action, "coorlay-bluetooth-enable").apply { isDaemon = true }
    }
    private val hotspotTasks = Executors.newSingleThreadExecutor { action ->
        Thread(action, "coorlay-hotspot").apply { isDaemon = true }
    }
    private val bluetoothEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == OEM_SOURCE_CHANGED) {
                val source = intent.getStringExtra("sourceType")
                log("OEM source=$source", display = false)
                // The head unit's Bluetooth stays connected to the CarPlay iPhone; its music player may take over by
                // itself when A2DP comes up. Without a MODE press that is not the driver's choice: CarPlay stays.
                if (source == "audio_bt" && controller != null && videoActive && !driverChoseSource()) {
                    log("OEM Bluetooth music came up without MODE; CarPlay keeps the screen and sound", display = false)
                    if (carPlayCall() != null) log("CALL: Bluetooth source left alone during the call", display = false)
                    else if (spuriousTakeoverAllowed()) {
                        sink?.resumeMusic("Bluetooth music without MODE")
                        returnToCarPlay("Bluetooth music without MODE", bringToFront = true)
                    }
                    return
                }
                // Only a running CarPlay session (video shown) takes part in MODE; with coorlay open but no
                // iPhone connected, MODE stays the firmware's own radio/Bluetooth rotation.
                if (source != null && source != "CarPlay" && controller != null && videoActive && modeCycle.sourceChanged(source)) {
                    // The firmware's MODE rotation wrapped: this press belongs to CarPlay.
                    modeReturn.schedule(MODE_RETURN_DELAY_MS) {
                        returnToCarPlay("MODE: CarPlay's turn after $source", bringToFront = true)
                    }
                }
            } else if (intent?.action == OEM_CALL_STATE) {
                // With the stock Bluetooth kept, this shows whether a call runs on the head unit's phone (HFP) or in CarPlay.
                oemCallState = intent.getIntExtra("callstate", -1)
                log("OEM call state=$oemCallState carPlay=${controller != null && videoActive} " +
                    "audio: ${oemAudioState()}", display = false)
            } else if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                log("BT STATE broadcast previous=${intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, -1)} " +
                    "current=${intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)}", display = false)
            }
        }
    }
    private val prefs by lazy { getSharedPreferences("coolray43", Context.MODE_PRIVATE) }
    private val detailedLogs get() = BuildConfig.DEBUG && prefs.getBoolean(DETAILED_LOGS, BuildConfig.DETAILED_LOGS_DEFAULT)
    private val journal by lazy { ConnectionJournal(filesDir) { Log.e("CarPlay", "Could not write the journal", it) } }
    private val screens by lazy { SettingsScreens(this, settingsHost, journal) }
    private val settingsHost = object : SettingsScreens.Host {
        override val prefs get() = this@CoolrayActivity.prefs
        override val destroyed get() = this@CoolrayActivity.destroyed
        override val videoActive get() = this@CoolrayActivity.videoActive
        override var bluetoothSnapshot
            get() = this@CoolrayActivity.bluetoothSnapshot
            set(value) { this@CoolrayActivity.bluetoothSnapshot = value }
        override fun log(message: String, display: Boolean) = this@CoolrayActivity.log(message, display)
        override fun cancelPreflight() = this@CoolrayActivity.cancelPreflight()
        override fun stopSession() {
            stopAuto("disconnect")
            this@CoolrayActivity.stopSession(releaseHotspot = true)
        }
        override fun probeBluetooth(done: (BluetoothSnapshot) -> Unit) = bluetoothProbe.start(callback = done)
        override fun cancelBluetoothProbe() = bluetoothProbe.cancel()
        override fun probeBluetoothForDiagnostics(done: (BluetoothSnapshot) -> Unit) = diagnosticBluetoothProbe.start(callback = done)
        override fun displaySelection() = this@CoolrayActivity.displaySelection()
        override fun recordUsbDiagnostics() = this@CoolrayActivity.recordUsbDiagnostics()
        override fun wallpaperChanged() = home.invalidate()
        override fun vehicleSettingsChanged() = updateVehicleFeatures()
        override fun pairNewIphone() = pairNewFactoryIphone()
        override fun restoreFactoryBluetooth() = restoreFactoryBluetoothManually()
        override val carPlayActive get() = this@CoolrayActivity.controller != null && this@CoolrayActivity.videoActive
        override fun refreshCarPlayResolution() = updateVideoBounds()
        override fun reconnectCarPlay() {
            val wireless = this@CoolrayActivity.sessionWireless
            stopAuto("fullscreen resolution")
            this@CoolrayActivity.stopSession(releaseHotspot = true)
            handler.postDelayed({ if (!destroyed) connect(wireless, manual = true) }, 500)
        }
    }
    private lateinit var screen: SurfaceView
    private lateinit var cornerMask: CarPlayCornerMask
    private lateinit var content: FrameLayout
    private var sessionCanvas: CarPlayResolution.Size? = null
    private lateinit var home: CoorlayHomeView
    private lateinit var sessionBar: LinearLayout
    private lateinit var quickBar: QuickHudView
    private val swipe by lazy { ThreeFingerSwipeDetector(dp(72).toFloat(), 1.15f, 350L) }
    private var quickNight = false
    private val dayNightTick = object : Runnable {
        override fun run() {
            if (destroyed) return
            applyDayNightMode()
            handler.postDelayed(this, 60_000)
        }
    }
    /** The coorlay home screen is shown over a running CarPlay session (Back). */
    private var menuOverCarPlay = false
    private var sessionWireless = false
    /** A [LegacySoftAp.stop] is queued on the hotspot worker; the next wireless start must turn the network on again. */
    private var hotspotStopping = false
    private var resumed = false
    private var autoConnect = false
    private var autoGocSuppressed = false
    private var factoryBluetoothRestored = false
    private var autoAttemptAt = 0L
    private val activityCreatedAt = SystemClock.uptimeMillis()
    private var autoAttempts = 0
    private lateinit var progress: ConnectionProgressView
    /** The driver pressed «Wireless»: progress is shown and failures are retried before anything is asked. */
    private var wirelessFlow = false
    private var wirelessConnecting = false
    /** A USB connection is shown on the progress card (pressed, or the iPhone was plugged in with coorlay open). */
    private var usbFlow = false
    private val usbNotFound = Runnable { if (usbFlow && lastUsbStatus == CarPlayStatus.WaitingForIphone) usbFailed(UsbFailure.NOT_FOUND, "no iPhone in 15 s") }
    private var lastUsbStatus: CarPlayStatus? = null
    private var wirelessRetries = 0
    private var wirelessRetryToken = 0
    private var wirelessWaitToken = 0
    private var waitingForFactoryIphone = false
    private var wirelessAttemptId = 0
    private var wirelessGocRetryForAttempt = -1
    private var failedAttemptId = -1
    /** Last status of the wireless session, for a progress card opened while it runs. */
    private var lastWirelessStatus: CarPlayStatus? = null
    /** The driver went to the head unit's Bluetooth to pair; coming back continues the connection. */
    private var resumeWirelessAfterPairing = false
    private val autoTick = object : Runnable {
        override fun run() {
            if (!autoConnect || destroyed) return
            autoStep()
            handler.postDelayed(this, AUTO_TICK_MS)
        }
    }
    private val hideSessionBar = Runnable {
        if (::sessionBar.isInitialized && sessionBar.visibility == View.VISIBLE) {
            sessionBar.visibility = View.GONE
        }
    }
    private var videoActive = false
    @Volatile private var controller: CarPlayController? = null
    @Volatile private var sink: AndroidMediaSink? = null
    private var pendingVpn = false
    private var vpnWindowDeparted = false
    private var factoryBluetoothObserver: java.io.Closeable? = null
    // Written by the session worker (wired Bluetooth address) and read on the UI thread.
    @Volatile private var bluetoothSnapshot: BluetoothSnapshot? = null
    private var destroyed = false
    @Volatile private var generation = 0
    private var startingWiredGeneration = -1
    /** This connection's phone: picked by the driver or the only connected one (only that one is tried). */
    private var sessionPhone: String? = null
    /** This connection's first try when the choice timed out; the other paired phones follow. */
    private var sessionPreferredPhone: String? = null
    /** The [generation] whose start threw (its status line already says why). */
    @Volatile private var failedRun = -1
    private val usbRecovery = UsbRecoveryPolicy()
    private var usbRecoveryTask: Runnable? = null
    private var wiredRequested = false
    private val e01BtAudio by lazy { E01BtAudioSetting(this, { log(it, display = false) }) }
    @Volatile private var e01Cluster: E01ClusterMedia? = null
    @Volatile private var e01NowPlaying = com.coorlay.media.CarPlayNowPlaying()
    private val e01MediaButtons by lazy {
        E01MediaButtons(this, { prefs.getBoolean("e01WheelKeys", true) &&
            videoActive && controller?.hasLiveAirPlaySession() == true },
            { controller?.sendMediaButton(it) == true })
    }
    private var hardKeys: OemHardKeys? = null
    private val wheelKeys = OemHardKeys.Decoder()
    private var e01HardKeys: OemHardKeys? = null
    private val e01CallKey = E01CallKeyHandler(handler, {
        if (!destroyed && e01HardKeys != null && videoActive && prefs.getBoolean("e01WheelKeys", true) &&
            controller?.hasLiveAirPlaySession() == true && oemCallState == 0) controller?.callPhase() else null
    }, { command -> sendE01CallCommand(command) })
    private val e01HardKeyHandler = E01HardKeyHandler(handler, { button ->
        val sent = controller?.sendMediaButton(button) == true
        log("E01 steering media=$button sent=$sent", display = false)
    }, {
        if (!destroyed && e01HardKeys != null && videoActive && prefs.getBoolean("e01WheelKeys", true) &&
            controller?.hasLiveAirPlaySession() == true) {
            val sent = controller?.requestSiri() == true
            log("E01 steering Siri sent=$sent", display = false)
        }
    })
    private val modeReturn = PendingModeReturn({ task, delay -> handler.postDelayed(task, delay) }, handler::removeCallbacks)
    private val modeCycle = ModeCycle({ SystemClock.uptimeMillis() })
    @Volatile private var clusterNavigation: com.coorlay.hud.CoolrayClusterNavigation? = null
    @Volatile private var clusterMedia: com.coorlay.hud.CoolrayClusterMedia? = null
    private val clusterTick = object : Runnable {
        override fun run() {
            val navigation = clusterNavigation
            val media = clusterMedia
            if (navigation == null && media == null) return
            tasks.execute { navigation?.tick(); media?.tick() }
            handler.postDelayed(this, 1000)
        }
    }
    @Volatile private var wlanStats: WlanStats? = null
    @Volatile private var wlanStatsLogged = false
    @Volatile private var hotspotStarting = false
    private var homeStatusReading = false
    private var homeStatusReadAt = 0L
    private val homeStatusTick = object : Runnable {
        override fun run() {
            if (destroyed) return
            val now = SystemClock.uptimeMillis()
            if (!homeStatusReading && now - homeStatusReadAt >= HOME_STATUS_REFRESH_MILLIS) {
                homeStatusReading = true
                homeStatusReadAt = now
                diagnosticBluetoothProbe.start { snapshot ->
                    bluetoothSnapshot = snapshot
                    homeStatusReading = false
                    if (!destroyed) refreshHomeConnectionStatus()
                }
            }
            refreshHomeConnectionStatus()
            handler.postDelayed(this, 2_000L)
        }
    }
    private val wlanTick = object : Runnable {
        override fun run() {
            val stats = wlanStats ?: return
            tasks.execute {
                stats.sample()?.let { if (wlanStatsLogged) log(it, display = false) }
                if (stats.silentSamples >= WIRELESS_SILENT_SAMPLES) runOnUiThread { wirelessSilent(stats) }
            }
            handler.postDelayed(this, WLAN_STATS_MS)
        }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        pendingVpn = state?.getBoolean("pendingVpn", false) ?: false
        vpnWindowDeparted = pendingVpn
        journal.loadHistory()
        hotspotTasks.execute {
            LegacySoftAp.recoverOrphaned(applicationContext) { log(it, display = false) }
        }
        E01GocLifecycle.reconcile(applicationContext) { log(it, display = false) }
        E01MediaButtons.releaseReceiver(this)
        e01BtAudio.restore()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applySettingsFullScreen()
        if (android.os.Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1001)
        }
        val root = FrameLayout(this)
        content = root
        root.setBackgroundColor(Color.BLACK)
        screen = SurfaceView(this)
        screen.holder.addCallback(this)
        screen.setOnTouchListener { view, event -> handleCarPlayTouch(view, event); true }
        root.addView(screen, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        cornerMask = CarPlayCornerMask(this)
        root.addView(cornerMask, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        home = CoorlayHomeView(
            this,
            listOf(
                { connect(true) },
                { connect(false) },
                { screens.settingsMenu() },
                ::exitPressed,
            ),
            autoConnectChanged = { enabled ->
                prefs.edit().putBoolean(AUTO_WIRELESS, enabled).apply()
                if (enabled) armWirelessReconnect() else stopAuto("quick Auto Connect off")
                home.refreshQuickControls()
            },
            fullscreenChanged = { enabled ->
                prefs.edit().putBoolean(SettingsScreens.SETTINGS_FULL_SCREEN, enabled).apply()
                applySettingsFullScreen()
                home.refreshQuickControls()
            },
            zoomChanged = { zoom ->
                prefs.edit().putString("carPlayZoom", zoom).apply()
                updateVideoBounds()
                if (controller != null) {
                    val wireless = sessionWireless
                    stopAuto("quick display zoom")
                    stopSession(releaseHotspot = true)
                    handler.postDelayed({
                        if (!destroyed) connect(wireless, manual = true)
                    }, 500)
                }
                home.refreshQuickControls()
            },
        )
        diagnosticBluetoothProbe.start { snapshot ->
            bluetoothSnapshot = snapshot
            runOnUiThread { if (!destroyed) refreshHomeConnectionStatus() }
        }
        handler.post(homeStatusTick)
        // Over a running CarPlay the menu must not let taps fall through to the phone's screen.
        home.isClickable = true
        root.addView(home, FrameLayout.LayoutParams(-1, -1))
        // Over CarPlay the head unit's Back key opens two buttons at the top edge (the OEM climate bar covers the bottom).
        sessionBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
        fun barButton(label: String, danger: Boolean, action: () -> Unit) = Button(this).apply {
            text = label; textSize = 19f; isAllCaps = false; setSingleLine(true)
            setTextColor(if (danger) 0xffffaab6.toInt() else CoorlayStyle.TEXT)
            background = CoorlayStyle.clickable(this@CoolrayActivity, primary = !danger, danger = danger)
            setPadding(dp(30), dp(8), dp(30), dp(8)); minimumHeight = dp(54); minWidth = dp(220)
            setOnClickListener { action() }
        }
        sessionBar.addView(barButton("‹   " + "Back", danger = false) { showAppMenu() },
            LinearLayout.LayoutParams(-2, dp(56)))
        sessionBar.addView(barButton("Disconnect", danger = true) { stopAuto("disconnect"); stopSession(releaseHotspot = true); log("Disconnected") },
            LinearLayout.LayoutParams(-2, dp(56)).apply { leftMargin = dp(18) })
        root.addView(sessionBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(14) })
        // No status line under the cards any more (agreed 2026-10-13): the progress card speaks during a connection,
        // everything else goes to the journal (Settings → Diagnostics).
        progress = ConnectionProgressView(this)
        root.addView(progress, FrameLayout.LayoutParams(-1, -1))
        quickBar = QuickHudView(this, false, prefs.getInt("e01NavigationStream", android.media.AudioManager.STREAM_MUSIC),
            onDisconnect = { quickBar.dismissNow(); stopAuto("disconnect"); stopSession(releaseHotspot = true) },
            onAudioSelected = { stream ->
                prefs.edit().putInt("e01NavigationStream", stream).apply()
                quickBar.dismissNow()
                Toast.makeText(this, "Audio routing applies at the next connection", Toast.LENGTH_SHORT).show()
            },
            onToggleNight = {
                val next = !quickNight
                if (controller?.setNightMode(next) == true) quickNight = next
                else log("Quick bar: could not send night mode")
                quickBar.setNight(quickNight)
            },
            onExit = { quickBar.dismissNow(); stopSession(releaseHotspot = true); finish() },
            onDismiss = { quickBar.dismissNow() },
            onBackToHome = {
                quickBar.dismissNow()
                if (controller != null) showAppMenu() else showHome()
            })
        root.addView(quickBar, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        handler.post(dayNightTick)
        // Newer test Android has a software navigation bar; the API-18 head unit
        // keeps its existing fullscreen theme and native navigation behavior.
        if (android.os.Build.VERSION.SDK_INT >= 19) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_FULLSCREEN
        }
        root.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            updateVideoBounds(right - left, bottom - top)
        }
        if (BuildConfig.DEBUG) ConnectionDiagnostics.platform(this).forEach { log(it, display = false) }
        if (BuildConfig.COOLRAY_INTEGRATION_ENABLED) {
            try { registerReceiver(bluetoothEvents, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply { addAction(OEM_SOURCE_CHANGED); addAction(OEM_CALL_STATE) }) }
            catch (error: Exception) { log("BT STATE receiver: ${error.javaClass.simpleName}: ${error.message}", display = false) }
            restoreBluetooth("coorlay started")
            hardKeys = OemHardKeys(this, report = { log(it, display = false) }) { key, action ->
                runOnUiThread { if (!destroyed) onWheelKey(key, action) }
            }.also { it.start() }
        }
        log("Ready for manual USB connection")
        if (!BuildConfig.AUTOMATIC_CONNECTION_ENABLED) return
        if (!pendingVpn && intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect(false, manual = false)
        if (BuildConfig.WIRELESS_ENABLED && usableWirelessBluetoothAddress(prefs.getString(LAST_PHONE, null))) armWirelessReconnect()
        if (intent.getBooleanExtra(EXTRA_AUTOSTART, false)) moveToBackgroundForAutostart()
    }
    /** Steering-wheel keys from the Neusoft key service; every key is journaled to map further codes. */
    private fun onWheelKey(key: Int, action: Int) {
        if (key == OemHardKeys.KEY_MODE && action == OemHardKeys.ACTION_UP) {
            // The driver moved on to the next source before the delayed return ran.
            if (modeReturn.cancel()) log("MODE: delayed return to CarPlay cancelled by a new press", display = false)
            modeCycle.modePressed()
            lastModePressAt = SystemClock.uptimeMillis()
        }
        if (key == OemHardKeys.KEY_CALL) {
            onCallKey(action)
            return
        }
        val button = wheelKeys.mediaButton(key, action)
        val sent = button?.let { controller?.sendMediaButton(it) }
        log("HARDKEY key=0x${Integer.toHexString(key)} action=$action" +
            (button?.let { " -> CarPlay media=$it sent=${sent == true}" } ?: ""), display = false)
    }
    /** Until then (uptimeMillis) a pause of coorlay is the stock phone screen opened by the wheel's call key. */
    private var callKeyReturnUntil = 0L
    /** Last com.neusoft.geely.callstatechanged value: non-zero while the stock phone has a Bluetooth (HFP) call. */
    @Volatile private var oemCallState = 0
    /**
     * The wheel's phone key during a CarPlay call: a short press answers a ringing call and ends any other.
     * The stock Bluetooth phone gets the key as well; with no HFP call of its own it opens its screen over
     * CarPlay (user, 2026-10-21: «the call keys switch to Bluetooth»), so coorlay comes back to the front.
     * An HFP call is the stock phone's: then it alone handles the key, as before.
     */
    private fun onCallKey(action: Int) {
        val short = wheelKeys.shortPress(OemHardKeys.KEY_CALL, action)
        val active = controller
        val phase = active?.callPhase()
        val carPlayCall = active != null && videoActive && phase != null && oemCallState == 0
        if (active != null && videoActive) {
            handler.post { if (!destroyed) bringToFront() }
            for (delay in listOf(40L, 100L, 700L, 1200L, 2000L))
                handler.postDelayed({ if (!destroyed && controller === active) bringToFront() }, delay)
        }
        // The stock phone opens its screen on the release 60-100 ms before coorlay sees it (KC2Log, 2026-10-21), so
        // the return to coorlay is armed on the press; a long press is the firmware's and disarms it. The stock
        // screen showed for 0.6-0.8 s while only the checks below brought coorlay back (1.0.3-4-debug on the unit).
        when (action) {
            OemHardKeys.ACTION_DOWN -> if (carPlayCall) callKeyReturnUntil = SystemClock.uptimeMillis() + CALL_KEY_WATCH_MS
            OemHardKeys.ACTION_LONG_PRESS -> callKeyReturnUntil = 0L
        }
        if (!short || active == null || !carPlayCall) {
            log("HARDKEY key=0x${Integer.toHexString(OemHardKeys.KEY_CALL)} action=$action" +
                (if (short) " CarPlay call=${phase ?: "none"} oemCall=$oemCallState: left to the head unit" else ""), display = false)
            return
        }
        val answer = phase == com.coorlay.media.CarPlayCallState.Phase.RINGING
        val sent = if (answer) active.answerCall() else active.endCall()
        log("HARDKEY key=0x${Integer.toHexString(OemHardKeys.KEY_CALL)} action=$action call=$phase -> CarPlay " +
            "${if (answer) "answer" else "end call"} sent=$sent", display = false)
        // Covered at once, coorlay already came back from onPause; these catch a stock screen that opens late.
        for (delay in CALL_KEY_RETURN_DELAYS_MS) handler.postDelayed({
            if (!destroyed && controller === active && !resumed) bringToFront()
        }, delay)
    }
    /** Ordinary Android media keys (other firmwares, USB/Bluetooth remotes). */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (e01MediaButtons.dispatch(event)) return true
        if (!BuildConfig.COOLRAY_INTEGRATION_ENABLED) return super.dispatchKeyEvent(event)
        val active = controller
        if (active != null) {
            val button = CarPlayMediaButton.forKeyCode(event.keyCode)
            val siri = CarPlayMediaButton.opensSiri(event.keyCode)
            if (button != null || siri) {
                if (event.action == KeyEvent.ACTION_UP) {
                    val sent = if (siri) active.requestSiri() else active.sendMediaButton(button!!)
                    log("KEY ${KeyEvent.keyCodeToString(event.keyCode)} -> CarPlay sent=$sent", display = false)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!BuildConfig.AUTOMATIC_CONNECTION_ENABLED) return
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            // The controller owns attach/re-enumeration events during an active connection.
            // USB wins over a wireless attempt that has not shown CarPlay yet.
            if ((wirelessFlow || wirelessConnecting || (controller != null && sessionWireless)) && !videoActive) {
                log("AUTO USB iPhone attached; dropping the wireless attempt", display = false)
                stopSession()
            }
            if (shouldStartUsbOnAttach(controller != null, pendingVpn, startingWiredGeneration, generation))
                connect(false, manual = false)
        }
        if (intent.getBooleanExtra(EXTRA_AUTOSTART, false)) moveToBackgroundForAutostart()
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    /** Always fitted to the screen at full load: the resolution switches were removed (agreed 2026-10-13). */
    private fun displaySelection(): CarPlayResolution.Selection {
        val fallback = android.graphics.Point()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealSize(fallback)
        val width = content.width.takeIf { it > 0 } ?: fallback.x
        val height = content.height.takeIf { it > 0 } ?: fallback.y
        val viewportHeight = if (prefs.getBoolean(SettingsScreens.SETTINGS_FULL_SCREEN, true)) 720 else 640
        val zoom = prefs.getString("carPlayZoom", "medium") ?: "medium"
        return CarPlayResolution.select(width, if (viewportHeight == 640) 640 else height,
            automatic = true, reduced = false, zoom = zoom)
    }
    private fun displayConfigForZoom(size: CarPlayResolution.Size, fps: Int): AirPlayDisplayConfig {
        val zoom = prefs.getString("carPlayZoom", "medium") ?: "medium"
        val scale = when (zoom) {
            "small" -> 0.65f
            "large" -> 1.55f
            else -> 1f
        }
        val widthPhysical = (AirPlayDisplaySettings.DEFAULT_WIDTH_PHYSICAL_MM * scale)
            .toInt().coerceAtLeast(1)
        val heightPhysical = (widthPhysical * size.height.toDouble() / size.width)
            .toInt().coerceAtLeast(1)
        return AirPlayDisplayConfig(
            size.width,
            size.height,
            fps = fps,
            widthPhysicalMm = widthPhysical,
            heightPhysicalMm = heightPhysical,
        )
    }
    private fun updateVideoBounds(width: Int = content.width, height: Int = content.height) {
        if (width <= 0 || height <= 0) return
        val fitted = CarPlayResolution.Size(width, height)
        val params = screen.layoutParams as FrameLayout.LayoutParams
        if (params.width != fitted.width || params.height != fitted.height) {
            params.width = fitted.width; params.height = fitted.height; screen.layoutParams = params
        }
        val maskParams = cornerMask.layoutParams as FrameLayout.LayoutParams
        if (maskParams.width != fitted.width || maskParams.height != fitted.height) {
            maskParams.width = fitted.width; maskParams.height = fitted.height; cornerMask.layoutParams = maskParams
        }
    }
    private fun connect(wireless: Boolean, manual: Boolean = true) {
        if (wireless && manual) {
            autoGocSuppressed = false
            factoryBluetoothRestored = false
        }
        if (!BuildConfig.WIRED_ENABLED || (!manual && !BuildConfig.AUTOMATIC_CONNECTION_ENABLED)) return
        if (wireless && !BuildConfig.WIRELESS_ENABLED) {
            CoorlayPanel(this, "CarPlay").apply {
                message("This build supports manual USB connection.")
                show()
            }
            return
        }
        if (!BuildConfig.WIRED_AUTHENTICATION_PROVISIONED) {
            if (manual) CoorlayPanel(this, getString(R.string.app_name)).apply {
                message("CarPlay requires approved accessory provisioning.")
                action("Close", primary = true) { }
                show()
            }
            return
        }
        if (wireless && !(videoActive && sessionWireless) && (pendingVpn || usbFlow || appleUsbPresent())) {
            if (manual) Toast.makeText(this, "Unplug USB to use wireless CarPlay.", Toast.LENGTH_LONG).show()
            return
        }
        if (menuOverCarPlay && videoActive && controller != null) {
            // The lit card is "Back to CarPlay"; the other asks before replacing a running session.
            if (wireless == sessionWireless) showCarPlayView() else confirmSwitch(wireless)
            return
        }
        if (wireless && wirelessConnecting) {
            if (manual && !wirelessFlow) {
                wirelessFlow = true
                wirelessRetries = 0
                startWirelessProgress()
                lastWirelessStatus?.let(::wirelessProgress)
            }
            return
        }
        if (manual && !wireless) stopAuto("manual USB connection")
        if (!wireless && (wirelessFlow || wirelessConnecting)) stopSession()
        cancelUsbRecovery()
        usbRecovery.reset()
        wiredRequested = !wireless
        cancelPreflight()
        if (wireless) {
            endUsbFlow()
            if (manual) {
                // The driver pressed «Wireless»: show the steps, retry quietly, ask only what coorlay cannot decide.
                wirelessFlow = true
                wirelessRetries = 0
                startWirelessProgress()
            }
            wirelessAttempt()
            return
        } else {
            endWirelessFlow()
            // Also for an iPhone plugged in without a press: the card shows coorlay is on it (agreed 2026-10-13).
            startUsbProgress()
            recordUsbDiagnostics()
            try {
                val consent = CarPlayVpnService.prepare(this)
                log("VPN: ${if (consent == null) "permission already granted" else "waiting for permission"}", display = false)
                if (consent != null) {
                    pendingVpn = true
                    vpnWindowDeparted = false
                    log("VPN: asking the driver for the system permission", display = false)
                    usbStep(0, "Allow VPN in the Android window — USB CarPlay does not work without it")
                    startActivityForResult(consent, VPN_CONSENT_REQUEST)
                    return
                }
            } catch (error: Exception) {
                pendingVpn = false
                log("VPN permission error" + ": ${error.javaClass.simpleName}: ${error.message}")
                usbFailed(UsbFailure.VPN, "VPN prepare: ${error.javaClass.simpleName}")
                return
            }
        }
        startSession(wireless)
    }
    /** The other card over a running CarPlay: switching ends it, so the driver confirms first (agreed 2026-10-13). */
    private fun confirmSwitch(wireless: Boolean) {
        val panel = CoorlayPanel(this, "Switch connection")
        panel.message(if (wireless) "CarPlay is already running over USB. Disconnect it and connect wirelessly?"
            else "CarPlay is already running wirelessly. Disconnect it and connect over USB?")
        panel.action(if (wireless) "Connect wirelessly" else "Connect over USB",
            primary = true) {
            log("Driver switched the running CarPlay to ${if (wireless) "wireless" else "USB"}", display = false)
            stopSession(releaseHotspot = true)
            connect(wireless)
        }
        panel.show()
    }
    /** Exit confirms before closing an active CarPlay session. */
    private fun exitPressed() {
        fun exit() { stopAuto("exit"); stopSession(releaseHotspot = true); finish() }
        if (controller == null || !videoActive) { exit(); return }
        val panel = CoorlayPanel(this, "Exit")
        panel.message("CarPlay will be disconnected. Exit the app?")
        panel.action("Exit", danger = true) { exit() }
        panel.show()
    }
    /**
     * One press of «Wi-Fi» runs the whole wireless chain: OEM Bluetooth/ANW, iPhone selection and the
     * CarPlay session, whose controller brings up Wi-Fi Direct itself. In hotspot mode the
     * saved coorlay SoftAP is switched on first if it is off.
     */
    private fun wirelessAttempt() {
        wirelessAttemptId++
        wirelessGocRetryForAttempt = -1
        wirelessConnecting = true
        autoAttemptAt = SystemClock.uptimeMillis()
        lastWirelessStatus = null
        progressStep(WirelessStep.BLUETOOTH, "Preparing connection…")
        waitingForFactoryIphone = false
        wirelessWaitToken++
        val attempt = wirelessAttemptId
        bluetoothProbe.start { snapshot ->
            if (destroyed || attempt != wirelessAttemptId || !wirelessConnecting) return@start
            bluetoothSnapshot = snapshot
            if (snapshot.state == BluetoothAdapter.STATE_ON && snapshot.error == null) {
                onWirelessBluetoothReady(snapshot)
            } else if (snapshot.state == BluetoothAdapter.STATE_OFF ||
                snapshot.state == BluetoothAdapter.STATE_TURNING_OFF) {
                enableFactoryBluetooth()
            } else if (snapshot.state == BluetoothAdapter.STATE_TURNING_ON) {
                progressStep(
                    WirelessStep.BLUETOOTH,
                    "Turning on Bluetooth…",
                )
                handler.postDelayed(::probeWirelessBluetooth, 500)
            } else wirelessUnavailable(
                snapshot.error ?: "Could not read the factory Bluetooth state.",
            )
        }
    }

    private fun enableFactoryBluetooth() {
        val attempt = wirelessAttemptId
        progressStep(
            WirelessStep.BLUETOOTH,
            "Turning on Bluetooth…",
        )
        bluetoothEnableTasks.execute {
            val result = OemBluetoothControl.request(applicationContext, enable = true) {
                log(it, display = false)
            }
            handler.post {
                if (destroyed || attempt != wirelessAttemptId || !wirelessConnecting) return@post
                if (result.error == null && (
                        result.state == OemBluetoothControl.STATE_ON ||
                            result.enableAccepted == true
                    )
                ) {
                    probeWirelessBluetooth()
                } else {
                    wirelessUnavailable(
                        "Could not turn on factory Bluetooth. Enable it in the vehicle settings.",
                    )
                }
            }
        }
    }

    private fun probeWirelessBluetooth() {
        if (!wirelessConnecting || destroyed) return
        val attempt = wirelessAttemptId
        bluetoothProbe.start { snapshot ->
            if (destroyed || attempt != wirelessAttemptId || !wirelessConnecting) return@start
            bluetoothSnapshot = snapshot
            if (snapshot.state == BluetoothAdapter.STATE_ON && snapshot.error == null) {
                onWirelessBluetoothReady(snapshot)
            } else if (snapshot.state == BluetoothAdapter.STATE_OFF ||
                snapshot.state == BluetoothAdapter.STATE_TURNING_OFF) {
                enableFactoryBluetooth()
            } else if (snapshot.state == BluetoothAdapter.STATE_TURNING_ON) {
                handler.postDelayed(::probeWirelessBluetooth, 500)
            } else {
                wirelessUnavailable(
                    snapshot.error ?: "Factory Bluetooth is not ready yet.",
                )
            }
        }
    }

    private fun prepareWirelessGoc(beforeTakeover: BluetoothSnapshot) {
        val attempt = wirelessAttemptId
        val connectedBefore = beforeTakeover.phones.firstOrNull {
            looksLikeIphone(it) && it.address in beforeTakeover.connected
        }
        if (connectedBefore != null) {
            sessionPhone = connectedBefore.address
            log(
                "WIRELESS captured pre-GOC phone ${connectedBefore.label} before controller transition",
                display = false,
            )
        }
        tasks.execute {
            val configured = runCatching {
                LegacySoftAp.configuredFactorySettings(applicationContext)
            }.getOrNull()
            val saved = runCatching {
                HotspotSettings(
                    AirPlayPersistence.loadManualHotspotSsid(applicationContext),
                    AirPlayPersistence.loadManualHotspotPassphrase(applicationContext),
                ).apply(HotspotSettings::validate)
            }.getOrNull()
            log(
                "WIRELESS prerequisite hotspot=${if (configured != null) "factory" else if (saved != null) "saved" else "missing"}; " +
                    "GOC preparing concurrently",
                display = false,
            )
        }
        if (wirelessFlow) progress.preparingBluetooth()
        val startedAt = SystemClock.uptimeMillis()
        E01GocLifecycle.prepare(applicationContext) { ready, message ->
            val elapsed = SystemClock.uptimeMillis() - startedAt
            log(message, display = false)
            log("WIRELESS GOC preparation elapsedMs=$elapsed ready=$ready", display = false)
            handler.post {
                if (destroyed || attempt != wirelessAttemptId || !wirelessConnecting) return@post
                if (!ready) {
                    if (
                        wirelessGocRetryForAttempt != attempt &&
                        (
                            "cancelled" in message.lowercase() ||
                                "recovering" in message.lowercase()
                            ) &&
                        wirelessConnecting
                    ) {
                        wirelessGocRetryForAttempt = attempt
                        handler.postDelayed(
                            { if (!destroyed && attempt == wirelessAttemptId && wirelessConnecting) {
                                prepareWirelessGoc(beforeTakeover)
                            } },
                            750,
                        )
                        return@post
                    }
                    wirelessFailed(
                        if ("recover" in message.lowercase()) {
                            "Bluetooth is recovering. Please wait a moment."
                        } else {
                            message
                        },
                    )
                    return@post
                }
                bluetoothProbe.start { current ->
                    bluetoothSnapshot = current
                    if (current.state == BluetoothAdapter.STATE_ON && current.error == null) {
                        onWirelessBluetoothReady(current)
                    } else if (current.state == BluetoothAdapter.STATE_OFF ||
                        current.state == BluetoothAdapter.STATE_TURNING_OFF
                    ) {
                        E01GocLifecycle.requestRestore(applicationContext)
                        enableFactoryBluetooth()
                    } else {
                        handler.postDelayed(::probeWirelessBluetooth, 500)
                    }
                }
            }
        }
    }
    private fun HotspotSettings.isValid() = try { validate(); true } catch (_: Exception) { false }

    // ---- The driver's wireless flow: progress, quiet retries, and questions only when unavoidable ----

    private enum class WirelessStep { BLUETOOTH, WIFI, IPHONE, CARPLAY }

    private fun startWirelessProgress() {
        val names = WirelessStep.values().map {
            when (it) {
                WirelessStep.WIFI -> "Connecting to Wi-Fi"
                WirelessStep.BLUETOOTH -> "Preparing connection"
                WirelessStep.IPHONE -> "Connecting to your iPhone"
                WirelessStep.CARPLAY -> "Starting CarPlay"
            }
        }
        progress.start("Wireless connection", names, ::cancelWireless)
    }

    private fun progressStep(step: WirelessStep, now: String) { if (wirelessFlow) progress.step(step.ordinal, now) }

    private fun endWirelessFlow() {
        wirelessFlow = false
        wirelessConnecting = false
        waitingForFactoryIphone = false
        wirelessRetryToken++
        wirelessWaitToken++
        closeFactoryBluetoothObserver()
        resumeWirelessAfterPairing = false
        progress.hide()
    }

    private fun cancelWireless() {
        stopAuto("cancel wireless")
        E01GocLifecycle.requestRestore(applicationContext)
        endWirelessFlow()
        stopSession(releaseHotspot = true)
        log("Connection cancelled")
    }

    private fun wirelessFailed(reason: String) {
        wirelessConnecting = false
        if (!wirelessFlow || destroyed || failedAttemptId == wirelessAttemptId) return
        failedAttemptId = wirelessAttemptId
        log("WIRELESS attempt $wirelessAttemptId failed: $reason", display = false)
        if (wirelessRetries < WIRELESS_RETRIES) {
            wirelessRetries++
            progress.note("Attempt ${wirelessRetries + 1} of ${WIRELESS_RETRIES + 1}…")
            val token = ++wirelessRetryToken
            handler.postDelayed({
                if (!destroyed && wirelessFlow && token == wirelessRetryToken) {
                    if (appleUsbPresent()) wirelessUnavailable("Unplug USB to use wireless CarPlay.")
                    else {
                        stopSession()
                        wirelessAttempt()
                    }
                }
            }, WIRELESS_RETRY_DELAY_MS)
            return
        }
        if (sessionWireless) releaseHotspot()
        progress.failed(wirelessFailureMessage(reason),
            "Close" to ::cancelWireless, "Try again" to ::retryWireless)
    }

    private fun wirelessFailureMessage(reason: String): String {
        val value = reason.lowercase(java.util.Locale.ROOT)
        return when {
            "automatic hotspot activation failed" in value ||
                ("hotspot" in value && ("could not" in value || "couldn't" in value)) ->
                "Your car's hotspot couldn't start."
            "goc" in value && ("preflight" in value || "preparation" in value || "supervisor" in value) ->
                "Bluetooth couldn't start. Please try again."
            "pair the iphone" in value || "no iphone" in value ->
                "No iPhone connected. Connect it in the vehicle's Bluetooth settings."
            "hotspot" in value && ("off" in value || "turn on" in value || "turn it on" in value) ->
                "Your car's hotspot is turned off. Enable it and try again."
            "password" in value || "passphrase" in value || "wpa2 settings" in value ->
                "Check your saved hotspot name and password."
            "no airplay tcp" in value || "control channel closed before tunnel" in value ->
                "Your iPhone could not join the car's hotspot."
            "bluetooth" in value && ("recover" in value || "restore" in value) ->
                "Bluetooth is recovering. Please wait a moment."
            "rfcomm" in value || "local socket" in value || "try again" in value ||
                ("iphone" in value && "connect" in value) ->
                "Couldn't connect to your iPhone. Make sure Bluetooth is enabled."
            "authentication" in value || "mfi" in value || "identification" in value ->
                "Your iPhone could not complete CarPlay authentication. Try again."
            else ->
                "CarPlay could not start. Please try again."
        }
    }

    private fun retryWireless() {
        stopSession()
        connect(true)
    }

    private fun looksLikeIphone(phone: PairedPhone) = phone.label.contains("iphone", ignoreCase = true)

    /** Status lines of the session as progress steps; failures go to [wirelessFailed]. */
    private fun wirelessProgress(status: CarPlayStatus) {
        when (status) {
            CarPlayStatus.DiscoveringMfi, CarPlayStatus.MfiReady, CarPlayStatus.StartingHotspot ->
                progressStep(WirelessStep.WIFI, "Connecting to Wi-Fi…")
            CarPlayStatus.ConnectingBluetooth, CarPlayStatus.WaitingForPairedIphone ->
                progressStep(WirelessStep.IPHONE, "Connecting to your iPhone… Unlock it and approve CarPlay if prompted.",)
            CarPlayStatus.RunningWireless, CarPlayStatus.RunningControl, CarPlayStatus.WirelessActive ->
                progressStep(WirelessStep.CARPLAY, "Starting CarPlay…")
            is CarPlayStatus.Failed -> wirelessFailed(status.message)
            CarPlayStatus.ControlEnded -> if (!videoActive) wirelessFailed("Wireless iAP2 control timed out")
            CarPlayStatus.BootstrapComplete -> {
                wirelessConnecting = false
                stopAuto("iAP2 bootstrap complete")
                progress.message(
                    "iAP2 bootstrap complete",
                    "RFCOMM, identification and MFi succeeded. Wi-Fi CarPlay was not started.",
                    "Close" to { endWirelessFlow() },
                )
            }
            else -> Unit
        }
    }

    // ---- The USB connection on the same card (agreed 2026-10-13) ----

    private enum class UsbFailure { NOT_FOUND, VPN, START }

    private fun startUsbProgress() {
        usbFlow = true
        lastUsbStatus = null
        handler.removeCallbacks(usbNotFound)
        progress.start("Connecting to iPhone",
            listOf("iPhone over USB", "Preparing CarPlay", "Starting CarPlay"),
            onCancel = { endUsbFlow(); stopSession(); log("Connection cancelled") })
    }

    private fun usbStep(index: Int, now: String) { if (usbFlow) progress.step(index, now) }

    private fun endUsbFlow() {
        if (!usbFlow) return
        usbFlow = false
        handler.removeCallbacks(usbNotFound)
        progress.hide()
    }

    private fun usbFailed(kind: UsbFailure, reason: String) {
        if (!usbFlow || destroyed) return
        handler.removeCallbacks(usbNotFound)
        log("USB connection failed ($kind): $reason", display = false)
        val message = when (kind) {
            UsbFailure.NOT_FOUND -> "No iPhone found on USB. Check the cable and plug the iPhone in again."
            UsbFailure.VPN -> "USB CarPlay does not work without the VPN permission. Press «Try again» and allow VPN."
            UsbFailure.START -> "CarPlay did not start. Select Try again."
        }
        progress.failed(message, "Close" to { endUsbFlow(); stopSession() },
            "Try again" to { stopSession(); connect(false) })
    }

    /** Status lines of a USB session as the three steps; the order never goes back (Pairing comes late, as a note). */
    private fun usbProgress(status: CarPlayStatus) {
        lastUsbStatus = status
        if (!usbFlow) return
        if (status != CarPlayStatus.WaitingForIphone) handler.removeCallbacks(usbNotFound)
        when (status) {
            CarPlayStatus.DiscoveringMfi, CarPlayStatus.MfiReady, CarPlayStatus.DiscoveringIphone -> usbStep(0, "Preparing…")
            CarPlayStatus.WaitingForIphone -> {
                usbStep(0, "Waiting for the iPhone… Check the cable")
                handler.removeCallbacks(usbNotFound); handler.postDelayed(usbNotFound, USB_NOT_FOUND_MS)
            }
            CarPlayStatus.RequestingIphonePermission -> usbStep(0, "Tick «Use by default» and press «OK»")
            CarPlayStatus.WaitingForReenumeration -> usbStep(0, "The iPhone is switching to CarPlay…")
            CarPlayStatus.Pairing -> progress.note("On the iPhone, tap «Trust» and enter the passcode")
            CarPlayStatus.SelectingConfiguration, CarPlayStatus.OpeningDataPaths -> usbStep(1, "Preparing the USB connection…")
            CarPlayStatus.ConnectingControl, CarPlayStatus.AttachingNetwork -> usbStep(1, "Preparing CarPlay…")
            CarPlayStatus.RunningControl -> usbStep(2, "Waiting for the CarPlay picture…")
            else -> Unit
        }
    }

    /** A running CarPlay picture went away without the driver asking: say so on the card until it is closed. */
    private fun connectionLost(wireless: Boolean, byIphone: Boolean = false) {
        if (destroyed) return
        if (wireless && byIphone) stopAuto("wireless CarPlay ended by iPhone")
        endWirelessFlow(); endUsbFlow()
        val close = "Close" to { progress.hide() }
        val text = when {
            byIphone -> "The iPhone ended CarPlay"
            wireless -> "Connection to the iPhone lost."
            appleUsbPresent() -> "The USB CarPlay data session ended, but the iPhone is still attached."
            else -> "The iPhone is disconnected from USB. CarPlay will start automatically when it is reconnected."
        }
        log("CarPlay lost (${if (wireless) "wireless" else "USB"}${if (byIphone) ", ended by the iPhone" else ""})", display = false)
        // Automatic wireless reconnect runs only after successful wireless pairing and can be disabled.
        if (wireless) progress.message("CarPlay disconnected", text, close,
            "Connect again" to { progress.hide(); connect(true) })
        else progress.message("CarPlay disconnected", text, close)
    }

    /** The OEM Bluetooth address for a wired session, or null if ANW does not answer within 3 s. */
    private fun wiredBluetoothAddress(): String? {
        if (!AnwBluetoothTransport.available(applicationContext)) return null
        return try {
            bluetoothTasks.submit(java.util.concurrent.Callable { readBluetooth() })
                .get(3, java.util.concurrent.TimeUnit.SECONDS)
                .also { bluetoothSnapshot = it }
                .localAddress?.takeIf { it != NO_BLUETOOTH_ADDRESS }
        } catch (error: Exception) {
            log("Bluetooth address for wired CarPlay unavailable: ${error.javaClass.simpleName}", display = false)
            null
        }
    }
    private fun readBluetooth(): BluetoothSnapshot {
        if (!BuildConfig.WIRELESS_ENABLED && !BuildConfig.COOLRAY_INTEGRATION_ENABLED)
            return BluetoothSnapshot(null, error = "Coolray integration disabled")
        if (E01GocSppTransport.available(applicationContext)) {
            try {
                val factory = OkavangoFactoryBluetooth.read(applicationContext)
                return BluetoothSnapshot(
                    state = if (factory.enabled) BluetoothAdapter.STATE_ON
                    else BluetoothAdapter.STATE_OFF,
                    phones = factory.paired.map { PairedPhone(it.address, it.name) },
                    localAddress = factory.localAddress,
                    backend = OemBluetoothDiagnostics.NFORETEK_BACKEND,
                    connected = setOfNotNull(factory.hfpAddress, factory.a2dpAddress),
                    hfpConnected = setOfNotNull(factory.hfpAddress),
                    localName = factory.localName.takeIf(String::isNotBlank),
                )
            } catch (error: Throwable) {
                log(
                    "E01 authoritative factory Bluetooth read failed: " +
                        "${error.javaClass.simpleName}: ${error.message}",
                    display = false,
                )
            }
        }
        if (!AnwBluetoothTransport.available(applicationContext)) {
            val snapshot = BluetoothSnapshot.read()
            if (!BuildConfig.WIRELESS_ENABLED) return snapshot
            val address = snapshot.localAddress?.takeIf(::usableWirelessBluetoothAddress) ?: runCatching {
                android.provider.Settings.Secure.getString(contentResolver, "bluetooth_address")
            }.getOrNull()
            if (snapshot.state == BluetoothAdapter.STATE_ON && usableWirelessBluetoothAddress(address))
                return snapshot.copy(localAddress = address)
            if (E01GocSppTransport.available(applicationContext)) {
                try {
                    val factory = OkavangoFactoryBluetooth.read(applicationContext)
                    val connected = setOfNotNull(factory.hfpAddress, factory.a2dpAddress)
                    return BluetoothSnapshot(
                        state = if (factory.enabled) BluetoothAdapter.STATE_ON else BluetoothAdapter.STATE_OFF,
                        phones = factory.paired.map { PairedPhone(it.address, it.name) },
                        localAddress = factory.localAddress,
                        backend = OemBluetoothDiagnostics.NFORETEK_BACKEND,
                        connected = connected,
                        hfpConnected = setOfNotNull(factory.hfpAddress),
                        localName = factory.localName.takeIf(String::isNotBlank),
                    )
                } catch (error: Throwable) {
                    log(
                        "E01 bootstrap factory Bluetooth read failed: " +
                            "${error.javaClass.simpleName}: ${error.message}",
                        display = false,
                    )
                }
            }
            if (OemBluetoothDiagnostics.hasNforetek(applicationContext))
                return snapshot.copy(backend = OemBluetoothDiagnostics.NFORETEK_BACKEND,
                    error = "This Nforetek firmware does not expose the RFCOMM/iAP2 channel. Use USB.")
            return snapshot.copy(error = snapshot.error ?: "The Bluetooth adapter is unavailable or has no usable local address.")
        }
        return try {
            AnwBluetoothTransport.open(applicationContext) { log(it, display = false) }.use { client ->
                val address = client.localAddress()
                check(usableWirelessBluetoothAddress(address)) { "The factory Bluetooth address is unavailable" }
                val peers = client.pairedDevices()
                val connected = runCatching { client.connectedAddresses() }.getOrDefault(emptySet())
                    .filter { address -> peers.any { it.address.equals(address, true) } }
                    .map { address -> peers.first { it.address.equals(address, true) }.address }.toSet()
                BluetoothSnapshot(client.androidState(), peers.map { PairedPhone(it.address, it.name) }, address,
                    backend = ANW_BACKEND, connected = connected)
            }
        } catch (error: Exception) {
            log("ANW probe failed: ${error.javaClass.simpleName}: ${error.message}", display = false)
            BluetoothSnapshot(null, error = error.message ?: error.javaClass.simpleName, backend = ANW_BACKEND)
        }
    }
    private fun wirelessUnavailable(message: String) {
        wirelessConnecting = false
        log("Wireless preflight: $message", display = false)
        if (wirelessFlow) progress.failed(
            wirelessFailureMessage(message),
            "Close" to { endWirelessFlow() },
        )
    }

    private fun onWirelessBluetoothReady(snapshot: BluetoothSnapshot) {
        log(
            "WIRELESS factory snapshot backend=${snapshot.backend} state=${snapshot.state} " +
                "paired=${snapshot.phones.size} connected=${snapshot.connected.size} " +
                "hfp=${snapshot.hfpConnected.size}",
            display = false,
        )
        if (snapshot.phones.isEmpty()) {
            if (E01GocLifecycle.active() || E01GocLifecycle.preparing()) {
                E01GocLifecycle.requestRestore(applicationContext)
            }
            waitForFactoryIphone(snapshot)
        } else {
            // The phone in the car changes (user, 2026-10-12): a phone chosen in Settings wins; otherwise the one the head
            // unit is linked to right now when it is the only one; with several, the driver gets 10 s to pick and then
            // the phone that connected last is tried first.
            val chosen = prefs.getString(CHOSEN_PHONE, null)?.let { address ->
                snapshot.phones.firstOrNull { it.address.equals(address, ignoreCase = true) }?.address
            }
            val last = prefs.getString(LAST_PHONE, null)?.let { address ->
                snapshot.phones.firstOrNull { it.address.equals(address, ignoreCase = true) }?.address
            }
            val connected = snapshot.phones.filter { it.address in snapshot.connected }
            val compatibleConnected = connected.filter {
                looksLikeIphone(it) || it.address in snapshot.hfpConnected
            }
            if (compatibleConnected.isEmpty()) {
                val retained = E01GocLifecycle.ready() &&
                    E01GocLifecycle.persistent(applicationContext) &&
                    (prefs.getString(CHOSEN_PHONE, null)
                        ?: prefs.getString(LAST_PHONE, null))?.let { address ->
                            snapshot.phones.any { it.address.equals(address, true) }
                        } == true
                if (retained) {
                    sessionPhone = prefs.getString(CHOSEN_PHONE, null)
                        ?: prefs.getString(LAST_PHONE, null)
                    log(
                        "WIRELESS persistent candidate retained; reconnecting last paired iPhone",
                        display = false,
                    )
                    continueWithConnectedPhone()
                    return
                }
                if (E01GocLifecycle.active() || E01GocLifecycle.preparing()) {
                    E01GocLifecycle.requestRestore(applicationContext)
                }
                waitForFactoryIphone(snapshot)
                return
            }
            sessionPhone = null; sessionPreferredPhone = null
            val automatic = selectConnectedFactoryPhone(
                snapshot,
                preferredAddress = last,
                chosenAddress = chosen,
            )
            if (automatic != null) {
                sessionPhone = automatic.address
                if (automatic.address in connected.map { it.address }) {
                    log(
                        "WIRELESS phone: currently connected iPhone (${automatic.label})",
                        display = false,
                    )
                }
            } else if (!wirelessFlow) {
                wirelessConnecting = false
                return
            } else {
                wirelessUnavailable(
                    "No iPhone is connected. Connect it in the vehicle's Bluetooth settings.",
                )
                return
            }
            continueWithPhone()
        }
    }

    private fun waitForFactoryIphone(snapshot: BluetoothSnapshot) {
        waitingForFactoryIphone = true
        wirelessConnecting = false
        if (!wirelessFlow) {
            wirelessFlow = true
            wirelessRetries = 0
            startWirelessProgress()
        }
        if (factoryBluetoothObserver == null && OkavangoFactoryBluetooth.isAvailable(applicationContext)) {
            factoryBluetoothObserver = OkavangoFactoryBluetooth.observe(
                applicationContext,
                onChange = {
                    if (!waitingForFactoryIphone || destroyed) return@observe
                    bluetoothProbe.start { current ->
                        bluetoothSnapshot = current
                        if (current.state == BluetoothAdapter.STATE_OFF ||
                            current.state == BluetoothAdapter.STATE_TURNING_OFF
                        ) {
                            closeFactoryBluetoothObserver()
                            waitingForFactoryIphone = false
                            wirelessConnecting = true
                            enableFactoryBluetooth()
                            return@start
                        }
                        val connected = current.phones.any {
                            (looksLikeIphone(it) || it.address in current.hfpConnected) &&
                                it.address in current.connected
                        }
                        if (connected) {
                            closeFactoryBluetoothObserver()
                            waitingForFactoryIphone = false
                            wirelessConnecting = true
                            onWirelessBluetoothReady(current)
                        }
                    }
                },
                report = { log(it, display = false) },
            )
        }
        val factoryName = snapshot.localName
            ?.trim()
            ?.takeIf(String::isNotBlank)
            ?: "the vehicle Bluetooth"
        log(
            "WIRELESS waiting for factory HFP/iPhone; paired=${snapshot.phones.size} " +
                "connected=${snapshot.connected.size} name=$factoryName",
            display = false,
        )
        if (wirelessFlow) progress.waitingForPhone(factoryName)
        val token = ++wirelessWaitToken
        handler.postDelayed({
            if (destroyed || !waitingForFactoryIphone || !wirelessFlow || token != wirelessWaitToken) {
                return@postDelayed
            }
            bluetoothProbe.start { current ->
                bluetoothSnapshot = current
                if (current.state == BluetoothAdapter.STATE_OFF ||
                    current.state == BluetoothAdapter.STATE_TURNING_OFF
                ) {
                    closeFactoryBluetoothObserver()
                    waitingForFactoryIphone = false
                    wirelessConnecting = true
                    enableFactoryBluetooth()
                    return@start
                }
                val connectedIphones = current.phones.filter {
                    (looksLikeIphone(it) || it.address in current.hfpConnected) &&
                        it.address in current.connected
                }
                if (current.state == BluetoothAdapter.STATE_ON &&
                    current.error == null &&
                    connectedIphones.isNotEmpty()
                ) {
                    closeFactoryBluetoothObserver()
                    waitingForFactoryIphone = false
                    wirelessConnecting = true
                    onWirelessBluetoothReady(current)
                } else {
                    wirelessConnecting = true
                    waitForFactoryIphone(current)
                }
            }
        }, IPHONE_WAIT_POLL_MILLIS)
    }

    private fun closeFactoryBluetoothObserver() {
        factoryBluetoothObserver?.let { runCatching { it.close() } }
        factoryBluetoothObserver = null
    }

    private fun continueWithPhone() {
        bluetoothProbe.start { fresh ->
            bluetoothSnapshot = fresh
            val stillConnected = hasConnectedCompatibleIphone(fresh)
            if (!stillConnected) {
                sessionPhone = null
                waitForFactoryIphone(fresh)
                return@start
            }
            continueWithConnectedPhone()
        }
    }

    private fun continueWithConnectedPhone() {
        if (E01GocLifecycle.ready()) {
            if (wirelessFlow) {
                progressStep(
                    WirelessStep.WIFI,
                    "Connecting to Wi-Fi…",
                )
            }
            startSession(true)
            return
        }
        progressStep(
            WirelessStep.BLUETOOTH,
            "Preparing CarPlay Bluetooth…",
        )
        val attempt = wirelessAttemptId
        E01GocLifecycle.prepare(applicationContext) { ready, message ->
            log(message, display = false)
            handler.post {
                if (destroyed || attempt != wirelessAttemptId || !wirelessConnecting) return@post
                if (ready) {
                    progressStep(
                        WirelessStep.WIFI,
                        "Connecting to Wi-Fi…",
                    )
                    startSession(true)
                } else {
                    wirelessFailed(
                        if ("recover" in message.lowercase()) {
                            "Bluetooth is recovering. Please wait a moment."
                        } else {
                            message
                        },
                    )
                }
            }
        }
    }
    private fun cancelPreflight() {
        bluetoothProbe.cancel()
        pendingVpn = false
        vpnWindowDeparted = false
    }

    private fun cancelWirelessPreparation() {
        stopAuto("factory Bluetooth action")
        autoGocSuppressed = true
        wirelessRetryToken++
        wirelessWaitToken++
        waitingForFactoryIphone = false
        wirelessConnecting = false
        closeFactoryBluetoothObserver()
        E01GocLifecycle.requestRestore(applicationContext)
        if (progress.showing) endWirelessFlow()
    }

    private fun pairNewFactoryIphone() {
        cancelWirelessPreparation()
        stopSession()
        val panel = CoorlayPanel(
            this,
            "Pair New iPhone",
            "Restoring factory Bluetooth first.",
        )
        panel.note(
            panel.section("Connect in the vehicle"),
            "Disconnect the previously connected iPhone in factory Bluetooth. " +
                "If pairing was attempted before, remove the GEELY_BT record on this iPhone, " +
                "unlock it, and pair again in the factory Bluetooth screen. " +
                "Verify music or call audio before returning to CarPlay. Candidate GOC cannot " +
                "perform first-time pairing.",
        )
        panel.action("Open factory Bluetooth", primary = true) {
            panel.close()
            openFactoryBluetooth()
        }
        panel.action("Close") { }
        panel.show()
        awaitFactoryRestore {
            panel.setHeading("Pair New iPhone", "Factory Bluetooth is ready for pairing.")
        }
    }

    private fun restoreFactoryBluetoothManually() {
        val restore = {
            cancelWirelessPreparation()
            stopSession(releaseHotspot = true)
            E01GocLifecycle.requestRestore(applicationContext)
            awaitFactoryRestore {
                factoryBluetoothRestored = true
                refreshHomeConnectionStatus()
                CoorlayPanel(this, "Factory Bluetooth").apply {
                    message(
                        "Factory Bluetooth restored. Select Wireless to resume the stock-first flow.",
                    )
                    action("Close", primary = true) { }
                    show()
                }
            }
        }
        if (videoActive && controller != null && sessionWireless) {
            CoorlayPanel(this, "Restore Factory Bluetooth").apply {
                message(
                    "Restoring stock Bluetooth may interrupt the current CarPlay session. Continue?",
                )
                action("Cancel") { }
                action("Restore", danger = true) {
                    close()
                    restore()
                }
                show()
            }
        } else restore()
    }

    private fun openFactoryBluetooth() {
        val native = packageManager.getLaunchIntentForPackage(
            OemBluetoothDiagnostics.UI_PACKAGE,
        ) ?: packageManager.getLaunchIntentForPackage(OemBluetoothDiagnostics.PACKAGE)
        if (native != null) startActivity(native)
        else startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    private fun awaitFactoryRestore(onReady: () -> Unit) {
        val deadline = System.currentTimeMillis() + 90_000
        val check = object : Runnable {
            override fun run() {
                if (destroyed || !E01GocLifecycle.isStockRestored()) {
                    if (!destroyed && System.currentTimeMillis() < deadline) {
                        handler.postDelayed(this, 500)
                    } else if (!destroyed) {
                        log("Factory Bluetooth restoration did not complete within 90s", display = false)
                    }
                    return
                }
                onReady()
            }
        }
        handler.postDelayed(check, 500)
    }
    override fun onSaveInstanceState(state: Bundle) {
        state.putBoolean("pendingVpn", pendingVpn)
        super.onSaveInstanceState(state)
    }
    /** Coming back to coorlay after it was fully hidden means the driver chose CarPlay again. */
    override fun onRestart() {
        super.onRestart()
        if (sink?.musicYielded == true) returnToCarPlay("back to coorlay", bringToFront = false)
    }
    private fun returnToCarPlay(reason: String, bringToFront: Boolean) {
        if (destroyed) return
        val active = controller ?: return
        val activeSink = sink ?: return
        if (bringToFront) bringToFront()
        if (videoActive && menuOverCarPlay) showCarPlayView()
        carPlayCall()?.let { phase ->
            log("CALL: sound not returned during the call ($reason, phase=$phase): the call audio stays where the driver put it", display = false)
            return
        }
        log("AUDIO before return: ${oemAudioState()}", display = false)
        if (activeSink.resumeMusic(reason)) {
            // Untaking the main audio routes the iPhone's music back over CarPlay (not the Bluetooth
            // A2DP link the OEM player opened). If no stream arrives, resume with the Play/Pause
            // toggle: the iPhone ignores the HID Play usage (0xB0) and coorlay had paused it.
            val untaken = active.changeMainAudio(take = false)
            log("CarPlay sound returned ($reason), changeModes untake=$untaken", display = false)
            handler.postDelayed({
                if (!destroyed && controller === active && sink === activeSink && !activeSink.musicStreaming && carPlayCall() == null) {
                    val sent = active.sendMediaButton(CarPlayMediaButton.PLAY_PAUSE)
                    log("CarPlay music did not start after the return; Play/Pause sent=$sent", display = false)
                }
            }, RESUME_CHECK_DELAY_MS)
        } else log("CarPlay sound not returned ($reason): focus not gained or never given away", display = false)
        handler.postDelayed({ if (!destroyed) log("AUDIO after return: ${oemAudioState()}", display = false) }, AUDIO_STATE_DELAY_MS)
    }
    /**
     * Shows coorlay over the OEM radio/Bluetooth screen. Android 4.3 ignores a plain startActivity
     * from a background task, so the task is moved to front explicitly (REORDER_TASKS).
     */
    private fun bringToFront() {
        val moved = try {
            (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).moveTaskToFront(taskId, 0)
            true
        } catch (error: Exception) {
            log("moveTaskToFront: ${error.javaClass.simpleName}: ${error.message}", display = false)
            false
        }
        if (!moved) try {
            startActivity(Intent(this, CoolrayActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } catch (error: Exception) { log("Could not bring coorlay to the screen: ${error.message}", display = false) }
        log("coorlay to front: moveTaskToFront=$moved", display = false)
    }
    /** OEM source bookkeeping and the customized focus owner, to see what keeps the speakers. */
    private fun oemAudioState(): String {
        val resolver = contentResolver
        fun setting(name: String) = try { android.provider.Settings.System.getString(resolver, name) } catch (_: Exception) { "?" }
        val audio = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val focusType = try { audio.javaClass.getMethod("getActiveAudioFocusType").invoke(audio) } catch (_: Exception) { "n/a" }
        return "AllSource=${setting("AllSource")} HK_Source=${setting("HK_Source")} " +
            "focusType=$focusType musicActive=${audio.isMusicActive} carPlayYielded=${sink?.musicYielded}"
    }
    override fun onPause() {
        resumed = false
        if (pendingVpn) vpnWindowDeparted = true
        val activeCall = controller?.callPhase() != null || oemCallState != 0
        if (videoActive && activeCall) {
            val active = controller
            for (delay in listOf(30L, 100L, 350L, 800L))
                handler.postDelayed({
                    if (!destroyed && active != null && controller === active && !resumed) {
                        log("CALL/SIRI: covered by another screen, coorlay returns", display = false)
                        bringToFront()
                    }
                }, delay)
        }
        if (SystemClock.uptimeMillis() < callKeyReturnUntil) {
            callKeyReturnUntil = 0L
            val active = controller
            handler.postDelayed({
                if (!destroyed && active != null && controller === active && oemCallState == 0 && !resumed) {
                    log("HARDKEY call key: covered by another screen, coorlay returns", display = false)
                    bringToFront()
                }
            }, CALL_KEY_PAUSE_RETURN_MS)
        }
        super.onPause()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            val granted = grantResults.firstOrNull() ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            log("MICROPHONE permission granted=$granted", display = !granted)
        }
    }
    override fun onResume() {
        super.onResume()
        resumed = true
        applySettingsFullScreen()
        E01GocLifecycle.reconcile(applicationContext) { log(it, display = false) }
        hotspotTasks.execute {
            LegacySoftAp.recoverOrphaned(applicationContext) { log(it, display = false) }
        }
        // Some factory permission activities omit the result callback. Confirm the actual grant.
        if (pendingVpn && vpnWindowDeparted) {
            resumeAfterVpn()
            if (pendingVpn) {
                pendingVpn = false
                log("VPN permission not granted; press USB to try again")
                usbFailed(UsbFailure.VPN, "not granted (no result)")
            }
        }
        // Back from pairing in the head unit's Bluetooth: go on without another press.
        if (resumeWirelessAfterPairing) {
            resumeWirelessAfterPairing = false
            log("WIRELESS back from Bluetooth pairing; continuing", display = false)
            retryWireless()
        }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySettingsFullScreen()
    }
    private fun applySettingsFullScreen() {
        if (prefs.getBoolean(SettingsScreens.SETTINGS_FULL_SCREEN, true)) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility =
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            handler.postDelayed({ reapplyFullscreenWindowIfEnabled() }, 50)
            handler.postDelayed({ reapplyFullscreenWindowIfEnabled() }, 300)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
        }
    }
    private fun reapplyFullscreenWindowIfEnabled() {
        if (!destroyed && prefs.getBoolean(SettingsScreens.SETTINGS_FULL_SCREEN, true)) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility =
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }
    private fun resumeAfterVpn() {
        if (!pendingVpn) return
        try {
            if (CarPlayVpnService.prepare(this) == null) {
                pendingVpn = false
                log("VPN: permission confirmed")
                startSession(false)
            }
        } catch (error: Exception) {
            pendingVpn = false
            log("Could not check the VPN permission" + ": ${error.message}")
            usbFailed(UsbFailure.VPN, "check: ${error.message}")
        }
    }
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != VPN_CONSENT_REQUEST || !pendingVpn) return
        resumeAfterVpn()
        if (pendingVpn) {
            pendingVpn = false
            log(if (result == RESULT_OK) "Android did not confirm the VPN permission; press USB again"
                else "VPN permission not granted")
            usbFailed(UsbFailure.VPN, "result=$result")
        }
    }
    private fun startSession(wireless: Boolean, recoveringUsb: Boolean = false) {
        if (!BuildConfig.WIRED_ENABLED || (wireless && !BuildConfig.WIRELESS_ENABLED)) return
        val wirelessBluetoothAddress = bluetoothSnapshot?.localAddress
        val connectedWirelessPhone = java.util.concurrent.atomic.AtomicReference<String>()
        sessionWireless = wireless
        lastWirelessStatus = null
        // A USB attach intent can arrive during onCreate, before fullscreen layout.
        // Wait for the actual viewport instead of negotiating display.getSize().
        if (content.width <= 0 || content.height <= 0) {
            val pendingGeneration = generation
            content.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (destroyed || generation != pendingGeneration || (content.width > 0 && content.height > 0)) {
                        content.viewTreeObserver.removeOnGlobalLayoutListener(this)
                        if (!destroyed && generation == pendingGeneration) startSession(wireless, recoveringUsb)
                    }
                }
            })
            return
        }
        cancelUsbRecovery()
        if (recoveringUsb) usbRecovery.started() else usbRecovery.reset()
        wiredRequested = !wireless
        val run = ++generation
        if (!wireless) startingWiredGeneration = run
        // Snapshot on the UI thread once. Settings and subsequent window changes
        // must not change the negotiated canvas or touch coordinates mid-session.
        val display = displaySelection()
        sessionCanvas = display.video
        updateVideoBounds()
        log(display.diagnostic(), display = false)
        showHome()
        log("Preparing ${if (wireless) "Wi-Fi" else "USB"} CarPlay")
        handler.postDelayed({
            // A start that already failed has said why; this hint is only for one still hanging.
            if (!destroyed && generation == run && controller == null && failedRun != run) {
                log("CarPlay did not start within 15 s. Save the log to check the last step.")
                if (!wireless) usbFailed(UsbFailure.START, "start not finished in 15 s")
            }
        }, 15000)
        tasks.execute {
            var newSink: AndroidMediaSink? = null
            var newController: CarPlayController? = null
            try {
                val old = controller; controller = null; old?.close()
                clusterNavigation?.close(); clusterNavigation = null
                clusterMedia?.close(); clusterMedia = null
                if (old != null && !old.awaitClosed(5000)) {
                    log("Finishing the previous session…")
                    if (!old.awaitClosed(15000)) throw StartRefused("The previous session did not end within 20 s. Save the log.")
                }
                sink?.close(); sink = null
                if (generation != run) return@execute
                // Verifies the actual JNI library and its errno convention without touching a device.
                log("START: JNI and MFi keys", display = false)
                check(LegacyUsbNative.transfer(-1, 0x81, ByteArray(1), 0, 1, 1) == -9)
                if (!wireless && !BuildConfig.WIRED_AUTHENTICATION_PROVISIONED) {
                    log("WIRED authentication not provisioned: approved MFi assets are required", display = true)
                    return@execute
                }
                CoorlayBootstrap.ensure(this)
                if (!wireless) log("START: ${LegacyUsbTls.install()}", display = false)
                val identity = AirPlayPersistence.loadIdentity(this)
                val pairings = AirPlayPersistence.loadPairings(this) { id, key -> AirPlayPersistence.savePairing(this, id, key) }
                val size = display.video
                // The iPhone links the CarPlay accessory to the car's Bluetooth by this address; with
                // zeros it treats the OEM Bluetooth as a separate A2DP speaker and moves music there
                // when the OEM Bluetooth player starts (MODE). Wired CarPlay must not depend on the
                // OEM binder, so the read is bounded and zeros remain the fallback.
                val mac = if (BuildConfig.COOLRAY_INTEGRATION_ENABLED) {
                    bluetoothSnapshot?.localAddress?.takeIf { it != NO_BLUETOOTH_ADDRESS } ?: wiredBluetoothAddress()
                } else null
                log("CarPlay bluetoothIDs=${if (mac == null) "none" else "OEM adapter"}", display = false)
                // Always on since the switch was removed (agreed 2026-10-13).
                val microphone = true
                val bootstrapOnly = wireless &&
                    E01GocSppTransport.bootstrapOnly(applicationContext)
                val factoryHotspot = if (wireless && !bootstrapOnly) try {
                    hotspotStarting = true
                    val saved = HotspotSettings(
                        AirPlayPersistence.loadManualHotspotSsid(applicationContext),
                        AirPlayPersistence.loadManualHotspotPassphrase(applicationContext),
                    )
                    val detected = LegacySoftAp.configuredFactorySettings(applicationContext)
                    val settings = detected ?: saved.also { it.validate() }
                    val result = LegacySoftAp.start(
                        applicationContext,
                        settings,
                        cancelled = { generation != run || destroyed },
                        report = { log(it, display = false) },
                    )
                    check(result.ready) { result.error ?: "Factory hotspot did not become ready" }
                    settings.also {
                        AirPlayPersistence.saveManualHotspotSsid(applicationContext, it.ssid)
                        AirPlayPersistence.saveManualHotspotPassphrase(applicationContext, it.credential)
                    }
                } catch (error: Exception) {
                    var cause: Throwable = error
                    while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
                    log(
                        "HOTSPOT automatic factory activation failed: " +
                            "${cause.javaClass.simpleName}: ${cause.message}",
                        display = false,
                    )
                    val saved = HotspotSettings(
                        AirPlayPersistence.loadManualHotspotSsid(applicationContext),
                        AirPlayPersistence.loadManualHotspotPassphrase(applicationContext),
                    )
                    if (LegacySoftAp.isEnabled(applicationContext) != true ||
                        runCatching { saved.validate() }.isFailure
                    ) {
                        failedRun = run
                        runOnUiThread {
                            if (generation == run && !destroyed) {
                                wirelessUnavailable(
                                    "Automatic hotspot activation failed. Turn on the factory hotspot in the head-unit settings.",
                                )
                            }
                        }
                        return@execute
                    }
                    log(
                        "Hotspot configuration masked by firmware; using verified saved fallback SSID",
                        display = false,
                    )
                    saved
                } finally {
                    hotspotStarting = false
                } else null
                if (generation != run) return@execute
                val appName = getString(R.string.app_name)
                val airplay = AirPlayConfig(appName, CoorlayBootstrap.deviceId(identity),
                    if (wireless) wirelessBluetoothAddress ?: NO_BLUETOOTH_ADDRESS else mac ?: NO_BLUETOOTH_ADDRESS, "220.68",
                    displayConfigForZoom(size, fps = AirPlayPersistence.loadFps(this)), hevc = false, microphone = microphone,
                    manufacturer = appName, model = "Coolray Neusoft", oemLabel = "GEELY",
                    // CarPlay's "back to the car" icon; without it iOS shows a blank tile with no label.
                    icons = listOf(AirPlayIcon(256, 256, carPlayReturnIcon())),
                    // No AAC next to PCM in the realtime streams: with it the iPhone ended the wireless session
                    // (tester, 2026-10-11) or played music on its own speaker (user, 2026-10-12); test switch removed.
                    detailedDiagnostics = detailedLogs,
                    mainBufferedAudio = wireless, opusAudio = wireless)
                val manual = factoryHotspot != null
                val runtime = CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL,
                    identification = Iap2IdentificationConfig(appName, "Coolray-Neusoft", appName,
                        identity.pairingId, BuildConfig.VERSION_NAME, "C3ALFUS", 1),
                    label = appName, hostName = "coorlay-coolray",
                    transport = if (wireless) CarPlayTransport.WIRELESS else CarPlayTransport.WIRED,
                    wirelessHotspotMode = if (manual) WirelessHotspotMode.MANUAL else WirelessHotspotMode.WIFI_P2P,
                    manualHotspotSsid = factoryHotspot?.ssid, manualHotspotPassphrase = factoryHotspot?.credential.orEmpty(),
                    manualHotspotSecurity = if (manual) ManualHotspotSecurity.WPA2 else ManualHotspotSecurity.OPEN,
                    wirelessBluetoothDeviceAddress = if (wireless) sessionPhone else null,
                    wirelessBluetoothPreferredAddress = sessionPreferredPhone ?: prefs.getString(LAST_PHONE, null),
                    wirelessBootstrapOnly = bootstrapOnly,
                    availableCurrentMilliAmps = 0,
                    advertisePowerSourceUpdate = !BuildConfig.OMIT_POWER_SOURCE_UPDATE,
                    detailedTransportLogs = detailedLogs)
                if (!wireless) log("USB configuration preference=${runtime.wiredUsbConfiguration ?: "auto"}; " +
                    "PowerSourceUpdate=${if (runtime.advertisePowerSourceUpdate) "enabled" else "omitted"}; " +
                    "factory charging preserved", display = false)
                val mediaSink = AndroidMediaSink(this, size.width, size.height, report = { log(it) },
                    onVideoActive = { runOnUiThread { if (generation == run && !destroyed) {
                        if (wireless && !videoActive) {
                            wirelessConnecting = false
                            connectedWirelessPhone.get()?.let { address ->
                                prefs.edit().putString(LAST_PHONE, address).apply()
                                armWirelessReconnect()
                            }
                        }
                        videoActive = true
                        if (wireless) {
                            log(
                                "WIRELESS timing appToFirstFrameMs=" +
                                    "${SystemClock.uptimeMillis() - activityCreatedAt} " +
                                    "attemptToFirstFrameMs=${SystemClock.uptimeMillis() - autoAttemptAt}",
                                display = false,
                            )
                        }
                        updateVehicleFeatures()
                        cancelUsbRecovery()
                        usbRecovery.reset()
                        // Connected: hide the card (including an earlier CarPlay disconnected card).
                        // CarPlay itself is the confirmation.
                        if (wireless && wirelessFlow) log("WIRELESS connected after ${wirelessRetries} quiet retries", display = false)
                        if (wireless && wirelessFlow) {
                            progress.connected()
                            handler.postDelayed({
                                if (!destroyed && generation == run) {
                                    endWirelessFlow()
                                    progress.hide()
                                    if (!menuOverCarPlay) showCarPlayView()
                                }
                            }, 600)
                        } else {
                            endWirelessFlow()
                            endUsbFlow()
                            progress.hide()
                            if (!menuOverCarPlay) showCarPlayView()
                        }
                        // Started in the background (autostart): CarPlay is ready, show it.
                        if (!resumed && prefs.getBoolean("autoOpenOnConnection", true)) bringToFront()
                    } } },
                    onMusicFocusLost = lost@{
                        e01Cluster?.audioOwnershipChanged()
                        controller?.callPhase()?.let { phase ->
                            // changeModes and Pause during a call made the iPhone reconsider the call's audio route.
                            log("CALL: audio focus lost during the call (phase=$phase, ${oemAudioState()}); " +
                                "no changeModes, no pause", display = false)
                            return@lost
                        }
                        if (BuildConfig.COOLRAY_INTEGRATION_ENABLED && !driverChoseSource() && spuriousTakeoverAllowed()) {
                            // Not a MODE press: e.g. the stock Bluetooth player when A2DP to the CarPlay iPhone comes up.
                            log("Audio focus taken without MODE (${oemAudioState()}); CarPlay music keeps playing", display = false)
                            runOnUiThread { if (!destroyed) sink?.resumeMusic("focus taken without MODE") }
                            return@lost
                        }
                        // Another head-unit source (MODE: radio, USB, Bluetooth) took the speakers.
                        val taken = controller?.changeMainAudio(take = true)
                        val sent = controller?.sendMediaButton(CarPlayMediaButton.PAUSE)
                        log("Another sound source: CarPlay music muted, changeModes take=${taken == true}, pause sent=${sent == true}", display = false)
                        runOnUiThread { if (!destroyed) log("AUDIO after loss: ${oemAudioState()}", display = false) }
                    },
                    onMusicFocusRegained = {
                        e01Cluster?.audioOwnershipChanged()
                        runOnUiThread { modeCycle.carPlayActive() }
                    },
                    navigationStreamType = prefs.getInt("e01NavigationStream", -1).takeIf { it in 0..20 })
                newSink = mediaSink
                if (screen.holder.surface.isValid) mediaSink.setSurface(screen.holder.surface)
                val media = CarPlayMediaEngine(mediaSink, microphoneEnabled = microphone,
                    videoDecryptorFactory = { key -> LegacyVideoCrypto.create(key) { log(it, display = false) } })
                log("START: creating the USB/Wi-Fi controller", display = false)
                val listener = object : AirPlaySessionListener {
                    override fun onDebugLog(message: String) {
                        if (generation == run && message.startsWith(RFCOMM_CONNECTED)) {
                            val address = message.removePrefix(RFCOMM_CONNECTED).trim()
                            if (usableWirelessBluetoothAddress(address)) connectedWirelessPhone.set(address)
                        }
                        // Teardown timing arrives after the next start has already begun; it explains a slow start.
                        if (generation == run || " teardown " in message) log(message, display = false)
                    }
                    override fun onTransportError(message: String) {
                        runOnUiThread { if (generation == run && !destroyed) {
                            val pictureShown = videoActive
                            showHome(); log("Transport error" + ": $message")
                            val retrying = recoverUsb(message, run)
                            if (pictureShown && !wireless && retrying) {
                                progress.message(
                                    "Restoring connection",
                                    "The USB data session was interrupted. The iPhone is still attached; reconnecting automatically.",
                                    "Cancel" to {
                                        cancelUsbRecovery()
                                        progress.hide()
                                    },
                                )
                            } else if (pictureShown) connectionLost(wireless)
                            else if (wireless) wirelessFailed("transport: $message")
                            else if (!retrying) usbFailed(UsbFailure.START, "transport: $message")
                        } }
                    }
                    override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {
                        // The E01 factory Bluetooth stack stays available for calls and music.
                        if (type.equals("disableBluetooth", ignoreCase = true))
                            log("CarPlay disableBluetooth received", display = false)
                    }
                    override fun onSessionEnded(session: AirPlaySession) {
                        runOnUiThread {
                            if (generation == run) {
                                val pictureShown = videoActive
                                showHome()
                                log("CarPlay session ended")
                                restoreBluetooth("session ended")
                                if (pictureShown && !destroyed) connectionLost(wireless)
                                if (wireless && pictureShown && !destroyed) releaseHotspot()
                            }
                        }
                    }
                }
                val receiver = CarPlayController(this, runtime, airplay, identity, pairings, listener, media,
                    reportStatus = { current -> if (generation == run) {
                        if (current == CarPlayStatus.OpeningDataPaths || current == CarPlayStatus.RunningControl) {
                            cancelUsbRecovery()
                            usbRecovery.started()
                        }
                        if (current == CarPlayStatus.WirelessActive) {
                            E01GocLifecycle.releaseAfterHandoff(applicationContext)
                        }
                        log(statusLabel(current))
                        if (current is CarPlayStatus.Failed) runOnUiThread {
                            if (wireless) E01GocLifecycle.requestRestore(applicationContext)
                            val pictureShown = videoActive
                            if (generation == run && !destroyed) showHome()
                            val retrying = recoverUsb(current.message, run)
                            if (generation == run && !destroyed) {
                                // «iAP2 link ended» is the iPhone closing the session, not a coorlay crash (tester read it as one).
                                if (pictureShown && !wireless && retrying) {
                                    progress.message(
                                        "Restoring connection",
                                        "The USB CarPlay data session was interrupted. Reconnecting automatically.",
                                        "Cancel" to {
                                            cancelUsbRecovery()
                                            progress.hide()
                                        },
                                    )
                                } else if (pictureShown) connectionLost(wireless, byIphone = "iAP2 link ended" in current.message)
                                else if (!wireless && !retrying) usbFailed(UsbFailure.START, current.message)
                            }
                        }
                        // A failed wireless session does not recover by itself. Its teardown (tunnel, Bluetooth,
                        // Bonjour, hotspot) starts now instead of on the next press, which then found it still
                        // closing («The previous session did not end within 5 s», 2026-10-09 video).
                        if (current is CarPlayStatus.Failed && wireless) tasks.execute {
                            if (controller === newController) newController?.close()
                        }
                        if (current == CarPlayStatus.WaitingForIphone) recordUsbDiagnostics()
                        if (!wireless) runOnUiThread { if (generation == run && !destroyed) usbProgress(current) }
                        // The controller reports on the main thread.
                        if (wireless) { lastWirelessStatus = current; wirelessProgress(current) }
                    } },
                    loadPairRecord = { fingerprint ->
                        AirPlayPersistence.loadLockdownRecord(this, fingerprint)
                    },
                    savePairRecord = { fingerprint, record ->
                        AirPlayPersistence.saveLockdownRecord(this, fingerprint, record)
                    },
                    clearPairRecord = { fingerprint ->
                        AirPlayPersistence.clearLockdownRecord(this, fingerprint)
                    },
                    wirelessBluetoothFactory = if (wireless && E01GocSppTransport.available(applicationContext)) {
                        { E01GocSppTransport.open(applicationContext) }
                    } else if (wireless && AnwBluetoothTransport.available(applicationContext)) {
                        { AnwBluetoothTransport.open(applicationContext, sdkLog = detailedLogs) { log(it, display = false) } }
                    } else null)
                newController = receiver
                if (generation != run) { receiver.close(); mediaSink.close(); return@execute }
                sink = mediaSink; controller = receiver
                e01NowPlaying = com.coorlay.media.CarPlayNowPlaying()
                receiver.nowPlayingListener = { value ->
                    if (generation == run) {
                        e01NowPlaying = value
                        e01Cluster?.update(value)
                        handler.post {
                            if (generation == run && !destroyed) e01MediaButtons.updatePlayback(value.playing)
                        }
                    }
                }
                if (BuildConfig.COOLRAY_INTEGRATION_ENABLED) {
                    val navigation = com.coorlay.hud.CoolrayClusterNavigation(this) { log(it, display = false) }
                    clusterNavigation = navigation
                    receiver.routeListener = { frame -> navigation.accept(frame) }
                    // While another head-unit source owns the speakers (MODE), the cluster shows that source.
                    val media = com.coorlay.hud.CoolrayClusterMedia(this, { mediaSink.musicYielded }) { log(it, display = false) }
                    clusterMedia = media
                    receiver.nowPlayingListener = { nowPlaying -> media.update(nowPlaying) }
                }
                receiver.callListener = { phase ->
                    log("CALL CarPlay phase=${phase ?: "none"}", display = false)
                    handler.post {
                        if (generation == run && controller === receiver) e01CallKey.reset()
                    }
                }
                if (clusterNavigation != null || clusterMedia != null) {
                    runOnUiThread { handler.removeCallbacks(clusterTick); handler.postDelayed(clusterTick, 1000) }
                }
                // Always sampled in wireless sessions (the silence check needs it); journaled only with detailed logs.
                if (wireless) {
                    wlanStatsLogged = detailedLogs
                    wlanStats = WlanStats(groupOnly = !manual, apOnly = manual)
                    runOnUiThread { handler.removeCallbacks(wlanTick); handler.postDelayed(wlanTick, WLAN_STATS_MS) }
                }
                log("START: starting the controller", display = false)
                receiver.start()
            } catch (error: Throwable) {
                newController?.close(); newSink?.close()
                if (controller === newController) controller = null
                if (sink === newSink) sink = null
                if (generation == run) {
                    failedRun = run
                    runOnUiThread { if (generation == run && !destroyed) {
                        showHome()
                        if (wireless) wirelessFailed("start: ${error.javaClass.simpleName}: ${error.message}")
                        else usbFailed(UsbFailure.START, "start: ${error.javaClass.simpleName}: ${error.message}")
                    } }
                    log(if (error is StartRefused) error.message.orEmpty()
                        else "Start failed" + ": ${error.javaClass.simpleName}: ${error.message}")
                    log(Log.getStackTraceString(error), display = false)
                }
            } finally {
                if (!wireless) handler.post {
                    if (startingWiredGeneration == run) startingWiredGeneration = -1
                }
            }
        }
    }
    /**
     * The iPhone's call (iAP2 CallStateUpdate), null without one. During a call coorlay sends the iPhone no audio
     * changes (changeModes, Play/Pause): the driver moved the call to the iPhone's own speaker and it kept coming
     * back to CarPlay (user, 2026-10-22).
     */
    private fun carPlayCall() = controller?.callPhase()
    /** When the driver last pressed MODE (uptime ms). */
    private var lastModePressAt = 0L
    private val spuriousTakeovers = ArrayDeque<Long>()
    private fun driverChoseSource() = SystemClock.uptimeMillis() - lastModePressAt < MODE_CHOICE_WINDOW_MS
    /** At most a few take-backs a minute, so CarPlay and a stubborn player cannot bounce the speakers forever. */
    private fun spuriousTakeoverAllowed(): Boolean = synchronized(spuriousTakeovers) {
        val now = SystemClock.uptimeMillis()
        while (spuriousTakeovers.isNotEmpty() && now - spuriousTakeovers.first() > 60_000L) spuriousTakeovers.removeFirst()
        if (spuriousTakeovers.size >= 3) { log("Take-back limit reached; leaving the speakers to the other source", display = false); return false }
        spuriousTakeovers.addLast(now); true
    }
    /** Turns the head-unit Bluetooth back on if coorlay turned it off; also on the next start after a crash. */
    private fun restoreBluetooth(reason: String) {
        if (!BuildConfig.COOLRAY_INTEGRATION_ENABLED) return
        if (!prefs.getBoolean(BT_OFF_BY_COORLAY, false)) return
        prefs.edit().putBoolean(BT_OFF_BY_COORLAY, false).commit()
        log("Bluetooth: turning the head-unit Bluetooth on again ($reason)", display = false)
        val restore = Runnable {
            val result = OemBluetoothControl.request(applicationContext, enable = true) { log(it, display = false) }
            log("Bluetooth: back on=${result.error == null && result.state == OemBluetoothControl.STATE_ON} ${result.error ?: ""}".trim(), display = false)
            if (result.error != null) prefs.edit().putBoolean(BT_OFF_BY_COORLAY, true).apply() // tried again next time
        }
        // onDestroy shuts the worker down right after stopSession: a closing coorlay restores on its own thread.
        if (destroyed) Thread(restore, "coorlay-bt-on").apply { isDaemon = true; start() } else bluetoothEnableTasks.execute(restore)
    }
    private fun sendTouch(view: View, event: MotionEvent) {
        // Every pointer goes along: the session keeps each finger in its slot (a pinch whose first finger
        // lifted moved the second into slot 0 and released slot 1 at the corner, DiPlay #912).
        controller?.sendTouch(CarPlayTouchMapper.contacts(event, view.width, view.height))
    }
    private fun handleCarPlayTouch(view: View, event: MotionEvent) {
        if (!videoActive || !prefs.getBoolean("e01QuickBar", true)) {
            swipe.reset()
            sendTouch(view, event)
            return
        }
        val phase = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> ThreeFingerSwipeDetector.Phase.DOWN
            MotionEvent.ACTION_MOVE -> ThreeFingerSwipeDetector.Phase.MOVE
            MotionEvent.ACTION_POINTER_DOWN -> ThreeFingerSwipeDetector.Phase.POINTER_DOWN
            MotionEvent.ACTION_POINTER_UP -> ThreeFingerSwipeDetector.Phase.POINTER_UP
            MotionEvent.ACTION_UP -> ThreeFingerSwipeDetector.Phase.UP
            MotionEvent.ACTION_CANCEL -> ThreeFingerSwipeDetector.Phase.CANCEL
            else -> return
        }
        var x = 0f; var y = 0f
        for (index in 0 until event.pointerCount) { x += event.getX(index); y += event.getY(index) }
        when (swipe.onTouch(phase, event.pointerCount, event.eventTime, x / event.pointerCount, y / event.pointerCount)) {
            ThreeFingerSwipeDetector.Decision.PASS -> sendTouch(view, event)
            ThreeFingerSwipeDetector.Decision.ARM -> controller?.sendTouch(emptyList())
            ThreeFingerSwipeDetector.Decision.TRIGGER -> {
                quickBar.setNight(quickNight)
                quickBar.setAudioStream(prefs.getInt("e01NavigationStream", android.media.AudioManager.STREAM_MUSIC))
                quickBar.setConnected(controller != null && videoActive)
                quickBar.open()
            }
            else -> Unit
        }
    }

    private fun updateVehicleFeatures() {
        val live = videoActive && controller?.hasLiveAirPlaySession() == true
        applyDayNightMode()
        if (live && prefs.getBoolean("e01WheelKeys", true)) {
            e01MediaButtons.start(e01NowPlaying.playing)
            if (e01HardKeys == null) {
                val run = generation
                lateinit var keys: OemHardKeys
                keys = OemHardKeys(this, { log(it, display = false) },
                    ComponentName("com.neusoft.optimus.wheeljack.popview",
                        "com.neusoft.optimus.wheeljack.popview.filters.AppAidlService")) { key, action ->
                    handler.post {
                        if (!destroyed && e01HardKeys === keys && generation == run && videoActive &&
                            prefs.getBoolean("e01WheelKeys", true) && controller?.hasLiveAirPlaySession() == true) {
                            if (key == 163 || key == 165 || key == E01HardKeyDecoder.CENTER)
                                log("E01 factory key=$key action=$action", display = false)
                            if (key == OemHardKeys.KEY_CALL) onE01CallKey(action)
                            else e01HardKeyHandler.onKey(key, action)
                        }

                    }
                }
                if (keys.start()) e01HardKeys = keys else keys.close()
            }
        } else stopE01WheelKeys()
        if (live && prefs.getBoolean("e01ClusterMedia", true)) {
            if (e01Cluster == null) {
                e01Cluster = E01ClusterMedia(this, e01BtAudio,
                    { prefs.getBoolean("e01BtAudio", true) },
                    { sink?.musicYielded == false }) { log(it, display = false) }
                e01Cluster?.update(e01NowPlaying)
            }
        } else {
            val cluster = e01Cluster
            e01Cluster = null
            cluster?.close()
        }
        if (!prefs.getBoolean("e01BtAudio", true)) e01BtAudio.restore()
        if (!prefs.getBoolean("e01QuickBar", true)) {
            quickBar.dismissNow()
            swipe.reset()
        }
    }

    private fun applyDayNightMode() {
        val next = DayNightMode.night(applicationContext, prefs)
        if (next == quickNight) return
        if (!videoActive || controller?.setNightMode(next) == true) {
            quickNight = next
            if (::quickBar.isInitialized) quickBar.setNight(quickNight)
            log("CarPlay appearance mode=${if (quickNight) "night" else "day"}", display = false)
        }
    }

    private fun stopE01WheelKeys() {
        e01MediaButtons.stop()
        val keys = e01HardKeys
        e01HardKeys = null
        keys?.close()
        e01HardKeyHandler.reset()
        e01CallKey.reset()
        callKeyReturnUntil = 0L
    }

    private fun onE01CallKey(action: Int) {
        val phase = controller?.callPhase().takeIf { oemCallState == 0 }
        val now = SystemClock.uptimeMillis()
        if (action == 1 && phase != null) callKeyReturnUntil = now + CALL_KEY_WATCH_MS
        log("E01 phone key action=$action call=${phase ?: "none"} oemCall=$oemCallState", display = false)
        e01CallKey.onKey(action)
    }

    private fun sendE01CallCommand(command: E01CallKeyHandler.Command) {
        val active = controller ?: return
        val phase = active.callPhase()
        callKeyReturnUntil = SystemClock.uptimeMillis() + CALL_KEY_WATCH_MS
        val sent = when (command) {
            E01CallKeyHandler.Command.ANSWER -> active.answerCall()
            E01CallKeyHandler.Command.END -> active.endCall()
        }
        log("E01 phone key call=$phase command=$command sent=$sent", display = false)
        for (delay in CALL_KEY_RETURN_DELAYS_MS) handler.postDelayed({
            if (!destroyed && controller === active && oemCallState == 0 &&
                SystemClock.uptimeMillis() < callKeyReturnUntil && !resumed) bringToFront()
        }, delay)
    }

    private fun statusLabel(value: CarPlayStatus): String = when (value) {
        CarPlayStatus.WaitingForIphone -> "iPhone not detected. Reconnect the USB cable."
        CarPlayStatus.RequestingIphonePermission -> "USB: tick «Use by default» and allow access"
        CarPlayStatus.Pairing -> "Pairing with the iPhone; tap «Trust» on the phone"
        CarPlayStatus.WaitingForReenumeration -> "Waiting for the iPhone to switch to CarPlay"
        CarPlayStatus.SelectingConfiguration, CarPlayStatus.OpeningDataPaths -> "Preparing the USB connection"
        CarPlayStatus.DiscoveringMfi, CarPlayStatus.MfiReady -> "Preparing CarPlay"
        CarPlayStatus.StartingHotspot -> "Preparing Wi-Fi"
        CarPlayStatus.WaitingForPairedIphone -> "Choose a paired iPhone in settings"
        CarPlayStatus.ConnectingBluetooth -> "Connecting to the iPhone over Bluetooth"
        CarPlayStatus.RunningWireless, CarPlayStatus.RunningControl -> "Waiting for the CarPlay picture"
        CarPlayStatus.WirelessActive -> "CarPlay connected"
        CarPlayStatus.ControlEnded -> "Connection ended"
        CarPlayStatus.BootstrapComplete -> "iAP2 bootstrap complete"
        // «iAP2 link ended» is the iPhone closing the session, not a coorlay crash (tester read it as one).
        is CarPlayStatus.Failed -> if (value.message.contains("iAP2 link ended")) "The iPhone ended CarPlay"
            else "CarPlay error" + ": ${value.message}"
        else -> "Connecting CarPlay…"
    }
    override fun surfaceCreated(holder: SurfaceHolder) { sink?.setSurface(holder.surface) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { sink?.setSurface(holder.surface) }
    override fun surfaceDestroyed(holder: SurfaceHolder) { sink?.setSurface(null) }
    override fun onBackPressed() {
        if (progress.showing) {
            // The card's first button is Cancel while connecting, then Close after failure or loss.
            progress.back()
        } else if (menuOverCarPlay && videoActive) {
            showCarPlayView()
        } else if (videoActive) {
            toggleSessionBar()
        } else if (controller != null || pendingVpn) {
            stopSession(releaseHotspot = true); log("Disconnected")
        } else super.onBackPressed()
    }
    private fun showHome() {
        videoActive = false
        stopE01WheelKeys()
        val e01Media = e01Cluster; e01Cluster = null; e01Media?.close()
        e01NowPlaying = com.coorlay.media.CarPlayNowPlaying()
        if (::quickBar.isInitialized) quickBar.dismissNow()
        swipe.reset()
        menuOverCarPlay = false
        handler.removeCallbacks(hideSessionBar)
        home.visibility = View.VISIBLE; sessionBar.visibility = View.GONE
        home.carPlayRunning(null)
        quickBar.setConnected(false)
    }
    /** CarPlay full screen; Back opens the two buttons. */
    private fun showCarPlayView() {
        menuOverCarPlay = false
        home.visibility = View.GONE; sessionBar.visibility = View.GONE
        quickBar.setConnected(true)
    }
    /** Show the coorlay home screen while CarPlay keeps running underneath. */
    private fun showAppMenu() {
        menuOverCarPlay = true
        handler.removeCallbacks(hideSessionBar)
        sessionBar.visibility = View.GONE
        home.visibility = View.VISIBLE
        home.carPlayRunning(sessionWireless)
        quickBar.setConnected(true)
        log("CarPlay keeps running under the coorlay menu", display = false)
    }
    /**
     * Automatic connection: a USB iPhone is handled by its attach intent; otherwise a wireless attempt through the
     * hotspot every [AUTO_ATTEMPT_MS] while no CarPlay picture is shown. USB sessions are never interrupted.
     */
    private fun autoStep() {
        if (autoGocSuppressed || !autoConnect || destroyed || videoActive || pendingVpn || usbFlow || wirelessFlow ||
            wirelessConnecting || usbRecoveryTask != null || appleUsbPresent() ||
            !prefs.getBoolean(AUTO_WIRELESS, true)) return
        val now = SystemClock.uptimeMillis()
        if (autoAttemptAt != 0L && now - autoAttemptAt < AUTO_ATTEMPT_MS) return
        autoAttemptAt = now
        autoAttempts++
        log("AUTO wireless attempt $autoAttempts", display = false)
        if (controller != null) stopSession()
        connect(true, manual = false)
    }
    private fun armWirelessReconnect() {
        if (autoConnect || !BuildConfig.AUTOMATIC_CONNECTION_ENABLED) return
        autoConnect = true
        handler.postDelayed(autoTick, AUTO_FIRST_DELAY_MS)
    }

    private fun appleUsbPresent(): Boolean = try {
        (getSystemService(Context.USB_SERVICE) as UsbManager).deviceList.values.any { it.vendorId == 0x05ac }
    } catch (_: Exception) { false }
    private fun stopAuto(reason: String) {
        if (!autoConnect) return
        autoConnect = false
        handler.removeCallbacks(autoTick)
        handler.removeCallbacks(dayNightTick)
        log("AUTO connect stopped: $reason", display = false)
    }
    /** Autostart with the head unit: stay behind the OEM screens until CarPlay shows a picture. */
    private fun moveToBackgroundForAutostart() {
        handler.postDelayed({
            if (!destroyed && !videoActive) {
                val moved = moveTaskToBack(true)
                log("AUTO started with the head unit; coorlay waits in the background moved=$moved", display = false)
            }
        }, AUTOSTART_BACKGROUND_DELAY_MS)
    }
    private fun toggleSessionBar() {
        handler.removeCallbacks(hideSessionBar)
        val show = sessionBar.visibility != View.VISIBLE
        sessionBar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) handler.postDelayed(hideSessionBar, SESSION_BAR_HIDE_MS)
    }
    /** The iPhone went silent on Wi-Fi with the picture shown: end the frozen session; automatic attempts go on. */
    private fun wirelessSilent(stats: WlanStats) {
        if (destroyed || wlanStats !== stats || !sessionWireless || !videoActive) return
        wirelessGone("WLAN: nothing received for ${stats.silentSamples * WLAN_STATS_MS / 1000} s")
    }
    private fun wirelessGone(reason: String) {
        log("$reason; ending the wireless session", display = false)
        stopSession(releaseHotspot = true)
        log("The iPhone stopped answering over Wi-Fi; CarPlay disconnected")
        connectionLost(wireless = true)
    }
    /** [releaseHotspot]: the driver or the iPhone ended the wireless session (not a restart or retry). */
    private fun stopSession(releaseHotspot: Boolean = false) {
        wirelessConnecting = false
        waitingForFactoryIphone = false
        wirelessWaitToken++
        closeFactoryBluetoothObserver()
        if (!(sessionWireless && E01GocLifecycle.persistent(applicationContext))) {
            E01GocLifecycle.requestRestore(applicationContext)
        }
        restoreBluetooth("session stopped")
        if (releaseHotspot && sessionWireless) releaseHotspot()
        wiredRequested = false
        modeReturn.cancel()
        cancelUsbRecovery()
        usbRecovery.reset()
        cancelPreflight()
        generation++
        sessionCanvas = null
        if (!destroyed) updateVideoBounds()
        handler.removeCallbacks(clusterTick)
        handler.removeCallbacks(wlanTick); wlanStats = null
        val navigation = clusterNavigation; clusterNavigation = null
        val media = clusterMedia; clusterMedia = null
        tasks.execute {
            val old = controller; controller = null; old?.close(); old?.awaitClosed(5000)
            sink?.close(); sink = null
            navigation?.close()
            media?.close()
        }
        showHome()
    }
    /** The coorlay SoftAP goes off between wireless sessions; see [LegacySoftAp.stop]. */
    private fun releaseHotspot() {
        if (!hotspotMode(prefs) || hotspotStopping) return
        val settings = HotspotSettings(
            AirPlayPersistence.loadManualHotspotSsid(applicationContext),
            AirPlayPersistence.loadManualHotspotPassphrase(applicationContext),
        )
        val usable = runCatching { settings.validate(); true }.getOrDefault(false)
        if (!usable) return
        hotspotStopping = true
        try {
            hotspotTasks.execute {
                try { LegacySoftAp.stop(applicationContext, settings) { log(it, display = false) } }
                catch (error: Exception) { log("HOTSPOT stop failed ${error.javaClass.simpleName}: ${error.message}", display = false) }
                finally { handler.post { hotspotStopping = false } }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { hotspotStopping = false }
    }
    private fun cancelUsbRecovery() {
        usbRecoveryTask?.let(handler::removeCallbacks)
        usbRecoveryTask = null
    }
    /** True when a quiet reconnect was scheduled (the driver is not asked then). */
    private fun recoverUsb(message: String, run: Int): Boolean {
        if (!BuildConfig.AUTOMATIC_CONNECTION_ENABLED || !appleUsbPresent()) return false
        if (destroyed || !wiredRequested || generation != run) return false
        val delay = usbRecovery.request(message) ?: return false
        log("USB: transient failure; reconnecting in ${delay / 1000} s", display = false)
        val task = Runnable {
            usbRecoveryTask = null
            if (!destroyed && wiredRequested && generation == run) {
                log("USB: restoring the connection automatically")
                startSession(false, recoveringUsb = true)
            }
        }
        usbRecoveryTask = task
        handler.postDelayed(task, delay)
        return true
    }
    override fun onDestroy() {
        destroyed = true
        E01GocLifecycle.requestRestore(applicationContext)
        handler.removeCallbacks(autoTick)
        stopSession(); diagnosticBluetoothProbe.cancel()
        Thread({
            OemBluetoothTakeover.restore(applicationContext) { line ->
                log(line, display = false)
            }
        }, "coorlay-bt-takeover-restore").apply { isDaemon = true }.start()
        hardKeys?.close(); hardKeys = null
        try { unregisterReceiver(bluetoothEvents) } catch (_: Exception) { }
        closeFactoryBluetoothObserver()
        screens.close()
        journal.close()
        tasks.shutdown(); bluetoothTasks.shutdownNow(); bluetoothEnableTasks.shutdownNow(); hotspotTasks.shutdown(); super.onDestroy()
    }
    private fun recordUsbDiagnostics() {
        if (!detailedLogs) return
        journal.execute { ConnectionDiagnostics.usb(applicationContext).forEach { log(it, display = false) } }
    }

    private fun refreshHomeConnectionStatus() {
        if (!::home.isInitialized) return
        val snapshot = bluetoothSnapshot
        val connectedPhone = snapshot?.phones?.firstOrNull {
            looksLikeIphone(it) && it.address in snapshot.connected
        } ?: sessionPhone?.let { address ->
            snapshot?.phones?.firstOrNull { it.address.equals(address, ignoreCase = true) }
        }?.takeIf { videoActive && sessionWireless }
        val bluetooth = when {
            snapshot?.error != null || snapshot?.state == null ->
                CoorlayHomeView.BluetoothStatus.UNAVAILABLE
            snapshot.state == BluetoothAdapter.STATE_OFF ||
                snapshot.state == BluetoothAdapter.STATE_TURNING_OFF ->
                CoorlayHomeView.BluetoothStatus.OFF
            connectedPhone != null ->
                CoorlayHomeView.BluetoothStatus.CONNECTED
            E01GocLifecycle.preparing() ||
                (wirelessConnecting && !E01GocLifecycle.ready()) ->
                CoorlayHomeView.BluetoothStatus.PREPARING
            E01GocLifecycle.ready() ->
                CoorlayHomeView.BluetoothStatus.READY
            snapshot.state == BluetoothAdapter.STATE_ON && factoryBluetoothRestored ->
                CoorlayHomeView.BluetoothStatus.FACTORY_RESTORED
            snapshot.state == BluetoothAdapter.STATE_ON ->
                CoorlayHomeView.BluetoothStatus.STANDBY
            else ->
                CoorlayHomeView.BluetoothStatus.PREPARING
        }
        val hotspotEnabled = LegacySoftAp.isEnabled(applicationContext) == true
        val savedHotspot = HotspotSettings(
            AirPlayPersistence.loadManualHotspotSsid(applicationContext),
            AirPlayPersistence.loadManualHotspotPassphrase(applicationContext),
        )
        val hotspot = when {
            hotspotEnabled -> CoorlayHomeView.HotspotStatus.ACTIVE
            hotspotStarting -> CoorlayHomeView.HotspotStatus.STARTING
            savedHotspot.isValid() -> CoorlayHomeView.HotspotStatus.STANDBY
            else -> CoorlayHomeView.HotspotStatus.OFF
        }
        home.updateConnectionStatus(bluetooth, connectedPhone?.label, hotspot)
    }

    /**
     * [display] marks a line written for the driver. The status line that showed them was removed (agreed 2026-10-13);
     * the driver now sees the progress card, and every line goes to the journal.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun log(message: String, display: Boolean = true) {
        if (!com.coorlay.orchestration.TransportLogPolicy.keep(message, detailedLogs)) return
        val safe = DiagnosticLogExporter.sanitize(message)
        journal.add(safe)
        if (BuildConfig.DEBUG) Log.i("CarPlay", safe)
    }
}

/** Preference of the «Detailed journal» switch (named when it covered USB only; kept for existing settings). */
internal const val DETAILED_LOGS = "usbDetailedLogs"
/** The paired phone that last completed a wireless CarPlay session. */
internal const val LAST_PHONE = "lastWirelessPhone"

internal fun hasConnectedCompatibleIphone(snapshot: BluetoothSnapshot): Boolean =
    snapshot.state == BluetoothAdapter.STATE_ON &&
        snapshot.error == null &&
        snapshot.phones.any {
            (
                it.label.contains("iphone", ignoreCase = true) ||
                    it.address in snapshot.hfpConnected
                ) && it.address in snapshot.connected
        }

private fun usableWirelessBluetoothAddress(address: String?): Boolean =
    address != null && android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address.uppercase(java.util.Locale.ROOT)) &&
        address != "00:00:00:00:00:00" && address != "02:00:00:00:00:00"
/** How long the phone choice waits before the phone that connected last is used. */
private const val PHONE_CHOICE_SECONDS = 10
/** The controller's line once a phone's iAP2 RFCOMM link is up (raw address, before the journal sanitizes it). */
private const val RFCOMM_CONNECTED = "wireless RFCOMM connected address="

/** Neusoft broadcast sent whenever radio, USB, Bluetooth or another head-unit source becomes active. */
private const val OEM_SOURCE_CHANGED = "com.neusoft.source_medium_changed"
/** Neusoft broadcast of the head unit's own phone (HFP) call state: 1 in a call, 0 idle. */
private const val OEM_CALL_STATE = "com.neusoft.geely.callstatechanged"

/** A start stopped for a reason the driver can read as is (no exception class in the status line). */
private class StartRefused(message: String) : Exception(message)

private const val VPN_CONSENT_REQUEST = 1
/** [BluetoothSnapshot.backend] of the Neusoft ANW stack; settings open the OEM pairing screen for it. */
private const val ANW_BACKEND = "ANW (OEM)"
/** bluetoothIDs value when the OEM adapter address is unknown; the iPhone then treats OEM Bluetooth as separate. */
private const val NO_BLUETOOTH_ADDRESS = "00:00:00:00:00:00"
/** After MODE wraps to CarPlay: let the OEM player take focus first, then take it back so it stops. */
private const val MODE_RETURN_DELAY_MS = 1200L
private const val WLAN_STATS_MS = 5000L
/** Quiet retries of the driver's wireless connection before the problem is shown, and the pause between them. */
private const val WIRELESS_RETRIES = 2
private const val WIRELESS_RETRY_DELAY_MS = 3000L
/** A USB connection still waiting for an Apple device this long tells the driver to check the cable. */
private const val USB_NOT_FOUND_MS = 15_000L
/** Two silent [WLAN_STATS_MS] samples (10 s) end a wireless session whose picture is shown. */
private const val WIRELESS_SILENT_SAMPLES = 2
/** Automatic connection: first wireless check after start (OEM Bluetooth needs time after boot), check period, retry spacing. */
private const val AUTO_FIRST_DELAY_MS = 1_000L
private const val AUTO_TICK_MS = 30_000L
private const val AUTO_ATTEMPT_MS = 60_000L
private const val IPHONE_WAIT_POLL_MILLIS = 1_000L
private const val HOME_STATUS_REFRESH_MILLIS = 5_000L
private const val AUTOSTART_BACKGROUND_DELAY_MS = 500L
/** The two buttons over CarPlay hide themselves after this long. */
private const val SESSION_BAR_HIDE_MS = 6000L
/** After the wireless CarPlay picture is up, the head-unit Bluetooth is turned off this much later. */
/** Set while coorlay holds the head-unit Bluetooth off for a wireless session; cleared when it is back on. */
internal const val BT_OFF_BY_COORLAY = "bluetoothOffByCoorlay"
/** A source change or focus loss this soon after a MODE press is the driver's own choice. */
private const val MODE_CHOICE_WINDOW_MS = 10_000L
/** After the wheel's phone key in a CarPlay call: when to check that the stock phone screen did not stay on top. */
private val CALL_KEY_RETURN_DELAYS_MS = longArrayOf(700L, 2000L)
/** How long after the call key a pause of coorlay counts as the stock phone screen, and when coorlay then returns. */
private const val CALL_KEY_WATCH_MS = 2500L
private const val CALL_KEY_PAUSE_RETURN_MS = 100L
/** After returning to CarPlay: no music stream by then means the iPhone stayed paused. */
private const val RESUME_CHECK_DELAY_MS = 2500L
/** Whether the OEM player actually yielded only shows a moment after the return. */
private const val AUDIO_STATE_DELAY_MS = 2000L

