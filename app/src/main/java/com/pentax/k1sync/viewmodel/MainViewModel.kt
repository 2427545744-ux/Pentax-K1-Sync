package com.pentax.k1sync.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pentax.k1sync.K1SyncApp
import com.pentax.k1sync.image.CropAspectRatio
import com.pentax.k1sync.image.CropStraightenConfig
import com.pentax.k1sync.image.CubeLutEngine
import com.pentax.k1sync.image.ImageCropStraighten
import com.pentax.k1sync.image.LiveViewAnalyzer
import com.pentax.k1sync.image.LutPreset
import com.pentax.k1sync.image.PhotoCollageGenerator
import com.pentax.k1sync.image.PostDarkroomAdjuster
import com.pentax.k1sync.image.ColorBalanceZone
import com.pentax.k1sync.image.LocalMaskItem
import com.pentax.k1sync.image.LocalMaskType
import com.pentax.k1sync.image.PostToneConfig
import com.pentax.k1sync.image.PsGradePreset
import com.pentax.k1sync.image.WhiteBalanceEyedropperSolver
import com.pentax.k1sync.model.CameraInfo
import com.pentax.k1sync.network.WifiLinkTelemetry
import com.pentax.k1sync.model.CameraPhoto
import com.pentax.k1sync.model.DownloadQuality
import com.pentax.k1sync.model.FocusPeakingColor
import com.pentax.k1sync.model.GallerySlotFilter
import com.pentax.k1sync.model.GridOverlayMode
import com.pentax.k1sync.model.HistogramData
import com.pentax.k1sync.model.LiveViewAssistConfig
import com.pentax.k1sync.model.PeakingSensitivity
import com.pentax.k1sync.model.PhotoExif
import com.pentax.k1sync.model.PhotoFormatFilter
import com.pentax.k1sync.model.RemoteShotMode
import com.pentax.k1sync.model.ShootingParams
import com.pentax.k1sync.model.StorageSlot
import com.pentax.k1sync.model.TransferStatus
import com.pentax.k1sync.model.TransferTask
import com.pentax.k1sync.service.TransferForegroundService
import com.pentax.k1sync.spektra.BwCameraFilter
import com.pentax.k1sync.spektra.DiffusionFilterFamily
import com.pentax.k1sync.spektra.FilmFormatSpec
import com.pentax.k1sync.spektra.LightLeakKind
import com.pentax.k1sync.spektra.SavedDarkroomRecipe
import com.pentax.k1sync.spektra.SpektraCatalog
import com.pentax.k1sync.spektra.SpektraDarkroomParams
import com.pentax.k1sync.spektra.SpektraFilmStock
import com.pentax.k1sync.spektra.SpektraLatitudeReadout
import com.pentax.k1sync.spektra.SpektraNativeBridge
import com.pentax.k1sync.spektra.SpektraResourceManager
import com.pentax.k1sync.util.ApiDebugLogger
import com.pentax.k1sync.util.ApiLogEntry
import com.pentax.k1sync.util.BitmapOrientationUtil
import com.pentax.k1sync.util.HapticFeedbackHelper
import com.pentax.k1sync.util.HistogramCalculator
import com.pentax.k1sync.util.MediaStoreSaver
import com.pentax.k1sync.util.PentaxExifReader
import com.pentax.k1sync.util.PhotoShareHelper
import com.pentax.k1sync.watermark.PentaxWatermarkRenderer
import com.pentax.k1sync.watermark.WatermarkConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

enum class AppTab(val label: String) {
    GALLERY("图库"),
    REMOTE("遥控"),
    WATERMARK("后期"),
    SYNC("机身")
}

enum class ColorGradeMode(val label: String) {
    CUBE_LUT("3D LUT"),
    SPEKTRA_DARKROOM("Spektra 81波长暗房")
}

enum class FocusStatus {
    IDLE, FOCUSING, LOCKED, FAILED
}

data class TouchFocusHudState(
    val status: FocusStatus = FocusStatus.IDLE,
    val xFraction: Float = 0.5f,
    val yFraction: Float = 0.5f,
    val message: String = "",
    val lockedForShutter: Boolean = false
)

data class AebState(
    val running: Boolean = false,
    val shotCount: Int = 5,
    val stepEv: Float = 1.0f,
    val currentShot: Int = 0,
    val activeTotalShots: Int = 5,
    val currentEvLabel: String = ""
)

data class IntervalState(
    val running: Boolean = false,
    val intervalSec: Int = 5,
    val totalShots: Int = 20,
    val shotsTaken: Int = 0,
    val nextShotCountdown: Int = 0
)

data class BulbState(
    val running: Boolean = false,
    val targetSec: Int = 30,
    val elapsedSec: Int = 0
)

data class BatchWatermarkProgress(
    val current: Int,
    val total: Int
)

enum class StudioCameraPickerMode {
    NONE,
    SINGLE_PHOTO,
    SINGLE_RAW,
    BATCH_MULTI
}

