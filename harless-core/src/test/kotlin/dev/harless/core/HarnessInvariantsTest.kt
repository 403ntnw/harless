/*
 * Copyright (C) 2026 Enrico-Antonio Busuioc
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.harless.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.time.Instant

/** Each test name states one property the harness has to keep. */
class HarnessInvariantsTest {

    private fun limits(maxTurns: Int = 5, maxToolCalls: Int = 5) = ResourceLimits(
        maxTurns = maxTurns,
        maxToolCalls = maxToolCalls,
        wallClock = 10.seconds,
        toolTimeout = 2.seconds,
    )

    private fun contract(tools: Set<String> = setOf("echo")) = AgentContract(
        agentId = "test-agent",
        purpose = "exercise the harness invariants",
        allowedTools = tools,
        limits = limits(),
    )

    private val echoTool = object : Tool {
        override val name = "echo"
        override val description = "echoes its input"
        override val parameters = "text: string"
        override suspend fun invoke(args: JsonObject): ToolResult =
            ToolResult.Success(buildJsonObject { put("echo", args.toString()) })
    }

    @Test
    fun `a contract without limits cannot be constructed`() {
        assertFailsWith<IllegalArgumentException> {
            ResourceLimits(maxTurns = 0, maxToolCalls = 5, wallClock = 10.seconds, toolTimeout = 1.seconds)
        }
        assertFailsWith<IllegalArgumentException> {
            ResourceLimits(maxTurns = 5, maxToolCalls = -1, wallClock = 10.seconds, toolTimeout = 1.seconds)
        }
    }

    @Test
    fun `a tool outside the contract is refused and the refusal is audited`() = runTest {
        val audit = AuditLog()
        val registry = ToolRegistry(listOf(echoTool), audit)
        val result = registry.invoke(contract(tools = emptySet()), "echo", buildJsonObject {})
        assertIs<ToolResult.Refused>(result)
        assertTrue(audit.snapshot().single().action.startsWith("refused:"))
    }

    @Test
    fun `the loop stops at maxTurns and names the limit it hit`() = runTest {
        val provider = ScriptedProvider(script = List(50) {
            ModelTurn.ToolRequest("echo", buildJsonObject { put("i", it) }, "loop forever")
        })
        val audit = AuditLog()
        val loop = AgentLoop(provider, ToolRegistry(listOf(echoTool), audit))
        val c = AgentContract("looper", "spin", setOf("echo"), ResourceLimits(3, 100, 10.seconds, 2.seconds))
        val outcome = loop.run(c, "spin please")
        assertIs<Outcome.Exhausted>(outcome)
        assertEquals("maxTurns", outcome.limit)
    }

    @Test
    fun `the loop stops at maxToolCalls before the provider can spend more`() = runTest {
        val provider = ScriptedProvider(script = List(50) {
            ModelTurn.ToolRequest("echo", buildJsonObject {}, "spend")
        })
        val audit = AuditLog()
        val loop = AgentLoop(provider, ToolRegistry(listOf(echoTool), audit))
        val c = AgentContract("spender", "spend", setOf("echo"), ResourceLimits(50, 2, 10.seconds, 2.seconds))
        val outcome = loop.run(c, "spend")
        assertIs<Outcome.Exhausted>(outcome)
        assertEquals("maxToolCalls", outcome.limit)
        assertEquals(2, audit.snapshot().count { it.action == "tool:echo" })
    }

    @Test
    fun `the run stops when its time limit expires inside a tool call`() = runTest {
        var invocations = 0
        val slowTool = object : Tool {
            override val name = "slow"
            override val description = "takes 1.9 seconds"
            override val parameters = "none"
            override suspend fun invoke(args: JsonObject): ToolResult {
                invocations++
                delay(1900.milliseconds)
                return ToolResult.Success(buildJsonObject {})
            }
        }
        val audit = AuditLog()
        val provider = ScriptedProvider(script = List(8) { ModelTurn.ToolRequest("slow", buildJsonObject {}, "spend time") })
        val loop = AgentLoop(provider, ToolRegistry(listOf(slowTool), audit))
        val c = AgentContract("slow-agent", "run out of time", setOf("slow"), ResourceLimits(8, 8, 3.seconds, 2.seconds))
        val outcome = loop.run(c, "take your time")
        assertIs<Outcome.Exhausted>(outcome)
        assertEquals("wallClock", outcome.limit)
        assertEquals(2, invocations, "no tool call starts after the time limit")
        assertEquals(listOf("ok", "cancelled"), audit.snapshot().map { it.detail })
    }

