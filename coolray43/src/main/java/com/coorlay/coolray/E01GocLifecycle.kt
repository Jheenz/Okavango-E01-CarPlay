package com.coorlay.coolray

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors

internal object E01GocLifecycle {
    private const val ASSET_DIRECTORY = "e01-goc-runtime"
    private const val DIRECTORY = "e01-goc-runtime"
    private const val CANDIDATE_SHA256 =
        "0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788"
    private const val STOCK_SHA256 =
        "5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f"
    private const val READY_TIMEOUT_MILLIS = 190_000L
    private const val RESTORE_DIR = "/data/local/tmp/okavango-goc"
    private const val SOCKET_PATH = "/dev/socket/goc_spp"
    private val prepareExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "okavango-goc-prepare").apply { isDaemon = true }
    }
    private val restoreExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "okavango-goc-restore").apply { isDaemon = true }
    }
    private val prepareLock = Any()
    private val prepareCompletions = mutableListOf<(Boolean, String) -> Unit>()

    @Volatile
    private var active = false
    @Volatile
    private var preparing = false
    @Volatile
    private var restoreRequested = false

    fun packaged(): Boolean = BuildConfig.GOC_RUNTIME_PACKAGED

    fun active(): Boolean = active
    fun isStockRestored(): Boolean =
        !File(SOCKET_PATH).exists() &&
            runCatching { File(RESTORE_DIR, "state").readText().trim() }
                .getOrNull() == "RESTORED"
    fun preparing(): Boolean = preparing
    fun ready(): Boolean = active && readyOnDevice()
    fun persistent(context: Context): Boolean =
        context.getSharedPreferences("coolray43", Context.MODE_PRIVATE)
            .getBoolean("gocPersistent", false)

    fun releaseAfterHandoff(context: Context) {
        if (!persistent(context)) requestRestore(context)
    }
    fun socketReady(): Boolean = readyOnDevice()

    fun diagnostic(): String {
        val state = runCatching { File(RESTORE_DIR, "state").readText().trim() }
            .getOrNull()
        return "GOC packaged=${packaged()} active=$active state=${state ?: "unavailable"}"
    }

    fun reconcile(context: Context, report: (String) -> Unit) {
        if (!packaged()) return
        val app = context.applicationContext ?: context
        restoreExecutor.execute {
            val work = File(RESTORE_DIR)
            val state = runCatching { File(work, "state").readText().trim() }
                .getOrDefault("unavailable")
            val socketPresent = File(SOCKET_PATH).exists()
            if (socketPresent && active && readyOnDevice()) {
                report("GOC reconcile: current app owns a healthy supervised candidate")
                return@execute
            }
            val supervisorPid = runCatching {
                File(work, "supervisor.pid").readText().trim().toInt()
            }.getOrNull()
            val supervisorAlive = supervisorPid?.let {
                File("/proc/$it").exists()
            } == true
            when {
                socketPresent && !supervisorAlive -> {
                    report("GOC reconcile: orphaned candidate detected; restoring stock")
                    runRestoreOperation(app)
                }
                socketPresent && (state == "RESTORING" || state == "RESTORE_FAILED") -> {
                    report("GOC reconcile: pending restoration observed")
                    runRestoreOperation(app)
                }
                !socketPresent -> {
                    active = false
                    preparing = false
                    restoreRequested = false
                    report("GOC reconcile: stock state, no reserved socket; stale state ignored")
                }
                state == "READY" && supervisorAlive -> {
                    active = true
                    report("GOC reconcile: existing supervised candidate reused")
                }
                else -> {
                    report("GOC reconcile: supervisor active; state=$state")
                }
            }
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (!packaged()) {
            throw IOException("VF12LQJ GOC runtime is not packaged in this build")
        }
        waitForStableSupervisor(context)
        if (restoreRequested) {
            requestRestore(context)
            throw IOException("VF12LQJ GOC preparation was cancelled")
        }
        if (active && readyOnDevice()) return
        active = false
        val runtime = installRuntime(context)
        File(runtime, "app.pid").writeText(Process.myPid().toString())
        File(runtime, "app.uid").writeText(Process.myUid().toString())
        val persistent = context.getSharedPreferences("coolray43", Context.MODE_PRIVATE)
            .getBoolean("gocPersistent", false)
        File(runtime, "persistent").writeText(if (persistent) "1" else "0")
        when (val result = OemFixedShell.start(runtime)) {
            is FixedShellResult.Success -> Unit
            is FixedShellResult.Failure -> throw IOException(result.message)
        }
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MILLIS
        val state = File(RESTORE_DIR, "state")
        while (System.currentTimeMillis() < deadline) {
            when (runCatching { state.readText().trim() }.getOrNull()) {
                "READY" -> {
                    if (!File(SOCKET_PATH).exists()) {
                        Thread.sleep(100)
                        continue
                    }
                    active = true
                    if (restoreRequested) {
                        requestRestore(context)
                        throw IOException("VF12LQJ GOC preparation was cancelled after readiness")
                    }
                    return
                }
                "RESTORE_FAILED" -> throw IOException("VF12LQJ GOC restoration failed")
                "PREFLIGHT_FAILED" -> throw IOException("VF12LQJ GOC supervisor preflight failed")
                else -> Unit
            }
            Thread.sleep(250)
        }
        requestRestore(context)
        throw IOException("VF12LQJ GOC supervisor readiness timed out")
    }

    private fun waitForStableSupervisor(context: Context) {
        val stateFile = File(RESTORE_DIR, "state")
        val pidFile = File(RESTORE_DIR, "supervisor.pid")
        var observedRecovery = false
        val deadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching { stateFile.readText().trim() }.getOrNull()
            when (state) {
                "READY" -> {
                    if (!File(SOCKET_PATH).exists()) {
                        active = false
                        return
                    }
                    val supervisorPid = runCatching {
                        pidFile.readText().trim().toInt()
                    }.getOrNull()
                    if (supervisorPid == null || !File("/proc/$supervisorPid").exists()) {
                        runRestoreOperation(context)
                        active = false
                        observedRecovery = true
                        Thread.sleep(250)
                        continue
                    }
                    active = true
                    if (!restoreRequested) return
                }
                "RESTORING", "STOPPING_STOCK", "STARTING_CANDIDATE" -> {
                    observedRecovery = true
                    Thread.sleep(250)
                    continue
                }
                "RESTORE_FAILED" -> throw IOException("Factory Bluetooth is recovering; restoration failed")
                "RESTORED" -> observedRecovery = true
                null, "PREFLIGHT_FAILED" -> Unit
                else -> Unit
            }
            if (!observedRecovery) return
            val supervisorPid = runCatching { pidFile.readText().trim().toInt() }.getOrNull()
            if (state == "RESTORED" &&
                (supervisorPid == null || !File("/proc/$supervisorPid").exists())
            ) {
                active = false
                restoreRequested = false
                return
            }
            Thread.sleep(250)
        }
        requestRestore(context)
        throw IOException("Factory Bluetooth is recovering; please wait a moment")
    }

    fun prepare(context: Context, completed: (Boolean, String) -> Unit) {
        if (!packaged()) {
            completed(false, "VF12LQJ GOC runtime is not packaged in this build")
            return
        }
        if (active && readyOnDevice()) {
            completed(true, "GOC preparation ready")
            return
        }
        active = false
        val shouldStart = synchronized(prepareLock) {
            prepareCompletions.add(completed)
            if (preparing) {
                false
            } else {
                preparing = true
                true
            }
        }
        if (!shouldStart) return
        restoreRequested = false
        val app = context.applicationContext ?: context
        prepareExecutor.execute {
            var ready = false
            var message = ""
            try {
                start(app)
                ready = true
                message = "GOC preparation ready"
            } catch (error: Throwable) {
                message =
                    "GOC preparation failed: ${error.javaClass.simpleName}: ${error.message}"
            } finally {
                val completions = synchronized(prepareLock) {
                    preparing = false
                    prepareCompletions.toList().also { prepareCompletions.clear() }
                }
                completions.forEach { it(ready, message) }
            }
        }
    }

    private fun readyOnDevice(): Boolean =
        File(SOCKET_PATH).exists() &&
            runCatching {
                File(RESTORE_DIR, "state").readText().trim() == "READY"
            }.getOrDefault(false)

    fun requestRestore(context: Context) {
        restoreRequested = true
        if (!active && !File(RESTORE_DIR).exists()) return
        val app = context.applicationContext ?: context
        restoreExecutor.execute {
            try {
                val release = File(RESTORE_DIR, "restore")
                try {
                    release.writeText("release")
                } catch (primary: Throwable) {
                    val runtime = File(app.filesDir, DIRECTORY)
                    if (runtime.exists()) {
                        val result = OemFixedShell.restore(runtime)
                        if (result is FixedShellResult.Failure) {
                            android.util.Log.e(
                                "coorlay-goc",
                                "Direct and fixed GOC restoration failed: ${result.message}",
                            )
                        }
                    } else {
                        android.util.Log.e(
                            "coorlay-goc",
                            "Could not request GOC restoration: ${primary.message}",
                        )
                    }
                }
                active = false
            } catch (error: Throwable) {
                android.util.Log.e("coorlay-goc", "GOC restoration request failed", error)
                active = false
            }
        }
    }

    private fun runRestoreOperation(context: Context) {
        val runtime = File(context.filesDir, DIRECTORY)
        if (!runtime.isDirectory) return
        when (val result = OemFixedShell.restore(runtime)) {
            is FixedShellResult.Success -> Unit
            is FixedShellResult.Failure -> android.util.Log.e(
                "coorlay-goc",
                "GOC startup reconciliation failed: ${result.message}",
            )
        }
    }

    private fun installRuntime(context: Context): File {
        val directory = File(context.filesDir, DIRECTORY)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Could not create VF12LQJ GOC runtime")
        }
        copyAsset(context, directory, "gocsdk", CANDIDATE_SHA256, executable = true)
        copyAsset(context, directory, "gocsdk.stock", STOCK_SHA256, executable = false)
        copyAsset(context, directory, "supervise_gocsdk.sh", hash = null, executable = true)
        copyAsset(context, directory, "runtime-root.sh", hash = null, executable = true)
        return directory
    }

    private fun copyAsset(
        context: Context,
        directory: File,
        name: String,
        hash: String?,
        executable: Boolean,
    ) {
        val target = File(directory, name)
        if (target.isFile && hash != null && sha256(target) == hash) {
            target.setReadable(false, false)
            target.setWritable(false, false)
            target.setExecutable(false, false)
            target.setReadable(true, true)
            target.setWritable(true, true)
            if (executable) target.setExecutable(true, true)
            return
        }
        val temporary = File(directory, "$name.tmp")
        context.assets.open("$ASSET_DIRECTORY/$name").use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        if (hash != null && sha256(temporary) != hash) {
            temporary.delete()
            throw IOException("$name hash mismatch")
        }
        if (target.exists() && !target.delete()) {
            temporary.delete()
            throw IOException("Could not replace $name")
        }
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IOException("Could not install $name")
        }
        target.setReadable(false, false)
        target.setWritable(false, false)
        target.setExecutable(false, false)
        target.setReadable(true, true)
        target.setWritable(true, true)
        if (executable) target.setExecutable(true, true)
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
}

