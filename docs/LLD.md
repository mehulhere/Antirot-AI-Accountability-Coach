# Antirot low-level design (local checkout)

This describes the local working tree, including pending changes. The hosted API and released apps may differ.

The Rust API stores account-level coaching state, per-device alarm jobs and versioned memory in PostgreSQL. This document follows the implementation from client requests to durable state changes and device delivery. [High-level design](HLD.md)

## API and identity

Axum registers the versioned routes in `routes.rs` and applies a configured CORS origin allowlist and HTTP tracing at startup. Legacy aliases have a configuration gate. The backend loads configuration, creates the PostgreSQL pool and completes migrations before it listens for requests or starts workers. [Router](../apps/backend/src/routes.rs) · [Startup](../apps/backend/src/main.rs)

| API | Request and response |
| --- | --- |
| `POST /v1/auth/google` | Accepts a Google ID token and device registration details. The backend verifies identity and audience, associates the Google subject with an account, and issues a device token and session cookie. An existing device may only be updated by the same owner in this flow. |
| `POST /v1/pairing/claim`, `POST /v1/devices/register` | Pairing claims a server-issued enrollment and registers a device token. Registration updates the installation's capability and push metadata under device authorization. Legacy bootstrap is separately gated. |
| `POST /v1/profile/onboarding`, `GET /v1/state`, `GET /v1/stats` | Onboarding validates an IANA time zone and commits it with the profile document. State returns `todayWorkLogKey` for the account’s local day alongside the nullable `runtimeState`, which includes the source tool and metadata when present. Stats aggregates work-log and task documents by user-local periods. |
| `POST /v1/chat`, `GET /v1/chat/history` | Chat takes a nonempty message of at most 12,000 characters and a UUID `requestId`. It returns `reply` and the latest `runtimeState`. History returns up to 100 visible user and assistant messages in chronological order. |
| `POST /v1/speech/transcribe`, `POST /v1/speech/synthesize` | Transcription accepts a multipart `file` of up to 25 MiB and returns text. Synthesis accepts up to 1,200 text characters and returns encoded audio in JSON. Both enforce provider entitlement, usage budgets and concurrency limits. |
| `GET /v1/alarms/pending`, `POST /v1/alarms/reconcile`, `POST /v1/alarms/{id}/{action}` | The requested device is checked independently of user-level authorization. The endpoints preview or lease work, record scheduling and cancellation confirmations, and receive alarm actions. |
| `GET/PUT /v1/memory/{key}`, `GET/POST /v1/memory/snapshots`, `POST /v1/memory/snapshots/{id}/restore` | Account-scoped document reads and writes use allowlisted keys. Snapshot APIs capture and restore the user's memory collection, with optional runtime-state restore. |

[Route handlers](../apps/backend/src/routes.rs) · [Request and response models](../apps/backend/src/models.rs) · [Pairing CLI](../apps/backend/src/pairing_cli.rs)

The backend stores device token hashes. The API accepts a secure, HTTP-only JWT cookie whose account, device and session version must still match the device row. The Lab stores the device token in browser local storage and sends a bearer header. On a 401 from an active conversation request it drops the device ID and token, aborts outstanding conversation requests, stops audio and prompts for sign-in. [Lab session handling](../apps/frontend/app/page.tsx)

Native clients use bearer tokens and store them in Keychain on iOS or encrypted preferences on Android. Admin routes have a distinct bearer check. Managed provider credentials stay in the backend, which also encrypts stored BYOK keys. [Authentication](../apps/backend/src/auth.rs) · [iOS credential storage](../apps/ios/AntirotAlarm/Sources/SecureTokenStore.swift) · [Android settings](../apps/android/app/src/main/java/com/mehulhere/antirot/SettingsStore.java) · [BYOK storage](../apps/backend/src/secrets.rs)

### Mobile session boundaries