    @Test
    fun `a timeout that the provider set itself is not reported as the time limit of the run`() = runTest {
        val provider = object : ModelProvider {
            override val id = "times-out"
            override suspend fun turn(transcript: List<Message>, tools: List<Tool>): ModelTurn =
                withTimeout(100.milliseconds) {
                    delay(1.seconds)
                    ModelTurn.FinalAnswer("late")
                }
        }
        val loop = AgentLoop(provider, ToolRegistry(listOf(echoTool), AuditLog()))
        assertFailsWith<TimeoutCancellationException> { loop.run(contract(), "wait for the provider") }
    }

    @Test
    fun `a tool call that exceeds its own timeout is a failure and the run goes on`() = runTest {
        val slowTool = object : Tool {
            override val name = "slow"
            override val description = "takes 5 seconds"
            override val parameters = "none"
            override suspend fun invoke(args: JsonObject): ToolResult {
                delay(5.seconds)
                return ToolResult.Success(buildJsonObject {})
            }
        }
        val audit = AuditLog()
        val provider = ScriptedProvider(
            script = listOf(ModelTurn.ToolRequest("slow", buildJsonObject {}, "too slow"), ModelTurn.FinalAnswer("done")),
        )
        val loop = AgentLoop(provider, ToolRegistry(listOf(slowTool), audit))
        val c = AgentContract("slow-agent", "time out one call", setOf("slow"), ResourceLimits(5, 5, 30.seconds, 1.seconds))
        assertIs<Outcome.Completed>(loop.run(c, "try the slow tool"))
        assertEquals("failure: timed out after 1s", audit.snapshot().single().detail)
    }

    @Test
    fun `a timeout that a tool set itself is logged as thrown by the tool`() = runTest {
        val impatientTool = object : Tool {
            override val name = "impatient"
            override val description = "sets its own timeout of 100 ms"
            override val parameters = "none"
            override suspend fun invoke(args: JsonObject): ToolResult =
                withTimeout(100.milliseconds) {
                    delay(1.seconds)
                    ToolResult.Success(buildJsonObject {})
                }
        }
        val audit = AuditLog()
        val provider = ScriptedProvider(
            script = listOf(ModelTurn.ToolRequest("impatient", buildJsonObject {}, "try"), ModelTurn.FinalAnswer("done")),
        )
        val loop = AgentLoop(provider, ToolRegistry(listOf(impatientTool), audit))
        val c = AgentContract("agent", "call a tool with its own timeout", setOf("impatient"), limits())
        assertIs<Outcome.Completed>(loop.run(c, "try the impatient tool"))
        assertTrue(audit.snapshot().single().detail.startsWith("failure: threw TimeoutCancellationException"))
    }

    @Test
    fun `the time limit of the run holds when a tool blocks the thread`() = runTest {
        var invocations = 0
        val blockingTool = object : Tool {
            override val name = "blocking"
            override val description = "blocks its thread for 60 ms"
            override val parameters = "none"
            override suspend fun invoke(args: JsonObject): ToolResult {
                invocations++
                Thread.sleep(60)
                return ToolResult.Success(buildJsonObject {})
            }
        }
        val provider = ScriptedProvider(script = List(8) { ModelTurn.ToolRequest("blocking", buildJsonObject {}, "block") })
        val loop = AgentLoop(provider, ToolRegistry(listOf(blockingTool), AuditLog()))
        val c = AgentContract(
            "agent", "block the thread", setOf("blocking"),
            ResourceLimits(8, 8, 100.milliseconds, 100.milliseconds),
        )
        val outcome = loop.run(c, "block until the limit")
        assertIs<Outcome.Exhausted>(outcome)
        assertEquals("wallClock", outcome.limit)
        assertTrue(invocations < 8, "the loop stopped before the script ended, after $invocations calls")
    }

