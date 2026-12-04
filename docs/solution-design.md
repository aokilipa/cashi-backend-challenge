# Solution Design: Kotlin, http4k & Restate Fees Workflow

Status: Proposed  
Date: 2026-12-04  
Revision: 2 — Mermaid architecture, sequence, and state diagrams  
Companion document: [implementation specification](kotlin-restate-fees-implementation-spec.md)

## 1. Design summary

The application accepts a transaction at `POST /transaction/fee`, calculates a 0.15% fee, charges a non-zero fee, and stores a durable record.

Restate is the durable execution runtime. http4k is only the public HTTP adapter. The HTTP adapter validates and translates requests; it never implements charging, retries, or persistence rules.

```mermaid
flowchart LR
    client[Client] -->|POST /transaction/fee| http[http4k HttpHandler]
    http -->|validate, normalize, submit or attach| ingress[Restate ingress]
    ingress --> workflow[FeeWorkflow<br/>transactionId]
    workflow --> calculator[FeeCalculatorService<br/>versioned fee calculation]
    workflow --> charge[FeeChargeObject<br/>transactionId]
    charge -->|durable charge step| provider[FeeProvider]
    workflow --> ledger[FeeLedgerObject<br/>transactionId]
    workflow --> snapshot[Workflow snapshot]
    ledger --> record[Immutable fee record]
```

## 2. Goals and non-goals

### Goals

- Meet the supplied REST contract exactly.
- Ensure one transaction ID cannot create two logical provider charges.
- Resume after an application or network failure without losing the calculation or charge outcome.
- Keep the public HTTP code easy to test without running a web server.
- Keep calculation policy independent from Restate and HTTP.

### Non-goals

- A real payment provider, raw payment credentials, authentication, refunds, or foreign-exchange conversion.
- A relational database for the challenge implementation.
- Generic transaction types before their rate and tests exist.

## 3. Key decisions

| Decision | Rationale |
|---|---|
| Workflow key = `transaction_id` | Restate permits one `run` per workflow key, making the business identifier the orchestration identifier. |
| http4k for public HTTP | A pure `HttpHandler` provides the exact challenge route and is directly testable with `Request`/`Response` values. |
| `BigDecimal` at the HTTP seam, integer minor units internally | The wire contract requires `fee: 1.5`; integer minor units prevent binary floating-point errors in durable domain state. |
| Fee policy is a pure module | Calculation is deterministic, cheap to unit-test, and versioned separately from workflow code. |
| Charge object keyed by transaction ID | It preserves request identity and provider outcome beyond workflow retention, including declines. |
| Ledger object keyed by transaction ID | It is a write-once, long-lived query model; the workflow journal is not exposed as a business query model. |
| Provider idempotency key | Restate prevents replaying a journaled step, but cannot alone prove that an external provider did not commit immediately before a lost response. |
| Transient charge failures retry indefinitely with capped backoff | An unknown provider outcome must be reconciled by the provider idempotency key, not declared failed after an arbitrary retry limit. |

## 4. Modules and seams

The design favours deep modules: callers learn small interfaces while each module hides its own validation, state, and retry mechanics.

| Module | Interface exposed to callers | Implementation responsibility | Seam / test adapter |
|---|---|---|---|
| `TransactionFeeRoutes` | `HttpHandler` | Routing, body lenses, Problem Details, HTTP status mapping. | Call directly with an http4k `Request`. |
| `FeeSubmission` | `submit(request): FeeOutcome` and `status(id): FeeStatus` | Submit/attach workflow and protect callers from Restate ingress details. | Fake submission module for HTTP tests; Restate ingress implementation in production. |
| `FeePolicyRegistry` | `calculate(transaction): FeeCalculation` | Select exactly one policy and calculate an immutable, versioned result. | Pure in-memory policies. |
| `FeeProvider` | `charge(command): ChargeReceipt` | Talk to the external provider and classify its response. | Deterministic in-memory fake for tests. |
| `FeeWorkflow` | Restate `run(request)` and shared `getStatus()` handlers | Orchestrate state transitions, durable calls, and failure outcomes. | Restate `sdk-testing` integration tests. |
| `FeeChargeObject` | `charge(command)` and shared `get()` handlers | Bind a transaction ID to one fingerprint and one provider outcome. | Restate state; fake provider behind its internal seam. |
| `FeeLedgerObject` | `record(record)` and shared `get()` handlers | Enforce write-once record semantics. | Restate state. |

