// k6 dedup test: duplicate-transaction rate under CONCURRENT IDENTICAL requests.
//
// Run:  docker run --rm -i --network squarely_default grafana/k6 run - < infra/load/settlement-dedup.js
//       (stack must be up: docker compose up -d. The services have no host ports, so k6 joins their network.)
//
// settlement-load.js measures latency and deliberately uses a UNIQUE Idempotency-Key per
// iteration, so it never exercises dedup at all. This one is the opposite: DUPES requests
// share one key and are fired at once, so they all miss the check-first read in
// SettlementService.create and all race to INSERT. uq_settlement_idem lets exactly one win.
//
// The measurement is a count, not a guess. Every user is created fresh in setup(), so every
// settlement they own came from this run: teardown reads GET /settlements per payer and
// compares the rows that exist against the keys we sent. rows - keys == duplicates. The run
// asserts that difference is 0 and prints the rate, which is the number worth quoting.
//
// This one goes STRAIGHT to expenses-service, not through the gateway -- deliberately. The gateway
// sets burstCapacity == replenishRate (a leaky bucket, no burst credit), and DUPES simultaneous
// requests from one payer IS a burst, so routing through it just 429s the very concurrency we are
// trying to create. Dedup is a property of SettlementService + the uq_settlement_idem constraint;
// the edge contributes nothing to it. settlement-load.js measures the gateway path already.
// A 429 here would make the arithmetic lie (a rejected request creates no row, so a duplicate
// could hide behind a missing one), so rate_limited_429 must be 0 or the run is void.

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';

const EXPENSES = __ENV.EXPENSES || 'http://expenses-service:8080';
const AUTH_DIRECT = __ENV.AUTH_DIRECT || 'http://auth-service:8080'; // setup only, dodges the 5 req/s signup bucket
const PAIRS = parseInt(__ENV.PAIRS || '40');    // distinct payers => distinct keys spread across users
const KEYS = parseInt(__ENV.KEYS || '250');     // distinct Idempotency-Keys => distinct settlements expected
const DUPES = parseInt(__ENV.DUPES || '8');     // concurrent identical requests per key

const rateLimited = new Counter('rate_limited_429');
const duplicates = new Counter('duplicate_settlements');
const sentKeys = new Counter('idempotency_keys_sent');

export const options = {
  scenarios: {
    // Fixed iteration count (KEYS * DUPES) so teardown knows exactly what was sent. VUs pull
    // from the shared pool, so the DUPES iterations sharing a key land on different VUs and
    // hit Postgres together -- which is the whole point.
    dedup: {
      executor: 'shared-iterations',
      vus: 50,
      iterations: KEYS * DUPES,
      maxDuration: '5m',
    },
  },
  thresholds: {
    duplicate_settlements: ['count==0'],   // the claim: 0 duplicates
    rate_limited_429: ['count==0'],        // if this fires, the duplicate count is meaningless
    http_req_failed: ['rate<0.01'],
  },
};

function post(url, body, token, extraHeaders) {
  const headers = Object.assign(
    { 'Content-Type': 'application/json' },
    token ? { Authorization: `Bearer ${token}` } : {},
    extraHeaders || {}
  );
  return http.post(url, JSON.stringify(body), { headers });
}

// Key k belongs to payer k % PAIRS -- a fixed mapping, so teardown can compute how many
// settlements each payer SHOULD own without any cross-VU shared state (k6 has none).
function keysForPair(i) {
  let n = 0;
  for (let k = 0; k < KEYS; k++) if (k % PAIRS === i) n++;
  return n;
}

export function setup() {
  const pairs = [];
  const stamp = Date.now();
  for (let i = 0; i < PAIRS; i++) {
    const users = [];
    for (const role of ['payer', 'receiver']) {
      const email = `dedup-${stamp}-${i}-${role}@squarely.test`;
      const res = post(`${AUTH_DIRECT}/auth/signup`, {
        email,
        // Handle is capped at 30 chars, so trim the stamp and use p/r for the role.
        username: `dedup.${stamp.toString().slice(-8)}.${i}.${role[0]}`,
        password: 'loadtest-password',
        displayName: `dedup ${i} ${role}`,
      });
      if (res.status !== 201) fail(`signup failed (${res.status}) for ${email}: ${res.body}`);
      const token = res.json('accessToken');
      const me = http.get(`${AUTH_DIRECT}/auth/me`, { headers: { Authorization: `Bearer ${token}` } });
      if (me.status !== 200) fail(`/auth/me failed (${me.status}): ${me.body}`);
      users.push({ id: me.json('id'), token });
    }
    pairs.push({ payer: users[0], receiver: users[1] });
  }
  return { pairs, stamp };
}

export default function (data) {
  const keyIndex = Math.floor(exec.scenario.iterationInTest / DUPES);
  const { payer, receiver } = data.pairs[keyIndex % PAIRS];

  // Identical body + identical key, DUPES times over. Nothing here varies per attempt --
  // that is what makes these the "same request" rather than DUPES different ones.
  const res = post(
    `${EXPENSES}/settlements`,
    { groupId: null, fromUserId: payer.id, toUserId: receiver.id, amount: 12.34, currency: 'INR' },
    payer.token,
    { 'Idempotency-Key': `dedup-${data.stamp}-${keyIndex}` }
  );

  if (res.status === 429) { rateLimited.add(1); return; }
  check(res, { 'create 201': (r) => r.status === 201 });
  sentKeys.add(1 / DUPES);   // DUPES attempts == 1 key
}

// Count what actually landed. Fresh users own nothing but this run's settlements, so
// (rows owned by payer i) - (keys assigned to payer i) is exactly the duplicates it suffered.
export function teardown(data) {
  let rows = 0;
  let expected = 0;

  for (let i = 0; i < PAIRS; i++) {
    const { payer } = data.pairs[i];
    const res = http.get(`${EXPENSES}/settlements`, {
      headers: { Authorization: `Bearer ${payer.token}` },
    });
    if (res.status !== 200) fail(`teardown GET /settlements failed (${res.status}): ${res.body}`);

    const mine = res.json().filter((s) => s.fromUserId === payer.id);
    const want = keysForPair(i);
    rows += mine.length;
    expected += want;
    if (mine.length > want) duplicates.add(mine.length - want);
  }

  const rate = expected === 0 ? 0 : ((rows - expected) / expected) * 100;
  console.log(
    `\nDEDUP: ${KEYS} keys x ${DUPES} concurrent identical requests = ${KEYS * DUPES} requests\n` +
    `       settlements expected: ${expected}   actual rows: ${rows}\n` +
    `       duplicate-transaction rate: ${rate.toFixed(2)}%\n`
  );
  // rows < expected means requests never landed (429s, failures) -- not a dedup pass.
  if (rows < expected) fail(`only ${rows}/${expected} settlements created; run is void, not a 0% result`);
}
