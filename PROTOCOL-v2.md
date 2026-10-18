# AirBridge Protocol v2

Status: **v2, with encryption**. Rewritten on 2026-10-18 to match what was actually built and to
add encryption. Section numbers are kept the same as v1 on purpose, because code comments refer to
them (3.6 framing, 8 frames, 9.5 rules, 10 timeouts).

Marks used below: **[IMPL]** = already built and tested before v2, **[NEW v2]** = introduced by
the encryption step, **[TEST]** = a test-only setting that should change before release.

---

## 0. What changed since v1

| Topic | v1 (first draft) | v2 (this document) |
|---|---|---|
| BLE roles | Mac advertises, phone scans | **Phone advertises and hosts GATT, Mac scans and connects** (the test Mac reported "BLE peripheral not supported") |
| Who speaks first on GATT | undefined | **The Mac**, right after it subscribes |
| Wi-Fi details message | `link_ready` | **`hotspot`**, and its contents are **encrypted** [NEW v2] |
| `done` message | planned | **not used**. Cleanup is driven by the TCP result and by timeouts |
| TCP port | fixed | **chosen by the phone for every session** |
| Hotspot type | LocalOnlyHotspot | **Wi-Fi Direct group asking for 5 GHz**, LocalOnlyHotspot as fallback |
| Hotspot name and password | fixed | **random for every session** |
| Mac joining Wi-Fi | CoreWLAN | **`networksetup` first**, CoreWLAN as fallback (CoreWLAN fails with `tmpErr` -3900 on the test Mac) |
| File data on TCP | plaintext | **AES-256-GCM encrypted frames** [NEW v2] |
| File integrity | size only | **size and SHA-256** [NEW v2] |
| Keys | placeholder `pub` | **real P-256 keys, 6-digit verification code** [NEW v2] |
| Protocol version in `hello` | 1 | **2**. A mismatch is refused |

---

## 1. Overview

AirBridge sends one file at a time between a **Mac** and an **Android phone**, in either direction,
with no shared Wi-Fi network and no internet.

- **Bluetooth Low Energy (BLE)** is the control channel: discovery, key exchange, offer and
  accept, and the Wi-Fi details. File data never goes over BLE.
- A **temporary Wi-Fi network hosted by the phone** is the data channel. The Mac joins it and
  connects over TCP.
- The **phone always hosts the Wi-Fi network**, whichever way the file goes, because macOS apps
  cannot create one.
- Everything on the data channel is **encrypted**. The receiver must **accept explicitly**, and
  both screens show a **6-digit code** that the user compares before accepting.

```
 Mac (BLE central, TCP client)                  Phone (BLE peripheral, hotspot host, TCP server)
   |  scan: sees the service UUID                  |  advertises the service UUID
   |------------- BLE connect -------------------->|
   |  subscribe to notifications                    |
   |------------- HELLO (pub) -------------------->|   the Mac speaks first
   |<------------ HELLO (pub) ----------------------|
   |        --- either side may now offer ---       |
   |<-- OFFER (session_id, name, size) -------------|   (or Mac -> phone)
   |  both derive keys and show the same code       |
   |------------- ACCEPT -------------------------->|
   |                                                |  open TCP port, start hotspot
   |<------------ HOTSPOT (sealed ssid, pw, port) --|
   |  join the hotspot, wait for an IP              |
   |================ TCP: AUTH, DATA..., END, RESULT ===============|
   |  restore normal Wi-Fi                          |  stop the hotspot
```

---

## 2. Terminology

| Term | Meaning |
|---|---|
| Mac / Phone | The two devices. Their technical roles are fixed (table below). |
| Sender / Receiver | Who sends and who receives the file. **Independent of device type.** The sender is whoever sent the OFFER. |
| Session | One file transfer, from OFFER to cleanup. Identified by `session_id`. |
| Connection | One BLE connection. It can carry several sessions, one after another. |
| Control channel | BLE GATT. |
| Data channel | TCP over the phone's temporary Wi-Fi network. |

