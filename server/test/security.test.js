'use strict';
/**
 * Security + behaviour tests for the NobiRemote relay.
 * Run: node test/security.test.js   (exit code 0 = all passed)
 */
// Existing behaviour tests register several devices on one instance; the
// single-pair lock is tested separately below by tightening CONFIG.
process.env.MAX_DEVICES = '50';
process.env.RATE_SEND_PER_DEVICE = '8';
process.env.RATE_POLL_PER_DEVICE = '60';
process.env.RATE_REGISTER_PER_IP = '100';
process.env.RATE_PER_IP = '1000';

const http = require('node:http');
const crypto = require('node:crypto');
const { createServer, CONFIG, _devices } = require('../server.js');

let passed = 0;
let failed = 0;
function check(name, condition, extra) {
  if (condition) {
    passed += 1;
    console.log('PASS ' + name);
  } else {
    failed += 1;
    console.log('FAIL ' + name + (extra ? ' :: ' + extra : ''));
  }
}

const sha256 = (s) => crypto.createHash('sha256').update(s, 'utf8').digest('hex');

/** Mirrors the app's client-side derivation from a pairing code. */
function identity(code) {
  const norm = code.toUpperCase().replace(/[^A-Z0-9]/g, '');
  return {
    deviceId: sha256('device:' + norm),
    hostToken: sha256('nobiremote-host-token:' + norm),
    adminToken: sha256('nobiremote-admin-token:' + norm),
  };
}

let port;
function request(method, path, { token, body, rawBody, headers } = {}) {
  return new Promise((resolve, reject) => {
    const data = rawBody !== undefined ? rawBody
      : body !== undefined ? JSON.stringify(body) : null;
    const req = http.request({
      host: '127.0.0.1', port, method, path,
      headers: Object.assign(
        data !== null ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) } : {},
        token ? { Authorization: 'Bearer ' + token } : {},
        headers || {}),
    }, (res) => {
      let text = '';
      res.on('data', (c) => { text += c; });
      res.on('end', () => {
        let json = null;
        try { json = JSON.parse(text); } catch (e) { /* keep null */ }
        resolve({ status: res.statusCode, headers: res.headers, text, json });
      });
    });
    req.on('error', reject);
    if (data !== null) req.write(data);
    req.end();
  });
}

async function register(id, tokenOverride) {
  return request('POST', '/v1/register', {
    token: tokenOverride !== undefined ? tokenOverride : id.hostToken,
    body: {
      deviceId: id.deviceId,
      hostTokenHash: sha256(id.hostToken),
      adminTokenHash: sha256(id.adminToken),
    },
  });
}

const PAYLOAD = Buffer.from('ciphertext-blob').toString('base64');

