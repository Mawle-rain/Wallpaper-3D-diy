package com.example.wallpaper3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Owns the user's imported photo and depth map.
 *
 * Picked images are decoded with `inSampleSize`, scaled to a sane maximum, corrected for
 * EXIF rotation and re-encoded into internal storage. The original content URI is never
 * retained: the wallpaper only ever reads plain files under [Context.getFilesDir].
 */
object ImageStore {
    private const val ASSET_PHOTO = "photo.jpg"
    private const val ASSET_DEPTH = "depth.png"

    private const val PHOTO_FILE = "photo.jpg"
    private const val DEPTH_FILE = "depth.png"
    private const val BG_FILE = "bg.png"

    const val MAX_IMPORT_PHOTO = 2048
    const val MAX_IMPORT_DEPTH = 1024

    const val MAX_LOAD_PHOTO = 2048
    const val MAX_LOAD_DEPTH = 1024

    private const val THUMBNAIL_MAX = 256
    private const val ASPECT_TOLERANCE = 0.02f

    fun photoFile(context: Context): File = File(context.filesDir, PHOTO_FILE)

    fun depthFile(context: Context): File = File(context.filesDir, DEPTH_FILE)

    fun bgFile(context: Context): File = File(context.filesDir, BG_FILE)

    fun hasCustomPhoto(context: Context): Boolean = photoFile(context).isFile

    fun hasCustomDepth(context: Context): Boolean = depthFile(context).isFile

    /** Drops both imported images; the bundled assets become active again. */
    fun reset(context: Context) {
        photoFile(context).delete()
        depthFile(context).delete()
        bgFile(context).delete()
        File(context.filesDir, "$PHOTO_FILE.tmp").delete()
        File(context.filesDir, "$DEPTH_FILE.tmp").delete()
        File(context.filesDir, "$BG_FILE.tmp").delete()
    }