| | Mac | Phone |
|---|---|---|
| BLE | **Central**: scans, connects, subscribes | **Peripheral**: advertises, hosts the GATT server |
| Wi-Fi | **Joins** the hotspot | **Hosts** the hotspot |
| TCP | **Client**: connects | **Server**: listens |

---

## 3. BLE

### 3.1 Service and characteristics **[IMPL]**

Names follow the **GATT server's** point of view (the phone).

| Name | UUID | Properties | Used for |
|---|---|---|---|
| Service | `2404E667-EF4A-494D-9C62-45DE662E15DC` | n/a | n/a |
| Control In | `FC77AB21-A670-445B-A584-5F7B4687145D` | Write (with response) | **Mac → phone** messages |
| Control Out | `7A0783EE-0089-4B4D-889A-BBA43330B3E4` | Notify (has the standard CCCD descriptor `00002902-...`) | **Phone → Mac** messages |

### 3.2 Advertising (phone) **[IMPL]**

- The phone advertises the **service UUID** in the main packet and its **device name in the scan
  response** (a 128-bit UUID leaves too little room for the name in the main packet).
- Connectable, no timeout. **[TEST]** `ADVERTISE_MODE_LOW_LATENCY`; the always-on version should use
  `LOW_POWER`.
- **[TEST]** The device name is visible to everyone nearby. It lets the Mac show a readable list.
  The privacy trade-off is an open question (section 13).

### 3.3 Scanning and connecting (Mac) **[IMPL]**

1. The Mac scans with a filter on the service UUID (duplicates allowed, so the signal strength updates).
2. It shows a **list** of phones. The user chooses one. **The Mac never connects automatically.**
3. After connecting it discovers the service and both characteristics, **subscribes** to Control Out,
   and only then sends `hello`. Until it subscribes, the phone cannot push anything.
4. BLE identifiers and addresses are **not** a device identity: Android rotates its address.
   Identity is the `device_id` in `hello`.

### 3.4 MTU **[IMPL]**

- macOS negotiates the MTU by itself. The phone learns it in `onMtuChanged` (default 23).
- Chunk payload = `min(MTU − 3, 512) − 2` bytes (3 = ATT header, 2 = AirBridge header). At MTU 23
  that is **18 bytes**, the worst case.
- **[TEST]** Both apps have a flag that forces 18-byte payloads (`FORCE_SMALL_CHUNKS` on Android,
  `forceSmallChunks` on the Mac) to exercise chunking. Set both to `false` for normal use. Every
  message needs fewer round trips then, which makes the offer, accept and Wi-Fi-details steps
  noticeably quicker.

### 3.5 One session at a time per connection **[IMPL]**

An OFFER that arrives while a session is active gets `error` code `BUSY`.

### 3.6 Framing and chunking **[IMPL]**

A message is UTF-8 JSON (section 4), split into chunks. Every write or notification is:

```
byte 0   flags     bit0 = FIRST, bit1 = LAST   (a single-chunk message is 0x03)
byte 1   msg_id    0..255, increments per message, wraps
byte 2.. payload   slice of the JSON bytes
```

- A chunk with FIRST starts a buffer. Chunks are appended in order. LAST completes the message.
- A chunk with a different `msg_id` than the one in progress, or an unexpected non-FIRST chunk,
  discards the buffer.
- If no chunk arrives for **3 s**, the buffer is discarded.
- Maximum reassembled message: **4096 bytes**.
- Writes (Mac) and notifications (phone) are sent **one chunk at a time**: the next chunk goes out
  only after the previous one is confirmed (`didWriteValueFor` on the Mac, `onNotificationSent` on
  the phone).

---

## 4. Messages

### 4.1 Encoding

- One UTF-8 JSON object per message. `"t"` is the type.
- **Unknown fields are ignored.**
- Binary values are **Base64** (standard alphabet, with padding).
- `session_id`: 16 random bytes as **32 lowercase hex characters**, created by the sender.

### 4.2 Message table

