# Antirot Android App

Antirot is the Android client for the Antirot coach. The app connects to the Antirot backend (`api.antirot.org`) for auth, alarms, speech, and coach intelligence.

## Try a session

Tell the coach what you plan to do and for how long. Check that the app shows a work session and schedules an alarm. When you finish, report your focused minutes in chat and check that the next action reflects the new state. The [quick actions](app/src/main/java/com/mehulhere/antirot/CoachQuickAction.java) depend on the current session.

## Setup

Open `apps/android` in Android Studio.

Minimum useful manual test:

1. Run the app on a real Android phone.
2. Grant notification permission.
3. Allow exact alarms if Android prompts.
4. Tap "Schedule normal test alarm".
5. Tap "Schedule loud test alarm".
6. Test "I'm awake", "Snooze", and "Need more time".
7. Tap "Speak", talk for at least 10 seconds, pause, and verify the transcript is sent to coach chat.
8. Tap "Refresh state options" and verify coach chips change with idle, working, break, sleeping, vacation, or unknown state.
9. Open usage-access settings and grant Antirot access if you want last-30-minute app usage summaries.

## Build APK

With Android Studio, use:

```text
Build -> Build App Bundle(s) / APK(s) -> Build APK(s)
```

Or run:

```bash
cd apps/android
gradle assembleDebug
```

## Current MVP

- Configure Antirot backend URL and API token.
- Register device with the backend.
- Coach chat with state-aware quick actions.
- Onboarding starts with a name popup; the coach collects the rest conversationally through chat or voice.
- Gentle local voice activity detection before Smallest Pulse transcription through the backend.
- Schedule normal and loud test alarms.
- Alarm screen with acknowledgement actions.
- Callback API client for `ack`, `snooze`, and `clear`.
- Usage-access permission shortcut.
- Last-30-minute usage summary using Android UsageStats.

## Backend requests

The [backend guide](../backend/README.md) covers authentication and configuration. These are the main requests for a coaching session.

```text
POST /v1/devices/register
POST /v1/auth/google
GET  /v1/state
POST /v1/chat
POST /v1/speech/transcribe
GET  /v1/alarms/pending?deviceId=<id>&reconcile=true
POST /v1/alarms/reconcile
POST /v1/alarms/{id}/{action}
```

Use the registered device ID for the pending request. For an alarm action, supply the alarm ID and the action selected on the device.
