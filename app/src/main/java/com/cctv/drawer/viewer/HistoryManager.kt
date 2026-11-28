package com.cctv.drawer.viewer

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Persists drawer activity logs locally so that closing the Viewer app
 * does NOT wipe past notifications and event history.
 */
class HistoryManager(private val context: Context) {

    private val prefs = context.getSharedPreferences("drawer_cctv_history", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val KEY_HISTORY = "persistent_event_history"

    fun addEvent(entry: String) {
        val currentList = getHistory().toMutableList()
        currentList.add(0, entry)
        // Keep last 150 events
        if (currentList.size > 150) {
            currentList.removeAt(currentList.size - 1)
        }
        val json = gson.toJson(currentList)
        prefs.edit().putString(KEY_HISTORY, json).apply()
    }

    fun getHistory(): List<String> {
        val json = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun clearHistory() {
        prefs.edit().remove(KEY_HISTORY).apply()
    }
}
