package com.ultron.agent
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object OfflineBrain {
    fun isOnline(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun setTorch(ctx: Context, on: Boolean): String {
        return try {
            val cm = ctx.getSystemService(CameraManager::class.java) ?: return "Torch unavailable."
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Flash nahi mila."
            cm.setTorchMode(id, on)
            if (on) "Torch on kar diya." else "Torch off kar diya."
        } catch (_: Exception) { "Torch control fail hua." }
    }

    private fun openSetting(ctx: Context, vararg intents: Intent) {
        for (i in intents) {
            try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return } catch (_: Exception) {}
        }
    }

    fun tryHandleOffline(ctx: Context, raw: String, forceOffline: Boolean): String? {
        val t = raw.trim().lowercase()
        if (t.isBlank()) return null

        if (t.contains("torch on") || t.contains("flash on") || t.contains("light on") || t.contains("flashlight on")) return setTorch(ctx, true)
        if (t.contains("torch off") || t.contains("flash off") || t.contains("light off") || t.contains("flashlight off")) return setTorch(ctx, false)
        if (t.contains("battery")) {
            val pct = ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            return if (pct in 0..100) "Battery abhi $pct percent hai." else "Battery read nahi hui."
        }
        if (t == "time" || t.contains("time kya") || t.contains("what time") || t.contains("samay")) {
            return "Abhi ${SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())} baj rahe hain."
        }
        if (t.contains("date kya") || t.contains("aaj ki date") || t.contains("today's date")) {
            return "Aaj ${SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(Date())} hai."
        }
        val am = ctx.getSystemService(AudioManager::class.java)
        if (t.contains("volume badha") || t.contains("volume up") || t.contains("awaz badha")) {
            am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); return "Volume badha diya."
        }
        if (t.contains("volume kam") || t.contains("volume down") || t.contains("awaz kam")) {
            am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); return "Volume kam kar diya."
        }
        if (t.contains("camera") && (t.contains("dekh") || t.contains("photo") || t.contains("scan") || t.contains("read"))) {
            ctx.startActivity(Intent(ctx, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Camera khol diya, photo khincho."
        }
        if (t.contains("reels dikha") || t.contains("keep scrolling") || t.contains("scroll karte raho") || t.contains("auto scroll")) {
            AgentForegroundService.startAutoReels(ctx)
            return "Auto reels mode on. Stop bol dena rukne ke liye."
        }

        val a11y = PhoneAccessibilityService.instance
        if (t == "back" || t == "piche" || t == "peeche") { a11y?.goBack(); return "Back." }
        if (t == "home" || t == "home screen") { a11y?.goHome(); return "Home." }
        if (t == "recents" || t == "recent apps") { a11y?.openRecents(); return "Recents." }
        if (t == "notifications" || t == "notification") { a11y?.openNotifications(); return "Notifications." }

        if (!forceOffline && isOnline(ctx)) return null

        val useRoot = RootController.isGranted()
        if (t.contains("hotspot")) {
            openSetting(ctx, Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"), Intent(Settings.ACTION_WIRELESS_SETTINGS), Intent(Settings.ACTION_SETTINGS))
            return "Hotspot settings khol di."
        }
        if (t.contains("wifi") && (t.contains("off") || t.contains("band"))) {
            if (!useRoot) openSetting(ctx, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS))
            return "WiFi off panel khol diya."
        }
        if (t.contains("wifi") && (t.contains("on") || t.contains("chalu"))) {
            if (!useRoot) openSetting(ctx, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS))
            return "WiFi on panel khol diya."
        }
        if (t.contains("bluetooth")) { openSetting(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); return "Bluetooth settings khol di." }
        if (t.contains("scroll") || t.contains("neeche") || t.contains("next")) { return "Offline scroll — online aane pe smart scroll chalega." }
        val openMatch = Regex("""(?:open|khol|kholo|launch|start)\s+(.+)""").find(t)
        if (openMatch != null) {
            val app = openMatch.groupValues[1].trim()
            val (ok, _) = AppLauncher.launchByNameOrPkg(ctx, app)
            return if (ok) "$app khol diya (offline)." else "$app nahi mila."
        }
        val unMatch = Regex("""uninstall\s+(.+)""").find(t)
        if (unMatch != null) {
            val found = AppLauncher.findPackage(ctx, unMatch.groupValues[1].trim()) ?: return "App nahi mila."
            ctx.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${found.first}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "${found.second} uninstall popup khol diya."
        }
        return if (forceOffline) "Internet off hai, par open app, torch, volume, battery, time, hotspot, settings sab chalega." else null
    }
}