- **iOS** creates a coach model for the signed-in view keyed by device ID. Reset retires the model, clears its queues, audio, diagnostics and shared widget snapshot, clears credentials and rotates the device ID. The model ignores late replies after reset and uses a revision counter to prevent an older state fetch from overwriting a chat reply. [View lifetime](../apps/ios/AntirotAlarm/Sources/ContentView.swift) · [Coach model](../apps/ios/AntirotAlarm/Sources/CoachViewModel.swift) · [Reset](../apps/ios/AntirotAlarm/Sources/SettingsView.swift) · [Settings](../apps/ios/AntirotAlarm/Sources/SettingsStore.swift)
- **Android** captures the server URL, token and device ID when constructing the API client. The activity checks the coach session before applying callbacks and tracks the newest state request. Backend session reset invalidates callbacks, clears queued messages and recordings, and cancels tracked alarms under the scheduler lock. [API client](../apps/android/app/src/main/java/com/mehulhere/antirot/AntirotApiClient.java) · [Activity](../apps/android/app/src/main/java/com/mehulhere/antirot/MainActivity.java) · [Scheduler](../apps/android/app/src/main/java/com/mehulhere/antirot/AlarmScheduler.java)

These reset paths clear local state. The API has a separate [session logout handler](../apps/backend/src/routes.rs).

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
        opt Saved tool batch
            A->>P: Verify recorded outcomes and renew lease if work remains
            A->>P: Apply missing calls together in one transaction
        end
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
2. **Build context.** The backend selects the coach provider from entitlement and subscription settings. Managed coaching uses Vertex Gemini 3.5 Flash. BYOK routes to its configured supported provider. The prompt combines bounded visible dialogue, canonical memory, state, time context, and available tools. Internal tool protocol rows serve same-turn recovery. The public history API reads visible rows. [Provider selection and context](../apps/backend/src/llm.rs) · [Prompt definitions](../apps/backend/src/prompt.rs)
3. **Apply a new batch.** The backend decodes all tool calls into typed input and validates arguments before mutation. It persists the assistant's tool-call message and prepares read-only searches outside the transaction. Inside a transaction it locks and verifies the turn lease, checks stored outcomes by call fingerprint, and commits successful mutations, outcomes, internal results and queued effects together. A failed tool rolls back that new batch. [Batch and protocol persistence](../apps/backend/src/llm.rs)
4. **Resume the same request.** A completed turn returns its stored reply. For a reclaimed turn, the backend decodes the saved batch and requires a successful typed outcome for each existing tool result. If calls are missing, it renews the lease and runs those calls in one transaction using the same executor as a new batch. A failure rolls back all new mutations in that recovery attempt. Previously committed work survives. A persisted final assistant message or saved curated reply can be reused when the applicable recovery path reaches it. The same UUID and message are required for this replay. A fresh UUID is a new turn. [Recovery and completion](../apps/backend/src/llm.rs)
5. **Complete.** The fenced completion transaction publishes the assistant reply and marks the turn completed. The route loads current runtime state separately, so a replay returns the stored reply alongside the state at replay time. The mobile send queues and lab allocate a fresh ID for a new send, which makes the retry guarantee dependent on retaining the original ID. [Completion transaction](../apps/backend/src/llm.rs) · [iOS queue](../apps/ios/AntirotAlarm/Sources/CoachViewModel.swift) · [Android queue](../apps/android/app/src/main/java/com/mehulhere/antirot/MainActivity.java) · [Lab send flow](../apps/frontend/app/page.tsx)

## Runtime state and alarm generations

`user_runtime_states` holds one row per user with the state, entry time, source tool, JSON metadata, alarm generation and active series ID. The coach initializes missing state as `onboarding`. Tool calls express events. The backend records the new state and replaces active state-driven reminders in the same transaction as the tool action.

| Event or state | Runtime effect | Scheduled reminder |
| --- | --- | --- |
| Onboarding | Coach initializes a missing state row | None |
| `start_session` | Rejects a second active session. Logs the task and estimate and enters `working` | First check-in at the stored UTC deadline `ends_at` |
| `extend_session` | Requires `working`. Preserves the task and entry time, increases the estimate and logs the extension | Replaces the series at `max(ends_at, now) + extension` |
| `start_break` | Enters `break` and logs the break | Break check-in starts after the requested duration |
| `start_sleep` | Enters `sleeping` and records the planned sleep window | Wake check-in starts after the selected delay |
| `wake_up_alarm` | Enters `sleeping` with a target and its source | Rejects an explicit time unless it is in the future. With no explicit time, uses a valid unfinished sleep entry or an eight-hour fallback |
| `end_session` | Requires `working`. Chat verifies quotes from the user’s report of activity and focused time in this session. Logs minutes and productivity, then enters `idle` | Idle check-in starts after five minutes |
| `log_wake`, `end_vacation` | Enters `idle` | Idle check-in starts after five minutes |
| `start_vacation` | Enters `vacation` and cancels active state-driven reminders | None |

