# Antirot Android App

Antirot is the Android client for the Antirot coach. The app connects to the Antirot backend (`api.antirot.org`) for auth, alarms, speech, and coach intelligence.

## Coach appearance

Choose **Settings → Coach theme** to change the illustration. Mira is the default. The choice stays on this device across restarts and does not change prompts, voice, reminders or session state. With the keyboard open or while a timer is running, the coach moves into the header.

## Try a session

Tell the coach what you plan to do and for how long. Check that the app shows a work session and schedules an alarm. When you finish, tell the coach what you did and how many minutes you worked, then check that the next action reflects the new state. The [quick actions](app/src/main/java/com/mehulhere/antirot/CoachQuickAction.java) depend on the current session.

Before a session, the coach shows the local date and time. During a work block, the countdown uses the server deadline and shows the local end time. The scale tracks elapsed time when the server provides the block length. If the deadline is missing, the coach explains why the timer is unavailable. Reaching zero prompts a check-in and does not log work or dismiss alarms.

When a work alarm rings, **I’m awake** silences that reminder on this phone. **Check in with coach** also opens chat. Work reminders repeat every five minutes until you report what you did and for how long. The phone needs to sync to receive more reminders and to cancel scheduled ones after the coach logs your report. Wake and break alarms still offer snooze.

## Setup

Open `apps/android` in Android Studio.

Minimum useful manual test:

1. Run the app on a real Android phone.
2. Grant notification permission.
3. Allow exact alarms if Android prompts.
4. Use the sliders icon to open **Settings** and tap **Test normal alarm**.
5. Tap **Test loud alarm**.
6. On test alarms, try **I’m awake**, **Snooze** and **Need more time**.
7. Sign in with Google, return to the coach and tap the microphone. Speak for at least 10 seconds, pause and verify the transcript reaches the coach.
8. In **Settings**, tap **Refresh coach status**. Check that the countdown still points to the same end time and the action matches the current state. Idle offers **Start a work block** and working offers **Finish work block**.
9. Start a short work block. At the deadline, tap **I’m awake** and confirm the next alarm rings five minutes after the first. Tap **Check in with coach**, report the work and minutes, and verify that further work reminders stop after sync.
10. Open **Usage access settings** and grant Antirot access if you want last-30-minute app usage summaries.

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
