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
        val c = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    fun setTorch(ctx: Context, on: Boolean): String = try {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return "Torch unavailable."
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return "Flash nahi mila."
        cm.setTorchMode(id, on); if (on) "Torch on." else "Torch off."
    } catch (_: Exception) { "Torch fail." }
    private fun openSetting(ctx: Context, vararg intents: Intent) { for (i in intents) try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); return } catch (_: Exception) {} }
    fun tryHandleOffline(ctx: Context, raw: String, forceOffline: Boolean): String? {
        val t = raw.trim().lowercase(); if (t.isBlank()) return null
        if (t.contains("torch on") || t.contains("flash on") || t.contains("light on")) return setTorch(ctx, true)
        if (t.contains("torch off") || t.contains("flash off") || t.contains("light off")) return setTorch(ctx, false)
        if (t.contains("battery")) return "Battery ${ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1} percent hai."
        if (t == "time" || t.contains("time kya") || t.contains("what time")) return "Abhi ${SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())} baj rahe hain."
        if (t.contains("date kya") || t.contains("aaj ki date")) return "Aaj ${SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(Date())} hai."
        val am = ctx.getSystemService(AudioManager::class.java)
        if (t.contains("volume badha") || t.contains("volume up")) { am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); return "Volume badha diya." }
        if (t.contains("volume kam") || t.contains("volume down")) { am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); return "Volume kam kar diya." }
        if (t.contains("camera") && (t.contains("dekh") || t.contains("photo") || t.contains("scan"))) { ctx.startActivity(Intent(ctx, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return "Camera khol diya." }
        if (t.contains("reels dikha") || t.contains("keep scrolling") || t.contains("auto scroll")) { AgentForegroundService.startAutoReels(ctx); return "Auto reels on. Stop bol dena rukne ke liye." }
        val a = PhoneAccessibilityService.instance
        if (t == "back" || t == "piche") { a?.goBack(); return "Back." }
        if (t == "home") { a?.goHome(); return "Home." }
        if (t == "recents") { a?.openRecents(); return "Recents." }
        if (t == "notifications") { a?.openNotifications(); return "Notifications." }
        if (!forceOffline && isOnline(ctx)) return null
        if (t.contains("hotspot")) { openSetting(ctx, Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"), Intent(Settings.ACTION_WIRELESS_SETTINGS)); return "Hotspot settings khol di." }
        if (t.contains("wifi")) { openSetting(ctx, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS)); return "WiFi panel khol diya." }
        if (t.contains("bluetooth")) { openSetting(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); return "Bluetooth settings khol di." }
        Regex("""(?:open|khol|kholo|launch)\s+(.+)""").find(t)?.let { m -> val (ok, _) = AppLauncher.launchByNameOrPkg(ctx, m.groupValues[1].trim()); return if (ok) "Khol diya." else "App nahi mila." }
        Regex("""uninstall\s+(.+)""").find(t)?.let { m -> val f = AppLauncher.findPackage(ctx, m.groupValues[1].trim()) ?: return "App nahi mila."; ctx.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${f.first}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return "Uninstall popup khol diya." }
        return if (forceOffline) "Internet off hai; app open, torch, volume, battery, time, hotspot offline chalenge." else null
    }
}