Each automatic reminder series starts with 61 alarms per device, spaced five minutes apart. The first two have normal severity. Later reminders are loud. Each work alarm expires at the next five-minute boundary. Other reminders expire after two hours. Once a minute the backend checks active work sessions marked `repeat_until_checkin`. With an hour or less left on the schedule, it locks the account, rechecks the generation and appends 48 alarms. Recovery skips missed slots. A device needs to sync before its local schedule runs out. New work sessions and extensions opt in automatically. Acknowledging a work alarm from an older active session also opts it in. Work log keys use the user's IANA time zone while alarm timestamps and log event instants are persisted in UTC. [Runtime event and alarm loop](../apps/backend/src/llm.rs) · [Local-day calculation](../apps/backend/src/memory.rs)

### Session rules and task counts

Mutating tools, snapshot restoration and alarm actions lock the account before updating memory, runtime state or alarm rows. Concurrent starts therefore serialize even when the runtime row is absent. While work is running, a second start, a stale wake action or an end-vacation action leaves the timer intact. Negotiated breaks still use `start_break`. When the task document contains open checkbox items, `task_id` must match a complete active title after removing the checkbox and optional duration prefix and normalizing case and whitespace. With no open titles, a nonempty task description is accepted. Extensions and endings lock the active `working` row before changing the log or reminders. For older sessions without a valid deadline, extension reconstructs it from `entered_at + estimated_minutes`. Estimates and extensions accept 1–1,440 minutes. Actual durations accept 0–1,440 minutes. Productivity accepts 0–100%. Zero minutes requires zero productivity and adds no completed session or worked task. The coach interprets the report. The backend checks the supplied quotes against the latest 20 visible user messages in the current session before committing the batch. [Tool validation, locks and transitions](../apps/backend/src/llm.rs)

Ending a work session appends `session_end`. Changing a checkbox requires a separate write to `tasks`, for example via `patch_file`. The [stats handler](../apps/backend/src/routes.rs) counts each end in `sessionsCompleted`. For `tasksDone` it counts distinct normalized titles across the period. New end records carry the task title so a session crossing local midnight counts on its completion day. Older records use the preceding start in the same daily log when available. `checkedTasksTotal` counts checked items in the current task document independently. Idle gaps exclude overlapping planned breaks, and unproductive minutes are rounded after aggregation.

The [iOS task board](../apps/ios/AntirotAlarm/Sources/TaskBoardView.swift) uses `todayWorkLogKey` from state, falling back to the phone’s local date if absent. It hides the live title from pending items and keeps each completed session while suppressing duplicate checked rows for the same title. A failed refresh keeps the previous board visible with a retry action. The [Lab](../apps/frontend/app/page.tsx) also uses the server’s work-log key.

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

