# Kotlin + Restate Fees Workflow — Technical Implementation Specification

Status: Proposed  
Date: 2026-12-04
Revision: 5 — rev 4 refreshed against the implementation on `feature/fee-workflow`: JDK 25, kotlin.test instead of Kotest, actual file layout and env configuration, verified Restate 1.8.1 integration. Requirements are unchanged; see §19 for implementation status.

## 1. Executive decision

Build one Kotlin/http4k application containing:

1. A thin public REST adapter that exposes the challenge route `POST /transaction/fee`.
2. A Restate `@Workflow` keyed by `transaction_id` that coordinates fee calculation, fee charging, and fee recording.
3. A stateless fee-calculation service.
4. A transaction-keyed virtual object that performs an idempotent fee charge through a provider adapter.
5. A transaction-keyed virtual object that stores the final immutable fee record beyond workflow retention.

Use Restate as the workflow engine and durable state store. Do not add PostgreSQL for the core challenge: it would duplicate Restate without demonstrating more of the requested technology. Keep a ledger port so a production database can replace the Restate-backed ledger later.

The first version supports `Mobile Top Up` for `FIAT` assets. Additional transaction types are isolated behind fee-policy implementations and are optional.

## 2. Review of the supplied challenge

### What is clear

- Kotlin must be used for service implementation.
- Restate must create and execute the workflow.
- The workflow must calculate, charge, and record a fee.
- Calculations and charge outcomes must be persisted.
- The public route is `POST /transaction/fee`.
- Unit tests and a comprehensive README are required; BDD-style tests receive bonus credit.

### Gaps that must be resolved by the implementation

| Gap | Decision in this specification |
|---|---|
| The success response does not expose charge/workflow status. | Return the supplied success payload exactly from POST; expose operational status and the persisted charge receipt through the GET status route. |
| The response defines a decimal fee and rate. | Implement the supplied standard rate exactly: `0.0015`, or 0.15%; `1000 × 0.0015 = 1.5`. |
| Wire-level money units are not named explicitly. | Treat `amount` and `fee` as major-unit decimal values on the public API. Convert immediately to integer minor units internally. For USD, `1000` means USD 1000.00 and `1.5` means USD 1.50. |
| Charging behavior/provider is unspecified. | Supply an in-memory fake provider with provider-style idempotency. Do not collect payment credentials. |
| Persistence duration is unspecified. | Keep workflow progress for configured workflow retention and write the final record to a virtual object whose state persists until cleared. |
| Duplicate submission behavior is unspecified. | `transaction_id` is the business idempotency key. An identical replay returns the existing status/result; a different payload for the same ID returns `409 Conflict`. |
| The sample timestamp is not ISO-8601 and has no zone. | Accept both the supplied legacy format and ISO-8601; read zoneless input as UTC; the GET representation emits canonical UTC ISO-8601 (the POST response has no timestamp). |
| A small amount can round to a zero fee. | Do not call the provider; record the result as `NO_CHARGE`. |
| Sync versus async behavior is unspecified. | Prefer a synchronous success response for the supplied test, with a bounded API wait and `202 Accepted` fallback for a still-running durable workflow. |

The supplied 0.15% rate is the authoritative challenge fixture. Keep it behind a versioned policy so later business rates do not change historical records.

## 3. Scope

### Required

- Validate the request.
- Calculate a fee deterministically.
- Charge a non-zero calculated fee exactly once at the business level.
- Record the fee and charge result durably.
- Return or retrieve workflow status/result.
- Handle retries, process restarts, duplicate requests, permanent declines, payload conflicts, and zero fees.
- Provide unit, Restate integration, and HTTP contract tests.
- Run locally with one documented command or a very small sequence of commands.

### Non-goals

- Real card or bank integration.
- PCI data collection.
- Authentication/authorization beyond documenting the production boundary.
- Multi-currency conversion.
- Fee refunds or charge compensation in the core version.
- A separate relational database in the core submission.

## 4. Proposed architecture

```text
Client
  |
  | POST /transaction/fee
  v
http4k REST adapter
  |
  | submit/attach, workflow key = transaction_id
  v
Restate ingress ---> FeeWorkflow.run
                       |
                       +--> FeeCalculatorService.calculate
                       |
                       +--> FeeChargeObject[transaction_id].charge
                       |       |
                       |       +--> runBlock("charge-fee")
                       |               |
                       |               +--> FeeProvider port
                       |
                       +--> FeeLedgerObject[transaction_id].record
                       |
                       +--> persisted workflow snapshot/result
```

All cross-component calls from the workflow are Restate calls. The http4k handler contains no workflow logic; it only validates the HTTP envelope, invokes/attaches to the workflow, and maps the outcome to HTTP.

### Component responsibilities

