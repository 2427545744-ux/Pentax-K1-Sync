package com.pentax.k1sync

import android.app.Application
import com.pentax.k1sync.cache.AppPreferencesStore
import com.pentax.k1sync.cache.DownloadHistoryStore
import com.pentax.k1sync.cache.FavoriteStore
import com.pentax.k1sync.cache.PreviewMemoryCache
import com.pentax.k1sync.cache.ThumbnailDiskCache
import com.pentax.k1sync.network.CameraRepository
import com.pentax.k1sync.network.MockPentaxK1Repository
import com.pentax.k1sync.network.PentaxK1ApiClient
import com.pentax.k1sync.network.WifiNetworkBinder

class K1SyncApp : Application() {
    lateinit var repository: CameraRepository
        private set

    override fun onCreate() {
        super.onCreate()
        val binder = WifiNetworkBinder(this)
        val apiClient = PentaxK1ApiClient(binder)
        val mockRepo = MockPentaxK1Repository()
        val thumbCache = ThumbnailDiskCache(this)
        val previewCache = PreviewMemoryCache()
        val historyStore = DownloadHistoryStore(this)
        val favoriteStore = FavoriteStore(this)
        val prefsStore = AppPreferencesStore(this)
        repository = CameraRepository(
            binder, apiClient, mockRepo, thumbCache, previewCache, historyStore, favoriteStore, prefsStore
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::repository.isInitialized && level >= TRIM_MEMORY_UI_HIDDEN) {
            repository.previewCache.clear()
            if (level >= TRIM_MEMORY_BACKGROUND) {
                repository.thumbCache.trimMemory()
            }
        }
    }
}