- `persist_alarm` writes the pending job and upserts a wake effect per series and device. On APNs-capable installations, Apple receives a background wake so the app can fetch current jobs. There are also request-driven attempts and a background worker that scans every five seconds and processes up to 50 wakes per pass. The worker claims rows with `FOR UPDATE SKIP LOCKED` and fences updates by lease token. Failed APNs sends back off with a ten-attempt cutoff. A missing device push token defers the wake by five minutes. The background scan can continue to another device after deferral. Replacing a wake resets its attempts and makes it immediately eligible. Devices without an APNs push provider get their work through polling. [Alarm persistence](../apps/backend/src/alarm.rs) · [Wake worker](../apps/backend/src/main.rs) · [Retry logic](../apps/backend/src/llm.rs) · [APNs transport](../apps/backend/src/apns.rs)
- With `preview=true`, the pending endpoint returns up to 200 unexpired pending, leased or scheduled jobs ordered by fire time and ID, without granting a lease or returning a usable delivery token. The Lab and Android’s legacy alarm recovery use this read-only view. [Preview route](../apps/backend/src/routes.rs) · [Lab](../apps/frontend/app/page.tsx)
- With `reconcile=true&cancellationsOnly=true`, a device can clear obsolete alarms without leasing replacements while scheduling permission is unavailable. A regular pending fetch leases eligible rows for ten minutes. Fetches can reclaim expired leases, and `reconcile=true` includes up to 200 cancelled series alongside jobs. The query groups all recorded local IDs for a series before applying the limit so the client receives a complete cancellation group. Both native clients request up to 200 rows. The scheduling confirmation supplies `alarmId`, `deliveryToken`, and `localAlarmId`. Replaying the same confirmation is accepted. A stale token or a changed adapter ID for an already confirmed alarm rejects the reconciliation transaction with a conflict. Unconfirmed cancellation tombstones are eligible for redelivery for up to 90 days. The device acknowledges cancellations by series. [Delivery and confirmation SQL](../apps/backend/src/routes.rs) · [iOS API client](../apps/ios/AntirotAlarm/Sources/APIClient.swift) · [Android API client](../apps/android/app/src/main/java/com/mehulhere/antirot/AntirotApiClient.java)
- For work alarms, ack, stop, dismiss and clear mark only the device’s current row acknowledged and return an empty `cancelledSeriesIds`. For other alarm types these actions cancel outstanding rows in the generation. Snooze locks the original device job, replaces its generation with a delayed alarm across the user's devices, and records a replay result for the original alarm and action. Repeated snooze on that alarm and device returns its existing replacement for the same normalized duration. A changed duration conflicts. Without a matching replay, a snooze requires an unexpired pending, leased or scheduled alarm. A delayed action cannot recreate a cleared series. [Alarm action handler](../apps/backend/src/routes.rs) · [Replay schema](../apps/backend/sql/002_production_hardening.sql)

### iOS delivery

The app serializes polls from coach replies, home entry, alarm actions and APNs background wakes. It keeps unconfirmed adapter IDs per device across restarts so a cancellation can still remove alarms after a lost confirmation. A local scheduling failure leaves successful jobs eligible for confirmation in the same batch. The scheduler uses AlarmKit on iOS 26.1 or later when the framework is present and authorized. It uses the local notification adapter when AlarmKit is unavailable or unauthorized. One adapter-specific ID is sent in confirmation. A tombstone is confirmed only once its local cancellations succeed. The WidgetKit extension reads a shared snapshot of the earliest scheduled work reminder in a series. Later escalations leave that deadline intact. Confirmed local cancellations and successful alarm actions clear matching snapshots. The Screen Time surface depends on Family Controls capability. [Alarm center](../apps/ios/AntirotAlarm/Sources/AlarmCenter.swift) · [AlarmKit adapter](../apps/ios/AntirotAlarm/Sources/AlarmKitCenter.swift) · [Push handler](../apps/ios/AntirotAlarm/Sources/AntirotApp.swift) · [Widget snapshot](../apps/ios/AntirotShared/Sources/SharedTaskStore.swift) · [Screen Time](../apps/ios/AntirotAlarm/Sources/ScreenTimeCenter.swift)

### Android delivery

Resume, chat replies and successful alarm actions request immediate WorkManager sync. Periodic work requests a connected network at 15-minute intervals. Immediate and periodic workers serialize the full fetch, local changes and confirmation so an older response cannot reapply a cancelled alarm. The worker checks the current credentials under the scheduler lock before applying cancellations and scheduling jobs. It confirms only successfully scheduled jobs.

AlarmManager uses `setAlarmClock` and requires exact-alarm permission on Android versions that gate it. The scheduler stores alarm details in private preferences. On boot or package replacement the receiver restores future, unexpired alarms before requesting sync. Older series-only entries can be restored from a matching preview. The alarm activity ignores untracked or expired alarms. Android 0.1.2 sends `preservesWorkReminders: true` and immediately silences only the current work alarm, even offline. Older Android builds remove the local series on success, so the backend reoffers that phone’s future scheduled jobs with their original IDs and times on the next sync. A failed acknowledgement shows a sync warning. The check-in action also opens chat. Other alarms remain retryable on failure. The server response identifies any cancelled series and the app requests sync. Optional usage summaries depend on usage-access permission. [Alarm activity](../apps/android/app/src/main/java/com/mehulhere/antirot/AlarmActivity.java) · [WorkManager sync](../apps/android/app/src/main/java/com/mehulhere/antirot/AlarmSyncWorker.java) · [Boot receiver](../apps/android/app/src/main/java/com/mehulhere/antirot/BootReceiver.java) · [Scheduler](../apps/android/app/src/main/java/com/mehulhere/antirot/AlarmScheduler.java) · [Usage access](../apps/android/app/src/main/java/com/mehulhere/antirot/UsageStatsHelper.java)

