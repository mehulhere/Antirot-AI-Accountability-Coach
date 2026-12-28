# Antirot

Antirot is a voice and text accountability coach for people with ADHD. It helps you pick a task small enough to start, decide how long to work and check in when the time is up. The native iOS and Android apps share session state through a Rust and PostgreSQL backend.

## A work session

Suppose you tell the coach, “I need to finish my app.” It asks for a specific first step and a time commitment. Once you choose “write the first onboarding test in 20 minutes,” the coach can start a timed session and schedule reminders on your registered devices.

- **During the session**, you can extend the timer, ask for a break or save an unrelated idea for later. The coach considers elapsed time and the reason for stopping.
- **At check-in**, “I’m awake” silences one work alarm. Reminders repeat every five minutes until you tell the coach what you did and how many minutes you focused. You can report zero minutes and leave the task open. The phone syncs to receive more reminders and clear the remaining ones after check-in.
- **Across sessions**, the coach can recall goals, routines and past work. It uses these details to make suggestions specific to your day.

## How the coach takes action

| Component | Responsibility |
| --- | --- |
| [Coach instructions](apps/backend/src/prompt.rs) | Turn a broad goal into a concrete task, handle early stops and respect recovery needs. |
| [Tool execution](apps/backend/src/llm.rs) | Validate model requests, apply changes in PostgreSQL transactions and reuse recorded results when a turn resumes. |
| [Memory](apps/backend/src/memory.rs) | Index work logs and summaries asynchronously. Combine keyword and vector search when embeddings are available and fall back to keyword search when needed. |
| [Alarms](apps/backend/src/alarm.rs) | Store reminders by device and session so the clients can reconcile changes when a user switches activities. |

The model proposes actions. The backend owns timers, work logs and alarms. If a tool in a batch fails, the transaction rolls back pending changes. If an interrupted turn resumes, the backend checks for completed calls before executing missing work.

## Repository guide

[High-level design](docs/HLD.md) · [Low-level design](docs/LLD.md)

- [Rust API](apps/backend/README.md) covers setup, storage, speech and device pairing.
- [iOS](apps/ios/README.md) uses SwiftUI, AlarmKit and widgets.
- [Android](apps/android/README.md) provides coach chat, voice input and local alarms.
- [Antirot Lab](apps/frontend/) exercises app flows in a browser. Run `npm run frontend:dev` from the repository root after installing dependencies. The lab defaults to the hosted API.

## Backend

```bash
cd apps/backend
cp -n ../../env.example.txt .env
```

Follow the [backend guide](apps/backend/README.md) to configure PostgreSQL, authentication and provider credentials before running `cargo run` from `apps/backend`. Keep secrets on the server. For deployment, see the [VPS guide](docs/backend-vps-new-user.md).

## Apps

iOS:

```bash
cd apps/ios
brew install xcodegen
xcodegen generate
open Antirot.xcodeproj
```

Android:

```bash
cd apps/android
gradle assembleDebug
```

No Gradle wrapper is currently checked in, so use Android Studio or a locally installed `gradle` binary.

## Testing

The [conversation scenarios](scripts/test-backend-userflows-llm.mjs) check how chat changes session state and scheduled alarms. The [LLM judge](scripts/test-llm-judge-quality.mjs) separately evaluates recorded replies for stale context, unsafe advice, specificity and conversational quality. For example, a session can end correctly while the reply still gives conflicting instructions.

Run `npm run test:llm-judge-rubric` to check the scoring rules offline. A live evaluation requires a configured test backend and model credentials. Run `npm run test:backend-userflows-llm` before `npm run test:llm-judge-quality`. Review flagged conversations locally and keep transcripts out of version control.

### Local checks

```bash
npm run lint
cargo check --manifest-path apps/backend/Cargo.toml
cargo test --manifest-path apps/backend/Cargo.toml
npm run test:backend-userflows
npm run test:prompt-snapshots
```

Run live assistant scenarios against the VPS backend:

```bash
npm run scenario -- --list
npm run scenario -- scenarios/antirot/early-break-ladder.md
npm run scenario -- --runs
npm run scenario -- --continue RUN_ID --message "I still want the break"
npm run scenario -- --report RUN_ID
```

`RUN_ID` is printed after a scenario run and maps to files in `.antirot/scenario-runs/`.
Reports are saved locally, copied to the clipboard when a clipboard command is available, and posted to the backend report endpoint by default.

Provider-backed smoke test against a running backend:

```bash
node scripts/test-backend-integrations.mjs \
  --env-file /etc/antirot/backend.env \
  --base-url http://127.0.0.1:8787
```

## License

Antirot is dual licensed:

- AGPL-3.0-or-later for open source use.
- A separate commercial license for users who do not want to comply with AGPL terms.

See `LICENSE`, `LICENSE-DUAL.md`, and `COMMERCIAL-LICENSE.md`.