    @Test
    fun `a tool that throws is logged as a failed call and the run goes on`() = runTest {
        val brokenTool = object : Tool {
            override val name = "broken"
            override val description = "throws"
            override val parameters = "none"
            override suspend fun invoke(args: JsonObject): ToolResult = error("disk full")
        }
        val audit = AuditLog()
        val provider = ScriptedProvider(
            script = listOf(ModelTurn.ToolRequest("broken", buildJsonObject {}, "try"), ModelTurn.FinalAnswer("done")),
        )
        val loop = AgentLoop(provider, ToolRegistry(listOf(brokenTool), audit))
        val c = AgentContract("agent", "call a broken tool", setOf("broken"), limits())
        assertIs<Outcome.Completed>(loop.run(c, "try the broken tool"))
        val entry = audit.snapshot().single()
        assertEquals("tool:broken", entry.action)
        assertEquals("failure: threw IllegalStateException: disk full", entry.detail)
    }

    @Test
    fun `a tool that throws a CancellationException while the run is active is a failed call`() = runTest {
        val waitingTool = object : Tool {
            override val name = "waiting"
            override val description = "waits on a cancelled job"
            override val parameters = "none"
            override suspend fun invoke(args: JsonObject): ToolResult {
                val job = CompletableDeferred<Int>()
                job.cancel()
                job.await()
                return ToolResult.Success(buildJsonObject {})
            }
        }
        val audit = AuditLog()
        val provider = ScriptedProvider(
            script = listOf(ModelTurn.ToolRequest("waiting", buildJsonObject {}, "try"), ModelTurn.FinalAnswer("done")),
        )
        val loop = AgentLoop(provider, ToolRegistry(listOf(waitingTool), audit))
        val c = AgentContract("agent", "call a tool that waits on a cancelled job", setOf("waiting"), limits())
        assertIs<Outcome.Completed>(loop.run(c, "try the waiting tool"))
        val entry = audit.snapshot().single()
        assertEquals("tool:waiting", entry.action)
        assertTrue(entry.detail.startsWith("failure: threw "), entry.detail)
    }

    @Test
    fun `a tool that throws an Error is logged and the error ends the run`() = runTest {
        val unfinishedTool = object : Tool {
            override val name = "unfinished"
            override val description = "is not written yet"
            override val parameters = "none"
            override suspend fun invoke(args: JsonObject): ToolResult = TODO("not yet")
        }
        val audit = AuditLog()
        val provider = ScriptedProvider(
            script = listOf(ModelTurn.ToolRequest("unfinished", buildJsonObject {}, "try"), ModelTurn.FinalAnswer("done")),
        )
        val loop = AgentLoop(provider, ToolRegistry(listOf(unfinishedTool), audit))
        val c = AgentContract("agent", "call an unfinished tool", setOf("unfinished"), limits())
        assertFailsWith<NotImplementedError> { loop.run(c, "try the unfinished tool") }
        val entry = audit.snapshot().single()
        assertEquals("tool:unfinished", entry.action)
        assertTrue(entry.detail.startsWith("failure: threw NotImplementedError"), entry.detail)
    }

    @Test
    fun `escalation carries the transcript so a human can act without re-running`() = runTest {
        val provider = ScriptedProvider(script = listOf(ModelTurn.Escalate("ambiguous requirement")))
        val loop = AgentLoop(provider, ToolRegistry(listOf(echoTool), AuditLog()))
        val outcome = loop.run(contract(), "do something underspecified")
        assertIs<Outcome.Escalated>(outcome)
        assertEquals("ambiguous requirement", outcome.reason)
        assertTrue(outcome.transcript.isNotEmpty())
    }