private sealed class FixedShellResult {
    data class Success(val output: String) : FixedShellResult()
    data class Failure(val message: String) : FixedShellResult()
}

private object OemFixedShell {
    private const val SERVICE = "ExtraUtilsService"
    private const val DESCRIPTOR = "com.neusoft.alfus.os.IExtraUtilsService"
    private const val TRANSACTION_GET_MESSAGE = 6
    private const val EVENT_SHELL = 8
    private const val ACTION_EXEC = 0
    private const val RC_MARKER = "__OKAVANGO_GOC_RC:"

    fun start(runtime: File): FixedShellResult =
        execute(File(runtime, "runtime-root.sh"), "start")

    fun restore(runtime: File): FixedShellResult =
        execute(File(runtime, "runtime-root.sh"), "restore")

    private fun execute(script: File, action: String): FixedShellResult {
        require(script.isFile)
        require(action == "start" || action == "restore")
        val command = "{ ${script.absolutePath} $action; } 2>&1; rc=\$?; echo $RC_MARKER\$rc"
        require(command.toByteArray(Charsets.UTF_8).size <= 220)
        return transact(command)
    }

    private fun transact(command: String): FixedShellResult {
        val manager = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
        val binder = manager.invoke(null, SERVICE) as? IBinder
            ?: return FixedShellResult.Failure("OEM maintenance service is unavailable")
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(DESCRIPTOR)
            request.writeInt(EVENT_SHELL)
            request.writeInt(ACTION_EXEC)
            request.writeByteArray(command.toByteArray(Charsets.UTF_8))
            if (!binder.transact(TRANSACTION_GET_MESSAGE, request, reply, 0)) {
                return FixedShellResult.Failure("OEM maintenance transaction was rejected")
            }
            reply.readException()
            val output = String(reply.createByteArray() ?: ByteArray(0), Charsets.UTF_8)
            val marker = output.lastIndexOf(RC_MARKER)
            if (marker < 0) {
                FixedShellResult.Failure("OEM maintenance returned no result marker")
            } else {
                val code = output.substring(marker + RC_MARKER.length).trim().toIntOrNull()
                if (code == 0) FixedShellResult.Success(output.substring(0, marker).trim())
                else FixedShellResult.Failure(
                    output.substring(0, marker).trim().ifBlank {
                        "OEM maintenance operation failed"
                    },
                )
            }
        } catch (error: Throwable) {
            FixedShellResult.Failure(
                "${error.javaClass.simpleName}: ${error.message}",
            )
        } finally {
            reply.recycle()
            request.recycle()
        }
    }
}
