package com.linktool.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** History: every link ever submitted, with date and result.
 *  Stored as a JSON array in SharedPreferences (newest first,
 *  capped at 200 entries). One tap on an entry re-runs it. */
object HistoryStore {

    data class Entry(val link: String, val date: Long, val result: String)

    private const val PREFS = "linktool_history"
    private const val KEY = "entries"
    private const val MAX = 200

    fun load(context: Context): List<Entry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Entry(
                    link = o.optString("link"),
                    date = o.optLong("date"),
                    result = o.optString("result")
                )
            }.filter { it.link.isNotEmpty() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, link: String, result: String) {
        val entries = (listOf(Entry(link, System.currentTimeMillis(), result)) + load(context))
            .distinctBy { it.link }
            .take(MAX)
        save(context, entries)
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }

    private fun save(context: Context, entries: List<Entry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(JSONObject().apply {
                put("link", e.link)
                put("date", e.date)
                put("result", e.result)
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }
}