    @Test
    fun `the audit chain detects a single tampered entry`() {
        val audit = AuditLog()
        audit.append("a", "tool:echo", "ok")
        audit.append("a", "tool:echo", "ok")
        audit.append("a", "tool:echo", "ok")
        assertNull(audit.verify(), "an untouched chain must verify")

        val tampered = audit.snapshot().toMutableList()
        tampered[1] = tampered[1].copy(detail = "rewritten history")
        assertNotNull(audit.verify(tampered), "a tampered chain must be detected")
        assertEquals(1L, audit.verify(tampered))
    }

    @Test
    fun `a separator inside a field does not move a field boundary of the hash`() {
        val fixed = Instant.parse("2026-01-01T00:00:00Z")
        val first = AuditLog(clock = { fixed }).append("a|b", "c", "d")
        val second = AuditLog(clock = { fixed }).append("a", "b|c", "d")
        assertNotEquals(first.hash, second.hash)

        val third = AuditLog(clock = { fixed }).append("a", "1:b", "c")
        val fourth = AuditLog(clock = { fixed }).append("a1:", "b", "c")
        assertNotEquals(third.hash, fourth.hash)
    }

    @Test
    fun `two different strings never give the same hash input`() {
        val fixed = Instant.parse("2026-01-01T00:00:00Z")
        val highSurrogate = AuditLog(clock = { fixed }).append("a", "b", "\uD800")
        val otherSurrogate = AuditLog(clock = { fixed }).append("a", "b", "\uD801")
        val questionMark = AuditLog(clock = { fixed }).append("a", "b", "?")
        assertNotEquals(highSurrogate.hash, otherSurrogate.hash)
        assertNotEquals(highSurrogate.hash, questionMark.hash)
    }

    @Test
    fun `verify returns the position of the first entry that does not match`() {
        val audit = AuditLog()
        audit.append("a", "tool:echo", "one")
        audit.append("a", "tool:echo", "two")
        audit.append("a", "tool:echo", "three")
        val chain = audit.snapshot()

        val renumbered = chain.toMutableList()
        renumbered[1] = renumbered[1].copy(seq = 99)
        assertEquals(1L, audit.verify(renumbered))

        val headRemoved = chain.drop(1)
        assertEquals(0L, audit.verify(headRemoved))

        val duplicated = listOf(chain[0], chain[1], chain[1], chain[2])
        assertEquals(2L, audit.verify(duplicated))
    }

    @Test
    fun `the audit chain does not detect an entry added at the end with a computed hash`() {
        val fixed = Instant.parse("2026-01-01T00:00:00Z")
        val audit = AuditLog(clock = { fixed })
        audit.append("a", "tool:echo", "one")
        val twoEntries = AuditLog(clock = { fixed })
        twoEntries.append("a", "tool:echo", "one")
        twoEntries.append("a", "tool:echo", "added later")
        assertNull(audit.verify(twoEntries.snapshot()), "known limit, stated in the README")
    }

    @Test
    fun `the audit chain detects reordered and inserted entries`() {
        val audit = AuditLog()
        audit.append("a", "tool:echo", "one")
        audit.append("a", "tool:echo", "two")
        audit.append("a", "tool:echo", "three")
        val chain = audit.snapshot()

        val swapped = listOf(chain[0], chain[2], chain[1])
        assertNotNull(audit.verify(swapped))

        val foreign = AuditLog().append("a", "tool:echo", "inserted")
        val inserted = listOf(chain[0], foreign, chain[1], chain[2])
        assertNotNull(audit.verify(inserted))

        val middleRemoved = listOf(chain[0], chain[2])
        assertNotNull(audit.verify(middleRemoved))
    }

    @Test
    fun `the audit chain does not detect a removed tail`() {
        val audit = AuditLog()
        audit.append("a", "tool:echo", "one")
        audit.append("a", "tool:echo", "two")
        val truncated = audit.snapshot().dropLast(1)
        assertNull(audit.verify(truncated), "known limit, stated in the README")
    }

    @Test
    fun `an unverifiable verdict never gates as a pass`() {
        assertTrue(Verdict.PASS.gatesAsPass)
        assertTrue(!Verdict.FAIL.gatesAsPass)
        assertTrue(!Verdict.UNVERIFIABLE.gatesAsPass, "an unproven pass is a fail")
    }
}
