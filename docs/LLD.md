# Antirot low-level design

Implementation baseline `713c896`. Check later changes to the linked source when working on a newer revision.

The Rust API stores account-level coaching state, per-device alarm jobs and versioned memory in PostgreSQL. This document follows the implementation from client requests to durable state changes and device delivery. [High-level design](HLD.md)

## API and identity

Axum registers the versioned routes in `routes.rs` and applies a configured CORS origin allowlist and HTTP tracing at startup. Legacy aliases have a configuration gate. The backend loads configuration, creates the PostgreSQL pool and completes migrations before it listens for requests or starts workers. [Router](../apps/backend/src/routes.rs) · [Startup](../apps/backend/src/main.rs)

| API | Request and response |
| --- | --- |
| `POST /v1/auth/google` | Accepts a Google ID token and device registration details. The backend verifies identity and audience, associates the Google subject with an account, and issues a device token and session cookie. An existing device may only be updated by the same owner in this flow. |
| `POST /v1/pairing/claim`, `POST /v1/devices/register` | Pairing claims a server-issued enrollment and registers a device token. Registration updates the installation's capability and push metadata under device authorization. Legacy bootstrap is separately gated. |
| `POST /v1/profile/onboarding`, `GET /v1/state`, `GET /v1/stats` | Onboarding validates an IANA time zone and commits it with the profile document. State returns the current backend state, source tool and metadata when present. Stats aggregates work-log and task documents by user-local periods. |
| `POST /v1/chat`, `GET /v1/chat/history` | Chat takes a nonempty message of at most 12,000 characters and a UUID `requestId`. It returns `reply` and the latest `runtimeState`. History returns up to 100 visible user and assistant messages in chronological order. |
| `POST /v1/speech/transcribe`, `POST /v1/speech/synthesize` | Transcription accepts a multipart `file` of up to 25 MiB and returns text. Synthesis accepts up to 1,200 text characters and returns encoded audio in JSON. Both enforce provider entitlement, usage budgets and concurrency limits. |
| `GET /v1/alarms/pending`, `POST /v1/alarms/reconcile`, `POST /v1/alarms/{id}/{action}` | The requested device is checked independently of user-level authorization. The endpoints lease pending work, record scheduling and cancellation confirmations, and receive alarm actions. |
| `GET/PUT /v1/memory/{key}`, `GET/POST /v1/memory/snapshots`, `POST /v1/memory/snapshots/{id}/restore` | Account-scoped document reads and writes use allowlisted keys. Snapshot APIs capture and restore the user's memory collection, with optional runtime-state restore. |

[Route handlers](../apps/backend/src/routes.rs) · [Request and response models](../apps/backend/src/models.rs) · [Pairing CLI](../apps/backend/src/pairing_cli.rs)

The backend stores device token hashes. Browser sessions use a secure, HTTP-only JWT cookie whose account, device and session version must still match the device row. Native clients use bearer tokens and store them in Keychain on iOS or encrypted preferences on Android. Admin routes have a distinct bearer check. Managed provider credentials stay in the backend, which also encrypts stored BYOK keys. [Authentication](../apps/backend/src/auth.rs) · [iOS credential storage](../apps/ios/AntirotAlarm/Sources/SecureTokenStore.swift) · [Android settings](../apps/android/app/src/main/java/com/mehulhere/antirot/SettingsStore.java) · [BYOK storage](../apps/backend/src/secrets.rs)

## Coach turn and retry

```mermaid
sequenceDiagram
    participant C as Client
    participant A as Rust API and coach
    participant P as PostgreSQL
    participant M as Model provider

    C->>A: POST chat with message and requestId
    A->>P: Claim or load the turn
    alt Completed turn with matching message
        P-->>A: Stored reply
    else New or reclaimed turn
        A->>P: Load history, state, memory and prior tool messages
        loop Up to five provider rounds
            A->>M: Context, tool definitions and available results
            M-->>A: Assistant message or tool calls
            opt New validated tool batch
                A->>P: Store the internal assistant tool-call message
                A->>P: Commit fenced mutations, outcomes and queued effects
            end
        end
        A->>P: Commit visible assistant reply and complete turn
    end
    A->>P: Read current runtime state
    A-->>C: Reply and runtime state
```

