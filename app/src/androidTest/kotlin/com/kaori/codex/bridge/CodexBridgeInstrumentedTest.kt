package com.kaori.codex.bridge

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class CodexBridgeInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun fileStoreTextChunkedTransferBackupRestoreAndZipSafety() {
        val id = UUID.randomUUID().toString().take(8)
        val textPath = "instrumented/$id/note.txt"
        val text = "你好 Android Bridge $id"
        val written = CodexFileStore.writeText(context, mapOf("path" to textPath, "text" to text, "overwrite" to "true"))
        assertTrue(written.toString(), written.optBoolean("ok"))
        val read = CodexFileStore.readText(context, mapOf("path" to textPath))
        assertTrue(read.optBoolean("ok"))
        assertEquals(text, read.optString("text"))
        val hash = CodexFileStore.hash(context, mapOf("path" to textPath, "algorithm" to "sha256"))
        assertTrue(hash.optBoolean("ok"))
        assertEquals(64, hash.optString("hash").length)

        // Chunked upload with SHA-256 verification.
        val uploadPath = "instrumented/$id/upload.bin"
        val payload = ByteArray(70_000) { index -> (index % 61).toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it) }
        val begin = CodexFileTransferStore.begin(
            context,
            mapOf("path" to uploadPath, "size" to payload.size.toString(), "overwrite" to "true"),
        )
        assertTrue(begin.optBoolean("ok"))
        val handle = begin.optString("handle")
        var offset = 0
        while (offset < payload.size) {
            val count = minOf(32 * 1024, payload.size - offset)
            val chunk = payload.copyOfRange(offset, offset + count)
            val chunkResult = CodexFileTransferStore.writeChunk(
                context,
                mapOf(
                    "handle" to handle,
                    "offset" to offset.toString(),
                    "content64" to Base64.encodeToString(chunk, Base64.NO_WRAP),
                ),
            )
            assertTrue(chunkResult.toString(), chunkResult.optBoolean("ok"))
            offset += count
        }
        val commit = CodexFileTransferStore.commit(
            context,
            mapOf("handle" to handle, "sha256" to digest),
        )
        assertTrue(commit.toString(), commit.optBoolean("ok"))
        assertEquals(digest, CodexFileStore.stat(context, mapOf("path" to uploadPath)).optString("sha256"))

        // Destructive delete creates backup; restore requires confirmation.
        val deleted = CodexFileStore.delete(context, mapOf("path" to textPath))
        assertTrue(deleted.toString(), deleted.optBoolean("ok"))
        assertFalse(CodexFileStore.exists(context, mapOf("path" to textPath)).optBoolean("exists"))
        // Create a replacement so restore requires explicit confirmation.
        val replacement = CodexFileStore.writeText(
            context,
            mapOf("path" to textPath, "text" to "replacement", "overwrite" to "true"),
        )
        assertTrue(replacement.optBoolean("ok"))
        val restoreWithoutConfirm = CodexFileStore.restore(context, mapOf("path" to textPath))
        assertFalse(restoreWithoutConfirm.optBoolean("ok"))
        val restored = CodexFileStore.restore(context, mapOf("path" to textPath, "confirm" to "true"))
        assertTrue(restored.optBoolean("ok"))
        assertEquals(text, CodexFileStore.readText(context, mapOf("path" to textPath)).optString("text"))
        val committed = CodexFileStore.commit(context, mapOf("path" to textPath, "confirm" to "true"))
        assertTrue(committed.optBoolean("ok"))

        // ZIP extraction rejects path traversal and accepts safe archives.
        val traversalZip = zipOf(mapOf("../escape.txt" to "escaped".toByteArray()))
        val traversalPath = "instrumented/$id/traversal.zip"
        assertTrue(CodexFileStore.writeMedia(context, traversalPath, traversalZip, true).optBoolean("ok"))
        val traversalExtract = CodexFileStore.extract(
            context,
            mapOf("archive" to traversalPath, "destination" to "instrumented/$id/out"),
        )
        assertFalse(traversalExtract.optBoolean("ok"))

        val safeZip = zipOf(mapOf("folder/safe.txt" to "safe-content".toByteArray()))
        val safePath = "instrumented/$id/safe.zip"
        assertTrue(CodexFileStore.writeMedia(context, safePath, safeZip, true).optBoolean("ok"))
        val safeExtract = CodexFileStore.extract(
            context,
            mapOf("archive" to safePath, "destination" to "instrumented/$id/out"),
        )
        assertTrue(safeExtract.toString(), safeExtract.optBoolean("ok"))
        assertEquals(
            "safe-content",
            CodexFileStore.readText(context, mapOf("path" to "instrumented/$id/out/folder/safe.txt")).optString("text"),
        )
    }

    @Test
    fun workflowStoreValidatesCreatesAndDeletesDefinition() {
        val id = "instrumented-" + UUID.randomUUID().toString().take(8)
        val yaml = """
            name: instrumented-workflow
            steps:
              - tool: device.battery
              - assert:
                  exists:
                    text: Settings
        """.trimIndent()
        val validation = CodexWorkflowStore.validate(context, yaml, "yaml")
        assertTrue(validation.toString(), validation.optBoolean("valid"))
        val created = CodexWorkflowStore.create(context, yaml, "yaml", id)
        assertTrue(created.toString(), created.optBoolean("ok"))
        assertEquals(id, created.optString("id"))
        val record = CodexWorkflowStore.get(context, id)
        assertTrue(record != null)
        val deleted = CodexWorkflowStore.delete(context, id)
        assertTrue(deleted.optBoolean("ok"))
        assertFalse(CodexWorkflowStore.get(context, id) != null)
    }

    @Test
    fun mediaStoreReferenceCanBeReadInChunks() {
        val id = UUID.randomUUID().toString().take(8)
        val bytes = ByteArray(40_000) { index -> (index % 251).toByte() }
        val saved = com.kaori.codex.screen.CodexMediaStore.save(
            context = context,
            bytes = bytes,
            relativePath = "screenshots/instrumented-$id.bin",
            format = "png",
            quality = 90,
            width = 10,
            height = 10,
            inline = false,
        )
        assertTrue(saved.toString(), saved.optBoolean("ok"))
        assertTrue(saved.optBoolean("chunked"))
        val chunk1 = CodexFileStore.readChunk(
            context,
            mapOf("path" to saved.optString("path"), "offset" to "0", "length" to "32768"),
        )
        assertTrue(chunk1.optBoolean("ok"))
        assertFalse(chunk1.optBoolean("eof"))
        val chunk2 = CodexFileStore.readChunk(
            context,
            mapOf("path" to saved.optString("path"), "offset" to "32768", "length" to "32768"),
        )
        assertTrue(chunk2.optBoolean("ok"))
        assertTrue(chunk2.optBoolean("eof"))
        assertTrue(JSONObject(chunk1.toString()).optString("content64").isNotEmpty())
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
