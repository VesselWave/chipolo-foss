# Chipolo ONE BLE Protocol (V3 & V4)

Protocol notes verified against `chipolo.net.v3` (5.14.1) and tested against a real Chipolo ONE (Protocol V4) tracker.

## Advertising & GATT Endpoints

Chipolo ONE trackers advertise 16-bit service UUID **`0xFE65`** (alongside **`0xFE33`** service data) using a **random Bluetooth LE address**. Reconnecting to a stored address requires preserving its `addressType` (`BluetoothAdapter.getRemoteLeDevice(address, addressType)`); connecting as a public address always fails.

All GATT characteristics use the Bluetooth Base UUID (`0000xxxx-0000-1000-8000-00805f9b34fb`):

| Endpoint | 16-bit UUID | Access | Role |
| --- | --- | --- | --- |
| `STATUS` | `0xFFF0` | Read / Write / Notify | Protocol version read, status notifications, unpair / drop commands |
| `AUTH` | `0xFFE0` | Read / Write | 4-byte challenge read, HLV auth commands |
| `CONTROL` | `0xFFE1` | Write / Notify | HLV attribute writes (sound, options, interval, read requests) and telemetry notifications |

## HLV Framing

Auth and control messages are sequences of **Handle–Length–Value (HLV)** records:

```text
+--------+--------+------------------+
| handle | length | value (N bytes)  |
| 1 byte | 1 byte | length bytes     |
+--------+--------+------------------+
```

Multiple HLV records can be concatenated into a single write or notification. Notifications may be truncated at the BLE packet boundary; complete leading records are decoded and trailing truncated bytes are ignored without dropping the link.

## Handshake & Authentication

1. **Read protocol version:** read `STATUS` (`0xFFF0`). Single byte: `0x03` (V3) or `0x04` (V4).
2. **Subscribe to `STATUS` (`0xFFF0`)** and wait for `0x01` (`CONNECTED`) or `0x02` (`CONNECTED_RESET`).
3. **Subscribe to `CONTROL` (`0xFFE1`)**.
4. **Read 4-byte challenge** `c[0..3]` from `AUTH` (`0xFFE0`).
5. **Compute 6-byte response** from the 16-byte key `k[0..15]`:
   - **Protocol V3:**
     ```text
     r[0] = c[0] ^ k[3]
     r[1] = c[1]
     r[2] = c[2] ^ k[11] ^ k[4]
     r[3] = c[3] ^ k[5]
     r[4] = k[13] ^ k[6]
     r[5] = k[7]
     ```
   - **Protocol V4:** compute standard IEEE CRC-32 of `k[0..15]`, take its 4 bytes little-endian as `h[0..3]`:
     ```text
     r[0] = c[0] ^ h[0]
     r[1] = h[0] ^ c[1] ^ h[3]
     r[2] = c[2] ^ h[1] ^ c[1]
     r[3] = h[1] ^ c[3]
     r[4] = h[3] ^ h[2]
     r[5] = h[2] ^ c[3]
     ```
6. **Write response** to `AUTH` (`0xFFE0`): HLV handle `0x02`, length `6`, value `r[0..5]`.
7. **Await status** on `STATUS` (`0xFFF0`):

| Status | Meaning |
| --- | --- |
| `0x01` | Connected (already paired) |
| `0x02` | Connected (reset / no key) |
| `0x03` | Reconnect passkey accepted |
| `0x04` | Passkey accepted |
| `0x05` | Waiting for key (V3 only) |
| `0x06` | Paired (V3 only) |
| `0x07` | Waiting for double-press confirmation (V3 owner override) |
| `0x08` | Owner changed (V3 only) |
| `0x10` | Sound ended |
| `0x11` | Continuous sound started |
| `0xE0` | Reconnect passkey failed |
| `0xE1` | Key rejected |
| `0xE2` | Tracker locked to current owner |
| `0xE5` | Owner override double-press timed out |

### Key Provisioning: V3 vs V4

- **Protocol V3 (`acceptsNewKey = true`):**
  - If status is `0x05` (reset), write HLV handle `0x03` (`STORE_KEY`) with a newly generated 16-byte key and wait for `0x06`.
  - If status is `0xE1` (owned by another app), write HLV handle `0x04` (`CHANGE_OWNER`) with the new 16-byte key, prompt the user to double-press the tracker, and wait for `0x08` / `0x06`.
- **Protocol V4 (`acceptsNewKey = false`):**
  - Every V4 unit is flashed at the factory with a unique 16-byte **`factorySecret`** stored on Chipolo's servers (keyed by MAC / serial).
  - Protocol V4 has **no** `STORE_KEY` (`0x03`) or `CHANGE_OWNER` (`0x04`) commands. Even a brand-new or factory-reset V4 unit requires its `factorySecret` once from Chipolo's API before BLE auth can succeed.
  - Because `factorySecret` is fixed on the hardware, unpairing the tracker from Chipolo's app does not change it; once you save that 32-hex key, the tracker works completely offline forever.

## Post-Auth Configuration & Controls (`0xFFE1`)

After authentication succeeds, the client writes options and connection interval, then requests tracker metadata:

| Handle | Direction | Format / Values |
| --- | --- | --- |
| `0x05` | Write / Notify | **Sound / Button.** Write `0x05` (loud ring) or `0x00` (stop). Notify indicates a tracker double-press (debounced across 300 ms repeats). |
| `0x07` | Notify | **Battery reading.** Unsigned byte; valid readings are `1..254` (`0` and `255` are ignored as unmeasured/invalid). |
| `0x08` | Write | **Options bitmask.** `0x04` = enable double-press (`shakeAndFindEnable`), `0x80` = disable double-press (`doubleClickDisable`), `0x20` = selfie mode. |
| `0x09` | Write | **Connection interval.** 2 bytes little-endian in `1.25 ms` units. `0xB8 0x01` = `440 × 1.25 ms` = `550 ms` (matches the official app). |
| `0x0A` | Notify | **Firmware version** (UTF-8 string). |
| `0x0B` | Notify | **Hardware revision** (UTF-8 string, e.g. `D10`). |
| `0xFF` | Write | **Read request.** Value is a list of attribute handles to read back (e.g. `0x0A, 0x0B, 0x07`). |

## Disconnect / Release Commands (`0xFFF0`)

| Byte | Role |
| --- | --- |
| `0xFE` | V3 unpair — clears the stored key on V3 trackers so any app can pair again. |
| `0xFA` | V4 unpair (used by the official app to reset connection state while keeping `factorySecret`). |
| `0xFF` | Clean disconnect (`dropConnection`) — used by One Finder when forgetting a V4 tracker. |

## Chipolo Account Key Lookup (`tools/fetch_key.py`)

To avoid granting `INTERNET` permission to the Android app, [tools/fetch_key.py](../tools/fetch_key.py) implements the minimal Chipolo v2 REST flow using only Python's standard library:

1. `POST https://api.chipolo.com/v2/auth/login/{chipolo|google|facebook}` with `Chipolo-Client-State: active`, `Chipolo-Client-Version: 0`, and `device.os = "and"`, `device.push_token = "0"`.
2. `GET https://api.chipolo.com/v2/user/{user_id}/state` with `Chipolo-Token: <token>` to read `chipolos[].secret`.
3. `GET https://api.chipolo.com/v2/user/{user_id}/logout` in a `finally` block to close the temporary session immediately.
