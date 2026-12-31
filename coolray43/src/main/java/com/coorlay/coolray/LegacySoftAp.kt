package com.coorlay.coolray

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import com.coorlay.UiText.tr
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

class HotspotSettings(val ssid: String, val credential: String) {
    fun validate() {
        require(ssid.isNotBlank() && ssid.none { it.isISOControl() } && ssid.toByteArray(Charsets.UTF_8).size <= 32) { tr("SSID должен содержать от 1 до 32 байт UTF-8 без управляющих символов", "The SSID must be 1 to 32 UTF-8 bytes without control characters") }
        require(credential.length in 8..63 && credential.all { it.code in 33..126 }) {
            tr("Пароль WPA2: 8–63 латинских символа/цифры, без пробелов", "WPA2 password: 8–63 Latin letters/digits, no spaces")
        }
    }
    override fun toString() = "SSID=$ssid; credential characters=${credential.length}"
}
/**
 * The head-unit network for wireless CarPlay. The driver never has to type it: the iPhone gets the name and
 * password over Bluetooth (iAP2), so coorlay makes them up once and keeps them.
 */
internal object HeadUnitNetwork {
    /** No 0/O, 1/l/I: the values are shown in the advanced settings and may be read aloud. */
    private const val ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKMNPQRSTUVWXYZ23456789"
    private const val SSID_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    fun generate(random: java.util.Random = java.security.SecureRandom()): HotspotSettings = HotspotSettings(
        "CarPlay-" + (1..4).map { SSID_ALPHABET[random.nextInt(SSID_ALPHABET.length)] }.joinToString(""),
        (1..12).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString(""))

    fun saved(prefs: android.content.SharedPreferences) =
        HotspotSettings(prefs.getString("ssid", "").orEmpty(), prefs.getString("password", "").orEmpty())

    /** The saved network when it is usable, otherwise a new one, saved; [created] tells which. */
    fun ensure(prefs: android.content.SharedPreferences, created: (HotspotSettings) -> Unit = {}): HotspotSettings {
        val current = saved(prefs)
        if (try { current.validate(); true } catch (_: Exception) { false }) return current
        return generate().also {
            prefs.edit().putString("ssid", it.ssid).putString("password", it.credential).apply()
            created(it)
        }
    }
}

data class HotspotResult(val ready: Boolean, val error: String? = null) {
    fun describe() = "HOTSPOT ready=$ready" + (error?.let { "; $it" } ?: "")
}

