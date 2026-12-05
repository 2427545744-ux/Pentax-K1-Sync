package com.pentax.k1sync.cache

import android.content.Context

class DownloadHistoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("k1_sync_history", Context.MODE_PRIVATE)
    private val keySet = "downloaded_photo_ids"
    private val lock = Any()

    fun getDownloadedIds(): Set<String> = synchronized(lock) {
        prefs.getStringSet(keySet, emptySet())?.toSet() ?: emptySet()
    }

    fun markDownloaded(uniqueId: String) {
        synchronized(lock) {
            val updated = prefs.getStringSet(keySet, emptySet())?.toMutableSet() ?: mutableSetOf()
            if (updated.add(uniqueId)) {
                prefs.edit().putStringSet(keySet, updated).apply()
            }
        }
    }
}