async function main() {
  const server = createServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  port = server.address().port;

  // --- Health endpoint leaks nothing ---
  {
    const r = await request('GET', '/healthz');
    check('healthz 200', r.status === 200);
    check('healthz body is only {ok:true}',
      r.json && Object.keys(r.json).length === 1 && r.json.ok === true, r.text);
    check('security headers present',
      r.headers['x-content-type-options'] === 'nosniff'
      && r.headers['cache-control'] === 'no-store'
      && !!r.headers['content-security-policy']);
    check('no CORS header', !('access-control-allow-origin' in r.headers));
  }

  // --- Registration happy path + auth ---
  const alice = identity('ABCD-EFGH-JKLM-NPQR');
  {
    const noToken = await register(alice, null);
    check('register without token rejected', noToken.status === 401, String(noToken.status));
    const wrongToken = await register(alice, sha256('attacker-token'));
    check('register with wrong token rejected', wrongToken.status === 401);
    const ok = await register(alice);
    check('register with host token succeeds', ok.status === 200 && ok.json.ok === true, ok.text);
    check('register response has epoch', typeof ok.json.epoch === 'string' && ok.json.epoch.length >= 16);
  }

  // --- Registration overwrite protection ---
  {
    const attacker = identity('ZZZZ-YYYY-XXXX-WWWW');
    // Attacker knows deviceId, tries to overwrite with own token hashes.
    const squat = await request('POST', '/v1/register', {
      token: attacker.hostToken,
      body: {
        deviceId: alice.deviceId,
        hostTokenHash: sha256(attacker.hostToken),
        adminTokenHash: sha256(attacker.adminToken),
      },
    });
    check('overwrite without current host token rejected', squat.status === 403, String(squat.status));
    const adminOverwrite = await request('POST', '/v1/register', {
      token: alice.adminToken,
      body: {
        deviceId: alice.deviceId,
        hostTokenHash: sha256(alice.adminToken),
        adminTokenHash: sha256('some-other-token'),
      },
    });
    check('overwrite with admin token rejected', adminOverwrite.status === 401 || adminOverwrite.status === 403);
    const legit = await register(alice);
    check('re-register with host token succeeds', legit.status === 200 && legit.json.updated === true);
  }

  // --- Send/poll happy path + role permissions ---
  {
    const sendCmd = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'cmd', payload: PAYLOAD },
    });
    check('admin can send cmd', sendCmd.status === 200 && sendCmd.json.seq === 1, sendCmd.text);

    const hostSendCmd = await request('POST', '/v1/send', {
      token: alice.hostToken,
      body: { deviceId: alice.deviceId, channel: 'cmd', payload: PAYLOAD },
    });
    check('host cannot send cmd', hostSendCmd.status === 403);

    const adminSendStatus = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'status', payload: PAYLOAD },
    });
    check('admin cannot send status', adminSendStatus.status === 403);

    const adminSendNotify = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'notify', payload: PAYLOAD },
    });
    check('admin cannot send notify', adminSendNotify.status === 403);

    const hostStatus = await request('POST', '/v1/send', {
      token: alice.hostToken,
      body: { deviceId: alice.deviceId, channel: 'status', payload: PAYLOAD },
    });
    check('host can send status', hostStatus.status === 200);

    const pollCmd = await request('GET',
      `/v1/poll?deviceId=${alice.deviceId}&channels=cmd&since=cmd:0&wait=0`,
      { token: alice.hostToken });
    check('host polls cmd and gets message',
      pollCmd.status === 200 && pollCmd.json.messages.length === 1
      && pollCmd.json.messages[0].payload === PAYLOAD, pollCmd.text);

    const adminPollCmd = await request('GET',
      `/v1/poll?deviceId=${alice.deviceId}&channels=cmd&wait=0`,
      { token: alice.adminToken });
    check('admin cannot poll cmd', adminPollCmd.status === 403);

    const hostPollStatus = await request('GET',
      `/v1/poll?deviceId=${alice.deviceId}&channels=status&wait=0`,
      { token: alice.hostToken });
    check('host cannot poll status', hostPollStatus.status === 403);

    const adminPoll = await request('GET',
      `/v1/poll?deviceId=${alice.deviceId}&channels=status,ack,notify&since=status:0,ack:0,notify:0&wait=0`,
      { token: alice.adminToken });
    check('admin polls status/ack/notify',
      adminPoll.status === 200 && adminPoll.json.messages.length === 1, adminPoll.text);
    check('poll returns cursors', adminPoll.json.cursors && adminPoll.json.cursors.status === 1);
  }

  // --- Wrong / missing token on send and poll ---
  {
    const noTok = await request('POST', '/v1/send', {
      body: { deviceId: alice.deviceId, channel: 'cmd', payload: PAYLOAD },
    });
    check('send without token rejected', noTok.status === 401);
    const badTok = await request('POST', '/v1/send', {
      token: sha256('nope'),
      body: { deviceId: alice.deviceId, channel: 'cmd', payload: PAYLOAD },
    });
    check('send with wrong token rejected', badTok.status === 401);
    const badPoll = await request('GET',
      `/v1/poll?deviceId=${alice.deviceId}&channels=cmd&wait=0`,
      { token: sha256('nope') });
    check('poll with wrong token rejected', badPoll.status === 401);
    const unknownDevice = identity('QQQQ-WWWW-EEEE-RRRR');
    const unknown = await request('POST', '/v1/send', {
      token: unknownDevice.adminToken,
      body: { deviceId: unknownDevice.deviceId, channel: 'cmd', payload: PAYLOAD },
    });
    check('send to unregistered device rejected generically', unknown.status === 401);
    check('error body is generic', unknown.json && unknown.json.error === 'request_failed'
      && Object.keys(unknown.json).length === 2);
  }

  // --- Input validation ---
  {
    const malformed = await request('POST', '/v1/send', {
      token: alice.adminToken, rawBody: '{not json',
    });
    check('malformed JSON rejected', malformed.status === 400);

    const unknownField = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'cmd', payload: PAYLOAD, admin: true },
    });
    check('unknown field rejected', unknownField.status === 400);

    const missingField = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'cmd' },
    });
    check('missing field rejected', missingField.status === 400);

    const wrongType = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'cmd', payload: 12345 },
    });
    check('wrong field type rejected', wrongType.status === 400);

    const badChannel = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'shell', payload: PAYLOAD },
    });
    check('unknown channel rejected', badChannel.status === 400);

    const badPayload = await request('POST', '/v1/send', {
      token: alice.adminToken,
      body: { deviceId: alice.deviceId, channel: 'cmd', payload: 'not base64!! <script>' },
    });
    check('non-base64 payload rejected', badPayload.status === 400);

    const proto = await request('POST', '/v1/register', {
      token: alice.hostToken,
      rawBody: '{"deviceId":"' + alice.deviceId + '","hostTokenHash":"'
        + sha256(alice.hostToken) + '","adminTokenHash":"'
        + sha256(alice.adminToken) + '","__proto__":{"polluted":true}}',
    });
    check('__proto__ extra key rejected', proto.status === 400);
    check('prototype not polluted', ({}).polluted === undefined);

    const oversized = await request('POST', '/v1/send', {
      token: alice.adminToken,
      rawBody: JSON.stringify({
        deviceId: alice.deviceId, channel: 'cmd', payload: 'A'.repeat(20000),
      }),
    });
    check('oversized body rejected 413', oversized.status === 413, String(oversized.status));

    const wrongContentType = await request('POST', '/v1/send', {
      token: alice.adminToken,
      rawBody: JSON.stringify({ deviceId: alice.deviceId, channel: 'cmd', payload: PAYLOAD }),
      headers: { 'Content-Type': 'text/plain' },
    });
    check('wrong content-type rejected', wrongContentType.status === 400);
  }

  // --- Routing: unknown paths, traversal, methods ---
  {
    for (const path of ['/', '/admin', '/../server.js', '/v1/../server.js',
      '/v1/send/extra', '/healthz/extra', '/.env', '/v1/register/../send']) {
      const r = await request('GET', path);
      check('unknown route 404: ' + path, r.status === 404, String(r.status));
    }
    const wrongMethod = await request('GET', '/v1/send');
    check('GET /v1/send is 405', wrongMethod.status === 405);
    const wrongMethod2 = await request('POST', '/v1/poll', { body: {} });
    check('POST /v1/poll is 405', wrongMethod2.status === 405);
    const deleteMethod = await request('DELETE', '/healthz');
    check('DELETE /healthz is 405', deleteMethod.status === 405);
    const badQuery = await request('GET',
      `/v1/poll?deviceId=${alice.deviceId}&channels=cmd&wait=0&debug=1`,
      { token: alice.hostToken });
    check('unexpected query param rejected', badQuery.status === 400);
    const badWait = await request('GET',
      `/v1/poll?deviceId=${alice.deviceId}&channels=cmd&wait=99999`,
      { token: alice.hostToken });
    check('wait is capped not honoured raw (responds or 400)',
      badWait.status === 400 || badWait.status === 200);
  }

  // --- Long-poll behaviour ---
  {
    const bob = identity('HHHH-JJJJ-KKKK-LLLL');
    await register(bob);
    const started = Date.now();
    const pollPromise = request('GET',
      `/v1/poll?deviceId=${bob.deviceId}&channels=cmd&since=cmd:0&wait=5`,
      { token: bob.hostToken });
    await new Promise((r) => setTimeout(r, 300));
    await request('POST', '/v1/send', {
      token: bob.adminToken,
      body: { deviceId: bob.deviceId, channel: 'cmd', payload: PAYLOAD },
    });
    const pollResult = await pollPromise;
    const elapsed = Date.now() - started;
    check('long-poll wakes on message',
      pollResult.status === 200 && pollResult.json.messages.length === 1, pollResult.text);
    check('long-poll woke promptly (<3s)', elapsed < 3000, elapsed + 'ms');

    const timeoutStart = Date.now();
    const timeoutPoll = await request('GET',
      `/v1/poll?deviceId=${bob.deviceId}&channels=cmd&since=cmd:1&wait=1`,
      { token: bob.hostToken });
    const timeoutElapsed = Date.now() - timeoutStart;
    check('long-poll times out with empty list',
      timeoutPoll.status === 200 && timeoutPoll.json.messages.length === 0);
    check('long-poll waited ~1s', timeoutElapsed >= 900 && timeoutElapsed < 4000,
      timeoutElapsed + 'ms');
  }

  // --- Queue caps + retained status ---
  {
    const carol = identity('MMMM-NNNN-PPPP-QQQQ');
    await register(carol);
    // Directly inspect caps via many sends would hit the send rate limit (8/min
    // in tests), so verify cap logic on the internal queue after filling it
    // through the API up to the limit, then check pruning constants exist.
    for (let i = 0; i < 8; i += 1) {
      await request('POST', '/v1/send', {
        token: carol.hostToken,
        body: { deviceId: carol.deviceId, channel: 'status', payload: PAYLOAD },
      });
    }
    const device = _devices.get(carol.deviceId);
    const statusQueue = device.channels.get('status').queue;
    check('status queue capped at 5 (retained latest)', statusQueue.length <= 5,
      'len=' + statusQueue.length);
    check('status seq still monotonic', device.channels.get('status').seq === 8);
    const poll = await request('GET',
      `/v1/poll?deviceId=${carol.deviceId}&channels=status&since=status:0&wait=0`,
      { token: carol.adminToken });
    check('retained status delivered to fresh poll',
      poll.json.messages.length === statusQueue.length && poll.json.messages.length > 0);
  }

  // --- Rate limiting ---
  {
    const dave = identity('RRRR-SSSS-TTTT-VVVV');
    await register(dave);
    let lastStatus = 0;
    for (let i = 0; i < 12; i += 1) {
      const r = await request('POST', '/v1/send', {
        token: dave.adminToken,
        body: { deviceId: dave.deviceId, channel: 'cmd', payload: PAYLOAD },
      });
      lastStatus = r.status;
    }
    check('send rate limit triggers 429', lastStatus === 429, String(lastStatus));
  }

  // --- Cursor behaviour: since filters old messages ---
  {
    const erin = identity('WWWW-XXXX-YYYY-ZZZZ');
    await register(erin);
    await request('POST', '/v1/send', {
      token: erin.hostToken,
      body: { deviceId: erin.deviceId, channel: 'notify', payload: PAYLOAD },
    });
    await request('POST', '/v1/send', {
      token: erin.hostToken,
      body: { deviceId: erin.deviceId, channel: 'notify', payload: PAYLOAD },
    });
    const all = await request('GET',
      `/v1/poll?deviceId=${erin.deviceId}&channels=notify&since=notify:0&wait=0`,
      { token: erin.adminToken });
    check('poll since=0 returns both', all.json.messages.length === 2);
    const newer = await request('GET',
      `/v1/poll?deviceId=${erin.deviceId}&channels=notify&since=notify:1&wait=0`,
      { token: erin.adminToken });
    check('poll since=1 returns only newer',
      newer.json.messages.length === 1 && newer.json.messages[0].seq === 2);
  }

  // --- Private single-pair lock + unregister ---
  {
    _devices.clear();
    const previousMax = CONFIG.maxDevices;
    CONFIG.maxDevices = 1;
    try {
      const first = identity('AAAA-BBBB-CCCC-DDDD');
      const second = identity('EEEE-FFFF-GGGG-HHHH');

      const firstReg = await register(first);
      check('single-pair: first device registers',
        firstReg.status === 200 && firstReg.json.ok === true, firstReg.text);

      const secondReg = await register(second);
      check('single-pair: second different device rejected while slot taken',
        secondReg.status === 503, String(secondReg.status));

      const firstAgain = await register(first);
      check('single-pair: same device can re-register in its own slot',
        firstAgain.status === 200 && firstAgain.json.updated === true);

      const unregister = (id, token) => request('POST', '/v1/unregister', {
        token, body: { deviceId: id.deviceId },
      });

      const wrongToken = await unregister(first, sha256('attacker-token'));
      check('unregister with wrong token rejected', wrongToken.status === 401,
        String(wrongToken.status));

      const adminToken = await unregister(first, first.adminToken);
      check('unregister with admin token rejected', adminToken.status === 401,
        String(adminToken.status));

      const noToken = await unregister(first, null);
      check('unregister without token rejected', noToken.status === 401);

      const unknownField = await request('POST', '/v1/unregister', {
        token: first.hostToken,
        body: { deviceId: first.deviceId, admin: true },
      });
      check('unregister with unknown field rejected', unknownField.status === 400);

      const badId = await request('POST', '/v1/unregister', {
        token: first.hostToken, body: { deviceId: 'not-hex' },
      });
      check('unregister with bad deviceId rejected', badId.status === 400);

      const stillThere = await request('POST', '/v1/send', {
        token: first.adminToken,
        body: { deviceId: first.deviceId, channel: 'cmd', payload: PAYLOAD },
      });
      check('failed unregisters leave the pairing intact', stillThere.status === 200);

      const ok = await unregister(first, first.hostToken);
      check('host unregister succeeds', ok.status === 200 && ok.json.ok === true, ok.text);

      const gone = await request('POST', '/v1/send', {
        token: first.adminToken,
        body: { deviceId: first.deviceId, channel: 'cmd', payload: PAYLOAD },
      });
      check('unregistered device can no longer send', gone.status === 401);

      const secondNow = await register(second);
      check('new device can register after unregister',
        secondNow.status === 200 && secondNow.json.ok === true, secondNow.text);

      const again = await unregister(first, first.hostToken);
      check('unregister of unknown device rejected generically',
        again.status === 401 && again.json.error === 'request_failed');
    } finally {
      CONFIG.maxDevices = previousMax;
      _devices.clear();
    }
  }

  server.close();
  console.log(`\n${passed} passed, ${failed} failed`);
  process.exit(failed === 0 ? 0 : 1);
}

main().catch((e) => {
  console.error('TEST RUNNER ERROR', e);
  process.exit(1);
});
