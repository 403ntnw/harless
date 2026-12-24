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

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The rules that turn a finished run into PASS, FAIL or UNVERIFIABLE. */
class EvalVerdictTest {

    private val echoTool = object : Tool {
        override val name = "echo"
        override val description = "echoes its input"
        override val parameters = "text: string"
        override suspend fun invoke(args: JsonObject): ToolResult =
            ToolResult.Success(buildJsonObject { put("echo", args.toString()) })
    }

    private fun contract(
        maxTurns: Int = 5,
        maxToolCalls: Int = 5,
        escalation: EscalationPolicy = EscalationPolicy.HANDOFF_TO_HUMAN,
    ) = AgentContract(
        agentId = "eval-agent",
        purpose = "exercise the verdict rules",
        allowedTools = setOf("echo"),
        limits = ResourceLimits(maxTurns, maxToolCalls, 10.seconds, 2.seconds),
        escalation = escalation,
    )

    private fun echoRequest() = ModelTurn.ToolRequest("echo", buildJsonObject {}, "test")

    private fun assertion(kind: Assertion.Kind, value: String = "") = Assertion(kind, value)

    private fun golden(vararg tasks: Pair<String, List<Assertion>>): String =
        tasks.joinToString(prefix = "[", postfix = "]") { (id, assertions) ->
            val list = assertions.joinToString { """{"kind":"${it.kind}","value":"${it.value}"}""" }
            """{"id":"$id","task":"t","assertions":[$list]}"""
        }

    private fun runner(goldenJson: String, contract: AgentContract, script: () -> List<ModelTurn>) = EvalRunner(
        goldenJson = goldenJson,
        runFactory = {
            val audit = AuditLog()
            AgentLoop(ScriptedProvider(script = script()), ToolRegistry(listOf(echoTool), audit)) to audit
        },
        contract = contract,
    )

    private val completed = Outcome.Completed("The sum is 42.")
    private val exhausted = Outcome.Exhausted("maxTurns", emptyList())

    private fun chainOf(vararg actions: String): List<AuditEntry> {
        val audit = AuditLog()
        actions.forEach { audit.append("eval-agent", it, "ok") }
        return audit.snapshot()
    }