| Component | Restate type | Responsibility |
|---|---|---|
| `TransactionFeeRoutes` | http4k REST adapter | HTTP parsing, submission/attachment, status mapping, Problem Details. |
| `FeeWorkflow` | Workflow, keyed by `transactionId` | Orchestration, state transitions, durable result, failure classification. |
| `FeeCalculatorService` | Basic service | Select a versioned fee policy and return a deterministic calculation. |
| `FeeChargeObject` | Virtual object, keyed by `transactionId` | Bind the ID to one request fingerprint, enforce charge idempotency, and call the provider in a durable step. |
| `FeeLedgerObject` | Virtual object, keyed by `transactionId` | Write-once final fee record and long-lived query model. |
| `FeeProvider` | Kotlin port | Isolate external charging; fake implementation for the challenge. |

Each component has one reason to exist: the calculator is a separate Kotlin service, as the challenge wording asks, and its result is journaled so a policy change cannot alter an in-flight replay; the charge object outlives workflow retention and guards against double charging; the ledger object is the long-lived record.

The workflow ID is the transaction ID. Restate workflows accept one `run` per ID, which makes this a natural orchestration and deduplication boundary. Final records also go to a virtual object because workflow state is retained only for the configured workflow-retention period, while virtual-object state persists until cleared.

## 5. Domain and wire model

Use `kotlinx.serialization` DTOs at Restate boundaries. Keep REST DTOs separate from domain types so the legacy strings do not leak through the core.

```kotlin
// HTTP wire DTO. Never convert this value through Double.
data class FeeRequestDto(
    @JsonProperty("transaction_id") val transactionId: String,
    val amount: BigDecimal,
    val asset: String,
    @JsonProperty("asset_type") val assetType: AssetType,
    val type: String,
    val state: String,
    @JsonProperty("created_at") val createdAt: String,
)

enum class AssetType { FIAT, CRYPTO }
enum class TransactionType { MOBILE_TOP_UP } // add a value only together with its fee policy
enum class TransactionState { SETTLED_PENDING_FEE }
enum class ChargeStatus { CHARGED, DECLINED }
enum class WorkflowStatus { RECEIVED, CALCULATED, CHARGING, CHARGED, RECORDED, NO_CHARGE, FAILED }

// Normalized Restate/domain value.
@Serializable
data class Transaction(
    val transactionId: String,
    val amountMinor: Long,
    val asset: String,
    val assetType: AssetType,
    val type: TransactionType,
    val state: TransactionState,
    val createdAt: String,
)

@Serializable
data class FeeCalculation(
    val feeMinor: Long,
    val asset: String,
    val policyId: String,
    val policyVersion: Int,
    val rate: String, // exact decimal, e.g. "0.0015"
    val description: String,
)

@Serializable
data class ChargeReceipt(
    val chargeId: String?,          // null when declined
    val idempotencyKey: String,
    val status: ChargeStatus,
    val declineCode: String? = null,
    val processedAt: String,
)

@Serializable
data class FeeRecord(
    val transaction: Transaction,
    val requestFingerprint: String,
    val fee: FeeCalculation,
    val charge: ChargeReceipt?,     // null when status is NO_CHARGE
    val status: WorkflowStatus,
    val recordedAt: String,
)

// Returned by FeeWorkflow.run for success and domain failure alike.
@Serializable
data class FeeOutcome(
    val requestFingerprint: String,
    val status: WorkflowStatus,     // RECORDED, NO_CHARGE or FAILED
    val record: FeeRecord? = null,
    val failureCode: String? = null,
)
```

### Money rules

- Public JSON uses decimal major-unit values because the required response contains `fee: 1.5`.
- Parse request `amount` directly as `BigDecimal`; never parse it through a binary floating-point type.
- Normalize public amounts to signed 64-bit minor units at the API boundary. For USD, `1000` becomes `100000` cents and fee `1.5` is emitted from `150` cents.
- `amount` must be greater than zero.
- `asset` is an uppercase ISO-4217 code for `FIAT`; the core test fixture supports `USD`.
- Reject values with more fractional digits than the asset supports; do not silently truncate them.
- Never use `Double` or `Float` for money or rates.
- Fee math uses exact `BigDecimal("0.0015")`, rounds to the asset's minor unit with `HALF_UP`, and converts with `longValueExact()`.
- Check arithmetic overflow and return a terminal validation error.
- Serialize public decimals without trailing zeros and never in scientific notation: apply `stripTrailingZeros()` and enable Jackson's `JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN`. 150 cents renders as `1.5`, and 1000.00 renders as `1000`, not `1E+3`.

### Transaction-type normalization

The REST deserializer accepts the challenge string `"Mobile Top Up"` and normalizes it to `MOBILE_TOP_UP`. Responses use the human-readable value to remain compatible with the supplied example. Do the same for the state string `"SETTLED - PENDING FEE"`.

### Timestamps

`created_at` is accepted as `yyyy-MM-dd HH:mm:ss[.SSSSSS]` or ISO-8601. Input without a zone or offset is interpreted as UTC. It is stored and returned by GET as canonical UTC ISO-8601 (`2023-08-30T15:42:17.610059Z`).

### Request identity

Create a canonical request fingerprint from normalized immutable inputs:

```text
SHA-256(transactionId | amountMinor | asset | assetType | type | state | canonicalCreatedAt)
```

The fingerprint is stored in the workflow snapshot, the charge object, and the ledger record, and is returned in every `FeeOutcome`. A repeated `transaction_id` with a different fingerprint is a conflict, never a new charge.