## Memory and speech data

The canonical memory store represents profile, goals, tasks, routine, sleep, work logs and summaries as named documents. Typing a message can place relevant documents into the coach context, and a typed memory tool can search or update the user's collection. The memory write path caps document and aggregate character counts and schedules a job for the content version. [Memory descriptors](../apps/backend/src/prompt.rs) · [Canonical store](../apps/backend/src/memory.rs)

1. **Write and queue.** Canonical content and its index job are committed together. An index job identifies the user, key and content version. Rewriting identical content preserves the version. Changing content generates a new UUID, even when reverting to an earlier value, so an old completed job cannot suppress reindexing. The background index worker looks for eligible jobs every five seconds. It claims them using `SKIP LOCKED` and a lease token, and it can reclaim abandoned in-progress jobs after the lease expires. [Canonical write and job claims](../apps/backend/src/memory.rs) · [Worker loop](../apps/backend/src/main.rs)
2. **Build and activate.** The worker splits text into chunks and writes a new generation. It promotes that generation and deletes obsolete generations only if it still holds the claim and the canonical version still matches. Query eligibility is tied to an active generation with the matching canonical version. On a failed job, retries back off and stop after five failures. [Index activity and backoff](../apps/backend/src/memory.rs) · [Retry migration](../apps/backend/sql/003_security_limits.sql)
3. **Retrieve.** Eligible accounts can use server embeddings within daily budgets, with Gemini followed by Voyage when configured. BYOK search uses lexical scoring. The Rust search combines lexical scores with cosine similarity over available vectors stored in PostgreSQL JSONB. Canonical documents that lack an active matching generation can contribute lexical results while indexing catches up. [Search implementation](../apps/backend/src/memory.rs)
4. **Distill and restore.** A bedtime tool can queue distillation, and a periodic worker checks idle users with a known usual bedtime. Distillation composes a deterministic summary of the preceding user-local day and appends a durable note. The per-user date marker and derived writes commit together. Snapshots retain up to 10 captures per user and include weekly override ledgers even though the public memory routes omit them. On restore, empty and placeholder daily summaries do not create distillation markers. Restoring a capture replaces canonical documents, clears derived rows and creates fresh jobs in a transaction. Optionally, the stored state and metadata are reapplied through the transition function, which creates fresh alarms for restored states that have a reminder series. [Distillation and snapshots](../apps/backend/src/memory.rs) · [Derived chat effect handling](../apps/backend/src/llm.rs)

On the voice path, the clients that support recording detect or collect a segment locally and upload it to the authenticated transcription endpoint. The backend sends it to Smallest Pulse and returns text for a subsequent chat request. On iOS and the lab, playback can call the synthesis endpoint, which consumes the Inworld stream and returns assembled audio to the client. Both routes acquire a concurrency permit before reserving daily usage. The quota covers the first reservation and later increments. Synthesis caps assembled audio at 10 MiB. [Speech handlers](../apps/backend/src/routes.rs) · [iOS voice pipeline](../apps/ios/AntirotAlarm/Sources/CoachViewModel.swift) · [Android recorder](../apps/android/app/src/main/java/com/mehulhere/antirot/GentleVoiceRecorder.java) · [Lab speech](../apps/frontend/app/page.tsx)

## Persistence and deployment configuration

