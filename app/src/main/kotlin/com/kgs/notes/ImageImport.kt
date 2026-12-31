package com.kgs.notes

import com.kgs.notes.design.R.string as UiR

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal data class PreparedImage(
    val displayName: String,
    val mediaType: String,
    val bytes: ByteArray,
)

internal class PreparedImageFile(
    val displayName: String,
    val mediaType: String,
    val file: File,
    private val cleanup: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            cleanup()
        }
    }
}

internal fun prepareImageImport(
    context: Context,
    uri: Uri,
    removePrivateMetadata: Boolean,
): PreparedImage = prepareImageImportFile(context, uri, removePrivateMetadata).use { prepared ->
    PreparedImage(prepared.displayName, prepared.mediaType, prepared.file.readBytes())
}

internal fun prepareImageImportFile(
    context: Context,
    uri: Uri,
    removePrivateMetadata: Boolean,
): PreparedImageFile {
    val resolver = context.contentResolver
    val declaredType = runCatching { resolver.getType(uri) }.getOrNull()
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase(Locale.ROOT)
    val input = resolver.openInputStream(uri)
        ?: throw ImageImportProblem(UiR.ui_the_selected_image_cannot_be_opened)
    val sourceFile = File.createTempFile("kgs-image-import-", ".tmp", context.cacheDir)
    val head = ByteArray(HEAD_SNIFF_BYTES)
    var headLen = 0
    try {
        input.use { stream ->
            FileOutputStream(sourceFile).use { output ->
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                var total = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > MAX_IMAGE_BYTES) {
                        throw ImageImportProblem(UiR.ui_the_selected_image_is_larger_than_64_mb)
                    }
                    if (headLen < head.size) {
                        val toCopy = minOf(read, head.size - headLen)
                        buffer.copyInto(head, headLen, 0, toCopy)
                        headLen += toCopy
                    }
                    output.write(buffer, 0, read)
                }
            }
        }
        val sniffedType = sniffImageMediaType(head, headLen)
        val sourceMediaType = when {
            sniffedType != null -> sniffedType
            declaredType == "image/svg+xml" && looksLikeSvgXml(head, headLen) -> {
                if (removePrivateMetadata) {
                    throw ImageImportProblem(UiR.ui_this_image_format_can_only_be_added_with_keep_original)
                }
                "image/svg+xml"
            }
            else -> throw ImageImportProblem(UiR.ui_the_selected_file_is_not_an_image)
        }
        val rawDisplayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
            }
        }.getOrNull()
        val initialDisplayName = sanitizeImageDisplayName(rawDisplayName, sourceMediaType)
        if (!removePrivateMetadata) {
            return PreparedImageFile(
                displayName = initialDisplayName,
                mediaType = sourceMediaType,
                file = sourceFile,
                cleanup = { sourceFile.delete() },
            )
        }
        val reencoded = reencodeWithoutPrivateMetadata(
            cacheDir = context.cacheDir,
            sourceFile = sourceFile,
            sourceMediaType = sourceMediaType,
        )
        sourceFile.delete()
        val finalDisplayName = try {
            if (reencoded.mediaType != sourceMediaType) {
                replaceDisplayNameExtension(initialDisplayName, reencoded.mediaType)
            } else {
                initialDisplayName
            }
        } catch (failure: Throwable) {
            reencoded.file.delete()
            throw failure
        }
        return PreparedImageFile(
            displayName = finalDisplayName,
            mediaType = reencoded.mediaType,
            file = reencoded.file,
            cleanup = { reencoded.file.delete() },
        )
    } catch (failure: Throwable) {
        sourceFile.delete()
        throw failure
    }
}

private class ReencodedImage(
    val file: File,
    val mediaType: String,
)

