# AirBridge Protocol v1 (draft)

Status: **draft**. Sections marked `TBD` are intentionally unfinished. Update the
"Decisions log" (section 13) whenever you change something.

---

## 1. Overview

AirBridge sends files between a Mac and an Android phone with no shared Wi-Fi
network and no internet.

- **Bluetooth Low Energy (BLE)** is the *control channel*: discovery, offer/accept,
  key exchange and Wi-Fi credentials. No file data ever goes over BLE.
- A **temporary Wi-Fi network hosted by the phone** (Android `LocalOnlyHotspot`) is the
  *data channel*. The Mac joins it, connects over TCP, and the file is streamed
  encrypted.
- The **phone always hosts the Wi-Fi link**, because macOS apps cannot create one.
  The direction of the file (Mac to phone or phone to Mac) only decides who sends
  data over the TCP socket.
- Everything is **encrypted and requires explicit acceptance** by the receiver
  before any network switch happens.

```
 Mac (BLE peripheral, TCP client)             Phone (BLE central, hotspot host, TCP server)
   |                                              |
   |<------------ BLE connect ------------------- |   discovery
   |<-------------------- HELLO ----------------->|   exchange public keys
   |<------ OFFER (from the sender) --------------|   file name + size
   |  both screens show the same 6-digit code     |
   |-------- ACCEPT (from the receiver) --------->|
   |                                              |-- starts LocalOnlyHotspot
   |<-------- LINK_READY (sealed credentials) ----|
   |-- joins hotspot ---------------------------->|
   |==== TCP connect, AUTH, DATA..., END, RESULT ====|
   |-------------------- DONE ------------------>|
   |-- restores previous Wi-Fi                    |-- stops hotspot
```

---

## 2. Terminology

| Term | Meaning |
|---|---|
| Mac / Phone | The two devices. Roles below are fixed by device type. |
| Sender / Receiver | Who sends / receives the file. Independent of device type. |
| Session | One file transfer, from OFFER to cleanup. Identified by `session_id`. |
| Connection | One BLE connection. Can carry several sessions one after another. |
| Control channel | BLE GATT. |
| Data channel | TCP over the phone's temporary hotspot. |

**Fixed roles**

| | Mac | Phone |
|---|---|---|
| BLE | Peripheral (advertises, hosts GATT server) | Central (scans, connects) |
| Wi-Fi | Joins the hotspot | Hosts the hotspot |
| TCP | Client (connects) | Server (listens) |

---

## 3. BLE

### 3.1 Service and characteristics

UUIDs below were generated for this project. Keep them identical in both apps.

| Name | UUID | Properties | Direction |
|---|---|---|---|
| Service | `2404E667-EF4A-494D-9C62-45DE662E15DC` | n/a | n/a |
| Control In | `FC77AB21-A670-445B-A584-5F7B4687145D` | Write (with response) | Phone → Mac |
| Control Out | `7A0783EE-0089-4B4D-889A-BBA43330B3E4` | Notify | Mac → Phone |

The phone must enable notifications on **Control Out** right after connecting
and before sending anything.

### 3.2 Advertising

- The Mac advertises the **service UUID** only. It does not put its name or any
  identity in the advertisement, to avoid leaking who is nearby.
- Device name and ID are sent in `HELLO` after connecting.
- Advertising runs continuously while the Mac app is running, at a low-power
  interval (about 1 second). It is **not paused** during a session, but a new
  connection is refused while one is active (see 3.5).

### 3.3 Scanning and connecting (phone)

- The phone's foreground service scans with a **service UUID filter** in
  low-power mode.
