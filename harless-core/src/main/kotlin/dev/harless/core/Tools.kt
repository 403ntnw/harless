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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/** The result of one tool call. Failure and refusal are values of this type. They are not thrown. */
sealed interface ToolResult {
    /** The tool ran. [output] is returned to the provider as JSON. */
    data class Success(val output: JsonObject) : ToolResult

    /** The tool ran and failed, or timed out. [retryable] says whether a second call can help. */
    data class Failure(val reason: String, val retryable: Boolean) : ToolResult

    /** The call was refused: unknown tool, tool outside the contract or invalid arguments. */
    data class Refused(val reason: String) : ToolResult
}

/**
 * One action an agent can ask for. Tools run only through [ToolRegistry].
 *
 * [parameters] is free text for the provider. The registry does not validate
 * arguments against it. A tool validates its own arguments.
 */
interface Tool {
    val name: String
    val description: String

    /** Description of the parameters, shown to the provider. */
    val parameters: String

    suspend fun invoke(args: JsonObject): ToolResult
}

/**
 * Runs tools on behalf of an agent and writes each request to the audit log.
 *
 * A request for an unknown tool or a tool outside the contract returns
 * [ToolResult.Refused] and is logged with the action "refused:<name>". A tool
 * inside the contract runs under the timeout of the contract and is logged
 * with the action "tool:<name>" when the call ends. The detail of that entry
 * is "ok", "failure: <reason>", "refused: <reason>" or "cancelled".
 *
 * A tool that throws an exception is a failed call and the exception stays
 * in the registry. Two cases leave it. When the run is cancelled during the
 * call, for example by its own time limit, the call is logged as "cancelled"
 * and the cancellation goes on to the loop. When a tool throws an [Error],
 * for example the NotImplementedError of TODO(), the call is logged as a
 * failure and the error is thrown on, which ends the run.
 *
 * The entry does not hold the arguments or the output of the call. A process
 * that dies during a call leaves no entry for it.
 */
class ToolRegistry(tools: List<Tool>, internal val audit: AuditLog) {

    private val byName: Map<String, Tool> = tools.associateBy { it.name }

    init {
        require(byName.size == tools.size) { "duplicate tool names are not allowed" }
    }

    fun describeFor(contract: AgentContract): List<Tool> =
        byName.values.filter { it.name in contract.allowedTools }

    suspend fun invoke(contract: AgentContract, toolName: String, args: JsonObject): ToolResult {
        val tool = byName[toolName]
            ?: return refuse(contract, toolName, args, "unknown tool")
        if (toolName !in contract.allowedTools) {
            return refuse(contract, toolName, args, "tool not in contract allow-list")
        }
        val result = try {
            withTimeout(contract.limits.toolTimeout) { tool.invoke(args) }
        } catch (e: TimeoutCancellationException) {
            // Raised by the timeout of this call or by a time limit around the run. Only the first is a tool failure.
            if (!currentCoroutineContext().isActive) {
                audit.append(actor = contract.agentId, action = "tool:$toolName", detail = "cancelled")
                throw e
            }
            ToolResult.Failure("timed out after ${contract.limits.toolTimeout}", retryable = true)
        } catch (e: CancellationException) {
            // Raised when the run is cancelled, or by the tool itself, for example when it waits on a cancelled job.
            if (!currentCoroutineContext().isActive) {
                audit.append(actor = contract.agentId, action = "tool:$toolName", detail = "cancelled")
                throw e
            }
            ToolResult.Failure("threw ${e.javaClass.simpleName}: ${e.message}", retryable = false)
        } catch (e: IllegalArgumentException) {
            ToolResult.Refused("invalid arguments: ${e.message}")
        } catch (e: Exception) {
            ToolResult.Failure("threw ${e.javaClass.simpleName}: ${e.message}", retryable = false)
        } catch (e: Error) {
            audit.append(
                actor = contract.agentId,
                action = "tool:$toolName",
                detail = "failure: threw ${e.javaClass.simpleName}: ${e.message}",
            )
            throw e
        }
        audit.append(
            actor = contract.agentId,
            action = "tool:$toolName",
            detail = summarize(result),
        )
        return result
    }

    private fun refuse(contract: AgentContract, toolName: String, args: JsonObject, reason: String): ToolResult {
        audit.append(actor = contract.agentId, action = "refused:$toolName", detail = reason)
        return ToolResult.Refused(reason)
    }

    private fun summarize(result: ToolResult): String = when (result) {
        is ToolResult.Success -> "ok"
        is ToolResult.Failure -> "failure: ${result.reason}"
        is ToolResult.Refused -> "refused: ${result.reason}"
    }
}