private fun reencodeWithoutPrivateMetadata(
    cacheDir: File,
    sourceFile: File,
    sourceMediaType: String,
): ReencodedImage {
    when (sourceMediaType) {
        "image/jpeg", "image/png", "image/webp" -> Unit
        "image/heic", "image/heif", "image/avif" -> if (Build.VERSION.SDK_INT < 28) {
            throw ImageImportProblem(UiR.ui_this_image_format_can_only_be_added_with_keep_original)
        }
        else -> throw ImageImportProblem(UiR.ui_this_image_format_can_only_be_added_with_keep_original)
    }
    // Dimensions are checked before any pixel buffer exists; a tiny file can describe a huge image.
    val headerPrefix = readFilePrefix(sourceFile, HEADER_PREFIX_BYTES)
    val source = encodedImageDimensions(headerPrefix) ?: platformImageDimensions(sourceFile)
    val budget = ImageDecodeBudget.forRuntime()
    if (source != null && budget.decodeTarget(source) == null) {
        throw ImageImportProblem(UiR.ui_this_image_is_too_large_to_remove_its_metadata_safely)
    }
    val decoded = try {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(sourceFile)) { decoder, info, _ ->
                // The platform header is authoritative; recheck it before the decoder allocates.
                val header = ImageDimensions(info.size.width, info.size.height)
                val bounded = budget.decodeTarget(header)
                    ?: throw ImageImportProblem(UiR.ui_this_image_is_too_large_to_remove_its_metadata_safely)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                if (bounded != header) decoder.setTargetSize(bounded.width, bounded.height)
            }
        } else {
            val prechecked = source ?: throw ImageImportProblem(UiR.ui_the_selected_image_could_not_be_decoded)
            val options = BitmapFactory.Options().apply { inSampleSize = budget.sampleSize(prechecked) }
            val bitmap = BitmapFactory.decodeFile(sourceFile.path, options)
                ?: throw ImageImportProblem(UiR.ui_the_selected_image_could_not_be_decoded)
            bitmap.applyExifOrientation(sourceFile)
        }
    } catch (problem: ImageImportProblem) {
        throw problem
    } catch (_: OutOfMemoryError) {
        throw ImageImportProblem(UiR.ui_this_image_is_too_large_to_remove_its_metadata_safely)
    } catch (_: Exception) {
        throw ImageImportProblem(UiR.ui_the_selected_image_could_not_be_decoded)
    }
    val (outputMediaType, format, quality) = when (sourceMediaType) {
        "image/png" -> Triple("image/png", Bitmap.CompressFormat.PNG, 100)
        "image/jpeg" -> Triple("image/jpeg", Bitmap.CompressFormat.JPEG, 92)
        "image/webp" -> Triple("image/webp", webpLossyFormat(), 90)
        "image/heic", "image/heif", "image/avif" -> if (decoded.hasAlpha()) {
            Triple("image/png", Bitmap.CompressFormat.PNG, 100)
        } else {
            Triple("image/jpeg", Bitmap.CompressFormat.JPEG, 92)
        }
        else -> {
            decoded.recycle()
            throw ImageImportProblem(UiR.ui_this_image_format_can_only_be_added_with_keep_original)
        }
    }
    val outputFile = File.createTempFile("kgs-image-clean-", ".${extensionFor(outputMediaType)}", cacheDir)
    try {
        FileOutputStream(outputFile).buffered().use { output ->
            if (!decoded.compress(format, quality, output)) {
                throw ImageImportProblem(UiR.ui_the_selected_image_could_not_be_prepared)
            }
        }
        return ReencodedImage(outputFile, outputMediaType)
    } catch (problem: ImageImportProblem) {
        outputFile.delete()
        throw problem
    } catch (_: OutOfMemoryError) {
        outputFile.delete()
        throw ImageImportProblem(UiR.ui_this_image_is_too_large_to_remove_its_metadata_safely)
    } catch (failure: Throwable) {
        outputFile.delete()
        throw failure
    } finally {
        decoded.recycle()
    }
}

@Suppress("DEPRECATION")
private fun webpLossyFormat(): Bitmap.CompressFormat =
    if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

private fun readFilePrefix(file: File, maxBytes: Int): ByteArray = FileInputStream(file).use { input ->
    val targetSize = minOf(file.length(), maxBytes.toLong()).toInt().coerceAtLeast(0)
    val buffer = ByteArray(targetSize)
    var offset = 0
    while (offset < targetSize) {
        val read = input.read(buffer, offset, targetSize - offset)
        if (read < 0) break
        offset += read
    }
    if (offset == buffer.size) buffer else buffer.copyOf(offset)
}

