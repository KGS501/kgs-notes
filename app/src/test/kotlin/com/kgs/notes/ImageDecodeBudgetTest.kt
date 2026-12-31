package com.kgs.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

class ImageDecodeBudgetTest {
    @Test
    fun aSmallPngDescribingAHugeImageIsMeasuredWithoutDecoding() {
        // 8192 x 8192 RGBA zero pixels compress to a few hundred KiB but decode to 256 MiB.
        val png = highlyCompressedPng(8192, 8192)
        assertTrue("fixture must stay far below the 64 MiB input cap", png.size < 2 * 1024 * 1024)
        assertEquals(ImageDimensions(8192, 8192), encodedImageDimensions(png))
        val budget = ImageDecodeBudget.forHeap(512L * 1024 * 1024)
        val target = budget.decodeTarget(ImageDimensions(8192, 8192))!!
        assertTrue(target.pixels <= budget.maxDecodedPixels)
        assertTrue(target.pixels * ImageDecodeBudget.PEAK_BYTES_PER_PIXEL <= 256L * 1024 * 1024)
        assertEquals(1f, target.width.toFloat() / target.height, .01f)
        assertTrue(ImageDimensions(8192, 8192).pixels / (budget.sampleSize(ImageDimensions(8192, 8192)).let { it * it }) <= budget.maxDecodedPixels)
    }

    @Test
    fun smallHeapsGetASmallerBudgetAndAbsurdHeadersAreRefused() {
        val small = ImageDecodeBudget.forHeap(64L * 1024 * 1024)
        assertTrue(small.maxDecodedPixels * ImageDecodeBudget.PEAK_BYTES_PER_PIXEL <= 32L * 1024 * 1024)
        assertNull(small.decodeTarget(ImageDimensions(65_535, 65_535)))
        assertNull(small.decodeTarget(ImageDimensions(0, 10)))
        val photo = ImageDimensions(1600, 1200)
        assertEquals(photo, ImageDecodeBudget.forHeap(512L * 1024 * 1024).decodeTarget(photo))
        val runtimeBudget = ImageDecodeBudget.forRuntime()
        assertTrue(runtimeBudget.maxDecodedPixels in 1L..ImageDecodeBudget.MAX_DECODED_PIXELS)
    }

