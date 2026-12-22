# FOCASE recorder Bluetooth protocol

How the FOCASE family of clip-on call recorders talks over Bluetooth LE. Worked out for interoperability, so that
owners can use their own recorder with their own software. This project is not affiliated with or endorsed by FOCASE.

**Confirmed on real hardware:** the `S100525` (family sz2, firmware 3.0.0). The other families are
implemented and tested only against a simulated recorder. If you own one, an issue with your Bluetooth log
(Settings › Call recorder › Bluetooth log) is very welcome. Look through it first: it lists the times of your recordings.

## 1. Which device do I have? (decided by the advertised BLE name)

| Name prefix (spaces → `_`) | Family | Audio on device | Bytes/sec |
|---|---|---|---|
| `X100524` | ats | ASC (Actions codec) | 4100 |
| `Voice_Recorder` / `VC_…` | ats | ASC? (32000 B/s looks like raw PCM, unclear) | 32000 |
| `S100524`, `SmartLink_BLE` | sz | raw Opus | 2000 |
| `S100525` | sz2 | raw Opus | 2000 |
| `FOCASE` | esp32 | AMR | n/a |

The official app scans with no UUID filter and matches names. Connect: try the ESP32 layout, else the ATS layout; request MTU 512.

## 2. GATT layout

**ats / sz / sz2** (match UUID string chars `[2:8]`; `11…` for ats/sz, `00…` for sz2)

| UUID slice | Role |
|---|---|
| `x1200a` | service |
| `x1202a` | write: all commands (the official app writes without response) |
| `x1203a` | notify: command replies ("protocol") |
| `x1204a` | notify: recording file bytes ("offline") |
| `x1201a` | notify: "online", probably live audio; the official app ignores it (ats/sz only) |

**esp32**: service `…ff01…`, one characteristic `…aa01…` for write + notify (the official app writes with response).

OTA only (ignore): `e49a25e0/e49a25f8/e49a28e1-f69a-11e8-8eb2-f2801f1b9fd1`.
Writes longer than 100 bytes are split into 100-byte packets with 6 ms gaps.

## 3. Framing

- **ats/sz/sz2 request:** `55 AA <len> <cmd> <payload>`, len = 1 + payload length.
- **ats/sz/sz2 reply:** `AA 55 <len> <cmd> <payload>` (header reversed). The official app dispatches on (len, cmd).
- **esp32 request and reply:** `6A A6 FC <cmd> <payload>`.
- Multi-byte integers are big-endian. Time and names are ASCII.

## 4. Commands, ats / sz / sz2 (the main path)

| Request | Purpose | Reply |
|---|---|---|
| `55 AA 01 05` | list recordings | one `AA 55 13 05 <name 14 B ASCII> <size u32>` per file, then `AA 55 01 06` (or any `AA 55 xx FE`) |
| `55 AA 13 07 <name 14 B> <offset u32>` | download a file from offset (resume = local size) | `AA 55 13 07 … <total u32 at end>`, then raw bytes on `x1204a`, then `AA 55 01 09` = done; `AA 55 01 FD` = not found |
| `55 AA 01 08` | cancel transfer | `AA 55 01 08` |
| `55 AA 0F 0A <name 14 B>` | **delete** a file | `AA 55 01 0A` ok / `AA 55 01 FC` fail |
| `55 AA 0F 02 <yyyyMMddHHmmss ASCII>` | set device clock | none |
| `55 AA 01 0E` | battery | `AA 55 02 0E <pct>` |
| `55 AA 01 12` | firmware | `AA 55 06 12 <ascii>` (the official app drops 2 trailing bytes) |
| `55 AA 01 0B` | storage | `AA 55 03 0C <free>` and `AA 55 03 0D <total>` (÷1024 → GB) |
| `55 AA 01 1C` | read password | `AA 55 xx 22 <6 ASCII digits>` (sent in clear) |
| `55 AA 0F 1B <new pw, zero-padded to 14>` | set password | `AA 55 01 21` |
| `55 AA 01 1E` / `55 AA 02 1A <0/1>` | read / set "USB permission" (USB disk access) | `AA 55 02 24 <0/1>` / `AA 55 01 20` |
| `55 AA 01 31` / `55 AA 02 30 <0/1>` | recording light read / set | `AA 55 02 31 …` / `AA 55 02 30` |
| `55 AA 01 33` / `55 AA 02 32 <0/1>` | voice activation read / set | `AA 55 02 33 …` / `AA 55 02 32` |
| `55 AA 01 1D` | **factory reset: wipes all recordings** | `AA 55 01 23` |