| `t` | Sent by | Fields | Valid when |
|---|---|---|---|
| `hello` | both (Mac first) | `v`, `device_id`, `name`, `platform`, `pub` | after the Mac subscribed |
| `offer` | sender | `session_id`, `file_name`, `file_size` | after `hello` was exchanged, no session active |
| `accept` | receiver | `session_id` | an offer is pending |
| `reject` | receiver, or sender (cancel) | `session_id`, `reason` | an offer is pending |
| `hotspot` | phone | `session_id`, `sealed` | the offer was accepted |
| `error` | both | `session_id`, `code`, `msg` | any time |

Field notes:

- `v`: protocol version, integer **`2`**.
- `device_id`: random UUID created at first launch and stored. Not secret.
- `name`: display name. `platform`: `"macos"` or `"android"`.
- `pub`: **ephemeral P-256 public key, 65 bytes, X9.63 uncompressed** (`0x04 || X || Y`), Base64.
  A new key pair is made for **every BLE connection** and kept for that connection (section 9.2).
- `file_name`: shown to the user. The receiver shortens it to 120 characters and sanitizes it (9.5).
- `file_size`: bytes, 64-bit integer.
- `reason` in `reject`: `"declined"` (the user said no), `"timeout"` (the sender gave up),
  `"cannot_save"` (the receiver cannot write to its Downloads folder).
- `sealed` in `hotspot`: Base64 of `nonce(12) || ciphertext || tag(16)` (section 9.6).

### 4.3 Examples

```json
{"t":"hello","v":2,"device_id":"3f1c9e5a-2b7d-4a8e-9c10-5d6e7f8a9b0c",
 "name":"MacBook Air","platform":"macos","pub":"BIY2vJwvMtJBuZgC+6uflzlQz9XVFiq1GdYzvgxphQqMgO4ZwVgZWvEHJOkCeg53COVpu5iZQdDclk8FVe/di8w="}
```
```json
{"t":"offer","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41","file_name":"holiday.mp4","file_size":734003200}
```
```json
{"t":"accept","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41"}
```
```json
{"t":"reject","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41","reason":"declined"}
```
```json
{"t":"hotspot","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41","sealed":"<Base64>"}
```
Plaintext inside `sealed` (compact JSON, before encryption):
```json
{"ssid":"DIRECT-S4-AirBridge","password":"k9s2Xm4Pq7Wd","host":"192.168.49.1","port":47213}
```
- `host` may be `""` (the LocalOnlyHotspot fallback). The Mac then uses its **default gateway**.
- `port` is chosen by the phone for this session.

```json
{"t":"error","session_id":"9f2c1a7e5b4d4c38a1e0b6d2f7c35a41","code":"HOTSPOT_FAILED","msg":"Turn on Wi-Fi"}
```

---

## 5. State machine

Each device keeps this state **per BLE connection**.

| State | Meaning |
|---|---|
| `IDLE` | No BLE connection |
| `CONNECTED` | BLE connected, Mac not yet subscribed, no `hello` |
| `READY` | `hello` exchanged and peer key stored. No session. |
| `OFFERED` | An offer was sent or received and waits for an answer |
| `LINK` | Accepted. The phone is starting the hotspot, the Mac is waiting and then joining |
| `TRANSFER` | TCP connected, frames flowing |
| `CLEANUP` | Hotspot stopped, Wi-Fi restored. Then back to `READY` |

Rules:

- A message that is not valid in the current state is ignored. Where a reply helps, `error`
  `BAD_STATE` is sent. State is **not** changed by it.
- `hello` with `v` other than 2: reply `error` `VERSION_MISMATCH` and drop the connection.
- Every path out of `LINK` or `TRANSFER` (success, failure, timeout, cancel) goes through
  `CLEANUP`. **A failure must never leave the Mac off its normal Wi-Fi or the hotspot running.**

---

## 6. Session flow **[IMPL]** unless marked

"S" is the sender, "R" the receiver (either device).

**Phase 1: connect.** The phone advertises. The Mac scans, the user picks the phone, the Mac
connects, discovers the characteristics and subscribes.

