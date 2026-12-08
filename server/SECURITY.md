# NobiRemote Relay — Security Audit

Scope: `server.js` (zero-dependency Node relay) plus the app-side protocol
(pairing-code encryption, anti-replay). This is a real audit with automated
tests, not a claim of being "unhackable" — no system is. Residual risks are
listed honestly at the end.

## Design summary

- The pairing code (16 chars, ~80 bits from an unambiguous alphabet) is the
  only secret. It never leaves the two phones.
- All payloads are AES-256-GCM ciphertext (key via PBKDF2-HMAC-SHA256,
  120k iterations, random IV per message). The relay cannot read commands,
  status, acks or notifications, and cannot forge them (GCM authentication).
- `deviceId`, host token and admin token are separate SHA-256 derivations of
  the code (role separation). The server stores only SHA-256 hashes of the
  tokens and compares presented tokens in constant time
  (`crypto.timingSafeEqual`, including a dummy compare on length mismatch).
- Channel permissions are enforced server-side:
  Admin sends `cmd`, polls `status/ack/notify`;
  Host polls `cmd`, sends `status/ack/notify`.
- Registration requires proving possession of the host token, and overwriting
  an existing registration requires the currently registered host token
  (no deviceId squatting, no unauthorised takeover).
- **Private single-pair lock:** `MAX_DEVICES` defaults to 1, so only Sam's
  two phones can be connected — a different pairing code cannot register
  while the slot is taken. The Host frees the slot via `POST /v1/unregister`,
  which requires the host token (admin token, wrong token and unknown device
  are all rejected with the same generic 401). The app unregisters before a
  new code registers, on Stop, and on phone-type change.
- Commands carry a timestamp + random nonce inside the ciphertext; the Host
  rejects stale (>2 min) or repeated-nonce commands, so a relay replaying old
  ciphertext cannot re-execute anything.

## Server protections

- Route + method allowlist only (`/healthz`, `/v1/register`,
  `/v1/unregister`, `/v1/send`, `/v1/poll`); raw paths containing `..` or `\`
  rejected before URL
  normalisation; unknown routes 404, wrong methods 405.
- Strict JSON schema: exact key allowlist (unknown fields rejected, including
  `__proto__`), primitive type checks, hex64 format for ids/hashes,
  channel enum, base64-only payload with length cap.
- Body size cap 16 KB (413), `Content-Type: application/json` required.
- Rate limiting (fixed window): per-IP overall, per-IP registration,
  per-device send and per-device poll. Rate-bucket map is size-capped with
  oldest-first eviction so key rotation cannot grow memory without bound.
- Caps everywhere: max devices (1 by default — single-pair lock), per-channel queue caps
  (cmd 50 / status 5 retained / ack 50 / notify 100), message TTLs
  (cmd 5 min, ack 10 min, status/notify 24 h), max 10 concurrent long-polls
  per device, idle-device expiry, periodic cleanup.
- Slowloris/DoS hardening: `headersTimeout` 10s, `requestTimeout` 40s
  (above the 25s max long-poll), `keepAliveTimeout` 5s,
  `maxHeadersCount` 50, socket timeout 45s.
- Generic error bodies (`{"ok":false,"error":"request_failed"}`) — responses
  do not reveal which check failed; unknown-device and wrong-token are
  indistinguishable.
- Security headers on every response: `Cache-Control: no-store`,
  `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
  `Referrer-Policy: no-referrer`,
  `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`,
  `Cross-Origin-Resource-Policy: same-origin`, HSTS. **No CORS headers** —
  browsers are not a supported client.
- No logging of payloads, tokens, device ids or headers (startup line only).
- All state in `Map`s (no plain-object maps), so JSON keys like `__proto__`
  cannot pollute prototypes; verified by test.