The **name** is the 14 raw bytes from the list entry; send them back unchanged. The official app strips and re-adds a prefix (`"01_20"` for ats, `"20"` for sz/sz2). On sz the name is `yyyyMMddHHmmss`.
**Password:** the default is `888888`. On this family the official app never sends the password before other commands; the check is only an app screen.
**Vendor connect sequence:** read password → firmware → storage → battery → set time → USB mode → (sz2: light, voice) → list. Gaps are 50–100 ms.

## 5. Download details (ats/sz/sz2)

- Data notifications have **no header, sequence number or CRC**: append every byte.
- Inactivity timeout is 2 s. On timeout, re-send `13 07` with the current offset (the official app does this at most 4 times). This is also how resume works.
- The official app cancels (`01 08`) when it goes to the background.
- Decoding:
  - **sz/sz2**: fixed 40-byte raw Opus packets, 16 kHz mono, 20 ms each → libopus `opus_decoder_create(16000, 1)`.
  - **ats**: 82-byte ASC frames `5B 50 <80 B>`, 16 kHz mono, 32 kbps. ASC is a proprietary codec with no open decoder.
  - Output: WAV, 16 kHz, mono, 16-bit.
- Duration sanity check: `size / bytesPerSec`. The official app re-downloads once if the WAV is more than 10 % off.

## 6. ESP32 (`FOCASE` name), brief

- `FC 01 01F4 <delay u16, 0005> <password 6 B>`: login + info + list header. Reply byte [4]=1 means password OK; [6] battery; [7..10] storage; then firmware; then file count and package count (u16).
- `FC 02 01F4 <delay> <pw> <≤20 package indices u16>`: list pages. The joined text is a comma-separated list of `yyMMddhhmmss` + 5-digit duration.
- `FC 03 01 01F4 <delay> <name>` starts a download. `FC 03 02 01F4 <delay> <nameLen> <name> <≤20 packet idx u16>` requests packets. Packets arrive as `FC 03 02 <idx u16> <data>`; a batch ends with `03 03 01`.
- Other commands: `FC 04 "/"+title+dur5` delete; `FC 05 <old6><new6>` set password; `FC 06 01` reset; `FC 07 <yyyyMMddHHmm>` set time.
- Audio is AMR; it is quiet, so raise the volume (about 6×).

## 7. The S100525 on real hardware

- GATT: the recorder service and characteristics are **16-bit** UUIDs. Service `200a`; `202a` write and
  write-without-response; `203a` notify (replies); `204a` read and notify (file bytes). There is no `201a` channel.
- Replies carry no trailing bytes, and list entries come one per notification.
- Setting the clock is answered with `AA 55 01 02`.
- Storage replies carry 3 bytes, in MB.
- Audio is about 2,000 bytes per second, raw Opus, and decodes with Apple's own Opus decoder.
- **It turns Bluetooth off while it records.** The recorder closes the connection itself the second a recording starts
  and comes back about a second after it stops. There is no "recording now" message and no command to start one.
- An idle connection can time out after a few minutes and come back later.

## 8. Still unknown

1. The other families on real hardware: full UUIDs, name formats, whether replies are packed.
2. What the `x1201a` channel carries on ats and sz.
3. Whether USB permission ON gives plain USB-disk access.
4. ASC decoding (ats family). There is no open decoder, so Callfolio keeps those files as they are and says so.

## 9. Where it lives in the code

The iPhone app has it in `ios/Callfolio/Recorder/`, the Android app in `android/app/src/main/java/app/callfolio/recorder/`.

| What | iPhone | Android |
|---|---|---|
| Names, frames, parsers. Factory reset, password and settings commands are left out on purpose, and a test checks that none is ever sent | `RecorderProtocol.swift` | `RecorderProtocol.kt` |
| Bluetooth, with background reconnect | `BLELink.swift` | `BleLink.kt`, `Gatt.kt` |
| List, download with resume, delete, clock, info | `RecorderClient.swift` | `RecorderClient.kt` |
| Recognises the audio by its bytes. Opus and AMR can be played | `RecorderAudio.swift` | `RecorderAudio.kt`, `OggOpus.kt` |
| Pairing, sync, and deletion from the recorder: off until the user turns it on, and then only recordings Callfolio has saved, after the keep period, once a download from that recorder has been verified | `RecorderSync.swift` | `RecorderCore.kt`, `RecorderSync.kt` |
| Plays the recorder's side, for tests | `FakeRecorder.swift` | `FakeRecorder.kt` |

`ios/tools/fake-recorder.sh` runs the simulated recorder on a Mac over real Bluetooth, so you can work on this without owning the hardware.