**Phase 2: hello.** The Mac sends `hello`. The phone replies with its own. Each side checks
`v == 2`, checks that `pub` is a valid P-256 point, and stores it. **[NEW v2]**

**Phase 3: offer.**
1. S creates `session_id`, sends `offer`.
2. Both sides derive the session keys and the **verification code** (section 9.3, 9.4). **[NEW v2]**
3. R shows the file name, size and **code**. S shows the code too.
4. The user compares the two codes. If they differ, R must decline.
5. R answers `accept` or `reject`. If nothing comes within 30 s, S sends `reject` with reason
   `timeout`. R drops the prompt by itself after 45 s as a safety net.
6. Before accepting, a Mac receiver checks that it can write to `~/Downloads`; if not it rejects
   with `cannot_save`.

**Phase 4: link.** After `accept`, **the phone** (whichever role it has):
1. opens a TCP server on a free port,
2. starts the hotspot (Wi-Fi Direct group requesting 5 GHz; LocalOnlyHotspot as fallback),
3. sends `hotspot` with the **sealed** SSID, password, host and port.

If any of this fails the phone sends `error` `HOTSPOT_FAILED` so that the Mac stops waiting.

**The Mac**, after `accept`, waits up to 45 s for `hotspot`, decrypts it, joins the network, waits
for an IP address on it, then connects over TCP.

**Phase 5: transfer** (section 8).

**Phase 6: cleanup.** Whatever the outcome:
- the phone closes the TCP port and **stops the hotspot** (and says so in its log),
- the Mac waits a moment (the phone's network must be gone, or macOS may rejoin it because it is now
  a saved network), then **restores its normal Wi-Fi**.

---

## 7. Wi-Fi link

**Phone [IMPL]**
- Requests a Wi-Fi Direct **autonomous group owner** with `GROUP_OWNER_BAND_5GHZ`, a random SSID
  `DIRECT-xx-AirBridge` (`xx` = 2 random characters) and a random 12-character WPA2 password.
  Needs API 29+, the Wi-Fi switch **on** (not necessarily connected) and, on Android 13+,
  `NEARBY_WIFI_DEVICES`.
- The band is a **request**. The real band comes from the group's frequency. The app should show
  it (a 2.4 GHz link is much slower).
- The values sent to the Mac are the ones the system **reports**, not the ones requested.
- Falls back to `LocalOnlyHotspot` if Wi-Fi Direct is unavailable (then `host` is empty).
- **The phone's normal tethering hotspot must be off.**

**Mac [IMPL]**
1. Remember the current network (name and IP).
2. Join with `networksetup -setairportnetwork` (up to 3 attempts). If that fails, scan and join
   with CoreWLAN.
3. **Do not disconnect first.** Disconnecting lets macOS auto-join its old network at the same time.
4. Wait until a **new** IPv4 address (not link-local) appears on the Wi-Fi interface.
5. If joining fails at any step, restore the normal Wi-Fi immediately.
6. Needs Location permission to read network names.

**Restore [IMPL]:** switch Wi-Fi off and on so macOS auto-joins a saved network, then wait for an IP.

**Known limitations**
- While joined, the Mac has no internet (unless it is on Ethernet).
- `networksetup` takes the password as a command-line argument, so another local process could
  briefly see it. Test setup only.

---

## 8. Data transfer (TCP)

The phone listens on the port it chose. The Mac connects. **One file per connection.**
Everything is **encrypted** [NEW v2].

### 8.1 Frame format **[NEW v2]**

```
4 bytes   length N          big-endian = number of bytes that follow
N bytes   ciphertext || 16-byte GCM tag
```

The plaintext inside every frame is `[1 byte type][body]`, so `N = 1 + bodyLength + 16`.

| Type | Name | Body |
|---|---|---|
| `0x01` | AUTH | `session_id` as **16 raw bytes** |
| `0x02` | DATA | file bytes, **up to 65 536 per frame** |
| `0x03` | END | total file size (8 bytes, big-endian) followed by the **SHA-256** of the file (32 bytes) = 40 bytes |
| `0x04` | RESULT | 1 byte: `0` ok, `1` size mismatch, `2` could not write, `3` hash mismatch |
| `0x05` | ABORT | optional UTF-8 reason |