`FeeSubmission` is the only seam the http4k route needs. It avoids making the HTTP layer aware of workflow handles, Restate error wording, or attachment behavior.

## 5. Domain model

```text
Transaction
  transactionId, amountMinor, asset, assetType, type, state, createdAt

FeeCalculation
  feeMinor, asset, policyId, policyVersion, rate, description

ChargeReceipt
  chargeId?, idempotencyKey, status, declineCode?, processedAt

FeeRecord
  transaction, requestFingerprint, fee, charge?, status, recordedAt
```

### Invariants

1. A normalized `transactionId` maps to one request fingerprint.
2. A reused ID with a different fingerprint is always `TRANSACTION_CONFLICT`.
3. A fee policy result contains the policy ID, version, exact rate, and human-readable description used at calculation time.
4. A fee of zero has `NO_CHARGE` status and no `ChargeReceipt`.
5. A non-zero charge uses `fee:{transactionId}:{policyId}` as its provider idempotency key.
6. A ledger record is immutable once stored.
7. All persisted money is in integer minor units; conversion to decimal JSON happens only at the HTTP seam.

## 6. Main sequence

```mermaid
sequenceDiagram
    participant HTTP as http4k route
    participant WF as FeeWorkflow
    participant Charge as FeeChargeObject
    participant Provider as FeeProvider
    participant Ledger as FeeLedgerObject

    HTTP->>WF: submit or attach(transactionId, request)
    WF->>WF: persist RECEIVED
    WF->>WF: calculate and persist CALCULATED
    alt feeMinor is zero
        WF->>Ledger: record(NO_CHARGE)
        Ledger-->>WF: immutable record
    else feeMinor is non-zero
        WF->>Charge: charge(fingerprint, calculation)
        Charge->>Charge: store fingerprint
        Charge->>Provider: durable charge(idempotencyKey)
        Provider-->>Charge: receipt or decline
        Charge-->>WF: provider outcome
        WF->>WF: persist CHARGED or FAILED
        opt charged
            WF->>Ledger: record(receipt)
            Ledger-->>WF: immutable record
        end
    end
    WF-->>HTTP: FeeOutcome
```

For a zero fee, the workflow skips `FeeChargeObject` and records `NO_CHARGE` immediately.

## 7. Workflow states

```mermaid
stateDiagram-v2
    [*] --> RECEIVED
    RECEIVED --> CALCULATED
    CALCULATED --> NO_CHARGE: feeMinor == 0
    CALCULATED --> CHARGING: feeMinor > 0
    CHARGING --> CHARGING: transient failure; retry
    CHARGING --> CHARGED: provider receipt
    CHARGING --> FAILED: decline or identity conflict
    CHARGED --> RECORDED
    NO_CHARGE --> [*]
    RECORDED --> [*]
    FAILED --> [*]
```

Transient provider/network failures do not transition to `FAILED`. Restate retries the named durable charge step with a capped delay until the provider returns an idempotent outcome. During this period, POST may return `202 Accepted` and GET reports `CHARGING`.

## 8. Duplicate and failure handling

### Duplicate submission

1. http4k normalizes the request and computes its fingerprint.
2. `FeeSubmission` checks the ledger and charge object for the stored fingerprint.
3. It submits the workflow keyed by `transactionId`, or attaches if Restate reports that it was already accepted.
4. It compares the completed/pending workflow fingerprint with the caller's fingerprint.
5. A mismatch becomes HTTP `409`; an identical request returns the existing outcome.

This prevents a concurrent losing caller from being told that its different request succeeded merely because another caller created the workflow first.

### Provider outcomes

| Outcome | Workflow behavior |
|---|---|
| Success | Persist the receipt, then record the result. |
| Explicit decline / business 4xx | Persist decline and return the terminal `FAILED` outcome. |
| Timeout, network error, or provider 5xx | Retry the durable charge step with the same provider idempotency key. |
| Process failure after provider commit | Repeat uses the same idempotency key; provider returns the original receipt; workflow records it. |
| Process failure after charge receipt | Restate replays from journal and continues at record; it does not logically re-charge. |

