package com.kaori.codex.protocol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CodexProtocolTest {
    @Test
    fun errorObjectCarriesStructuredCodeAndLegacyMessage() {
        val error = CodexProtocol.error(CodexErrorCode.STALE_REFERENCE, "stale")
        assertEquals(false, error.optBoolean("ok"))
        assertEquals("stale", error.optString("error"))
        assertEquals("stale_reference", error.optString("errorCode"))
    }

    @Test
    fun schemaAppliesDefaultsAndValidatesTypesRangesAndEnums() {
        val spec = testSpec(
            properties = JSONObject()
                .put("count", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 5))
                .put("mode", JSONObject().put("type", "string").put("enum", org.json.JSONArray(listOf("a", "b"))))
                .put("enabled", JSONObject().put("type", "boolean"))
                .put("nested", JSONObject().put("type", "object")
                    .put("required", org.json.JSONArray(listOf("x")))
                    .put("properties", JSONObject().put("x", JSONObject().put("type", "integer")
                        .put("minimum", 0).put("maximum", 10)))),
            required = listOf("count", "mode"),
            defaults = JSONObject().put("enabled", true),
        )
        val validated = CodexSchemaValidator.validate(
            spec,
            mapOf("count" to "3", "mode" to "a", "nested" to "{\"x\":4}"),
        )
        assertEquals("3", validated["count"])
        assertEquals("true", validated["enabled"])
        assertEquals("{\"x\":4}", validated["nested"])

        assertInvalid(spec, mapOf("mode" to "a")) { it.contains("Missing required argument 'count'") }
        assertInvalid(spec, mapOf("count" to "9", "mode" to "a")) { it.contains("must be <= 5") }
        assertInvalid(spec, mapOf("count" to "2", "mode" to "c")) { it.contains("must be one of") }
        assertInvalid(spec, mapOf("count" to "2", "mode" to "a", "enabled" to "maybe")) {
            it.contains("must be a boolean")
        }
        assertInvalid(spec, mapOf("count" to "2", "mode" to "a", "nested" to "{\"x\":11}")) {
            it.contains("must be <= 10")
        }
        assertInvalid(spec, mapOf("count" to "2", "mode" to "a", "nested" to "{}")) {
            it.contains("is required")
        }
    }

    @Test
    fun catalogLoadsEveryToolWithSchemaAndMetadata() {
        val file = listOf(
            File("src/main/assets/tool-catalog.json"),
            File("app/src/main/assets/tool-catalog.json"),
        ).first { it.isFile }
        val catalog = CodexToolCatalog.parse(file.readText(Charsets.UTF_8))
        assertEquals("1.0", catalog.protocolVersion)
        assertTrue(catalog.tools.size >= 150)
        for (name in listOf(
            "ui.observe", "ui.find", "ui.wait_stable", "event.poll", "workflow.run",
            "screen.capture", "screen.stream_start", "app.install", "file.extract",
            "network.wifi_info", "logcat.query", "display.set_brightness", "clipboard.read",
        )) {
            val spec = catalog.spec(name)
            assertNotNull("missing catalog entry: $name", spec)
            assertEquals("object", spec!!.params.optString("type"))
            assertTrue(spec.description.isNotBlank())
            assertTrue(spec.backends.isNotEmpty())
            assertTrue(spec.timeoutMs > 0)
        }
        val dump = catalog.spec("ui.dump")!!
        assertFalse(dump.mutating)
        assertTrue(catalog.spec("ui.click")!!.mutating)
        assertEquals("async", catalog.spec("workflow.run")!!.lane)
        assertTrue(catalog.names().containsAll(listOf("tools.batch", "ui.observe", "workflow.export")))
    }


    @Test
    fun everyCatalogToolHasARealRegisteredHandler() {
        val file = listOf(
            File("src/main/assets/tool-catalog.json"),
            File("app/src/main/assets/tool-catalog.json"),
        ).first { it.isFile }
        val catalog = CodexToolCatalog.parse(file.readText(Charsets.UTF_8))
        val registered = com.kaori.codex.bridge.CodexToolHandlers.registeredNames()
        assertEquals(emptySet<String>(), catalog.tools.keys - registered)
        assertEquals(emptySet<String>(), registered - catalog.tools.keys)
    }

    @Test
    fun jsonHelpersSerializationRoundTrip() {
        val source = JSONObject()
            .put("name", "测试")
            .put("number", 3)
            .put("flag", true)
            .put("nothing", JSONObject.NULL)
            .put("list", org.json.JSONArray(listOf("a", 2)))
            .put("nested", JSONObject().put("x", "y"))
        val map = CodexJson.toMap(source)
        assertEquals("测试", map["name"])
        assertEquals(null, map["nothing"])
        assertEquals(listOf("a", 2), map["list"])
        val wrapped = CodexJson.wrap(map) as JSONObject
        assertEquals("y", wrapped.getJSONObject("nested").getString("x"))
        assertEquals(2, wrapped.getJSONArray("list").getInt(1))
        assertEquals(mapOf("a" to "1", "b" to "true"), CodexJson.stringMap(JSONObject().put("a", "1").put("b", true)))
    }

    @Test
    fun argsHelpersParseTypedValues() {
        val args = CodexArgs(mapOf("n" to "4", "b" to "true", "f" to "1.5", "j" to "{\"a\":1}"))
        assertEquals(4, args.requireInt("n"))
        assertEquals(true, args.bool("b"))
        assertEquals(1.5f, args.float("f")!!, 0.0001f)
        assertEquals(1, args.jsonObject("j")!!.optInt("a"))
        try {
            args.enum("n", setOf("x", "y"))
            throw AssertionError("expected invalid enum")
        } catch (exception: CodexToolException) {
            assertEquals(CodexErrorCode.INVALID_ARGUMENT, exception.code)
        }
    }

    private fun assertInvalid(spec: CodexToolSpec, args: Map<String, String>, messageCheck: (String) -> Boolean) {
        try {
            CodexSchemaValidator.validate(spec, args)
            throw AssertionError("Expected validation failure for $args")
        } catch (exception: CodexToolException) {
            assertEquals(CodexErrorCode.INVALID_ARGUMENT, exception.code)
            assertTrue("unexpected message: ${exception.message}", messageCheck(exception.message ?: ""))
        }
    }

    private fun testSpec(
        properties: JSONObject,
        required: List<String>,
        defaults: JSONObject,
    ): CodexToolSpec = CodexToolSpec(
        name = "test.tool",
        category = "test",
        summary = "summary",
        description = "description",
        params = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("required", org.json.JSONArray(required)),
        returns = JSONObject().put("type", "object"),
        defaults = defaults,
        backends = listOf("test"),
        minSdk = null,
        timeoutMs = 8000,
        mutating = false,
        cancellable = true,
        idempotent = true,
        lane = "read",
        tags = emptyList(),
    )
}
