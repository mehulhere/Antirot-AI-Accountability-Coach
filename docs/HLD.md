# Antirot high-level design (local checkout)

This describes the local working tree, including pending changes. The hosted API and released apps may differ.

Antirot is a voice and text accountability coach that helps a user choose a concrete task, commit to a timed work session, and check in about the work they completed. The SwiftUI iOS app and the native Android app share account state through a Rust API backed by PostgreSQL. Antirot Lab is a Next.js client for exercising the same API from a browser. [Product overview](../README.md) · [Low-level design](LLD.md)

## System context

```mermaid
flowchart LR
    User["User"] --> iOS["iOS app"]
    User --> Android["Android app"]
    User --> Lab["Antirot Lab"]

    subgraph Server["Antirot backend"]
        API["Axum HTTP API"]
        Coach["Coach and typed tool executor"]
        Workers["Alarm wake, memory index and distillation workers"]
        DB[("PostgreSQL")]
        API --> Coach
        API --> DB
        Coach --> DB
        Workers --> DB
    end

    iOS --> API
    Android --> API
    Lab --> API
    API --> Identity["Google identity verification"]
    API --> Speech["Speech providers"]
    Coach --> Model["Coach model provider"]
    Coach --> Embeddings["Embedding providers"]
    Workers --> Embeddings
    Workers --> APNs["Apple Push Notification service"]
    APNs -.-> iOS
    iOS --> Apple["iOS alarm and notification APIs"]
    Android --> Google["Android alarm and notification APIs"]
```

| Component | Responsibility |
| --- | --- |
| Mobile clients | Collect typed, spoken, and button input. Present the account state returned by the API, reconcile jobs for their own device, and schedule or dismiss alarms through the operating system. [iOS guide](../apps/ios/README.md) · [Android guide](../apps/android/README.md) |
| Browser lab | Exercises chat, speech, memory and state against the same HTTP API. It previews alarms without claiming delivery jobs. Native permissions and delivery need native testing. [Lab entry point](../apps/frontend/app/page.tsx) |
| API | Authenticates accounts and devices, enforces request and provider limits, and exposes chat, state, history, alarms, speech, memory, and stats. [Routes](../apps/backend/src/routes.rs) |
| Coach | Builds context from user state, local day, memory and recent dialogue. The model proposes tool calls, and the Rust executor validates and commits the actions. [Orchestration](../apps/backend/src/llm.rs) · [Prompt assembly](../apps/backend/src/prompt.rs) |
| PostgreSQL | Persists account and device records, runtime state, chat progress, alarm intent and delivery, and canonical memory. [Schema](../apps/backend/sql/001_init.sql) |
| Background workers | Wake iOS clients through APNs, maintain derived memory search data, and summarize completed days. The API process runs these workers against durable database records. [Process entry point](../apps/backend/src/main.rs) |

## A work session from start to check-in

1. A user signs in and their installation becomes an authenticated device. After onboarding collects a display name and time zone, the coach uses the account's day to ground plans and work logs. [Authentication and profile routes](../apps/backend/src/routes.rs)
2. Typed chat, a transcript from the speech endpoint, and state-aware quick actions all submit a message through the chat API. The coach uses recent conversation, current runtime state and relevant memory to choose a response or propose a typed action. [iOS chat](../apps/ios/AntirotAlarm/Sources/CoachViewModel.swift) · [Android quick actions](../apps/android/app/src/main/java/com/mehulhere/antirot/CoachQuickAction.java) · [Coach execution](../apps/backend/src/llm.rs)
3. Starting work requires a task and duration. If the plan has open tasks, the title must match one of them. A second start cannot replace an active timer. The backend saves a work log entry, the `working` state, a deadline and a new reminder series for each registered device. These writes and the tool outcome share a transaction. Each phone leases its own jobs, cancels any obsolete reminders, schedules the new ones locally, and reports which operations succeeded. [Tool and state writes](../apps/backend/src/llm.rs) · [Alarm delivery routes](../apps/backend/src/routes.rs)
4. When an alarm fires, the operating system prompts the user to check in. “I’m awake” silences one work reminder on that device. The backend extends the schedule in five-minute intervals while the work session stays open. An extension adds time to the existing deadline, or to the current time if the deadline has passed. The Done button sends a chat message. The coach asks what happened and how many minutes the user focused. A check-in can span messages. Reporting zero focused minutes closes the session without crediting the task or a completed session. The backend then schedules idle reminders. Checking off the planned task takes a separate edit to the task list. [Alarm callbacks](../apps/backend/src/routes.rs) · [Session tools](../apps/backend/src/llm.rs)
5. The stats API distinguishes finished sessions, distinct task titles worked on and checked tasks. For example, two finished sessions on the same task today count as two sessions and one title. The backend builds a searchable index from versioned memory and distills completed days into summaries and durable notes. A pending index can still contribute current text through lexical search. [Memory pipeline](../apps/backend/src/memory.rs) · [Stats](../apps/backend/src/routes.rs)

