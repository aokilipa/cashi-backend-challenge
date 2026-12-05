# Fees workflow: Kotlin, http4k and Restate

`POST /transaction/fee` takes a settled transaction, calculates a 0.15% fee, charges it once, and records the result durably. Restate runs the workflow, persists its progress and retries failures. http4k serves the public HTTP route.

## Assumptions

- `amount` and `fee` are major-unit decimals. `amount: 1000` means USD 1000.00, so the fee is USD 1.50 and is returned as `1.5`.
- Fee rate: 0.15% (`rate: 0.0015`), rounded half-up to the cent. Amounts up to USD 3.33 give a zero fee, which is recorded as `NO_CHARGE` without calling the provider.
- `transaction_id` is the idempotency key. An identical repeat returns the stored result. A different payload for the same ID returns `409 TRANSACTION_CONFLICT`. IDs are 1–128 characters from `A–Z a–z 0–9 _ . : -`, starting with a letter or digit, because they become Restate keys and URL path segments. `.` and `..` are rejected because URL clients can normalize them away. Anything else returns `400 INVALID_REQUEST`.
- Request limits: bodies over 8 KB (bytes, read with a bound so memory stays capped) and `created_at` values over 64 characters are refused; amounts with extreme exponents are rejected before any arithmetic.
- Persistence: Restate keeps the journal, state and ledger in the `restate-data` volume. `docker compose down` keeps them; `docker compose down -v` deletes them. The Restate container has a fixed hostname because Restate names its data directory after it.
- `created_at` accepts the challenge format (`2023-08-30 15:42:17.610059`) and ISO-8601. Input without a time zone is read as UTC.
- The fee provider is an in-memory fake. No real payment data is handled.

## Architecture

```mermaid
flowchart LR
    client[Client] -->|POST /transaction/fee| api[http4k routes :8081]
    api -->|submit or attach| ingress[Restate ingress :8080]
    ingress --> wf[FeeWorkflow keyed by transaction_id]
    wf --> calc[FeeCalculatorService]
    wf --> charge[FeeChargeObject keyed by transaction_id]
    charge --> provider[FeeProvider - fake]
    wf --> ledger[FeeLedgerObject keyed by transaction_id]
```

| Component | Type | Responsibility |
|---|---|---|
| `TransactionFeeRoutes` | http4k `HttpHandler` | Parses the request, maps outcomes to HTTP and Problem Details. Calls only `FeeSubmission`. |
| `RestateFeeSubmission` | Restate ingress client | Decides duplicates from stored state; starts or attaches to the workflow. |
| `FeeWorkflow` | Restate workflow | Orchestrates the states and persists a snapshot after each step. |
| `FeeCalculatorService` | Restate service | Pure, versioned fee calculation through `FeePolicyRegistry`. |
| `FeeChargeObject` | Restate virtual object | Binds the ID to one request fingerprint and stores the one provider outcome. |
| `FeeLedgerObject` | Restate virtual object | Stores the immutable record. Write-once. |

Money is stored as integer minor units and only converted to decimals at the HTTP boundary. JSON decimals are written without trailing zeros or scientific notation (`1.5`, never `1.50` or `1E+3`).

### Why these components

- **Workflow:** one run per transaction ID. Restate journals each step, so a restart resumes where it stopped.
- **Charge object:** the provider call happens once per idempotency key (`fee:{transactionId}:{policyId}`). Restate replay alone can't prove the provider didn't commit just before a lost response, so the key does that work.
- **Ledger object:** the final record outlives workflow state, which Restate keeps for 7 days in this configuration.

### Sequence

1. The route validates and normalizes the request, then computes a SHA-256 fingerprint over the normalized values.
2. `RestateFeeSubmission` checks the ledger, then the workflow snapshot, for the same transaction ID. A different fingerprint returns `409`. A matching one attaches without starting a second run.
3. Otherwise it submits `FeeWorkflow.run`, polls the snapshot up to the wait budget (10 s by default), and returns `200` when complete or `202` with a status URL.

### Retries and failures

| Provider outcome | Behaviour |
|---|---|
| Success | Stores the receipt, then records the fee. |
| Decline | Terminal. The workflow ends `FAILED` with `FEE_CHARGE_DECLINED`. No retry. |
| Timeout, network error or 5xx | Retried by Restate with capped backoff (200 ms, doubling, 30 s maximum) and the same idempotency key. No attempt limit, because giving up could leave a charge taken but unrecorded. |
| Ledger conflict | Terminal. The workflow ends `FAILED` with `TRANSACTION_CONFLICT`. |

## Prerequisites

- JDK 25. The Restate SDK 2.11 requires it. Gradle downloads a JDK 25 toolchain automatically if you don't have one.
- Docker, for the compose stack and the Restate integration tests.

