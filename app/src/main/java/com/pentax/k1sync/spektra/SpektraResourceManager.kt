package com.pentax.k1sync.spektra

import android.content.Context
import com.pentax.k1sync.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

object SpektraResourceManager {

    private const val ASSET_ROOT = "spektra_engine"
    private val STAMP_VALUE: String = "spektra_vc_${BuildConfig.VERSION_CODE}"
    private val extractMutex = Mutex()

    suspend fun ensureExtracted(
        context: Context,
        onProgress: (String) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        extractMutex.withLock {
            try {
                val targetDir = File(context.filesDir, ASSET_ROOT)
                val stampFile = File(targetDir, ".ready_stamp")
                val binCheck = File(targetDir, "spektralab_constants.bin")
                val minilabCheck = File(targetDir, "minilab/index.json")

                if (stampFile.exists() &&
                    stampFile.readText().trim() == STAMP_VALUE &&
                    binCheck.exists() &&
                    minilabCheck.exists()
                ) {
                    return@withLock Result.success(targetDir)
                }

                onProgress("正在解压 81 波长光谱数据库、Minilab 校准表与 Vulkan 着色器...")
                if (targetDir.exists()) targetDir.deleteRecursively()
                targetDir.mkdirs()

                val am = context.assets
                val manifestLines = try {
                    am.open("$ASSET_ROOT/manifest.txt").bufferedReader().use { it.readLines() }
                        .map { it.trim() }
                        .filter { it.isNotBlank() && it != "manifest.txt" }
                } catch (_: Exception) {
                    error("APK 中缺少 SpektraLab 光谱资源包，请使用 GitHub Actions 完整构建")
                }

                val total = manifestLines.size.coerceAtLeast(1)
                val buffer = ByteArray(64 * 1024)
                manifestLines.forEachIndexed { idx, relPath ->
                    val outFile = File(targetDir, relPath)
                    outFile.parentFile?.mkdirs()
                    am.open("$ASSET_ROOT/$relPath").use { input ->
                        FileOutputStream(outFile).use { output ->
                            var n: Int
                            while (input.read(buffer).also { n = it } != -1) {
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    if (idx % 25 == 0 || idx == total - 1) {
                        onProgress("初始化光谱暗房资源 (${idx + 1}/$total)...")
                    }
                }

                stampFile.writeText(STAMP_VALUE)
                Result.success(targetDir)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }
}