/** Factory Android 4.3 SoftAP API. Runs on a bounded worker, independently of Bluetooth. */
object LegacySoftAp {
    private const val WPA2_PSK = 4 // API-18 SoftAP KeyMgmt; also observed in the GEELY configuration.
    private const val SOFTAP_DISABLED = 11
    private const val SOFTAP_ENABLING = 12
    private const val SOFTAP_ENABLED = 13
    private const val SOFTAP_FAILED = 14
    private const val START_TIMEOUT_MILLIS = 30_000L
    private const val OWNERSHIP_PREFS = "legacy-softap-ownership"
    private const val KEY_ENABLED_BY_APP = "enabled-by-app"
    private const val KEY_RESTORE_WIFI = "restore-wifi"
    private const val KEY_EXPECTED_SSID = "expected-ssid"
    @Suppress("DEPRECATION")
    fun configuration(settings: HotspotSettings): WifiConfiguration {
        settings.validate()
        return WifiConfiguration().apply {
            SSID = settings.ssid
            preSharedKey = settings.credential // SoftAP expects raw values, unlike client-network config.
            hiddenSSID = false
            allowedKeyManagement.clear(); allowedKeyManagement.set(WPA2_PSK)
            allowedAuthAlgorithms.clear(); allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN)
            allowedProtocols.clear(); allowedProtocols.set(WifiConfiguration.Protocol.RSN)
            allowedPairwiseCiphers.clear(); allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP)
            allowedGroupCiphers.clear(); allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP)
            OemSoftApConfiguration.applyStationLimit(this)
        }
    }

    @Suppress("DEPRECATION")
    fun verify(actual: WifiConfiguration?, settings: HotspotSettings): String {
        check(actual != null) { tr("Android не вернул сохранённую конфигурацию точки", "Android did not return the saved hotspot configuration") }
        check(actual.SSID?.let(ConnectionDiagnostics::unquote) == settings.ssid) { tr("Android сохранил другой SSID", "Android saved a different SSID") }
        check(actual.allowedKeyManagement.get(WPA2_PSK) && actual.allowedKeyManagement.cardinality() == 1) { tr("Android сохранил другую защиту точки", "Android saved different hotspot security") }
        val match = ConnectionDiagnostics.credentialCheck(actual.preSharedKey, settings.credential)
        check(match != "MISMATCH") { tr("Android сохранил другой пароль точки", "Android saved a different hotspot password") }
        OemSoftApConfiguration.verifyStationLimit(actual)
        return match
    }

    fun configuredFactorySettings(context: Context): HotspotSettings? {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val configuration = runCatching {
            wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi) as? WifiConfiguration
        }.getOrNull()
        val ssid = configuration?.SSID
        val password = configuration?.preSharedKey
        if (configuration == null || !configuration.allowedKeyManagement.get(WPA2_PSK) ||
            ssid.isNullOrBlank() || password.isNullOrBlank() || password.all { it == '*' }) return null
        return runCatching {
            HotspotSettings(ConnectionDiagnostics.unquote(ssid), password).also { it.validate() }
        }.getOrNull()
    }

    /** Reuse the hotspot configured by the driver without changing its network or power state. */
    fun factorySettings(context: Context): HotspotSettings {
        check(isEnabled(context) == true) {
            tr("Включите штатную точку доступа в настройках магнитолы.",
                "Turn on the factory hotspot in the head-unit settings.")
        }
        return checkNotNull(configuredFactorySettings(context)) {
            tr("Прошивка не предоставила настройки WPA2 штатной точки доступа.",
                "The firmware did not expose the factory hotspot's WPA2 settings.")
        }
    }

    /** True when the SoftAP reports WIFI_AP_STATE_ENABLED; null when the state cannot be read. */
    fun isEnabled(context: Context): Boolean? = try {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.javaClass.getMethod("getWifiApState").invoke(wifi) as Int == 13
    } catch (_: Exception) { null }

    /**
     * Whether the SoftAP runs with exactly [settings]. A running one with another name (an earlier test network
     * called "iPhone", 2026-10-09) would send the iPhone to a network that is not there. Null when unreadable.
     */
    @Suppress("DEPRECATION")
    fun runsWith(context: Context, settings: HotspotSettings): Boolean? = try {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (wifi.javaClass.getMethod("getWifiApState").invoke(wifi) as Int != 13) false
        else (wifi.javaClass.getMethod("getWifiApConfiguration").invoke(wifi) as? WifiConfiguration)?.let { actual ->
            actual.SSID?.let(ConnectionDiagnostics::unquote) == settings.ssid &&
                ConnectionDiagnostics.credentialCheck(actual.preSharedKey, settings.credential) != "MISMATCH"
        }
    } catch (_: Exception) { null }

    /**
     * Switches the coorlay SoftAP off after a wireless session (only when it runs with [settings]). While it stays on,
     * an iPhone that turns its Wi-Fi back on rejoins it as an ordinary network, not as CarPlay, and sends its internet
     * there (tester 2026-10-11 23:37/23:40: joined 15 s before the CarPlay start, Spotify offline). The Wi-Fi client
     * comes back when coorlay had turned it off.
     */
    @Suppress("DEPRECATION")
    fun stop(context: Context, settings: HotspotSettings, report: (String) -> Unit) {
        val app = context.applicationContext
        val ownership = app.getSharedPreferences(OWNERSHIP_PREFS, Context.MODE_PRIVATE)
        if (!ownership.getBoolean(KEY_ENABLED_BY_APP, false)) {
            report("HOTSPOT stop skipped: factory hotspot was already enabled by the user")
            return
        }
        val expectedSsid = ownership.getString(KEY_EXPECTED_SSID, null)
        if (expectedSsid != null && expectedSsid != settings.ssid) {
            report("HOTSPOT stop skipped: user changed the factory hotspot after app startup")
            ownership.edit().clear().apply()
            return
        }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (runsWith(context, settings) != true) {
            if (isEnabled(app) == false) {
                if (ownership.getBoolean(KEY_RESTORE_WIFI, false)) {
                    report("HOTSPOT Wi-Fi client restored=${wifi.setWifiEnabled(true)}")
                }
                ownership.edit().clear().apply()
                report("HOTSPOT app-owned start did not remain active; prior Wi-Fi state restored")
            } else {
                report("HOTSPOT stop skipped: another hotspot configuration is now running")
            }
            return
        }
        val setEnabled = wifi.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java, Boolean::class.javaPrimitiveType)
        val accepted = setEnabled.invoke(wifi, null, false) != false
        val deadline = System.currentTimeMillis() + 5000
        while (isEnabled(context) != false && System.currentTimeMillis() < deadline) Thread.sleep(200)
        report("HOTSPOT stopped after the wireless session accepted=$accepted enabled=${isEnabled(context)}")
        if (ownership.getBoolean(KEY_RESTORE_WIFI, false)) {
            report("HOTSPOT Wi-Fi client restored=${wifi.setWifiEnabled(true)}")
        }
        ownership.edit().clear().apply()
    }

    fun recoverOrphaned(context: Context, report: (String) -> Unit) {
        val app = context.applicationContext
        val ownership = app.getSharedPreferences(OWNERSHIP_PREFS, Context.MODE_PRIVATE)
        if (!ownership.getBoolean(KEY_ENABLED_BY_APP, false)) return
        val expectedSsid = ownership.getString(KEY_EXPECTED_SSID, null)
        val actual = configuredFactorySettings(app)
        if (expectedSsid == null || actual == null || actual.ssid != expectedSsid) {
            ownership.edit().clear().apply()
            report("HOTSPOT orphan recovery skipped because the factory configuration changed")
            return
        }
        stop(app, actual, report)
    }

    @Suppress("DEPRECATION")
    fun start(context: Context, settings: HotspotSettings, cancelled: () -> Boolean, report: (String) -> Unit): HotspotResult {
        val config = configuration(settings)
        val app = context.applicationContext
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val setEnabled = wifi.javaClass.getMethod("setWifiApEnabled", WifiConfiguration::class.java, Boolean::class.javaPrimitiveType)
        val getState = wifi.javaClass.getMethod("getWifiApState")
        val setConfig = wifi.javaClass.getMethod("setWifiApConfiguration", WifiConfiguration::class.java)
        val getConfig = wifi.javaClass.getMethod("getWifiApConfiguration")
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MILLIS
        fun active() {
            if (cancelled()) throw InterruptedIOException(tr("Создание точки отменено", "Hotspot creation was cancelled"))
            if (System.currentTimeMillis() >= deadline) {
                throw IOException(tr("Точка доступа не стала готова вовремя", "The hotspot did not become operational in time"))
            }
        }
        fun state() = getState.invoke(wifi) as Int
        fun awaitState(target: Int) {
            var previous: Int? = null
            while (true) {
                active()
                val current = state()
                if (current != previous) { report("HOTSPOT state=$current target=$target"); previous = current }
                if (current == target) return
                if (current == SOFTAP_FAILED && target == SOFTAP_ENABLED) {
                    throw IOException(tr("Драйвер сообщил WIFI_AP_STATE_FAILED", "The driver reported WIFI_AP_STATE_FAILED"))
                }
                Thread.sleep(200)
            }
        }
        fun awaitOperational() {
            while (true) {
                active()
                val ready = runCatching {
                    Collections.list(NetworkInterface.getNetworkInterfaces()).any { iface ->
                        iface.isUp && !iface.isLoopback &&
                            (iface.name == "ap0" || iface.name.startsWith("ap") || iface.name.startsWith("wlan")) &&
                            Collections.list(iface.inetAddresses).any { it is Inet4Address }
                    }
                }.getOrDefault(false)
                if (ready) return
                Thread.sleep(200)
            }
        }
        active()
        val initialState = state()
        if (initialState == SOFTAP_ENABLED || initialState == SOFTAP_ENABLING) {
            if (initialState == SOFTAP_ENABLING) awaitState(SOFTAP_ENABLED)
            awaitOperational()
            report("HOTSPOT already operational; preserving the user-owned factory hotspot")
            return HotspotResult(true)
        }
        report("HOTSPOT starting factory network $settings security=WPA2-PSK/CCMP")
        report("HOTSPOT Neusoft maxNumSta=" + (OemSoftApConfiguration.stationLimit(config) ?: "field unavailable on this Android"))
        if (initialState != SOFTAP_DISABLED) {
            active()
            check(setEnabled.invoke(wifi, null, false) != false) { tr("Android отклонил остановку прежней точки", "Android refused to stop the previous hotspot") }
            awaitState(SOFTAP_DISABLED)
        }
        val restoreWifi = wifi.isWifiEnabled
        val ownership = app.getSharedPreferences(OWNERSHIP_PREFS, Context.MODE_PRIVATE)
        ownership.edit()
            .putBoolean(KEY_ENABLED_BY_APP, true)
            .putBoolean(KEY_RESTORE_WIFI, restoreWifi)
            .putString(KEY_EXPECTED_SSID, settings.ssid)
            .apply()
        active()
        if (wifi.isWifiEnabled) {
            report("HOTSPOT disabling Wi-Fi client before SoftAP")
            check(wifi.setWifiEnabled(false)) { tr("Android отклонил выключение Wi-Fi клиента", "Android refused to turn off Wi-Fi client mode") }
            while (wifi.wifiState != WifiManager.WIFI_STATE_DISABLED) { active(); Thread.sleep(200) }
        }
        active()
        val configured = getConfig.invoke(wifi) as? WifiConfiguration
        val configuredMatches = runCatching { verify(configured, settings); true }.getOrDefault(false)
        if (!configuredMatches) {
            check(setConfig.invoke(wifi, config) != false) {
                tr("Android отклонил конфигурацию точки", "Android rejected the hotspot configuration")
            }
        }
        active()
        check(setEnabled.invoke(wifi, config, true) != false) { tr("Android отклонил запуск точки", "Android refused to start the hotspot") }
        awaitState(SOFTAP_ENABLED)
        awaitOperational()
        active()
        val actual = getConfig.invoke(wifi) as? WifiConfiguration
        val match = verify(actual, settings)
        report("HOTSPOT readback Neusoft maxNumSta=" + (actual?.let(OemSoftApConfiguration::stationLimit) ?: "field unavailable on this Android"))
        report("HOTSPOT readback SSID=MATCH credential=$match security=WPA2-PSK state=ENABLED")
        return HotspotResult(true, if (match == "unavailable") tr("Android скрывает пароль; подтвердите подключением iPhone", "Android hides the password; confirm by connecting the iPhone") else null)
    }
}