## 6. Fee policy

### Core policy

`mobile-top-up-fiat-v1`:

- Applies when `type = MOBILE_TOP_UP` and `assetType = FIAT`.
- Fee is `amount × 0.0015` (15 basis points, or 0.15%).
- Round to the nearest minor unit using `HALF_UP`.
- Do not introduce an undocumented minimum or cap.
- A fee that rounds to zero is valid: no provider call, status `NO_CHARGE`. For USD, amounts up to 3.33 produce a zero fee; 3.34 produces 0.01.
- Persist `policyId`, `policyVersion`, `rate = "0.0015"`, and description `Standard fee rate of 0.15%` with the result.

For the supplied public `amount = 1000`, the normalized amount is `100000` USD cents and the calculated fee is `150` cents. The public response renders that exact value as JSON number `1.5`.

### Extensibility

```kotlin
interface FeePolicy {
    val id: String
    val version: Int
    fun supports(transaction: Transaction): Boolean
    fun calculate(transaction: Transaction): FeeCalculation
}
```

`FeePolicyRegistry` selects exactly one policy. No policy or multiple matching policies is a terminal configuration/domain error. New types are added as new policies, not branches inside the workflow. Each new type needs its enum value, wire string, documented rate, and tests.

## 7. Public API contract

### POST `/transaction/fee`

Creates or retrieves the fee workflow for a transaction.

Headers:

- `Content-Type: application/json`
- Optional `Idempotency-Key`. If supplied, it must equal `transaction_id`; otherwise return `400` to avoid two competing identities.

Request:

```json
{
  "transaction_id": "txn_001",
  "amount": 1000,
  "asset": "USD",
  "asset_type": "FIAT",
  "type": "Mobile Top Up",
  "state": "SETTLED - PENDING FEE",
  "created_at": "2023-08-30 15:42:17.610059"
}
```

Successful `200 OK` response:

```json
{
  "transaction_id": "txn_001",
  "amount": 1000,
  "asset": "USD",
  "type": "Mobile Top Up",
  "fee": 1.5,
  "rate": 0.0015,
  "description": "Standard fee rate of 0.15%"
}
```

The POST success representation intentionally matches the challenge payload exactly. `fee` and `rate` are JSON numbers serialized from exact decimal values, never `Double`. Charge identifiers, workflow state, policy version, and timestamps remain persisted and are available from the GET status/result representation rather than being added to this response.

If the API's configurable wait budget is exceeded, return `202 Accepted`:

```json
{
  "transaction_id": "txn_001",
  "state": "CHARGING",
  "status_url": "/transaction/txn_001/fee"
}
```

### GET `/transaction/{transactionId}/fee`

Returns the durable workflow snapshot while processing and the ledger result after completion.

- `200 OK`: known workflow/record.
- `404 Not Found`: transaction fee workflow is unknown.

Recorded:

```json
{
  "transaction_id": "txn_001",
  "status": "RECORDED",
  "amount": 1000,
  "asset": "USD",
  "asset_type": "FIAT",
  "type": "Mobile Top Up",
  "created_at": "2023-08-30T15:42:17.610059Z",
  "fee": 1.5,
  "rate": 0.0015,
  "description": "Standard fee rate of 0.15%",
  "policy": { "id": "mobile-top-up-fiat-v1", "version": 1 },
  "charge": { "charge_id": "chg_123", "status": "CHARGED", "processed_at": "2026-12-04T10:00:00Z" },
  "recorded_at": "2026-12-04T10:00:00Z",
  "failure_code": null,
  "updated_at": "2026-12-04T10:00:00Z"
}
```

The other states use the same shape:

- In progress (`RECEIVED`, `CALCULATED`, `CHARGING`, `CHARGED`): `recorded_at` is null; fee and charge fields are null until known.
- `NO_CHARGE`: `fee` is `0` and `charge` is null.
- `FAILED`: `failure_code` is set (for example `FEE_CHARGE_DECLINED`) and `recorded_at` is null. A GET of a failed fee is still `200`.

A failed or in-progress fee is served from the workflow snapshot. After workflow retention expires, GET falls back to the ledger, then to the charge object's stored decline.

### Error contract

Use `application/problem+json` with stable machine codes:

```json
{
  "type": "https://example.test/problems/unsupported-fee-policy",
  "title": "Unsupported fee policy",
  "status": 422,
  "detail": "No fee policy supports CRYPTO Mobile Top Up",
  "instance": "/transaction/fee",
  "code": "UNSUPPORTED_FEE_POLICY",
  "transaction_id": "txn_001"
}
```

| Condition | HTTP status | Code |
|---|---:|---|
| Invalid JSON or malformed field | 400 | `INVALID_REQUEST` |
| Header/body idempotency mismatch | 400 | `IDEMPOTENCY_KEY_MISMATCH` |
| Unknown transaction ID on GET | 404 | `FEE_NOT_FOUND` |
| Same ID, different normalized payload | 409 | `TRANSACTION_CONFLICT` |
| Unsupported type/asset/state or invalid amount | 422 | `UNSUPPORTED_FEE_POLICY` / `VALIDATION_FAILED` |
| Permanent provider decline | 422 | `FEE_CHARGE_DECLINED` |
| Workflow still running after wait budget | 202 | not an error |
| Restate unavailable before acceptance | 503 | `WORKFLOW_UNAVAILABLE` |

