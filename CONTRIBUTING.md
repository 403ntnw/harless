# Contributing to Harless

Two rules.

**Licensing.** There is no Contributor License Agreement. Contributions come under the Developer Certificate
of Origin (https://developercertificate.org): sign your commits with `git commit -s`. Code in `harless-core`
is under Apache 2.0 and code in `harless-app` is under EUPL 1.2. A contribution takes the licence of the
module it lands in. With no CLA the project holds no rights to a contribution beyond that licence.

**Tests.** `HarnessInvariantsTest` and `EvalVerdictTest` state the properties the harness keeps. A pull
request that weakens one of them is closed. Examples: a run without limits, a refusal that is no longer
logged, an unverifiable verdict that opens the gate.

Run `gradle build` and `gradle :harless-app:run --args="eval"` before you open a pull request.
