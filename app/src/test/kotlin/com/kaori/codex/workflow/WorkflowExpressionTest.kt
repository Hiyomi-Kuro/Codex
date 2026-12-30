package com.kaori.codex.workflow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowExpressionTest {
    @Test
    fun resolvesExactAndEmbeddedVariablesWithTypePreservation() {
        val vars = mapOf(
            "name" to "世界",
            "count" to 3,
            "flag" to true,
            "list" to listOf("a", "b"),
            "nested" to mapOf("value" to "ok"),
        )
        assertEquals(3, WorkflowExpression.resolve("\${count}", vars))
        assertEquals(true, WorkflowExpression.resolve("\${flag}", vars))
        assertEquals("你好 世界", WorkflowExpression.resolve("你好 \${name}", vars))
        assertEquals("ok", WorkflowExpression.resolve("\${nested.value}", vars))
        assertEquals("b", WorkflowExpression.resolve("\${list.1}", vars))
        assertEquals("count=3", WorkflowExpression.resolve(mapOf("x" to "count=\${count}"), vars)!!.let { (it as Map<*, *>)["x"] })
    }

    @Test
    fun unresolvedVariablesFailClearly() {
        try {
            WorkflowExpression.resolve("\${missing.var}", emptyMap())
            throw AssertionError("expected unresolved variable error")
        } catch (exception: WorkflowExpressionException) {
            assertTrue(exception.message!!.contains("Unresolved workflow variable"))
        }
        try {
            WorkflowExpression.resolve("\${list.5}", mapOf("list" to listOf("a")))
            throw AssertionError("expected out of range error")
        } catch (exception: WorkflowExpressionException) {
            assertTrue(exception.message!!.contains("out of range"))
        }
    }

    @Test
    fun resolveToolArgsSerializesContainersAndDropsNulls() {
        val vars = mapOf("selector" to mapOf("text" to "搜索"), "n" to 2, "b" to false)
        val args = WorkflowExpression.resolveToolArgs(
            mapOf(
                "selector" to "\${selector}",
                "n" to "\${n}",
                "b" to "\${b}",
                "nil" to null,
                "text" to "ok",
            ),
            vars,
        )
        assertEquals("{\"text\":\"搜索\"}", args["selector"])
        assertEquals("2", args["n"])
        assertEquals("false", args["b"])
        assertEquals("ok", args["text"])
        assertFalse(args.containsKey("nil"))
    }

    @Test
    fun equalityTruthinessAndNumericComparison() {
        assertTrue(WorkflowExpression.equal(2, 2L))
        assertTrue(WorkflowExpression.equal("2", 2.0))
        assertFalse(WorkflowExpression.equal("a", "b"))
        assertTrue(WorkflowExpression.truthy("yes"))
        assertFalse(WorkflowExpression.truthy(""))
        assertFalse(WorkflowExpression.truthy(0))
        assertTrue(WorkflowExpression.truthy(listOf(1)))
        assertEquals(1, WorkflowExpression.compareNumbers("10", 9))
        assertEquals(-1, WorkflowExpression.compareNumbers(1, 2))
        assertNull(WorkflowExpression.compareNumbers("abc", 2))
    }

    @Test
    fun resolvesJsonStructures() {
        val vars = mapOf("x" to "y")
        val json = JSONObject().put("key", "\${x}").put("arr", JSONArray(listOf(1, "\${x}")))
        val resolved = WorkflowExpression.resolve(json, vars) as Map<*, *>
        assertEquals("y", resolved["key"])
        assertEquals(listOf(1, "y"), resolved["arr"])
    }
}
