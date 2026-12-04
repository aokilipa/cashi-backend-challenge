# Cashi Backend Challenge — Agent Instructions

## Read first

Before changing application code, read:

1. `docs/backend-kotlin-restate-coding-challenge.md` for the required behavior and response contract.
2. `docs/solution-design.md` for module seams, data flow, and defence rationale.
3. `docs/kotlin-restate-fees-implementation-spec.md` for detailed state, retry, persistence, and test behavior.

Those documents are authoritative for this challenge. If implementation and specification disagree, preserve the public contract and call out the discrepancy before changing durable behavior.

## Architecture constraints

- Use Kotlin, Restate, and http4k. http4k owns the public routes; Restate owns durable workflow execution.
- Keep `POST /transaction/fee` and `GET /transaction/{transactionId}/fee` thin. Routes validate, map HTTP outcomes, and call the `FeeSubmission` seam only.
- Keep calculation pure and versioned. `FeeWorkflow` orchestrates; `FeeChargeObject` protects the provider side effect; `FeeLedgerObject` keeps the long-lived immutable record.
- Key the workflow and both virtual objects by `transaction_id`.
- The public fee rule is 0.15% (`rate: 0.0015`): the supplied amount `1000` returns fee `1.5` and description `Standard fee rate of 0.15%`.

## Financial and durability rules

- Parse public amounts as `BigDecimal`; store money as integer minor units; emit plain JSON decimals. Keep `Double` and `Float` out of money and rate calculations.
- Normalize the request before fingerprinting it. One transaction ID maps to one request fingerprint; a different payload for an existing ID is `409 TRANSACTION_CONFLICT`.
- A zero fee records `NO_CHARGE` and never calls the provider.
- Every non-zero charge uses the stable provider idempotency key `fee:{transactionId}:{policyId}`.
- Place provider I/O inside Restate `runBlock`. Keep Restate calls outside that block.
- Retry unknown provider outcomes (timeouts, network faults, 5xx) with capped backoff and the same idempotency key. Explicit declines are terminal outcomes.
- Use Restate's deterministic clock inside handlers; persist the policy version and calculation result so replay never changes historical decisions.

## Tests and verification

- Keep pure policy tests separate from Restate integration tests.
- Test http4k by invoking its `HttpHandler` directly with `Request` objects; use a fake `FeeSubmission` for route tests.
- Use Restate `sdk-testing` with Docker for workflow, retry, duplicate, and restart behavior.
- Protect the supplied response shape with a raw JSON assertion: `amount: 1000`, `fee: 1.5`, and `rate: 0.0015` must remain numbers with no trailing-zero or scientific-notation surprises.
- After code changes, run the narrowest relevant Gradle test first, then the full test suite before handoff. State any check you could not run.

## Project conventions

- Prefer the smallest change that preserves the documented state and idempotency invariants.
- Keep external providers behind adapters and inject dependencies rather than constructing them in handlers.
- Name durable steps and preserve structured fields such as `transaction_id`, workflow status, and provider outcome in logs. Never log credentials or raw payment data.
- Add a new transaction type only with a defined policy, wire value, response behavior, and tests.

## Agent skills

### Issue tracker

Local markdown issues under `.scratch/<feature>/`. See `docs/agents/issue-tracker.md`.

### Domain docs

Single-context: one `GLOSSARY.md` and `docs/adr/` at the repo root. See `docs/agents/domain.md`.
