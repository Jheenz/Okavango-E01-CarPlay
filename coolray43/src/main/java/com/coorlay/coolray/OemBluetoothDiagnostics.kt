package com.coorlay.coolray

import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import dalvik.system.DexFile
import java.io.File

/** Reads the actual vendor implementation; no guessed binder commands or hardware writes. */
object OemBluetoothDiagnostics {
    const val NFORETEK_PACKAGE = "com.nforetek.bt"
    const val NFORETEK_BACKEND = "Nforetek"
    const val PUBLIC_GOCSDK_PACKAGE = "com.goodocom.gocsdk"
    const val PUBLIC_GOCSDK_SERVICE = "com.goodocom.gocsdk.service.GocsdkService"
    const val PUBLIC_GOCSDK_SERVICE_DESCRIPTOR = "com.goodocom.gocsdk.IGocsdkService"
    const val PUBLIC_GOCSDK_CALLBACK_DESCRIPTOR = "com.goodocom.gocsdk.IGocsdkCallback"

    fun hasNforetek(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(NFORETEK_PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    const val PACKAGE = "com.neusoft.geely.btphone"
    const val UI_PACKAGE = "bt.ecarxtestn.com.btphoneapp" // KC2_btphoneApp manifest in the factory OTA.

    data class GocRuntimeObservation(
        val gocProcess: String,
        val gocServiceProperty: String,
        val gocSha256: String?,
        val serialNode: String,
        val serialReadable: Boolean,
        val serialWritable: Boolean,
        val gocSerialSocket: Boolean,
        val gocSppSocket: Boolean,
        val gocHciSocket: Boolean,
        val nforetekService: Boolean,
        val gocsdkBinderNames: List<String>,
        val publicGocsdkPackage: Boolean,
        val publicGocsdkService: Boolean,
        val factoryRadioCloseOpenCommands: Boolean,
        val neusoftBtManagerService: Boolean,
        val neusoftSettings: Boolean,
        val nforetekBluetoothService: Boolean,
        val gocSerialFds: List<String>,
        val androidBluetoothProcesses: String,
    )

    fun gocRuntime(context: Context): GocRuntimeObservation {
        val gocProcesses = mutableListOf<String>()
        try {
            File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                try {
                    val comm = File(dir, "comm").readText().trim()
                    if (comm.contains("gocsdk", true)) {
                        val exe = try { java.io.File(dir, "exe").canonicalPath } catch (_: Throwable) {
                            try { File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ').trim() }
                            catch (_: Throwable) { "" }
                        }
                        gocProcesses += "pid=$pid comm=$comm exe=$exe"
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}

        val gocProperty = try {
            val cls = Class.forName("android.os.SystemProperties")
            cls.getMethod("get", String::class.java).invoke(null, "init.svc.gocsdk")?.toString().orEmpty()
        } catch (_: Throwable) { "unavailable" }

        val serial = File("/dev/goc_serial")
        val unix = try { File("/proc/net/unix").readText() } catch (_: Throwable) { "" }

        val binderNames = mutableListOf<String>()
        try {
            val manager = Class.forName("android.os.ServiceManager")
            val getService = manager.getMethod("getService", String::class.java)
            for (name in listOf(
                "GocsdkService",
                "GocsdkCommandService",
                "com.goodocom.gocsdkserver.GocsdkService",
                "com.nforetek.bt",
            )) {
                val binder = getService.invoke(null, name)
                if (binder != null) binderNames += "$name=accessible"
            }
        } catch (_: Throwable) {}

        val nforetek = try {
            val info = context.packageManager.getPackageInfo(NFORETEK_PACKAGE, PackageManager.GET_SERVICES)
            info.applicationInfo?.enabled == true &&
                info.services.orEmpty().any { it.name == "com.nforetek.bt.service.NfServiceSpp" }
        } catch (_: Throwable) { false }

        val publicGocsdkPackage = try {
            val info = context.packageManager.getPackageInfo(PUBLIC_GOCSDK_PACKAGE, PackageManager.GET_SERVICES)
            info.applicationInfo?.enabled == true
        } catch (_: Throwable) { false }
        val publicGocsdkService = try {
            val info = context.packageManager.getServiceInfo(
                ComponentName(PUBLIC_GOCSDK_PACKAGE, PUBLIC_GOCSDK_SERVICE),
                0,
            )
            info.enabled && info.applicationInfo.enabled
        } catch (_: Throwable) { false }

        val neusoftManager = try {
            val app = context.applicationContext ?: context
            val snapshot = OkavangoFactoryBluetooth.read(app, 1500)
            snapshot
        } catch (_: Throwable) {
            null
        }
        val neusoftSettings = neusoftManager != null
        val neusoftBtManagerService = try {
            val packageName = OemBluetoothControl.resolve(context)
            packageName == OkavangoFactoryBluetooth.PACKAGE
        } catch (_: Throwable) { false }
        val nforetekBluetooth = try {
            val info = context.packageManager.getServiceInfo(
                ComponentName(NFORETEK_PACKAGE, "com.nforetek.bt.service.NfServiceBluetooth"),
                0,
            )
            info.enabled && info.applicationInfo.enabled
        } catch (_: Throwable) { false }

        val gocSerialFds = mutableListOf<String>()
        val androidBtProcesses = mutableListOf<String>()
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            try {
                val comm = File(dir, "comm").readText().trim()
                if (comm.contains("gocsdk", true)) {
                    val fdDir = File(dir, "fd")
                    fdDir.listFiles()?.forEach { fd ->
                        val target = try { fd.canonicalPath } catch (_: Throwable) {
                            try { java.io.FileInputStream(fd).fd.toString() } catch (_: Throwable) { "" }
                        }
                        if (target.contains("goc_serial", true) ||
                            target.contains("/dev/pts/", true) ||
                            target.contains("goc_", true)
                        ) {
                            gocSerialFds += "pid=$pid fd=${fd.name} target=$target"
                        }
                    }
                }
                if (comm.contains("bluetooth", true) ||
                    comm.contains("com.android.bluetooth", true)
                ) {
                    androidBtProcesses += "pid=$pid comm=$comm"
                }
            } catch (_: Throwable) {}
        }

        val serialNode = try {
            serial.canonicalPath
        } catch (_: Throwable) {
            serial.absolutePath
        }

        return GocRuntimeObservation(
            gocProcess = gocProcesses.ifEmpty { listOf("no gocsdk process matched") }.joinToString("; "),
            gocServiceProperty = gocProperty.ifBlank { "empty" },
            gocSha256 = sha256(File("/system/bin/gocsdk")),
            serialNode = serialNode,
            serialReadable = serial.canRead(),
            serialWritable = serial.canWrite(),
            gocSerialSocket = unix.lines().any { it.endsWith("goc_serial") },
            gocSppSocket = unix.lines().any { it.endsWith("goc_spp") },
            gocHciSocket = unix.lines().any { it.endsWith("goc_hci") },
            nforetekService = nforetek,
            gocsdkBinderNames = binderNames,
            publicGocsdkPackage = publicGocsdkPackage,
            publicGocsdkService = publicGocsdkService,
            factoryRadioCloseOpenCommands = true,
            neusoftBtManagerService = neusoftBtManagerService,
            neusoftSettings = neusoftSettings,
            nforetekBluetoothService = nforetekBluetooth,
            gocSerialFds = gocSerialFds,
            androidBluetoothProcesses = if (androidBtProcesses.isEmpty()) "none matched" else androidBtProcesses.joinToString("; "),
        )
    }

    fun gocRuntimeReport(context: Context): String {
        val o = gocRuntime(context)
        return listOf(
            "GOC native activation: disabled",
            "GOC process: ${o.gocProcess}",
            "GOC init service: ${o.gocServiceProperty}",
            "GOC stock SHA-256: ${o.gocSha256 ?: "unavailable"}",
            "GOC serial node: ${o.serialNode}",
            "GOC serial readable=${o.serialReadable} writable=${o.serialWritable}",
            "GOC reserved socket goc_serial=${o.gocSerialSocket}",
            "GOC reserved socket goc_spp=${o.gocSppSocket}",
            "GOC reserved socket goc_hci=${o.gocHciSocket}",
            "Nforetek NfServiceSpp declaration=${o.nforetekService}",
            "Gocsdk Binder probes=${if (o.gocsdkBinderNames.isEmpty()) "no known name accessible" else o.gocsdkBinderNames.joinToString(", ")}",
            "Public Goodocom Gocsdk APK package=${o.publicGocsdkPackage}",
            "Public Goodocom GocsdkService class=${o.publicGocsdkService}",
            "Public Goodocom descriptors=${PUBLIC_GOCSDK_SERVICE_DESCRIPTOR};${PUBLIC_GOCSDK_CALLBACK_DESCRIPTOR}",
            "Factory radio close/open commands=P0/P1 read-only-capability-known=${o.factoryRadioCloseOpenCommands}",
            "Neusoft BtManagerService=${o.neusoftBtManagerService}",
            "Neusoft IBtSettings read-only Binder=${o.neusoftSettings}",
            "Nforetek NfServiceBluetooth=${o.nforetekBluetoothService}",
            "GOC serial FDs=${if (o.gocSerialFds.isEmpty()) "none observed" else o.gocSerialFds.joinToString(", ")}",
            "Android Bluetooth processes=${o.androidBluetoothProcesses}",
            "UUID128 native activation=disabled",
        ).joinToString("\n")
    }

    private fun sha256(file: File): String? = try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    } catch (_: Throwable) {
        null
    }

    @Suppress("DEPRECATION")
    fun collect(context: Context): String {
        val lines = mutableListOf<String>()
        try {
            val info = context.packageManager.getPackageInfo(PACKAGE, PackageManager.GET_SERVICES)
            val source = File(info.applicationInfo!!.sourceDir)
            lines += "OEM Bluetooth package=$PACKAGE version=${info.versionName} source=${source.absolutePath} readable=${source.canRead()} bytes=${source.length()}"
            info.services.orEmpty().forEach { lines += "OEM service=${it.name} exported=${it.exported} permission=${it.permission}" }
            try {
                val dex = DexFile(source.absolutePath)
                try {
                    val entries = dex.entries()
                    var count = 0
                    while (entries.hasMoreElements() && count < 150) {
                        val name = entries.nextElement()
                        if (listOf("aidl", "BtManager", "Bluetooth", "IBt", "IClient").any { name.contains(it, true) }) {
                            lines += "OEM Bluetooth class=$name"; count++
                        }
                    }
                } finally { dex.close() }
            } catch (error: Exception) { lines += "OEM dex inspection=${error.javaClass.simpleName}: ${error.message}" }
        } catch (error: Exception) { lines += "OEM Bluetooth diagnostics=${error.javaClass.simpleName}: ${error.message}" }
        try {
            val info = context.packageManager.getPackageInfo("com.anwsdk.service", PackageManager.GET_SERVICES)
            val source = File(info.applicationInfo!!.sourceDir)
            lines += "ANW package=${info.packageName} version=${info.versionName} source=${source.absolutePath} bytes=${source.length()}"
            info.services.orEmpty().forEach { lines += "ANW service=${it.name} exported=${it.exported} permission=${it.permission}" }
        } catch (error: Exception) { lines += "ANW diagnostics=${error.javaClass.simpleName}: ${error.message}" }
        return lines.joinToString("\n")
    }
}
