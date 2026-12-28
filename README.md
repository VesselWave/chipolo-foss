# One Finder

A small Android app for the Chipolo ONE Bluetooth tracker. No account, no location, no internet permission.

Not affiliated with Chipolo. Needs Android 17 (API 37).

## Status

- **Protocol V3 trackers:** pairing with a key made on the phone is implemented and unit tested, but has not been tried on a real V3 tracker.
- **Protocol V4 trackers:** the handshake works up to authentication on a real tracker, and reconnecting has been tested on one with the key check stubbed out. V4 has a fixed key that Chipolo's servers hand to the owner's account, and the app has no way to import it yet, so **V4 cannot be paired**.

## Pairing

1. Double-press the tracker and wait for the beep. If it never connects, hold the button until it beeps to restart it.
2. Tap *Find my tracker* and choose it.
3. On a V3 tracker that already has an owner, double-press again to confirm.

Pause the official app first. Android gives all apps one shared link to a tracker, so they get in each other's way.

## Design

- `protocol/` is plain Kotlin: framing, challenge response and the session. Tests run against `FakeTracker`.
- `app/` is the Android side. The system's companion device picker does the scanning, so the app needs no scan or location permission.
- While the tracker is connected, the system keeps the app alive (`PresenceService`), instead of a permanent foreground service.
- Reconnecting uses `autoConnect`, which leaves the waiting to the Bluetooth controller. Do not rely on the system's presence scan for it: on a Pixel 7 it missed a tracker lying next to the phone for 31 seconds, because the tracker advertises rarely once it settles.
- Android forgets an `autoConnect` request when it kills the app, so `ReconnectSchedule` repeats it about every 15 minutes, but only while the tracker is away. `RestartReceiver` does it after a reboot or an update.
- `Backoff` spaces out links that keep dropping. A rejected key is not tried again until you open the app.
- The tracker uses a random Bluetooth address. The address type is stored with the address, because connecting to it as a public address never succeeds.

## Permissions

| Permission | Asked | Why |
| --- | --- | --- |
| Nearby devices (`BLUETOOTH_CONNECT`) | when pairing | talk to the tracker |
| Notifications | when you switch on an alert | show it |
| Companion presence, companion background, start after reboot | granted at install | stay connected without a foreground service |

## Build

    ./gradlew assembleRelease lintRelease :protocol:test :app:testDebugUnitTest

Release builds are signed with the debug key, for sideloading only.
