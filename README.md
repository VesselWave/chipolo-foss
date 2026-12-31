# One Finder

[![Android](https://img.shields.io/badge/Android-17%20(API%2037)-3DDC84?logo=android&logoColor=white)](app/build.gradle.kts)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](gradle/libs.versions.toml)
[![Internet Permission](https://img.shields.io/badge/INTERNET%20permission-None-brightgreen)](app/src/main/AndroidManifest.xml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

A minimal, offline, open-source Android companion app for the **Chipolo ONE** Bluetooth LE tracker.

**No account. Location only if you switch it on. No internet permission. No permanent foreground service. No Play Services.**

> Not affiliated with or endorsed by Chipolo. Built for Android 17 (API 37) with Jetpack Compose, Material 3 dynamic color, and Android's modern `CompanionDeviceManager` + `BluetoothGattConnectionSettings` APIs.

---

## Why One Finder?

| | Official Chipolo (`5.14.1`) | One Finder |
| --- | --- | --- |
| **APK size** | ~54 MB | **2.3 MB** (R8 minified) |
| **Declared permissions** | 30 (location, background location, camera, activity recognition, internet, ad IDs, wake lock, foreground services) | **10** (`BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS`, 3 for the optional location setting, + 5 install-time) |
| **Internet access** | Required (`INTERNET`) | **None** — 100% offline |
| **Location / BLE scan permission** | Fine + Background Location + `BLUETOOTH_SCAN` | **None by default** — the system `CompanionDeviceManager` picker handles scanning; location is asked for only by *Remember where it was* |
| **Background model** | Permanent foreground service + Google Play Services / Firebase | `CompanionDeviceService` presence + controller-offloaded `autoConnect` |
| **Battery-friendly tracker tuning** | Always on | Writes `550 ms` BLE interval, disables tracker double-press when unused, exponential reconnect backoff |

---

## Features

- **Ring tracker** — start and stop loud ringing on your Chipolo ONE.
- **Double-press to ring phone** — rings your phone on the alarm audio stream (audible even on silent) via high-priority notification with no custom audio/foreground service. Automatically toggles `doubleClickDisable` on the tracker hardware when turned off to save battery.
- **Left-behind alerts** — tells you a minute or two after the link drops unexpectedly, so brief pocket/wall dropouts don't spam you, and cancels automatically if the tracker reconnects.
- **Remember where it was** *(optional, off by default)* — saves this phone's position when the tracker connects or goes out of range, says how far to trust it, and opens it in your maps app. It is where the *phone* was, so the tracker is somewhere within Bluetooth range of it. Only the latest place is kept, only on this phone, and switching the setting off or releasing the tracker deletes it. One Finder sends it nowhere, but the maps app you open it in may. Android's own location service finds the position, and on most phones Google provides that service.
- **Tracker diagnostics** — shows live connection state, last seen timestamp, firmware version, and hardware revision. It leaves out the raw battery reading, because the protocol does not define what it means.

---

## Tracker Compatibility (Protocol V3 vs V4)

Chipolo ONE trackers ship with two protocol generations:

| Tracker Protocol | Offline Pairing | Status in One Finder |
| --- | --- | --- |
| **Protocol V3** (older ONE) | Generates a random 16-byte key on the phone — **never needs Chipolo's API** | Implemented & unit tested (not yet verified on physical V3 hardware) |
| **Protocol V4** (current ONE) | Uses a factory-burned 16-byte **`factorySecret`** stored on Chipolo's servers — **needs that 32-hex key once**, then works 100% offline forever | Handshake, challenge-response, and reconnect verified against a real V4 tracker |

> **Why does V4 need a key once?**
> Protocol V4 removed the BLE key-writing commands (`0x03 STORE_KEY` / `0x04 CHANGE_OWNER`). Even a brand-new or factory-reset V4 tracker only accepts challenge-response proofs derived from its fixed `factorySecret`. Once you have that 32-character hex key, unbinding the tracker from Chipolo's official app does **not** erase it—you can uninstall the official app and use One Finder completely offline from then on.

For the full GATT, HLV framing, challenge-response, and options documentation, see **[docs/PROTOCOL.md](docs/PROTOCOL.md)**.

---

## Getting Started

### 1. Get your V4 tracker key (V4 trackers only)

Because One Finder intentionally declares **no `INTERNET` permission**, use the standalone Python 3 helper on your computer (or Termux) to retrieve your tracker's 32-hex key once:

```sh
python3 tools/fetch_key.py
```

- Uses **only the Python 3 standard library** (zero dependencies, ~170 lines, easy to audit).
- Signs in once (`--provider chipolo` email/password by default, or `--provider google` / `--provider facebook` with an OAuth token), prints each tracker's name, MAC, version, and 32-hex key, and **immediately logs out** in a `finally` block.
- Useful flags: `--email you@example.com`, `--key-only` (e.g. pipe to `pbcopy`), `--json`.

Save your 32-hex key somewhere safe (like a password manager) so you never need Chipolo's API again.

### 2. Pair in One Finder

1. **Disable or uninstall the official Chipolo app** first (Android shares one BLE GATT link across apps, so two apps talking to the same tracker will fight over it).
2. Double-press your Chipolo ONE and wait for the beep. *(If it won't connect, hold the button for ~30 seconds until it beeps to restart it.)*
3. Open **One Finder**.
   - **V4 tracker:** tap **I have a tracker key** and paste the 32-character hex key (colons, dashes, and spaces are accepted).
   - **V3 tracker:** no key is needed.
4. Tap **Find my tracker** and pick your Chipolo in the Android system chooser.
5. On a V3 tracker that already has an owner, double-press once more to confirm.

---

## Permissions

| Permission | When requested | Purpose |
| --- | --- | --- |
| `BLUETOOTH_CONNECT` | When pairing | Connect and talk to the chosen tracker |
| `POST_NOTIFICATIONS` | Only when enabling an alert | Ring this phone and show Left-behind alerts |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` | Only when enabling *Remember where it was* | Save this phone's position when the tracker connects or goes out of range, which mostly happens while the app is closed |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION` | Install-time | Read that one position at once: Android makes other background apps wait up to ten minutes |
| `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` | Install-time | Keep the app bound via `PresenceService` while connected (no foreground service) |
| `REQUEST_COMPANION_RUN_IN_BACKGROUND` | Install-time | Prevent Doze from delaying Left-behind alerts while paired |
| `RECEIVE_BOOT_COMPLETED` | Install-time | Re-arm `autoConnect` after a reboot or app update |

No `INTERNET`, `BLUETOOTH_SCAN`, `WAKE_LOCK`, or `AD_ID` permissions exist in the manifest (even AndroidX's legacy dynamic-receiver permission is stripped via `tools:node="remove"`).

---

## Architecture & Battery Design

```text
chipolo-foss/
├── protocol/           Pure Kotlin BLE protocol (HLV framing, V3/V4 CRC32 challenge-response, TrackerSession)
│   └── src/test/       Deterministic unit tests against FakeTracker
├── app/                Android 17 (API 37) Compose app
│   ├── GattLink        Serialized suspending GATT wrapper using BluetoothGattConnectionSettings
│   ├── TrackerController  Single-owner state machine, Backoff, CompanionDeviceManager lifecycle
│   ├── PresenceService CompanionDeviceService binding while connected
│   ├── Reconnect       Periodic JobScheduler re-arm (only while away) + boot/update receiver
│   ├── Alerts          Alarm-stream notification & delayed LeftBehindJob
│   ├── Places          One position per request + the short-lived RememberPlaceService (optional)
│   └── TrackerStore    App-private DataStore with corruption recovery
├── tools/
│   ├── fetch_key.py    Standalone stdlib Python script to fetch V4 keys from Chipolo API
│   ├── fake_tracker.py Simulated Chipolo ONE for the Android emulator
│   └── test_fetch_key.py  Unit tests for payload & state parsing
└── docs/
    └── PROTOCOL.md     Full BLE GATT & HLV protocol reference
```

Key battery and stability choices:
- **Zero app-side BLE scanning:** Pairing uses the system `CompanionDeviceManager` picker; reconnecting uses `BluetoothGattConnectionSettings.Builder().setAutoConnectEnabled(true)`, offloading advertisement watching to the Bluetooth controller.
- **No permanent foreground service:** `PresenceService` (`CompanionDeviceService`) keeps the process alive only while the tracker is connected.
- **Fallback re-arm only while away:** Android drops pending `autoConnect` requests if it kills a background process, and Android's CDM presence scan can miss Chipolo's slow settled advertisements. `ReconnectSchedule` schedules a batched 15-minute `JobScheduler` re-arm **only when disconnected**, and cancels it immediately upon connect.
- **Exponential backoff & rejected-key stop:** Rapidly flapping edge-of-range links back off from immediate → 1 s → 2 s → … → 5 min (`Backoff`). If the tracker rejects the key, background retries halt completely until you open the app.
- **Tracker-side power savings:** Writes Chipolo's `550 ms` connection interval (`0x01B8`) and sets `doubleClickDisable` (`0x80`) when *Double-press to ring this phone* is switched off.

---

## Build & Test

Requires **JDK 17+** and the **Android 17 (API 37)** SDK.

```sh
# Build minified release APK, run Android Lint (warnings as errors), and run all unit tests
./gradlew assembleRelease lintRelease :protocol:test :app:testDebugUnitTest

# Run standalone Python key-helper unit tests
python3 -m unittest discover -s tools -p 'test_*.py' -v
```

To try the app without hardware, start an Android 17 emulator and run a simulated tracker next to it (needs [uv](https://docs.astral.sh/uv/)). It can go out of range, be double-pressed, or belong to another app; see `--help`.

```sh
uv run tools/fake_tracker.py
echo away | nc -w1 localhost 9870
```

The release APK is written to `app/build/outputs/apk/release/app-release.apk`.

> **Note:** Release builds currently use the debug signing config for personal sideloading. Configure your own keystore in [`app/build.gradle.kts`](app/build.gradle.kts) before public distribution.

---

## License

[MIT](LICENSE)