## Ownership and reliability

- **The backend and devices track different parts of alarm delivery.** PostgreSQL records the user's state and desired reminders. Each phone owns its local schedule and OS presentation. A database commit can precede a device receiving or cancelling an alarm. iOS uses APNs as a wake signal and can also fetch directly. Android requests WorkManager sync on resume and periodically, and restores saved future alarms after a reboot or app update. [iOS wake handler](../apps/ios/AntirotAlarm/Sources/AntirotApp.swift) · [Android worker](../apps/android/app/src/main/java/com/mehulhere/antirot/AlarmSyncWorker.java)
- **Chat recovery follows the request ID.** The API binds a request ID to a user and message, enforces one processing turn per user, and persists tool outcomes so the same request can resume after interruption. Recovery applies missing calls from the saved batch in one transaction. Each provider batch commits independently. Earlier actions can remain committed when a later provider round fails. [Turn recovery and tool transactions](../apps/backend/src/llm.rs)
- **Providers and platform capabilities affect different features.** Chat depends on the selected coach provider. Speech adds transcription and optional playback around the text path. Memory search can fall back to lexical matching when embeddings are unavailable. Alarm presentation varies with OS eligibility and user permissions. [Provider routing and tools](../apps/backend/src/llm.rs) · [Memory search](../apps/backend/src/memory.rs) · [iOS guide](../apps/ios/README.md) · [Android guide](../apps/android/README.md)
- **Account and device scope are checked separately.** Session and device credentials resolve to an account for coaching. Alarm claims and acknowledgements are checked against the specific device. Provider credentials stay on the server. The lab uses a device token from normal sign-in. The clients discard stale coach responses after a local session reset. [Authorization](../apps/backend/src/auth.rs) · [Browser boundary checks](../scripts/test-frontend-secret-boundaries.mjs)

## How coverage is organized

| Coverage | Evidence |
| --- | --- |
| Request contracts and state changes | Rust tests cover input validation, prompt snapshots, and lease and recovery rules. The provider-free PostgreSQL scenarios check transaction rollback, generation changes, and alarm reconciliation. [Backend CI](../.github/workflows/backend-ci.yml) · [Database scenarios](../scripts/test-backend-userflows-no-llm.mjs) |
| Conversation quality | Provider-backed scenarios check user flows. A separate transcript judge scores reply qualities such as stale context and specificity. The rubric has an offline test. [Conversation scenarios](../scripts/test-backend-userflows-llm.mjs) · [Judge](../scripts/test-llm-judge-quality.mjs) · [Rubric test](../scripts/test-llm-judge-rubric.mjs) |
| Phone behavior | Verify scheduling, cancellation, callbacks, and permissions on each platform. Backend and source-contract tests cover API behavior. OS delivery depends on device and build conditions. [iOS checks](../apps/ios/README.md) · [Android checks](../apps/android/README.md) |
