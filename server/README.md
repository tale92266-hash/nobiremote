# NobiRemote Relay Server

Your own blind relay for NobiRemote. Node.js built-in modules only — **zero npm
dependencies**, nothing to install. The server only ever sees AES-GCM ciphertext;
it never receives the pairing code or any plaintext. See `SECURITY.md` for the
full audit and honest residual risks.

## Deploy on Render (exact steps)

1. Create a free account at https://render.com (sign up with GitHub or email).
2. Put this `server/` folder in a GitHub repository (or use Render's
   "Public Git repository" / manual deploy options):
   - The repo root should contain `server.js`, `package.json`, `render.yaml`.
   - If you push the whole NobiRemote project instead, set the service's
     **Root Directory** to `server`.
3. In Render: **New → Web Service**, connect the repository.
4. Settings:
   - **Name:** `nobiremote-relay` (your URL becomes
     `https://nobiremote-relay.onrender.com` — if the name is taken, Render
     adds a suffix; use whatever URL Render shows you).
   - **Runtime:** Node
   - **Build Command:** leave empty (nothing to build/install).
   - **Start Command:** `node server.js`
   - **Instance Type:** Free.
   - **Health Check Path:** `/healthz`
   - **Environment variables:** `TRUST_PROXY=1` (Render provides `PORT`
     automatically — do not set PORT yourself).
   - Alternatively, **New → Blueprint** and point it at the repo; `render.yaml`
     in this folder sets all of the above.
5. Click **Create Web Service** and wait for the deploy to go live.
6. Verify: open `https://<your-service>.onrender.com/healthz` in a browser.
   You should see exactly `{"ok":true}`.
7. In the NobiRemote app on **both** phones, paste
   `https://<your-service>.onrender.com` into **Relay server → Server URL**
   and save. The connection status will show "Your server (…)".
   Leave the URL empty on both phones to use the public MQTT relay instead.

Notes:

- Render free tier sleeps after ~15 minutes without traffic. The first command
  after sleep can take about a minute while the server wakes; the app waits.
- State is in-memory only. A restart/sleep clears queues and registrations;
  the Host phone re-registers automatically and status heartbeats resume.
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
| `POST /v1/register` | Host (bearer host token) | register token hashes for a deviceId |
| `POST /v1/send` | Admin → `cmd`; Host → `status`/`ack`/`notify` | queue an encrypted message |
| `GET /v1/poll` | Host polls `cmd`; Admin polls `status,ack,notify` | long-poll (`wait` seconds, `since=channel:seq,...`) |

Identity is derived client-side from the pairing code:
`deviceId = SHA-256("device:" + code)`, separate host/admin bearer tokens
derived with role separation; the server stores only SHA-256 hashes of the
tokens and compares them in constant time.
