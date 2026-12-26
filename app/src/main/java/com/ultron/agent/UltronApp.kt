package com.ultron.agent
import android.app.Application
import android.content.Context
import android.util.Log

object CrashStore {
    private const val PREF = "ultron_crash"; private const val KEY = "last_err"
    fun save(c: Context, err: String) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, err.take(1500)).commit()
    }
    fun get(c: Context): String? = c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null)
    fun clear(c: Context) { c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY).apply() }
}

class UltronApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try { CrashStore.save(this, Log.getStackTraceString(throwable)) } catch (_: Exception) {}
            prev?.uncaughtException(thread, throwable)
        }
    }
}