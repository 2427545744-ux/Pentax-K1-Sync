package com.pentax.k1sync.cache

import android.content.Context

class FavoriteStore(context: Context) {

    private val prefs = context.getSharedPreferences("k1_sync_favorites_v4", Context.MODE_PRIVATE)
    private val keySet = "starred_photo_ids"
    private val lock = Any()

    fun getStarredIds(): Set<String> = synchronized(lock) {
        prefs.getStringSet(keySet, emptySet())?.toSet() ?: emptySet()
    }

    fun setStarredIds(ids: Set<String>) {
        synchronized(lock) {
            prefs.edit().putStringSet(keySet, ids.toSet()).apply()
        }
    }

    fun toggleStar(uniqueId: String): Boolean = synchronized(lock) {
        val updated = prefs.getStringSet(keySet, emptySet())?.toMutableSet() ?: mutableSetOf()
        val nowStarred = if (updated.contains(uniqueId)) {
            updated.remove(uniqueId)
            false
        } else {
            updated.add(uniqueId)
            true
        }
        prefs.edit().putStringSet(keySet, updated).apply()
        nowStarred
    }
}