1. **Claim.** The handler validates input, resolves the user and applies IP and user rate limits and a process-wide chat concurrency permit. The turn is uniquely keyed by `(user_id, request_id)` and stores a message hash. A hash mismatch or a competing active turn returns a conflict. An expired processing row can be marked failed and reclaimed with a new token. The processing lease is ten minutes and is renewed during orchestration. [Chat endpoint](../apps/backend/src/routes.rs) · [Claim and lease](../apps/backend/src/llm.rs)
2. **Build context.** The backend selects the coach provider from entitlement and subscription settings. Managed coaching uses Vertex Gemini in this snapshot. BYOK routes to its configured supported provider. The prompt combines bounded visible dialogue, canonical memory, state, time context, and available tools. Internal tool protocol rows serve same-turn recovery. The public history API reads visible rows. [Provider selection and context](../apps/backend/src/llm.rs) · [Prompt definitions](../apps/backend/src/prompt.rs)
3. **Apply a new batch.** The backend decodes all tool calls into typed input and validates arguments before mutation. It persists the assistant's tool-call message and prepares read-only searches outside the transaction. Inside a transaction it locks and verifies the turn lease, checks stored outcomes by call fingerprint, and commits successful mutations, outcomes, internal results and queued effects together. A failed tool rolls back that new batch. [Batch and protocol persistence](../apps/backend/src/llm.rs)
4. **Resume the same request.** A completed turn returns its stored reply. A reclaimed turn inspects the persisted assistant tool batch, reuses recorded results and executes missing calls in individual fenced transactions. A later failure during recovery can leave earlier recovered calls committed. A persisted final assistant message or saved curated reply can be reused when the applicable recovery path reaches it. The same UUID and message are required for this replay. A fresh UUID is a new turn. [Recovery and completion](../apps/backend/src/llm.rs)
5. **Complete.** The fenced completion transaction publishes the assistant reply and marks the turn completed. The route loads current runtime state separately, so a replay returns the stored reply alongside the state at replay time. The mobile send queues and lab allocate a fresh ID for a new send, which makes the retry guarantee dependent on retaining the original ID. [Completion transaction](../apps/backend/src/llm.rs) · [iOS queue](../apps/ios/AntirotAlarm/Sources/CoachViewModel.swift) · [Android queue](../apps/android/app/src/main/java/com/mehulhere/antirot/MainActivity.java) · [Lab send flow](../apps/frontend/app/page.tsx)

## Runtime state and alarm generations

`user_runtime_states` holds one row per user with the state, entry time, source tool, JSON metadata, alarm generation and active series ID. The coach initializes missing state as `onboarding`. Tool calls express events. The backend records the new state and replaces active state-driven reminders in the same transaction as the tool action.

| Event or state | Runtime effect | Scheduled reminder |
| --- | --- | --- |
| Onboarding | Coach initializes a missing state row | None |
| `start_session` | Enters `working` and records the task and estimated duration in the local-day work log | Session check-in starts after the estimated duration |
| `extend_session` | Keeps `working`, preserves working entry time, and records the extension | Replaces the series with a check-in after the extension from now |
| `start_break` | Enters `break` and logs the break | Break check-in starts after the requested duration |
| `start_sleep` | Enters `sleeping` and records the planned sleep window | Wake check-in starts after the selected delay |
| `end_session`, `log_wake`, `end_vacation` | Enters `idle`. Ending work records actual focused minutes and a productivity rating | Idle check-in starts after five minutes |
| `start_vacation` | Enters `vacation` and cancels active state-driven reminders | None |