    /**
     * Imports a photo from [uri]. The previous photo stays in place unless the new one was
     * decoded, resized, re-encoded and written successfully.
     */
    fun importPhoto(context: Context, uri: Uri): Boolean {
        val temp = File(context.filesDir, "$PHOTO_FILE.tmp")
        return try {
            val bitmap = decodeUri(context, uri, MAX_IMPORT_PHOTO, applyExif = true)
                ?: return false
            try {
                FileOutputStream(temp).use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
                        return false
                    }
                }
            } finally {
                bitmap.recycle()
            }
            replaceFile(temp, photoFile(context))
        } catch (e: Exception) {
            false
        } catch (e: OutOfMemoryError) {
            false
        } finally {
            temp.delete()
        }
    }

    /** Imports a depth map from [uri]. See [importPhoto] for the failure semantics. */
    fun importDepth(context: Context, uri: Uri): Boolean {
        val temp = File(context.filesDir, "$DEPTH_FILE.tmp")
        return try {
            val bitmap = decodeUri(context, uri, MAX_IMPORT_DEPTH, applyExif = true)
                ?: return false
            try {
                FileOutputStream(temp).use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        return false
                    }
                }
            } finally {
                bitmap.recycle()
            }
            replaceFile(temp, depthFile(context))
        } catch (e: Exception) {
            false
        } catch (e: OutOfMemoryError) {
            false
        } finally {
            temp.delete()
        }
    }

    /**
     * Upright photo bitmap for GPU upload. Imported files win; a missing or corrupt file
     * falls back to the bundled asset so the wallpaper always has something to show.
     */
    fun decodePhotoBitmap(context: Context, maxSide: Int): Bitmap? {
        val file = photoFile(context)
        if (file.isFile) {
            decodeFile(file, maxSide, applyExif = true)?.let { return it }
        }
        return decodeAsset(context, ASSET_PHOTO, maxSide)
    }

    /** Upright depth bitmap for CPU processing; not flipped or inverted here. */
    fun decodeDepthBitmap(context: Context, maxSide: Int): Bitmap? {
        val file = depthFile(context)
        if (file.isFile) {
            decodeFile(file, maxSide, applyExif = true)?.let { return it }
        }
        return decodeAsset(context, ASSET_DEPTH, maxSide)
    }

    /** The precomputed diffusion background. Generated files carry no EXIF. */
    fun decodeBackgroundBitmap(context: Context, maxSide: Int): Bitmap? {
        val file = bgFile(context)
        if (!file.isFile) return null
        return decodeFile(file, maxSide, applyExif = false)
    }

    fun loadPhotoThumbnail(context: Context): Bitmap? =
        decodePhotoBitmap(context, THUMBNAIL_MAX)

    fun loadDepthThumbnail(context: Context): Bitmap? =
        decodeDepthBitmap(context, THUMBNAIL_MAX)

    /** True when the two sources' aspect ratios differ by more than 2%. */
    fun aspectRatiosDiffer(context: Context): Boolean {
        val photo = photoSize(context) ?: return false
        val depth = depthSize(context) ?: return false
        val photoAspect = photo.first.toFloat() / photo.second.toFloat()
        val depthAspect = depth.first.toFloat() / depth.second.toFloat()
        val reference = max(photoAspect, depthAspect)
        if (reference <= 0f) return false
        return abs(photoAspect - depthAspect) / reference > ASPECT_TOLERANCE
    }

    private fun photoSize(context: Context): Pair<Int, Int>? {
        val file = photoFile(context)
        if (file.isFile) {
            readBounds { file.inputStream() }?.let { return it }
        }
        return readBounds { context.assets.open(ASSET_PHOTO) }
    }

    private fun depthSize(context: Context): Pair<Int, Int>? {
        val file = depthFile(context)
        if (file.isFile) {
            readBounds { file.inputStream() }?.let { return it }
        }
        return readBounds { context.assets.open(ASSET_DEPTH) }
    }

    private fun decodeFile(file: File, maxSide: Int, applyExif: Boolean): Bitmap? {
        return try {
            val decoded = decodeSampled({ file.inputStream() }, maxSide) ?: return null
            try {
                if (applyExif) {
                    applyOrientation(decoded, readOrientation { file.inputStream() })
                } else {
                    decoded
                }
            } catch (e: Exception) {
                recycleQuietly(decoded)
                null
            } catch (e: OutOfMemoryError) {
                recycleQuietly(decoded)
                null
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun decodeAsset(context: Context, name: String, maxSide: Int): Bitmap? {
        return try {
            decodeSampled({ context.assets.open(name) }, maxSide)
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun decodeUri(
        context: Context,
        uri: Uri,
        maxSide: Int,
        applyExif: Boolean
    ): Bitmap? {
        val resolver = context.contentResolver
        val open: () -> InputStream = {
            resolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
        }

        val decoded = decodeSampled(open, maxSide) ?: return null
        return try {
            if (applyExif) {
                applyOrientation(decoded, readOrientation(open))
            } else {
                decoded
            }
        } catch (e: Exception) {
            recycleQuietly(decoded)
            null
        } catch (e: OutOfMemoryError) {
            recycleQuietly(decoded)
            null
        }
    }

    /**
     * Bounds-decode, then choose a power-of-two sample size so the decoded long side is
     * between `maxSide / 2` and `maxSide`. This keeps peak memory low for 12 MP captures
     * without losing unnecessary detail relative to the import limit.
     */
    private fun decodeSampled(open: () -> InputStream, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        val longSide = max(bounds.outWidth, bounds.outHeight)
        while (longSide / (sample * 2) > maxSide / 2) {
            sample *= 2
        }

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = open().use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null
        return try {
            scaleToFit(decoded, maxSide)
        } catch (e: Exception) {
            recycleQuietly(decoded)
            null
        } catch (e: OutOfMemoryError) {
            recycleQuietly(decoded)
            null
        }
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }

    private fun scaleToFit(source: Bitmap, maxSide: Int): Bitmap {
        val longSide = max(source.width, source.height)
        if (longSide <= maxSide) return source

        val scale = maxSide.toFloat() / longSide.toFloat()
        val width = (source.width * scale).roundToInt().coerceAtLeast(1)
        val height = (source.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        if (scaled !== source) source.recycle()
        return scaled
    }

    private fun readBounds(open: () -> InputStream): Pair<Int, Int>? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open().use { BitmapFactory.decodeStream(it, null, options) }
            if (options.outWidth > 0 && options.outHeight > 0) {
                options.outWidth to options.outHeight
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun readOrientation(open: () -> InputStream): Int {
        return try {
            open().use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        if (orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED
        ) {
            return bitmap
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(270f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return bitmap
        }

        val rotated = Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true
        )
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    /** Moves the finished temp file over the target, keeping the old file on failure. */
    internal fun replaceFile(temp: File, target: File): Boolean {
        if (!temp.isFile || temp.length() == 0L) return false
        if (temp.renameTo(target)) return true

        // File.renameTo does not promise to replace an existing target on every file system.
        return try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
            true
        } catch (e: Exception) {
            false
        }
    }
}
