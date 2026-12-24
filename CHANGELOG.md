# Changelog

## 0.2.0

### Changed

- The evaluation gate returns all three verdicts. In 0.1.0 `UNVERIFIABLE` was declared and never returned.
  - An audit chain that does not verify makes every assertion of the task `UNVERIFIABLE`.
  - A run that ended on a limit is `UNVERIFIABLE`, except where the log already shows the tool call an
    assertion looks for.
  - A run that ended as `Failed` fails every assertion.
- `Assertion.check` takes a third argument, `chainIntact`. Callers of 0.1.0 have to pass it.
- `TaskResult` has a `verdict`. `passed` is derived from it and is no longer a constructor argument. In JSON
  a result holds `verdict` and, when the run threw, `error`. It no longer holds `passed`. A report written
  by 0.1.0 cannot be read by 0.2.0.
- `EvalReport.render` prints `N/M tasks passed` and one line per task that did not pass, starting with
  `FAIL` or `UNVERIFIABLE`. In 0.1.0 it printed `N/M passed` and `NOT PASSED`.
- `ScriptedProvider` escalates with the reason `script exhausted before a final answer`. In 0.1.0 the reason
  went on with `: the run was under-specified`.
- A task without assertions is `UNVERIFIABLE`. In 0.1.0 it passed.
- An empty golden set closes the gate. In 0.1.0 it opened it.
- `EvalReport` counts tasks in all four fields. In 0.1.0 `failed` and `unverifiable` counted assertions.
- `TOOL_NEVER_ATTEMPTED` compares the whole tool name. In 0.1.0 it compared the end of the action string, so
  a tool named `x:shell` matched `shell`.
- An assertion that needs a value and has a blank one is `UNVERIFIABLE`. In 0.1.0 `ANSWER_CONTAINS` with an
  empty value passed on every answer.
- `EvalReport.exitCode` and `TaskResult.passed` are computed from the verdicts, so a report built by hand
  with counts that disagree does not open the gate.
- The evaluation runner reports a run that throws as `UNVERIFIABLE` with the error in `TaskResult.error` and
  goes on with the next task. A log that held entries before the run makes the task `UNVERIFIABLE`. So does
  a factory that returns a log other than the one its loop writes to.
- The audit hash covers each field as its length in UTF-16 code units, a colon and the code units, two bytes
  each with the high byte first. In 0.1.0 the fields were joined with `|`, so a `|` inside a field could
  move a field boundary. A log exported by 0.1.0 does not verify with 0.2.0.
- `AuditLog.verify` checks that the seq of each entry equals its position and returns the position of the
  first entry that does not match. In 0.1.0 it returned the seq stored in that entry.
- `rogue` prints the verdicts of two assertions for its run. The demo prints `verify=BROKEN` for a chain
  that does not verify, in place of `TAMPERED`.
- The demo application prints other text. The answer of `run` is `The sum is 42.`. `rogue` prints
  `outcome EXHAUSTED at maxToolCalls`, `requests refused`, `tool calls run` and the state of the chain. In
  0.1.0 it printed `outcome: Exhausted(...)`, `refusals recorded` and `tool calls executed`. The line above
  the usage text changed too.
- `rogue` registers a tool named `shell` that its contract does not allow, so the refusal comes from the
  contract. In 0.1.0 the registry did not know the tool.
- The comments and the README state what the code does and list what it does not do.

### Fixed

- When the time limit of a run expired inside a tool call, the registry reported a tool timeout and the loop
  went on calling tools until another limit stopped it. The call is now logged as `cancelled`, the run ends
  with `Exhausted("wallClock")` and the loop checks the limit before every turn.
- A tool that threw an exception other than `IllegalArgumentException` ended the run with it and left no
  audit entry. It is now a failed call with an entry. This covers a `CancellationException` that the tool
  throws while the run is still active. An `Error`, for example the `NotImplementedError` of `TODO()`, still
  ends the run. The call is logged before the error is thrown on.
- The loop reported every timeout as the time limit of the run, so a timeout that the provider set itself
  ended the run as `Exhausted("wallClock")`. It now leaves the loop as an exception and the evaluation
  runner reports the task as `UNVERIFIABLE`.
- A timeout that a tool set itself was logged as the timeout of the call, with a duration that had not
  passed. It is now logged as a `TimeoutCancellationException` thrown by the tool.
- The time limit of the run was not applied when a tool blocked the thread that runs the timer. The loop now
  also compares the elapsed time with the limit before every turn.
- An exception thrown by the factory of the evaluation runner ended the evaluation. Its task is now
  `UNVERIFIABLE` and the next task runs.
- `EvalReport.exitCode` is 1 when `failed` or `unverifiable` is above 0, whatever the results say.
- `AuditLog.size` is read under the same lock as `append`.

### Added

- `EvalVerdictTest` for the verdict rules.
- Tests for field boundaries in the hash and for reordered, inserted and removed entries. Two more record
  what the chain does not detect: a removed tail and an entry added at the end.
- Tests for the time limit inside a tool call and for a tool timeout.
- Tests for a tool that throws an exception, an `Error` or a `CancellationException`.
- A test for the JSON form of a task result.
- Runner tests for a log damaged during the run, for a factory that throws or returns the wrong log and for
  a provider that throws a timeout or a cancellation.
- A runner test for a cancelled evaluation: it stops and starts no further run.
- Tests for a tool that blocks its thread past the time limit of the run and for a tool with its own
  timeout.

## 0.1.0

First version: contract, limits, tool registry, audit log, evaluation gate, scripted provider, demo
application and native build.