## 9. http4k design

`TransactionFeeRoutes` composes:

1. `POST /transaction/fee` route.
2. `GET /transaction/{transactionId}/fee` route.
3. Jackson body lenses for request/response data classes, configured for plain `BigDecimal` serialization.
4. One exception filter that maps validation and domain failures to `application/problem+json`.

The route calls only `FeeSubmission`. It does not call a provider, read/write Restate state, or calculate a fee.

```kotlin
class TransactionFeeRoutes(private val fees: FeeSubmission) {
    val app: HttpHandler = routes(
        "/transaction/fee" bind POST to { request -> /* parse; fees.submit(); map response */ },
        "/transaction/{transactionId}/fee" bind GET to { request -> /* fees.status(); map response */ },
    )
}
```

`Application.kt` starts two independent endpoints: the http4k Jetty server on `8081`, and the Restate SDK HTTP endpoint on `9080`. Restate ingress remains on `8080` and forwards durable invocations to the SDK endpoint.

## 10. Testing design

| Test layer | What it verifies | Infrastructure |
|---|---|---|
| Policy unit tests | Rate, rounding, currency precision, zero fee, overflow. | None. |
| http4k route tests | JSON shape, validation, Problem Details, `200`/`202`/`409` mapping. | Direct `HttpHandler` invocation with a fake `FeeSubmission`. |
| Restate integration tests | Workflow state, durable calls, retries, duplicate behavior, no duplicate logical charge. | `sdk-testing`, JUnit 5, Docker. |
| Compose smoke test | Port wiring, deployment registration, sample curl, restart persistence. | App + Restate containers. |

The public contract test must assert raw JSON values for the supplied success case:

```json
{"amount":1000,"fee":1.5,"rate":0.0015}
```

This catches unwanted trailing zeros or scientific notation.

## 11. Operational configuration

| Port | Role |
|---:|---|
| 8081 | Public http4k API |
| 8080 | Restate ingress |
| 9070 | Restate admin UI/API |
| 9080 | Restate SDK service endpoint |

Keep `RESTATE_INGRESS_URL`, public/service ports, retry-delay values, and fake-provider fault mode as configuration. The application must not expose Restate admin or service ports as public API ports in a production deployment.

## 12. Alternatives considered

### Direct Restate ingress only

This would be the smallest option, but its public path would be Restate's invocation path rather than the exact `POST /transaction/fee` route required by the challenge.

### Spring Boot

It would provide an established MVC adapter and Restate starter integration. It is unnecessary here: the public layer has two routes, and http4k supplies a smaller, directly testable HTTP handler without a framework context.

### One workflow only

Simpler in file count, but it makes long-lived querying and provider idempotency harder to demonstrate. The charge and ledger objects each preserve a distinct durable business fact beyond workflow retention.

### Database plus outbox

A valid production approach, but adds infrastructure and distracts from the challenge's explicit Restate requirement. The ledger-object design is sufficient for the exercise; a database adapter is a later replacement behind the ledger seam.

## 13. Demo narrative

Use this sequence in the defence:

1. Submit the supplied transaction and show `fee: 1.5` with `rate: 0.0015`.
2. Repeat it and show the same result with one provider charge.
3. Submit the same ID with another amount and show `409 TRANSACTION_CONFLICT`.
4. Configure the fake provider to fail transiently, show `202 CHARGING`, then eventual completion.
5. Restart the application after a successful charge and show the recorded result remains queryable.
6. Explain that the provider idempotency key, not hope, protects the external side effect.

## 14. References

- [Challenge brief](backend-kotlin-restate-coding-challenge.md)
- [Implementation specification](kotlin-restate-fees-implementation-spec.md)
- [Restate durable steps](https://docs.restate.dev/develop/java/durable-steps)
- [Restate state](https://docs.restate.dev/develop/java/state)
- [http4k core](https://www.http4k.org/ecosystem/http4k/reference/core/)
- [http4k testing](https://www.http4k.org/ecosystem/http4k/reference/testing/)