## Run locally

```bash
docker compose up --build
```

Compose starts Restate (ingress 8080, admin 9070), the application (public API 8081, Restate endpoint 9080), and a one-off step that registers `http://app:9080` with Restate.

To run the application without Docker, start a Restate server on the host and then:

```bash
./gradlew run
```

The application reads `FEE_API_PORT` (8081), `FEE_SDK_PORT` (9080), `RESTATE_INGRESS_URL` (`http://localhost:8080`) and `FEE_WAIT_BUDGET_SECONDS` (10).

## Try it

```bash
curl -s -X POST http://localhost:8081/transaction/fee \
  -H 'Content-Type: application/json' \
  -d '{"transaction_id":"txn_001","amount":1000,"asset":"USD","asset_type":"FIAT","type":"Mobile Top Up","state":"SETTLED - PENDING FEE","created_at":"2023-08-30 15:42:17.610059"}'
```

Expected:

```json
{"transaction_id":"txn_001","amount":1000,"asset":"USD","type":"Mobile Top Up","fee":1.5,"rate":0.0015,"description":"Standard fee rate of 0.15%"}
```

Repeat the request to see the same result with no second charge. Then:

```bash
curl -s http://localhost:8081/transaction/txn_001/fee
```

## Tests

```bash
./gradlew test
```

- **Unit tests** (no Docker): money conversion and rounding, fee policy, normalization, ID rules and limits, fingerprints, the fake provider's idempotency and concurrent use, the HTTP routes (called directly as `HttpHandler`, with the exact JSON checked as raw text), and the Restate ingress adapter against a fake ingress.
- **Restate integration tests** (`FeeWorkflow*IntegrationTest`): these start a real Restate 1.8.1 server through `sdk-testing` and drive the production ingress adapter. They need a running Docker daemon.

On Colima, point the Docker client and Testcontainers at its socket before running them:

```bash
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
./gradlew test
```

## Error codes

| Condition | HTTP | Code |
|---|---:|---|
| Malformed request, invalid transaction ID, or body over 8 KB | 400 | `INVALID_REQUEST` |
| `Idempotency-Key` differs from `transaction_id` | 400 | `IDEMPOTENCY_KEY_MISMATCH` |
| Unknown transaction on GET | 404 | `FEE_NOT_FOUND` |
| Same ID, different payload | 409 | `TRANSACTION_CONFLICT` |
| Unsupported type or asset, bad amount or timestamp | 422 | `UNSUPPORTED_FEE_POLICY` / `VALIDATION_FAILED` |
| Provider declined | 422 | `FEE_CHARGE_DECLINED` |
| Still running after the wait budget | 202 | — |
| Restate unreachable | 503 | `WORKFLOW_UNAVAILABLE` |

## Known gaps and limits

- **Verified:** 71 tests pass on a clean copy of the tree. Restate integration tests run against a real Restate 1.8.1 server. They cover a valid charge, duplicates, zero fee, conflicting reuse of an ID, a stored charge reused for a different calculation, concurrent conflicting submissions, provider decline, a long outage, a lost response after provider commit, recording retry after a successful charge, and transient retry.
- **Restart and provider state:** the fake provider keeps its outcomes in the app process. If the process dies after the provider commits but before Restate records the outcome, a retry after restart would charge again. A real provider keeps its own idempotency store, so this only affects the fake.
- **Verified manually:** `docker compose up --build`, the sample request, a duplicate with one charge, `docker compose restart app`, and GET of the stored result.
- **Persistence:** checked with a full `docker compose down` and `up`. The record was still there and was served as RECORDED.
- **Not yet covered:** a ledger write conflict through Restate, and an automated full app restart (the restart check above is manual).
- **Readiness:** the Compose health check confirms the public port accepts connections. It doesn't check that Restate or the provider is reachable.
- **Logs:** they don't yet include the Restate invocation ID or step duration.
- **Logs:** structured lines for the charge and the final status. Restate can re-run the final log line during replay after a restart, so replay-aware filtering is not implemented. Metrics are not implemented; the spec defers them until the core is complete.
- **Production path:** replace the fake provider with a real provider using the same idempotency key. Replace the Restate-backed ledger with a transactional database behind `FeeLedgerObject` if reporting or regulatory retention is needed.

## AI usage

Claude (Claude Code) wrote the implementation under test-first development, starting with the policy and money tests and then the routes, the provider and the adapter. The unit tests pass. The Restate integration tests pass against a real Restate 1.8.1 server. The compose stack was run by hand, including a restart of the app container. The 7-day workflow retention is set in code and is not yet exercised by a test.
