package com.ultron.agent
import android.content.Context
import org.json.JSONArray

object UltronMemory {
    private const val PREFS = "ultron_memory_prefs"
    private const val KEY = "facts_json"
    private const val MAX = 80
    fun load(c: Context): List<String> = try {
        val a = JSONArray(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]")
        buildList { for (i in 0 until a.length()) a.optString(i).trim().takeIf { it.isNotEmpty() }?.let { add(it) } }
    } catch (_: Exception) { emptyList() }
    fun add(c: Context, fact: String): Boolean {
        val clean = fact.trim().take(180); if (clean.length < 3) return false
        val list = load(c).toMutableList(); if (list.any { it.equals(clean, true) }) return false
        list.add(clean); while (list.size > MAX) list.removeAt(0); save(c, list); return true
    }
    fun removeAt(c: Context, i: Int) { val l = load(c).toMutableList(); if (i in l.indices) { l.removeAt(i); save(c, l) } }
    fun clear(c: Context) = save(c, emptyList())
    fun formatForPrompt(c: Context): String = load(c).takeLast(30).let { if (it.isEmpty()) "(none)" else it.joinToString("\n") { f -> "- $f" } }
    private fun save(c: Context, l: List<String>) {
        val a = JSONArray(); l.forEach { a.put(it) }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, a.toString()).apply()
    }
}