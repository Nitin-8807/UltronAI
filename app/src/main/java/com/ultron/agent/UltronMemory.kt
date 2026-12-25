package com.ultron.agent

import android.content.Context
import org.json.JSONArray

object UltronMemory {
    private const val PREFS = "ultron_memory_prefs"
    private const val KEY_FACTS = "facts_json"
    private const val MAX_FACTS = 80

    fun load(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_FACTS, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, fact: String): Boolean {
        val clean = fact.trim().take(180)
        if (clean.length < 3) return false
        val current = load(context).toMutableList()
        if (current.any { it.equals(clean, ignoreCase = true) }) return false
        current.add(clean)
        while (current.size > MAX_FACTS) current.removeAt(0)
        saveList(context, current)
        return true
    }

    fun removeAt(context: Context, index: Int) {
        val current = load(context).toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            saveList(context, current)
        }
    }

    fun clear(context: Context) {
        saveList(context, emptyList())
    }

    fun formatForPrompt(context: Context): String {
        val facts = load(context)
        if (facts.isEmpty()) return "(none learned yet)"
        return facts.takeLast(30).joinToString("\n") { "- $it" }
    }

    private fun saveList(context: Context, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FACTS, arr.toString())
            .apply()
    }
}