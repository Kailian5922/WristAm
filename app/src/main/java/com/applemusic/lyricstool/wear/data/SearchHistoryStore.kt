package com.applemusic.lyricstool.wear.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

/**
 * 手表端最近搜索历史持久化仓库（SharedPreferences，最多保留 10 条 MRU 去重记录）：
 * 减少小屏重复打字，支持单条删除与一键清空。
 */
class SearchHistoryStore(appContext: Context) {

    private val prefs = appContext.applicationContext
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val _history = MutableStateFlow(readPersisted())
    val history: StateFlow<List<String>> = _history.asStateFlow()

    fun record(query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val next = ArrayList<String>(MAX_ITEMS)
        next.add(clean)
        for (existing in _history.value) {
            if (!existing.equals(clean, ignoreCase = true) && next.size < MAX_ITEMS) {
                next.add(existing)
            }
        }
        _history.value = next
        persist(next)
    }

    fun remove(query: String) {
        val next = _history.value.filterNot { it.equals(query, ignoreCase = true) }
        _history.value = next
        persist(next)
    }

    fun clear() {
        _history.value = emptyList()
        prefs.edit().remove(KEY_ITEMS).apply()
    }

    private fun readPersisted(): List<String> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }.take(MAX_ITEMS)
        }.getOrDefault(emptyList())
    }

    private fun persist(list: List<String>) {
        val arr = JSONArray()
        for (item in list) arr.put(item)
        prefs.edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    private companion object {
        const val PREF_NAME = "wristam_search_history"
        const val KEY_ITEMS = "recent_queries"
        const val MAX_ITEMS = 10
    }
}