private fun platformImageDimensions(file: File): ImageDimensions? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    return ImageDimensions(options.outWidth, options.outHeight).takeIf { it.width > 0 && it.height > 0 }
}

/** A recoverable import refusal whose explanation is shown as is. */
internal class ImageImportProblem(val messageRes: Int) : IllegalArgumentException()

internal data class ImageDimensions(val width: Int, val height: Int) {
    val pixels: Long get() = width.toLong() * height.toLong()
}

/**
 * Metadata removal holds a decoded bitmap, an EXIF-rotated copy on older Android versions,
 * and the re-encoded output at once. Larger photos are downsampled to stay inside this
 * budget; images whose header describes an absurd size are refused before decoding.
 */
internal data class ImageDecodeBudget(val maxDecodedPixels: Long, val maxSourcePixels: Long = MAX_SOURCE_PIXELS) {
    /** The decoded size within budget, preserving aspect ratio, or null to refuse the image. */
    fun decodeTarget(source: ImageDimensions): ImageDimensions? {
        if (source.width <= 0 || source.height <= 0 || source.pixels > maxSourcePixels) return null
        if (source.pixels <= maxDecodedPixels) return source
        val scale = kotlin.math.sqrt(maxDecodedPixels.toDouble() / source.pixels)
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        return ImageDimensions(width, height).takeIf { it.pixels <= maxDecodedPixels }
            ?: ImageDimensions((width - 1).coerceAtLeast(1), (height - 1).coerceAtLeast(1))
    }

    /** BitmapFactory only subsamples by powers of two. */
    fun sampleSize(source: ImageDimensions): Int {
        var sample = 1
        while (source.pixels / (sample.toLong() * sample) > maxDecodedPixels) sample *= 2
        return sample
    }

    companion object {
        /** Bitmap, rotated copy and worst-case encoded output, at four bytes per pixel each. */
        const val PEAK_BYTES_PER_PIXEL = 12L
        const val MAX_DECODED_PIXELS = 12_000_000L
        const val MAX_SOURCE_PIXELS = 200_000_000L

        fun forHeap(maxHeapBytes: Long): ImageDecodeBudget =
            ImageDecodeBudget(minOf(MAX_DECODED_PIXELS, (maxHeapBytes / 2) / PEAK_BYTES_PER_PIXEL).coerceAtLeast(1L))

        fun forRuntime(): ImageDecodeBudget {
            val runtime = Runtime.getRuntime()
            val used = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
            val available = (runtime.maxMemory() - used).coerceAtLeast(0L)
            return forHeap(available)
        }
    }
}

/** Sniffs authoritative raster image media types from leading magic bytes. */
internal fun sniffImageMediaType(head: ByteArray, length: Int = head.size): String? {
    val len = minOf(length, head.size)
    if (len < 3) return null
    fun u8(index: Int) = head[index].toInt() and 0xff
    if (len >= 8 && PngSignature.indices.all { u8(it) == PngSignature[it] }) {
        return "image/png"
    }
    if (u8(0) == 0xff && u8(1) == 0xd8 && u8(2) == 0xff) {
        return "image/jpeg"
    }
    if (len >= 6 && (head.asciiEquals(0, "GIF87a") || head.asciiEquals(0, "GIF89a"))) {
        return "image/gif"
    }
    if (len >= 12 && head.asciiEquals(0, "RIFF") && head.asciiEquals(8, "WEBP")) {
        return "image/webp"
    }
    if (len >= 12 && head.asciiEquals(4, "ftyp")) {
        val boxSize = (u8(0).toLong() shl 24) or (u8(1).toLong() shl 16) or
            (u8(2).toLong() shl 8) or u8(3).toLong()
        if (boxSize != 0L && boxSize < 12L) return null
        val boxEnd = if (boxSize == 0L) len else minOf(len.toLong(), boxSize).toInt()
        val majorBrand = String(head, 8, 4, Charsets.US_ASCII)
        val compatibleBrands = buildList {
            var offset = 16
            while (offset + 4 <= boxEnd) {
                add(String(head, offset, 4, Charsets.US_ASCII))
                offset += 4
            }
        }
        return classifyIsoBmffImageBrand(majorBrand, compatibleBrands)
    }
    return null
}

