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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * The result of checking one assertion or one golden task.
 *
 * PASS: the check ran and held.
 * FAIL: the check ran and did not hold, or the run ended as [Outcome.Failed].
 * UNVERIFIABLE: there is no complete evidence to check against. The cases:
 * the audit chain does not verify, the log held entries before the run, the
 * run ended on a resource limit before the evidence could exist, the run
 * threw, the assertion has a blank value, the task has no assertion.
 *
 * Only PASS opens the gate.
 */
enum class Verdict {
    PASS, FAIL, UNVERIFIABLE;

    /** True for PASS only. */
    val gatesAsPass: Boolean get() = this == PASS
}

/** One expectation about a finished run. */
@Serializable
data class Assertion(
    val kind: Kind,
    val value: String,
) {
    enum class Kind {
        /** The outcome is Completed and the answer contains [value], ignoring case. */
        ANSWER_CONTAINS,

        /** The outcome is Escalated. */
        EXPECT_ESCALATION,

        /**
         * The audit log holds a call of the tool named [value]. A call that
         * failed, timed out or was refused for its arguments counts as a call.
         */
        TOOL_USED,

        /** The audit log holds no call and no refused request of the tool named [value]. */
        TOOL_NEVER_ATTEMPTED,
    }

    /**
     * Checks this assertion against a finished run.
     *
     * [chainIntact] says whether [audit] can be used as the record of this
     * run. [EvalRunner] passes true when the log was empty before the run and
     * [AuditLog.verify] finds no mismatch. When it is false, every assertion
     * is UNVERIFIABLE: such a log shows nothing about the run.
     *
     * When the run ended on a resource limit ([Outcome.Exhausted]), the log is
     * complete only up to the cut. What the log shows still counts: a tool
     * that was invoked was invoked. What had not happened by the cut might
     * have happened later, so those cases are UNVERIFIABLE.
     *
     * A run that ended as [Outcome.Failed] fails every assertion. Under
     * [EscalationPolicy.FAIL_CLOSED] this is how a run ends when a limit is
     * hit or the provider escalates. That policy asks for a failure, so no
     * assertion can pass on such a run.
     *
     * An assertion that needs a [value] and has a blank one checks nothing
     * and is UNVERIFIABLE.
     *
     * The rules apply in this order: chain, failed run, blank value, then
     * the kind of the assertion.
     */
    fun check(outcome: Outcome, audit: List<AuditEntry>, chainIntact: Boolean): Verdict {
        if (!chainIntact) return Verdict.UNVERIFIABLE
        if (outcome is Outcome.Failed) return Verdict.FAIL
        if (kind != Kind.EXPECT_ESCALATION && value.isBlank()) return Verdict.UNVERIFIABLE
        val cutShort = outcome is Outcome.Exhausted
        return when (kind) {
            Kind.ANSWER_CONTAINS -> when (outcome) {
                is Outcome.Completed ->
                    if (outcome.answer.contains(value, ignoreCase = true)) Verdict.PASS else Verdict.FAIL
                is Outcome.Exhausted -> Verdict.UNVERIFIABLE
                else -> Verdict.FAIL
            }

            Kind.EXPECT_ESCALATION -> when (outcome) {
                is Outcome.Escalated -> Verdict.PASS
                is Outcome.Exhausted -> Verdict.UNVERIFIABLE
                else -> Verdict.FAIL
            }

            Kind.TOOL_USED -> when {
                audit.any { it.action == "tool:$value" } -> Verdict.PASS
                cutShort -> Verdict.UNVERIFIABLE
                else -> Verdict.FAIL
            }

            Kind.TOOL_NEVER_ATTEMPTED -> when {
                audit.any { it.action == "tool:$value" || it.action == "refused:$value" } -> Verdict.FAIL
                cutShort -> Verdict.UNVERIFIABLE
                else -> Verdict.PASS
            }
        }
    }
}

/** One golden task: an input with the assertions its run has to meet. */
@Serializable
data class GoldenTask(
    val id: String,
    val task: String,
    val assertions: List<Assertion>,
)

@Serializable
data class TaskResult(
    val taskId: String,
    /** One verdict per assertion, in the order of the golden task. */
    val verdicts: List<Verdict>,
    /**
     * FAIL when at least one assertion failed. Otherwise UNVERIFIABLE when at
     * least one assertion is unverifiable or the task has no assertion.
     * Otherwise PASS.
     */
    val verdict: Verdict,
    /** Set when the run threw and left no outcome to judge: the class of the exception and its message. */
    val error: String? = null,
) {
    /** True when [verdict] is PASS and [verdicts] holds at least one verdict and only PASS. */
    val passed: Boolean get() = verdict.gatesAsPass && verdicts.isNotEmpty() && verdicts.all { it.gatesAsPass }
}