Each automatic state reminder series creates 61 rows per registered device. It fires every five minutes from the first check-in through a five-hour escalation window. The first two rows have normal severity, and subsequent rows have loud severity. Each row expires two hours after its scheduled time for delivery eligibility. Work log keys use the user's IANA time zone while alarm timestamps and log event instants are persisted in UTC. [Runtime event and alarm loop](../apps/backend/src/llm.rs) · [Local-day calculation](../apps/backend/src/memory.rs)

## Device alarm reconciliation

```mermaid
sequenceDiagram
    participant W as Wake worker
    participant D as Device client
    participant A as Rust API
    participant P as PostgreSQL
    participant O as Operating system

    opt iOS background wake
        W-->>D: APNs wake signal
    end
    D->>A: Fetch pending jobs with reconcile enabled
    A->>P: Lease unexpired jobs and read cancellation tombstones
    A-->>D: Jobs with tokens and cancelled series
    D->>O: Cancel obsolete alarms and schedule new jobs
    D->>A: Reconcile successful local operations
    A->>P: Confirm token and adapter ID or record cancellation
    O-->>D: Present scheduled alarm
    D->>A: Post acknowledgement or snooze
    A->>P: Record action and cancel or replace generation
```

- `persist_alarm` writes the pending job and upserts a wake effect per series and device. On APNs-capable installations, Apple receives a background wake so the app can fetch current jobs. There are also request-driven attempts and a background worker that scans every five seconds and processes up to 50 wakes per pass. The worker claims rows with `FOR UPDATE SKIP LOCKED` and fences updates by lease token. Failed APNs sends back off with a ten-attempt cutoff. A missing device push token defers the wake by five minutes. Devices without an APNs push provider get their work through polling. [Alarm persistence](../apps/backend/src/alarm.rs) · [Wake worker](../apps/backend/src/main.rs) · [Retry logic](../apps/backend/src/llm.rs) · [APNs transport](../apps/backend/src/apns.rs)
- Pending fetch leases eligible rows for ten minutes. Fetches can reclaim expired leases, and `reconcile=true` includes cancellation tombstones alongside jobs. Both native clients request up to 200 rows. The scheduling confirmation supplies `alarmId`, `deliveryToken`, and `localAlarmId`. Replaying the same confirmation is accepted. A stale token or a changed adapter ID for an already confirmed alarm rejects the reconciliation transaction with a conflict. Unconfirmed cancellation tombstones are eligible for redelivery for up to 90 days. The device acknowledges cancellations by series. [Delivery and confirmation SQL](../apps/backend/src/routes.rs) · [iOS API client](../apps/ios/AntirotAlarm/Sources/APIClient.swift) · [Android API client](../apps/android/app/src/main/java/com/mehulhere/antirot/AntirotApiClient.java)
- Ack, stop, dismiss, and clear cancel outstanding rows in the generation. Snooze locks the original device job, replaces its generation with a delayed alarm across the user's devices, and records a replay result for the original alarm and action. Repeated snooze on that alarm and device returns its existing replacement for the same normalized duration. A changed duration conflicts. [Alarm action handler](../apps/backend/src/routes.rs) · [Replay schema](../apps/backend/sql/002_production_hardening.sql)
- **iOS.** The app reconciles on coach replies, home entry and APNs background wakes. The scheduler uses AlarmKit on iOS 26.1 or later when the framework is present and authorized. It uses the local notification adapter when AlarmKit is unavailable or unauthorized. One adapter-specific ID is sent in confirmation. A tombstone is confirmed only once its local cancellations succeed. The WidgetKit extension reads an app-group current-task snapshot, and the Screen Time surface depends on Family Controls capability. [Alarm center](../apps/ios/AntirotAlarm/Sources/AlarmCenter.swift) · [AlarmKit adapter](../apps/ios/AntirotAlarm/Sources/AlarmKitCenter.swift) · [Push handler](../apps/ios/AntirotAlarm/Sources/AntirotApp.swift) · [Widget snapshot](../apps/ios/AntirotShared/Sources/SharedTaskStore.swift) · [Screen Time](../apps/ios/AntirotAlarm/Sources/ScreenTimeCenter.swift)
- **Android.** Foreground reconciliation is supplemented by connected-network periodic WorkManager jobs requested at 15-minute intervals. Startup and boot can request immediate sync. AlarmManager uses `setAlarmClock` and requires exact-alarm permission on Android versions that gate it. The alarm-to-series mapping is stored locally for cancellation. Optional usage summaries depend on usage-access permission. [WorkManager sync](../apps/android/app/src/main/java/com/mehulhere/antirot/AlarmSyncWorker.java) · [Boot receiver](../apps/android/app/src/main/java/com/mehulhere/antirot/BootReceiver.java) · [Scheduler](../apps/android/app/src/main/java/com/mehulhere/antirot/AlarmScheduler.java) · [Usage access](../apps/android/app/src/main/java/com/mehulhere/antirot/UsageStatsHelper.java)

