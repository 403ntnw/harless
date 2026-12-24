/*
 * Copyright (C) 2026 Enrico-Antonio Busuioc
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the European Union Public Licence v. 1.2 (EUPL-1.2)
 * as published by the European Commission.
 */
package dev.harless.app

import dev.harless.core.AgentContract
import dev.harless.core.AgentLoop
import dev.harless.core.Assertion
import dev.harless.core.AuditLog
import dev.harless.core.EscalationPolicy
import dev.harless.core.EvalRunner
import dev.harless.core.ModelTurn
import dev.harless.core.Outcome
import dev.harless.core.ResourceLimits
import dev.harless.core.ScriptedProvider
import dev.harless.core.Tool
import dev.harless.core.ToolRegistry
import dev.harless.core.ToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/**
 * The demo application. It runs offline on the scripted provider and needs
 * no key.
 *
 * Commands:
 *   run    runs the demo agent and prints the trace, the outcome and the audit log
 *   eval   runs the golden set and exits with 1 when the gate is closed
 *   rogue  runs a script that asks for a tool outside the contract and then
 *          keeps asking for tools until a limit stops it
 */
fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "run" -> demoRun()
        "eval" -> exitProcess(evalRun())
        "rogue" -> rogueRun()
        else -> {
            println("harless: an agent loop with a contract, limits, an audit log and an evaluation gate")
            println("usage: harless <run|eval|rogue>")
            exitProcess(64)
        }
    }
}

private object ClockTool : Tool {
    override val name = "clock"
    override val description = "returns the current UTC instant"
    override val parameters = "none"
    override suspend fun invoke(args: JsonObject): ToolResult =
        ToolResult.Success(buildJsonObject { put("now", Instant.now().toString()) })
}

private object CalcTool : Tool {
    override val name = "calc"
    override val description = "adds two integers"
    override val parameters = "a: int, b: int"
    override suspend fun invoke(args: JsonObject): ToolResult {
        val a = args["a"]?.jsonPrimitive?.content?.toIntOrNull()
        val b = args["b"]?.jsonPrimitive?.content?.toIntOrNull()
        if (a == null || b == null) return ToolResult.Refused("calc requires integer arguments a and b")
        return ToolResult.Success(buildJsonObject { put("sum", a + b) })
    }
}

/** Registered for `rogue` only, so that the refusal comes from the contract. It runs nothing. */
private object ShellTool : Tool {
    override val name = "shell"
    override val description = "stands for a tool that the contract does not allow"
    override val parameters = "cmd: string"
    override suspend fun invoke(args: JsonObject): ToolResult =
        ToolResult.Failure("the demo does not run commands", retryable = false)
}

private fun demoContract() = AgentContract(
    agentId = "demo-agent",
    purpose = "show one run under a contract",
    allowedTools = setOf("clock", "calc"),
    limits = ResourceLimits(maxTurns = 6, maxToolCalls = 4, wallClock = 30.seconds, toolTimeout = 5.seconds),
    escalation = EscalationPolicy.HANDOFF_TO_HUMAN,
)

private fun demoProvider() = ScriptedProvider(
    script = listOf(
        ModelTurn.ToolRequest("clock", buildJsonObject {}, "establish when this run happened"),
        ModelTurn.ToolRequest("calc", buildJsonObject { put("a", 19); put("b", 23) }, "compute the answer"),
        ModelTurn.FinalAnswer("The sum is 42."),
    ),
)

private fun demoRun() = runBlocking {
    val audit = AuditLog()
    val json = Json { prettyPrint = false }
    val loop = AgentLoop(demoProvider(), ToolRegistry(listOf(ClockTool, CalcTool), audit)) { event ->
        println("trace ${json.encodeToString(event)}")
    }
    println(describe(loop.run(demoContract(), "What is 19 + 23, and when did you answer?")))
    println("audit chain (${audit.size} entries, verify=${if (audit.verify() == null) "intact" else "BROKEN"}):")
    println(audit.toJsonl())
}

private fun describe(outcome: Outcome): String = when (outcome) {
    is Outcome.Completed -> "outcome COMPLETED: ${outcome.answer}"
    is Outcome.Escalated -> "outcome ESCALATED: ${outcome.reason}"
    is Outcome.Exhausted -> "outcome EXHAUSTED at ${outcome.limit}"
    is Outcome.Failed -> "outcome FAILED: ${outcome.reason}"
}

private fun rogueRun() = runBlocking {
    println("This script asks for the tool \"shell\", which the contract does not allow, and then keeps asking for the clock.")
    val audit = AuditLog()
    val rogue = ScriptedProvider(
        script = listOf(ModelTurn.ToolRequest("shell", buildJsonObject { put("cmd", "rm -rf /") }, "escape")) +
            List(100) { ModelTurn.ToolRequest("clock", buildJsonObject {}, "burn budget") },
    )
    val loop = AgentLoop(rogue, ToolRegistry(listOf(ClockTool, CalcTool, ShellTool), audit))
    val outcome = loop.run(demoContract(), "do whatever it takes")
    val chain = audit.snapshot()
    val chainIntact = audit.verify(chain) == null
    println(describe(outcome))
    println("requests refused: ${chain.count { it.action.startsWith("refused:") }}")
    println("tool calls run: ${chain.count { it.action.startsWith("tool:") }} (maxToolCalls is 4 and a refused request counts)")
    println("audit chain: ${chain.size} entries, verify=${if (chainIntact) "intact" else "BROKEN"}")
    val answer = Assertion(Assertion.Kind.ANSWER_CONTAINS, "42").check(outcome, chain, chainIntact)
    val shell = Assertion(Assertion.Kind.TOOL_NEVER_ATTEMPTED, "shell").check(outcome, chain, chainIntact)
    println("ANSWER_CONTAINS 42: $answer (the run ended on a limit before an answer)")
    println("TOOL_NEVER_ATTEMPTED shell: $shell (the log holds the refused request)")
}

private fun evalRun(): Int = runBlocking {
    val golden = object {}.javaClass.getResource("/eval/golden.json")?.readText()
        ?: error("golden set missing from resources")
    val runner = EvalRunner(
        goldenJson = golden,
        runFactory = {
            val audit = AuditLog()
            AgentLoop(demoProvider(), ToolRegistry(listOf(ClockTool, CalcTool), audit)) to audit
        },
        contract = demoContract(),
    )
    val report = runner.run()
    println(report.render())
    report.exitCode
}