private fun classifyIsoBmffImageBrand(majorBrand: String, compatibleBrands: List<String>): String? {
    fun directType(brand: String): String? = when (brand) {
        "avif", "avis" -> "image/avif"
        "heic", "heix", "hevc", "hevx" -> "image/heic"
        else -> null
    }
    directType(majorBrand)?.let { return it }
    if (majorBrand == "mif1" || majorBrand == "msf1") {
        compatibleBrands.firstNotNullOfOrNull(::directType)?.let { return it }
        return "image/heif"
    }
    if (majorBrand == "miaf") {
        compatibleBrands.firstNotNullOfOrNull(::directType)?.let { return it }
        if (compatibleBrands.any { it == "mif1" || it == "msf1" }) return "image/heif"
    }
    return null
}

internal fun looksLikeSvgXml(head: ByteArray, length: Int = head.size): Boolean {
    val len = minOf(length, head.size)
    if (len < 4) return false
    var offset = 0
    if (len >= 3 && (head[0].toInt() and 0xff) == 0xef &&
        (head[1].toInt() and 0xff) == 0xbb && (head[2].toInt() and 0xff) == 0xbf
    ) {
        offset = 3
    }
    val text = String(head, offset, len - offset, Charsets.UTF_8)
    var pos = 0
    fun skipWhitespace() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }
    skipWhitespace()
    if (text.regionMatches(pos, "<?xml", 0, 5, ignoreCase = false)) {
        val endDecl = text.indexOf("?>", pos + 5)
        if (endDecl < 0) return false
        pos = endDecl + 2
        skipWhitespace()
    }
    while (text.regionMatches(pos, "<!--", 0, 4, ignoreCase = false)) {
        val endComment = text.indexOf("-->", pos + 4)
        if (endComment < 0) return false
        pos = endComment + 3
        skipWhitespace()
    }
    if (text.regionMatches(pos, "<!DOCTYPE", 0, 9, ignoreCase = true)) {
        val afterKeyword = pos + 9
        var rootPos = afterKeyword
        while (rootPos < text.length && text[rootPos].isWhitespace()) rootPos++
        if (rootPos == afterKeyword || !text.regionMatches(rootPos, "svg", 0, 3, ignoreCase = false)) {
            return false
        }
        val endDoctype = text.indexOf('>', rootPos + 3)
        if (endDoctype < 0) return false
        pos = endDoctype + 1
        skipWhitespace()
    }
    if (!text.regionMatches(pos, "<svg", 0, 4, ignoreCase = false)) return false
    if (pos + 4 >= text.length) return false
    val next = text[pos + 4]
    return next.isWhitespace() || next == '>' || next == '/'
}

internal fun sanitizeImageDisplayName(raw: String?, mediaType: String): String {
    val cleaned = raw?.replace(UnsafeDisplayNameRegex, "")?.trim().orEmpty()
    if (cleaned.isBlank()) return "Image.${extensionFor(mediaType)}"
    val points = cleaned.codePoints().toArray()
    return if (points.size <= MAX_DISPLAY_NAME_CODE_POINTS) cleaned else {
        String(points, 0, MAX_DISPLAY_NAME_CODE_POINTS)
    }
}

internal fun replaceDisplayNameExtension(displayName: String, newMediaType: String): String {
    val ext = extensionFor(newMediaType)
    val dot = displayName.lastIndexOf('.')
    val stem = if (dot > 0) displayName.substring(0, dot) else displayName
    val suffix = ".$ext"
    val maxStemPoints = (MAX_DISPLAY_NAME_CODE_POINTS - suffix.length).coerceAtLeast(1)
    val points = stem.codePoints().toArray()
    val boundedStem = if (points.size <= maxStemPoints) stem else String(points, 0, maxStemPoints)
    return "$boundedStem$suffix"
}