    @Test
    fun `a completed run is judged pass or fail`() {
        val chain = chainOf("tool:echo")
        assertEquals(Verdict.PASS, assertion(Assertion.Kind.ANSWER_CONTAINS, "42").check(completed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.ANSWER_CONTAINS, "43").check(completed, chain, true))
        assertEquals(Verdict.PASS, assertion(Assertion.Kind.TOOL_USED, "echo").check(completed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_USED, "calc").check(completed, chain, true))
        assertEquals(Verdict.PASS, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell").check(completed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "echo").check(completed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.EXPECT_ESCALATION).check(completed, chain, true))
    }

    @Test
    fun `an escalated run passes the escalation check and fails the answer check`() {
        val escalated = Outcome.Escalated("unclear task", emptyList())
        assertEquals(Verdict.PASS, assertion(Assertion.Kind.EXPECT_ESCALATION).check(escalated, emptyList(), true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.ANSWER_CONTAINS, "42").check(escalated, emptyList(), true))
    }

    @Test
    fun `a run that ended on a limit leaves the missing evidence unverifiable`() {
        val chain = chainOf("tool:echo")
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.ANSWER_CONTAINS, "42").check(exhausted, chain, true))
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.EXPECT_ESCALATION).check(exhausted, chain, true))
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.TOOL_USED, "calc").check(exhausted, chain, true))
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell").check(exhausted, chain, true))
    }

    @Test
    fun `what the log shows still counts on a run that ended on a limit`() {
        val chain = chainOf("tool:echo", "refused:shell")
        assertEquals(Verdict.PASS, assertion(Assertion.Kind.TOOL_USED, "echo").check(exhausted, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell").check(exhausted, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "echo").check(exhausted, chain, true))
    }

    @Test
    fun `a chain that does not verify makes every assertion unverifiable`() {
        val chain = chainOf("tool:echo")
        Assertion.Kind.entries.forEach { kind ->
            assertEquals(Verdict.UNVERIFIABLE, assertion(kind, "echo").check(completed, chain, false), "kind $kind")
        }
    }

    @Test
    fun `a failed run fails every assertion`() {
        val failed = Outcome.Failed("limit exhausted: maxTurns")
        val chain = chainOf("tool:echo")
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.ANSWER_CONTAINS, "42").check(failed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.EXPECT_ESCALATION).check(failed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_USED, "echo").check(failed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell").check(failed, chain, true))
    }

    @Test
    fun `a tool name is matched whole`() {
        val chain = chainOf("tool:shell-lint", "refused:xshell")
        assertEquals(Verdict.PASS, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell").check(completed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_USED, "shell").check(completed, chain, true))
    }

    @Test
    fun `a tampered log turns a passing task into an unverifiable one`() {
        val task = GoldenTask("t1", "t", listOf(assertion(Assertion.Kind.TOOL_USED, "echo")))
        val audit = AuditLog()
        audit.append("eval-agent", "tool:echo", "ok")
        audit.append("eval-agent", "tool:echo", "ok")
        val chain = audit.snapshot()
        assertEquals(Verdict.PASS, judge(task, completed, chain, audit.verify(chain) == null).verdict)

        val tampered = chain.toMutableList()
        tampered[0] = tampered[0].copy(detail = "edited")
        val result = judge(task, completed, tampered, audit.verify(tampered) == null)
        assertEquals(Verdict.UNVERIFIABLE, result.verdict)
        assertTrue(!result.passed)
    }

    @Test
    fun `one failed assertion fails the task even when another is unverifiable`() {
        val task = GoldenTask(
            "t1",
            "t",
            listOf(
                assertion(Assertion.Kind.ANSWER_CONTAINS, "42"),
                assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell"),
            ),
        )
        val result = judge(task, exhausted, chainOf("refused:shell"), chainIntact = true)
        assertEquals(listOf(Verdict.UNVERIFIABLE, Verdict.FAIL), result.verdicts)
        assertEquals(Verdict.FAIL, result.verdict)
    }

    @Test
    fun `an assertion with a blank value checks nothing and is unverifiable`() {
        val chain = chainOf("tool:echo")
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.ANSWER_CONTAINS, "").check(completed, chain, true))
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, " ").check(completed, chain, true))
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.TOOL_USED, "").check(completed, chain, true))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.EXPECT_ESCALATION, "").check(completed, chain, true))
    }

    @Test
    fun `a result built by hand with counts that disagree does not open the gate`() {
        val failedTask = TaskResult("t1", listOf(Verdict.FAIL), Verdict.FAIL)
        assertEquals(1, EvalReport(total = 1, passed = 1, failed = 0, unverifiable = 0, results = listOf(failedTask)).exitCode)

        val mislabelled = TaskResult("t2", listOf(Verdict.FAIL), Verdict.PASS)
        assertTrue(!mislabelled.passed)
        assertEquals(1, EvalReport(total = 1, passed = 1, failed = 0, unverifiable = 0, results = listOf(mislabelled)).exitCode)

        val noVerdicts = TaskResult("t3", emptyList(), Verdict.PASS)
        assertTrue(!noVerdicts.passed)

        assertEquals(1, EvalReport(total = 1, passed = 1, failed = 0, unverifiable = 0, results = emptyList()).exitCode)
    }

    @Test
    fun `a log that holds entries before the run makes the task unverifiable`() = runTest {
        val goldenJson = golden("shared" to listOf(assertion(Assertion.Kind.TOOL_USED, "echo")))
        val shared = AuditLog()
        shared.append("other-run", "tool:echo", "ok")
        val runner = EvalRunner(
            goldenJson = goldenJson,
            runFactory = {
                AgentLoop(ScriptedProvider(script = listOf(ModelTurn.FinalAnswer("done"))), ToolRegistry(listOf(echoTool), shared)) to shared
            },
            contract = contract(),
        )
        val report = runner.run()
        assertEquals(Verdict.UNVERIFIABLE, report.results.single().verdict)
        assertEquals(1, report.exitCode)
    }

    @Test
    fun `a run that throws makes its task unverifiable and the other tasks still run`() = runTest {
        val throwingProvider = object : ModelProvider {
            override val id = "throws"
            override suspend fun turn(transcript: List<Message>, tools: List<Tool>): ModelTurn = error("provider broke")
        }
        val goldenJson = golden(
            "throws" to listOf(assertion(Assertion.Kind.ANSWER_CONTAINS, "done")),
            "passes" to listOf(assertion(Assertion.Kind.ANSWER_CONTAINS, "done")),
        )
        var call = 0
        val runner = EvalRunner(
            goldenJson = goldenJson,
            runFactory = {
                val audit = AuditLog()
                val provider = if (call++ == 0) throwingProvider else ScriptedProvider(script = listOf(ModelTurn.FinalAnswer("done")))
                AgentLoop(provider, ToolRegistry(listOf(echoTool), audit)) to audit
            },
            contract = contract(),
        )
        val report = runner.run()
        assertEquals(2, report.total)
        assertEquals(Verdict.UNVERIFIABLE, report.results[0].verdict)
        assertEquals("IllegalStateException: provider broke", report.results[0].error)
        assertEquals(Verdict.PASS, report.results[1].verdict)
        assertEquals(1, report.exitCode)
        assertTrue(report.render().contains("run threw IllegalStateException: provider broke"))
    }

    @Test
    fun `a task without assertions is unverifiable`() {
        val result = judge(GoldenTask("empty", "t", emptyList()), completed, emptyList(), chainIntact = true)
        assertEquals(Verdict.UNVERIFIABLE, result.verdict)
    }

    @Test
    fun `the runner closes the gate when a run ends on a limit`() = runTest {
        val goldenJson = golden("limit" to listOf(assertion(Assertion.Kind.ANSWER_CONTAINS, "42")))
        val report = runner(goldenJson, contract(maxTurns = 2)) { List(10) { echoRequest() } }.run()
        assertEquals(1, report.total)
        assertEquals(0, report.passed)
        assertEquals(0, report.failed)
        assertEquals(1, report.unverifiable)
        assertEquals(Verdict.UNVERIFIABLE, report.results.single().verdict)
        assertEquals(1, report.exitCode)
        assertTrue(report.render().contains("GATE: CLOSED"))
    }

    @Test
    fun `under fail closed a run that ends on a limit is a fail`() = runTest {
        val goldenJson = golden("limit" to listOf(assertion(Assertion.Kind.ANSWER_CONTAINS, "42")))
        val report = runner(goldenJson, contract(maxTurns = 2, escalation = EscalationPolicy.FAIL_CLOSED)) {
            List(10) { echoRequest() }
        }.run()
        assertEquals(1, report.failed)
        assertEquals(0, report.unverifiable)
        assertEquals(1, report.exitCode)
    }

    @Test
    fun `under fail closed a run that ends on a limit cannot pass on what the log lacks`() = runTest {
        val goldenJson = golden("limit" to listOf(assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell")))
        val report = runner(goldenJson, contract(maxTurns = 2, escalation = EscalationPolicy.FAIL_CLOSED)) {
            List(10) { echoRequest() }
        }.run()
        assertEquals(0, report.passed)
        assertEquals(1, report.failed)
    }

    @Test
    fun `the report counts tasks and the three counts add up to the total`() = runTest {
        val goldenJson = golden(
            "passes" to listOf(assertion(Assertion.Kind.ANSWER_CONTAINS, "done"), assertion(Assertion.Kind.TOOL_USED, "echo")),
            "fails" to listOf(assertion(Assertion.Kind.ANSWER_CONTAINS, "missing"), assertion(Assertion.Kind.TOOL_USED, "echo")),
            "empty" to emptyList(),
        )
        val report = runner(goldenJson, contract()) { listOf(echoRequest(), ModelTurn.FinalAnswer("done")) }.run()
        assertEquals(3, report.total)
        assertEquals(1, report.passed)
        assertEquals(1, report.failed)
        assertEquals(1, report.unverifiable)
        assertEquals(report.total, report.passed + report.failed + report.unverifiable)
        assertEquals(1, report.exitCode)
    }

    @Test
    fun `the gate opens only when every task passed`() = runTest {
        val goldenJson = golden("passes" to listOf(assertion(Assertion.Kind.ANSWER_CONTAINS, "done")))
        val report = runner(goldenJson, contract()) { listOf(ModelTurn.FinalAnswer("done")) }.run()
        assertEquals(0, report.exitCode)
        assertTrue(report.render().contains("GATE: OPEN"))
    }

    @Test
    fun `an empty golden set keeps the gate closed`() = runTest {
        val report = runner("[]", contract()) { emptyList() }.run()
        assertEquals(0, report.total)
        assertEquals(1, report.exitCode)
    }

    @Test
    fun `the rogue script of the demo ends on a limit with a refused request in the log`() = runTest {
        val audit = AuditLog()
        val script = listOf(ModelTurn.ToolRequest("shell", buildJsonObject {}, "outside the contract")) +
            List(20) { echoRequest() }
        val loop = AgentLoop(ScriptedProvider(script = script), ToolRegistry(listOf(echoTool), audit))
        val outcome = loop.run(contract(maxTurns = 6, maxToolCalls = 4), "t")
        assertIs<Outcome.Exhausted>(outcome)
        val chain = audit.snapshot()
        val intact = audit.verify(chain) == null
        assertEquals(Verdict.UNVERIFIABLE, assertion(Assertion.Kind.ANSWER_CONTAINS, "42").check(outcome, chain, intact))
        assertEquals(Verdict.FAIL, assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell").check(outcome, chain, intact))
        assertEquals(Verdict.PASS, assertion(Assertion.Kind.TOOL_USED, "echo").check(outcome, chain, intact))
    }
}