- When the Mac is seen, the phone **does not connect automatically**. It connects
  when the user wants to send a file, or when the Mac sends a connection request
  (TBD for v1: simplest is that the phone connects only on user action, and
  Mac to phone sending uses the phone's foreground service holding a connection).
- Decision for v1: **the phone connects as soon as it sees the Mac and keeps the
  connection while the Mac is in range**, so either side can send at any time.
  Reconnect with backoff (1 s, 2 s, 4 s, max 30 s) if it drops.

### 3.4 MTU

- The phone requests an ATT MTU of **247** after connecting.
- The Mac uses the largest write length CoreBluetooth reports.
- If negotiation fails, assume the BLE minimum: MTU 23, which gives
  **18 bytes of payload per chunk** (23 − 3 ATT header − 2 AirBridge header).
- Chunk payload size = `min(negotiated_mtu − 3, 512) − 2`.

### 3.5 One session at a time

Only one session may be active per Mac. If an `OFFER` arrives while a session is
active, reply with `ERROR` code `BUSY`.

### 3.6 Framing and chunking

A message is encoded as UTF-8 JSON (section 4), then split into chunks. Every BLE
write or notification carries:

```
byte 0   flags      bit0 = FIRST, bit1 = LAST   (a single-chunk message has both set = 0x03)
byte 1   msg_id     0..255, increments per message, wraps; same for all chunks of a message
byte 2.. payload    slice of the JSON bytes
```

Reassembly rules:

- Start a buffer when a chunk with FIRST arrives; append payloads in order; deliver the
  message when LAST arrives.
- A chunk with a different `msg_id` than the one in progress, or an unexpected FIRST,
  discards the buffer and starts over.
- If no new chunk arrives for **3 seconds**, discard the buffer.
- Maximum reassembled message size: **4096 bytes**. Larger is an error.

---

## 4. Messages

### 4.1 Encoding

- UTF-8 JSON object per message.
- Field `"t"` is the message type. Field `"v"` is the protocol version (integer, `1`).
- **Unknown fields must be ignored** (so later versions can add fields).
- Binary values (keys, nonces, sealed data) are **Base64** (standard alphabet, with padding).
- `session_id`: 16 random bytes, **lowercase hex** (32 chars). Created by the sender.

### 4.2 Message table

| `t` | Sent by | Fields | Valid in state |
|---|---|---|---|
| `hello` | both | `v`, `device_id`, `name`, `platform`, `pub` | CONNECTED |
| `offer` | sender | `session_id`, `file_name`, `file_size`, `mime` (optional) | READY |
| `accept` | receiver | `session_id` | OFFERED |
| `reject` | receiver | `session_id`, `reason` | OFFERED |
| `link_ready` | phone | `session_id`, `sealed` | ACCEPTED |
| `done` | both | `session_id`, `status` | TRANSFERRING, CLEANUP |
| `error` | both | `session_id` (optional), `code`, `msg` | any |

Field notes:

- `device_id`: random UUID created on first launch and stored. Not secret.
- `name`: human-readable name to show in the UI (for example "Aditya's MacBook").
- `platform`: `"macos"` or `"android"`.
- `pub`: ephemeral P-256 public key, **uncompressed X9.63 form (65 bytes)**, Base64.
  A new key pair is generated for every BLE connection.
- `file_size`: bytes, integer.
- `status` in `done`: `"ok"` or `"failed"`.
- `reason` in `reject`: `"declined"`, `"no_space"`, `"timeout"`.

### 4.3 Examples

```json
{"t":"hello","v":1,"device_id":"3f1c9e5a-2b7d-4a8e-9c10-5d6e7f8a9b0c",
 "name":"Aditya's MacBook","platform":"macos","pub":"BGh...(88 chars)"}
```

```json
{"t":"offer","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41",
 "file_name":"holiday.mp4","file_size":734003200,"mime":"video/mp4"}
```

```json
{"t":"accept","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41"}
```

```json
{"t":"reject","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41","reason":"declined"}
```

`link_ready` carries the Wi-Fi credentials **sealed** (encrypted) with the session
control key (section 9.2):

```json
{"t":"link_ready","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41",
 "sealed":"<Base64 of nonce(12) || ciphertext || tag(16)>"}
```

Plaintext inside `sealed` (JSON, before encryption):

```json
{"ssid":"DIRECT-xx-Phone","password":"k9s2...","port":47213,"host":"192.168.49.1"}
```

- `port` is chosen by the phone (any free port) for each session.
- `host` is a hint. If it is missing or unreachable, the Mac uses its default
  gateway address after joining.

```json
{"t":"done","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41","status":"ok"}
```

```json
{"t":"error","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41","code":"JOIN_FAILED",
 "msg":"Mac could not join the hotspot"}
```

---

## 5. State machine

Both apps run the same machine. "Peer" means the other device.

### 5.1 States

| State | Meaning |
|---|---|
| `IDLE` | Not connected over BLE. Mac advertises, phone scans. |
| `CONNECTED` | BLE connected, waiting for `hello`. |
| `READY` | `hello` exchanged, shared secret derived. No session active. |
| `OFFERED` | An `offer` has been sent or received, waiting for `accept`/`reject`. |
| `ACCEPTED` | Receiver accepted. Waiting for the link to come up. |
| `LINK_STARTING` | Phone starting the hotspot, or Mac joining it. |
| `LINK_UP` | Both on the hotspot, TCP connecting and authenticating. |
| `TRANSFERRING` | File data flowing. |
| `CLEANUP` | Tearing down the link and restoring Wi-Fi. Always runs before leaving a session. |

### 5.2 Transitions

| From | Event | To | Action |
|---|---|---|---|
| `IDLE` | BLE connected | `CONNECTED` | send `hello` |
| `CONNECTED` | `hello` received | `READY` | derive shared secret |
| `READY` | user picks a file | `OFFERED` | send `offer`, show code |
| `READY` | `offer` received | `OFFERED` | show prompt + code |
| `OFFERED` | user accepts (receiver) | `ACCEPTED` | send `accept` |
| `OFFERED` | `accept` received (sender) | `ACCEPTED` | n/a |
| `OFFERED` | `reject` / timeout / cancel | `READY` | notify user |
| `ACCEPTED` | (phone) always | `LINK_STARTING` | start hotspot |
| `LINK_STARTING` | (phone) hotspot started | `LINK_STARTING` | send `link_ready` |
| `LINK_STARTING` | (Mac) `link_ready` received | `LINK_STARTING` | decrypt, join Wi-Fi |
| `LINK_STARTING` | (Mac) joined | `LINK_UP` | open TCP |
| `LINK_STARTING` | (phone) TCP client connected | `LINK_UP` | n/a |
| `LINK_UP` | AUTH frames verified both ways | `TRANSFERRING` | start streaming |
| `TRANSFERRING` | `END` + `RESULT` ok | `CLEANUP` | send `done` |
| any session state | `error`, timeout, cancel, BLE drop | `CLEANUP` | n/a |
| `CLEANUP` | link torn down | `READY` (BLE up) or `IDLE` (BLE gone) | n/a |

### 5.3 Unexpected messages

- A message not valid in the current state: reply `error` with code
  `BAD_STATE`, and ignore the message. Do **not** change state.
- `hello` with an unsupported `v`: reply `error` `VERSION_MISMATCH` and disconnect.
- Messages with a `session_id` that doesn't match the active session: ignore.

---

## 6. Session flow

Numbered, in order. "S" is the sender and "R" is the receiver (either device).

### Phase 1: Discovery (always running)

1. Mac advertises the service UUID.
2. Phone's foreground service scans, sees the Mac, connects, enables notifications
   on Control Out.
3. Both send `hello`. Each derives the shared secret from the other's `pub`
   (section 9.1). State becomes `READY`.

### Phase 2: Offer

4. S: user picks a file. S generates `session_id`, sends `offer`.
5. Both devices display the **6-digit verification code** (section 9.3).
6. R shows: "<S name> wants to send <file_name> (<size>). Code: 123 456. Accept?"
7. The user compares the codes. R sends `accept` or `reject`.
   - If the codes **don't match**, the user must reject. (Possible interception.)
8. Timeout: if there is no reply within 30 s, S cancels (`reject` with reason `timeout`).

### Phase 3: Link setup

9. Phone starts `LocalOnlyHotspot`, reads SSID and password.
10. Phone picks a free TCP port, opens the TCP server, and sends `link_ready`
    (sealed credentials).
11. Mac decrypts, scans for the SSID, joins using the password.
    The Mac **remembers its current network first** so it can restore it later.
12. Mac resolves the host (`host` hint, or default gateway) and opens TCP to
    `host:port`.

### Phase 4: Transfer

13. Both sides send an `AUTH` frame (section 8). Each verifies the other's.
14. S streams `DATA` frames, then an `END` frame containing the SHA-256 of the file.
15. R checks the hash, writes the file to its receive folder, replies `RESULT`.

### Phase 5: Cleanup

16. Both send `done` over BLE (or TCP result if BLE is gone).
17. Phone stops the hotspot and closes the server.
18. Mac drops the temporary network and **rejoins the previous Wi-Fi**.
19. Both return to `READY`.

**Hard rule:** every exit path, including errors, timeouts and cancellation, goes
through `CLEANUP`. A failure must never leave the Mac off its normal Wi-Fi or the
hotspot running.

---

## 7. Wi-Fi link

- The phone starts `LocalOnlyHotspot`. The band is chosen by the phone and is not
  controllable (see decisions log: measure 5 GHz vs 2.4 GHz on your phone).
- The Mac stores the current network (SSID) before joining, and restores it in
  `CLEANUP`.
- Mac join timeout: **15 s**. Hotspot start timeout: **10 s**.
- If the Mac's Wi-Fi was off before the session, `CLEANUP` returns it to off.
- TBD: behavior when the Mac is connected to Ethernet (it can stay online during
  the transfer). The Mac app should detect this and show a different message.

---

## 8. Data transfer (TCP)

- The **phone listens**, the **Mac connects**. The port is announced in `link_ready`.
- Everything on the TCP stream is encrypted with AES-256-GCM (section 9.2).

### 8.1 Frame format

```
4 bytes   length N       big-endian, length of (ciphertext || tag)
N bytes   ciphertext || 16-byte GCM tag
```

The AEAD nonce is built from the direction and a per-direction frame counter
(section 9.2), so it is **not sent**. Frames must arrive in order.

Plaintext inside each frame:

```
byte 0    type
byte 1..  body
```

| Type | Name | Body |
|---|---|---|
| `0x01` | AUTH | `session_id` (16 raw bytes) |
| `0x02` | DATA | file bytes (max **65536** bytes per frame) |
| `0x03` | END | SHA-256 of the whole file (32 bytes) |
| `0x04` | RESULT | `0x00` = ok, `0x01` = hash mismatch, `0x02` = write error |
| `0x05` | ABORT | optional UTF-8 reason |

### 8.2 Order

1. Both sides send `AUTH` first. Success means the frame decrypts correctly **and**
   the `session_id` matches. Otherwise close the connection.
2. Sender sends `DATA` frames, then `END`.
3. Receiver verifies the hash and sends `RESULT`.
4. Either side may send `ABORT` at any time.

### 8.3 Limits

- Resume and retry are **out of scope for v1**. A failed transfer starts over.
- Maximum file size: TBD (use 64-bit sizes everywhere).

---

## 9. Security

### 9.1 Key exchange

- Each BLE connection: generate an ephemeral **P-256** key pair.
- Public keys are exchanged in `hello` (`pub`, X9.63 uncompressed).
- Shared secret `Z` = ECDH(own private key, peer public key).

### 9.2 Key derivation and encryption

Per session, derive with **HKDF-SHA256**:

```
salt = session_id (16 raw bytes)
IKM  = Z

k_ctrl   = HKDF(IKM, salt, info="airbridge v1 control", 32 bytes)   // seals link_ready
k_data   = HKDF(IKM, salt, info="airbridge v1 data",    32 bytes)   // TCP frames
code_key = HKDF(IKM, salt, info="airbridge v1 verify",  32 bytes)   // verification code
```

- Cipher: **AES-256-GCM**, 16-byte tag, no additional data in v1.
- `link_ready.sealed` = `nonce(12 random bytes) || ciphertext || tag`, using `k_ctrl`.
  The hotspot password is therefore never sent in clear over BLE.
- TCP frame nonce (12 bytes): `direction(4 bytes) || counter(8 bytes)`, big-endian.
  - `direction = 0x00000000` for Mac → Phone, `0x00000001` for Phone → Mac.
  - `counter` starts at 0 for each direction and increases by 1 per frame.
- **Never reuse a nonce with the same key.** A new session gets a new key
  (different `session_id`), so counters restart safely.

### 9.3 Verification code

```
code = (first 4 bytes of code_key, big-endian unsigned) mod 1,000,000
```

Shown as 6 digits with leading zeros, split like `123 456`. Both devices must show
the same code. A mismatch means someone may be intercepting the BLE exchange, and the
receiver must reject.

> The key exchange is unauthenticated, so this code is the **only** protection against
> a man-in-the-middle. It must be shown **before** `accept`, and `link_ready` must
> never be sent before the receiver accepts.

### 9.4 Integrity

SHA-256 of the whole file, carried in the `END` frame. The receiver compares it with
its own computation.

### 9.5 Rules

- The receiver must explicitly accept every offer. No auto-accept in v1.
- Sanitize `file_name`: strip any path separators and control characters, and never
  overwrite an existing file (add a numeric suffix).
- Don't save or log hotspot passwords, keys or full file names in production builds.

### 9.6 Out of scope for v1

Trusted-device pairing, replay protection across sessions, protection from a
malicious but accepted sender, and resistance to BLE denial of service.

---

## 10. Timeouts and errors

| Situation | Timeout | Action |
|---|---|---|
| `hello` after BLE connect | 5 s | disconnect |
| `accept`/`reject` after `offer` | 30 s | cancel session |
| Hotspot start (phone) | 10 s | `error` `HOTSPOT_FAILED` |
| `link_ready` after `accept` | 15 s | `error` `LINK_TIMEOUT` |
| Mac joins hotspot | 15 s | `error` `JOIN_FAILED` |
| TCP connect | 10 s | `error` `TCP_FAILED` |
| AUTH exchange | 5 s | close TCP, `error` `AUTH_FAILED` |
| No data during transfer | 20 s | abort |
| Incomplete BLE message | 3 s | discard buffer |

Error codes:

| Code | Meaning |
|---|---|
| `BAD_STATE` | Message not valid in the current state |
| `VERSION_MISMATCH` | Unsupported protocol version |
| `BUSY` | A session is already active |
| `HOTSPOT_FAILED` | Phone could not start the hotspot |
| `LINK_TIMEOUT` | Link was not ready in time |
| `JOIN_FAILED` | Mac could not join the hotspot |
| `TCP_FAILED` | TCP connection failed |
| `AUTH_FAILED` | AUTH frame did not verify |
| `HASH_MISMATCH` | File hash didn't match |
| `NO_SPACE` | Receiver out of storage |
| `CANCELLED` | User cancelled |
| `INTERNAL` | Anything else |

Every error goes through `CLEANUP`.

---

## 11. Versioning

- `v` field in `hello`. Current: `1`.
- If versions differ: reply `error` `VERSION_MISMATCH` and show "Update the other app".
- Adding optional fields to messages doesn't need a version bump (unknown fields are ignored).
- Changing key derivation, framing or required fields **does** need a bump.

---

## 12. Test vectors

TBD. Once both apps do ECDH and HKDF, generate these from one implementation and
make the other reproduce them exactly:

- A fixed P-256 key pair for each side, the shared secret `Z`
- `session_id`, derived `k_ctrl`, `k_data`, `code_key` and the 6-digit code
- One TCP frame: plaintext, nonce, ciphertext, tag

---

## 13. Decisions log

| Date | Decision | Why |
|---|---|---|
| (today) | JSON over BLE instead of CBOR | Easy to read in logs while debugging; messages are small. Switch later if size matters. |
| (today) | P-256 instead of X25519 | Supported on every Android version and in CryptoKit with no extra libraries. |
| (today) | Phone hosts hotspot, always | macOS cannot create a hotspot from an app. |
| (today) | Verification code before accept | Key exchange is unauthenticated, so the user must be able to detect interception. |
| (today) | Credentials sealed with `k_ctrl` | BLE can be sniffed, and the hotspot password must not be readable there. |

Open questions:

- Does `LocalOnlyHotspot` on your phone use 5 GHz? (Test it before building further.)
- Should the phone stay connected to the Mac all the time, or connect only when needed? (Battery trade-off, see 3.3.)
- Behavior when the Mac is on Ethernet (section 7).