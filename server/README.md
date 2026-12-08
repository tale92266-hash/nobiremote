# NobiRemote Private Server

Sam's own blind relay for NobiRemote — it connects **only his two phones**
(main phone + second phone) to each other. Node.js built-in modules only —
**zero npm dependencies**, nothing to install. The server only ever sees
AES-GCM ciphertext; it never receives the pairing code or any plaintext.
See `SECURITY.md` for the full audit and honest residual risks.

**Single-pair lock:** by default only ONE device may be registered at a time
(`MAX_DEVICES=1`). A different pairing code cannot register while Sam's pair
holds the slot. The second phone frees the slot via `POST /v1/unregister`
(host-token authenticated) when a new code is generated, when it is stopped,
or when its phone type is changed.

The app has the server address baked in
(`https://nobiremote-relay.onrender.com`). There is no server setting in the
app and no public relay fallback.

## Deploy on Render

The service already exists: **nobiremote-relay** (free web service, Singapore),
deployed from the `tale92266-hash/nobiremote` repo with **Root Directory**
`server`. Environment variables live in Render's **Environment** section —
there is no `.env` file.

Settings:

- **Name:** `nobiremote-relay` → `https://nobiremote-relay.onrender.com`
- **Runtime:** Node
- **Build Command:** `npm install --omit=dev` (zero dependencies; nothing to install)
- **Start Command:** `node server.js`
- **Instance Type:** Free
- **Health Check Path:** `/healthz`
- **Environment variables:**
  - `NODE_ENV=production`
  - `TRUST_PROXY=1` (Render provides `PORT` automatically — do not set PORT)
  - `MAX_DEVICES=1` (private single-pair lock)
  - `RATE_REGISTER_PER_IP=20`
  - `RATE_SEND_PER_DEVICE=240`
  - `RATE_POLL_PER_DEVICE=240`
  - `RATE_PER_IP=600`

Verify after deploy: open `https://nobiremote-relay.onrender.com/healthz` —
you should see exactly `{"ok":true}`.

Notes:

- Render free tier sleeps after ~15 minutes without traffic. The first command
  after sleep can take about a minute while the server wakes; the app waits.
- State is in-memory only. A restart/sleep clears queues and the registration;
  the second phone re-registers automatically and status heartbeats resume.
- No database, no disk, no secrets to configure. The pairing code is the only
  secret and it never reaches this server.

## Run locally

```bash
node server.js            # listens on $PORT or 10000
node test/security.test.js  # security + behaviour test suite
```

## API (all payloads are app-produced ciphertext)

| Endpoint | Who | Purpose |
|---|---|---|
| `GET /healthz` | anyone | returns `{"ok":true}` and nothing else |
| `POST /v1/register` | Second phone (bearer host token) | register token hashes for a deviceId |
| `POST /v1/unregister` | Second phone (bearer host token) | remove own registration, freeing the single-pair slot |
| `POST /v1/send` | Main → `cmd`; Second → `status`/`ack`/`notify` | queue an encrypted message |
| `GET /v1/poll` | Second polls `cmd`; Main polls `status,ack,notify` | long-poll (`wait` seconds, `since=channel:seq,...`) |

Identity is derived client-side from the pairing code:
`deviceId = SHA-256("device:" + code)`, separate host/admin bearer tokens
derived with role separation; the server stores only SHA-256 hashes of the
tokens and compares them in constant time.