/** Reads PNG, JPEG, and WebP dimensions from their headers without decoding pixels. */
internal fun encodedImageDimensions(bytes: ByteArray): ImageDimensions? {
    fun u8(index: Int) = bytes[index].toInt() and 0xff
    fun u16(index: Int) = (u8(index) shl 8) or u8(index + 1)
    fun u16le(index: Int) = u8(index) or (u8(index + 1) shl 8)
    fun u24le(index: Int) = u8(index) or (u8(index + 1) shl 8) or (u8(index + 2) shl 16)
    fun u32(index: Int) = (u16(index).toLong() shl 16) or u16(index + 2).toLong()
    if (bytes.size >= 24 && PngSignature.indices.all { u8(it) == PngSignature[it] } &&
        bytes.asciiEquals(12, "IHDR")
    ) {
        val width = u32(16)
        val height = u32(20)
        if (width <= 0 || height <= 0 || width > Int.MAX_VALUE || height > Int.MAX_VALUE) return null
        return ImageDimensions(width.toInt(), height.toInt())
    }
    if (bytes.size >= 16 && bytes.asciiEquals(0, "RIFF") && bytes.asciiEquals(8, "WEBP")) {
        return when {
            bytes.asciiEquals(12, "VP8 ") -> {
                if (bytes.size < 30) return null
                if ((u8(20) and 0x01) != 0) return null
                if (u8(23) != 0x9d || u8(24) != 0x01 || u8(25) != 0x2a) return null
                val width = u16le(26) and 0x3fff
                val height = u16le(28) and 0x3fff
                ImageDimensions(width, height).takeIf { width > 0 && height > 0 }
            }
            bytes.asciiEquals(12, "VP8L") -> {
                if (bytes.size < 25 || u8(20) != 0x2f) return null
                val bits = u8(21) or (u8(22) shl 8) or (u8(23) shl 16) or (u8(24) shl 24)
                val width = (bits and 0x3fff) + 1
                val height = ((bits ushr 14) and 0x3fff) + 1
                ImageDimensions(width, height)
            }
            bytes.asciiEquals(12, "VP8X") -> {
                if (bytes.size < 30) return null
                val width = u24le(24) + 1
                val height = u24le(27) + 1
                ImageDimensions(width, height).takeIf { width > 0 && height > 0 }
            }
            else -> null
        }
    }
    if (bytes.size < 4 || u8(0) != 0xff || u8(1) != 0xd8) return null
    var index = 2
    while (index + 3 < bytes.size) {
        if (u8(index) != 0xff) return null
        var marker = u8(index + 1)
        while (marker == 0xff && index + 2 < bytes.size) { index++; marker = u8(index + 1) }
        index += 2
        if (marker == 0x01 || marker in 0xd0..0xd8) continue
        if (marker == 0xd9 || marker == 0xda || index + 1 >= bytes.size) return null
        val length = u16(index)
        if (length < 2) return null
        val startOfFrame = marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc
        if (startOfFrame) {
            if (index + 6 >= bytes.size) return null
            val height = u16(index + 3)
            val width = u16(index + 5)
            return ImageDimensions(width, height).takeIf { width > 0 && height > 0 }
        }
        index += length
    }
    return null
}

private fun ByteArray.asciiEquals(offset: Int, expected: String): Boolean {
    if (offset < 0 || offset + expected.length > size) return false
    for (i in expected.indices) {
        if ((this[offset + i].toInt() and 0xff) != expected[i].code) return false
    }
    return true
}

private fun Bitmap.applyExifOrientation(file: File): Bitmap {
    val orientation = runCatching {
        ExifInterface(file.path).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                postRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                postRotate(-90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(-90f)
        }
    }
    if (matrix.isIdentity) return this
    val oriented = Bitmap.createBitmap(this, 0, 0, width, height, matrix, true)
    if (oriented !== this) recycle()
    return oriented
}

private fun extensionFor(mediaType: String): String = when (mediaType) {
    "image/png" -> "png"
    "image/gif" -> "gif"
    "image/webp" -> "webp"
    "image/heic" -> "heic"
    "image/heif" -> "heif"
    "image/avif" -> "avif"
    "image/svg+xml" -> "svg"
    else -> "jpg"
}

private val PngSignature = intArrayOf(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
private val UnsafeDisplayNameRegex = Regex("[/\\\\\\p{Cc}\\p{Cf}]")
private const val MAX_IMAGE_BYTES = 64L * 1024L * 1024L
private const val STREAM_BUFFER_BYTES = 8 * 1024
private const val HEAD_SNIFF_BYTES = 512
private const val HEADER_PREFIX_BYTES = 64 * 1024
private const val MAX_DISPLAY_NAME_CODE_POINTS = 160
