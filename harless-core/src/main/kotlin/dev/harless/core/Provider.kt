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

import kotlinx.serialization.json.JsonObject

/** One message of the transcript. */
data class Message(val role: Role, val content: String) {
    enum class Role { SYSTEM, USER, ASSISTANT, TOOL }
}

/** What the provider returned for one turn. */
sealed interface ModelTurn {
    /** The run is finished and [answer] is its result. */
    data class FinalAnswer(val answer: String) : ModelTurn

    /** A request to run a tool. The registry checks it against the contract. */
    data class ToolRequest(val toolName: String, val args: JsonObject, val rationale: String) : ModelTurn

    /** The provider gives the task back. [reason] says why. */
    data class Escalate(val reason: String) : ModelTurn
}

/**
 * The interface between the loop and a model.
 *
 * An implementation receives the transcript and the tools the contract
 * allows, and returns one turn. It does not see the limits.
 */
interface ModelProvider {
    val id: String

    suspend fun turn(transcript: List<Message>, tools: List<Tool>): ModelTurn
}

/**
 * A provider that returns the turns of [script] in order. It ignores the
 * transcript and the tools.
 *
 * The demo, the golden set and the tests run on it, so they need no key and
 * no network and give the same result every time. It is the only provider in
 * this version. When the script is used up it escalates.
 */
class ScriptedProvider(
    override val id: String = "scripted",
    script: List<ModelTurn>,
) : ModelProvider {

    private val remaining = ArrayDeque(script)

    override suspend fun turn(transcript: List<Message>, tools: List<Tool>): ModelTurn =
        remaining.removeFirstOrNull()
            ?: ModelTurn.Escalate("script exhausted before a final answer")
}
