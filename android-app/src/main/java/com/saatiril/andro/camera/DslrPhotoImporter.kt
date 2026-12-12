package com.saatiril.andro.camera

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * ═════════════════════════════════════════════════════════════════════════
 * DslrPhotoImporter — import the ACTUAL DSLR photo (not a live-view frame grab)
 * ═════════════════════════════════════════════════════════════════════════
 *
 * PROBLEM: When the operator presses the DSLR shutter, [OperatorViewModel.doCapture]
 * grabs a frame from the live-view TextureView (UVC/Camera2). That frame is a
 * 1080p video still — NOT the 24 MP JPEG the DSLR wrote to its card. The result
 * looks "compressed" and low-detail compared to what the camera actually shot.
 *
 * SOLUTION: The DSLR transfers its photos to the Android device's storage
 * (via WiFi — Sony Imaging Edge Mobile "PC Remote" auto-transfer, Canon Camera
 * Connect, or a USB OTG MTP mount). This importer polls [MediaStore.Images]
 * for photos that appear AFTER the shutter was pressed, reads the newest one,
 * and hands it back as a Bitmap for [CameraCapture.processFrame] to process
 * (crop + filter + frame) — giving true DSLR-quality output on Android.
 *
 * FLOW:
 *   1. Operator triggers capture (shutter detected / button pressed)
 *   2. [waitForNewPhoto] records now() and polls MediaStore every 250 ms
 *   3. DSLR photo arrives in the gallery (WiFi transfer) → query finds it
 *   4. [readPhotoAsBitmap] decodes the full-resolution JPEG
 *   5. [CameraCapture.processFrame] crops + filters + overlays the frame
 *   6. Result: the actual DSLR photo, processed, saved with participant name
 *
 * TIMEOUT: If no new photo arrives within [DEFAULT_TIMEOUT_MS] (5 s), the
 * caller falls back to the live-view frame capture — so the operator is never
 * stuck waiting if the WiFi transfer is slow or the DSLR isn't in transfer mode.
 */
class DslrPhotoImporter(private val context: Context) {

    companion object {
        private const val TAG = "DslrPhotoImporter"
        const val DEFAULT_TIMEOUT_MS = 5000L
        private const val POLL_INTERVAL_MS = 250L
    }

    /**
     * Poll [MediaStore.Images] for a photo that was added AFTER [afterMillis].
     * Returns the URI of the newest matching photo, or null if none arrives
     * within [timeoutMs]. Runs a blocking poll — call from a background thread.
     *
     * The query filters by [MediaStore.Images.Media.DATE_ADDED] (Unix seconds)
     * to only find photos the DSLR saved after the shutter was pressed — not
     * old photos already in the gallery.
     */
    fun waitForNewPhoto(
        afterMillis: Long,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): Uri? {
        val afterSeconds = afterMillis / 1000
        val deadline = System.currentTimeMillis() + timeoutMs
        Log.i(TAG, "waitForNewPhoto: after=$afterMillis (${afterSeconds}s), timeout=${timeoutMs}ms")

        while (System.currentTimeMillis() < deadline) {
            val uri = queryLatestPhotoAfter(afterSeconds)
            if (uri != null) {
                Log.i(TAG, "waitForNewPhoto: found new photo URI=$uri")
                return uri
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }

        Log.w(TAG, "waitForNewPhoto: timed out after ${timeoutMs}ms — no new photo arrived")
        return null
    }

    /**
     * Query MediaStore for the most recent image whose DATE_ADDED > [afterSeconds].
     * Returns its URI, or null if no match. Safe to call repeatedly (polling).
     */
    private fun queryLatestPhotoAfter(afterSeconds: Long): Uri? {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.SIZE,
        )
        val selection = "${MediaStore.Images.Media.DATE_ADDED} > ?"
        val selectionArgs = arrayOf(afterSeconds.toString())
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"

        return try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    val name = cursor.getString(1) ?: "?"
                    val dateAdded = cursor.getLong(2)
                    val size = cursor.getLong(3)
                    Log.d(TAG, "queryLatestPhotoAfter: match name=$name dateAdded=$dateAdded size=$size")
                    ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                    )
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "queryLatestPhotoAfter failed: ${e.message}")
            null
        }
    }

    /**
     * Read a photo from [uri] as a full-resolution [Bitmap].
     * Decodes the JPEG at native resolution (no downsampling) so the DSLR's
     * 24 MP sensor detail reaches [CameraCapture.processFrame] intact.
     *
     * On Android 11+ the caller needs READ_EXTERNAL_STORAGE or the
     * MediaStore READ permission; photos the DSLR app saved to the gallery
     * are readable by any app with that permission.
     */
    fun readPhotoAsBitmap(uri: Uri): Bitmap? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        } catch (e: Exception) {
            Log.e(TAG, "readPhotoAsBitmap failed for $uri: ${e.message}")
            null
        }
    }

    /**
     * Read a photo from [uri] as a base64 JPEG data URL.
     * Re-encodes at quality 100 to preserve maximum detail for the processing
     * pipeline. Only use this if the caller expects a data URL; prefer
     * [readPhotoAsBitmap] + [CameraCapture.processFrame] directly to avoid
     * the base64 round-trip (saves memory + time at 24 MP).
     */
    fun readPhotoAsBase64(uri: Uri): String? {
        val bitmap = readPhotoAsBitmap(uri) ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 100, baos)
            val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$base64"
        } catch (e: Exception) {
            Log.e(TAG, "readPhotoAsBase64 failed: ${e.message}")
            null
        } finally {
            bitmap.recycle()
        }
    }
}