## Memory and speech data

The canonical memory store represents profile, goals, tasks, routine, sleep, work logs and summaries as named documents. Typing a message can place relevant documents into the coach context, and a typed memory tool can search or update the user's collection. The memory write path caps document and aggregate character counts and schedules a job for the content version. [Memory descriptors](../apps/backend/src/prompt.rs) · [Canonical store](../apps/backend/src/memory.rs)

1. **Write and queue.** Canonical content and its index job are committed together. An index job identifies the user, key and content version. The background index worker looks for eligible jobs every five seconds. It claims them using `SKIP LOCKED` and a lease token, and it can reclaim abandoned in-progress jobs after the lease expires. [Canonical write and job claims](../apps/backend/src/memory.rs) · [Worker loop](../apps/backend/src/main.rs)
2. **Build and activate.** The worker splits text into chunks and writes a new generation. It promotes that generation and deletes obsolete generations only if it still holds the claim and the canonical version still matches. Query eligibility is tied to an active generation with the matching canonical version. On a failed job, retries back off and stop after five failures. [Index activity and backoff](../apps/backend/src/memory.rs) · [Retry migration](../apps/backend/sql/003_security_limits.sql)
3. **Retrieve.** Eligible accounts can use server embeddings within daily budgets, with Gemini followed by Voyage when configured. BYOK search uses lexical scoring. The Rust search combines lexical scores with cosine similarity over available vectors stored in PostgreSQL JSONB. Canonical documents that lack an active matching generation can contribute lexical results while indexing catches up. [Search implementation](../apps/backend/src/memory.rs)
4. **Distill and restore.** A bedtime tool can queue distillation, and a periodic worker checks idle users with a known usual bedtime. Distillation composes a deterministic summary of the preceding user-local day and appends a durable note. The per-user date marker and derived writes commit together. Snapshots retain up to 10 captures per user. Restoring a capture replaces canonical documents, clears derived rows and creates fresh jobs in a transaction. Optionally, the stored state and metadata are reapplied through the transition function, which creates fresh alarms for restored states that have a reminder series. [Distillation and snapshots](../apps/backend/src/memory.rs) · [Derived chat effect handling](../apps/backend/src/llm.rs)

On the voice path, the clients that support recording detect or collect a segment locally and upload it to the authenticated transcription endpoint. The backend sends it to Smallest Pulse and returns text for a subsequent chat request. On iOS and the lab, playback can call the synthesis endpoint, which consumes the Inworld stream and returns assembled audio to the client. The backend applies per-user daily byte and character quotas for speech. [Speech handlers](../apps/backend/src/routes.rs) · [iOS voice pipeline](../apps/ios/AntirotAlarm/Sources/CoachViewModel.swift) · [Android recorder](../apps/android/app/src/main/java/com/mehulhere/antirot/GentleVoiceRecorder.java) · [Lab speech](../apps/frontend/app/page.tsx)

## Persistence and deployment