Maximum `N` is `65 536 + 1 + 16`. A larger value closes the connection.

### 8.2 Encryption of frames **[NEW v2]**

- Cipher: **AES-256-GCM**, 16-byte tag.
- **Two keys, one per direction** (section 9.3): `k_data_m2p` for frames the Mac sends and
  `k_data_p2m` for frames the phone sends.
- **Nonce** (12 bytes) = `00 00 00 00` followed by an **8-byte big-endian counter**. Each direction
  has its own counter, starting at **0** and increasing by 1 for **every frame**, AUTH included.
  The counter is not sent. Frames must arrive in order, which TCP guarantees.
- **AAD** (additional authenticated data) = the 4 length bytes of the frame.
- A frame that fails to decrypt closes the connection.

### 8.3 Order

1. The Mac sends `AUTH`. The phone checks that it decrypts **and** that the session id matches,
   then answers with its own `AUTH`.
2. The sender sends `DATA` frames, then `END`.
3. The receiver checks (a) bytes received equal the `file_size` from the offer, (b) `END` size equals
   bytes received, (c) the SHA-256 it computed equals the one in `END`. It then sends `RESULT`.
4. Either side may send `ABORT` at any time.

While the phone waits for the Mac it **keeps accepting connections** until one authenticates or
**60 s** have passed. A stranger who reaches the port but has no key cannot end the session by
connecting.

### 8.4 Receiving a file **[IMPL]**

- Written to a temporary file and **renamed only when complete**. A failed transfer leaves nothing.
- Never overwrites. `photo.jpg` becomes `photo (1).jpg` if it exists.
- Android saves to `Downloads/AirBridge` through MediaStore. The Mac saves to `~/Downloads`.

### 8.5 Not supported

Resume, several files in one session, folders.

---

## 9. Security

### 9.1 Goals and threat model

| Attacker | What they can do | Protected? |
|---|---|---|
| Someone **listening to Bluetooth** | Read BLE traffic | Wi-Fi name and password: **yes** (sealed). Offer details: **no** (9.9) |
| Someone **listening to the Wi-Fi** or **joining it** | Read or change file data | **Yes**, they have no session key. Joining also needs the WPA2 password |
| Someone who **connects to the TCP port** | Hijack or disturb the transfer | **Yes**, they cannot authenticate |
| An **active attacker on Bluetooth** (man in the middle) | Sit between the devices | **Yes, if the user compares the 6-digit code** (9.4) |
| A **nearby stranger** | Connect and send unwanted offers | The receiver must accept every offer. Nothing about Wi-Fi happens before accept |
| **Altered or truncated data** | Change bytes in transit | **Detected** (AES-GCM tag, counter, size, SHA-256) |

### 9.2 Key exchange **[NEW v2]**

- Each device makes **one ephemeral P-256 key pair per BLE connection** and sends the public half
  in `hello.pub`. The private key never leaves the device.
- `Z` = ECDH(own private key, peer public key): the 32-byte X coordinate of the shared point.
- **A device must reject** a `pub` that is not 65 bytes starting with `0x04`, or that is not a valid
  point on P-256.
- **The peer's `pub` is fixed for the whole connection.** A second `hello` with a *different* key
  is an error and ends the connection. This matters: the keys are committed to **before** the
  `session_id` exists, so an attacker cannot search for keys that make the codes match (9.4).

### 9.3 Key schedule **[NEW v2]**

All with **HKDF-SHA256** (RFC 5869). For every session:

```
salt        = session_id (16 raw bytes)
IKM         = Z
transcript  = mac_pub (65 bytes) || phone_pub (65 bytes)      // fixed order: Mac first

PRK         = HMAC-SHA256(key = salt, data = Z)                // HKDF-Extract
k_ctrl_p2m  = HKDF-Expand(PRK, "airbridge v2 ctrl p2m" || transcript, 32)   // seals "hotspot" (phone -> Mac)
k_data_m2p  = HKDF-Expand(PRK, "airbridge v2 data m2p" || transcript, 32)   // TCP frames Mac -> phone
k_data_p2m  = HKDF-Expand(PRK, "airbridge v2 data p2m" || transcript, 32)   // TCP frames phone -> Mac
k_verify    = HKDF-Expand(PRK, "airbridge v2 verify"   || transcript, 32)   // verification code
```

The labels are the exact ASCII bytes shown. Each output is 32 bytes, so one HMAC block
(`HMAC-SHA256(PRK, info || 0x01)`). Both devices derive the keys when the offer is created or
received, so the code can be shown **before** the user answers.

Because `session_id` is the salt, **every session gets different keys**, even on the same connection.

### 9.4 Verification code **[NEW v2]**

```
number = (first 4 bytes of k_verify, big-endian unsigned) mod 1 000 000
code   = number as 6 digits with leading zeros, shown as "123 456"
```

- Both screens (sender and receiver) show the code as soon as the offer exists.
- **The receiver must decline if the codes differ.**
- The key exchange itself is unauthenticated. Without this comparison a man in the middle could
  read everything. With it, an attacker who tries gets a matching code with probability 1 in
  1 000 000 per offer, and cannot grind keys, because both keys were fixed at `hello`, before the
  `session_id` was chosen.

### 9.5 Rules

- The receiver must explicitly **accept every offer**. There is no auto-accept.
- The `hotspot` message is **never sent before the receiver accepts**.
- **Sanitize `file_name`**: keep only the part after the last `/` or `\`, remove control characters,
  strip leading dots, limit to 120 characters, use `file` if nothing is left. Never overwrite.
- Never log or display the Wi-Fi password in production builds.
- Check the size announced in the offer against the bytes received. Stop if the sender sends more.

### 9.6 The sealed `hotspot` message **[NEW v2]**

`sealed` = Base64 of `nonce(12) || ciphertext || tag(16)` where:

- key = `k_ctrl_p2m`,
- nonce = 12 **random** bytes (sent in front),
- AAD = `session_id` (16 raw bytes) followed by the ASCII bytes `hotspot`,
- plaintext = the compact JSON from section 4.3.

The Mac decrypts with the same key and AAD. If decryption fails it cancels the session, because
either the key is wrong or the message was changed.

### 9.7 What each key protects

| Key | Protects |
|---|---|
| `k_ctrl_p2m` | The Wi-Fi details on their way over Bluetooth |
| `k_data_m2p`, `k_data_p2m` | Every TCP frame (including AUTH and RESULT) |
| `k_verify` | Nothing is encrypted with it. It only produces the code |

### 9.8 File integrity **[NEW v2]**

The sender computes the SHA-256 of the file while reading it and sends it in `END`. The receiver
computes it while writing and compares. A mismatch gives `RESULT 3` and the file is deleted.

### 9.9 Not protected, out of scope for v2

- **Offer details travel in the clear over BLE**: file name, size and `session_id`. Someone close by
  can see what is being sent. (Fix idea: encrypt `offer`, `accept` and `reject` with a connection key
  derived from `Z`.)
- The phone's **device name** is advertised openly.
- The existence of a transfer is visible (a Wi-Fi network appears and disappears).
- Denial of service (jamming, a stranger repeatedly connecting over BLE).
- A sender you chose to accept who sends something harmful.
- Remembering trusted devices. Every transfer asks for the code comparison again.
- Forward secrecy beyond a single BLE connection is **not** claimed. Keys are ephemeral per
  connection, which gives forward secrecy against later theft of a phone or Mac.

---

## 10. Timeouts and errors

| Situation | Time | Action |
|---|---|---|
| Sender waits for `accept` / `reject` | 30 s | Sender sends `reject` `timeout` |
| Receiver's prompt | 45 s | Prompt closes, session dropped |
| Mac waits for `hotspot` after accepting or being accepted | 45 s | Mac gives up |
| Phone: group did not appear | 10 s | `error` `HOTSPOT_FAILED` |
| Mac: join | 3 `networksetup` attempts, then CoreWLAN (15 s scan, 2 attempts) | restore Wi-Fi |
| Mac: no new IP after joining | 15 s | restore Wi-Fi |
| Mac: TCP connect | 15 s | transfer fails, restore Wi-Fi |
| Phone: waiting for the Mac to connect and authenticate | 60 s | transfer fails, hotspot stopped |
| TCP: no data | 20 s | connection closed |
| Mac: restore Wi-Fi, wait for IP | 20 s | tell the user to pick a network |
| BLE: incomplete message | 3 s | buffer discarded |

Error codes used in `error`:

| Code | Meaning |
|---|---|
| `BAD_STATE` | Message not valid now (for example an offer before `hello`) |
| `BUSY` | A session is already active |
| `VERSION_MISMATCH` | `v` is not 2 |
| `BAD_SESSION` | `session_id` is not 32 hex characters, or key derivation failed |
| `HOTSPOT_FAILED` | The phone could not start the link |

TCP `RESULT` codes: 0 ok, 1 size mismatch, 2 write error, 3 hash mismatch.

---

## 11. Versioning

- `v` in `hello`. Current value **2**. v1 and v2 are **not** compatible.
- A mismatch: reply `error` `VERSION_MISMATCH`, close the connection, tell the user to update
  the other app.
- New optional fields in messages do not need a version change. Changing the key schedule, the
  frame format or required fields does.

---

## 12. Test vectors **[NEW v2]**

Generated with a reference implementation (Python `cryptography`, with the HKDF double-checked
against a hand-written version). **Both apps must reproduce every value.** Each app has a
`selfTest()` that checks them.

```
mac_private   12005f926c27cb63279a5bd1ab6f1b16f2da1190235ef584cb37d36460691c0c
phone_private f43589f4723fd6a852fec7a1805124b6bba177422794848e81005488e7b592d7