| Records | Ownership and durability |
| --- | --- |
| `users`, `auth_identities`, `devices`, `pairing_sessions` | Accounts, provider identities, device credentials and capabilities, and enrollment sessions |
| `chat_turns`, `chat_messages`, `chat_tool_outcomes`, `chat_effect_outbox` | Request deduplication, visible dialogue and internal protocol rows, recorded tool outcomes, and pending post-commit work |
| `user_runtime_states`, `user_state_metrics` | Account state, alarm generation references and measured sleep summaries |
| `alarms`, `alarm_events`, `alarm_action_replays`, `alarm_wake_outbox` | Device-specific desired schedules, action history, snooze replay, and wake effects |
| `user_memories`, `memory_snapshots`, `memory_distillations` | Canonical documents and versions, retained snapshots, and date-level distillation markers |
| `memory_index_jobs`, `memory_index_states`, `memory_chunks` | Durable derived work, the active generation for each document, and generated chunks and optional vectors |
| `user_reports`, `page_views` | Submitted diagnostic reports and the homepage counter |
| `provider_usage_daily`, `schema_migrations` | Persistent provider usage counters and the ledger of applied schema versions |

[Baseline schema](../apps/backend/sql/001_init.sql) · [Production hardening](../apps/backend/sql/002_production_hardening.sql) · [Provider budgets](../apps/backend/sql/003_security_limits.sql) · [Session version migration](../apps/backend/sql/004_identity_security.sql) · [Wake retries](../apps/backend/sql/005_delivery_backoff.sql)

The service uses a bounded database pool. Migrations run in a transaction under a PostgreSQL advisory lock. Existing databases that satisfy the required baseline table checks can record migration 1 as baselined and apply remaining migrations in order. [Migration 6](../apps/backend/sql/006_legacy_schema.sql) fills gaps on older installations, including identity, alarm event, reporting and snapshot tables, indexes and the memory chunk uniqueness constraint. The repository includes a systemd unit and backend pipeline, plus separate native build workflows. [Database bootstrap](../apps/backend/src/db.rs) · [Service unit](../apps/backend/deploy/antirot-backend.service) · [Backend pipeline](../.github/workflows/deploy-backend-vps.yml) · [iOS build](../.github/workflows/build-ios-ipa.yml) · [Android build](../.github/workflows/build-android-apk.yml)

## Failure modes and coverage

| Failure or constraint | Implementation consequence |
| --- | --- |
| Model or API failure after a tool commit | State and alarms can reflect committed work before the final reply is available. Reuse the original request ID to resume or recover the stored reply. |
| Device offline, permission revoked, or OS background delivery deferred | A phone may deliver a stale alarm or miss a new one before it reconciles. Sending an APNs wake records transport progress while scheduling is confirmed separately by the client. |
| Embeddings unavailable, stale, or over budget | Search can continue with lexical scores over current memory. Terminal index failures can delay semantic coverage without invalidating the canonical document. |
| Shared capacity and per-state fan-out | Chat and speech have process-local rate and concurrency controls. The database pool, per-device row count, provider budgets, and queue drains are relevant when increasing workload or number of devices. |
| Coaching quality with valid tool use | A structurally valid operation can still accompany an unhelpful reply. Review conversation scenarios and quality scores independently of transactional invariants. |

The [backend CI](../.github/workflows/backend-ci.yml) runs Rust checks, unit and prompt snapshot tests, PostgreSQL-backed no-LLM user flows, and source contract scripts. The [no-LLM suite](../scripts/test-backend-userflows-no-llm.mjs) exercises canonical rollback, stale memory generation fencing, autonomous wake processing, delivery confirmation replay, snooze replay and alarm cancellation.

The [session and recovery tests](../apps/backend/src/llm.rs) for deadline preservation, stale transitions and rollback of a recovered batch require a disposable PostgreSQL database in `DATABASE_URL` and test admin and device tokens. These tests are ignored by the default Rust test run.

The [alarm reconciliation](../scripts/test-alarm-reconciliation-contracts.mjs), [device authorization](../scripts/test-device-auth-boundaries.mjs) and [memory time zone](../scripts/test-memory-timezone-contracts.mjs) contracts check specific invariants. The [iOS API tests](../apps/ios/AntirotAlarmTests/Sources/APIClientTests.swift) and the [Android manual checklist](../apps/android/README.md) cover different parts of client behavior. Provider-backed [chat scenarios](../scripts/test-backend-userflows-llm.mjs) and the [reply judge](../scripts/test-llm-judge-quality.mjs) require their configured test environment. [Offline judge rubric](../scripts/test-llm-judge-rubric.mjs)