| Records | Ownership and durability |
| --- | --- |
| `users`, `auth_identities`, `devices`, `pairing_sessions` | Accounts, provider identities, device credentials and capabilities, and enrollment sessions |
| `chat_turns`, `chat_messages`, `chat_tool_outcomes`, `chat_effect_outbox` | Request deduplication, visible dialogue and internal protocol rows, recorded tool outcomes, and pending post-commit work |
| `user_runtime_states`, `user_state_metrics` | Account state, alarm generation references and measured sleep summaries |
| `alarms`, `alarm_events`, `alarm_action_replays`, `alarm_wake_outbox` | Device-specific desired schedules, action history, snooze replay, and wake effects |
| `user_memories`, `memory_snapshots`, `memory_distillations` | Canonical documents and versions, retained snapshots, and date-level distillation markers |
| `memory_index_jobs`, `memory_index_states`, `memory_chunks` | Durable derived work, the active generation for each document, and generated chunks and optional vectors |
| `provider_usage_daily`, `schema_migrations` | Persistent provider usage counters and the ledger of applied schema versions |

[Baseline schema](../apps/backend/sql/001_init.sql) · [Production hardening](../apps/backend/sql/002_production_hardening.sql) · [Provider budgets](../apps/backend/sql/003_security_limits.sql) · [Session version migration](../apps/backend/sql/004_identity_security.sql) · [Wake retries](../apps/backend/sql/005_delivery_backoff.sql)

The service uses a bounded database pool. Migrations run in a transaction under a PostgreSQL advisory lock. Existing databases that satisfy the required baseline table checks can record migration 1 as baselined and apply remaining migrations in order. The repository includes a systemd unit and backend pipeline, plus separate native build workflows. [Database bootstrap](../apps/backend/src/db.rs) · [Service unit](../apps/backend/deploy/antirot-backend.service) · [Backend pipeline](../.github/workflows/deploy-backend-vps.yml) · [iOS build](../.github/workflows/build-ios-ipa.yml) · [Android build](../.github/workflows/build-android-apk.yml)

## Failure modes and coverage

| Failure or constraint | Implementation consequence |
| --- | --- |
| Model or API failure after a tool commit | State and alarms can reflect committed work before the final reply is available. Reuse the original request ID to resume or recover the stored reply. |
| Device offline, permission revoked, or OS background delivery deferred | A phone may deliver a stale alarm or miss a new one before it reconciles. Sending an APNs wake records transport progress while scheduling is confirmed separately by the client. |
| Embeddings unavailable, stale, or over budget | Search can continue with lexical scores over current memory. Terminal index failures can delay semantic coverage without invalidating the canonical document. |
| Shared capacity and per-state fan-out | Chat and speech have process-local rate and concurrency controls. The database pool, per-device row count, provider budgets, and queue drains are relevant when increasing workload or number of devices. |
| Coaching quality with valid tool use | A structurally valid operation can still accompany an unhelpful reply. Review conversation scenarios and quality scores independently of transactional invariants. |

The [backend CI](../.github/workflows/backend-ci.yml) runs Rust checks, unit and prompt snapshot tests, PostgreSQL-backed no-LLM user flows, and source contract scripts. The [no-LLM suite](../scripts/test-backend-userflows-no-llm.mjs) exercises canonical rollback, stale memory generation fencing, autonomous wake processing, delivery confirmation replay, snooze replay and alarm cancellation. The [alarm reconciliation](../scripts/test-alarm-reconciliation-contracts.mjs), [device authorization](../scripts/test-device-auth-boundaries.mjs) and [memory time zone](../scripts/test-memory-timezone-contracts.mjs) contracts check specific invariants. The [iOS API tests](../apps/ios/AntirotAlarmTests/Sources/APIClientTests.swift) and the [Android manual checklist](../apps/android/README.md) cover different parts of client behavior. Provider-backed [chat scenarios](../scripts/test-backend-userflows-llm.mjs) and the [reply judge](../scripts/test-llm-judge-quality.mjs) require their configured test environment. [Offline judge rubric](../scripts/test-llm-judge-rubric.mjs)