    @Test
    fun readsJpegFrameDimensionsAfterMetadataSegments() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(),
            0xff.toByte(), 0xe1.toByte(), 0, 6, 'E'.code.toByte(), 'x'.code.toByte(), 0, 0,
            0xff.toByte(), 0xc2.toByte(), 0, 17, 8, 0x30, 0x39, 0x75, 0x30, 3) + ByteArray(12)
        assertEquals(ImageDimensions(30000, 12345), encodedImageDimensions(jpeg))
        assertNull(encodedImageDimensions(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun readsWebpVp8Vp8lAndVp8xDimensions() {
        assertEquals(ImageDimensions(1920, 1080), encodedImageDimensions(webpVp8(1920, 1080)))
        assertEquals(ImageDimensions(4096, 2304), encodedImageDimensions(webpVp8l(4096, 2304)))
        assertEquals(ImageDimensions(16_000, 12_000), encodedImageDimensions(webpVp8x(16_000, 12_000)))

        // Invalid start code / signature / truncation are rejected.
        val badVp8 = webpVp8(100, 100).apply { this[23] = 0x00 }
        assertNull(encodedImageDimensions(badVp8))
        val badVp8l = webpVp8l(100, 100).apply { this[20] = 0x00 }
        assertNull(encodedImageDimensions(badVp8l))
        assertNull(encodedImageDimensions(webpVp8x(100, 100).copyOf(20)))
    }

    @Test
    fun sniffsRasterMagicBytesAndRejectsNonImages() {
        assertEquals("image/png", sniffImageMediaType(highlyCompressedPng(2, 2)))
        assertEquals("image/jpeg", sniffImageMediaType(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte())))
        assertEquals("image/gif", sniffImageMediaType("GIF87a0000".toByteArray(Charsets.US_ASCII)))
        assertEquals("image/gif", sniffImageMediaType("GIF89a0000".toByteArray(Charsets.US_ASCII)))
        assertEquals("image/webp", sniffImageMediaType(webpVp8(10, 10)))

        assertEquals("image/heic", sniffImageMediaType(ftyp("heic")))
        assertEquals("image/heic", sniffImageMediaType(ftyp("heix")))
        assertEquals("image/heic", sniffImageMediaType(ftyp("hevc")))
        assertEquals("image/heic", sniffImageMediaType(ftyp("hevx")))
        assertEquals("image/heif", sniffImageMediaType(ftyp("mif1")))
        assertEquals("image/heif", sniffImageMediaType(ftyp("msf1")))
        assertEquals("image/heic", sniffImageMediaType(ftyp("mif1", "mif1", "heic")))
        assertEquals("image/avif", sniffImageMediaType(ftyp("avif")))
        assertEquals("image/avif", sniffImageMediaType(ftyp("avis")))
        assertEquals("image/avif", sniffImageMediaType(ftyp("mif1", "avif")))

        // Non-images, video containers, HTML, SVG, and empty files are not sniffed as raster images.
        assertNull(sniffImageMediaType(ftyp("isom", "mp41")))
        assertNull(sniffImageMediaType(ftyp("mp42", "isom")))
        assertNull(sniffImageMediaType("<html><body>hi</body></html>".toByteArray(Charsets.UTF_8)))
        assertNull(sniffImageMediaType("<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".toByteArray(Charsets.UTF_8)))
        assertNull(sniffImageMediaType("plain text".toByteArray(Charsets.UTF_8)))
        assertNull(sniffImageMediaType(ByteArray(0)))
    }

    @Test
    fun svgXmlDetectionAcceptsValidSvgAndRejectsHtmlOrSpoofedContent() {
        assertTrue(looksLikeSvgXml("<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".toByteArray(Charsets.UTF_8)))
        val withBomAndProlog = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) +
            "<?xml version=\"1.0\"?>\n<!-- icon -->\n<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\">\n<svg viewBox=\"0 0 1 1\"/>".toByteArray(Charsets.UTF_8)
        assertTrue(looksLikeSvgXml(withBomAndProlog))

        assertFalse(looksLikeSvgXml("<!DOCTYPE html><html><svg></svg></html>".toByteArray(Charsets.UTF_8)))
        assertFalse(looksLikeSvgXml("<html><body><svg></svg></body></html>".toByteArray(Charsets.UTF_8)))
        assertFalse(looksLikeSvgXml("<script>alert(1)</script>".toByteArray(Charsets.UTF_8)))
        assertFalse(looksLikeSvgXml("<svgfoo></svgfoo>".toByteArray(Charsets.UTF_8)))
        assertFalse(looksLikeSvgXml(ByteArray(0)))
    }

    @Test
    fun sanitizesDisplayNamesAndReplacesExtensionsCleanly() {
        assertEquals("Pine.png", sanitizeImageDisplayName("Pine.png", "image/png"))
        assertEquals("foldername.jpg", sanitizeImageDisplayName("folder/name\u0000\u202E\\\n.jpg", "image/jpeg"))
        assertEquals("Image.webp", sanitizeImageDisplayName("///\\\u0007\u202E", "image/webp"))
        assertEquals("Image.heic", sanitizeImageDisplayName(null, "image/heic"))

        val longName = "a".repeat(200) + ".png"
        val sanitized = sanitizeImageDisplayName(longName, "image/png")
        assertEquals(160, sanitized.codePointCount(0, sanitized.length))

        assertEquals("holiday.jpg", replaceDisplayNameExtension("holiday.heic", "image/jpeg"))
        assertEquals("sticker.png", replaceDisplayNameExtension("sticker.avif", "image/png"))
        assertEquals("camera.jpg", replaceDisplayNameExtension("camera", "image/jpeg"))
        assertEquals(".hidden.jpg", replaceDisplayNameExtension(".hidden", "image/jpeg"))
    }

    private fun webpVp8(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(bytes, 8)
        "VP8 ".toByteArray(Charsets.US_ASCII).copyInto(bytes, 12)
        bytes[20] = 0x00 // keyframe
        bytes[23] = 0x9d.toByte()
        bytes[24] = 0x01
        bytes[25] = 0x2a
        bytes[26] = (width and 0xff).toByte()
        bytes[27] = ((width ushr 8) and 0x3f).toByte()
        bytes[28] = (height and 0xff).toByte()
        bytes[29] = ((height ushr 8) and 0x3f).toByte()
        return bytes
    }

    private fun webpVp8l(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(25)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(bytes, 8)
        "VP8L".toByteArray(Charsets.US_ASCII).copyInto(bytes, 12)
        bytes[20] = 0x2f
        val packed = ((width - 1) and 0x3fff) or (((height - 1) and 0x3fff) shl 14)
        bytes[21] = (packed and 0xff).toByte()
        bytes[22] = ((packed ushr 8) and 0xff).toByte()
        bytes[23] = ((packed ushr 16) and 0xff).toByte()
        bytes[24] = ((packed ushr 24) and 0xff).toByte()
        return bytes
    }

    private fun webpVp8x(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(bytes, 8)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(bytes, 12)
        val w = width - 1
        val h = height - 1
        bytes[24] = (w and 0xff).toByte()
        bytes[25] = ((w ushr 8) and 0xff).toByte()
        bytes[26] = ((w ushr 16) and 0xff).toByte()
        bytes[27] = (h and 0xff).toByte()
        bytes[28] = ((h ushr 8) and 0xff).toByte()
        bytes[29] = ((h ushr 16) and 0xff).toByte()
        return bytes
    }

    private fun ftyp(majorBrand: String, vararg compatibleBrands: String): ByteArray {
        val size = 16 + compatibleBrands.size * 4
        val out = ByteArrayOutputStream(size)
        DataOutputStream(out).use { data ->
            data.writeInt(size)
            data.write("ftyp".toByteArray(Charsets.US_ASCII))
            data.write(majorBrand.toByteArray(Charsets.US_ASCII))
            data.writeInt(0)
            compatibleBrands.forEach { data.write(it.toByteArray(Charsets.US_ASCII)) }
        }
        return out.toByteArray()
    }

    private fun highlyCompressedPng(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        fun chunk(type: String, data: ByteArray) {
            val stream = DataOutputStream(out)
            stream.writeInt(data.size)
            val typed = type.toByteArray(Charsets.US_ASCII) + data
            stream.write(typed)
            stream.writeInt(CRC32().apply { update(typed) }.value.toInt())
        }
        val header = ByteArrayOutputStream().also { DataOutputStream(it).apply {
            writeInt(width); writeInt(height); writeByte(8); writeByte(6); writeByte(0); writeByte(0); writeByte(0)
        } }.toByteArray()
        chunk("IHDR", header)
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed, Deflater(9)).use { zipped ->
            val row = ByteArray(1 + width * 4)
            repeat(height) { zipped.write(row) }
        }
        chunk("IDAT", compressed.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }
}
