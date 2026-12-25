# Antirot engineering guide

Use only Astra 6.3 (`gpt-6.3-astra`) for every delegated task, including routine checks, builds and tests. If Astra 6.3 is unavailable, keep the work in the main agent. Do not substitute another model.

Read [agent orientation](readme_agent.md) at the start of a session. Check the [product overview](README.md), [system design](docs/HLD.md), [implementation details](docs/LLD.md) and the affected source before editing. Existing local work may differ from the published version.

## Ownership and review

- The Rust API in `apps/backend/` owns authentication, durable coach decisions, tools, task and session state, alarms, speech and memory. Trace state-changing turns through persistence, replay and device reconciliation. Preserve time zones, account boundaries, request identity and alarm generations.
- SwiftUI lives in `apps/ios/`. Check AlarmKit, widgets and Screen Time consumers of changed state. The native client in `apps/android/` also schedules local alarms. The Next.js lab in `apps/frontend/` targets the hosted API by default. Keep the retired tester retired.
- Trace cross-client changes and replay failures through both persisted state and visible coach behavior. Independent reviewers can test client behavior and backend invariants separately. Give one owner the shared contract and check both clients against the final version.
- Follow nearby language conventions. Prefer the smallest durable fix. Continue through validation and ask only for material choices about product behavior, cost, access or external effects.

## Coach quality and safety

- Keep coach tone and judgment in broad product or prompt instructions. Review full conversations and resulting state. Avoid fixture-specific phrase bans and backend rules that force a subjective coach choice.
- Enforce objective invariants in code, including ownership, valid arguments, transitions and idempotency. A fluent response does not prove that a tool committed. Report model, scenario, failures and uncertainty for live evaluations.
- Make fallback behavior visible with the reason and user impact. Keep transcripts, personal notes, audio, device tokens, credentials, provider payloads and scenario artifacts private. Document required server configuration in `env.example.txt`.

## Checks

| Change | Start here |
| --- | --- |
| Rust API or persistence | `cargo check --manifest-path apps/backend/Cargo.toml` and focused `cargo test --manifest-path apps/backend/Cargo.toml` tests |
| Actions, auth, time or alarms | Relevant `npm run test:action-buttons`, `test:device-auth-boundaries`, `test:memory-timezone-contracts` or `test:alarm-reconciliation-contracts` scripts |
| Prompt or evaluation | `npm run test:prompt-snapshots` and `npm run test:llm-judge-rubric`. Separate offline fixtures from provider-backed evaluation. |
| Web or device behavior | `npm run lint` before a PR, then exercise the affected Lab, Android or iOS flow. Record the device, build and any untested integration. |

Use [package scripts](package.json) and the matching app README for prerequisites. Check the destination first. For live product diagnosis, follow the VPS-first procedure in the orientation. Use the approved test account. Scenario runs can call providers and post reports. Keep those separate from offline checks. Explain setup placeholders and provide exact commands for privileged checks that remain inaccessible.

## Publishing

Inspect every configured push URL and the workflow path filters. A push may also publish to a server or start a release. Scope each conventional commit to the requested work. Keep deployment and TestFlight actions within explicit authorization. After an iOS commit that triggers TestFlight, run `npm run check:testflight-upload -- --json` and wait for a terminal result. Use `--no-wait` only for diagnostics.

Report user-visible effects, checks and remaining gaps concisely. When available, play the local completion sound with `canberra-gtk-play -i complete -d "Codex task complete"`.
