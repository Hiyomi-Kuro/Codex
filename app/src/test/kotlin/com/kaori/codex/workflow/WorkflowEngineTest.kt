package com.kaori.codex.workflow

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WorkflowEngineTest {
    private class FakeInvoker(
        var safe: (String) -> Boolean = { true },
        var handler: (String, Map<String, String>) -> JSONObject = { _, _ -> ok() },
    ) : WorkflowToolInvoker {
        val calls = Collections.synchronizedList(ArrayList<Pair<String, Map<String, String>>>())
        override fun invoke(tool: String, args: Map<String, String>, timeoutMs: Long?): JSONObject {
            calls += tool to args
            return handler(tool, args)
        }

        override fun isRetrySafe(tool: String): Boolean = safe(tool)
    }

    @Test
    fun parsesAndExecutesPromptExampleWorkflow() {
        val yaml = """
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
        val definition = WorkflowParser.parseText(yaml, "yaml")
        val invoker = FakeInvoker { tool, args ->
            when (tool) {
                "ui.exists" -> ok().put("exists", true).put("count", 1)
                "screen.capture" -> ok().put("path", "screenshots/example.png").put("size", 100)
                else -> ok()
            }
        }
        val run = runState(definition)
        WorkflowEngine.execute(definition, run, invoker)
        assertEquals("completed", run.statusName())
        assertEquals(
            listOf("app.launch", "ui.wait", "ui.click", "ui.exists", "screen.capture"),
            invoker.calls.map { it.first },
        )
        assertEquals("com.android.settings", invoker.calls[0].second["package"])
        assertEquals("蓝牙", invoker.calls[1].second["text"])
        assertEquals("5000", invoker.calls[1].second["timeoutMs"])
        assertEquals("蓝牙", invoker.calls[2].second["text"])
        assertEquals("设备名称", invoker.calls[3].second["text"])
        val snapshot = run.snapshot(true)
        assertEquals("completed", snapshot.optString("status"))
        assertEquals(5, snapshot.optJSONArray("results")!!.length())
        val saved = snapshot.optJSONObject("variables")?.optJSONObject("result")
        assertNotNull(saved)
        assertEquals("screenshots/example.png", saved!!.optString("path"))
    }

    @Test
    fun variablesBranchLoopsAndAssertions() {
        val yaml = """
            name: logic
            variables:
              who: world
              count: 2
            steps:
              - set:
                  name: greeting
                  value: "hello ${'$'}{who}"
              - if:
                  variable: count
                  op: greaterThan
                  value: 1
                then:
                  - set: {name: branch, value: then}
                else:
                  - set: {name: branch, value: else}
              - repeat:
                  count: 3
                  steps:
                    - tool: fake.echo
                      args:
                        iteration: "${'$'}{iteration}"
              - forEach:
                  items: [a, b]
                  item: letter
                  steps:
                    - tool: fake.echo
                      args:
                        letter: "${'$'}{letter}"
                        index: "${'$'}{itemIndex}"
              - assert:
                  variable: branch
                  equals: then
        """.trimIndent()
        val definition = WorkflowParser.parseText(yaml, "yaml")
        val invoker = FakeInvoker()
        val run = runState(definition)
        WorkflowEngine.execute(definition, run, invoker)
        assertEquals(run.snapshot(true).toString(), "completed", run.statusName())
        assertEquals(listOf("1", "2", "3", "0", "1"), invoker.calls.map { it.second["iteration"] ?: it.second["index"] })
        assertEquals("a", invoker.calls[3].second["letter"])
        assertEquals("b", invoker.calls[4].second["letter"])
        val vars = run.snapshot(false).optJSONObject("variables")!!
        assertEquals("hello world", vars.optString("greeting"))
        assertEquals("then", vars.optString("branch"))
    }

    @Test
    fun breakContinuesLoopAndLoopLimits() {
        val breakYaml = """
            name: break-loop
            steps:
              - repeat:
                  count: 5
                  steps:
                    - if:
                        variable: iteration
                        op: equals
                        value: 3
                      then:
                        - break: true
                      else:
                        - tool: fake.echo
                          args: {n: "${'$'}{iteration}"}
        """.trimIndent()
        val breakDef = WorkflowParser.parseText(breakYaml, "yaml")
        val breakInvoker = FakeInvoker()
        val breakRun = runState(breakDef)
        WorkflowEngine.execute(breakDef, breakRun, breakInvoker)
        assertEquals("completed", breakRun.statusName())
        assertEquals(listOf("1", "2"), breakInvoker.calls.map { it.second["n"] })

        val continueYaml = """
            name: continue-loop
            steps:
              - repeat:
                  count: 3
                  steps:
                    - if:
                        variable: iteration
                        op: equals
                        value: 2
                      then:
                        - continue: true
                    - tool: fake.echo
                      args: {n: "${'$'}{iteration}"}
        """.trimIndent()
        val continueDef = WorkflowParser.parseText(continueYaml, "yaml")
        val continueInvoker = FakeInvoker()
        val continueRun = runState(continueDef)
        WorkflowEngine.execute(continueDef, continueRun, continueInvoker)
        assertEquals("completed", continueRun.statusName())
        assertEquals(listOf("1", "3"), continueInvoker.calls.map { it.second["n"] })
    }

    @Test
    fun failedStepStopsOrContinuesAccordingToOnError() {
        val stopDef = WorkflowParser.parseText(
            """
            name: stop-on-error
            steps:
              - tool: fake.fail
              - tool: fake.after
            """.trimIndent(),
            "yaml",
        )
        val stopInvoker = FakeInvoker { tool, _ ->
            if (tool == "fake.fail") JSONObject().put("ok", false).put("error", "boom").put("errorCode", "io_error")
            else ok()
        }
        val stopRun = runState(stopDef)
        WorkflowEngine.execute(stopDef, stopRun, stopInvoker)
        assertEquals("failed", stopRun.statusName())
        assertEquals(1, stopInvoker.calls.size)
        assertEquals("io_error", stopRun.snapshot(true).optString("errorCode"))

        val continueDef = WorkflowParser.parseText(
            """
            name: continue-on-error
            steps:
              - tool: fake.fail
                onError: continue
              - tool: fake.after
            """.trimIndent(),
            "yaml",
        )
        val continueRun = runState(continueDef)
        WorkflowEngine.execute(continueDef, continueRun, stopInvoker)
        assertEquals("completed", continueRun.statusName())
        assertEquals(listOf("fake.fail", "fake.after"), stopInvoker.calls.takeLast(2).map { it.first })
    }

    @Test
    fun assertionFailureProducesStructuredError() {
        val definition = WorkflowParser.parseText(
            """
            name: assert-fail
            steps:
              - assert:
                  exists:
                    text: missing
            """.trimIndent(),
            "yaml",
        )
        val invoker = FakeInvoker { tool, _ ->
            if (tool == "ui.exists") ok().put("exists", false) else ok()
        }
        val run = runState(definition)
        WorkflowEngine.execute(definition, run, invoker)
        assertEquals("failed", run.statusName())
        assertEquals("assertion_failed", run.snapshot(true).optString("errorCode"))
    }

    @Test
    fun retriesOnlyAllowedForSafeTools() {
        val definition = WorkflowParser.parseText(
            """
            name: retry-read
            steps:
              - tool: fake.read
                retries: 2
                retryDelayMs: 5
                args: {x: "1"}
            """.trimIndent(),
            "yaml",
        )
        val attempts = AtomicInteger()
        val invoker = FakeInvoker(
            handler = { _, _ ->
                if (attempts.incrementAndGet() < 3) {
                    JSONObject().put("ok", false).put("error", "temporary").put("errorCode", "timeout")
                } else {
                    ok().put("value", "done")
                }
            },
            safe = { true },
        )
        val run = runState(definition)
        WorkflowEngine.execute(definition, run, invoker)
        assertEquals("completed", run.statusName())
        assertEquals(3, attempts.get())

        val unsafeInvoker = FakeInvoker(safe = { false })
        val unsafeRun = runState(definition)
        WorkflowEngine.execute(definition, unsafeRun, unsafeInvoker)
        assertEquals("failed", unsafeRun.statusName())
        assertEquals(0, unsafeInvoker.calls.size)
        assertTrue(unsafeRun.snapshot(true).optString("error").contains("retries", ignoreCase = true))
    }

    @Test
    fun stepTimeoutFailsRunWithTimeoutCode() {
        val definition = WorkflowParser.parseText(
            """
            name: timeout
            steps:
              - tool: fake.slow
                timeoutMs: 120
            """.trimIndent(),
            "yaml",
        )
        val invoker = FakeInvoker { _, _ ->
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                // cancelled
            }
            ok()
        }
        val run = runState(definition, maxDurationMs = 5000)
        val started = System.currentTimeMillis()
        WorkflowEngine.execute(definition, run, invoker)
        assertEquals("failed", run.statusName())
        assertEquals("timeout", run.snapshot(true).optString("errorCode"))
        assertTrue(System.currentTimeMillis() - started < 1500)
    }

    @Test
    fun cancelAndPauseResumeUseRealRunState() {
        val cancelDef = WorkflowParser.parseText(
            """
            name: cancel-me
            steps:
              - tool: fake.block
              - tool: fake.unreachable
            """.trimIndent(),
            "yaml",
        )
        val started = CountDownLatch(1)
        val cancelInvoker = FakeInvoker { tool, _ ->
            if (tool == "fake.block") {
                started.countDown()
                try {
                    Thread.sleep(5000)
                } catch (_: InterruptedException) {
                    // cancelled
                }
                ok()
            } else {
                ok()
            }
        }
        val cancelRun = runState(cancelDef, maxDurationMs = 10_000)
        val cancelThread = Thread { WorkflowEngine.execute(cancelDef, cancelRun, cancelInvoker) }
        cancelThread.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertTrue(cancelRun.requestCancel())
        cancelThread.join(1500)
        assertFalse(cancelThread.isAlive)
        assertEquals("cancelled", cancelRun.statusName())
        assertEquals("cancelled", cancelRun.snapshot(true).optString("errorCode"))
        assertEquals(1, cancelInvoker.calls.size)

        val pauseDef = WorkflowParser.parseText(
            """
            name: pause-me
            steps:
              - tool: fake.first
              - tool: fake.second
            """.trimIndent(),
            "yaml",
        )
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val pauseInvoker = FakeInvoker { tool, _ ->
            if (tool == "fake.first") {
                firstStarted.countDown()
                releaseFirst.await(2, TimeUnit.SECONDS)
            } else {
                secondStarted.countDown()
            }
            ok()
        }
        val pauseRun = runState(pauseDef, maxDurationMs = 10_000)
        val pauseThread = Thread { WorkflowEngine.execute(pauseDef, pauseRun, pauseInvoker) }
        pauseThread.start()
        assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
        assertTrue(pauseRun.requestPause())
        releaseFirst.countDown()
        val pauseDeadline = System.currentTimeMillis() + 1500
        while (pauseRun.statusName() != "paused" && System.currentTimeMillis() < pauseDeadline) {
            Thread.sleep(20)
        }
        assertEquals("paused", pauseRun.statusName())
        assertFalse(secondStarted.await(100, TimeUnit.MILLISECONDS))
        assertTrue(pauseRun.requestResume())
        pauseThread.join(2000)
        assertEquals("completed", pauseRun.statusName())
        assertTrue(secondStarted.await(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun snapshotDiffAndStepOutputsAreAvailable() {
        val definition = WorkflowParser.parseText(
            """
            name: outputs
            steps:
              - tool: ui.observe
                id: obs
                save: screen
                args: {compact: "true"}
              - tool: fake.echo
                args:
                  frame: "${'$'}{screen.frameId}"
                  nested: "${'$'}{steps.obs.response.fingerprint}"
            """.trimIndent(),
            "yaml",
        )
        val invoker = FakeInvoker { tool, _ ->
            if (tool == "ui.observe") ok().put("frameId", "frame-9").put("fingerprint", "fp-9")
            else ok()
        }
        val run = runState(definition)
        WorkflowEngine.execute(definition, run, invoker)
        assertEquals("completed", run.statusName())
        val echoArgs = invoker.calls.last().second
        assertEquals("frame-9", echoArgs["frame"])
        assertEquals("fp-9", echoArgs["nested"])
        val snapshot = run.snapshot(true)
        assertNotNull(snapshot.optJSONObject("steps")?.optJSONObject("obs"))
    }

    @Test
    fun validationRejectsInvalidDefinitions() {
        val empty = WorkflowValidator.validateText("name: x\nsteps: []", "yaml")
        assertFalse(empty.valid)
        val unknownTool = WorkflowValidator.validateText(
            "name: x\nsteps:\n  - tool: nope.missing\n",
            "yaml",
            knownTools = setOf("ui.click"),
        )
        assertFalse(unknownTool.valid)
        assertTrue(unknownTool.errors.any { it.contains("unknown tool") })
        val unsafeRetry = WorkflowValidator.validateText(
            "name: x\nsteps:\n  - tool: ui.click\n    retries: 2\n",
            "yaml",
            knownTools = setOf("ui.click"),
            retrySafe = { false },
        )
        assertFalse(unsafeRetry.valid)
        assertTrue(unsafeRetry.errors.any { it.contains("retries") })
        val tooMany = WorkflowValidator.validateText(
            "name: x\nsteps:\n  - repeat:\n      count: 101\n      steps:\n        - tool: ui.click\n",
            "yaml",
            knownTools = setOf("ui.click"),
        )
        assertFalse(tooMany.valid)
        val breakOutside = WorkflowValidator.validateText(
            "name: x\nsteps:\n  - break: true\n",
            "yaml",
        )
        assertFalse(breakOutside.valid)
        val malformed = WorkflowValidator.validateText("name: x\n  bad: y", "yaml")
        assertFalse(malformed.valid)
        val valid = WorkflowValidator.validateText(
            """
            name: good
            steps:
              - click: {text: OK}
              - wait: {text: done, timeoutMs: 1000}
            """.trimIndent(),
            "yaml",
            knownTools = setOf("ui.click", "ui.wait"),
        )
        assertTrue(valid.errors.toString(), valid.valid)
        assertNotNull(valid.normalized)
        assertNull(WorkflowValidator.validate(WorkflowParser.parseText("name: x\nsteps: []", "yaml")).normalized)
    }

    private fun runState(
        definition: WorkflowDefinition,
        maxDurationMs: Long = 5000,
    ): WorkflowRunState = WorkflowRunState(
        runId = "run-test",
        workflowId = definition.id ?: "test",
        workflowName = definition.name,
        maxDurationMs = maxDurationMs,
        initialVariables = emptyMap(),
    )

    private companion object {
        fun ok(): JSONObject = JSONObject().put("ok", true)
    }
}