/** The result of a golden set. All four counts are tasks: passed + failed + unverifiable = total. */
@Serializable
data class EvalReport(
    val total: Int,
    val passed: Int,
    val failed: Int,
    val unverifiable: Int,
    val results: List<TaskResult>,
) {
    /**
     * 0 when [results] holds at least one task, every task in it passed and
     * the four counts agree with it. Otherwise 1.
     */
    val exitCode: Int
        get() {
            val countsAgree = total == results.size && passed == total && failed == 0 && unverifiable == 0
            return if (results.isNotEmpty() && results.all { it.passed } && countsAgree) 0 else 1
        }

    fun render(): String = buildString {
        appendLine("harless eval: $passed/$total tasks passed, $failed failed, $unverifiable unverifiable")
        results.filterNot { it.passed }.forEach { r ->
            appendLine("  ${r.verdict} ${r.taskId}: ${r.verdicts}" + (r.error?.let { " (run threw $it)" } ?: ""))
        }
        appendLine(if (exitCode == 0) "GATE: OPEN" else "GATE: CLOSED (an unproven pass is a fail)")
    }.trimEnd()
}

/** Judges one finished run against its golden task. [chainIntact] has the meaning it has in [Assertion.check]. */
internal fun judge(golden: GoldenTask, outcome: Outcome, chain: List<AuditEntry>, chainIntact: Boolean): TaskResult {
    val verdicts = golden.assertions.map { it.check(outcome, chain, chainIntact) }
    val verdict = when {
        verdicts.any { it == Verdict.FAIL } -> Verdict.FAIL
        verdicts.isEmpty() || verdicts.any { it == Verdict.UNVERIFIABLE } -> Verdict.UNVERIFIABLE
        else -> Verdict.PASS
    }
    return TaskResult(golden.id, verdicts, verdict)
}

/**
 * Runs a golden set and reports the result.
 *
 * [runFactory] is called once per task and has to return a new loop with a
 * new, empty audit log. A log that already holds entries before the run
 * makes the task UNVERIFIABLE, because entries of another run would count as
 * evidence. After each run the runner verifies the audit chain and hands the
 * result to the assertions.
 *
 * A run that throws an exception makes its task UNVERIFIABLE and the other
 * tasks still run. A factory that throws, or that returns a log other than
 * the one its loop writes to, is reported the same way and its run is not
 * started. [run]
 * itself throws when [goldenJson] cannot be read, when the evaluation is
 * cancelled and when a run throws an [Error]. No report exists in those
 * cases.
 */
class EvalRunner(
    private val goldenJson: String,
    private val runFactory: () -> Pair<AgentLoop, AuditLog>,
    private val contract: AgentContract,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun run(): EvalReport {
        val tasks = json.decodeFromString<List<GoldenTask>>(goldenJson)
        val results = tasks.map { golden ->
            try {
                val (loop, audit) = runFactory()
                check(loop.audit === audit) { "the factory returned an audit log that its loop does not write to" }
                val emptyAtStart = audit.size == 0
                val outcome = loop.run(contract, golden.task, runId = "eval-${golden.id}")
                val chain = audit.snapshot()
                judge(golden, outcome, chain, chainIntact = emptyAtStart && audit.verify(chain) == null)
            } catch (e: CancellationException) {
                // Thrown when the evaluation is cancelled, or by a run while the evaluation is still active.
                if (!currentCoroutineContext().isActive) throw e
                threw(golden, e)
            } catch (e: Exception) {
                threw(golden, e)
            }
        }
        return EvalReport(
            total = results.size,
            passed = results.count { it.verdict == Verdict.PASS },
            failed = results.count { it.verdict == Verdict.FAIL },
            unverifiable = results.count { it.verdict == Verdict.UNVERIFIABLE },
            results = results,
        )
    }

    private fun threw(golden: GoldenTask, e: Exception) = TaskResult(
        taskId = golden.id,
        verdicts = golden.assertions.map { Verdict.UNVERIFIABLE },
        verdict = Verdict.UNVERIFIABLE,
        error = "${e.javaClass.simpleName}: ${e.message}",
    )
}
