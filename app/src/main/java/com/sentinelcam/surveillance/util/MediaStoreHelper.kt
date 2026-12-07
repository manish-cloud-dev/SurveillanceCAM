package com.sentinelcam.surveillance.util

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object MediaStoreHelper {

    private const val ROOT_FOLDER = "Downloads/SurveillanceCam"

    fun saveJpegSnapshot(
        context: Context,
        jpegBytes: ByteArray,
        prefix: String = "MOTION"
    ): Boolean {
        if (jpegBytes.isEmpty()) return false

        val now = Date()
        val dateFolder = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
        val hourFolder = SimpleDateFormat("HH", Locale.US).format(now)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)

        val relativeFolder = "$ROOT_FOLDER/$dateFolder/$hourFolder"
        val filename = "${prefix}_$timestamp.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, relativeFolder)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false

        return try {
            resolver.openOutputStream(uri)?.use { stream ->
                stream.write(jpegBytes)
                stream.flush()
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }
}