mac_pub       048636bc9c2f32d241b99802fbab9f873950cff5d5162ab519d633be0c69850a8c80ee19c158195af10724e9027a0e7708e569bb989941c0d0c964f0555efdd8bc
phone_pub     04d214780b4d198400d4ba379864aa7d35b82c4c832a21624f7d5b99e92f5e58698607b5ffee927ccad42fd91ccabfde638613913c62b82c87c926ecee97fb6a71

session_id    00112233445566778899aabbccddeeff

Z             e78d3c6005b0e241021c671a2496cbfe1c47c5edcd3570c779445a5d9519b18b
PRK           367ade1c15db442c54b7e195752177f7fb4dfd9185fa159d42b6b3d06a251a0f
k_ctrl_p2m    4b37386fd46320ef471e6353d43c432925bfa573b5eaaf5c5e398ca769ca4b39
k_data_m2p    98f983e34d17a5d707856476d814e5bb0cea98b3006b108cef5d3a4874ec9bbf
k_data_p2m    cacb7eb5c1488e28b38d68d2a353c6126eeb3d04d0aa777b588eaac625a7042e
k_verify      01bf37a22dda39c65b6ed85a4f27f16eb4e64a77331ad8cc1905b2630ee300e0
code          308 834
```

**A DATA frame, Mac to phone, counter 0** (type `0x02`, body = ASCII `hello world`):

```
plaintext     0268656c6c6f20776f726c64
length bytes  0000001c                       (28 = 12 + 16, also the AAD)
nonce         000000000000000000000000
key           k_data_m2p
frame body    3f1da9d60ad1fadb036cc0b4cc0bd12840adc39876b8ffff481f8c41      (ciphertext || tag)
```

**An AUTH frame, phone to Mac, counter 0** (type `0x01`, body = the session id as 16 bytes):

```
plaintext     0100112233445566778899aabbccddeeff
length bytes  00000021                       (33 = 17 + 16, also the AAD)
nonce         000000000000000000000000
key           k_data_p2m
frame body    1d015ded16ed8672e411766fa1e35db2b9d9858dad08dd38d0b52f107572fe011d
```

**A sealed `hotspot` message** (fixed nonce, only for this test; real messages use random nonces):

```
plaintext     {"ssid":"DIRECT-S4-AirBridge","password":"k9s2Xm4Pq7Wd","host":"192.168.49.1","port":47213}
AAD           00112233445566778899aabbccddeeff686f7473706f74      (session_id || "hotspot")
nonce         000102030405060708090a0b
key           k_ctrl_p2m
sealed (hex)  000102030405060708090a0bc283263b453a1b7f5c6e73abab7b740dea091292b6aeaf55c18bb1e1b42191744111cd9de4b4ecea49ebed8dd6eb1093d5cb5bf5af0277fa8c3045e89b17bcd2fc619d98434b88062f1a1800a9d8966c36ecca7bf07b2a69d5d2b384d9eb3afe477120e4b49d805a0d7fce
sealed (b64)  AAECAwQFBgcICQoLwoMmO0U6G39cbnOrq3t0DeoJEpK2rq9VwYux4bQhkXRBEc2d5LTs6knr7Y3W6xCT1ctb9a8Cd/qMMEXomxe80vxhnZhDS4gGLxoYAKnYlmw27Mp78HsqadXSs4TZ6zr+R3Eg5LSdgFoNf84=
```

**An END body** for the 11-byte file `hello world`:

```
size (8 bytes) || SHA-256   000000000000000bb94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9
```

---

## 13. Decisions log

| Date | Decision | Why |
|---|---|---|
| earlier | JSON over BLE, P-256, phone hosts the network | Readable in logs, available on every platform, macOS cannot host a network |
| earlier | Verification code before accept, credentials sealed | The key exchange is unauthenticated, and BLE can be sniffed |
| 2026 | **BLE roles swapped** (phone peripheral, Mac central) | The test Mac reported that LE peripheral mode is unsupported |
| 2026 | **Wi-Fi Direct with a 5 GHz request** | `LocalOnlyHotspot` gave 2.4 GHz (about 25 Mbit/s against 330 on 5 GHz) |
| 2026 | **Mac joins with `networksetup` first** | CoreWLAN `associate` failed every time with `tmpErr` -3900 on the test Mac |
| 2026 | The Mac speaks first on GATT | The phone can only notify after the Mac subscribes |
| 2026 | Random SSID and password per session; the phone picks the TCP port | Nothing reusable if one session leaks |
| 2026-10-18 | **Directional keys** (m2p and p2m) | Two keys make nonce reuse across directions impossible by construction |
| 2026-10-18 | **Counter nonces**, AAD = length bytes | No random-nonce collisions in long transfers, and a changed length is detected |
| 2026-10-18 | **HKDF salt = session_id, transcript in the info** | Per-session keys that are also bound to both public keys |
| 2026-10-18 | **Keys locked at `hello`, code derived later** | Stops a man in the middle from grinding keys to match the 6-digit code |
| 2026-10-18 | **END carries size and SHA-256** | Size alone does not catch corruption |
| 2026-10-18 | Accept loop keeps going after a failed AUTH | A stranger on the Wi-Fi cannot kill the session by connecting first |
| 2026-10-18 | Offer details stay unencrypted over BLE | Keeps v2 small. Listed in 9.9 |
| 2026-10-18 | Protocol version 2, strictly enforced | v1 and v2 cannot talk to each other |

### Open questions

- Should the phone's name stay in the advertisement, or be shown only after connecting?
- Remember trusted devices (by `device_id` and public key) so the code comparison can be skipped?
- Encrypt `offer`, `accept` and `reject` with a per-connection key?
- Start the hotspot as soon as an offer exists, to hide the 2 to 4 s start-up behind the user's tap?
- QR-code mode for when Bluetooth is unavailable (the key would travel in the QR code, so it would
  need no verification code).
- Background operation: foreground service on Android, menu bar app on the Mac.
- 5 GHz while the phone is connected to another Wi-Fi network at the same time: how should the app behave if the phone cannot keep both on 5 GHz?