data class WatermarkEditorState(
    val sourceBitmap: Bitmap? = null,
    val sourceCameraPhoto: CameraPhoto? = null,
    val sourceRawPath: String? = null,
    val isRawSource: Boolean = false,
    val unCroppedGradedBitmap: Bitmap? = null,
    val croppedOriginalBitmap: Bitmap? = null,
    val gradedNoWatermarkBitmap: Bitmap? = null,
    val previewBitmap: Bitmap? = null,
    val clippingPreviewBitmap: Bitmap? = null,
    val showClippingWarning: Boolean = false,
    val wbEyedropperActive: Boolean = false,
    val selectedLocalMaskId: String? = null,
    val showLocalMaskOverlay: Boolean = true,
    val pendingRawPhoto: CameraPhoto? = null,
    val backgroundRawProgress: Float? = null,
    val backgroundRawSpeedText: String = "",
    val fullscreenHighResBitmap: Bitmap? = null,
    val fullscreenHighResNoWmBitmap: Bitmap? = null,
    val isLoadingFullscreenHd: Boolean = false,
    val cameraPickerMode: StudioCameraPickerMode = StudioCameraPickerMode.NONE,
    val sourceFileName: String = "PENTAX_K1_Sample.jpg",
    val config: WatermarkConfig = WatermarkConfig(),
    val cropConfig: CropStraightenConfig = CropStraightenConfig(),
    val postTone: PostToneConfig = PostToneConfig(),
    val colorGradeMode: ColorGradeMode = ColorGradeMode.CUBE_LUT,
    val availableLuts: List<LutPreset> = CubeLutEngine.BUILTIN_PRESETS,
    val selectedLutId: String = CubeLutEngine.ID_NONE,
    val lutIntensity: Float = 0.85f,
    val allFilmStocks: List<SpektraFilmStock> = SpektraCatalog.CURATED_FILM_STOCKS,
    val showAllStocksPicker: Boolean = false,
    val spektraParams: SpektraDarkroomParams = SpektraDarkroomParams(),
    val asShotTempKelvin: Float = 5500f,
    val asShotTint: Float = 0f,
    val spektraEngineReady: Boolean = false,
    val spektraStatusText: String = "点击切换至 Spektra 暗房以启动 81 波长 Vulkan 引擎",
    val spektraDeviceName: String = "",
    val spektraError: String? = null,
    val spektraLatitude: SpektraLatitudeReadout? = null,
    val spektraSolving: Boolean = false,
    val isRendering: Boolean = false,
    val isSaving: Boolean = false,
    val isSharing: Boolean = false,
    val fullscreenPreview: Boolean = false,
    val batchProgress: BatchWatermarkProgress? = null
) {
    val activeLutPreset: LutPreset
        get() = availableLuts.firstOrNull { it.id == selectedLutId } ?: CubeLutEngine.BUILTIN_PRESETS.first()
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = (application as K1SyncApp).repository
    private val haptics = HapticFeedbackHelper(application)
    private val syncCoordinator = CameraSyncCoordinator()
    private val studioHistory = StudioHistoryManager(maxSteps = 25)

    private val _activeTab = MutableStateFlow(AppTab.GALLERY)
    val activeTab: StateFlow<AppTab> = _activeTab.asStateFlow()

    private val _cameraInfo = MutableStateFlow(CameraInfo())
    val cameraInfo: StateFlow<CameraInfo> = _cameraInfo.asStateFlow()

    private val _shootingParams = MutableStateFlow(ShootingParams())
    val shootingParams: StateFlow<ShootingParams> = _shootingParams.asStateFlow()

    private val _isMockMode = MutableStateFlow(false)
    val isMockMode: StateFlow<Boolean> = _isMockMode.asStateFlow()

    val wifiStatus: StateFlow<String> = repo.wifiBinder.statusMessage
    val cellularInternetAlive: StateFlow<Boolean> = repo.wifiBinder.cellularInternetAlive
    val wifiLinkTelemetry: StateFlow<WifiLinkTelemetry?> = repo.wifiBinder.linkTelemetry

    private val _cameraWifiPassword = MutableStateFlow(repo.prefsStore.loadCameraWifiPassword())
    val cameraWifiPassword: StateFlow<String> = _cameraWifiPassword.asStateFlow()
    val apiLogEnabled: StateFlow<Boolean> = ApiDebugLogger.enabled
    val apiLogEntries: StateFlow<List<ApiLogEntry>> = ApiDebugLogger.entries

    private val _isConnecting = MutableStateFlow(false)
    val isConnecting: StateFlow<Boolean> = _isConnecting.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private var userManuallyDisconnected = false

    // --- Gallery State ---
    private val _activeSlot = MutableStateFlow(GallerySlotFilter.ALL)
    val activeSlot: StateFlow<GallerySlotFilter> = _activeSlot.asStateFlow()

    private val _formatFilter = MutableStateFlow(PhotoFormatFilter.ALL)
    val formatFilter: StateFlow<PhotoFormatFilter> = _formatFilter.asStateFlow()

    private val _starredOnlyFilter = MutableStateFlow(false)
    val starredOnlyFilter: StateFlow<Boolean> = _starredOnlyFilter.asStateFlow()

    private val _undownloadedOnlyFilter = MutableStateFlow(false)
    val undownloadedOnlyFilter: StateFlow<Boolean> = _undownloadedOnlyFilter.asStateFlow()

    private val _studioPickerPhotos = MutableStateFlow<List<CameraPhoto>>(emptyList())
    val studioPickerPhotos: StateFlow<List<CameraPhoto>> = _studioPickerPhotos.asStateFlow()

    private val _starredCount = MutableStateFlow(0)
    val starredCount: StateFlow<Int> = _starredCount.asStateFlow()

    private val _undownloadedCount = MutableStateFlow(0)
    val undownloadedCount: StateFlow<Int> = _undownloadedCount.asStateFlow()

    private val thumbnailSemaphore = Semaphore(3)
    private val inFlightThumbIds = mutableSetOf<String>()

    private val _galleryColumns = MutableStateFlow(repo.prefsStore.loadGalleryColumns())
    val galleryColumns: StateFlow<Int> = _galleryColumns.asStateFlow()

    private val _pairRawJpg = MutableStateFlow(repo.prefsStore.loadPairRawJpg())
    val pairRawJpg: StateFlow<Boolean> = _pairRawJpg.asStateFlow()

    private val _rawPhotos = MutableStateFlow<List<CameraPhoto>>(emptyList())

    private val _displayPhotos = MutableStateFlow<List<CameraPhoto>>(emptyList())
    val displayPhotos: StateFlow<List<CameraPhoto>> = _displayPhotos.asStateFlow()

    private val _isLoadingPhotos = MutableStateFlow(false)
    val isLoadingPhotos: StateFlow<Boolean> = _isLoadingPhotos.asStateFlow()

    private val _selectedPhotoIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedPhotoIds: StateFlow<Set<String>> = _selectedPhotoIds.asStateFlow()

    private val _thumbnails = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val thumbnails: StateFlow<Map<String, Bitmap>> = _thumbnails.asStateFlow()

    // --- Split-Screen Photo Compare Overlay State ---
    private val _comparePhotos = MutableStateFlow<Pair<CameraPhoto, CameraPhoto>?>(null)
    val comparePhotos: StateFlow<Pair<CameraPhoto, CameraPhoto>?> = _comparePhotos.asStateFlow()

    // --- Full-Screen Photo Detail Overlay State ---
    private val _detailPhotos = MutableStateFlow<List<CameraPhoto>>(emptyList())
    val detailPhotos: StateFlow<List<CameraPhoto>> = _detailPhotos.asStateFlow()

    private val _detailStartIndex = MutableStateFlow(0)
    val detailStartIndex: StateFlow<Int> = _detailStartIndex.asStateFlow()

    private val _detailOpen = MutableStateFlow(false)
    val detailOpen: StateFlow<Boolean> = _detailOpen.asStateFlow()

    private val _previewBitmaps = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val previewBitmaps: StateFlow<Map<String, Bitmap>> = _previewBitmaps.asStateFlow()

    private val _photoExifMap = MutableStateFlow<Map<String, PhotoExif>>(emptyMap())
    val photoExifMap: StateFlow<Map<String, PhotoExif>> = _photoExifMap.asStateFlow()

    private val _photoHistogramMap = MutableStateFlow<Map<String, HistogramData>>(emptyMap())
    val photoHistogramMap: StateFlow<Map<String, HistogramData>> = _photoHistogramMap.asStateFlow()

    private val _loadingPreviewIds = MutableStateFlow<Set<String>>(emptySet())
    val loadingPreviewIds: StateFlow<Set<String>> = _loadingPreviewIds.asStateFlow()

    // --- Transfer Queue State ---
    private val _defaultQuality = MutableStateFlow(DownloadQuality.VIEW)
    val defaultQuality: StateFlow<DownloadQuality> = _defaultQuality.asStateFlow()

    private val _autoWatermarkOnTransfer = MutableStateFlow(false)
    val autoWatermarkOnTransfer: StateFlow<Boolean> = _autoWatermarkOnTransfer.asStateFlow()

    private val _exclusiveWifiTransfer = MutableStateFlow(repo.prefsStore.loadExclusiveWifiTransfer())
    val exclusiveWifiTransfer: StateFlow<Boolean> = _exclusiveWifiTransfer.asStateFlow()

    private val _useOkHttpCompatDownload = MutableStateFlow(repo.prefsStore.loadUseOkHttpCompatDownload())
    val useOkHttpCompatDownload: StateFlow<Boolean> = _useOkHttpCompatDownload.asStateFlow()

    private val _cacheSizeMb = MutableStateFlow(0f)
    val cacheSizeMbState: StateFlow<Float> = _cacheSizeMb.asStateFlow()

    private val savePipelineSemaphore = Semaphore(1)

    private val _transferTasks = MutableStateFlow<List<TransferTask>>(emptyList())
    val transferTasks: StateFlow<List<TransferTask>> = _transferTasks.asStateFlow()

    private val _hasActiveTransfer = MutableStateFlow(false)
    val hasActiveTransfer: StateFlow<Boolean> = _hasActiveTransfer.asStateFlow()
    @Volatile private var resumeLiveViewOnForeground = false

    private var transferWorkerJob: Job? = null
    private val transferSaveJobs = CopyOnWriteArrayList<Job>()
    private val activeTransferRefCount = AtomicInteger(0)
    private val cameraTransferMutex = Mutex()
    private val darkroomRawPriorityCount = AtomicInteger(0)

    // --- Remote Control & Live View Assist State ---
    private val _liveViewFrame = MutableStateFlow<Bitmap?>(null)
    val liveViewFrame: StateFlow<Bitmap?> = _liveViewFrame.asStateFlow()

    private val _liveViewActive = MutableStateFlow(false)
    val liveViewActive: StateFlow<Boolean> = _liveViewActive.asStateFlow()

    private val _liveViewError = MutableStateFlow<String?>(null)
    val liveViewError: StateFlow<String?> = _liveViewError.asStateFlow()

    private val _liveViewReconnecting = MutableStateFlow<String?>(null)
    val liveViewReconnecting: StateFlow<String?> = _liveViewReconnecting.asStateFlow()

    private val _liveAssistConfig = MutableStateFlow(LiveViewAssistConfig())
    val liveAssistConfig: StateFlow<LiveViewAssistConfig> = _liveAssistConfig.asStateFlow()

    private val _manualLensMode = MutableStateFlow(false)
    val manualLensMode: StateFlow<Boolean> = _manualLensMode.asStateFlow()

    private val _smartEdgeSnap = MutableStateFlow(true)
    val smartEdgeSnap: StateFlow<Boolean> = _smartEdgeSnap.asStateFlow()

    private val _touchFocusHud = MutableStateFlow(TouchFocusHudState())
    val touchFocusHud: StateFlow<TouchFocusHudState> = _touchFocusHud.asStateFlow()

    private val _tetherEnabled = MutableStateFlow(false)
    val tetherEnabled: StateFlow<Boolean> = _tetherEnabled.asStateFlow()

    private val _gridMode = MutableStateFlow(GridOverlayMode.THIRDS)
    val gridMode: StateFlow<GridOverlayMode> = _gridMode.asStateFlow()

    private val _remoteShotMode = MutableStateFlow(RemoteShotMode.SINGLE)
    val remoteShotMode: StateFlow<RemoteShotMode> = _remoteShotMode.asStateFlow()

    private val _intervalState = MutableStateFlow(IntervalState())
    val intervalState: StateFlow<IntervalState> = _intervalState.asStateFlow()

    private val _bulbState = MutableStateFlow(BulbState())
    val bulbState: StateFlow<BulbState> = _bulbState.asStateFlow()

    private val _aebState = MutableStateFlow(AebState())
    val aebState: StateFlow<AebState> = _aebState.asStateFlow()

    private val _astroRedMode = MutableStateFlow(false)
    val astroRedMode: StateFlow<Boolean> = _astroRedMode.asStateFlow()

    private val _volumeShutterEnabled = MutableStateFlow(repo.prefsStore.loadVolumeShutterEnabled())
    val volumeShutterEnabled: StateFlow<Boolean> = _volumeShutterEnabled.asStateFlow()

    private val _isGeneratingCollage = MutableStateFlow(false)
    val isGeneratingCollage: StateFlow<Boolean> = _isGeneratingCollage.asStateFlow()

    // Real-Time RGB Histograms for Live View & Darkroom Studio
    private val _showLiveHistogram = MutableStateFlow(false)
    val showLiveHistogram: StateFlow<Boolean> = _showLiveHistogram.asStateFlow()

    private val _liveViewHistogram = MutableStateFlow<HistogramData?>(null)
    val liveViewHistogram: StateFlow<HistogramData?> = _liveViewHistogram.asStateFlow()

    private val _showStudioHistogram = MutableStateFlow(false)
    val showStudioHistogram: StateFlow<Boolean> = _showStudioHistogram.asStateFlow()

    private val _studioHistogram = MutableStateFlow<HistogramData?>(null)
    val studioHistogram: StateFlow<HistogramData?> = _studioHistogram.asStateFlow()

    // Studio Multi-Step Undo / Redo delegated to StudioHistoryManager
    val canUndo: StateFlow<Boolean> = studioHistory.canUndo
    val canRedo: StateFlow<Boolean> = studioHistory.canRedo

    // Manual Vintage Lens (K/M/A/M42) Focal-Length -> Lens Name Auto-Mapping
    private val _manualLensFocalMap = MutableStateFlow(repo.prefsStore.loadManualLensFocalMap())
    val manualLensFocalMap: StateFlow<Map<Int, String>> = _manualLensFocalMap.asStateFlow()

    private var lastLiveHistMs: Long = 0L
    private var liveHistJob: Job? = null
    private var studioHistJob: Job? = null
    private var batchWatermarkJob: Job? = null
    private var backgroundRawUpgradeJob: Job? = null

    @Volatile
    private var rawLatestLiveFrame: Bitmap? = null
    private var liveViewJob: Job? = null
    private var liveAnalyzeJob: Job? = null
    private var afJob: Job? = null
    private var intervalJob: Job? = null
    private var bulbJob: Job? = null
    private var aebJob: Job? = null
    private var cameraPhotoPollJob: Job? = null
    private var wsReconnectJob: Job? = null
    private var postShotSyncJob: Job? = null

    @Volatile
    private var isSyncingPhotos = false

    // --- Studio & SpektraLab Native Session ---
    private val _watermarkState = MutableStateFlow(
        WatermarkEditorState(
            config = repo.prefsStore.loadWatermarkDefaults(),
            availableLuts = CubeLutEngine.listAllPresets(application),
            selectedLutId = repo.prefsStore.loadSelectedLutId(),
            lutIntensity = repo.prefsStore.loadLutIntensity(),
            allFilmStocks = SpektraCatalog.loadFullCatalog(application)
        )
    )
    val watermarkState: StateFlow<WatermarkEditorState> = _watermarkState.asStateFlow()

    /**
     * Automatically keeps the screen awake during Live View, Bulb, Intervalometer, AEB, Batch Export,
     * or active Wi-Fi transfers so Android/HyperOS never kills active camera sockets!
     */
    val keepScreenOn: StateFlow<Boolean> = combine(
        _liveViewActive,
        _bulbState,
        _intervalState,
        _aebState,
        _watermarkState
    ) { lv, bulb, interval, aeb, wm ->
        lv || bulb.running || interval.running || aeb.running || wm.batchProgress != null
    }.combine(_hasActiveTransfer) { busyShooting, transferring ->
        busyShooting || transferring
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(2000L), false)

    private val _lensPresets = MutableStateFlow(repo.prefsStore.loadLensPresets())
    val lensPresets: StateFlow<List<String>> = _lensPresets.asStateFlow()

    private val _darkroomRecipes = MutableStateFlow(repo.prefsStore.loadDarkroomRecipes())
    val darkroomRecipes: StateFlow<List<SavedDarkroomRecipe>> = _darkroomRecipes.asStateFlow()

    private var watermarkRenderJob: Job? = null
    private var fullscreenHdJob: Job? = null
    private val studioEditRevision = AtomicLong(0L)
    private val spektraInitMutex = Mutex()
    private val spektraSessionMutex = Mutex()
    private val spektraSessionHandle = AtomicLong(0L)
    @Volatile private var spektraSessionSourceKey: String = ""
    @Volatile private var lastAppliedSpektraParams: SpektraDarkroomParams? = null
    @Volatile private var spektraHasRenderedLive: Boolean = false
    private var autoExposureBeforeSceneLat: Boolean = true
    private var manualEvBeforeSceneLat: Float = 0f
    private val bulbActionInFlight = AtomicBoolean(false)
    private val bulbFinishedOnce = AtomicBoolean(false)
    private var cachedUnCroppedPreToneBitmap: Bitmap? = null
    // Fast pre-tone cropped cache so dragging PS Color Grading / Watermark sliders runs in ~20ms without re-running Vulkan!
    private var cachedPreToneKey: String = ""
    private var cachedPreToneBitmap: Bitmap? = null
    private var cachedCroppedOrigKey: String = ""
    private var cachedCroppedOrigBitmap: Bitmap? = null

    init {
        // Purge any leftover temporary RAW files from prior sessions (even after force-swipe kill)
        viewModelScope.launch(Dispatchers.IO) {
            cleanRawStudioCache(keepFilePath = null)
            _cacheSizeMb.value = computeTotalCacheSizeMb()
        }
        viewModelScope.launch(Dispatchers.Default) {
            val loadedCatalog = SpektraCatalog.loadFullCatalog(getApplication())
            val savedPrefs = repo.prefsStore.loadWatermarkDefaults()
            val samplePhoto = repo.mockRepo.listPhotos(StorageSlot.SD1).first()
            val bytes = repo.mockRepo.renderMockPhotoBytes(samplePhoto, 1440, 960)
            val decOpts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB) }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)
            if (bmp != null) {
                val cfg = WatermarkConfig.fromExif(samplePhoto.exif ?: PhotoExif(), savedPrefs)
                _watermarkState.update {
                    it.copy(
                        allFilmStocks = loadedCatalog,
                        sourceBitmap = bmp,
                        sourceRawPath = null,
                        isRawSource = false,
                        sourceFileName = samplePhoto.file,
                        config = cfg
                    )
                }
                triggerWatermarkPreview(0L)
            }
        }
    }

    fun selectTab(tab: AppTab) {
        _activeTab.value = tab
        if (tab == AppTab.REMOTE && _cameraInfo.value.connected && !_liveViewActive.value) {
            startLiveView()
        } else if (tab != AppTab.REMOTE && _liveViewActive.value) {
            stopLiveView()
        }
        if (tab == AppTab.GALLERY && _cameraInfo.value.connected) {
            triggerSilentPhotoSync()
        } else if (tab == AppTab.SYNC) {
            viewModelScope.launch(Dispatchers.IO) { refreshCacheSize() }
            repo.wifiBinder.refreshLinkTelemetry()
        }
    }

    fun consumeToast() { _toastMessage.value = null }
    fun showToast(msg: String) { _toastMessage.value = msg }

    // ---------------------------------------------------------
    // Protocol Debug Logger & Personal Config Backup / Restore
    // ---------------------------------------------------------
    fun toggleApiLogging(enabled: Boolean) {
        ApiDebugLogger.setEnabled(enabled)
        showToast(if (enabled) "K-1 通信抓包日志已开启（最多保留 30 条）" else "已关闭通信抓包日志")
    }

    fun clearApiLogs() {
        ApiDebugLogger.clear()
        showToast("已清空通信日志")
    }

    fun getApiLogTextForCopy(): String = ApiDebugLogger.formatAllForCopy()

    fun exportConfigBackup(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = repo.prefsStore.exportFullBackupJson(repo.favoriteStore.getStarredIds())
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                } ?: error("无法写入目标文件")
                showToast("个人配置备份已导出（含星标、镜头预设与暗房配方）")
            } catch (e: Exception) {
                showToast("导出配置失败: ${e.localizedMessage}")
            }
        }
    }

    fun importConfigBackup(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val text = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("无法读取备份文件")
                repo.prefsStore.importFullBackupJson(text).onSuccess { restoredStars ->
                    repo.favoriteStore.setStarredIds(restoredStars)
                    _galleryColumns.value = repo.prefsStore.loadGalleryColumns()
                    _pairRawJpg.value = repo.prefsStore.loadPairRawJpg()
                    _volumeShutterEnabled.value = repo.prefsStore.loadVolumeShutterEnabled()
                    _cameraWifiPassword.value = repo.prefsStore.loadCameraWifiPassword()
                    _lensPresets.value = repo.prefsStore.loadLensPresets()
                    _manualLensFocalMap.value = repo.prefsStore.loadManualLensFocalMap()
                    _darkroomRecipes.value = repo.prefsStore.loadDarkroomRecipes()
                    val wmDefaults = repo.prefsStore.loadWatermarkDefaults()
                    _watermarkState.update { st ->
                        st.copy(
                            config = st.config.copy(
                                watermarkEnabled = wmDefaults.watermarkEnabled,
                                style = wmDefaults.style,
                                accentColor = wmDefaults.accentColor,
                                signature = wmDefaults.signature,
                                copyrightNotice = wmDefaults.copyrightNotice,
                                showDateTime = wmDefaults.showDateTime,
                                showLensName = wmDefaults.showLensName,
                                showOverlaySignature = wmDefaults.showOverlaySignature,
                                showVintageDateImprint = wmDefaults.showVintageDateImprint,
                                highQualityExport = wmDefaults.highQualityExport
                            ),
                            selectedLutId = repo.prefsStore.loadSelectedLutId(),
                            lutIntensity = repo.prefsStore.loadLutIntensity()
                        )
                    }
                    _rawPhotos.update { list -> list.map { p -> p.copy(isStarred = restoredStars.contains(p.uniqueId)) } }
                    recomputeDisplayPhotos()
                    triggerWatermarkPreview(0L)
                    showToast("已恢复全部个人配置、镜头预设与暗房配方")
                }.onFailure { err ->
                    showToast("导入配置失败: ${err.localizedMessage}")
                }
            } catch (e: Exception) {
                showToast("读取配置失败: ${e.localizedMessage}")
            }
        }
    }

    // ---------------------------------------------------------
    // Connection, Foreground Auto-Reconnect & Restore 5G
    // ---------------------------------------------------------
    fun onAppBackgrounded() {
        if (_liveViewActive.value) {
            resumeLiveViewOnForeground = true
            stopLiveView()
        } else {
            resumeLiveViewOnForeground = false
        }
        val busy = _hasActiveTransfer.value ||
            backgroundRawUpgradeJob?.isActive == true ||
            _bulbState.value.running ||
            _intervalState.value.running ||
            _aebState.value.running ||
            _watermarkState.value.batchProgress != null
        if (!busy && !_tetherEnabled.value) {
            stopCameraSyncWatcher(disableTether = false)
        }
    }

    fun onAppForegrounded() {
        if (_cameraInfo.value.connected) {
            if (resumeLiveViewOnForeground && _activeTab.value == AppTab.REMOTE) {
                resumeLiveViewOnForeground = false
                startLiveView()
            }
            if (!_isMockMode.value && cameraPhotoPollJob?.isActive != true) {
                startCameraSyncWatcher()
            }
            return
        }
        if (_isMockMode.value || _cameraInfo.value.connected || _isConnecting.value || userManuallyDisconnected) return
        viewModelScope.launch {
            repo.connectAndFetchStatus(fastProbe = true).onSuccess { (info, params) ->
                _cameraInfo.value = info
                _shootingParams.value = params
                showToast("已自动重新连接 ${info.model}")
                resetPhotoSyncBaseline()
                syncPhotosFromCamera(silent = true)
                startCameraSyncWatcher()
            }
        }
    }

    private fun stopAllRemoteShooting() {
        afJob?.cancel(); afJob = null
        aebJob?.cancel(); aebJob = null
        intervalJob?.cancel(); intervalJob = null
        bulbJob?.cancel(); bulbJob = null
        bulbFinishedOnce.set(true)
        bulbActionInFlight.set(false)
        _aebState.update { it.copy(running = false, currentEvLabel = "") }
        _intervalState.update { it.copy(running = false, nextShotCountdown = 0) }
        _bulbState.update { it.copy(running = false) }
        _touchFocusHud.value = TouchFocusHudState()
    }

    private fun stopAllCameraTransfersForDisconnect() {
        transferWorkerJob?.cancel(); transferWorkerJob = null
        transferSaveJobs.forEach { it.cancel() }
        transferSaveJobs.clear()
        backgroundRawUpgradeJob?.cancel(); backgroundRawUpgradeJob = null
        batchWatermarkJob?.cancel(); batchWatermarkJob = null
        darkroomRawPriorityCount.set(0)
        _transferTasks.update { list ->
            list.map {
                if (it.status == TransferStatus.QUEUED || it.status == TransferStatus.DOWNLOADING) {
                    it.copy(status = TransferStatus.CANCELLED)
                } else it
            }
        }
        _watermarkState.update {
            it.copy(
                pendingRawPhoto = null,
                backgroundRawProgress = null,
                backgroundRawSpeedText = "",
                batchProgress = null
            )
        }
        exitExclusiveTransferMode(forceReset = true)
    }

    fun toggleMockMode(enabled: Boolean) {
        _isConnecting.value = false
        stopLiveView()
        stopAllRemoteShooting()
        _cameraInfo.value = CameraInfo(connected = false)
        stopAllCameraTransfersForDisconnect()
        stopCameraSyncWatcher(disableTether = true)
        closePhotoDetail()
        closeCompare()
        repo.previewCache.clear()
        _previewBitmaps.value = emptyMap()
        repo.isMockMode = enabled
        _isMockMode.value = enabled
        if (enabled) {
            userManuallyDisconnected = false
            connectCamera()
        } else {
            _rawPhotos.value = emptyList()
            _displayPhotos.value = emptyList()
            _selectedPhotoIds.value = emptySet()
            _starredCount.value = 0
            showToast("已切换为真实 PENTAX K-1 模式 (192.168.0.1)")
        }
    }

    fun updateCameraWifiPassword(password: String) {
        _cameraWifiPassword.value = password
        repo.prefsStore.saveCameraWifiPassword(password)
    }

    fun smartConnectPentaxWifi() {
        if (_isConnecting.value) return
        userManuallyDisconnected = false
        if (_isMockMode.value) { connectCamera(); return }
        _isConnecting.value = true
        val pass = _cameraWifiPassword.value.trim()
        repo.wifiBinder.requestPentaxHotspot(pass) { bound ->
            viewModelScope.launch {
                if (bound) delay(600)
                connectCameraInternal()
            }
        }
    }

    fun bindCurrentWifiAndConnect() {
        if (_isConnecting.value) return
        userManuallyDisconnected = false
        if (_isMockMode.value) { connectCamera(); return }
        _isConnecting.value = true
        repo.wifiBinder.bindToCurrentWifi {
            viewModelScope.launch {
                delay(400)
                connectCameraInternal()
            }
        }
    }

    fun disconnectAndRestoreMobileNetwork() {
        userManuallyDisconnected = true
        _isConnecting.value = false
        _cameraInfo.value = CameraInfo(connected = false)
        stopLiveView()
        stopAllRemoteShooting()
        stopAllCameraTransfersForDisconnect()
        stopCameraSyncWatcher(disableTether = true)
        closePhotoDetail()
        closeCompare()
        if (_isMockMode.value) { _isMockMode.value = false; repo.isMockMode = false }
        repo.wifiBinder.releaseBinding(silent = false)
        _rawPhotos.value = emptyList()
        _displayPhotos.value = emptyList()
        _selectedPhotoIds.value = emptySet()
        showToast("已断开 K-1 路由锁定，手机 4G/5G 网络已恢复")
    }

    fun connectCamera() {
        if (_isConnecting.value) return
        _isConnecting.value = true
        viewModelScope.launch {
            connectCameraInternal()
        }
    }

    private suspend fun connectCameraInternal() {
        try {
            repo.connectAndFetchStatus()
                .onSuccess { (info, params) ->
                    _cameraInfo.value = info
                    _shootingParams.value = params
                    showToast(if (info.isMock) "已接入虚拟 PENTAX K-1 演示机身" else "已连接 ${info.model}")
                    resetPhotoSyncBaseline()
                    _isLoadingPhotos.value = true
                    try {
                        syncPhotosFromCamera(silent = false)
                    } finally {
                        _isLoadingPhotos.value = false
                    }
                    startCameraSyncWatcher()
                }
                .onFailure { err ->
                    _cameraInfo.value = CameraInfo(connected = false)
                    showToast("未检测到 K-1 (192.168.0.1): ${err.localizedMessage ?: "请先连接 PENTAX_xxxx Wi-Fi"}")
                }
        } finally {
            _isConnecting.value = false
        }
    }

    fun syncPhoneTimeToCamera() {
        if (!_cameraInfo.value.connected) { showToast("请先连接 PENTAX K-1"); return }
        viewModelScope.launch {
            repo.syncPhoneTime()
                .onSuccess { showToast("已同步时间至 K-1：$it") }
                .onFailure { showToast("时间同步失败: ${it.localizedMessage}") }
        }
    }

    private fun rawStudioCacheDir(): File = File(getApplication<Application>().cacheDir, "raw_studio")

    private fun cleanRawStudioCache(keepFilePath: String? = null) {
        try {
            val dir = rawStudioCacheDir()
            if (!dir.exists()) return
            val keepCanonical = keepFilePath?.let { runCatching { File(it).canonicalPath }.getOrNull() }
            dir.listFiles()?.forEach { f ->
                val fCanonical = runCatching { f.canonicalPath }.getOrNull()
                if (keepCanonical == null || fCanonical != keepCanonical) {
                    f.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    fun clearThumbnailCache() {
        repo.thumbCache.clearAll()
        repo.previewCache.clear()
        _thumbnails.value = emptyMap()
        _previewBitmaps.value = emptyMap()
        val activeRaw = _watermarkState.value.sourceRawPath
        val keepingActive = _watermarkState.value.isRawSource && !activeRaw.isNullOrBlank()
        cleanRawStudioCache(keepFilePath = if (keepingActive) activeRaw else null)
        try { File(getApplication<Application>().cacheDir, "shared").listFiles()?.forEach { it.delete() } } catch (_: Exception) {}
        _cacheSizeMb.value = computeTotalCacheSizeMb()
        showToast(
            if (keepingActive) "已清理缩略图与历史 RAW 缓存（当前编辑中的 RAW 将在切换/退出后自动清理）"
            else "已清空全部缩略图与临时 RAW 缓存"
        )
    }

    private fun computeTotalCacheSizeMb(): Float {
        val thumbMb = repo.thumbCache.cacheSizeMb()
        val rawBytes = rawStudioCacheDir().listFiles()?.sumOf { it.length() } ?: 0L
        val sharedBytes = File(getApplication<Application>().cacheDir, "shared").listFiles()?.sumOf { it.length() } ?: 0L
        return thumbMb + (rawBytes + sharedBytes) / (1024f * 1024f)
    }

    fun refreshCacheSize() {
        _cacheSizeMb.value = computeTotalCacheSizeMb()
    }

    fun cacheSizeMb(): Float {
        val v = computeTotalCacheSizeMb()
        _cacheSizeMb.value = v
        return v
    }

    // ---------------------------------------------------------
    // Gallery & Split-Screen Photo Compare
    // ---------------------------------------------------------
    fun cycleGalleryColumns() {
        val next = when (_galleryColumns.value) { 2 -> 3; 3 -> 4; else -> 2 }
        _galleryColumns.value = next
        repo.prefsStore.saveGalleryColumns(next)
    }

    fun togglePairRawJpg() {
        val next = !_pairRawJpg.value
        _pairRawJpg.value = next
        repo.prefsStore.savePairRawJpg(next)
        recomputeDisplayPhotos()
        showToast(if (next) "已开启 RAW+JPG 同名合并显示" else "已展开显示所有独立文件")
    }

    fun toggleStarredOnlyFilter() {
        _starredOnlyFilter.value = !_starredOnlyFilter.value
        recomputeDisplayPhotos()
    }

    fun toggleUndownloadedOnlyFilter() {
        _undownloadedOnlyFilter.value = !_undownloadedOnlyFilter.value
        recomputeDisplayPhotos()
    }

    fun togglePhotoStar(photo: CameraPhoto) {
        val nowStarred = repo.favoriteStore.toggleStar(photo.uniqueId)
        val companionId = photo.companionRaw?.uniqueId
        fun matchPhoto(p: CameraPhoto): Boolean =
            p.uniqueId == photo.uniqueId || (companionId != null && p.uniqueId == companionId) ||
                (p.companionRaw != null && (p.companionRaw.uniqueId == photo.uniqueId || p.companionRaw.uniqueId == companionId))

        _rawPhotos.update { list ->
            list.map { p -> if (matchPhoto(p)) p.copy(isStarred = nowStarred) else p }
        }
        _detailPhotos.update { list ->
            list.map { p -> if (matchPhoto(p)) p.copy(isStarred = nowStarred) else p }
        }
        _comparePhotos.update { pair ->
            pair?.let { (a, b) ->
                (if (matchPhoto(a)) a.copy(isStarred = nowStarred) else a) to
                    (if (matchPhoto(b)) b.copy(isStarred = nowStarred) else b)
            }
        }
        recomputeDisplayPhotos()
    }

    fun switchStorageSlot(slotFilter: GallerySlotFilter) {
        if (_activeSlot.value == slotFilter) return
        _activeSlot.value = slotFilter
        _selectedPhotoIds.value = emptySet()
        recomputeDisplayPhotos()
    }

    fun setFormatFilter(filter: PhotoFormatFilter) {
        _formatFilter.value = filter
        recomputeDisplayPhotos()
    }

    private fun resetPhotoSyncBaseline() {
        syncCoordinator.reset()
    }

    fun refreshPhotos() {
        if (!_cameraInfo.value.connected) return
        viewModelScope.launch {
            _isLoadingPhotos.value = true
            syncPhotosFromCamera(silent = false)
            _isLoadingPhotos.value = false
        }
    }

    private fun triggerSilentPhotoSync() {
        if (!_cameraInfo.value.connected) return
        viewModelScope.launch {
            syncPhotosFromCamera(silent = true)
        }
    }

    /**
     * Schedules fast photo sync probes right after a remote shutter / AEB / Bulb / WS storage event
     * so 36MP JPG/RAW files show up in Gallery and trigger Tether immediately after K-1 finishes writing.
     */
    private fun scheduleFastPhotoSync(delaysMs: List<Long> = listOf(1000L, 2600L)) {
        if (!_cameraInfo.value.connected) return
        postShotSyncJob?.cancel()
        postShotSyncJob = viewModelScope.launch {
            for (d in delaysMs) {
                delay(d)
                if (!isActive || !_cameraInfo.value.connected) break
                val foundNew = syncPhotosFromCamera(silent = true)
                // If Tether is OFF and we already got the shot on the first probe, still allow second probe
                // in case RAW+JPG second file finishes writing slightly later.
                if (foundNew && !_pairRawJpg.value && !_tetherEnabled.value) break
            }
        }
    }

    private suspend fun syncPhotosFromCamera(silent: Boolean): Boolean {
        if (!_cameraInfo.value.connected || isSyncingPhotos) return false
        isSyncingPhotos = true
        return try {
            val fallbackBySlot = _rawPhotos.value.groupBy { it.slot }
            val res = repo.listAllPhotos(silentLog = silent, fallbackBySlot = fallbackBySlot)
            var hasNew = false
            res.onSuccess { freshList ->
                hasNew = applySyncedPhotoList(freshList, allowTetherTrigger = true)
            }.onFailure { err ->
                if (!silent) showToast("读取 SD1/SD2 照片失败: ${err.localizedMessage}")
            }
            hasNew
        } finally {
            isSyncingPhotos = false
        }
    }

    /**
     * Merges fresh SD1/SD2 photo list into UI state without flickering or losing cached EXIF,
     * detects brand-new shots (from EITHER remote shutter OR physical camera shutter),
     * pre-fetches their thumbnails for instant Gallery preview, and auto-triggers Tether when enabled!
     */
    private fun applySyncedPhotoList(freshList: List<CameraPhoto>, allowTetherTrigger: Boolean): Boolean {
        val result = syncCoordinator.mergeFreshList(_rawPhotos.value, freshList)
        if (result.listChanged) {
            _rawPhotos.value = result.mergedPhotos
            recomputeDisplayPhotos()
        }
        val newlyCaptured = result.newlyCaptured
        if (newlyCaptured.isEmpty()) return false

        newlyCaptured.take(6).forEach { photo -> requestThumbnail(photo) }
        val newestForPreview = newlyCaptured.firstOrNull { !it.isRaw } ?: newlyCaptured.first()
        viewModelScope.launch {
            repo.loadPreviewWithExif(newestForPreview).onSuccess { (bmp, exif) ->
                putPreviewLru(newestForPreview.uniqueId, bmp)
                _photoExifMap.update { it + (newestForPreview.uniqueId to mergeExif(it[newestForPreview.uniqueId], exif)) }
            }
        }

        if (allowTetherTrigger && _tetherEnabled.value) {
            handleTetherAutoDownload(newlyCaptured)
        } else if (_activeTab.value == AppTab.GALLERY) {
            val count = newlyCaptured.groupBy { "${it.dateGroup}/${it.baseName}" }.size
            showToast("图库已同步 $count 张新拍摄照片")
        }
        return true
    }

    private fun handleTetherAutoDownload(newPhotos: List<CameraPhoto>) {
        val toDownload = syncCoordinator.selectDeduplicatedTetherTargets(newPhotos)
        if (toDownload.isNotEmpty()) {
            enqueueDownload(toDownload, DownloadQuality.VIEW, silentToast = true, clearSelection = false)
            val label = if (toDownload.size == 1) toDownload.first().file else "${toDownload.size} 张新照片"
            showToast("拍完即传：已自动同步 $label 至手机")
        }
    }

    private fun buildPairedPhotoList(source: List<CameraPhoto>): List<CameraPhoto> {
        val byBaseKey = LinkedHashMap<String, MutableList<CameraPhoto>>()
        for (p in source) {
            val stableDate = p.dateGroup.replace(Regex("""^\d{4}年"""), "")
            val key = "$stableDate/${p.baseName}"
            byBaseKey.getOrPut(key) { mutableListOf() }.add(p)
        }
        return byBaseKey.values.map { group ->
            val jpg = group.firstOrNull { !it.isRaw }
            val raw = group.firstOrNull { it.isRaw }
            when {
                jpg != null && raw != null -> jpg.copy(
                    companionRaw = raw,
                    isDownloaded = jpg.isDownloaded || raw.isDownloaded,
                    isStarred = jpg.isStarred || raw.isStarred,
                    sortKey = maxOf(jpg.sortKey, raw.sortKey)
                )
                jpg != null -> jpg
                else -> group.first()
            }
        }.sortedByDescending { it.sortKey }
    }

    private fun recomputeDisplayPhotos() {
        val allSorted = _rawPhotos.value.sortedByDescending { it.sortKey }
        _studioPickerPhotos.value = buildPairedPhotoList(allSorted)

        val slotFilter = _activeSlot.value
        val rawList = when (slotFilter) {
            GallerySlotFilter.ALL -> allSorted
            GallerySlotFilter.SD1 -> allSorted.filter { it.slot == StorageSlot.SD1 }
            GallerySlotFilter.SD2 -> allSorted.filter { it.slot == StorageSlot.SD2 }
        }

        val filter = _formatFilter.value
        val paired = _pairRawJpg.value
        val starredOnly = _starredOnlyFilter.value

        val mergedList = if (paired && filter == PhotoFormatFilter.ALL) {
            buildPairedPhotoList(rawList)
        } else {
            when (filter) {
                PhotoFormatFilter.ALL -> rawList
                PhotoFormatFilter.JPG -> rawList.filter { !it.isRaw }
                PhotoFormatFilter.RAW -> rawList.filter { it.isRaw }
            }
        }

        val undownloadedOnly = _undownloadedOnlyFilter.value
        _starredCount.value = mergedList.count { it.isStarred }
        _undownloadedCount.value = mergedList.count { !it.isDownloaded }
        val afterStar = if (starredOnly) mergedList.filter { it.isStarred } else mergedList
        val finalDisplay = if (undownloadedOnly) afterStar.filter { !it.isDownloaded } else afterStar
        _displayPhotos.value = finalDisplay
        val visibleIds = finalDisplay.mapTo(HashSet(finalDisplay.size)) { it.uniqueId }
        _selectedPhotoIds.update { sel ->
            if (sel.isEmpty() || sel.all { visibleIds.contains(it) }) sel
            else sel.filterTo(LinkedHashSet()) { visibleIds.contains(it) }
        }
    }

    private fun putThumbnailLru(id: String, bmp: Bitmap) {
        _thumbnails.update { cur ->
            val next = LinkedHashMap<String, Bitmap>(cur.size + 1)
            for ((k, v) in cur) {
                if (k != id) next[k] = v
            }
            next[id] = bmp
            while (next.size > 320) {
                val oldestKey = next.keys.firstOrNull() ?: break
                next.remove(oldestKey)
            }
            next
        }
    }

    private fun putPreviewLru(id: String, bmp: Bitmap) {
        _previewBitmaps.update { cur ->
            val next = LinkedHashMap<String, Bitmap>(cur.size + 1)
            for ((k, v) in cur) {
                if (k != id) next[k] = v
            }
            next[id] = bmp
            while (next.size > 12) {
                val oldestKey = next.keys.firstOrNull() ?: break
                next.remove(oldestKey)
            }
            next
        }
    }

    fun requestThumbnail(photo: CameraPhoto) {
        val id = photo.uniqueId
        if (_thumbnails.value.containsKey(id)) return
        synchronized(inFlightThumbIds) {
            if (!inFlightThumbIds.add(id)) return
        }
        viewModelScope.launch {
            try {
                // During active high-speed photo transfers, only serve from instant local disk/RAM cache
                // so thumbnail HTTP GETs never compete with K-1's single-core Wi-Fi & SD card bus!
                if (_hasActiveTransfer.value) {
                    val cached = repo.getCachedThumbnail(photo)
                    if (cached != null) putThumbnailLru(id, cached)
                    return@launch
                }
                thumbnailSemaphore.withPermit {
                    if (_hasActiveTransfer.value) return@withPermit
                    val bmp = repo.loadThumbnail(photo)
                    if (bmp != null) putThumbnailLru(id, bmp)
                }
            } finally {
                synchronized(inFlightThumbIds) { inFlightThumbIds.remove(id) }
            }
        }
    }

    fun togglePhotoSelection(photo: CameraPhoto) {
        _selectedPhotoIds.update { cur ->
            if (cur.contains(photo.uniqueId)) cur - photo.uniqueId else cur + photo.uniqueId
        }
    }

    fun selectAllVisible() { _selectedPhotoIds.value = _displayPhotos.value.map { it.uniqueId }.toSet() }
    fun clearSelection() { _selectedPhotoIds.value = emptySet() }

    fun openCompareSelected() {
        val ids = _selectedPhotoIds.value
        val chosen = _displayPhotos.value.filter { ids.contains(it.uniqueId) }
        if (chosen.size != 2) {
            showToast("请在图库中正好勾选 2 张照片进行同步放大对比")
            return
        }
        val (first, second) = chosen[0] to chosen[1]
        _comparePhotos.value = first to second
        loadPreviewAndMetadata(first, computeHistogram = false)
        loadPreviewAndMetadata(second, computeHistogram = false)
    }

    fun closeCompare() {
        _comparePhotos.value = null
    }

    fun generateCinemaTriptychFromSelected() {
        val ids = _selectedPhotoIds.value
        val chosen = _displayPhotos.value.filter { ids.contains(it.uniqueId) }.take(4)
        if (chosen.size < 2) {
            showToast("请在图库勾选 2～4 张照片生成电影多格拼图")
            return
        }
        if (_isGeneratingCollage.value) return
        viewModelScope.launch {
            _isGeneratingCollage.value = true
            showToast("正在拉取 ${chosen.size} 张照片生成 2.35:1 电影拼图...")
            val loaded = mutableListOf<Bitmap>()
            for (p in chosen) {
                val bmp = _previewBitmaps.value[p.uniqueId] ?: repo.loadPreviewWithExif(p).getOrNull()?.first
                if (bmp != null) loaded += bmp
            }
            if (loaded.size < 2) {
                _isGeneratingCollage.value = false
                showToast("未能加载足够照片用于拼图，请检查相机连接")
                return@launch
            }
            val cfg = _watermarkState.value.config
            val title = if (cfg.signature.isNotBlank()) "PENTAX K-1 · ${cfg.signature.uppercase()}" else "PENTAX K-1 · CINEMA STORY"
            val resultBmp = PhotoCollageGenerator.renderCinemaTriptych(loaded, titleText = title)
            val outName = "PENTAX_TRIPTYCH_${System.currentTimeMillis() % 100000}.jpg"
            val saveRes = withContext(Dispatchers.IO) {
                MediaStoreSaver.saveBitmapAsJpeg(
                    context = getApplication(),
                    bitmap = resultBmp,
                    fileName = outName,
                    quality = 96,
                    subFolder = "PentaxK1_Collage",
                    artist = cfg.signature,
                    copyright = cfg.copyrightNotice
                )
            }
            resultBmp.recycle()
            _selectedPhotoIds.value = emptySet()
            _isGeneratingCollage.value = false
            saveRes.onSuccess { path -> showToast("电影拼图已保存至：$path") }
                .onFailure { err -> showToast("拼图保存失败: ${err.localizedMessage}") }
        }
    }

    fun generateContactSheetFromSelected() {
        val ids = _selectedPhotoIds.value
        val chosen = _displayPhotos.value.filter { ids.contains(it.uniqueId) }.take(24)
        if (chosen.size < 2) {
            showToast("请至少勾选 2 张照片（最多 24 张）生成暗房接触印相表")
            return
        }
        if (_isGeneratingCollage.value) return
        viewModelScope.launch {
            _isGeneratingCollage.value = true
            showToast("正在制作 ${chosen.size} 张暗房接触印相表...")
            val loaded = mutableListOf<Bitmap>()
            val names = mutableListOf<String>()
            for (p in chosen) {
                val bmp = _previewBitmaps.value[p.uniqueId]
                    ?: repo.loadPreviewWithExif(p).getOrNull()?.first
                    ?: _thumbnails.value[p.uniqueId]
                if (bmp != null) {
                    loaded += bmp
                    names += p.file
                }
            }
            if (loaded.size < 2) {
                _isGeneratingCollage.value = false
                showToast("未能加载足够照片用于接触印相表")
                return@launch
            }
            val cfg = _watermarkState.value.config
            val filmName = SpektraCatalog.findFilm(_watermarkState.value.spektraParams.filmStockId).shortName.uppercase()
            val resultBmp = PhotoCollageGenerator.renderContactSheet(
                photos = loaded,
                rollLabel = "PENTAX K-1 · $filmName · CONTACT SHEET",
                fileNames = names
            )
            val outName = "PENTAX_CONTACT_${System.currentTimeMillis() % 100000}.jpg"
            val saveRes = withContext(Dispatchers.IO) {
                MediaStoreSaver.saveBitmapAsJpeg(
                    context = getApplication(),
                    bitmap = resultBmp,
                    fileName = outName,
                    quality = 96,
                    subFolder = "PentaxK1_Collage",
                    artist = cfg.signature,
                    copyright = cfg.copyrightNotice
                )
            }
            resultBmp.recycle()
            _selectedPhotoIds.value = emptySet()
            _isGeneratingCollage.value = false
            saveRes.onSuccess { path -> showToast("暗房接触印相表已保存至：$path") }
                .onFailure { err -> showToast("接触印相表保存失败: ${err.localizedMessage}") }
        }
    }

    // ---------------------------------------------------------
    // Full-Screen Photo Detail Overlay
    // ---------------------------------------------------------
    fun openPhotoDetail(photo: CameraPhoto) {
        val list = _displayPhotos.value
        val idx = list.indexOfFirst { it.uniqueId == photo.uniqueId }.coerceAtLeast(0)
        _detailPhotos.value = list.ifEmpty { listOf(photo) }
        _detailStartIndex.value = idx
        _detailOpen.value = true
        onDetailPageActive(idx)
    }

    fun closePhotoDetail() { _detailOpen.value = false }

    fun onDetailPageActive(index: Int) {
        val list = _detailPhotos.value
        if (index !in list.indices) return
        loadPreviewAndMetadata(list[index], computeHistogram = true)
        if (index + 1 in list.indices) loadPreviewAndMetadata(list[index + 1], computeHistogram = false)
        if (index - 1 in list.indices) loadPreviewAndMetadata(list[index - 1], computeHistogram = false)
    }

    private fun loadPreviewAndMetadata(photo: CameraPhoto, computeHistogram: Boolean) {
        val id = photo.uniqueId
        val cached = repo.getCachedPreview(photo)
        if (cached != null && !_previewBitmaps.value.containsKey(id)) {
            putPreviewLru(id, cached)
        }
        if (_previewBitmaps.value.containsKey(id)) {
            if (computeHistogram && !_photoHistogramMap.value.containsKey(id)) {
                val bmp = _previewBitmaps.value[id] ?: return
                viewModelScope.launch {
                    val hist = HistogramCalculator.compute(bmp)
                    _photoHistogramMap.update { it + (id to hist) }
                }
            }
            if (!_photoExifMap.value.containsKey(id)) {
                viewModelScope.launch {
                    val exif = enrichExifWithManualLens(repo.fetchPhotoExif(photo))
                    _photoExifMap.update { it + (id to exif) }
                }
            }
            return
        }
        if (_loadingPreviewIds.value.contains(id)) return
        _loadingPreviewIds.update { it + id }

        viewModelScope.launch {
            val apiJob = launch {
                val apiExif = enrichExifWithManualLens(repo.fetchPhotoExif(photo))
                _photoExifMap.update { map -> map + (id to mergeExif(map[id], apiExif)) }
                if (apiExif.dateTime.isNotBlank()) {
                    val refinedKey = CameraPhoto.computeChronologicalSortKey(photo.dir, photo.file, apiExif.dateTime)
                    val refinedGroup = CameraPhoto.formatUnifiedDateGroup(photo.dir, apiExif.dateTime)
                    _rawPhotos.update { list ->
                        list.map { p ->
                            if (p.uniqueId == id) p.copy(sortKey = refinedKey, dateGroup = refinedGroup, exif = apiExif) else p
                        }
                    }
                }
            }
            repo.loadPreviewWithExif(photo)
                .onSuccess { (bmp, fileExif) ->
                    putPreviewLru(id, bmp)
                    if (fileExif != null) {
                        _photoExifMap.update { map -> map + (id to mergeExif(fileExif, map[id])) }
                    }
                    if (computeHistogram) {
                        val hist = HistogramCalculator.compute(bmp)
                        _photoHistogramMap.update { it + (id to hist) }
                    }
                }
            apiJob.join()
            _loadingPreviewIds.update { it - id }
        }
    }

    private fun mergeExif(primary: PhotoExif?, fallback: PhotoExif?): PhotoExif {
        if (primary == null) return fallback ?: PhotoExif()
        if (fallback == null) return primary
        return PhotoExif(
            cameraModel = primary.cameraModel.ifBlank { fallback.cameraModel },
            lensModel = primary.lensModel.ifBlank { fallback.lensModel },
            focalLength = primary.focalLength.ifBlank { fallback.focalLength },
            aperture = primary.aperture.ifBlank { fallback.aperture },
            shutterSpeed = primary.shutterSpeed.ifBlank { fallback.shutterSpeed },
            iso = primary.iso.ifBlank { fallback.iso },
            exposureComp = primary.exposureComp.ifBlank { fallback.exposureComp },
            dateTime = primary.dateTime.ifBlank { fallback.dateTime },
            width = if (primary.width > 0) primary.width else fallback.width,
            height = if (primary.height > 0) primary.height else fallback.height
        )
    }

    fun downloadSingleFromDetail(photo: CameraPhoto, quality: DownloadQuality) {
        val targetPhoto = if (quality == DownloadQuality.RAW && photo.companionRaw != null) photo.companionRaw else photo
        val effectiveQuality = if (targetPhoto.isRaw && quality == DownloadQuality.FULL_JPG) DownloadQuality.RAW else quality
        enqueueDownload(listOf(targetPhoto), effectiveQuality, silentToast = true, clearSelection = false)
    }

    fun sharePhotoFromDetail(photo: CameraPhoto) {
        viewModelScope.launch {
            val bmp = _previewBitmaps.value[photo.uniqueId] ?: repo.loadPreviewWithExif(photo).getOrNull()?.first
            if (bmp == null) { showToast("照片尚未加载完成，请稍后重试"); return@launch }
            val exif = _photoExifMap.value[photo.uniqueId] ?: photo.exif
            PhotoShareHelper.shareBitmap(getApplication(), bmp, "${photo.baseName}_K1.jpg", exifToEmbed = exif)
                .onFailure { showToast("调用系统分享失败: ${it.localizedMessage}") }
        }
    }

    fun sendPhotoToWatermarkStudio(photo: CameraPhoto) {
        closePhotoDetail()
        closeCompare()
        _activeTab.value = AppTab.WATERMARK
        viewModelScope.launch {
            _watermarkState.update { it.copy(isRendering = true) }
            val existingBmp = _previewBitmaps.value[photo.uniqueId]
            val existingExif = _photoExifMap.value[photo.uniqueId]
            val pair = if (existingBmp != null) {
                existingBmp to (existingExif ?: repo.fetchPhotoExif(photo))
            } else {
                val res = repo.loadPreviewWithExif(photo).getOrNull()
                res?.first to mergeExif(res?.second, existingExif ?: repo.fetchPhotoExif(photo))
            }
            val bmp = pair.first
            val exif = pair.second
            if (bmp != null) {
                backgroundRawUpgradeJob?.cancel(); backgroundRawUpgradeJob = null
                clearStudioHistory()
                releaseSpektraSession()
                val nextCfg = WatermarkConfig.fromExif(enrichExifWithManualLens(exif), _watermarkState.value.config)
                _watermarkState.update {
                    it.copy(
                        sourceBitmap = bmp,
                        sourceCameraPhoto = photo,
                        sourceRawPath = null,
                        isRawSource = false,
                        unCroppedGradedBitmap = bmp,
                        croppedOriginalBitmap = null,
                        gradedNoWatermarkBitmap = null,
                        clippingPreviewBitmap = null,
                        pendingRawPhoto = null,
                        backgroundRawProgress = null,
                        backgroundRawSpeedText = "",
                        fullscreenHighResBitmap = null,
                        fullscreenHighResNoWmBitmap = null,
                        sourceFileName = photo.file,
                        config = nextCfg,
                        cropConfig = CropStraightenConfig(),
                        postTone = it.postTone.copy(localMasks = emptyList()),
                        selectedLocalMaskId = null,
                        wbEyedropperActive = false,
                        spektraParams = it.spektraParams.copy(
                            rawCustomWb = false,
                            autoExposure = true,
                            exposureCompEv = 0f,
                            cFilterNeutral = null,
                            mFilterNeutral = null,
                            yFilterNeutral = null,
                            sceneLatitudeActive = false,
                            sceneLatitudeDeltaJson = null
                        ),
                        spektraLatitude = null
                    )
                }
                triggerWatermarkPreview(0L)
            } else {
                _watermarkState.update { it.copy(isRendering = false) }
                showToast("无法加载该照片用于后期编辑")
            }
        }
    }

    fun cancelBackgroundRawUpgrade() {
        backgroundRawUpgradeJob?.cancel()
        backgroundRawUpgradeJob = null
        _watermarkState.update {
            it.copy(
                pendingRawPhoto = null,
                backgroundRawProgress = null,
                backgroundRawSpeedText = ""
            )
        }
        showToast("已取消后台 RAW 升级，继续基于代理图编辑")
    }

    private fun rawCacheFileName(rawPhoto: CameraPhoto): String =
        "${rawPhoto.slot.apiName}_${rawPhoto.dir}_${rawPhoto.file}".replace(Regex("[^a-zA-Z0-9._-]"), "_")

    /**
     * Checks whether the requested K-1 RAW file already exists locally (either in session `raw_studio` cache
     * or previously downloaded into public `Download/PentaxK1_RAW/`) for 0-second instant darkroom opening!
     */
    private suspend fun findExistingLocalRawFile(rawPhoto: CameraPhoto): File? = withContext(Dispatchers.IO) {
        val studioDir = rawStudioCacheDir().apply { mkdirs() }
        val cacheName = rawCacheFileName(rawPhoto)
        val cached = File(studioDir, cacheName)
        if (cached.exists() && cached.length() > 1_000_000L) {
            cached.setLastModified(System.currentTimeMillis())
            return@withContext cached
        }
        val rawFileName = rawPhoto.file
        val ctx = getApplication<Application>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val proj = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.SIZE)
                val sel = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
                ctx.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    proj,
                    sel,
                    arrayOf(rawFileName),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idCol = cursor.getColumnIndex(MediaStore.Downloads._ID)
                        val sizeCol = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                        val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                        if (idCol >= 0 && size > 1_000_000L) {
                            val id = cursor.getLong(idCol)
                            val uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                            trimRawStudioSessionCache(keepCount = 2)
                            val tmp = File(studioDir, "$cacheName.copy")
                            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                                FileOutputStream(tmp).use { fos -> ins.copyTo(fos, 64 * 1024) }
                            }
                            if (tmp.exists() && tmp.length() > 1_000_000L) {
                                if (cached.exists()) cached.delete()
                                tmp.renameTo(cached)
                                return@withContext cached
                            } else {
                                tmp.delete()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        } else {
            @Suppress("DEPRECATION")
            val pubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PentaxK1_RAW")
            val pubFile = File(pubDir, rawFileName)
            if (pubFile.exists() && pubFile.length() > 1_000_000L) {
                return@withContext pubFile
            }
        }
        null
    }

    private fun trimRawStudioSessionCache(keepCount: Int = 2) {
        try {
            val dir = rawStudioCacheDir()
            if (!dir.exists()) return
            dir.listFiles()
                ?.filter { !it.name.endsWith(".part") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(keepCount)
                ?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    fun sendRawPhotoToSpektraStudio(photo: CameraPhoto) {
        val rawPhoto = photo.companionRaw ?: photo
        closePhotoDetail()
        closeCompare()
        backgroundRawUpgradeJob?.cancel()
        backgroundRawUpgradeJob = null
        _activeTab.value = AppTab.WATERMARK

        viewModelScope.launch {
            _watermarkState.update {
                it.copy(
                    colorGradeMode = ColorGradeMode.SPEKTRA_DARKROOM,
                    isRendering = true,
                    pendingRawPhoto = null,
                    backgroundRawProgress = null,
                    backgroundRawSpeedText = "",
                    spektraStatusText = "正在载入 ${rawPhoto.file}..."
                )
            }
            val exif = _photoExifMap.value[photo.uniqueId] ?: repo.fetchPhotoExif(rawPhoto)

            if (_isMockMode.value) {
                val bmp = _previewBitmaps.value[photo.uniqueId] ?: repo.loadPreviewWithExif(photo).getOrNull()?.first
                if (bmp != null) {
                    releaseSpektraSession()
                    val nextCfg = WatermarkConfig.fromExif(enrichExifWithManualLens(exif), _watermarkState.value.config)
                    _watermarkState.update {
                        it.copy(
                            sourceBitmap = bmp,
                            sourceCameraPhoto = photo,
                            sourceRawPath = null,
                            isRawSource = false,
                            unCroppedGradedBitmap = bmp,
                            croppedOriginalBitmap = null,
                            gradedNoWatermarkBitmap = null,
                        clippingPreviewBitmap = null,
                            fullscreenHighResBitmap = null,
                            fullscreenHighResNoWmBitmap = null,
                            sourceFileName = rawPhoto.file,
                            config = nextCfg,
                            cropConfig = CropStraightenConfig(),
                            postTone = it.postTone.copy(localMasks = emptyList()),
                            selectedLocalMaskId = null,
                            wbEyedropperActive = false,
                            spektraLatitude = null
                        )
                    }
                    triggerWatermarkPreview(0L)
                    showToast("演示模式已载入物理暗房（真实 K-1 连接时自动使用 14-bit PEF/DNG）")
                }
                return@launch
            }

            // 1. Instant 0-second local hit if this RAW is already in session cache or Download/PentaxK1_RAW!
            val existingLocal = findExistingLocalRawFile(rawPhoto)
            if (existingLocal != null) {
                val parsedExif = withContext(Dispatchers.IO) {
                    val head = existingLocal.inputStream().use { ins ->
                        val buf = ByteArray(262_144)
                        val n = ins.read(buf)
                        if (n > 0) buf.copyOf(n) else ByteArray(0)
                    }
                    mergeExif(PentaxExifReader.parse(head), exif)
                }
                openRawFileIntoStudio(existingLocal, rawPhoto.file, parsedExif, sourceCamPhoto = photo)
                showToast("秒开本地已缓存 14-bit RAW：${rawPhoto.file}")
                return@launch
            }

            // 2. Instant Proxy Open (0~1.5s): Grab 1600px preview from RAM cache or quick ?size=view fetch so user edits IMMEDIATELY!
            val cachedProxy = _previewBitmaps.value[photo.uniqueId] ?: repo.getCachedPreview(photo)
            val proxyResult = if (cachedProxy != null) {
                cachedProxy to exif
            } else {
                val res = repo.loadPreviewWithExif(photo).getOrNull()
                if (res != null) res.first to mergeExif(res.second, exif) else null
            }

            if (proxyResult != null) {
                val (proxyBmp, proxyExif) = proxyResult
                clearStudioHistory()
                releaseSpektraSession()
                val nextCfg = WatermarkConfig.fromExif(enrichExifWithManualLens(proxyExif), _watermarkState.value.config)
                _watermarkState.update { st ->
                    st.copy(
                        sourceBitmap = proxyBmp,
                        sourceCameraPhoto = photo,
                        sourceRawPath = null,
                        isRawSource = false,
                        pendingRawPhoto = rawPhoto,
                        backgroundRawProgress = 0f,
                        backgroundRawSpeedText = "代理图已秒开 · 后台拉取 14-bit RAW...",
                        unCroppedGradedBitmap = proxyBmp,
                        croppedOriginalBitmap = null,
                        gradedNoWatermarkBitmap = null,
                        clippingPreviewBitmap = null,
                        fullscreenHighResBitmap = null,
                        fullscreenHighResNoWmBitmap = null,
                        sourceFileName = rawPhoto.file,
                        colorGradeMode = ColorGradeMode.SPEKTRA_DARKROOM,
                        config = nextCfg,
                        cropConfig = CropStraightenConfig(),
                        postTone = st.postTone.copy(localMasks = emptyList()),
                        selectedLocalMaskId = null,
                        wbEyedropperActive = false,
                        spektraParams = st.spektraParams.copy(
                            rawCustomWb = false,
                            autoExposure = true,
                            exposureCompEv = 0f,
                            cFilterNeutral = null,
                            mFilterNeutral = null,
                            yFilterNeutral = null,
                            sceneLatitudeActive = false,
                            sceneLatitudeDeltaJson = null
                        ),
                        spektraLatitude = null
                    )
                }
                triggerWatermarkPreview(0L)
                showToast("代理图已秒开，可直接修图；14-bit 真 RAW 正在后台静默升级")
            }

            // 3. Silent Background 14-bit RAW Stream + Seamless Zero-Loss Hot-Swap (keeps ALL user edits!)
            val hadProxy = (proxyResult != null)
            backgroundRawUpgradeJob = viewModelScope.launch(Dispatchers.IO) {
                val studioDir = rawStudioCacheDir().apply { mkdirs() }
                trimRawStudioSessionCache(keepCount = 2)
                val cacheName = rawCacheFileName(rawPhoto)
                val partFile = File(studioDir, "$cacheName.part")
                val finalFile = File(studioDir, cacheName)
                val ctx = getApplication<Application>()
                darkroomRawPriorityCount.incrementAndGet()
                enterExclusiveTransferMode(
                    keepAliveTitle = "优先升级 14-bit RAW · ${rawPhoto.file}",
                    keepAliveDetail = "暗房 RAW 优先传输，图库队列已自动避让..."
                )
                val streamRes = try {
                    cameraTransferMutex.withLock {
                        val tRaw0 = System.currentTimeMillis()
                        var lastNotifyMs = tRaw0
                        val compat = _useOkHttpCompatDownload.value
                        FileOutputStream(partFile).use { fos ->
                            repo.downloadPhotoToStream(rawPhoto, DownloadQuality.RAW, fos, useOkHttpCompat = compat) { read, total ->
                                val now = System.currentTimeMillis()
                                val frac = if (total > 0L) (read.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                                val pct = (frac * 100f).toInt()
                                val sec = ((now - tRaw0).coerceAtLeast(100L)) / 1000.0
                                val mbps = (read / (1024.0 * 1024.0)) / sec
                                val speedLabel = if (mbps >= 0.1) String.format(Locale.US, "%.1f MB/s", mbps) else "${(read / sec / 1024.0).toInt()} KB/s"
                                if (now - lastNotifyMs >= 450L || pct >= 99) {
                                    lastNotifyMs = now
                                    TransferForegroundService.updateProgress(
                                        ctx,
                                        "优先升级 14-bit RAW",
                                        "${rawPhoto.file} $pct% · $speedLabel",
                                        pct,
                                        100
                                    )
                                }
                                _watermarkState.update { st ->
                                    if (hadProxy && st.pendingRawPhoto?.uniqueId != rawPhoto.uniqueId) st
                                    else st.copy(
                                        backgroundRawProgress = frac,
                                        backgroundRawSpeedText = "后台升级 14-bit RAW $pct% · $speedLabel",
                                        spektraStatusText = if (hadProxy) st.spektraStatusText else "流式拉取 RAW ${rawPhoto.file} $pct% ($speedLabel)..."
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    if (darkroomRawPriorityCount.decrementAndGet() < 0) darkroomRawPriorityCount.set(0)
                    exitExclusiveTransferMode()
                }

                if (streamRes.isSuccess) {
                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }
                    finalFile.setLastModified(System.currentTimeMillis())

                    val head = finalFile.inputStream().use { ins ->
                        val buf = ByteArray(262_144)
                        val n = ins.read(buf)
                        if (n > 0) buf.copyOf(n) else ByteArray(0)
                    }
                    val parsedExif = mergeExif(PentaxExifReader.parse(head), exif)

                    if (!hadProxy) {
                        openRawFileIntoStudio(finalFile, rawPhoto.file, parsedExif, sourceCamPhoto = photo)
                    } else {
                        val curSt = _watermarkState.value
                        if (curSt.pendingRawPhoto?.uniqueId == rawPhoto.uniqueId) {
                            upgradeProxyToRealRaw(finalFile, rawPhoto.file, parsedExif, photo)
                        }
                    }
                } else {
                    val err = streamRes.exceptionOrNull()
                    try { partFile.delete() } catch (_: Exception) {}
                    _watermarkState.update { st ->
                        if (st.pendingRawPhoto?.uniqueId == rawPhoto.uniqueId || !hadProxy) {
                            st.copy(
                                isRendering = false,
                                pendingRawPhoto = null,
                                backgroundRawProgress = null,
                                backgroundRawSpeedText = ""
                            )
                        } else st
                    }
                    showToast(if (hadProxy) "后台拉取真 RAW 中断（可继续基于代理图修图）" else "拉取 K-1 RAW 失败: ${err?.localizedMessage ?: "传输异常"}")
                }
            }
        }
    }

    /**
     * Seamlessly upgrades the currently open proxy photo to the newly downloaded 14-bit RAW
     * while preserving 100% of the user's film stock, exposure, print paper, PS color grading, crop, and watermark edits!
     */
    private suspend fun upgradeProxyToRealRaw(
        rawFile: File,
        displayName: String,
        parsedExif: PhotoExif,
        sourceCamPhoto: CameraPhoto
    ) {
        val expectedRawId = (sourceCamPhoto.companionRaw ?: sourceCamPhoto).uniqueId
        if (_watermarkState.value.pendingRawPhoto?.uniqueId != expectedRawId) return
        val (fallbackBmp, asShotWb) = withContext(Dispatchers.IO) {
            if (SpektraNativeBridge.isNativeLibraryLoaded) {
                val wbReply = SpektraNativeBridge.nativeReadRawAsShotWb(rawFile.absolutePath)
                val wbPair = SpektraNativeBridge.parseAsShotWb(wbReply)
                val preview = SpektraNativeBridge.nativeDecodeRawPreview(rawFile.absolutePath, 1600)
                preview to wbPair
            } else null to (5500f to 0f)
        }
        if (_watermarkState.value.pendingRawPhoto?.uniqueId != expectedRawId) {
            if (fallbackBmp != null && !fallbackBmp.isRecycled) fallbackBmp.recycle()
            return
        }
        releaseSpektraSession()
        val nextCfg = WatermarkConfig.fromExif(enrichExifWithManualLens(parsedExif), _watermarkState.value.config)
        _watermarkState.update { st ->
            if (st.pendingRawPhoto?.uniqueId != expectedRawId) return@update st
            st.copy(
                sourceBitmap = fallbackBmp ?: st.sourceBitmap,
                sourceCameraPhoto = sourceCamPhoto,
                sourceRawPath = rawFile.absolutePath,
                isRawSource = true,
                pendingRawPhoto = null,
                backgroundRawProgress = null,
                backgroundRawSpeedText = "",
                unCroppedGradedBitmap = fallbackBmp ?: st.unCroppedGradedBitmap,
                croppedOriginalBitmap = null,
                gradedNoWatermarkBitmap = null,
                clippingPreviewBitmap = null,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null,
                sourceFileName = displayName,
                config = nextCfg,
                asShotTempKelvin = asShotWb.first,
                asShotTint = asShotWb.second,
                spektraParams = if (st.spektraParams.rawCustomWb) st.spektraParams else st.spektraParams.copy(
                    rawTempKelvin = asShotWb.first,
                    rawTint = asShotWb.second
                ),
                spektraStatusText = "${st.spektraDeviceName.ifBlank { "Vulkan GPU" }} · 14-bit 真 RAW 已无感接管"
            )
        }
        triggerWatermarkPreview(0L)
        showToast("已无感升级为 14-bit 真 RAW（$displayName），已保留全部调色参数")
    }

    // ---------------------------------------------------------
    // Transfer Queue & Foreground Service
    // ---------------------------------------------------------
    fun setDefaultQuality(quality: DownloadQuality) { _defaultQuality.value = quality }
    fun setAutoWatermarkOnTransfer(enabled: Boolean) { _autoWatermarkOnTransfer.value = enabled }

    fun setUseOkHttpCompatDownload(enabled: Boolean) {
        _useOkHttpCompatDownload.value = enabled
        repo.prefsStore.saveUseOkHttpCompatDownload(enabled)
        repo.apiClient.closeTransferKeepAliveSocket()
        showToast(if (enabled) "已切换为系统 OkHttp 流式兼容模式（可用于对比实测网速）" else "已切换为裸 TCP 零堆流式复用模式（推荐）")
    }

    fun setExclusiveWifiTransfer(enabled: Boolean) {
        _exclusiveWifiTransfer.value = enabled
        repo.prefsStore.saveExclusiveWifiTransfer(enabled)
        showToast(if (enabled) "已开启传图独占射频（下载大图时自动静音后台与 5G 抢占，大幅提速）" else "已关闭传图独占射频（下载期间保持 5G 并发）")
    }

    fun enqueueDownload(
        photosToDownload: List<CameraPhoto>,
        quality: DownloadQuality = _defaultQuality.value,
        silentToast: Boolean = false,
        clearSelection: Boolean = true
    ) {
        if (photosToDownload.isEmpty()) return
        val newTasks = photosToDownload.map { photo ->
            val target = if (quality == DownloadQuality.RAW && photo.companionRaw != null) photo.companionRaw else photo
            val effectiveQuality = if (target.isRaw && quality == DownloadQuality.FULL_JPG) DownloadQuality.RAW else quality
            TransferTask(
                id = UUID.randomUUID().toString(),
                photo = target,
                quality = effectiveQuality,
                autoWatermark = _autoWatermarkOnTransfer.value && !target.isRaw
            )
        }
        _transferTasks.update { newTasks + it }
        if (clearSelection) _selectedPhotoIds.value = emptySet()
        if (!silentToast) showToast("已添加 ${newTasks.size} 张至后台传输队列")
        ensureTransferWorkerRunning()
    }

    fun enqueueOnlyUndownloaded() {
        val undownloaded = _displayPhotos.value.filter { !it.isDownloaded }
        if (undownloaded.isEmpty()) { showToast("当前列表照片已全部同步完毕"); return }
        enqueueDownload(undownloaded, _defaultQuality.value)
    }

    fun clearCompletedTasks() {
        _transferTasks.update { list ->
            list.filter { it.status == TransferStatus.QUEUED || it.status == TransferStatus.DOWNLOADING }
        }
    }

    fun retryTransferTask(taskId: String) {
        var found = false
        _transferTasks.update { list ->
            list.map { t ->
                if (t.id == taskId && (t.status == TransferStatus.FAILED || t.status == TransferStatus.CANCELLED)) {
                    found = true
                    t.copy(status = TransferStatus.QUEUED, progress = 0f, bytesRead = 0L, speedBytesPerSec = 0L, retryAttempt = 0, errorMessage = null)
                } else t
            }
        }
        if (found) {
            showToast("已重新加入传输队列")
            ensureTransferWorkerRunning()
        }
    }

    fun retryAllFailedTasks() {
        var count = 0
        _transferTasks.update { list ->
            list.map { t ->
                if (t.status == TransferStatus.FAILED || t.status == TransferStatus.CANCELLED) {
                    count++
                    t.copy(status = TransferStatus.QUEUED, progress = 0f, bytesRead = 0L, speedBytesPerSec = 0L, retryAttempt = 0, errorMessage = null)
                } else t
            }
        }
        if (count > 0) {
            showToast("已重试 $count 个失败/取消的传输任务")
            ensureTransferWorkerRunning()
        }
    }

    fun cancelAllPendingTasks() {
        val job = transferWorkerJob
        transferWorkerJob = null
        job?.cancel()
        transferSaveJobs.forEach { it.cancel() }
        transferSaveJobs.clear()
        _transferTasks.update { list ->
            list.map {
                if (it.status == TransferStatus.QUEUED || it.status == TransferStatus.DOWNLOADING) {
                    it.copy(status = TransferStatus.CANCELLED)
                } else it
            }
        }
        // Note: transferWorkerJob's finally block invokes exitExclusiveTransferMode() once cleanly,
        // preserving active background 14-bit RAW upgrades or batch darkroom transfers!
    }

    private fun enterExclusiveTransferMode(
        keepAliveTitle: String = "Pentax Lab 后台传图保活中",
        keepAliveDetail: String = "正在与 PENTAX K-1 通信..."
    ) {
        val count = activeTransferRefCount.incrementAndGet()
        _hasActiveTransfer.value = true
        // Always start/refresh foreground service immediately while app is in foreground so backgrounding NEVER kills transfer!
        TransferForegroundService.updateProgress(getApplication(), keepAliveTitle, keepAliveDetail, 0, 100)
        if (count == 1 && !_isMockMode.value) {
            wsReconnectJob?.cancel(); wsReconnectJob = null
            postShotSyncJob?.cancel(); postShotSyncJob = null
            repo.apiClient.stopChangesListener()
            repo.apiClient.evictIdleConnections()
            repo.wifiBinder.acquireTransferBoost(pauseCellularKeepAlive = _exclusiveWifiTransfer.value)
        }
    }

    private fun exitExclusiveTransferMode(forceReset: Boolean = false) {
        val remaining = if (forceReset) {
            activeTransferRefCount.set(0)
            0
        } else {
            activeTransferRefCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
        if (remaining > 0) return
        _hasActiveTransfer.value = false
        repo.apiClient.closeTransferKeepAliveSocket()
        repo.wifiBinder.releaseTransferBoost()
        TransferForegroundService.stop(getApplication())
        if (_cameraInfo.value.connected && !_isMockMode.value) {
            attachChangesWebSocket()
        }
    }

    private fun ensureTransferWorkerRunning() {
        if (transferWorkerJob?.isActive == true) return
        transferWorkerJob = viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val pendingSaves = mutableListOf<Job>()
            enterExclusiveTransferMode()
            try {
                while (isActive) {
                    // Yield briefly while Darkroom background 14-bit RAW download is active, then resume automatically!
                    if (darkroomRawPriorityCount.get() > 0) {
                        while (isActive && darkroomRawPriorityCount.get() > 0) {
                            delay(250L)
                        }
                        if (!isActive) break
                    }
                    val next = _transferTasks.value.lastOrNull { it.status == TransferStatus.QUEUED } ?: break
                    updateTask(next.id) { it.copy(status = TransferStatus.DOWNLOADING, progress = 0f, speedBytesPerSec = 0L, retryAttempt = 0) }
                    val remaining = _transferTasks.value.count {
                        it.status == TransferStatus.QUEUED || it.status == TransferStatus.DOWNLOADING
                    }
                    if (darkroomRawPriorityCount.get() == 0) {
                        TransferForegroundService.updateProgress(
                            ctx, "K-1 传图中 (剩余 $remaining 张)", "${next.photo.file} · ${next.quality.label}", 0, 100
                        )
                    }

                    val isRawFile = next.photo.isRaw && next.quality == DownloadQuality.RAW
                    val outName = if (next.quality == DownloadQuality.VIEW && next.photo.isRaw) {
                        next.photo.baseName + "_preview.jpg"
                    } else next.photo.file
                    val needsInMemoryWatermark = next.autoWatermark && !isRawFile
                    val compatMode = _useOkHttpCompatDownload.value

                    var attempt = 0
                    val maxRetries = 2

                    if (!needsInMemoryWatermark) {
                        // ZERO-HEAP DIRECT STREAMING PATH: Socket -> 64KB buffer -> MediaStore (0MB RAM spike, 0 GC pause!)
                        var savedPathRes: Result<String>? = null
                        while (isActive && attempt <= maxRetries) {
                            if (attempt > 0) {
                                updateTask(next.id) { it.copy(retryAttempt = attempt, errorMessage = "连接波动，自动重试 ($attempt/$maxRetries)...") }
                                delay(1200)
                            }
                            val startMs = System.currentTimeMillis()
                            var lastReportMs = startMs
                            val res = cameraTransferMutex.withLock {
                                MediaStoreSaver.saveStreamDirectly(
                                    context = ctx,
                                    fileName = outName,
                                    isRaw = isRawFile
                                ) { outStream ->
                                    repo.downloadPhotoToStream(next.photo, next.quality, outStream, useOkHttpCompat = compatMode) { read, total ->
                                    val now = System.currentTimeMillis()
                                    val elapsedSec = ((now - startMs).coerceAtLeast(100L)) / 1000.0
                                    val speed = (read / elapsedSec).toLong()
                                    val frac = if (total > 0) (read.toFloat() / total).coerceIn(0f, 1f) else 0.5f
                                    updateTask(next.id) {
                                        it.copy(progress = frac, bytesRead = read, totalBytes = total, speedBytesPerSec = speed)
                                    }
                                    if (now - lastReportMs >= 400L || frac >= 0.99f) {
                                        lastReportMs = now
                                        val mbps = speed / (1024.0 * 1024.0)
                                        val rateLabel = if (mbps >= 0.1) String.format(Locale.US, "%.1f MB/s", mbps) else "${speed / 1024} KB/s"
                                        if (darkroomRawPriorityCount.get() == 0) {
                                            TransferForegroundService.updateProgress(
                                                ctx, "K-1 传图中 (剩余 $remaining 张)", "${next.photo.file} ${(frac * 100).toInt()}% · $rateLabel", (frac * 100).toInt(), 100
                                            )
                                        }
                                    }
                                }.getOrThrow()
                                }
                            }
                            savedPathRes = res
                            if (res.isSuccess) break
                            attempt++
                        }

                        if (!isActive) {
                            updateTask(next.id) { it.copy(status = TransferStatus.CANCELLED, errorMessage = null) }
                            break
                        }
                        (savedPathRes ?: Result.failure(IllegalStateException("传输已取消"))).onSuccess { savedPath ->
                            repo.historyStore.markDownloaded(next.photo.uniqueId)
                            _rawPhotos.update { list ->
                                list.map { p -> if (p.uniqueId == next.photo.uniqueId) p.copy(isDownloaded = true) else p }
                            }
                            _detailPhotos.update { list ->
                                list.map { p ->
                                    if (p.uniqueId == next.photo.uniqueId || p.companionRaw?.uniqueId == next.photo.uniqueId) {
                                        p.copy(isDownloaded = true)
                                    } else p
                                }
                            }
                            recomputeDisplayPhotos()
                            updateTask(next.id) { it.copy(status = TransferStatus.COMPLETED, progress = 1f, savedPath = savedPath, errorMessage = null) }
                        }.onFailure { err ->
                            if (err is CancellationException || !isActive) {
                                updateTask(next.id) { it.copy(status = TransferStatus.CANCELLED, errorMessage = null) }
                            } else {
                                updateTask(next.id) { it.copy(status = TransferStatus.FAILED, errorMessage = "重试失败: ${err.localizedMessage}") }
                            }
                        }
                    } else {
                        // Async Watermark Pipeline for JPG when autoWatermark is ON
                        var finalRes: Result<ByteArray>? = null
                        while (isActive && attempt <= maxRetries) {
                            if (attempt > 0) {
                                updateTask(next.id) { it.copy(retryAttempt = attempt, errorMessage = "连接波动，自动重试 ($attempt/$maxRetries)...") }
                                delay(1200)
                            }
                            val startMs = System.currentTimeMillis()
                            var lastReportMs = startMs
                            val res = cameraTransferMutex.withLock {
                                repo.downloadPhotoBytes(next.photo, next.quality, useOkHttpCompat = compatMode) { read, total ->
                                val now = System.currentTimeMillis()
                                val elapsedSec = ((now - startMs).coerceAtLeast(100L)) / 1000.0
                                val speed = (read / elapsedSec).toLong()
                                val frac = if (total > 0) (read.toFloat() / total).coerceIn(0f, 1f) else 0.5f
                                updateTask(next.id) {
                                    it.copy(progress = frac, bytesRead = read, totalBytes = total, speedBytesPerSec = speed)
                                }
                                if (now - lastReportMs >= 400L || frac >= 0.99f) {
                                    lastReportMs = now
                                    val mbps = speed / (1024.0 * 1024.0)
                                    val rateLabel = if (mbps >= 0.1) String.format(Locale.US, "%.1f MB/s", mbps) else "${speed / 1024} KB/s"
                                    if (darkroomRawPriorityCount.get() == 0) {
                                        TransferForegroundService.updateProgress(
                                            ctx, "K-1 传图中 (剩余 $remaining 张)", "${next.photo.file} ${(frac * 100).toInt()}% · $rateLabel", (frac * 100).toInt(), 100
                                        )
                                    }
                                }
                            }
                            }
                            finalRes = res
                            if (res.isSuccess) break
                            attempt++
                        }

                        if (!isActive) {
                            updateTask(next.id) { it.copy(status = TransferStatus.CANCELLED, errorMessage = null) }
                            break
                        }
                        (finalRes ?: Result.failure(IllegalStateException("传输已取消"))).onSuccess { bytes ->
                            pendingSaves.removeAll { it.isCompleted }
                            val taskSnap = next
                            val saveJob = viewModelScope.launch(Dispatchers.IO) {
                                savePipelineSemaphore.withPermit {
                                    val saveResult = MediaStoreSaver.saveImageBytes(ctx, bytes, outName, isRaw = false)
                                    val bmp = BitmapOrientationUtil.decodeOrientedBitmap(bytes)
                                    if (bmp != null) {
                                        try {
                                            val fileExif = PentaxExifReader.parse(bytes)
                                            val cachedExif = _photoExifMap.value[taskSnap.photo.uniqueId]
                                            val mergedExif = enrichExifWithManualLens(mergeExif(fileExif, cachedExif))
                                            val studioState = _watermarkState.value
                                            val cfg = WatermarkConfig.fromExif(mergedExif, studioState.config)
                                            val useSpk = studioState.colorGradeMode == ColorGradeMode.SPEKTRA_DARKROOM && ensureSpektraEngineReady()
                                            val marked = DarkroomPipelineEngine.renderBatchBitmap(
                                                sourceBitmap = bmp,
                                                useSpektra = useSpk,
                                                batchSpektraJson = studioState.spektraParams.toBatchExportJson(),
                                                surroundMode = studioState.spektraParams.resolveViewingSurroundMode(),
                                                lutPreset = studioState.activeLutPreset,
                                                lutIntensity = studioState.lutIntensity,
                                                cropConfig = CropStraightenConfig(),
                                                effectivePostTone = resolveEffectivePostTone(studioState.copy(isRawSource = false)),
                                                watermarkConfig = cfg,
                                                maxLongEdge = null
                                            )
                                            if (marked != null) {
                                                try {
                                                    MediaStoreSaver.saveBitmapAsJpeg(
                                                        ctx, marked, outName.substringBeforeLast('.') + "_pentax_wm.jpg",
                                                        exifToEmbed = mergedExif,
                                                        artist = cfg.signature,
                                                        copyright = cfg.copyrightNotice
                                                    )
                                                } finally {
                                                    if (marked !== bmp && !marked.isRecycled) marked.recycle()
                                                }
                                            }
                                        } finally {
                                            if (!bmp.isRecycled) bmp.recycle()
                                        }
                                    }
                                    saveResult.onSuccess { savedPath ->
                                        repo.historyStore.markDownloaded(taskSnap.photo.uniqueId)
                                        _rawPhotos.update { list ->
                                            list.map { p -> if (p.uniqueId == taskSnap.photo.uniqueId) p.copy(isDownloaded = true) else p }
                                        }
                                        _detailPhotos.update { list ->
                                            list.map { p ->
                                                if (p.uniqueId == taskSnap.photo.uniqueId || p.companionRaw?.uniqueId == taskSnap.photo.uniqueId) {
                                                    p.copy(isDownloaded = true)
                                                } else p
                                            }
                                        }
                                        recomputeDisplayPhotos()
                                        updateTask(taskSnap.id) { it.copy(status = TransferStatus.COMPLETED, progress = 1f, savedPath = savedPath, errorMessage = null) }
                                    }.onFailure { err ->
                                        updateTask(taskSnap.id) { it.copy(status = TransferStatus.FAILED, errorMessage = err.localizedMessage) }
                                    }
                                }
                            }
                            transferSaveJobs.add(saveJob)
                            saveJob.invokeOnCompletion { transferSaveJobs.remove(saveJob) }
                            pendingSaves += saveJob
                        }.onFailure { err ->
                            if (err is CancellationException || !isActive) {
                                updateTask(next.id) { it.copy(status = TransferStatus.CANCELLED, errorMessage = null) }
                            } else {
                                updateTask(next.id) { it.copy(status = TransferStatus.FAILED, errorMessage = "重试失败: ${err.localizedMessage}") }
                            }
                        }
                    }
                }
                pendingSaves.forEach { try { it.join() } catch (_: Exception) {} }
            } finally {
                exitExclusiveTransferMode()
            }
        }
    }

    private fun updateTask(id: String, transform: (TransferTask) -> TransferTask) {
        _transferTasks.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    // ---------------------------------------------------------
    // Remote Control, Focus Peaking + Zebra, ND/Astro Bulb
    // ---------------------------------------------------------
    fun startLiveView() {
        if (!_cameraInfo.value.connected) return
        stopLiveView()
        _liveViewActive.value = true
        _liveViewError.value = null
        _liveViewReconnecting.value = null
        liveViewJob = viewModelScope.launch {
            if (_isMockMode.value) {
                var tick = 0
                while (isActive) {
                    val rawFrame = withContext(Dispatchers.Default) { repo.mockRepo.renderLiveViewFrame(tick++) }
                    rawLatestLiveFrame = rawFrame
                    _liveViewFrame.value = LiveViewAnalyzer.process(rawFrame, _liveAssistConfig.value)
                    maybeUpdateLiveHistogram(rawFrame)
                    delay(120)
                }
            } else {
                val retryDelays = listOf(800L, 1600L, 2800L)
                var consecutiveFails = 0
                while (isActive && _cameraInfo.value.connected) {
                    var lastErr: String? = null
                    var receivedAnyFrame = false
                    repo.apiClient.streamLiveView(
                        preferRgb565 = {
                            val a = _liveAssistConfig.value
                            !a.peakingEnabled && !a.zebraEnabled
                        },
                        onFrame = { rawFrame ->
                            receivedAnyFrame = true
                            consecutiveFails = 0
                            _liveViewError.value = null
                            _liveViewReconnecting.value = null
                            rawLatestLiveFrame = rawFrame
                            val assist = _liveAssistConfig.value
                            if (!assist.peakingEnabled && !assist.zebraEnabled) {
                                _liveViewFrame.value = rawFrame
                            } else if (liveAnalyzeJob?.isActive != true) {
                                liveAnalyzeJob = viewModelScope.launch {
                                    _liveViewFrame.value = LiveViewAnalyzer.process(rawFrame, _liveAssistConfig.value)
                                }
                            }
                            maybeUpdateLiveHistogram(rawFrame)
                        },
                        onError = { msg -> lastErr = msg }
                    )
                    if (!isActive || !_cameraInfo.value.connected) break

                    val errMsg = lastErr ?: "实时取景流已断开"
                    val isHardPrecondition = errMsg.contains("412") || errMsg.contains("503")
                    if (isHardPrecondition || consecutiveFails >= retryDelays.size) {
                        _liveViewReconnecting.value = null
                        _liveViewError.value = errMsg
                        _liveViewActive.value = false
                        break
                    }

                    val waitMs = retryDelays[consecutiveFails]
                    consecutiveFails++
                    _liveViewReconnecting.value = if (receivedAnyFrame) {
                        "取景波动，自动重连中 ($consecutiveFails/${retryDelays.size})..."
                    } else {
                        "正在重连 K-1 取景流 ($consecutiveFails/${retryDelays.size})..."
                    }
                    delay(waitMs)
                }
            }
        }
    }

    fun stopLiveView() {
        liveViewJob?.cancel(); liveViewJob = null
        liveAnalyzeJob?.cancel(); liveAnalyzeJob = null
        liveHistJob?.cancel(); liveHistJob = null
        repo.apiClient.closeActiveLiveViewSocket()
        _liveViewActive.value = false
        _liveViewReconnecting.value = null
    }

    fun toggleLiveHistogram() {
        val next = !_showLiveHistogram.value
        _showLiveHistogram.value = next
        if (next) {
            rawLatestLiveFrame?.let { frame ->
                lastLiveHistMs = 0L
                maybeUpdateLiveHistogram(frame)
            }
        } else {
            _liveViewHistogram.value = null
        }
    }

    private fun maybeUpdateLiveHistogram(frame: Bitmap) {
        if (!_showLiveHistogram.value) return
        val now = System.currentTimeMillis()
        if (now - lastLiveHistMs < 260L || liveHistJob?.isActive == true) return
        lastLiveHistMs = now
        liveHistJob = viewModelScope.launch {
            val h = HistogramCalculator.compute(frame)
            _liveViewHistogram.value = h
        }
    }

    fun toggleStudioHistogram() {
        val next = !_showStudioHistogram.value
        _showStudioHistogram.value = next
        if (next) {
            (_watermarkState.value.gradedNoWatermarkBitmap ?: _watermarkState.value.previewBitmap)?.let { computeStudioHistogram(it) }
        } else {
            _studioHistogram.value = null
        }
    }

    private fun computeStudioHistogram(bmp: Bitmap) {
        if (!_showStudioHistogram.value) return
        studioHistJob?.cancel()
        studioHistJob = viewModelScope.launch {
            _studioHistogram.value = HistogramCalculator.compute(bmp)
        }
    }

    fun toggleFocusPeaking() { _liveAssistConfig.update { it.copy(peakingEnabled = !it.peakingEnabled) }; reanalyzeLatestFrame() }
    fun setPeakingColor(color: FocusPeakingColor) { _liveAssistConfig.update { it.copy(peakingColor = color, peakingEnabled = true) }; reanalyzeLatestFrame() }
    fun setPeakingSensitivity(sens: PeakingSensitivity) { _liveAssistConfig.update { it.copy(peakingSensitivity = sens, peakingEnabled = true) }; reanalyzeLatestFrame() }
    fun toggleZebraStripes() { _liveAssistConfig.update { it.copy(zebraEnabled = !it.zebraEnabled) }; reanalyzeLatestFrame() }
    fun setZebraThreshold(percent: Int) { _liveAssistConfig.update { it.copy(zebraThresholdPercent = percent.coerceIn(75, 99), zebraEnabled = true) }; reanalyzeLatestFrame() }

    private fun reanalyzeLatestFrame() {
        val raw = rawLatestLiveFrame ?: return
        viewModelScope.launch { _liveViewFrame.value = LiveViewAnalyzer.process(raw, _liveAssistConfig.value) }
    }

    fun setManualLensMode(enabled: Boolean) {
        _manualLensMode.value = enabled
        showToast(if (enabled) "手动头安全快门已开启（跳过 AF）" else "已恢复自动对焦快门")
    }
    fun setGridMode(mode: GridOverlayMode) { _gridMode.value = mode }
    fun setRemoteShotMode(mode: RemoteShotMode) { _remoteShotMode.value = mode }

    fun toggleAstroRedMode() {
        val next = !_astroRedMode.value
        _astroRedMode.value = next
        showToast(if (next) "已开启暗夜红光护眼模式（保护星空暗适应）" else "已恢复正常显示色彩")
    }

    fun setVolumeShutterEnabled(enabled: Boolean) {
        _volumeShutterEnabled.value = enabled
        repo.prefsStore.saveVolumeShutterEnabled(enabled)
        showToast(if (enabled) "音量键 / 蓝牙遥控快门已开启" else "音量键快门已关闭")
    }

    fun isVolumeShutterActive(): Boolean = _activeTab.value == AppTab.REMOTE && _volumeShutterEnabled.value

    fun onVolumeShutterPressed(): Boolean {
        if (!isVolumeShutterActive()) return false
        when (_remoteShotMode.value) {
            RemoteShotMode.SINGLE -> shootSingle()
            RemoteShotMode.AEB -> toggleAebBracketing()
            RemoteShotMode.INTERVAL -> toggleIntervalometer()
            RemoteShotMode.BULB -> toggleBulbExposure()
        }
        return true
    }

    fun updateAebConfig(shotCount: Int, stepEv: Float) {
        _aebState.update {
            it.copy(
                shotCount = shotCount.coerceIn(3, 7),
                stepEv = stepEv.coerceIn(0.3f, 3.0f)
            )
        }
    }

    fun computeResolvedAebSequence(
        shotCount: Int = _aebState.value.shotCount,
        stepEv: Float = _aebState.value.stepEv,
        xvList: List<String> = _shootingParams.value.xvList
    ): List<String> {
        val half = shotCount / 2
        val targetOffsets = (-half..half).map { idx -> idx * stepEv }
        return targetOffsets.map { ev ->
            val best = xvList.minByOrNull { s ->
                val v = s.removePrefix("+").toFloatOrNull() ?: 0f
                abs(v - ev)
            }
            best ?: String.format(Locale.US, "%+.1f", ev)
        }.distinct()
    }

    fun toggleAebBracketing() {
        if (_aebState.value.running) {
            aebJob?.cancel()
            showToast("正在中止包围曝光并恢复机身原 EV...")
            return
        }
        if (!_cameraInfo.value.connected) { showToast("请先连接 PENTAX K-1"); return }
        val cfg = _aebState.value
        val originalXv = _shootingParams.value.xv
        val resolvedSeq = computeResolvedAebSequence(cfg.shotCount, cfg.stepEv, _shootingParams.value.xvList)
        if (resolvedSeq.isEmpty()) return

        val actualTotal = resolvedSeq.size
        _aebState.update {
            it.copy(running = true, currentShot = 0, activeTotalShots = actualTotal, currentEvLabel = "准备中...")
        }
        aebJob = viewModelScope.launch {
            var completedAll = false
            var taken = 0
            var failed = 0
            try {
                for ((i, xvStr) in resolvedSeq.withIndex()) {
                    if (!isActive || !_cameraInfo.value.connected) break
                    _aebState.update { it.copy(currentShot = i + 1, currentEvLabel = "EV $xvStr") }
                    val evRes = repo.updateParam("xv", xvStr)
                    if (evRes.isFailure) {
                        failed++
                        showToast("包围曝光第 ${i + 1} 张设置 EV=$xvStr 失败，跳过该帧")
                        continue
                    }
                    _shootingParams.update { it.copy(xv = xvStr) }
                    delay(350)
                    val doAf = (i == 0) && !_manualLensMode.value && !_touchFocusHud.value.lockedForShutter
                    val shotRes = repo.triggerShutter(afEnabled = doAf)
                    if (shotRes.isSuccess) {
                        taken++
                    } else {
                        failed++
                    }
                    delay(1200)
                }
                completedAll = isActive && _cameraInfo.value.connected
            } finally {
                withContext(NonCancellable) {
                    if (_cameraInfo.value.connected) {
                        repo.updateParam("xv", originalXv)
                        _shootingParams.update { it.copy(xv = originalXv) }
                    }
                    _aebState.update { it.copy(running = false, currentEvLabel = "") }
                    if (completedAll) {
                        haptics.sequenceCompleted()
                        val suffix = if (failed > 0) "（失败 $failed 张）" else ""
                        showToast("包围曝光完成 ($taken 张)$suffix，已恢复机身 EV=$originalXv")
                    } else {
                        showToast("已中止包围曝光 (已拍 $taken 张)，已恢复机身 EV=$originalXv")
                    }
                    if (_cameraInfo.value.connected) {
                        scheduleFastPhotoSync(listOf(800L, 2400L))
                    }
                }
            }
        }
    }

    fun updateCameraParam(key: String, value: String) {
        viewModelScope.launch {
            repo.updateParam(key, value)
                .onSuccess { updatedMock ->
                    if (updatedMock != null) _shootingParams.value = updatedMock
                    else _shootingParams.update { cur ->
                        when (key) {
                            "av" -> cur.copy(av = value); "tv" -> cur.copy(tv = value)
                            "sv" -> cur.copy(sv = value); "xv" -> cur.copy(xv = value)
                            "wbMode" -> cur.copy(wbMode = value); else -> cur
                        }
                    }
                }
                .onFailure { showToast("参数调整失败: ${it.localizedMessage}") }
        }
    }

    fun toggleSmartEdgeSnap() {
        val next = !_smartEdgeSnap.value
        _smartEdgeSnap.value = next
        showToast(if (next) "已开启高反差边缘吸附（减少反差对焦拉风箱）" else "已关闭边缘吸附（严格按点击位置对焦）")
    }

    fun clearTouchFocusLock() {
        _touchFocusHud.update { it.copy(lockedForShutter = false, status = FocusStatus.IDLE, message = "") }
    }

    fun touchFocusAtNormalized(xFraction: Float, yFraction: Float) {
        if (!_cameraInfo.value.connected) { showToast("请先连接 PENTAX K-1"); return }
        if (_manualLensMode.value) { showToast("当前为手动头模式（AF 已跳过）"); return }
        val fx = xFraction.coerceIn(0.05f, 0.95f)
        val fy = yFraction.coerceIn(0.05f, 0.95f)

        afJob?.cancel()
        afJob = viewModelScope.launch {
            val smart = LiveViewAnalyzer.findSmartFocusPoint(
                frame = rawLatestLiveFrame,
                tapXFraction = fx,
                tapYFraction = fy,
                enableSnap = _smartEdgeSnap.value
            )
            val snapFx = smart.xPercent / 100f
            val snapFy = smart.yPercent / 100f
            val startMsg = when {
                smart.lowContrastWarning -> "该处反差偏低，尝试对焦 (${smart.xPercent}%,${smart.yPercent}%)..."
                smart.snapped -> "已吸附边缘，正在对焦 (${smart.xPercent}%,${smart.yPercent}%)..."
                else -> "正在对焦 (${smart.xPercent}%,${smart.yPercent}%)..."
            }
            _touchFocusHud.value = TouchFocusHudState(
                status = FocusStatus.FOCUSING,
                xFraction = snapFx,
                yFraction = snapFy,
                message = startMsg,
                lockedForShutter = false
            )

            repo.triggerAutoFocus(smart.xPercent, smart.yPercent)
                .onSuccess { posAccepted ->
                    val okMsg = if (posAccepted) {
                        val snapTag = if (smart.snapped) "边缘吸附·" else ""
                        "${snapTag}已合焦 (${smart.xPercent}%,${smart.yPercent}%) · 快门免重对焦"
                    } else {
                        "已合焦（建议在机身将 LV 对焦区设为「选择」以支持点哪对哪）"
                    }
                    haptics.focusLocked()
                    _touchFocusHud.value = TouchFocusHudState(
                        status = FocusStatus.LOCKED,
                        xFraction = snapFx,
                        yFraction = snapFy,
                        message = okMsg,
                        lockedForShutter = true
                    )
                }
                .onFailure { err ->
                    haptics.focusFailed()
                    _touchFocusHud.value = TouchFocusHudState(
                        status = FocusStatus.FAILED,
                        xFraction = snapFx,
                        yFraction = snapFy,
                        message = "对焦未合焦: ${err.localizedMessage ?: "请点选高反差边缘"}",
                        lockedForShutter = false
                    )
                    showToast("对焦未成功: ${err.localizedMessage}")
                }
        }
    }

    fun triggerManualAf() {
        if (!_cameraInfo.value.connected) { showToast("请先连接 PENTAX K-1"); return }
        if (_manualLensMode.value) { showToast("当前为手动头模式（AF 已跳过）"); return }
        val cur = _touchFocusHud.value
        val usePos = cur.status != FocusStatus.IDLE
        val px = if (usePos) (cur.xFraction * 100f).roundToInt().coerceIn(5, 95) else null
        val py = if (usePos) (cur.yFraction * 100f).roundToInt().coerceIn(5, 95) else null
        afJob?.cancel()
        afJob = viewModelScope.launch {
            _touchFocusHud.update {
                it.copy(status = FocusStatus.FOCUSING, message = "正在执行 AF 对焦...", lockedForShutter = false)
            }
            repo.triggerAutoFocus(px, py)
                .onSuccess {
                    haptics.focusLocked()
                    _touchFocusHud.update {
                        it.copy(status = FocusStatus.LOCKED, message = "AF 已合焦锁定 · 快门免重对焦", lockedForShutter = true)
                    }
                }
                .onFailure { err ->
                    haptics.focusFailed()
                    _touchFocusHud.update {
                        it.copy(status = FocusStatus.FAILED, message = "AF 对焦失败", lockedForShutter = false)
                    }
                    showToast("AF 对焦失败: ${err.localizedMessage}")
                }
        }
    }

    fun shootSingle() {
        if (!_cameraInfo.value.connected) { showToast("请先连接 PENTAX K-1"); return }
        viewModelScope.launch {
            val skipAf = _manualLensMode.value || _touchFocusHud.value.lockedForShutter
            repo.triggerShutter(afEnabled = !skipAf)
                .onSuccess { mockPhoto ->
                    haptics.shutterReleased()
                    showToast(if (_touchFocusHud.value.lockedForShutter && !_manualLensMode.value) "快门已释放（沿用触屏合焦，未重拉风箱）" else "快门已释放")
                    if (mockPhoto != null) {
                        // Mock mode: sync list immediately so baseline/tether/gallery all go through unified path
                        triggerSilentPhotoSync()
                    } else {
                        // Real K-1: probe at +1.0s and +2.6s so new JPG/RAW pops into Gallery & Tether right after SD write!
                        scheduleFastPhotoSync(listOf(1000L, 2600L))
                    }
                }
                .onFailure {
                    _touchFocusHud.update { hud -> hud.copy(lockedForShutter = false) }
                    showToast("快门未触发: ${it.localizedMessage}")
                }
        }
    }

    fun updateIntervalConfig(intervalSec: Int, totalShots: Int) {
        _intervalState.update { it.copy(intervalSec = intervalSec.coerceIn(2, 3600), totalShots = totalShots.coerceIn(2, 999)) }
    }

    fun toggleIntervalometer() {
        if (_intervalState.value.running) {
            intervalJob?.cancel()
            _intervalState.update { it.copy(running = false, nextShotCountdown = 0) }
            showToast("已停止间隔延时拍摄")
            return
        }
        if (!_cameraInfo.value.connected) { showToast("请先连接 PENTAX K-1"); return }
        val cfg = _intervalState.value
        _intervalState.update { it.copy(running = true, shotsTaken = 0, nextShotCountdown = 0) }
        intervalJob = viewModelScope.launch {
            var successShots = 0
            var failedShots = 0
            try {
                for (shot in 1..cfg.totalShots) {
                    if (!isActive || !_cameraInfo.value.connected) break
                    val skipAf = _manualLensMode.value || _touchFocusHud.value.lockedForShutter
                    val shotRes = repo.triggerShutter(afEnabled = !skipAf)
                    if (shotRes.isSuccess) {
                        successShots++
                        _intervalState.update { it.copy(shotsTaken = successShots) }
                        scheduleFastPhotoSync(listOf(1200L))
                    } else {
                        failedShots++
                        showToast("第 $shot 帧触发失败（失焦或写卡忙），继续下一帧")
                    }
                    if (shot < cfg.totalShots) {
                        for (sec in cfg.intervalSec downTo 1) {
                            if (!isActive || !_cameraInfo.value.connected) break
                            _intervalState.update { it.copy(nextShotCountdown = sec) }
                            delay(1000)
                        }
                    }
                }
            } finally {
                _intervalState.update { it.copy(running = false, nextShotCountdown = 0) }
            }
            if (isActive) {
                haptics.sequenceCompleted()
                val msg = if (failedShots > 0) {
                    "间隔延时完成：成功 $successShots 张，失败 $failedShots 张"
                } else {
                    "间隔延时拍摄完成 ($successShots 张)"
                }
                showToast(msg)
                refreshPhotos()
            }
        }
    }

    fun updateBulbTarget(seconds: Int) { _bulbState.update { it.copy(targetSec = seconds.coerceIn(1, 7200)) } }

    fun applyCalculatedBulbSeconds(seconds: Double, autoStart: Boolean = false) {
        val target = seconds.roundToInt().coerceIn(1, 7200)
        _remoteShotMode.value = RemoteShotMode.BULB
        _bulbState.update { it.copy(targetSec = target) }
        if (autoStart) {
            if (_bulbState.value.running) showToast("B 门正在曝光中，请先结束当前曝光")
            else toggleBulbExposure()
        } else {
            showToast("已将 ${target}s 填入 B 门长曝计时器")
        }
    }

    fun toggleBulbExposure() {
        if (_bulbState.value.running) {
            if (!bulbFinishedOnce.compareAndSet(false, true)) return
            bulbJob?.cancel()
            bulbJob = null
            viewModelScope.launch {
                val elapsed = _bulbState.value.elapsedSec
                val finishRes = try {
                    repo.finishBulb()
                } finally {
                    bulbActionInFlight.set(false)
                    _bulbState.update { it.copy(running = false) }
                }
                if (finishRes.isSuccess) {
                    showToast("B门长曝已结束 (${elapsed}s)")
                    scheduleFastPhotoSync(listOf(1000L, 2800L))
                } else {
                    showToast("B门停止指令未收到机身确认，请检查相机快门状态: ${finishRes.exceptionOrNull()?.localizedMessage ?: "通信异常"}")
                }
            }
            return
        }
        if (!_cameraInfo.value.connected) { showToast("请先连接 PENTAX K-1"); return }
        if (!bulbActionInFlight.compareAndSet(false, true)) return
        val target = _bulbState.value.targetSec
        bulbFinishedOnce.set(false)
        bulbJob = viewModelScope.launch {
            val startRes = repo.startBulb()
            if (startRes.isFailure) {
                bulbActionInFlight.set(false)
                showToast("B门启动失败（请确认机身拨盘处于 B 门）: ${startRes.exceptionOrNull()?.localizedMessage ?: "通信异常"}")
                return@launch
            }
            _bulbState.update { it.copy(running = true, elapsedSec = 0) }
            try {
                for (sec in 1..target) {
                    if (!isActive || !_cameraInfo.value.connected) break
                    delay(1000)
                    _bulbState.update { it.copy(elapsedSec = sec) }
                }
                if (isActive && bulbFinishedOnce.compareAndSet(false, true)) {
                    val finishRes = try {
                        repo.finishBulb()
                    } finally {
                        bulbActionInFlight.set(false)
                        _bulbState.update { it.copy(running = false) }
                    }
                    if (finishRes.isSuccess) {
                        haptics.sequenceCompleted()
                        showToast("B门长曝完成 (${target}s)")
                        scheduleFastPhotoSync(listOf(1000L, 2800L))
                    } else {
                        showToast("B门计时结束但机身未确认收门: ${finishRes.exceptionOrNull()?.localizedMessage ?: "请手动检查相机"}")
                    }
                }
            } finally {
                // Only release the in-flight guard here if manual stop didn't already claim finishBulb()
                if (!bulbFinishedOnce.get()) {
                    bulbActionInFlight.set(false)
                    _bulbState.update { it.copy(running = false) }
                }
            }
        }
    }

    /**
     * Always-on hybrid watcher active whenever K-1 is connected:
     * 1. WebSocket `/v1/changes` (auto-reconnecting) for instant capture & state push.
     * 2. Lightweight silent polling every 2.5s~4s so BOTH remote shutter AND physical camera shutter
     *    always sync new photos into Gallery in real time and trigger Tether with zero missed shots!
     */
    private fun startCameraSyncWatcher() {
        stopCameraSyncWatcher(disableTether = false)
        if (!_cameraInfo.value.connected) return

        if (!_isMockMode.value) {
            attachChangesWebSocket()
            cameraPhotoPollJob = viewModelScope.launch {
                // Wait briefly for initial connect refreshPhotos() to establish baseline
                delay(2200L)
                while (isActive && _cameraInfo.value.connected && !_isMockMode.value) {
                    val intervalMs = if (_tetherEnabled.value) 4500L else 8000L
                    delay(intervalMs)
                    if (!isActive || !_cameraInfo.value.connected) break
                    if (_hasActiveTransfer.value || _watermarkState.value.batchProgress != null || _liveViewActive.value) {
                        continue
                    }
                    syncPhotosFromCamera(silent = true)
                }
            }
        }
    }

    private fun attachChangesWebSocket() {
        if (!_cameraInfo.value.connected || _isMockMode.value) return
        repo.apiClient.startChangesListener(
            onNewPhoto = { dir, file, slot ->
                val upper = file.uppercase()
                val isRaw = upper.endsWith(".PEF") || upper.endsWith(".DNG")
                val dateGroup = CameraPhoto.formatUnifiedDateGroup(dir)
                val sortKey = CameraPhoto.computeChronologicalSortKey(dir, file)
                val newPhoto = CameraPhoto(
                    dir = dir,
                    file = file,
                    slot = slot,
                    dateGroup = dateGroup,
                    isRaw = isRaw,
                    sortKey = sortKey
                )
                viewModelScope.launch {
                    val merged = (listOf(newPhoto) + _rawPhotos.value).distinctBy { it.uniqueId }
                    applySyncedPhotoList(merged, allowTetherTrigger = true)
                    // Follow up with a quick silent sync to catch companion RAW/JPG on SD1/SD2
                    scheduleFastPhotoSync(listOf(900L))
                }
            },
            onCaptureOrStorageChanged = {
                viewModelScope.launch {
                    scheduleFastPhotoSync(listOf(700L, 2200L))
                    repo.apiClient.fetchCameraParams(_shootingParams.value).onSuccess { _shootingParams.value = it }
                }
            },
            onStateChanged = {
                viewModelScope.launch {
                    repo.apiClient.fetchCameraParams(_shootingParams.value).onSuccess { _shootingParams.value = it }
                }
            },
            onDisconnected = {
                wsReconnectJob?.cancel()
                wsReconnectJob = viewModelScope.launch {
                    delay(4000L)
                    if (isActive && _cameraInfo.value.connected && !_isMockMode.value) {
                        attachChangesWebSocket()
                    }
                }
            }
        )
    }

    private fun stopCameraSyncWatcher(disableTether: Boolean) {
        cameraPhotoPollJob?.cancel(); cameraPhotoPollJob = null
        wsReconnectJob?.cancel(); wsReconnectJob = null
        postShotSyncJob?.cancel(); postShotSyncJob = null
        repo.apiClient.stopChangesListener()
        if (disableTether) {
            _tetherEnabled.value = false
            resetPhotoSyncBaseline()
        }
    }

    fun toggleTetherMode(enabled: Boolean) {
        _tetherEnabled.value = enabled
        if (enabled) {
            syncCoordinator.snapshotBaselineIfNeeded(_rawPhotos.value)
            if (_cameraInfo.value.connected && !_isMockMode.value && cameraPhotoPollJob?.isActive != true) {
                startCameraSyncWatcher()
            }
            showToast("拍完即传已开启：遥控拍照或按相机快门都将自动同步至手机")
        } else {
            showToast("拍完即传已关闭（图库仍保持实时自动刷新预览）")
        }
    }

    // ---------------------------------------------------------
    // SpektraLab 81-Wavelength Native Vulkan Engine (Dual-Channel RAW + 121 Films + Recipes + WB + Diffusion + Leak + Latitude)
    // ---------------------------------------------------------
    private suspend fun ensureSpektraEngineReady(): Boolean = withContext(Dispatchers.IO) {
        if (_watermarkState.value.spektraEngineReady) return@withContext true
        spektraInitMutex.withLock {
            if (_watermarkState.value.spektraEngineReady) return@withLock true
            if (!SpektraNativeBridge.isNativeLibraryLoaded) {
                val err = SpektraNativeBridge.loadError ?: "未找到 libk1spektra.so"
                _watermarkState.update { it.copy(spektraEngineReady = false, spektraError = err, spektraStatusText = err) }
                return@withLock false
            }

            val extractRes = SpektraResourceManager.ensureExtracted(getApplication()) { status ->
                _watermarkState.update { it.copy(spektraStatusText = status) }
            }
            val resDir = extractRes.getOrElse { e ->
                val msg = e.localizedMessage ?: "解压光谱资源失败"
                _watermarkState.update { it.copy(spektraEngineReady = false, spektraError = msg, spektraStatusText = msg) }
                return@withLock false
            }

            // Refresh full 121-film catalog now that StockCatalog.json is guaranteed extracted
            val fullStocks = SpektraCatalog.loadFullCatalog(getApplication())
            _watermarkState.update {
                it.copy(allFilmStocks = fullStocks, spektraStatusText = "正在启动 SpektraLab Vulkan 引擎...")
            }

            val initReply = SpektraNativeBridge.nativeInitEngine(resDir.absolutePath)
            if (initReply.startsWith("OK|")) {
                val devName = SpektraNativeBridge.parseEngineDeviceName(initReply)
                _watermarkState.update {
                    it.copy(
                        spektraEngineReady = true,
                        spektraError = null,
                        spektraDeviceName = devName,
                        spektraStatusText = "Vulkan GPU 就绪 · $devName"
                    )
                }
                true
            } else {
                val err = initReply.removePrefix("ERR|").ifBlank { "Vulkan 初始化失败" }
                _watermarkState.update {
                    it.copy(spektraEngineReady = false, spektraError = err, spektraStatusText = "Vulkan 引擎不可用：$err")
                }
                false
            }
        }
    }

    private fun releaseSpektraSession() {
        val h = spektraSessionHandle.getAndSet(0L)
        spektraSessionSourceKey = ""
        lastAppliedSpektraParams = null
        spektraHasRenderedLive = false
        invalidatePreToneCache()
        if (h != 0L && SpektraNativeBridge.isNativeLibraryLoaded) {
            viewModelScope.launch(Dispatchers.IO) {
                spektraSessionMutex.withLock {
                    SpektraNativeBridge.nativeCloseSession(h)
                }
            }
        }
    }

    private fun invalidatePreToneCache() {
        cachedPreToneKey = ""
        cachedPreToneBitmap = null
        cachedUnCroppedPreToneBitmap = null
        cachedCroppedOrigKey = ""
        cachedCroppedOrigBitmap = null
    }

    /** Must be called while holding [spektraSessionMutex] on [Dispatchers.IO]. */
    private suspend fun ensureSpektraPreviewSessionOpenedLocked(state: WatermarkEditorState): Long {
        if (!ensureSpektraEngineReady()) return 0L
        val p = state.spektraParams
        val (effRawUseCustomWb, effRawTempK, effRawTint) = resolveEffectiveRawWb(state)
        val wbKey = if (state.isRawSource && effRawUseCustomWb) {
            String.format(Locale.US, "wb_%d_%.1f", effRawTempK.toInt(), effRawTint)
        } else "wb_shot"
        val desiredKey = if (state.isRawSource && !state.sourceRawPath.isNullOrBlank()) {
            "raw_half:${state.sourceRawPath}:$wbKey"
        } else {
            "bmp1600:${System.identityHashCode(state.sourceBitmap)}:${state.sourceFileName}"
        }

        val currentHandle = spektraSessionHandle.get()
        if (currentHandle != 0L && spektraSessionSourceKey == desiredKey) {
            return currentHandle
        }

        val staleHandle = spektraSessionHandle.getAndSet(0L)
        spektraSessionSourceKey = ""
        lastAppliedSpektraParams = null
        spektraHasRenderedLive = false
        invalidatePreToneCache()
        if (staleHandle != 0L && SpektraNativeBridge.isNativeLibraryLoaded) {
            SpektraNativeBridge.nativeCloseSession(staleHandle)
        }

        val paramsJson = p.toEngineJson()
        val handle = if (state.isRawSource && !state.sourceRawPath.isNullOrBlank()) {
            _watermarkState.update { it.copy(spektraStatusText = "LibRaw 高速预览解码中...") }
            SpektraNativeBridge.nativeOpenRawFile(
                filePath = state.sourceRawPath,
                useHeadroom = false,
                halfSize = true,
                useCustomWb = effRawUseCustomWb,
                tempKelvin = effRawTempK.toDouble(),
                tint = effRawTint.toDouble(),
                paramsJson = paramsJson
            )
        } else {
            val bmp = state.sourceBitmap ?: return 0L
            // Always cap preview upload to 1600px so mobile Vulkan never hits 65535 1D workgroup folding
            val previewIn = scaleBitmapToMaxEdge(bmp, 1600)
            try {
                SpektraNativeBridge.nativeOpenBitmap(previewIn, paramsJson)
            } finally {
                if (previewIn !== bmp) previewIn.recycle()
            }
        }

        if (handle == 0L) {
            val err = SpektraNativeBridge.nativeGetLastError().ifBlank { "打开暗房会话失败" }
            _watermarkState.update { it.copy(spektraError = err, spektraStatusText = err) }
            return 0L
        }

        spektraSessionHandle.set(handle)
        spektraSessionSourceKey = desiredKey
        lastAppliedSpektraParams = p
        spektraHasRenderedLive = false

        val srcTag = if (state.isRawSource) "14-bit RAW 高速预览" else "JPG 线性还原"
        _watermarkState.update {
            it.copy(
                spektraError = null,
                spektraStatusText = "${it.spektraDeviceName.ifBlank { "Vulkan GPU" }} · $srcTag"
            )
        }

        val latReply = SpektraNativeBridge.nativeSceneLatitude(handle, null)
        SpektraNativeBridge.parseLatitudeReadout(latReply)?.let { lat ->
            _watermarkState.update { it.copy(spektraLatitude = lat) }
        }
        return handle
    }

    fun setColorGradeMode(mode: ColorGradeMode) {
        if (_watermarkState.value.colorGradeMode == mode) return
        recordStudioHistory()
        _watermarkState.update {
            it.copy(
                colorGradeMode = mode,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
    }

    fun setShowAllStocksPicker(open: Boolean) {
        _watermarkState.update { it.copy(showAllStocksPicker = open) }
    }

    fun selectSpektraFilmStock(stock: SpektraFilmStock) {
        recordStudioHistory()
        val cur = _watermarkState.value.spektraParams
        val keptCameraFilter = if (stock.isBw) cur.cameraFilter else BwCameraFilter.NONE
        val restoreAuto = if (cur.sceneLatitudeActive) autoExposureBeforeSceneLat else cur.autoExposure
        val restoreEv = if (cur.sceneLatitudeActive) {
            if (restoreAuto) 0f else manualEvBeforeSceneLat
        } else cur.exposureCompEv
        val next = if (stock.isSlide) {
            cur.copy(
                filmStockId = stock.id, scanFilm = true,
                autoExposure = restoreAuto,
                exposureCompEv = restoreEv,
                cameraFilter = keptCameraFilter,
                cFilterNeutral = null, mFilterNeutral = null, yFilterNeutral = null,
                mFilterShift = 0f, yFilterShift = 0f,
                tungsten85bActive = if (stock.isTungsten) cur.tungsten85bActive else false,
                sceneLatitudeActive = false, sceneLatitudeDeltaJson = null
            )
        } else {
            cur.copy(
                filmStockId = stock.id, scanFilm = false,
                autoExposure = restoreAuto,
                exposureCompEv = restoreEv,
                tungsten85bActive = if (stock.isTungsten) cur.tungsten85bActive else false,
                printStockId = stock.defaultPrintPaperId ?: cur.printStockId,
                cameraFilter = keptCameraFilter,
                cFilterNeutral = null, mFilterNeutral = null, yFilterNeutral = null,
                mFilterShift = 0f, yFilterShift = 0f,
                sceneLatitudeActive = false, sceneLatitudeDeltaJson = null
            )
        }
        val hadStickySessionParams = cur.sceneLatitudeActive ||
            cur.cFilterNeutral != null || cur.mFilterNeutral != null || cur.yFilterNeutral != null
        if (hadStickySessionParams) {
            releaseSpektraSession()
        }
        _watermarkState.update { it.copy(spektraParams = next, showAllStocksPicker = false, fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(30L)
    }

    fun selectSpektraPrintPaper(paperId: String) {
        recordStudioHistory()
        val cur = _watermarkState.value.spektraParams
        val hadCustomNeutral = cur.cFilterNeutral != null || cur.mFilterNeutral != null || cur.yFilterNeutral != null
        if (hadCustomNeutral) {
            releaseSpektraSession()
        }
        _watermarkState.update {
            it.copy(
                spektraParams = cur.copy(printStockId = paperId, scanFilm = false, cFilterNeutral = null, mFilterNeutral = null, yFilterNeutral = null),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(30L)
    }

    fun selectSpektraScanFilm() {
        recordStudioHistory()
        val cur = _watermarkState.value.spektraParams
        val hadCustomNeutral = cur.cFilterNeutral != null || cur.mFilterNeutral != null || cur.yFilterNeutral != null
        if (hadCustomNeutral) {
            releaseSpektraSession()
        }
        _watermarkState.update {
            it.copy(
                spektraParams = cur.copy(
                    scanFilm = true,
                    cFilterNeutral = null,
                    mFilterNeutral = null,
                    yFilterNeutral = null,
                    mFilterShift = 0f,
                    yFilterShift = 0f
                ),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(30L)
    }

    fun selectSpektraFilmFormat(format: FilmFormatSpec) {
        recordStudioHistory()
        _watermarkState.update { it.copy(spektraParams = it.spektraParams.copy(filmFormat = format), fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(30L)
    }

    fun selectBwCameraFilter(filter: BwCameraFilter) {
        recordStudioHistory()
        _watermarkState.update { it.copy(spektraParams = it.spektraParams.copy(cameraFilter = filter), fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(30L)
    }

    fun updatePostTone(transform: (PostToneConfig) -> PostToneConfig) {
        recordStudioHistory("post_tone")
        _watermarkState.update { it.copy(postTone = transform(it.postTone), fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(16L)
    }

    fun resetPostTone() {
        recordStudioHistory()
        _watermarkState.update {
            it.copy(
                postTone = PostToneConfig(),
                selectedLocalMaskId = null,
                wbEyedropperActive = false,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
    }

    fun applyPsGradePreset(preset: PsGradePreset) {
        recordStudioHistory()
        _watermarkState.update {
            val nextTone = if (preset == PsGradePreset.NONE) {
                PostToneConfig()
            } else {
                preset.config.copy(localMasks = it.postTone.localMasks)
            }
            it.copy(
                postTone = nextTone,
                selectedLocalMaskId = if (preset == PsGradePreset.NONE) null else it.selectedLocalMaskId,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
        showToast(if (preset == PsGradePreset.NONE) "已清空全部 PS 混色参数" else "已套用 PS 混色：${preset.label}")
    }

    fun toggleWbEyedropper(forceOff: Boolean = false) {
        val st = _watermarkState.value
        val next = if (forceOff) false else !st.wbEyedropperActive
        if (next && st.gradedNoWatermarkBitmap == null && st.previewBitmap == null && st.sourceBitmap == null) {
            showToast("请先载入照片后再使用吸管校色")
            return
        }
        _watermarkState.update { it.copy(wbEyedropperActive = next, fullscreenPreview = if (next) false else it.fullscreenPreview) }
        if (next) {
            val isRaw = st.isRawSource && st.colorGradeMode == ColorGradeMode.SPEKTRA_DARKROOM
            showToast(
                if (isRaw) "吸管已开：点选或拖动中性灰/白区域校准 14-bit RAW 色温"
                else "吸管已开：点选或拖动中性灰/白区域自动校准白平衡"
            )
        }
    }

    fun applyWbEyedropperAt(normX: Float, normY: Float) {
        val st = _watermarkState.value
        val sampleBmp = (st.gradedNoWatermarkBitmap ?: st.previewBitmap ?: st.sourceBitmap)?.takeIf { !it.isRecycled } ?: return
        val isRawDarkroom = st.isRawSource && st.colorGradeMode == ColorGradeMode.SPEKTRA_DARKROOM
        val spk = st.spektraParams
        val curRawK = if (spk.rawCustomWb) spk.rawTempKelvin else st.asShotTempKelvin
        val curRawT = if (spk.rawCustomWb) spk.rawTint else st.asShotTint
        viewModelScope.launch {
            val res = withContext(Dispatchers.Default) {
                WhiteBalanceEyedropperSolver.solveAt(
                    bitmap = sampleBmp,
                    normX = normX,
                    normY = normY,
                    isRawDarkroomMode = isRawDarkroom,
                    currentPostTemp = st.postTone.temperature,
                    currentPostTint = st.postTone.tint,
                    currentRawTempKelvin = curRawK,
                    currentRawTint = curRawT
                )
            }
            if (res.isWarning) {
                showToast(res.warningMessage ?: "该取样点过亮或过暗，请换一个中性灰区域")
                return@launch
            }
            if (isRawDarkroom && res.newRawTempKelvin != null && res.newRawTint != null) {
                updateRawWhiteBalance(res.newRawTempKelvin, res.newRawTint)
                showToast(
                    String.format(
                        Locale.US,
                        "RAW 吸管校色 (%s) → %dK · 色调 %+.0f",
                        res.sampledHex,
                        res.newRawTempKelvin.toInt(),
                        res.newRawTint
                    )
                )
            } else if (res.newPostTemp != null && res.newPostTint != null) {
                updatePostTone { it.copy(temperature = res.newPostTemp, tint = res.newPostTint) }
                showToast(
                    String.format(
                        Locale.US,
                        "吸管校色 (%s) → 色温 %+.0f · 色调 %+.0f",
                        res.sampledHex,
                        res.newPostTemp * 100f,
                        res.newPostTint * 100f
                    )
                )
            }
        }
    }

    fun addLocalMask(type: LocalMaskType) {
        val curMasks = _watermarkState.value.postTone.localMasks
        if (curMasks.size >= LocalMaskItem.MAX_MASKS) {
            showToast("最多支持叠加 ${LocalMaskItem.MAX_MASKS} 个局部蒙版")
            return
        }
        recordStudioHistory()
        val id = "lm_${System.currentTimeMillis()}_${curMasks.size}"
        val newMask = when (type) {
            LocalMaskType.RADIAL -> LocalMaskItem.defaultRadial(id)
            LocalMaskType.LINEAR -> LocalMaskItem.defaultLinear(id)
        }
        _watermarkState.update { st ->
            st.copy(
                postTone = st.postTone.copy(localMasks = st.postTone.localMasks + newMask),
                selectedLocalMaskId = id,
                showLocalMaskOverlay = true,
                wbEyedropperActive = false,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        showToast(
            if (type == LocalMaskType.RADIAL) "已添加径向蒙版：拖动预览圆心移位，拖外圈绿点缩放"
            else "已添加线性渐变：拖动起点(实心)与终点(空心)控制范围"
        )
    }

    fun selectLocalMask(id: String?) {
        _watermarkState.update { it.copy(selectedLocalMaskId = id) }
    }

    fun updateLocalMask(id: String, coalesceTag: String = "local_mask", transform: (LocalMaskItem) -> LocalMaskItem) {
        recordStudioHistory(coalesceTag)
        _watermarkState.update { st ->
            val updated = st.postTone.localMasks.map { m -> if (m.id == id) transform(m) else m }
            st.copy(
                postTone = st.postTone.copy(localMasks = updated),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(16L)
    }

    fun removeLocalMask(id: String) {
        recordStudioHistory()
        _watermarkState.update { st ->
            val remaining = st.postTone.localMasks.filterNot { it.id == id }
            val nextSel = if (st.selectedLocalMaskId == id) remaining.lastOrNull()?.id else st.selectedLocalMaskId
            st.copy(
                postTone = st.postTone.copy(localMasks = remaining),
                selectedLocalMaskId = nextSel,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
    }

    fun toggleLocalMaskOverlay() {
        _watermarkState.update { it.copy(showLocalMaskOverlay = !it.showLocalMaskOverlay) }
    }

    fun clearAllLocalMasks() {
        if (_watermarkState.value.postTone.localMasks.isEmpty()) return
        recordStudioHistory()
        _watermarkState.update { st ->
            st.copy(
                postTone = st.postTone.copy(localMasks = emptyList()),
                selectedLocalMaskId = null,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
        showToast("已清空全部局部蒙版")
    }

    fun resetPsColorBalanceZone(zone: ColorBalanceZone) {
        recordStudioHistory()
        updatePostTone { pt ->
            when (zone) {
                ColorBalanceZone.SHADOWS -> pt.copy(shadowCyanRed = 0f, shadowMagentaGreen = 0f, shadowYellowBlue = 0f)
                ColorBalanceZone.MIDTONES -> pt.copy(midCyanRed = 0f, midMagentaGreen = 0f, midYellowBlue = 0f)
                ColorBalanceZone.HIGHLIGHTS -> pt.copy(highCyanRed = 0f, highMagentaGreen = 0f, highYellowBlue = 0f)
            }
        }
    }

    fun resetSpektraEnlargerFilters() {
        recordStudioHistory()
        _watermarkState.update {
            it.copy(
                spektraParams = it.spektraParams.copy(mFilterShift = 0f, yFilterShift = 0f),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
    }

    fun selectDiffusionFamily(family: DiffusionFilterFamily) {
        recordStudioHistory()
        _watermarkState.update { it.copy(spektraParams = it.spektraParams.copy(diffusionFamily = family), fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(30L)
    }

    fun selectLightLeakKind(kind: LightLeakKind) {
        recordStudioHistory()
        _watermarkState.update { it.copy(spektraParams = it.spektraParams.copy(leakKind = kind), fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(30L)
    }

    fun randomizeLightLeakSeed() {
        val nextSeed = ((System.nanoTime() and 0x7FFFFFFFL) % 99999L).toInt().coerceAtLeast(1)
        _watermarkState.update {
            it.copy(
                spektraParams = it.spektraParams.copy(leakSeed = nextSeed),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(20L)
    }

    fun updateRawWhiteBalance(tempKelvin: Float, tint: Float) {
        recordStudioHistory("raw_wb")
        _watermarkState.update {
            it.copy(
                spektraParams = it.spektraParams.copy(
                    rawCustomWb = true,
                    rawTempKelvin = tempKelvin.coerceIn(2200f, 12000f),
                    rawTint = tint.coerceIn(-100f, 100f)
                ),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(120L)
    }

    fun resetRawWhiteBalanceToAsShot() {
        recordStudioHistory()
        val st = _watermarkState.value
        _watermarkState.update {
            it.copy(
                spektraParams = it.spektraParams.copy(
                    rawCustomWb = false,
                    rawTempKelvin = st.asShotTempKelvin,
                    rawTint = st.asShotTint
                ),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(30L)
    }

    fun toggleSpektraAutoExposure() {
        recordStudioHistory()
        val cur = _watermarkState.value.spektraParams
        val nextAuto = !cur.autoExposure
        val hadSceneLat = cur.sceneLatitudeActive
        if (nextAuto && hadSceneLat) {
            releaseSpektraSession()
        }
        _watermarkState.update { st ->
            st.copy(
                spektraParams = st.spektraParams.copy(
                    autoExposure = nextAuto,
                    exposureCompEv = 0f,
                    sceneLatitudeActive = if (nextAuto) false else st.spektraParams.sceneLatitudeActive,
                    sceneLatitudeDeltaJson = if (nextAuto) null else st.spektraParams.sceneLatitudeDeltaJson
                ),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
        showToast(
            when {
                nextAuto && hadSceneLat -> "已开启自动曝光（已自动关闭场景置位避免曝光冲突）"
                nextAuto -> "已开启自动曝光"
                else -> "已关闭自动曝光（切换为手动曝光 0.00 EV）"
            }
        )
    }

    fun toggleSceneLatitudeAutoFit() {
        val st = _watermarkState.value
        val cur = st.spektraParams
        if (cur.sceneLatitudeActive) {
            recordStudioHistory()
            releaseSpektraSession()
            val restoreAuto = autoExposureBeforeSceneLat
            val restoreEv = if (restoreAuto) 0f else manualEvBeforeSceneLat
            _watermarkState.update {
                it.copy(
                    spektraParams = it.spektraParams.copy(
                        sceneLatitudeActive = false,
                        sceneLatitudeDeltaJson = null,
                        autoExposure = restoreAuto,
                        exposureCompEv = restoreEv
                    ),
                    fullscreenHighResBitmap = null,
                    fullscreenHighResNoWmBitmap = null
                )
            }
            triggerWatermarkPreview(20L)
            showToast(if (restoreAuto) "已关闭场景置位，恢复自动曝光与胶片原生反差" else "已关闭大光比场景置位，恢复胶片原生反差")
            return
        }
        if (!st.isRawSource) {
            showToast("提示：JPG 已过机内动态范围压缩，大光比场景置位仅推荐用于 14-bit RAW（JPG 建议用 PS混色高光/阴影调节）")
            return
        }
        viewModelScope.launch {
            _watermarkState.update { it.copy(isRendering = true) }
            val resultPair = withContext(Dispatchers.IO) {
                spektraSessionMutex.withLock {
                    val handle = ensureSpektraPreviewSessionOpenedLocked(_watermarkState.value)
                    if (handle == 0L) return@withLock null
                    val latReply = SpektraNativeBridge.nativeSceneLatitude(handle, null)
                    val lat = SpektraNativeBridge.parseLatitudeReadout(latReply) ?: return@withLock (null to null)
                    if (!lat.fitValid || lat.fitParamsDeltaJson.isNullOrBlank()) return@withLock (lat to null)
                    var extractedEv: Float? = null
                    val cleanedDeltaStr = try {
                        val dObj = JSONObject(lat.fitParamsDeltaJson)
                        if (dObj.has("exposure_compensation_ev")) {
                            val v = dObj.optDouble("exposure_compensation_ev", Double.NaN)
                            if (v.isFinite()) extractedEv = v.toFloat().coerceIn(-4f, 4f)
                            dObj.remove("exposure_compensation_ev")
                        }
                        dObj.remove("auto_exposure")
                        dObj.toString()
                    } catch (_: Exception) {
                        lat.fitParamsDeltaJson
                    }
                    val targetEv: Float = extractedEv ?: if (cur.autoExposure) {
                        val solveReply = SpektraNativeBridge.nativeSolve(handle, "exposure")
                        if (solveReply.startsWith("OK|")) {
                            try {
                                val obj = JSONObject(solveReply.removePrefix("OK|"))
                                val solved = obj.optJSONObject("solved_params") ?: obj
                                val ev = solved.optDouble("exposure_compensation_ev", Double.NaN)
                                if (ev.isFinite()) ev.toFloat().coerceIn(-3.5f, 3.5f) else cur.exposureCompEv
                            } catch (_: Exception) {
                                cur.exposureCompEv
                            }
                        } else cur.exposureCompEv
                    } else {
                        cur.exposureCompEv
                    }
                    lat to (cleanedDeltaStr to targetEv)
                }
            }
            if (resultPair == null) {
                _watermarkState.update { it.copy(isRendering = false) }
                return@launch
            }
            val (lat, payload) = resultPair
            if (lat != null && payload != null) {
                val (cleanedDeltaStr, targetEv) = payload
                recordStudioHistory()
                autoExposureBeforeSceneLat = cur.autoExposure
                manualEvBeforeSceneLat = cur.exposureCompEv
                _watermarkState.update {
                    it.copy(
                        spektraLatitude = lat,
                        spektraParams = it.spektraParams.copy(
                            autoExposure = false,
                            exposureCompEv = targetEv,
                            sceneLatitudeActive = true,
                            sceneLatitudeDeltaJson = cleanedDeltaStr
                        ),
                        fullscreenHighResBitmap = null,
                        fullscreenHighResNoWmBitmap = null
                    )
                }
                showToast(
                    String.format(
                        Locale.US,
                        "已开启场景置位（已自动切换手动锁定 %+.2f EV · 高光拉回 %.1f）",
                        targetEv,
                        lat.suggestedHighlightPullBack
                    )
                )
                triggerWatermarkPreview(0L)
            } else {
                _watermarkState.update { it.copy(isRendering = false) }
                showToast("当前画面光比已在胶片原生宽容度内，无需额外压缩")
            }
        }
    }

    private fun captureStudioSnapshot(): StudioEditSnapshot {
        val s = _watermarkState.value
        return StudioEditSnapshot(
            colorGradeMode = s.colorGradeMode,
            selectedLutId = s.selectedLutId,
            lutIntensity = s.lutIntensity,
            spektraParams = s.spektraParams,
            postTone = s.postTone,
            cropConfig = s.cropConfig,
            config = s.config,
            autoExposureBeforeSceneLat = autoExposureBeforeSceneLat,
            manualEvBeforeSceneLat = manualEvBeforeSceneLat
        )
    }

    private fun recordStudioHistory(coalesceTag: String = "") {
        studioHistory.record(captureStudioSnapshot(), coalesceTag)
    }

    private fun clearStudioHistory() {
        studioHistory.clear()
    }

    fun undoStudioEdit() {
        val prev = studioHistory.undo(captureStudioSnapshot()) ?: return
        applyStudioSnapshot(prev)
        showToast("已撤销上一步调整")
    }

    fun redoStudioEdit() {
        val next = studioHistory.redo(captureStudioSnapshot()) ?: return
        applyStudioSnapshot(next)
        showToast("已重做调整")
    }

    private fun applyStudioSnapshot(snap: StudioEditSnapshot) {
        val cur = _watermarkState.value.spektraParams
        if (cur.cFilterNeutral != snap.spektraParams.cFilterNeutral ||
            cur.mFilterNeutral != snap.spektraParams.mFilterNeutral ||
            cur.yFilterNeutral != snap.spektraParams.yFilterNeutral ||
            cur.sceneLatitudeActive != snap.spektraParams.sceneLatitudeActive ||
            cur.sceneLatitudeDeltaJson != snap.spektraParams.sceneLatitudeDeltaJson
        ) {
            releaseSpektraSession()
        }
        autoExposureBeforeSceneLat = snap.autoExposureBeforeSceneLat
        manualEvBeforeSceneLat = snap.manualEvBeforeSceneLat
        _watermarkState.update {
            it.copy(
                colorGradeMode = snap.colorGradeMode,
                selectedLutId = snap.selectedLutId,
                lutIntensity = snap.lutIntensity,
                spektraParams = snap.spektraParams,
                postTone = snap.postTone,
                cropConfig = snap.cropConfig,
                config = snap.config,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        repo.prefsStore.saveWatermarkPrefs(snap.config)
        triggerWatermarkPreview(0L)
    }

    fun updateSpektraParams(transform: (SpektraDarkroomParams) -> SpektraDarkroomParams) {
        recordStudioHistory("spektra_slider")
        _watermarkState.update { it.copy(spektraParams = transform(it.spektraParams), fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(45L)
    }

    fun saveCurrentDarkroomRecipe(name: String) {
        val clean = name.trim()
        if (clean.isBlank()) { showToast("请输入配方名称"); return }
        val recipe = SavedDarkroomRecipe(
            id = "rec_${System.currentTimeMillis()}",
            name = clean.take(18),
            params = _watermarkState.value.spektraParams,
            postTone = _watermarkState.value.postTone.copy(localMasks = emptyList())
        )
        val updated = (listOf(recipe) + _darkroomRecipes.value).take(20)
        _darkroomRecipes.value = updated
        repo.prefsStore.saveDarkroomRecipes(updated)
        showToast("已收藏暗房配方：$clean")
    }

    fun applyDarkroomRecipe(recipe: SavedDarkroomRecipe) {
        recordStudioHistory()
        val cur = _watermarkState.value.spektraParams
        if (cur.sceneLatitudeActive || cur.cFilterNeutral != null || cur.mFilterNeutral != null || cur.yFilterNeutral != null) {
            releaseSpektraSession()
        }
        val recipeStock = SpektraCatalog.findFilm(recipe.params.filmStockId)
        _watermarkState.update {
            it.copy(
                colorGradeMode = ColorGradeMode.SPEKTRA_DARKROOM,
                spektraParams = recipe.params.copy(
                    tungsten85bActive = if (recipeStock.isTungsten) recipe.params.tungsten85bActive else false,
                    rawCustomWb = cur.rawCustomWb,
                    rawTempKelvin = cur.rawTempKelvin,
                    rawTint = cur.rawTint
                ),
                postTone = recipe.postTone,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
        showToast("已套用配方：${recipe.name}")
    }

    fun deleteDarkroomRecipe(id: String) {
        val updated = _darkroomRecipes.value.filterNot { it.id == id }
        _darkroomRecipes.value = updated
        repo.prefsStore.saveDarkroomRecipes(updated)
    }

    fun solveSpektraAutoBalance() {
        if (_watermarkState.value.spektraSolving) return
        viewModelScope.launch {
            _watermarkState.update { it.copy(spektraSolving = true, isRendering = true) }
            val solveReply = withContext(Dispatchers.IO) {
                spektraSessionMutex.withLock {
                    val handle = ensureSpektraPreviewSessionOpenedLocked(_watermarkState.value)
                    if (handle == 0L) return@withLock null
                    SpektraNativeBridge.nativeSolve(handle, "exposure")
                }
            }
            if (solveReply == null) {
                _watermarkState.update { it.copy(spektraSolving = false, isRendering = false) }
                showToast("暗房引擎尚未就绪：${_watermarkState.value.spektraError ?: "请检查 Vulkan 支持"}")
                return@launch
            }
            if (solveReply.startsWith("OK|")) {
                try {
                    val obj = JSONObject(solveReply.removePrefix("OK|"))
                    val solved = obj.optJSONObject("solved_params") ?: obj
                    val ev = solved.optDouble("exposure_compensation_ev", Double.NaN)
                    val curParams = _watermarkState.value.spektraParams
                    val evClean = if (ev.isFinite()) ev.toFloat().coerceIn(-3.0f, 3.0f) else curParams.exposureCompEv
                    recordStudioHistory()
                    if (curParams.sceneLatitudeActive ||
                        curParams.cFilterNeutral != null ||
                        curParams.mFilterNeutral != null ||
                        curParams.yFilterNeutral != null
                    ) {
                        releaseSpektraSession()
                    }
                    _watermarkState.update { st ->
                        val p = st.spektraParams
                        st.copy(
                            spektraParams = p.copy(
                                autoExposure = false,
                                exposureCompEv = evClean,
                                sceneLatitudeActive = false,
                                sceneLatitudeDeltaJson = null,
                                cFilterNeutral = null,
                                mFilterNeutral = null,
                                yFilterNeutral = null
                            ),
                            spektraSolving = false,
                            fullscreenHighResBitmap = null,
                            fullscreenHighResNoWmBitmap = null
                        )
                    }
                    showToast(String.format(Locale.US, "已校准胶片曝光 (%+.2f EV · 保持原厂发色不偏色)", evClean))
                    triggerWatermarkPreview(0L)
                } catch (_: Exception) {
                    _watermarkState.update { it.copy(spektraSolving = false, isRendering = false) }
                }
            } else {
                _watermarkState.update { it.copy(spektraSolving = false, isRendering = false) }
                showToast("自动曝光求解失败: ${solveReply.removePrefix("ERR|")}")
            }
        }
    }

    fun setSpektraPushPull(stops: Int) {
        val clamped = stops.coerceIn(-1, 2)
        if (_watermarkState.value.spektraParams.pushPullStops == clamped) return
        recordStudioHistory()
        _watermarkState.update { st ->
            st.copy(
                spektraParams = st.spektraParams.copy(pushPullStops = clamped),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(20L)
        val desc = when (clamped) {
            -1 -> "减冲 -1：缩短显影 · 柔和低反差 · 极细颗粒"
            1 -> "迫冲 +1：延长显影 · 反差更硬朗 · 颗粒微增"
            2 -> "迫冲 +2：高反差暗房颗粒 · 适合弱光纪实"
            else -> "标准冲洗 0：还原胶片出厂标准反差与颗粒"
        }
        showToast(desc)
    }

    fun toggleSpektraTungsten85b() {
        recordStudioHistory()
        val next = !_watermarkState.value.spektraParams.tungsten85bActive
        _watermarkState.update { st ->
            st.copy(
                spektraParams = st.spektraParams.copy(tungsten85bActive = next),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(15L)
        showToast(if (next) "已开启 85B 日光校冷（适度中和灯光片冷青，保持白场干净不发黄）" else "已关闭 85B 校冷，恢复 3200K 灯光片冷调")
    }

    fun toggleClippingWarning() {
        val next = !_watermarkState.value.showClippingWarning
        _watermarkState.update { it.copy(showClippingWarning = next, clippingPreviewBitmap = if (next) it.clippingPreviewBitmap else null) }
        if (next) {
            val target = _watermarkState.value.gradedNoWatermarkBitmap ?: _watermarkState.value.previewBitmap
            if (target != null) {
                viewModelScope.launch {
                    val overlay = PostDarkroomAdjuster.renderClippingOverlay(target)
                    _watermarkState.update { st -> if (st.showClippingWarning) st.copy(clippingPreviewBitmap = overlay) else st }
                }
            }
            showToast("溢出提示已开：红=死白过曝 · 橙=单通道溢出 · 蓝=死黑欠曝（仅预览显示）")
        }
    }

    fun toggleSpektraDisplayCalibrate() {
        recordStudioHistory()
        val next = !_watermarkState.value.spektraParams.displayToneCalibrate
        _watermarkState.update { st ->
            st.copy(
                spektraParams = st.spektraParams.copy(displayToneCalibrate = next),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
        showToast(if (next) "已开启暗房屏幕通透校准（自动修正相纸左偏，保持色相不变）" else "已切换为原始光学相纸密度输出")
    }

    fun resetSpektraToFactoryColor() {
        recordStudioHistory()
        releaseSpektraSession()
        _watermarkState.update { st ->
            st.copy(
                spektraParams = st.spektraParams.copy(
                    autoExposure = true,
                    exposureCompEv = 0f,
                    printBrightnessEv = 0f,
                    cFilterNeutral = null,
                    mFilterNeutral = null,
                    yFilterNeutral = null,
                    mFilterShift = 0f,
                    yFilterShift = 0f,
                    pushPullStops = 0,
                    tungsten85bActive = false,
                    sceneLatitudeActive = false,
                    sceneLatitudeDeltaJson = null
                ),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(0L)
        showToast("已还原当前胶片原厂发色与曝光")
    }

    // ---------------------------------------------------------
    // Studio Pipeline (Crop / Straighten / LUT / Spektra / Watermark + EXIF Writeback!)
    // ---------------------------------------------------------
    fun updateWatermarkConfig(transform: (WatermarkConfig) -> WatermarkConfig) {
        recordStudioHistory("wm_cfg")
        val next = transform(_watermarkState.value.config)
        _watermarkState.update { it.copy(config = next, fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        repo.prefsStore.saveWatermarkPrefs(next)
        triggerWatermarkPreview(35L)
    }

    private fun scaleBitmapToMaxEdge(src: Bitmap, maxLongEdge: Int): Bitmap =
        DarkroomPipelineEngine.scaleBitmapToMaxEdge(src, maxLongEdge)

    fun updateCropAspectRatio(ratio: CropAspectRatio) {
        recordStudioHistory()
        _watermarkState.update {
            it.copy(
                cropConfig = it.cropConfig.copy(aspectRatio = ratio, panX = 0f, panY = 0f),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(35L)
    }

    fun updateStraightenDegrees(deg: Float, deferRender: Boolean = false) {
        recordStudioHistory("crop_straighten")
        val clamped = ((deg * 10f).roundToInt() / 10f).coerceIn(-15f, 15f)
        _watermarkState.update {
            it.copy(
                cropConfig = it.cropConfig.copy(straightenDegrees = clamped),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        if (!deferRender) triggerWatermarkPreview(40L)
    }

    fun updateCropPanZoom(cropZoom: Float, panX: Float, panY: Float) {
        recordStudioHistory("crop_pan_zoom")
        _watermarkState.update {
            it.copy(
                cropConfig = it.cropConfig.copy(
                    cropZoom = cropZoom.coerceIn(1f, 4f),
                    panX = panX.coerceIn(-1f, 1f),
                    panY = panY.coerceIn(-1f, 1f)
                ),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
    }

    fun commitCropPreview() {
        triggerWatermarkPreview(0L)
    }

    fun prepareCropStagePreview() {
        val st = _watermarkState.value
        val cachedBase = cachedUnCroppedPreToneBitmap?.takeIf { !it.isRecycled }
        val fallbackSrc = st.sourceBitmap?.takeIf { !it.isRecycled }
        val base = cachedBase ?: fallbackSrc ?: return
        val effTone = resolveEffectivePostTone(st)
        viewModelScope.launch(Dispatchers.Default) {
            val working = if (cachedBase != null) base else scaleBitmapToMaxEdge(base, 1600)
            val gradedUncropped = try {
                if (effTone.isIdentity) {
                    working.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    PostDarkroomAdjuster.apply(source = working, tone = effTone, showVintageDate = false)
                }
            } finally {
                if (working !== base && !working.isRecycled) working.recycle()
            }
            if (gradedUncropped != null) {
                _watermarkState.update { it.copy(unCroppedGradedBitmap = gradedUncropped) }
            }
        }
    }

    fun rotateQuarterTurn() {
        recordStudioHistory()
        _watermarkState.update {
            it.copy(
                cropConfig = it.cropConfig.copy(
                    quarterTurns = (it.cropConfig.quarterTurns + 1) % 4,
                    panX = 0f,
                    panY = 0f
                ),
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null
            )
        }
        triggerWatermarkPreview(20L)
    }

    fun resetCropAndStraighten() {
        recordStudioHistory()
        _watermarkState.update { it.copy(cropConfig = CropStraightenConfig(), fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        triggerWatermarkPreview(20L)
    }

    fun refreshFullscreenHighRes() {
        val st = _watermarkState.value
        if (st.isLoadingFullscreenHd || (st.sourceBitmap == null && !st.isRawSource)) return
        val captureRev = studioEditRevision.get()
        fullscreenHdJob?.cancel()
        fullscreenHdJob = viewModelScope.launch {
            _watermarkState.update { it.copy(isLoadingFullscreenHd = true) }
            try {
                watermarkRenderJob?.cancel()
                val hdNoWmState = st.copy(config = st.config.copy(highQualityExport = false, watermarkEnabled = false))
                val hdNoWmBmp = renderFullPipeline(hdNoWmState, isExport = true, exportMaxEdgeOverride = 2800)?.first
                val hdFinalBmp = if (hdNoWmBmp != null && st.config.watermarkEnabled) {
                    PentaxWatermarkRenderer.render(hdNoWmBmp, st.config.copy(highQualityExport = false))
                } else hdNoWmBmp
                if (!isActive || studioEditRevision.get() != captureRev) {
                    if (hdFinalBmp != null && hdFinalBmp !== hdNoWmBmp && !hdFinalBmp.isRecycled) hdFinalBmp.recycle()
                    if (hdNoWmBmp != null && !hdNoWmBmp.isRecycled) hdNoWmBmp.recycle()
                    return@launch
                }
                _watermarkState.update {
                    it.copy(
                        fullscreenHighResBitmap = hdFinalBmp ?: it.fullscreenHighResBitmap,
                        fullscreenHighResNoWmBitmap = hdNoWmBmp ?: it.fullscreenHighResNoWmBitmap
                    )
                }
                if (hdFinalBmp != null) {
                    showToast("高清局部检视已就绪 (${hdFinalBmp.width}×${hdFinalBmp.height})，可放大至 8× 查看细节")
                } else {
                    showToast("高清检视渲染失败，请重试")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: OutOfMemoryError) {
                System.gc()
                showToast("当前可用内存不足，无法加载 2800px 高清检视")
            } catch (t: Throwable) {
                showToast("高清检视加载失败: ${t.localizedMessage ?: t.javaClass.simpleName}")
            } finally {
                _watermarkState.update { it.copy(isLoadingFullscreenHd = false) }
            }
        }
    }

    fun selectLutPreset(id: String) {
        recordStudioHistory()
        _watermarkState.update { it.copy(selectedLutId = id, fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        repo.prefsStore.saveSelectedLutId(id)
        triggerWatermarkPreview(25L)
    }

    fun updateLutIntensity(intensity: Float) {
        recordStudioHistory("lut_intensity")
        val clamped = intensity.coerceIn(0f, 1f)
        _watermarkState.update { it.copy(lutIntensity = clamped, fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
        repo.prefsStore.saveLutIntensity(clamped)
        triggerWatermarkPreview(40L)
    }

    fun importCustomCubeLut(uri: Uri) {
        viewModelScope.launch {
            CubeLutEngine.importCubeFile(getApplication(), uri)
                .onSuccess { preset ->
                    val all = CubeLutEngine.listAllPresets(getApplication())
                    _watermarkState.update {
                        it.copy(
                            colorGradeMode = ColorGradeMode.CUBE_LUT,
                            availableLuts = all,
                            selectedLutId = preset.id,
                            fullscreenHighResBitmap = null,
                            fullscreenHighResNoWmBitmap = null
                        )
                    }
                    repo.prefsStore.saveSelectedLutId(preset.id)
                    triggerWatermarkPreview(0L)
                    showToast("已导入 3D LUT：${preset.name}")
                }
                .onFailure { err -> showToast("导入 LUT 失败：${err.localizedMessage}") }
        }
    }

    fun deleteCustomLut(preset: LutPreset) {
        if (CubeLutEngine.deleteCustomLut(preset)) {
            val all = CubeLutEngine.listAllPresets(getApplication())
            val nextId = if (_watermarkState.value.selectedLutId == preset.id) CubeLutEngine.ID_NONE else _watermarkState.value.selectedLutId
            _watermarkState.update {
                it.copy(
                    availableLuts = all,
                    selectedLutId = nextId,
                    fullscreenHighResBitmap = null,
                    fullscreenHighResNoWmBitmap = null
                )
            }
            repo.prefsStore.saveSelectedLutId(nextId)
            triggerWatermarkPreview(0L)
            showToast("已删除自定义 LUT：${preset.name}")
        }
    }

    fun setWatermarkFullscreen(open: Boolean) { _watermarkState.update { it.copy(fullscreenPreview = open) } }

    private fun enrichExifWithManualLens(exif: PhotoExif): PhotoExif {
        val curLens = exif.lensModel.trim()
        val isMissingOrGeneric = curLens.isBlank() ||
            curLens.equals("Manual Lens", ignoreCase = true) ||
            curLens.equals("Unknown", ignoreCase = true) ||
            curLens.equals("M-Lens", ignoreCase = true) ||
            curLens.equals("A-Lens", ignoreCase = true) ||
            curLens.equals("K-Lens", ignoreCase = true) ||
            curLens.startsWith("---")
        if (!isMissingOrGeneric) return exif
        val focalMm = Regex("""(\d+(?:\.\d+)?)""").find(exif.focalLength)
            ?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.roundToInt() ?: return exif
        val mapped = _manualLensFocalMap.value[focalMm] ?: return exif
        return exif.copy(lensModel = mapped)
    }

    fun setManualLensMapping(focalMm: Int, lensName: String) {
        val clean = lensName.trim()
        if (focalMm !in 8..1200 || clean.isBlank()) {
            showToast("请输入有效焦距 (8–1200mm) 和镜头名称")
            return
        }
        val next = LinkedHashMap(_manualLensFocalMap.value).apply { put(focalMm, clean) }
        val sorted = linkedMapOf<Int, String>().apply {
            next.entries.sortedBy { it.key }.forEach { (k, v) -> put(k, v) }
        }
        _manualLensFocalMap.value = sorted
        repo.prefsStore.saveManualLensFocalMap(sorted)
        showToast("已绑定手动头映射：${focalMm}mm → $clean")
    }

    fun removeManualLensMapping(focalMm: Int) {
        val next = LinkedHashMap(_manualLensFocalMap.value).apply { remove(focalMm) }
        _manualLensFocalMap.value = next
        repo.prefsStore.saveManualLensFocalMap(next)
    }

    fun addLensPreset(name: String) {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return
        val updated = (listOf(trimmed) + _lensPresets.value).distinct().take(8)
        _lensPresets.value = updated
        repo.prefsStore.saveLensPresets(updated)
        showToast("已保存常用镜头：$trimmed")
    }

    fun removeLensPreset(name: String) {
        val updated = _lensPresets.value.filterNot { it == name }
        _lensPresets.value = updated
        repo.prefsStore.saveLensPresets(updated)
    }

    fun loadLocalPhotoForWatermark(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _watermarkState.update { it.copy(isRendering = true) }
            val ctx = getApplication<Application>()
            try {
                val rawBytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("无法读取该图片")
                val bmp = BitmapOrientationUtil.decodeOrientedBitmap(rawBytes)
                    ?: error("无法解码图片格式（如为 PEF/DNG 请点击顶部「RAW」按钮导入）")
                val parsedExif = enrichExifWithManualLens(PentaxExifReader.parse(rawBytes))
                val nextConfig = WatermarkConfig.fromExif(parsedExif, _watermarkState.value.config)

                backgroundRawUpgradeJob?.cancel(); backgroundRawUpgradeJob = null
                clearStudioHistory()
                releaseSpektraSession()
                _watermarkState.update { state ->
                    state.copy(
                        sourceBitmap = bmp,
                        sourceCameraPhoto = null,
                        sourceRawPath = null,
                        isRawSource = false,
                        unCroppedGradedBitmap = bmp,
                        croppedOriginalBitmap = null,
                        gradedNoWatermarkBitmap = null,
                        clippingPreviewBitmap = null,
                        pendingRawPhoto = null,
                        backgroundRawProgress = null,
                        backgroundRawSpeedText = "",
                        fullscreenHighResBitmap = null,
                        fullscreenHighResNoWmBitmap = null,
                        sourceFileName = resolveUriDisplayName(uri).ifBlank { "PENTAX_${System.currentTimeMillis() % 100000}.jpg" },
                        config = nextConfig,
                        cropConfig = CropStraightenConfig(),
                        postTone = state.postTone.copy(localMasks = emptyList()),
                        selectedLocalMaskId = null,
                        wbEyedropperActive = false,
                        spektraParams = state.spektraParams.copy(
                            rawCustomWb = false,
                            autoExposure = true,
                            exposureCompEv = 0f,
                            cFilterNeutral = null,
                            mFilterNeutral = null,
                            yFilterNeutral = null,
                            sceneLatitudeActive = false,
                            sceneLatitudeDeltaJson = null
                        ),
                        spektraLatitude = null
                    )
                }
                triggerWatermarkPreview(0L)
                if (nextConfig.lensTitle.isBlank()) showToast("已读取拍摄参数；无镜头元数据，水印自动隐藏镜头栏")
                else showToast("已识别镜头：${nextConfig.lensTitle}")
            } catch (_: OutOfMemoryError) {
                System.gc()
                _watermarkState.update { it.copy(isRendering = false) }
                showToast("图片分辨率过大，系统可用内存不足，请清理后台后重试")
            } catch (e: Exception) {
                _watermarkState.update { it.copy(isRendering = false) }
                showToast("读取相册照片失败: ${e.localizedMessage}")
            }
        }
    }

    fun loadLocalRawForStudio(uri: Uri) {
        backgroundRawUpgradeJob?.cancel()
        backgroundRawUpgradeJob = null
        viewModelScope.launch(Dispatchers.IO) {
            _watermarkState.update {
                it.copy(
                    colorGradeMode = ColorGradeMode.SPEKTRA_DARKROOM,
                    isRendering = true,
                    pendingRawPhoto = null,
                    backgroundRawProgress = null,
                    backgroundRawSpeedText = "",
                    clippingPreviewBitmap = null,
                    spektraStatusText = "正在读取本地 RAW 文件..."
                )
            }
            val ctx = getApplication<Application>()
            try {
                val displayName = resolveUriDisplayName(uri).ifBlank { "PENTAX_RAW_${System.currentTimeMillis() % 10000}.DNG" }
                val rawDir = rawStudioCacheDir().apply { mkdirs() }
                trimRawStudioSessionCache(keepCount = 2)
                val outFile = File(rawDir, displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_"))

                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(outFile).use { output -> input.copyTo(output) }
                } ?: error("无法读取 RAW 文件流")

                val headBytes = outFile.inputStream().use { ins ->
                    val buf = ByteArray(minOf(outFile.length(), 262_144L).toInt())
                    val n = ins.read(buf)
                    if (n > 0) buf.copyOf(n) else ByteArray(0)
                }
                val parsedExif = PentaxExifReader.parse(headBytes)
                openRawFileIntoStudio(outFile, displayName, parsedExif)
            } catch (e: Exception) {
                _watermarkState.update { it.copy(isRendering = false) }
                showToast("导入 RAW 失败: ${e.localizedMessage}")
            }
        }
    }

    private suspend fun openRawFileIntoStudio(rawFile: File, displayName: String, parsedExif: PhotoExif, sourceCamPhoto: CameraPhoto? = null) {
        releaseSpektraSession()
        val (fallbackBmp, asShotWb) = withContext(Dispatchers.IO) {
            if (SpektraNativeBridge.isNativeLibraryLoaded) {
                val wbReply = SpektraNativeBridge.nativeReadRawAsShotWb(rawFile.absolutePath)
                val wbPair = SpektraNativeBridge.parseAsShotWb(wbReply)
                val preview = SpektraNativeBridge.nativeDecodeRawPreview(rawFile.absolutePath, 1600)
                preview to wbPair
            } else null to (5500f to 0f)
        }
        clearStudioHistory()
        val nextCfg = WatermarkConfig.fromExif(enrichExifWithManualLens(parsedExif), _watermarkState.value.config)
        _watermarkState.update { state ->
            state.copy(
                sourceBitmap = fallbackBmp ?: state.sourceBitmap,
                sourceCameraPhoto = sourceCamPhoto,
                sourceRawPath = rawFile.absolutePath,
                isRawSource = true,
                pendingRawPhoto = null,
                backgroundRawProgress = null,
                backgroundRawSpeedText = "",
                unCroppedGradedBitmap = fallbackBmp ?: state.sourceBitmap,
                croppedOriginalBitmap = null,
                gradedNoWatermarkBitmap = null,
                        clippingPreviewBitmap = null,
                fullscreenHighResBitmap = null,
                fullscreenHighResNoWmBitmap = null,
                sourceFileName = displayName,
                colorGradeMode = ColorGradeMode.SPEKTRA_DARKROOM,
                config = nextCfg,
                cropConfig = CropStraightenConfig(),
                postTone = state.postTone.copy(localMasks = emptyList()),
                selectedLocalMaskId = null,
                wbEyedropperActive = false,
                asShotTempKelvin = asShotWb.first,
                asShotTint = asShotWb.second,
                spektraParams = state.spektraParams.copy(
                    rawCustomWb = false,
                    rawTempKelvin = asShotWb.first,
                    rawTint = asShotWb.second,
                    autoExposure = true,
                    exposureCompEv = 0f,
                    cFilterNeutral = null,
                    mFilterNeutral = null,
                    yFilterNeutral = null,
                    sceneLatitudeActive = false,
                    sceneLatitudeDeltaJson = null
                ),
                spektraLatitude = null
            )
        }
        showToast("LibRaw 半尺寸高速预览已载入：$displayName (${asShotWb.first.toInt()}K)")
        triggerWatermarkPreview(0L)
    }

    private fun resolveUriDisplayName(uri: Uri): String {
        return try {
            getApplication<Application>().contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else "" }
                .orEmpty()
        } catch (_: Exception) { "" }
    }

    private suspend fun renderSpektraStage(
        state: WatermarkEditorState,
        isExport: Boolean,
        overrideSourceBitmap: Bitmap? = null,
        exportMaxEdgeOverride: Int? = null
    ): Bitmap? = withContext(Dispatchers.IO) {
        val p = state.spektraParams
        val surroundMode = p.resolveViewingSurroundMode()

        if (isExport) {
            if (!ensureSpektraEngineReady()) return@withContext null
            val res = DarkroomPipelineEngine.renderSpektraExportBitmap(
                state = state,
                overrideSourceBitmap = overrideSourceBitmap,
                exportMaxEdgeOverride = exportMaxEdgeOverride,
                onStatus = { status -> _watermarkState.update { it.copy(spektraStatusText = status) } }
            )
            val srcTag = if (state.isRawSource) "14-bit RAW 高速预览" else "JPG 线性还原"
            _watermarkState.update {
                it.copy(spektraStatusText = "${it.spektraDeviceName.ifBlank { "Vulkan GPU" }} · $srcTag")
            }
            return@withContext res.onFailure { err ->
                _watermarkState.update { it.copy(spektraError = err.localizedMessage ?: "暗房导出渲染失败") }
            }.getOrNull()
        }

        // Fast interactive live preview (capped <= 1600px, deterministic viewing-surround adaptation!)
        spektraSessionMutex.withLock {
            val handle = ensureSpektraPreviewSessionOpenedLocked(state)
            if (handle == 0L) return@withLock null

            val prev = lastAppliedSpektraParams
            val printOnlyDelta = (prev != null && p.isPrintOnlyDeltaFrom(prev) && spektraHasRenderedLive)

            val deltaJson = if (printOnlyDelta && prev != null) {
                p.toPrintOnlyEngineJson(prev)
            } else {
                p.toEngineJson()
            }
            val setReply = SpektraNativeBridge.nativeSetParams(handle, deltaJson)
            if (!setReply.startsWith("OK|")) {
                _watermarkState.update { it.copy(spektraError = setReply.removePrefix("ERR|")) }
                return@withLock null
            }

            // Preview source is already capped to <=1600px/1800px; render with "full" tier so shader precision,
            // halation/diffusion, and tone match 36.4MP export 100% identically!
            val bmp = SpektraNativeBridge.nativeRenderToBitmap(
                handle = handle,
                tier = "full",
                reprintOnly = printOnlyDelta,
                surroundMode = surroundMode
            )
            if (bmp != null) {
                lastAppliedSpektraParams = p
                spektraHasRenderedLive = true
                if (!printOnlyDelta) {
                    val latReply = SpektraNativeBridge.nativeSceneLatitude(handle, null)
                    SpektraNativeBridge.parseLatitudeReadout(latReply)?.let { lat ->
                        _watermarkState.update { it.copy(spektraLatitude = lat) }
                    }
                }
            } else {
                val err = SpektraNativeBridge.nativeGetLastError().ifBlank { "Vulkan 渲染失败" }
                _watermarkState.update { it.copy(spektraError = err, spektraStatusText = err) }
            }
            bmp
        }
    }

    private fun resolveEffectiveRawWb(state: WatermarkEditorState): Triple<Boolean, Float, Float> =
        DarkroomPipelineEngine.resolveEffectiveRawWb(state)

    private fun resolveEffectivePostTone(state: WatermarkEditorState): PostToneConfig =
        DarkroomPipelineEngine.resolveEffectivePostTone(state)

    private fun buildPreToneCacheKey(state: WatermarkEditorState): String {
        return buildString {
            append(System.identityHashCode(state.sourceBitmap))
            append('|').append(state.sourceRawPath.orEmpty())
            append('|').append(state.isRawSource)
            append('|').append(state.colorGradeMode.name)
            append('|').append(state.selectedLutId)
            append('|').append(state.lutIntensity)
            append('|').append(state.spektraParams.hashCode())
            append('|').append(state.cropConfig.hashCode())
        }
    }

    private suspend fun renderFullPipeline(
        state: WatermarkEditorState,
        isExport: Boolean,
        overrideSourceBitmap: Bitmap? = null,
        exportMaxEdgeOverride: Int? = null
    ): Pair<Bitmap, Bitmap?>? {
        val src = overrideSourceBitmap ?: state.sourceBitmap
        if (src == null && !state.isRawSource) return null

        val preToneKey = if (!isExport && overrideSourceBitmap == null) buildPreToneCacheKey(state) else ""
        val existingPreTone = cachedPreToneBitmap
        val cachedHit = if (
            !isExport &&
            overrideSourceBitmap == null &&
            preToneKey == cachedPreToneKey &&
            existingPreTone != null &&
            !existingPreTone.isRecycled
        ) existingPreTone else null

        val cropped: Bitmap
        val unCroppedPreTone: Bitmap?
        val isCachedBase: Boolean

        if (cachedHit != null) {
            cropped = cachedHit
            val existingUncropped = cachedUnCroppedPreToneBitmap
            unCroppedPreTone = if (existingUncropped != null && !existingUncropped.isRecycled) existingUncropped else null
            isCachedBase = true
        } else {
            val maxEdge = if (isExport) {
                exportMaxEdgeOverride ?: if (state.config.highQualityExport) null else 2560
            } else 1600

            var spektraFailedOnPreview = false
            val baseGraded: Bitmap = if (state.colorGradeMode == ColorGradeMode.SPEKTRA_DARKROOM) {
                val spektraBmp = renderSpektraStage(state, isExport, overrideSourceBitmap, exportMaxEdgeOverride)
                if (spektraBmp != null) {
                    spektraBmp
                } else if (isExport) {
                    // Never silently export an ungraded original when Spektra darkroom rendering fails!
                    return null
                } else {
                    spektraFailedOnPreview = true
                    src ?: return null
                }
            } else {
                val nonNullSrc = src ?: return null
                val workingSrc = if (maxEdge != null) scaleBitmapToMaxEdge(nonNullSrc, maxEdge) else nonNullSrc
                val lutOut = CubeLutEngine.applyLut(workingSrc, state.activeLutPreset, state.lutIntensity)
                if (workingSrc !== nonNullSrc && lutOut !== workingSrc) workingSrc.recycle()
                lutOut
            }

            unCroppedPreTone = if (!isExport && overrideSourceBitmap == null && !spektraFailedOnPreview) {
                baseGraded.copy(Bitmap.Config.ARGB_8888, false)
            } else null

            val newlyCropped = ImageCropStraighten.apply(baseGraded, state.cropConfig)
            if (baseGraded !== src && newlyCropped !== baseGraded) baseGraded.recycle()

            if (!isExport && overrideSourceBitmap == null && !spektraFailedOnPreview) {
                val safeCached = if (newlyCropped === src) newlyCropped.copy(Bitmap.Config.ARGB_8888, false) else newlyCropped
                cachedPreToneKey = preToneKey
                cachedPreToneBitmap = safeCached
                cachedUnCroppedPreToneBitmap = unCroppedPreTone
                cropped = safeCached
                isCachedBase = true
            } else {
                cropped = newlyCropped
                isCachedBase = false
            }
        }

        val effectivePostTone = resolveEffectivePostTone(state)

        val toned = PostDarkroomAdjuster.apply(
            source = cropped,
            tone = effectivePostTone,
            showVintageDate = state.config.showVintageDateImprint,
            dateStringRaw = state.config.dateTime
        )
        if (!isCachedBase && cropped !== src && toned !== cropped) cropped.recycle()

        // Fast 1ms copy when uncropped; when already cropped, avoid doubling PS slider latency and let
        // `prepareCropStagePreview()` apply full PS Color Grading on-demand when user opens the Crop tab!
        val unCroppedCopyForUi: Bitmap? = if (!isExport && overrideSourceBitmap == null) {
            if (state.cropConfig.isIdentity && !state.config.showVintageDateImprint) {
                toned.copy(Bitmap.Config.ARGB_8888, false)
            } else if (unCroppedPreTone != null && !unCroppedPreTone.isRecycled && effectivePostTone.isIdentity) {
                unCroppedPreTone.copy(Bitmap.Config.ARGB_8888, false)
            } else null
        } else null

        if (!isExport && overrideSourceBitmap == null) {
            val gradedClean = toned.copy(Bitmap.Config.ARGB_8888, false)
            val origForWiper = src?.let { rawSrc ->
                val origKey = "${System.identityHashCode(rawSrc)}|${state.cropConfig.hashCode()}"
                val existingOrig = cachedCroppedOrigBitmap
                if (origKey == cachedCroppedOrigKey && existingOrig != null && !existingOrig.isRecycled) {
                    existingOrig
                } else {
                    val scaledOrig = scaleBitmapToMaxEdge(rawSrc, 1600)
                    val croppedOrig = ImageCropStraighten.apply(scaledOrig, state.cropConfig)
                    if (scaledOrig !== rawSrc && croppedOrig !== scaledOrig) scaledOrig.recycle()
                    val safeCopy = if (croppedOrig === rawSrc) croppedOrig.copy(Bitmap.Config.ARGB_8888, false) else croppedOrig
                    cachedCroppedOrigKey = origKey
                    cachedCroppedOrigBitmap = safeCopy
                    safeCopy
                }
            }
            _watermarkState.update {
                it.copy(
                    croppedOriginalBitmap = origForWiper ?: it.croppedOriginalBitmap,
                    gradedNoWatermarkBitmap = gradedClean
                )
            }
        }

        val finalOut = if (state.config.watermarkEnabled) {
            val marked = PentaxWatermarkRenderer.render(toned, state.config, maxLongEdge = null)
            if (toned !== src && toned !== cachedPreToneBitmap && marked !== toned) toned.recycle()
            marked
        } else {
            if (toned === src || toned === cachedPreToneBitmap) toned.copy(Bitmap.Config.ARGB_8888, false) else toned
        }

        return finalOut to unCroppedCopyForUi
    }

    fun triggerWatermarkPreview(debounceMs: Long = 35L) {
        val state = _watermarkState.value
        if (state.sourceBitmap == null && !state.isRawSource) return
        studioEditRevision.incrementAndGet()
        fullscreenHdJob?.cancel()
        fullscreenHdJob = null
        watermarkRenderJob?.cancel()
        var myJob: Job? = null
        myJob = viewModelScope.launch {
            try {
                if (debounceMs > 0L) delay(debounceMs)
                _watermarkState.update { it.copy(isRendering = true) }
                val pair = renderFullPipeline(_watermarkState.value, isExport = false)
                val newPreview = pair?.first
                _watermarkState.update {
                    it.copy(
                        previewBitmap = newPreview ?: it.previewBitmap,
                        unCroppedGradedBitmap = pair?.second ?: it.unCroppedGradedBitmap,
                        fullscreenHighResBitmap = null,
                        fullscreenHighResNoWmBitmap = null,
                        isRendering = false
                    )
                }
                val histTarget = _watermarkState.value.gradedNoWatermarkBitmap ?: newPreview
                if (histTarget != null && _showStudioHistogram.value) {
                    computeStudioHistogram(histTarget)
                }
                if (histTarget != null && _watermarkState.value.showClippingWarning) {
                    val clipBmp = PostDarkroomAdjuster.renderClippingOverlay(histTarget)
                    _watermarkState.update { st -> if (st.showClippingWarning) st.copy(clippingPreviewBitmap = clipBmp) else st }
                }
            } finally {
                if (watermarkRenderJob === myJob) {
                    _watermarkState.update { it.copy(isRendering = false) }
                }
            }
        }
        watermarkRenderJob = myJob
    }

    fun cancelBatchWatermark() {
        if (batchWatermarkJob?.isActive == true) {
            batchWatermarkJob?.cancel()
            batchWatermarkJob = null
            _watermarkState.update { it.copy(batchProgress = null) }
            showToast("正在中止批量出片...")
        }
    }

    fun openStudioCameraPicker(mode: StudioCameraPickerMode) {
        _watermarkState.update { it.copy(cameraPickerMode = mode) }
    }

    fun closeStudioCameraPicker() {
        _watermarkState.update { it.copy(cameraPickerMode = StudioCameraPickerMode.NONE) }
    }

    fun pickCameraPhotoForStudio(photo: CameraPhoto, asRaw: Boolean) {
        closeStudioCameraPicker()
        if (asRaw && photo.hasAnyRaw) {
            sendRawPhotoToSpektraStudio(photo)
        } else {
            sendPhotoToWatermarkStudio(photo)
        }
    }

    fun stepStudioCameraPhoto(delta: Int) {
        val curPhoto = _watermarkState.value.sourceCameraPhoto ?: return
        val list = _studioPickerPhotos.value.ifEmpty { _displayPhotos.value }
        if (list.size < 2) return
        val idx = list.indexOfFirst {
            it.uniqueId == curPhoto.uniqueId ||
                it.companionRaw?.uniqueId == curPhoto.uniqueId ||
                (curPhoto.companionRaw != null && it.uniqueId == curPhoto.companionRaw.uniqueId)
        }
        if (idx == -1) return
        val nextIdx = (idx + delta).coerceIn(0, list.lastIndex)
        if (nextIdx == idx) {
            showToast(if (delta < 0) "已经是最新一张照片" else "已经是最后一张照片")
            return
        }
        val target = list[nextIdx]
        if ((_watermarkState.value.isRawSource || _watermarkState.value.pendingRawPhoto != null) && target.hasAnyRaw) {
            sendRawPhotoToSpektraStudio(target)
        } else {
            sendPhotoToWatermarkStudio(target)
        }
    }

    fun batchProcessSelectedCameraPhotos() {
        val ids = _selectedPhotoIds.value
        val chosen = _displayPhotos.value.filter { ids.contains(it.uniqueId) }
        _selectedPhotoIds.value = emptySet()
        batchProcessCameraPhotoList(chosen)
    }

    fun batchProcessCameraPhotoList(chosen: List<CameraPhoto>) {
        closeStudioCameraPicker()
        if (chosen.isEmpty()) {
            showToast("请至少勾选 1 张 K-1 照片")
            return
        }
        if (!_cameraInfo.value.connected) {
            showToast("请先连接 PENTAX K-1")
            return
        }
        batchWatermarkJob?.cancel()
        var currentJob: Job? = null
        currentJob = viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val state = _watermarkState.value
            val useSpektra = state.colorGradeMode == ColorGradeMode.SPEKTRA_DARKROOM && ensureSpektraEngineReady()
            val baseConfig = state.config
            val batchSpektraJson = state.spektraParams.toBatchExportJson()
            val surroundMode = state.spektraParams.resolveViewingSurroundMode()
            val lutPreset = state.activeLutPreset
            val lutIntensity = state.lutIntensity
            val jpgBatchPostTone = resolveEffectivePostTone(state.copy(isRawSource = false)).copy(localMasks = emptyList())
            val rawBatchPostTone = resolveEffectivePostTone(state.copy(isRawSource = true)).copy(localMasks = emptyList())
            val cropRatioOnly = CropStraightenConfig(aspectRatio = state.cropConfig.aspectRatio)
            val maxEdge = if (baseConfig.highQualityExport) null else 2560
            var successCount = 0
            var cancelled = false
            watermarkRenderJob?.cancel()
            releaseSpektraSession()
            enterExclusiveTransferMode("批量暗房出片 (${chosen.size} 张)", "正在拉取并处理相机照片...")
            try {
                for ((idx, photo) in chosen.withIndex()) {
                    if (!isActive) {
                        cancelled = true
                        break
                    }
                    TransferForegroundService.updateProgress(ctx, "批量暗房出片 (${idx + 1}/${chosen.size})", photo.file, idx, chosen.size)
                    _watermarkState.update { it.copy(batchProgress = BatchWatermarkProgress(idx + 1, chosen.size)) }
                    try {
                        val rawCandidate = if (useSpektra) (photo.companionRaw ?: photo.takeIf { it.isRaw }) else null
                        if (rawCandidate != null && !_isMockMode.value) {
                            val tmpDir = rawStudioCacheDir().apply { mkdirs() }
                            val tmpRaw = File(tmpDir, "batch_${System.nanoTime()}_${rawCandidate.file}")
                            try {
                                val dlRes = cameraTransferMutex.withLock {
                                    FileOutputStream(tmpRaw).use { fos ->
                                        repo.downloadPhotoToStream(rawCandidate, DownloadQuality.RAW, fos, useOkHttpCompat = _useOkHttpCompatDownload.value) { _, _ -> }
                                    }
                                }
                                if (dlRes.isFailure || !tmpRaw.exists() || tmpRaw.length() < 100_000L) continue
                                val head = tmpRaw.inputStream().use { ins ->
                                    val buf = ByteArray(262_144)
                                    val n = ins.read(buf)
                                    if (n > 0) buf.copyOf(n) else ByteArray(0)
                                }
                                val apiExif = _photoExifMap.value[photo.uniqueId] ?: repo.fetchPhotoExif(rawCandidate)
                                val exif = enrichExifWithManualLens(mergeExif(PentaxExifReader.parse(head), apiExif))
                                val photoCfg = WatermarkConfig.fromExif(exif, baseConfig)
                                val wbReply = SpektraNativeBridge.nativeReadRawAsShotWb(tmpRaw.absolutePath)
                                val (asK, asT) = SpektraNativeBridge.parseAsShotWb(wbReply)
                                val (useWb, effK, effT) = resolveEffectiveRawWb(
                                    state.copy(
                                        isRawSource = true,
                                        asShotTempKelvin = asK,
                                        asShotTint = asT,
                                        spektraParams = state.spektraParams.copy(rawCustomWb = false)
                                    )
                                )
                                val graded = SpektraNativeBridge.nativeRenderRawFullTiled(
                                    filePath = tmpRaw.absolutePath,
                                    useHeadroom = false,
                                    useCustomWb = useWb,
                                    tempKelvin = effK.toDouble(),
                                    tint = effT.toDouble(),
                                    maxLongEdge = maxEdge ?: 0,
                                    paramsJson = batchSpektraJson,
                                    surroundMode = surroundMode
                                ) ?: continue
                                var stageBmp: Bitmap = graded
                                try {
                                    val cropped = ImageCropStraighten.apply(stageBmp, cropRatioOnly)
                                    if (cropped !== stageBmp && !stageBmp.isRecycled) stageBmp.recycle()
                                    stageBmp = cropped

                                    val toned = PostDarkroomAdjuster.apply(stageBmp, rawBatchPostTone, photoCfg.showVintageDateImprint, photoCfg.dateTime)
                                    if (toned !== stageBmp && !stageBmp.isRecycled) stageBmp.recycle()
                                    stageBmp = toned

                                    val rendered = if (photoCfg.watermarkEnabled) PentaxWatermarkRenderer.render(stageBmp, photoCfg) else stageBmp
                                    if (rendered !== stageBmp && !stageBmp.isRecycled) stageBmp.recycle()
                                    stageBmp = rendered

                                    val outName = "${photo.baseName}_PENTAX_${state.spektraParams.filmStockId}.jpg"
                                    val res = MediaStoreSaver.saveBitmapAsJpeg(
                                        ctx, stageBmp, outName,
                                        quality = if (baseConfig.highQualityExport) 97 else 90,
                                        exifToEmbed = exif,
                                        artist = photoCfg.signature,
                                        copyright = photoCfg.copyrightNotice
                                    )
                                    if (res.isSuccess) successCount++
                                } finally {
                                    if (!stageBmp.isRecycled) stageBmp.recycle()
                                }
                            } finally {
                                try { tmpRaw.delete() } catch (_: Exception) {}
                            }
                            continue
                        }

                        val dlQuality = if (!photo.isRaw && baseConfig.highQualityExport) DownloadQuality.FULL_JPG else DownloadQuality.VIEW
                        val bytes = cameraTransferMutex.withLock { repo.downloadPhotoBytes(photo, dlQuality, useOkHttpCompat = _useOkHttpCompatDownload.value) { _, _ -> }.getOrNull() }
                            ?: continue
                        val bmp = BitmapOrientationUtil.decodeOrientedBitmap(bytes) ?: continue
                        try {
                            val fileExif = PentaxExifReader.parse(bytes)
                            val apiExif = _photoExifMap.value[photo.uniqueId] ?: repo.fetchPhotoExif(photo)
                            val exif = enrichExifWithManualLens(mergeExif(fileExif, apiExif))
                            val photoCfg = WatermarkConfig.fromExif(exif, baseConfig)

                            val rendered = DarkroomPipelineEngine.renderBatchBitmap(
                                sourceBitmap = bmp,
                                useSpektra = useSpektra,
                                batchSpektraJson = batchSpektraJson,
                                surroundMode = surroundMode,
                                lutPreset = lutPreset,
                                lutIntensity = lutIntensity,
                                cropConfig = cropRatioOnly,
                                effectivePostTone = jpgBatchPostTone,
                                watermarkConfig = photoCfg,
                                maxLongEdge = maxEdge
                            ) ?: continue
                            try {
                                val tag = if (useSpektra) state.spektraParams.filmStockId else "lut"
                                val outName = "${photo.baseName}_PENTAX_${tag}.jpg"
                                val res = MediaStoreSaver.saveBitmapAsJpeg(
                                    ctx, rendered, outName,
                                    quality = if (baseConfig.highQualityExport) 97 else 90,
                                    exifToEmbed = exif,
                                    artist = photoCfg.signature,
                                    copyright = photoCfg.copyrightNotice
                                )
                                if (res.isSuccess) successCount++
                            } finally {
                                if (rendered !== bmp && !rendered.isRecycled) rendered.recycle()
                            }
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    } catch (ce: CancellationException) {
                        cancelled = true
                        throw ce
                    } catch (_: OutOfMemoryError) {
                        System.gc()
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                exitExclusiveTransferMode()
                if (batchWatermarkJob === currentJob) {
                    _watermarkState.update { it.copy(batchProgress = null) }
                    batchWatermarkJob = null
                }
                val modeLabel = if (useSpektra) "Spektra 暗房" else "3D LUT"
                if (cancelled || !isActive) {
                    showToast("已中止图库批量暗房（已保存 $successCount/${chosen.size} 张）")
                } else {
                    haptics.sequenceCompleted()
                    showToast("图库 $modeLabel 批量直出完成：$successCount/${chosen.size} 张已存至相册")
                }
            }
        }
        batchWatermarkJob = currentJob
    }

    fun batchApplyWatermark(uris: List<Uri>) {
        if (uris.isEmpty()) return
        batchWatermarkJob?.cancel()
        var currentJob: Job? = null
        currentJob = viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val state = _watermarkState.value
            val useSpektra = state.colorGradeMode == ColorGradeMode.SPEKTRA_DARKROOM && ensureSpektraEngineReady()
            val baseConfig = state.config
            val batchSpektraJson = state.spektraParams.toBatchExportJson()
            val surroundMode = state.spektraParams.resolveViewingSurroundMode()
            val jpgBatchPostTone = resolveEffectivePostTone(state.copy(isRawSource = false)).copy(localMasks = emptyList())
            val lutPreset = state.activeLutPreset
            val lutIntensity = state.lutIntensity
            val cropRatioOnly = CropStraightenConfig(aspectRatio = state.cropConfig.aspectRatio)
            val maxEdge = if (baseConfig.highQualityExport) null else 2560
            var successCount = 0
            var cancelled = false
            watermarkRenderJob?.cancel()
            releaseSpektraSession()
            try {
                for ((idx, uri) in uris.withIndex()) {
                    if (!isActive) {
                        cancelled = true
                        break
                    }
                    _watermarkState.update { it.copy(batchProgress = BatchWatermarkProgress(idx + 1, uris.size)) }
                    try {
                        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: continue
                        val bmp = BitmapOrientationUtil.decodeOrientedBitmap(bytes) ?: continue
                        try {
                            val exif = enrichExifWithManualLens(PentaxExifReader.parse(bytes))
                            val photoCfg = WatermarkConfig.fromExif(exif, baseConfig)

                            val rendered = DarkroomPipelineEngine.renderBatchBitmap(
                                sourceBitmap = bmp,
                                useSpektra = useSpektra,
                                batchSpektraJson = batchSpektraJson,
                                surroundMode = surroundMode,
                                lutPreset = lutPreset,
                                lutIntensity = lutIntensity,
                                cropConfig = cropRatioOnly,
                                effectivePostTone = jpgBatchPostTone,
                                watermarkConfig = photoCfg,
                                maxLongEdge = maxEdge
                            ) ?: continue
                            try {
                                val outName = "PENTAX_BATCH_${System.currentTimeMillis() % 100000}_${idx + 1}.jpg"
                                val res = MediaStoreSaver.saveBitmapAsJpeg(
                                    ctx, rendered, outName,
                                    quality = if (baseConfig.highQualityExport) 97 else 90,
                                    exifToEmbed = exif,
                                    artist = photoCfg.signature,
                                    copyright = photoCfg.copyrightNotice
                                )
                                if (res.isSuccess) successCount++
                            } finally {
                                if (rendered !== bmp && !rendered.isRecycled) rendered.recycle()
                            }
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    } catch (ce: CancellationException) {
                        cancelled = true
                        throw ce
                    } catch (_: OutOfMemoryError) {
                        System.gc()
                    } catch (_: Exception) {
                    }
                }
            } finally {
                if (batchWatermarkJob === currentJob) {
                    _watermarkState.update { it.copy(batchProgress = null) }
                    batchWatermarkJob = null
                }
                val modeLabel = if (useSpektra) "Spektra 暗房" else "3D LUT"
                if (cancelled || !isActive) {
                    showToast("已取消批量出片（已保存 $successCount/${uris.size} 张）")
                } else {
                    showToast("$modeLabel 批量出片完成：已保存 $successCount/${uris.size} 张（原分辨率 + 保留 EXIF）")
                }
            }
        }
        batchWatermarkJob = currentJob
    }

    private fun buildExportExif(cfg: WatermarkConfig): PhotoExif = PhotoExif(
        cameraModel = cfg.cameraTitle.ifBlank { "PENTAX K-1" },
        lensModel = cfg.lensTitle,
        focalLength = cfg.focalLength,
        aperture = cfg.aperture,
        shutterSpeed = cfg.shutterSpeed,
        iso = cfg.iso,
        dateTime = cfg.dateTime
    )

    fun exportWatermarkedPhoto() {
        val initialState = _watermarkState.value
        if (initialState.sourceBitmap == null && !initialState.isRawSource) { showToast("请先选择一张照片或 RAW"); return }
        if (initialState.isSaving || initialState.isSharing || initialState.batchProgress != null) return
        viewModelScope.launch {
            _watermarkState.update { it.copy(isSaving = true, fullscreenHighResBitmap = null, fullscreenHighResNoWmBitmap = null) }
            var pulledFullBmp: Bitmap? = null
            var finalBitmap: Bitmap? = null
            var activeState = initialState
            try {
                // If 14-bit RAW is finishing background upgrade, wait for it so export outputs true 36.4MP 14-bit RAW!
                val bgJob = backgroundRawUpgradeJob
                if (activeState.pendingRawPhoto != null && bgJob != null && bgJob.isActive) {
                    showToast("正在等待后台 14-bit 真 RAW 传输完成以输出全分辨率成片...")
                    bgJob.join()
                    // Wait for upgraded preview pass before exporting full-res RAW
                    watermarkRenderJob?.join()
                    activeState = _watermarkState.value
                }

                watermarkRenderJob?.cancel()
                releaseSpektraSession()

                val camPhoto = activeState.sourceCameraPhoto
                if (camPhoto != null && !activeState.isRawSource && !camPhoto.isRaw && activeState.config.highQualityExport && _cameraInfo.value.connected && !_isMockMode.value) {
                    showToast("正在从 K-1 拉取原图以保持 100% 原始分辨率...")
                    enterExclusiveTransferMode("拉取原分辨率成片", "${camPhoto.file} · 准备暗房导出")
                    val fullBytes = try {
                        cameraTransferMutex.withLock { repo.downloadPhotoBytes(camPhoto, DownloadQuality.FULL_JPG, useOkHttpCompat = _useOkHttpCompatDownload.value) { _, _ -> }.getOrNull() }
                    } finally {
                        exitExclusiveTransferMode()
                    }
                    if (fullBytes != null) {
                        pulledFullBmp = withContext(Dispatchers.IO) { BitmapOrientationUtil.decodeOrientedBitmap(fullBytes) }
                    }
                }

                var downgradedByOom = false
                val pair = try {
                    renderFullPipeline(activeState, isExport = true, overrideSourceBitmap = pulledFullBmp)
                } catch (_: OutOfMemoryError) {
                    System.gc()
                    downgradedByOom = true
                    renderFullPipeline(activeState, isExport = true, overrideSourceBitmap = pulledFullBmp, exportMaxEdgeOverride = 4096)
                }

                val exportBmp = pair?.first
                finalBitmap = exportBmp
                val pulledToRecycle = pulledFullBmp
                if (pulledToRecycle != null && pulledToRecycle !== exportBmp) {
                    pulledToRecycle.recycle()
                    pulledFullBmp = null
                }

                if (exportBmp == null) {
                    showToast("渲染导出失败: ${_watermarkState.value.spektraError ?: "请稍后重试"}")
                    return@launch
                }

                val outW = exportBmp.width
                val outH = exportBmp.height
                val baseName = activeState.sourceFileName.substringBeforeLast('.')
                val tag = if (activeState.colorGradeMode == ColorGradeMode.SPEKTRA_DARKROOM) {
                    activeState.spektraParams.filmStockId
                } else if (activeState.config.watermarkEnabled) {
                    activeState.config.style.name.lowercase()
                } else "edit"
                val outName = "${baseName}_PENTAX_${tag}.jpg"
                val exifToWrite = buildExportExif(activeState.config)
                val result = withContext(Dispatchers.IO) {
                    MediaStoreSaver.saveBitmapAsJpeg(
                        context = getApplication(),
                        bitmap = exportBmp,
                        fileName = outName,
                        quality = if (activeState.config.highQualityExport) 97 else 90,
                        exifToEmbed = exifToWrite,
                        artist = activeState.config.signature,
                        copyright = activeState.config.copyrightNotice
                    )
                }
                result.onSuccess { path ->
                    val prefix = if (downgradedByOom) "内存保护已自动切换 4K 高清导出" else "已保存原分辨率成片"
                    showToast("$prefix (${outW}×${outH} · 含EXIF)：$path")
                }.onFailure { err ->
                    showToast("导出失败: ${err.localizedMessage ?: err.javaClass.simpleName}")
                }
            } catch (_: OutOfMemoryError) {
                System.gc()
                showToast("当前系统可用内存不足，请在「外观」页关闭「原分辨率导出」或清理后台后重试")
            } catch (t: Throwable) {
                showToast("导出异常: ${t.localizedMessage ?: t.javaClass.simpleName}")
            } finally {
                val pBmp = pulledFullBmp
                val fBmp = finalBitmap
                if (pBmp != null && pBmp !== fBmp && pBmp !== activeState.sourceBitmap && !pBmp.isRecycled) {
                    pBmp.recycle()
                }
                if (fBmp != null && fBmp !== activeState.sourceBitmap && !fBmp.isRecycled) {
                    fBmp.recycle()
                }
                _watermarkState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun shareWatermarkedPhoto() {
        val initialState = _watermarkState.value
        if (initialState.sourceBitmap == null && !initialState.isRawSource) { showToast("请先选择一张照片"); return }
        if (initialState.isSharing || initialState.isSaving || initialState.batchProgress != null) return
        viewModelScope.launch {
            _watermarkState.update { it.copy(isSharing = true) }
            var finalBitmap: Bitmap? = null
            var activeState = initialState
            try {
                val bgJob = backgroundRawUpgradeJob
                if (activeState.pendingRawPhoto != null && bgJob != null && bgJob.isActive) {
                    showToast("正在等待后台 14-bit 真 RAW 升级完成后生成高清分享图...")
                    bgJob.join()
                    watermarkRenderJob?.join()
                    activeState = _watermarkState.value
                }
                watermarkRenderJob?.cancel()
                val pair = renderFullPipeline(activeState, isExport = true, exportMaxEdgeOverride = 2400)
                val shareBmp = pair?.first
                finalBitmap = shareBmp
                if (shareBmp == null) {
                    showToast("渲染分享图失败: ${_watermarkState.value.spektraError ?: "请稍后重试"}")
                    return@launch
                }
                val baseName = activeState.sourceFileName.substringBeforeLast('.')
                val exifToWrite = buildExportExif(activeState.config)
                val result = PhotoShareHelper.shareBitmap(
                    context = getApplication(),
                    bitmap = shareBmp,
                    fileName = "${baseName}_PENTAX.jpg",
                    exifToEmbed = exifToWrite,
                    artist = activeState.config.signature,
                    copyright = activeState.config.copyrightNotice
                )
                result.onFailure { showToast("调起分享失败: ${it.localizedMessage}") }
            } catch (_: OutOfMemoryError) {
                System.gc()
                showToast("可用内存不足，无法生成分享图")
            } catch (t: Throwable) {
                showToast("分享失败: ${t.localizedMessage ?: t.javaClass.simpleName}")
            } finally {
                val fBmp = finalBitmap
                if (fBmp != null && fBmp !== activeState.sourceBitmap && !fBmp.isRecycled) {
                    fBmp.recycle()
                }
                _watermarkState.update { it.copy(isSharing = false) }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopLiveView()
        stopAllRemoteShooting()
        stopAllCameraTransfersForDisconnect()
        stopCameraSyncWatcher(disableTether = true)
        fullscreenHdJob?.cancel(); fullscreenHdJob = null
        watermarkRenderJob?.cancel(); watermarkRenderJob = null
        val h = spektraSessionHandle.getAndSet(0L)
        if (h != 0L && SpektraNativeBridge.isNativeLibraryLoaded) {
            SpektraNativeBridge.nativeCloseSession(h)
        }
        invalidatePreToneCache()
        cleanRawStudioCache(keepFilePath = null)
        repo.wifiBinder.releaseBinding(silent = true)
    }
}