Do not translate transient failures inside an accepted workflow into a new charge attempt from the HTTP handler. The durable workflow owns retries.

### REST adapter submission algorithm

Restate itself will not invoke a workflow's `run` handler twice for the same workflow ID. Duplicates are detected from stored fingerprints, never from HTTP-adapter memory:

1. Normalize the request and compute its fingerprint.
2. Read `FeeLedgerObject[transactionId]`; if a final record exists, compare its fingerprint and return the record or `409`. Otherwise read the fingerprint stored in `FeeChargeObject[transactionId]`, if any, and return `409` on a mismatch. Both reads use shared handlers.
3. Submit `FeeWorkflow.run` with `transactionId` as workflow ID. If Restate reports “Previously accepted”, attach to that execution instead. Never start a replacement workflow.
4. Wait up to the configured API budget for the `FeeOutcome` and compare its `requestFingerprint` with this request's. A mismatch is `409`.
5. If the budget expires, read `getStatus`. Return `409` if its fingerprint differs, otherwise `202` with the status URL. If no snapshot exists yet, return `202`; the later GET shows the fingerprint's own data and the conflicting request is never executed.

A losing concurrent caller therefore cannot receive another payload's result as success. After workflow retention expires, the charge object (step 3 of its algorithm) and the write-once ledger still reject a reused ID with different data.

## 8. Workflow specification

### State machine

```text
RECEIVED
   |
   v
CALCULATED ----fee is zero--------------------> NO_CHARGE (recorded)
   |
   v
CHARGING ----permanent decline or conflict----> FAILED
   |   (transient failures retry here)
   v
CHARGED
   |
   v
RECORDED
```

Persist a `FeeWorkflowSnapshot` after each transition. It contains the request fingerprint, normalized transaction, calculation, charge receipt, status, terminal failure if any, and deterministic `updatedAt`.

### `FeeWorkflow.run(request)` algorithm

1. Normalize and validate input. Validation errors are terminal and are not retried.
2. Compute and persist the fingerprint and `RECEIVED` snapshot.
3. Call `FeeCalculatorService.calculate` through Restate.
4. Persist `CALCULATED` and the calculation.
5. If the fee is zero, call `FeeLedgerObject[transactionId].record` with no receipt, persist `NO_CHARGE`, and return.
6. Persist `CHARGING`.
7. Call `FeeChargeObject[transactionId].charge` with the fingerprint, transaction, and calculation.
8. If declined, persist `FAILED` with a safe decline code and return a `FeeOutcome` with that failure.
9. Persist `CHARGED` and the receipt.
10. Call `FeeLedgerObject[transactionId].record` through Restate.
11. Persist `RECORDED` with the immutable record and return it.

A terminal conflict from the charge or ledger object is caught, persisted as `FAILED` with `TRANSACTION_CONFLICT`, and returned in the `FeeOutcome`.

Expose a shared, read-only `getStatus` handler for progress/result queries.

### Determinism rules

- Use Restate's deterministic clock (`Clock.Restate.now()`) for workflow timestamps.
- Do not call `Instant.now()`, `UUID.randomUUID()`, a database, or HTTP directly in replayed workflow code.
- Keep calculation pure and deterministic.
- Put non-deterministic provider I/O inside a named `runBlock("charge-fee", retryPolicy)`.
- Do not invoke Restate APIs from inside `runBlock`.

### Charging and exactly-once semantics

`FeeChargeObject` is keyed by `transactionId` and stores the request fingerprint, normalized transaction, calculation, and provider outcome. A shared read handler exposes them.

1. If a fingerprint is stored and differs from the request's, return a terminal conflict.
2. Store the fingerprint, transaction, and calculation before calling the provider.
3. If an outcome (charged or declined) is already stored and the requested fee matches, return it. If the fee differs, return a terminal conflict.
4. Derive provider idempotency key `fee:{transactionId}:{policyId}`.
5. Call the provider inside `runBlock` with that key.
6. Persist and return the receipt, including declines.

Restate journal replay prevents re-executing a successfully journaled step, but an external provider may commit immediately before the service loses the response. Therefore provider-side idempotency is mandatory. The fake provider must emulate it by storing and returning the first outcome for an idempotency key. The fake keeps that store in memory, so it covers retries and replays only while the app process lives. Idempotency across processes is the production provider's responsibility.

Classify outcomes:

- Network error, timeout, and provider 5xx: the outcome is unknown. Retry with capped exponential backoff and **no attempt or duration limit**. Giving up could leave a fee taken but never recorded.
- Explicit decline and provider 4xx business rejection: terminal domain outcome; do not retry.

