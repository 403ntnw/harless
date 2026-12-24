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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.TimeSource

/** How a run ended. */
sealed interface Outcome {
    data class Completed(val answer: String) : Outcome

    /** The provider asked for a human. [transcript] holds every message of the run. */
    data class Escalated(val reason: String, val transcript: List<Message>) : Outcome

    /** A resource limit stopped the run. [limit] is "maxTurns", "maxToolCalls" or "wallClock". */
    data class Exhausted(val limit: String, val transcript: List<Message>) : Outcome

    /** Under [EscalationPolicy.FAIL_CLOSED]: the provider escalated or a limit was hit. */
    data class Failed(val reason: String) : Outcome
}

/** One trace event. [seq] counts from 0 inside a run. */
@Serializable
data class TraceEvent(
    val runId: String,
    val seq: Int,
    val kind: String,
    val detail: String,
)

/**
 * Runs one task under one contract.
 *
 * The loop asks the provider for a turn, sends tool requests through the
 * registry and stops when the provider answers or escalates, or when the
 * run reaches maxTurns, maxToolCalls or its time limit. These three are
 * counted here. The provider does not see them. The time limit of a single
 * tool call is applied by the registry and does not end the run.
 *
 * A tool request counts against maxToolCalls before the registry decides on
 * it, so a refused request uses budget too.
 *
 * The time limit for the run ends a tool call at its next suspension point,
 * through coroutine cancellation. The loop also compares the elapsed time
 * with the limit before every turn. A tool that blocks a thread is not
 * interrupted. The run then ends when that call returns.
 *
 * An exception thrown by the provider leaves [run]. This includes a timeout
 * that the provider set itself: only the time limit of the contract ends a
 * run as "wallClock".
 */
class AgentLoop(
    private val provider: ModelProvider,
    private val registry: ToolRegistry,
    private val trace: (TraceEvent) -> Unit = {},
) {
    private val json = Json { prettyPrint = false }

    /** The log that the registry of this loop writes to. */
    internal val audit: AuditLog get() = registry.audit

    suspend fun run(contract: AgentContract, task: String, runId: String = "run-${System.nanoTime()}"): Outcome {
        val transcript = mutableListOf(
            Message(Message.Role.SYSTEM, "Purpose: ${contract.purpose}"),
            Message(Message.Role.USER, task),
        )
        var toolCalls = 0
        var seq = 0
        fun emit(kind: String, detail: String) = trace(TraceEvent(runId, seq++, kind, detail))

        emit("start", "agent=${contract.agentId} provider=${provider.id} task=$task")
        val started = TimeSource.Monotonic.markNow()

        val outcome = withTimeoutOrNull(contract.limits.wallClock) {
            repeat(contract.limits.maxTurns) {
                currentCoroutineContext().ensureActive()
                // A tool that blocked the thread of the timer can return after the limit without a cancellation.
                if (started.elapsedNow() >= contract.limits.wallClock) return@withTimeoutOrNull null
                when (val turn = provider.turn(transcript, registry.describeFor(contract))) {
                    is ModelTurn.FinalAnswer -> {
                        emit("final", turn.answer)
                        return@withTimeoutOrNull Outcome.Completed(turn.answer)
                    }

                    is ModelTurn.Escalate -> {
                        emit("escalate", turn.reason)
                        return@withTimeoutOrNull escalate(contract, turn.reason, transcript)
                    }

                    is ModelTurn.ToolRequest -> {
                        if (toolCalls >= contract.limits.maxToolCalls) {
                            emit("limit", "maxToolCalls=${contract.limits.maxToolCalls}")
                            return@withTimeoutOrNull exhausted(contract, "maxToolCalls", transcript)
                        }
                        toolCalls++
                        emit("tool_request", "${turn.toolName} rationale=${turn.rationale}")
                        val result = registry.invoke(contract, turn.toolName, turn.args)
                        emit("tool_result", describe(result))
                        transcript += Message(Message.Role.ASSISTANT, "tool:${turn.toolName}(${turn.args})")
                        transcript += Message(Message.Role.TOOL, describe(result))
                    }
                }
            }
            emit("limit", "maxTurns=${contract.limits.maxTurns}")
            exhausted(contract, "maxTurns", transcript)
        }
        if (outcome != null) return outcome
        emit("limit", "wallClock=${contract.limits.wallClock}")
        return exhausted(contract, "wallClock", transcript)
    }

    private fun escalate(contract: AgentContract, reason: String, transcript: List<Message>): Outcome =
        when (contract.escalation) {
            EscalationPolicy.HANDOFF_TO_HUMAN -> Outcome.Escalated(reason, transcript.toList())
            EscalationPolicy.FAIL_CLOSED -> Outcome.Failed(reason)
        }

    private fun exhausted(contract: AgentContract, limit: String, transcript: List<Message>): Outcome =
        when (contract.escalation) {
            EscalationPolicy.HANDOFF_TO_HUMAN -> Outcome.Exhausted(limit, transcript.toList())
            EscalationPolicy.FAIL_CLOSED -> Outcome.Failed("limit exhausted: $limit")
        }

    private fun describe(result: ToolResult): String = when (result) {
        is ToolResult.Success -> json.encodeToString(result.output)
        is ToolResult.Failure -> "FAILURE(${if (result.retryable) "retryable" else "terminal"}): ${result.reason}"
        is ToolResult.Refused -> "REFUSED: ${result.reason}"
    }
}
