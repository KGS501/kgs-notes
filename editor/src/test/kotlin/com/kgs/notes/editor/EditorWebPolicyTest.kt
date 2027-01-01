package com.kgs.notes.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class EditorWebPolicyTest {
    private val id = "0123abcd-0123-4567-89ab-0123456789ab"
    private val attachment = "https://appassets.androidplatform.net/notes/.kgs-notes-attachments/note/$id.png"
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13)
    private val svg = "<?xml version=\"1.0\"?>\n<!-- drawing -->\n<svg xmlns=\"http://www.w3.org/2000/svg\"><script>x()</script></svg>"
        .toByteArray()

    @Test
    fun `blocked navigations become links only for schemes another app may open`() {
        listOf("https://example.org/a?b=1", "http://example.org", "mailto:me@example.org", "tel:+4912345", "geo:0,0")
            .forEach { assertEquals(it, EditorWebPolicy.externalLink(it)) }
        listOf(
            "${EditorWebPolicy.ASSET_ORIGIN}/assets/kgs-editor/Other%20Note.md",
            "javascript:alert(1)", "file:///sdcard/a.txt", "content://x/y", "intent://x#Intent;end", "data:text/html,x",
            "not a url", null,
        ).forEach { assertNull("$it", EditorWebPolicy.externalLink(it)) }
    }

    @Test
    fun `only the fixed bundled editor document may be a top-level page`() {
        assertTrue(EditorWebPolicy.allowsTopLevelNavigation(EditorWebPolicy.EDITOR_URL))
        assertTrue(EditorWebPolicy.allowsTopLevelNavigation("${EditorWebPolicy.EDITOR_URL}#section"))
        listOf(
            attachment,
            "https://appassets.androidplatform.net/assets/licenses/editor-tiptap.txt",
            "https://appassets.androidplatform.net/assets/kgs-editor/assets/index.js",
            "${EditorWebPolicy.EDITOR_URL}?next=1",
            "https://appassets.androidplatform.net/assets/kgs-editor/../kgs-editor/index.html",
            "https://user@appassets.androidplatform.net/assets/kgs-editor/index.html",
            "https://appassets.androidplatform.net:444/assets/kgs-editor/index.html",
            "http://appassets.androidplatform.net/assets/kgs-editor/index.html",
            "https://example.org/assets/kgs-editor/index.html",
            "javascript:alert(1)",
            "file:///android_asset/kgs-editor/index.html",
            "not a url",
            null,
        ).forEach { url ->
            assertFalse("$url", EditorWebPolicy.allowsTopLevelNavigation(url))
            assertFalse("$url", EditorWebPolicy.allowsMainFrameRequest(url))
        }
    }

    @Test
    fun `managed attachment requests need a strict uuid, note id, and an inline image extension`() {
        assertEquals(EditorWebPolicy.AttachmentRequest("note", id, "image/png"), EditorWebPolicy.attachmentRequest(attachment))
        assertEquals("image/svg+xml", EditorWebPolicy.attachmentRequest(attachment.replace(".png", ".SVG"))?.declaredType)
        assertNull(EditorWebPolicy.attachmentRequest(attachment.replace(".png", ".html")))
        assertNull(EditorWebPolicy.attachmentRequest(attachment.replace(".png", ".pdf")))
        assertNull(EditorWebPolicy.attachmentRequest(attachment.replace(id, "not-an-id")))
        assertNull(EditorWebPolicy.attachmentRequest(attachment.replace(id, "-".repeat(36))))
        assertNull(EditorWebPolicy.attachmentRequest(attachment.replace(id, id.uppercase())))
        assertNull(EditorWebPolicy.attachmentRequest(attachment.replace(".png", ".evil.png")))
        assertNull(EditorWebPolicy.attachmentRequest("$attachment/extra.html"))
        assertNull(EditorWebPolicy.attachmentRequest("$attachment?x=1"))
        assertNull(EditorWebPolicy.attachmentRequest("https://user@appassets.androidplatform.net/notes/.kgs-notes-attachments/note/$id.png"))
        assertNull(EditorWebPolicy.attachmentRequest("https://appassets.androidplatform.net/notes/../.kgs-notes-attachments/note/$id.png"))
        assertNull(EditorWebPolicy.attachmentRequest("https://appassets.androidplatform.net/notes/./.kgs-notes-attachments/note/$id.png"))
        assertNull(EditorWebPolicy.attachmentRequest("https://appassets.androidplatform.net/notes/%2e%2e/.kgs-notes-attachments/note/$id.png"))
        assertNull(EditorWebPolicy.attachmentRequest(attachment.replace("appassets.androidplatform.net", "example.org")))
    }

    @Test
    fun `subresource assets are limited to bundled editor files without sourcemaps`() {
        val jsAsset = "${EditorWebPolicy.ASSET_ORIGIN}/assets/kgs-editor/assets/index-abc123.js"
        val cssAsset = "${EditorWebPolicy.ASSET_ORIGIN}/assets/kgs-editor/assets/index-abc123.css"
        val htmlAsset = EditorWebPolicy.EDITOR_URL

        assertTrue(EditorWebPolicy.allowsSubresourceAsset(jsAsset))
        assertTrue(EditorWebPolicy.allowsSubresourceAsset(cssAsset))
        assertTrue(EditorWebPolicy.allowsSubresourceAsset(htmlAsset))

        val jsHeaders = EditorWebPolicy.subresourceAssetHeaders(jsAsset)
        assertEquals("nosniff", jsHeaders["X-Content-Type-Options"])
        assertEquals("same-origin", jsHeaders["Cross-Origin-Resource-Policy"])
        assertEquals("public, max-age=31536000, immutable", jsHeaders["Cache-Control"])
        assertEquals("public, max-age=31536000, immutable", EditorWebPolicy.subresourceAssetHeaders(cssAsset)["Cache-Control"])
        assertEquals("no-store", EditorWebPolicy.subresourceAssetHeaders(htmlAsset)["Cache-Control"])

        listOf(
            "$jsAsset.map",
            "$jsAsset.MAP",
            "$jsAsset?v=1",
            "https://user@${EditorWebPolicy.ASSET_HOST}/assets/kgs-editor/assets/index-abc123.js",
            "http://${EditorWebPolicy.ASSET_HOST}/assets/kgs-editor/assets/index-abc123.js",
            "https://example.org/assets/kgs-editor/assets/index-abc123.js",
            "${EditorWebPolicy.ASSET_ORIGIN}/assets/licenses/editor-tiptap.txt",
            "${EditorWebPolicy.ASSET_ORIGIN}/assets/kgs-editor/../licenses/editor-tiptap.txt",
            "${EditorWebPolicy.ASSET_ORIGIN}/assets/kgs-editor/%2e%2e/licenses/editor-tiptap.txt",
            attachment,
            "not a url",
            null,
        ).forEach { url ->
            assertFalse("$url", EditorWebPolicy.allowsSubresourceAsset(url))
        }
    }

    @Test
    fun `bridge links allow relative paths and safe external schemes while rejecting unsafe targets`() {
        assertEquals("../Work/Plan%20A.md", EditorWebPolicy.allowedBridgeLink("  ../Work/Plan%20A.md  "))
        assertEquals("Other Note.md", EditorWebPolicy.allowedBridgeLink("Other Note.md"))
        assertEquals("#section", EditorWebPolicy.allowedBridgeLink("#section"))
        listOf("https://example.org/a?b=1", "http://example.org", "mailto:me@example.org", "tel:+4912345", "sms:+49123", "geo:0,0")
            .forEach { assertEquals(it, EditorWebPolicy.allowedBridgeLink(it)) }
        assertEquals("a".repeat(4096), EditorWebPolicy.allowedBridgeLink("a".repeat(4096)))

        listOf(
            null,
            "",
            "   ",
            "a".repeat(4097),
            "https://example.org/a\nb",
            "https://example.org/a\rb",
            "note\u0000.md",
            "note\u007f.md",
            "note\tname.md",
            "//evil.example/path",
            "\\\\evil.example\\share",
            "javascript:alert(1)",
            "JAVASCRIPT:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "content://com.example/secret",
            "intent://x#Intent;end",
            "vbscript:msgbox(1)",
            "${EditorWebPolicy.ASSET_ORIGIN}/assets/kgs-editor/index.html",
        ).forEach { href ->
            assertNull("$href", EditorWebPolicy.allowedBridgeLink(href))
        }
    }

    @Test
    fun `served type comes from the attachment bytes and never turns raster names into markup`() {
        assertEquals("image/png", EditorWebPolicy.sniffImageType(png))
        assertEquals("image/jpeg", EditorWebPolicy.sniffImageType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals("image/gif", EditorWebPolicy.sniffImageType("GIF89a....".toByteArray()))
        assertEquals("image/webp", EditorWebPolicy.sniffImageType("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray()))
        assertEquals("image/avif", EditorWebPolicy.sniffImageType(
            byteArrayOf(0, 0, 0, 0x1C) + "ftypavif\u0000\u0000\u0000\u0000avifmif1miaf".toByteArray()))
        assertEquals("image/svg+xml", EditorWebPolicy.sniffImageType(svg))
        assertNull(EditorWebPolicy.sniffImageType("<html><script>x()</script></html>".toByteArray()))
        assertNull(EditorWebPolicy.sniffImageType(byteArrayOf()))

        // A mislabelled raster still renders under its real type.
        assertEquals("image/png", EditorWebPolicy.resolveAttachmentType("image/jpeg", null, "image/png"))
        // Markup is accepted only when declared as SVG, and SVG names cannot carry other bytes.
        assertNull(EditorWebPolicy.resolveAttachmentType("image/png", null, "image/svg+xml"))
        assertNull(EditorWebPolicy.resolveAttachmentType("image/svg+xml", null, "image/png"))
        assertNull(EditorWebPolicy.resolveAttachmentType("image/png", null, null))
        // Stored metadata outranks the file name when the app provides it.
        assertNull(EditorWebPolicy.resolveAttachmentType("image/svg+xml", "image/png", "image/svg+xml"))
        assertNull(EditorWebPolicy.resolveAttachmentType("image/png", "text/html", "image/png"))
        assertEquals("image/png", EditorWebPolicy.resolveAttachmentType("image/svg+xml", "image/png; q=1", "image/png"))
    }

    @Test
    fun `typed attachments keep every byte and refuse unproven content`() {
        val request = EditorWebPolicy.AttachmentRequest("note", id, "image/png")
        val large = png + ByteArray(5000) { it.toByte() }
        val typed = EditorWebPolicy.typedAttachment(request, null, ByteArrayInputStream(large))!!
        assertEquals("image/png", typed.mediaType)
        assertTrue(large.contentEquals(typed.data.readBytes()))
        assertNull(EditorWebPolicy.typedAttachment(request, null, ByteArrayInputStream(svg)))
        assertNull(EditorWebPolicy.typedAttachment(request, null, ByteArrayInputStream("<html>".toByteArray())))
        val svgRequest = EditorWebPolicy.AttachmentRequest("note", id, "image/svg+xml")
        assertEquals("image/svg+xml", EditorWebPolicy.typedAttachment(svgRequest, null, ByteArrayInputStream(svg))?.mediaType)
    }

    @Test
    fun `attachment responses are sandboxed inert subresources`() {
        val headers = EditorWebPolicy.attachmentHeaders()
        val csp = headers.getValue("Content-Security-Policy")
        assertTrue(csp.split(';').map { it.trim() }.contains("sandbox"))
        assertTrue(csp.startsWith("default-src 'none'"))
        assertFalse(csp.contains("script-src"))
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertEquals("same-origin", headers["Cross-Origin-Resource-Policy"])
        assertTrue(EditorWebPolicy.deniedHeaders().getValue("Content-Security-Policy").contains("sandbox"))
        assertTrue(EditorWebPolicy.editorDocumentHeaders().getValue("Content-Security-Policy").endsWith("frame-ancestors 'none'"))
    }

    @Test
    fun `editor document header policy matches the bundled meta policy and ships no sourcemaps`() {
        val assetsRoot = File("src/main/assets/kgs-editor")
        val html = File(assetsRoot, "index.html").readText()
        val meta = Regex("http-equiv=\"Content-Security-Policy\"\\s+content=\"([^\"]+)\"").find(html)!!.groupValues[1]
        assertEquals(meta, EditorWebPolicy.EDITOR_DOCUMENT_CSP)
        assertTrue(meta.contains("img-src 'self';"))
        assertFalse(meta.contains("data:"))
        assertFalse(meta.contains("blob:"))

        val files = assetsRoot.walkTopDown().filter { it.isFile }.toList()
        assertTrue("Expected bundled editor assets", files.isNotEmpty())
        assertTrue(
            "Shipped Android assets must not contain .map files",
            files.none { it.name.endsWith(".map", ignoreCase = true) },
        )
        files.filter { it.name.endsWith(".js", ignoreCase = true) }.forEach { js ->
            assertFalse("Shipped JS must not reference sourceMappingURL", js.readText().contains("sourceMappingURL"))
        }
    }
}
