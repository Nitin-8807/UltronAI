package com.ultron.agent

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object SafetyGuard {
    private val blockedPatterns = listOf(
        Regex("""rm\s+-rf\s+/(?!sdcard/Download/ultron_tmp)""", RegexOption.IGNORE_CASE),
        Regex("""\b(mkfs|dd\s+if=|reboot\s+bootloader|fastboot|wipe|format)\b""", RegexOption.IGNORE_CASE),
        Regex("""chmod\s+777\s+/""", RegexOption.IGNORE_CASE)
    )

    fun isDangerous(cmd: String): Boolean = blockedPatterns.any { it.containsMatchIn(cmd) }
}

object RootController {
    @Volatile
    private var initialized = false

    private fun ensureInit() {
        if (!initialized) {
            initialized = true
            try {
                Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(10))
            } catch (_: Exception) {
                // Main shell may already exist; ignore safely
            }
        }
    }

    fun isGranted(): Boolean = try {
        Shell.isAppGrantedRoot() == true
    } catch (_: Exception) {
        false
    }

    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) {
        ensureInit()
        try {
            val shell = Shell.getShell()
            shell.isRoot
        } catch (_: Exception) {
            false
        }
    }

    suspend fun exec(cmd: String): Result<String> = withContext(Dispatchers.IO) {
        ensureInit()
        if (!isGranted()) {
            return@withContext Result.failure(IllegalStateException("Root not granted"))
        }
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val res = Shell.cmd(cmd).to(out, err).exec()
        val combined = (out + err).joinToString("\n").trim()
        if (res.isSuccess) Result.success(combined)
        else Result.failure(RuntimeException("Exit ${res.code}: $combined"))
    }

    suspend fun setWifi(on: Boolean) = exec("svc wifi ${if (on) "enable" else "disable"}")
    suspend fun setData(on: Boolean) = exec("svc data ${if (on) "enable" else "disable"}")
    suspend fun setBluetooth(on: Boolean) =
        exec("cmd bluetooth_manager ${if (on) "enable" else "disable"}")

    suspend fun tap(x: Int, y: Int) = exec("input tap $x $y")
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int = 320) =
        exec("input swipe $x1 $y1 $x2 $y2 $ms")
    suspend fun keyEvent(code: Int) = exec("input keyevent $code")

    suspend fun typeText(text: String): Result<String> {
        val escaped = text.replace("'", "'\"'\"'").replace(" ", "%s")
        return exec("input text '$escaped'")
    }

    suspend fun launchPackage(pkg: String): Result<String> {
        val safe = pkg.replace(Regex("[^a-zA-Z0-9._]"), "")
        return exec("monkey -p $safe -c android.intent.category.LAUNCHER 1")
    }
}