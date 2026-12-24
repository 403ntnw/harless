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

import kotlin.time.Duration

/**
 * Resource limits for one agent run.
 *
 * All four are required and checked in the constructor. No value stands for
 * "unlimited".
 */
data class ResourceLimits(
    /** Calls to the model provider before the run is stopped. */
    val maxTurns: Int,
    /** Tool requests in the whole run. A refused request counts. */
    val maxToolCalls: Int,
    /** Time limit for the whole run. */
    val wallClock: Duration,
    /** Time limit for one tool call. */
    val toolTimeout: Duration,
) {
    init {
        require(maxTurns in 1..10_000) { "maxTurns must be positive and bounded, got $maxTurns" }
        require(maxToolCalls in 0..100_000) { "maxToolCalls must be bounded, got $maxToolCalls" }
        require(wallClock.isPositive() && wallClock.isFinite()) { "wallClock must be positive and finite" }
        require(toolTimeout.isPositive() && toolTimeout.isFinite()) { "toolTimeout must be positive and finite" }
        require(toolTimeout <= wallClock) { "a single tool call may not outlive the whole run" }
    }
}

/** What the harness does when the agent cannot finish within its contract. */
enum class EscalationPolicy {
    /** Stop and return the transcript for a human to continue. The default. */
    HANDOFF_TO_HUMAN,

    /** End the run as [Outcome.Failed]. For pipelines with nobody to hand over to. */
    FAIL_CLOSED,
}

/**
 * The contract of one agent. [AgentLoop.run] and [ToolRegistry.invoke] both
 * take one. It has no default instance.
 */
data class AgentContract(
    /** Identifier of the agent. Written to every audit entry as the actor. */
    val agentId: String,
    /** What the agent is for, in one sentence. Sent to the provider as the system message. */
    val purpose: String,
    /** Names of the tools this agent may call. A request for any other tool is refused. */
    val allowedTools: Set<String>,
    val limits: ResourceLimits,
    val escalation: EscalationPolicy = EscalationPolicy.HANDOFF_TO_HUMAN,
) {
    init {
        require(agentId.isNotBlank()) { "agentId is mandatory" }
        require(purpose.isNotBlank()) { "purpose is mandatory" }
    }
}