Retry policy for `charge-fee`: 200 ms initial delay, factor 2, 30 s maximum delay, no `maxAttempts`, no `maxDuration`. While it retries, POST returns `202` and GET shows `CHARGING`. Alert on charges that stay in `CHARGING` beyond a configured age. Also check the Restate server's invocation retry settings so they do not kill the invocation; verify this with the long-outage test.

### Recording semantics

`FeeLedgerObject.record` is write-once:

- No existing record: store and return it.
- Identical existing record: return it.
- Different existing record for the same transaction: terminal conflict.

“Identical” compares the request fingerprint, calculation, and receipt, not `recordedAt`.

There is no distributed transaction between workflow state, charge provider, and ledger. Safety comes from durable orchestration plus idempotent charge and idempotent record operations. A crash after the charge outcome is journaled resumes at recording without calling the provider again. A crash before that retries the charge with the same key and relies on the provider's idempotency store.

## 9. Persistence and retention

- Workflow state: progress and result, scoped to `transaction_id`; configure workflow retention to at least 7 days for the challenge.
- Charge virtual-object state: request fingerprint, transaction, calculation, and charge or decline receipt, retained until explicitly cleared.
- Ledger virtual-object state: final immutable fee record, retained until explicitly cleared.
- Restate journal: execution/replay data; do not use it as the public query model.

No mutable fee policy lookup may alter a completed record. The selected policy version is frozen into the calculation.

For a production system that requires reporting, reconciliation, or regulatory retention, implement `FeeLedgerPort` with a transactional database and write it in a durable step using a unique constraint on `transaction_id`. That is an extension, not required for this challenge.

## 10. Project layout

Actual layout on `feature/fee-workflow`:

```text
.
├── build.gradle.kts, settings.gradle.kts
├── compose.yaml, Dockerfile, .dockerignore, README.md
├── docs/                              (spec, solution design, challenge brief)
├── src/main/kotlin/com/example/fees
│   ├── Application.kt                 Restate endpoint (9080) and http4k Jetty (8081) wiring
│   ├── api
│   │   ├── FeeSubmission.kt           port used by the routes; SubmitResult, FeeView
│   │   ├── TransactionFeeRoutes.kt    POST and GET /transaction/fee, Problem Details
│   │   ├── FeeJson.kt                 plain-decimal JSON and canonical UTC timestamps
│   │   └── WorkflowUnavailableException.kt
│   ├── domain
│   │   ├── Money.kt, Transaction.kt, WorkflowStatus.kt, FeeCalculation.kt
│   │   ├── FeePolicy.kt, FeePolicyRegistry.kt, MobileTopUpFiatPolicy.kt
│   │   ├── TransactionNormalizer.kt, RawTransaction.kt, RequestFingerprint.kt
│   │   └── Serializers.kt, FeeValidationException.kt
│   ├── workflow
│   │   ├── FeeWorkflow.kt             orchestration and getStatus
│   │   ├── FeeCalculatorService.kt
│   │   ├── FeeChargeObject.kt         charge handler (runBlock "charge-fee") and shared get
│   │   ├── FeeLedgerObject.kt         write-once record and shared get
│   │   ├── WorkflowModels.kt, RestateTime.kt
│   ├── infra
│   │   ├── RestateFeeSubmission.kt    ingress adapter: duplicate checks, submit, poll
│   │   └── AppConfig.kt
│   └── adapters/charge
│       ├── FeeProvider.kt             port and result types
│       └── FakeFeeProvider.kt         idempotent fake with failure injection
└── src/test/kotlin/com/example/fees
    ├── domain/   Money, normalizer, policy and registry tests
    ├── api/      TransactionFeeRoutesTest (direct HttpHandler calls, raw JSON)
    ├── infra/    RestateFeeSubmissionTest (fake ingress)
    ├── adapters/charge/FakeFeeProviderTest.kt
    └── workflow/ FeeWorkflowIntegrationTest, FeeWorkflowRetryIntegrationTest, IngressFixtures
```

One Gradle module is appropriate for the challenge. Package boundaries provide separation without creating deployment/build overhead.

## 11. Platform and configuration

| Item | Choice |
|---|---|
| JDK | 25 toolchain (`jvmToolchain(25)`; Gradle downloads it when absent). The Restate SDK 2.11 requires JDK 25. The application runs with `--enable-native-access=ALL-UNNAMED`. |
| Kotlin | 2.4.21 (already configured). |
| Restate SDK | `2.11.0` for every `dev.restate` artifact, from one version property. |
| HTTP API | http4k `6.61.0.0`: `http4k-core`, `http4k-server-jetty`, and `http4k-format-jackson`, from one pinned http4k BOM. Verify the current compatible release before implementation. |
| Restate server | `docker.restate.dev/restatedev/restate:1.8.1`, started by `sdk-testing`. Verified with SDK 2.11.0 by `FeeWorkflowIntegrationTest` and `FeeWorkflowRetryIntegrationTest`. |
| Serialization | `kotlinx.serialization` for Restate payloads; Jackson for the REST adapter. |
| Tests | `kotlin.test` on the JUnit 5 platform, `kotlinx-coroutines-test` (`runTest`), and `dev.restate:sdk-testing:2.11.0` (needs a Docker daemon). Kotest is not used. |

