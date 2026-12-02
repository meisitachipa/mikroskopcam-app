package com.mikroskopcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class VideoOutputTarget(
    val uri: Uri?,
    val pfd: ParcelFileDescriptor?,
    val legacyFile: File?
)

/**
 * Penyimpan Foto (.jpg) & Video (.mp4) langsung ke Galeri (DCIM/MikroskopCam).
 * Kompatibel penuh dari Android 5 (API 21) sampai Android 16 (API 36).
 */
object GallerySaver {

    private const val FOLDER_NAME = "MikroskopCam"

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun savePhoto(context: Context, bitmap: Bitmap): Boolean {
        val fileName = "IMG_${timestamp()}.jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$FOLDER_NAME")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
                val dir = File(dcim, FOLDER_NAME)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun createVideoTarget(context: Context): VideoOutputTarget? {
        val fileName = "VID_${timestamp()}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$FOLDER_NAME")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                val pfd = resolver.openFileDescriptor(uri, "rw") ?: return null
                VideoOutputTarget(uri = uri, pfd = pfd, legacyFile = null)
            } else {
                @Suppress("DEPRECATION")
                val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
                val dir = File(dcim, FOLDER_NAME)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                VideoOutputTarget(uri = null, pfd = null, legacyFile = file)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun finalizeVideoTarget(context: Context, target: VideoOutputTarget?, keepFile: Boolean) {
        if (target == null) return
        try {
            target.pfd?.close()
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = target.uri ?: return
            try {
                if (keepFile) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, values, null, null)
                } else {
                    context.contentResolver.delete(uri, null, null)
                }
            } catch (_: Exception) {}
        } else {
            val file = target.legacyFile ?: return
            if (keepFile && file.exists() && file.length() > 0) {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf("video/mp4"),
                    null
                )
            } else if (!keepFile) {
                file.delete()
            }
        }
    }
}