- Health endpoint returns only `{"ok":true}`.
- Proxy handling: `X-Forwarded-For` is only consulted when `TRUST_PROXY=1`
  (set in `render.yaml`, because on Render all traffic arrives via Render's
  proxy). The rate-limit key combines socket address + first XFF hop, and
  per-device limits bound abuse even if a client spoofs XFF.

## Automated tests

`node test/security.test.js` — **72 checks, all passing** at delivery:

- Health endpoint shape, security headers, no CORS.
- Registration: missing/wrong token rejected; host token succeeds;
  overwrite without current host token rejected; overwrite with admin token
  rejected; legit re-register succeeds.
- Role permissions: host cannot send `cmd`; admin cannot send
  `status`/`notify`; admin cannot poll `cmd`; host cannot poll `status`;
  happy paths for both roles.
- Wrong/missing token on send and poll; unregistered device rejected with a
  generic error body.
- Validation: malformed JSON, unknown field, missing field, wrong type,
  unknown channel, non-base64 payload, `__proto__` key (rejected + prototype
  unpolluted), oversized body (413), wrong content type.
- Routing: 8 unknown/traversal paths 404, wrong methods 405, unexpected
  query parameter rejected, wait parameter capped.
- Long-poll: wakes promptly on message; times out with empty list after ~1s.
- Queue caps: status queue capped at 5 with monotonic seq; retained status
  delivered to a fresh poll.
- Rate limiting: send limit triggers 429.
- Cursors: `since` filters old messages correctly.
- Single-pair lock: first device registers; a second different device is
  rejected (503) while the slot is taken; the same device can re-register;
  unregister with wrong/admin/no token, unknown field or bad deviceId is
  rejected and leaves the pairing intact; host unregister succeeds, the
  device can no longer send, and a new device can then register.

App-side JVM tests: pairing-code format, AES-GCM round-trip,
wrong-key and tamper rejection, deviceId derivation hiding the code,
host/admin token separation, and the anti-replay guard (fresh accepted;
replayed nonce, stale, future and empty-nonce commands rejected).
Java↔Node identity derivation was
cross-checked byte-for-byte, and a local end-to-end run
(register → encrypted cmd → host decrypt → ack → admin decrypt) passed
against the real server.

Findings during the audit that were fixed and re-tested: raw-path traversal
normalisation (`/v1/register/../send` now 404), unbounded long-poll waiters
(capped at 10/device), unbounded rate-bucket map (capped with eviction).

## Honest residual risks

- **Pairing code secrecy is the root of security.** Anyone who learns the
  code can derive both tokens and the encryption key and fully control the
  Host phone. Treat it like a password; use "Generate new code" if it leaks.
- **A compromised or malicious server** (your Render account or Render
  itself) can drop, delay, duplicate or reorder ciphertext
  and observe metadata (timing, sizes, deviceId hash, IP addresses). It
  cannot read or forge commands without the pairing code, and replays are
  rejected by the Host. Availability depends on the server.
- **Render free tier sleeps** after ~15 minutes idle; the first command can
  take ~1 minute to wake the server. In-memory state is lost on restart
  (Host re-registers automatically; queued notifications may be lost).
- **Rate limiting behind a proxy** is best-effort: XFF can be spoofed by a
  client that bypasses Render's proxy, which is why per-device limits also
  exist. A determined attacker who knows a deviceId can still waste its
  per-device budget (denial of service against that device), but cannot read
  or inject valid commands.
- **Token derivation is deterministic** from the code. There is no per-session
  forward secrecy: if the code leaks later, previously captured ciphertext
  could be decrypted. Rotating the code (Generate new code) is the remedy.
- **Phone-side risks remain:** anyone holding the unlocked Host phone, or
  malware with accessibility/notification access on either phone, is outside
  this protocol's protection. Host mode is intentionally transparent
  (persistent notification) so it cannot run covertly.
- TLS is provided by Render; the app validates certificates via the platform
  default trust store. The server address is baked into the app — there is
  no server setting and no public relay fallback to redirect traffic to.