Build setup: the current `build.gradle.kts` is the IDE template. Add `kotlin("plugin.serialization")`, `kotlin("plugin.allopen")`, the Restate Kotlin HTTP SDK, and the http4k dependencies above; set `group = "com.example"`, and replace `Main.kt` with `Application.kt`.

Use the SDK's reflection-based Kotlin API (no KSP). Annotate each Restate component with `@Service`, `@VirtualObject`, or `@Workflow`; configure the all-open plugin for those annotations because Restate proxy clients need non-final types. Start the Restate endpoint independently with `RestateHttpServer.listen(endpoint { bind(...) })` and start the public http4k handler independently with `asServer(Jetty(8081)).start()`.

Ports:

| Port | Used by |
|---:|---|
| 8081 | Public REST API (http4k) |
| 8080 | Restate ingress |
| 9070 | Restate admin API and UI |
| 9080 | Restate service endpoint served by the application |

Configuration (environment variables, read by `infra/AppConfig.kt`; defaults in brackets):

| Variable | Meaning |
|---|---|
| `FEE_API_PORT` | Public REST port [8081] |
| `FEE_SDK_PORT` | Restate service endpoint port [9080] |
| `RESTATE_INGRESS_URL` | Restate ingress base URL [http://localhost:8080; `http://restate:8080` in Compose] |
| `FEE_WAIT_BUDGET_SECONDS` | Synchronous wait before `202 Accepted` [10] |

Workflow retention (7 days) is set in `Application.kt`. Charge retry delays (200 ms initial, factor 2, 30 s maximum, no attempt limit) are set in `FeeChargeObject`.

`compose.yaml` should run the application and the pinned Restate server, expose the ports above, health-check both containers, and register the service deployment. The README must explain the host/Docker address difference (`host.docker.internal` where applicable). Current status: health checks are defined, and registration waits for both containers to be healthy (§19).

## 12. Testing strategy

### Pure unit tests

Use `kotlin.test` with descriptive backtick names that read as Given/When/Then. No Restate server or HTTP server is needed.

- 0.15% calculation for public amount `1000` returns public fee `1.5` and internal fee `150` USD cents.
- Half-up rounding at both sides of the boundary.
- USD 3.33 produces a zero fee and USD 3.34 produces 0.01; no undocumented minimum is applied.
- Zero and negative amount rejection.
- Excess fractional precision for the asset is rejected.
- Unsupported asset/type rejection.
- Arithmetic overflow rejection.
- Policy version is present in the result.
- Canonical fingerprint is stable across accepted timestamp/string representations.
- A zoneless timestamp is read as UTC.

### Restate integration tests

Use JUnit 5 with `sdk-testing`: `@RestateTest`, `@BindService`, and the ingress URL injected as `@RestateURL`. The tests drive the production `RestateFeeSubmission` adapter against that ingress, so they exercise the same HTTP path as the running app. The typed Restate client is not used: its serializer cannot read Kotlin type tags. Name tests after the scenarios below.

Required scenarios:

```gherkin
Feature: Charge and record a transaction fee

  Scenario: A valid mobile top-up is charged and recorded
    Given a settled USD mobile top-up for 1000 major units
    When the fee workflow is submitted as txn_001
    Then the calculated fee is 1.5 USD
    And the response rate is 0.0015
    And the response description is "Standard fee rate of 0.15%"
    And the provider is called once
    And the workflow status is RECORDED
    And the ledger contains the charge receipt

  Scenario: A transient provider failure is retried safely
    Given the provider fails twice and then succeeds
    When the fee workflow is submitted
    Then the workflow completes as RECORDED
    And one logical charge exists for the provider idempotency key

  Scenario: A duplicate request does not duplicate the charge
    Given txn_001 has completed
    When the same request is submitted again
    Then the original result is returned
    And the provider still contains one logical charge

  Scenario: Reusing an ID with different data is rejected
    Given txn_001 has completed for amount 1000
    When txn_001 is submitted for amount 2000
    Then the outcome is TRANSACTION_CONFLICT
    And no second charge is created

  Scenario: A provider decline is terminal
    Given the provider declines the fee
    When the workflow is submitted
    Then the workflow status is FAILED
    And Restate does not retry the decline forever
    And no successful ledger record is written

  Scenario: Recording resumes after charging
    Given the fee charge succeeded
    And recording fails transiently
    When Restate retries the recording
    Then the fee is recorded
    And the charge is not repeated

  Scenario: A long provider outage does not abandon the charge
    Given the provider fails more than five times and then succeeds
    When the fee workflow is submitted
    Then the workflow completes as RECORDED
    And one logical charge exists

  Scenario: A zero fee is recorded without charging
    Given a settled USD mobile top-up for 3.33
    When the fee workflow is submitted
    Then the workflow status is NO_CHARGE
    And the provider is never called

  Scenario: Concurrent conflicting submissions
    Given two requests for txn_002 with different amounts
    When both are submitted at the same time
    Then one succeeds and the other is not reported as successful with the first's result
    And at most one logical charge exists

  Scenario: A used ID is still protected after a decline
    Given txn_003 was declined
    When the charge object receives txn_003 with a different fingerprint
    Then the outcome is TRANSACTION_CONFLICT
```

To make recording fail, inject a `LedgerFaults` hook into `FeeLedgerObject` that is a no-op in production and is called inside a `runBlock` before the state write.

A process-failure test (stop the service after provider commit, restart, verify one logical charge) needs a provider whose idempotency store outlives the app process, so it belongs to the production provider integration.

### HTTP contract tests

Construct the `HttpHandler` with fake/in-memory ports and invoke it directly with http4k `Request` objects. This tests the actual routes, lenses, validation, and Problem Details without starting Jetty or creating a framework application context. Use `http4k-testing-hamkrest` or `http4k-testing-kotest` matchers only if they make assertions clearer.

- Supplied sample request returns the documented success shape; assert the raw JSON contains `"amount":1000` and `"fee":1.5`.
- Legacy timestamp is accepted by POST, and GET returns it as canonical UTC ISO-8601.
- GET returns the documented shape for recorded, no-charge, failed, and in-progress fees.
- Invalid JSON returns Problem Details.
- Unsupported policy returns `422`.
- Conflicting duplicate returns `409`.
- Long-running workflow returns `202` and the GET route later returns `200`.

Test file: `TransactionFeeRoutesTest`.

Do not claim durable correctness from direct handler tests alone. At least one test must execute through a real Restate server.

## 13. Observability and operations

- Log structured fields: `transaction_id`, Restate invocation ID, workflow status, policy ID/version, provider result code, and duration.
- Never log credentials, full provider payloads, or sensitive customer data.
- Filter or label replay logs so they are not mistaken for duplicate business actions.
- Name durable steps (`charge-fee`, `record-fee`) for useful traces.
- Add OpenTelemetry or Micrometer only after the core works; Restate's JVM SDK provides interceptors for both.
- Health endpoints must distinguish application liveness from Restate/provider readiness.
- Alert on charges stuck in `CHARGING`.
- Expose metrics for workflow completions, terminal failures, retries, provider latency, and fee totals by asset/policy—never by high-cardinality transaction ID.

## 14. Security

- Validate request size, string lengths, enum values, timestamp, and amount before starting work.
- Do not accept raw card/account secrets for this challenge.
- In production, authenticate the public API and keep the Restate service endpoint/admin port private.
- Use TLS and secret management for a real provider.
- Return safe provider decline codes, not raw upstream messages.
- Add dependency scanning and avoid unpinned container tags.

## 15. README and submission requirements

The repository README must include:

1. Problem summary and explicit assumptions, especially minor units, fee rate, zero fees, and UTC timestamps.
2. Architecture diagram and component responsibilities.
3. Why a workflow, charge virtual object, and ledger virtual object were chosen.
4. Prerequisites: JDK, Docker, and Gradle wrapper.
5. One-command local startup if possible.
6. Restate deployment registration and verification steps.
7. Exact `curl` examples for POST and GET.
8. How to run unit and integration tests.
9. Retry, idempotency, persistence, and failure semantics.
10. Known tradeoffs and what would change in production.
11. AI usage disclosure: tools used, what they helped with, and how generated work was verified.

Before submission, verify from a clean clone:

```text
./gradlew clean test
docker compose up --build
curl the supplied test request
repeat it and prove no duplicate charge
docker compose restart app
GET the stored fee result
```

Do not commit secrets, IDE state, build output, or Restate runtime data.

## 16. Acceptance criteria

The solution is complete when all of the following are demonstrable:

- The supplied request is accepted at `POST /transaction/fee`.
- The POST response exactly contains the supplied transaction identity fields plus `fee: 1.5`, `rate: 0.0015`, and description `Standard fee rate of 0.15%`.
- The persisted record and GET representation contain the policy version, charge receipt, and final workflow status even though the compact POST response omits them.
- Fee calculation is deterministic and independently unit tested.
- The workflow is keyed by `transaction_id` and persists progress.
- Transient charge failures retry until the outcome is known; permanent declines terminate.
- A zero fee is recorded without a provider call.
- Replays and retries reuse the same provider idempotency key, so a provider with a durable idempotency store never creates a second logical charge.
- Every handler that writes rejects a key or fingerprint that does not match its transaction.
- A final immutable record is queryable after workflow completion and application restart.
- Identical duplicates return the existing result; conflicting duplicates return `409`.
- At least one end-to-end test uses a real Restate server.
- Setup and execution work from a clean clone using documented commands.

## 17. Suggested implementation order

1. Set up the Gradle build and prove the SDK 2.11.0 / server 1.8.1 pairing with one smoke test.
2. Implement domain types, parsing, policy, and pure unit tests.
3. Implement the fake provider with an idempotency-key map and failure injection.
4. Implement calculator, charge object, and ledger object.
5. Implement the workflow and Restate integration tests.
6. Add the REST adapter and HTTP contract tests.
7. Add Compose, registration, restart verification, and README.
8. Only then add optional transaction types, tracing, or a production ledger adapter.

## 18. References

- [Restate JVM SDK](https://github.com/restatedev/sdk-java)
- [Restate services and component types](https://docs.restate.dev/foundations/services)
- [Restate Kotlin/Java service definitions](https://docs.restate.dev/develop/java/services)
- [Durable steps and retry policies](https://docs.restate.dev/develop/java/durable-steps)
- [State scope and retention](https://docs.restate.dev/develop/java/state)
- [Service-to-service communication](https://docs.restate.dev/develop/java/service-communication)
- [HTTP invocation and idempotency](https://docs.restate.dev/services/invocation/http)
- [Java/Kotlin testing utilities](https://docs.restate.dev/develop/java/testing)
- [JVM SDK migration guidance and Kotlin proxy caveat](https://github.com/restatedev/sdk-java/blob/main/MIGRATION.md)
- [http4k core and functional HTTP handlers](https://www.http4k.org/ecosystem/http4k/reference/core/)
- [http4k direct handler testing](https://www.http4k.org/ecosystem/http4k/reference/testing/)
- [http4k JSON formats](https://www.http4k.org/ecosystem/http4k/reference/json/)

## 19. Implementation status (rev 5)

Checked against the code on `feature/fee-workflow`. A requirement that is not listed as implemented is a gap, not a silent omission.

| Requirement | Status |
|---|---|
| `POST /transaction/fee` success body matches the challenge, with raw-JSON assertion | Implemented, tested |
| Legacy and ISO-8601 timestamps; GET returns canonical UTC | Implemented, tested |
| Fee policy, rounding, zero fee as `NO_CHARGE` without provider call | Implemented, unit and Restate tested |
| Request fingerprint; same ID with different data returns `409` | Implemented; adapter and Restate tested |
| Charge idempotency key `fee:{transactionId}:{policyId}` | Implemented; fake provider enforces it |
| Transient provider failures retried with the same key | Implemented; `FeeWorkflowRetryIntegrationTest` (two failures, then success) |
| Permanent decline is terminal and never retried | Implemented; `FeeWorkflowDeclineIntegrationTest` |
| Charge object shared `get` and GET fallback after workflow retention | Implemented (`FeeChargeObject.get`; adapter `status()` and duplicate checks) |
| Charge object checked before workflow snapshot; charge conflict reported as `409` | Implemented; adapter tests |
| Ledger write-once with identity check | Implemented; ledger conflict path not yet covered by a Restate test |
| Transaction IDs: 1–128 URL-safe characters starting with a letter or digit; `.` and `..` are rejected; malformed IDs return `400 INVALID_REQUEST` (§14) | Implemented; unit and live-stack tested |
| Request and field limits: body over 8 KB (bytes, bounded read), `created_at` over 64 characters, extreme amount exponents (§14) | Implemented; unit tested, including an endless body that is refused after at most 8 KB + 1 byte |
| A stored charge answers only the same request and calculation; otherwise `Conflict` (§8 step 3) | Implemented; Restate tested through the ingress |
| `recorded_at` is the persisted ledger time, also after workflow retention (§7) | Implemented; unit tested and checked after app restart. The snapshot now takes the timestamp of the record the ledger returns |
| Durable state survives `docker compose down` (§9) | Implemented: named volume `restate-data` and fixed hostname `restate`. Checked with a full down and up |
| Readiness: health checks confirm the app and Restate are reachable (§13) | Partly: the app check only confirms that its public port accepts connections |
| Provider idempotency across an app restart (§8, §16) | Out of scope for the in-memory fake; a production provider's idempotency store covers it |
| Handlers reject a mismatched key or fingerprint (§16) | Implemented in the workflow, charge and ledger handlers; `FeeWorkflowIdentityIntegrationTest` |
| Fake provider is safe under concurrent workflows (§12) | Implemented with `@Synchronized`. The concurrency test passes, but has not been seen failing without the lock |
| Recording retried after charge succeeded (`LedgerFaults` hook) | Implemented; `FeeWorkflowRecordingRetryIntegrationTest` |
| Long outage (more than five failures) scenario | Implemented; `FeeWorkflowLongOutageIntegrationTest` (six failures, then success) |
| Concurrent conflicting submissions scenario | Implemented; `FeeWorkflowIntegrationTest` |
| Process restart / replay scenario | Partly automated: a lost response after provider commit is tested (`FeeWorkflowLostResponseIntegrationTest`). A full app restart was checked manually with `docker compose restart app`; not automated |
| Structured logs (§13) | Partly: HTTP access, rejected requests, submission results, ingress errors, workflow start and finish, charge outcomes, transient provider failures, and ledger writes and conflicts all log structured fields. Missing: Restate invocation ID, step duration, replay-aware filtering, and metrics |
| Compose health checks for both containers (§11) | Implemented; registration waits for both to be healthy |
| `docker compose up --build` and restart verification (§15) | Checked manually: sample POST, duplicate with one charge, `docker compose restart app`, then GET. Re-run on 2026-12-05 against the current code: sample POST, duplicate with one charge, conflict, zero fee, invalid ID, oversized body, `docker compose restart app`, then GET. Full suite passes on a clean copy of the tree (81 tests) |
