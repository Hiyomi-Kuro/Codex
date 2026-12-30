package com.kaori.codex.workflow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniYamlTest {
    @Test
    fun parsesPromptExampleWorkflow() {
        val yaml = """
            # comment
            name: open-settings

            variables:
              target: 蓝牙

            steps:
              - launch:
                  package: com.android.settings

              - wait:
                  text: ${'$'}{target}
                  timeoutMs: 5000

              - click:
                  text: ${'$'}{target}

              - assert:
                  exists:
                    text: 设备名称

              - screenshot:
                  name: result
        """.trimIndent()
        val root = MiniYaml.parseObject(yaml)
        assertEquals("open-settings", root.getString("name"))
        assertEquals("蓝牙", root.getJSONObject("variables").getString("target"))
        val steps = root.getJSONArray("steps")
        assertEquals(5, steps.length())
        assertEquals(
            "com.android.settings",
            steps.getJSONObject(0).getJSONObject("launch").getString("package"),
        )
        assertEquals(
            "\${target}",
            steps.getJSONObject(1).getJSONObject("wait").getString("text"),
        )
        assertEquals(5000, steps.getJSONObject(1).getJSONObject("wait").getInt("timeoutMs"))
        assertEquals("设备名称", steps.getJSONObject(3).getJSONObject("assert").getJSONObject("exists").getString("text"))
        assertEquals("result", steps.getJSONObject(4).getJSONObject("screenshot").getString("name"))
    }

    @Test
    fun parsesFlowCollectionsQuotesBooleansAndNumbers() {
        val yaml = """
            name: "quoted # not comment"
            enabled: true
            count: 3
            ratio: 1.5
            empty: null
            list: [a, "b: c", 4]
            map: {x: 1, y: two}
            note: 'it''s fine'
            block: |
              line one
              line two
        """.trimIndent()
        val root = MiniYaml.parseObject(yaml)
        assertEquals("quoted # not comment", root.getString("name"))
        assertEquals(true, root.getBoolean("enabled"))
        assertEquals(3, root.getInt("count"))
        assertEquals(1.5, root.getDouble("ratio"), 0.0001)
        assertTrue(root.isNull("empty"))
        assertEquals(3, root.getJSONArray("list").length())
        assertEquals("b: c", root.getJSONArray("list").getString(1))
        assertEquals(1, root.getJSONObject("map").getInt("x"))
        assertEquals("two", root.getJSONObject("map").getString("y"))
        assertEquals("it's fine", root.getString("note"))
        assertEquals("line one\nline two", root.getString("block"))
    }

    @Test
    fun parsesNestedControlStructuresAndParsesWorkflow() {
        val yaml = """
            name: loops
            steps:
              - if:
                  variable: mode
                  op: equals
                  value: fast
                then:
                  - click:
                      text: OK
                else:
                  - click:
                      text: Cancel
              - repeat:
                  count: 2
                  steps:
                    - tool: ui.back
                      id: back-step
              - forEach:
                  items: [a, b]
                  item: letter
                  steps:
                    - set: {name: last, value: "${'$'}{letter}"}
        """.trimIndent()
        val definition = WorkflowParser.parseText(yaml, "yaml")
        assertEquals("loops", definition.name)
        assertEquals(3, definition.steps.size)
        assertTrue(definition.steps[0] is IfStep)
        assertTrue(definition.steps[1] is RepeatStep)
        assertTrue(definition.steps[2] is ForEachStep)
        val validation = WorkflowValidator.validate(definition, setOf("ui.click", "ui.back"))
        assertTrue(validation.errors.toString(), validation.valid)
    }

    @Test
    fun emitsYamlThatParsesBack() {
        val original = MiniYaml.parseObject(
            """
            name: emit-test
            flags: [one, two]
            nested:
              key: "value: with colon"
              bool: false
            """.trimIndent(),
        )
        val emitted = MiniYaml.emit(original)
        val reparsed = MiniYaml.parseObject(emitted)
        assertEquals("emit-test", reparsed.getString("name"))
        assertEquals("two", reparsed.getJSONArray("flags").getString(1))
        assertEquals("value: with colon", reparsed.getJSONObject("nested").getString("key"))
        assertFalse(reparsed.getJSONObject("nested").getBoolean("bool"))
    }

    @Test
    fun rejectsTabsAndMalformedIndentation() {
        try {
            MiniYaml.parseObject("name: x\n\tsteps: []")
            throw AssertionError("expected tab rejection")
        } catch (exception: IllegalArgumentException) {
            assertTrue(exception.message!!.contains("Tabs"))
        }
        try {
            MiniYaml.parseObject("name: x\n  bad: y")
            throw AssertionError("expected indentation rejection")
        } catch (exception: IllegalArgumentException) {
            // expected
        }
    }
}
