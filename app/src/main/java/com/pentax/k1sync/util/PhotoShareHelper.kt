package com.pentax.k1sync.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import com.pentax.k1sync.model.PhotoExif
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

object PhotoShareHelper {

    suspend fun shareBitmap(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        exifToEmbed: PhotoExif? = null,
        artist: String = "",
        copyright: String = ""
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val shareDir = File(context.cacheDir, "shared").apply { mkdirs() }
                // Keep share cache clean (retain last 6 files)
                shareDir.listFiles()
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(5)
                    ?.forEach { it.delete() }

                val cleanBase = fileName
                    .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    .removeSuffix(".jpg")
                    .removeSuffix(".JPG")
                    .ifBlank { "PentaxK1" }
                val outFile = File(shareDir, "${cleanBase}_${System.currentTimeMillis()}.jpg")
                FileOutputStream(outFile).use { fos ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, fos)) {
                        "分享图片 JPEG 编码失败"
                    }
                }
                // Always embed sRGB ColorSpace tag (TAG_COLOR_SPACE = 1) & EXIF so shared photos match saved/preview colors on P3 screens!
                MediaStoreSaver.writeExifToFile(outFile, exifToEmbed ?: PhotoExif(), artist, copyright)

                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    outFile
                )
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(shareIntent, "分享照片").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) {
                    context.startActivity(chooser)
                }
                Result.success(Unit)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
}
