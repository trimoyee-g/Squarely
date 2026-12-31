// k6 load test: full settlement lifecycle (create -> claim -> acknowledge) through the gateway.
//
// Run:  docker run --rm -i --network squarely_default grafana/k6 run - < infra/load/settlement-load.js
//       (stack must be up: docker compose up -d. The services have no host ports, so k6 joins their network.)
//
// Measured path is the real one: gateway -> expenses-service -> Postgres, with JWT
// auth and the Redis rate limiter in front. Events are written to the outbox in the
// same transaction, so that insert is included in the write latency; sending them to Redis is not.
//
// Rate limiting shapes the test: the gateway allows 20 req/s PER USER. One iteration costs the
// payer 2 requests (create + claim) and the receiver 1 (acknowledge), so a single pair tops out
// near 10 iters/s. We therefore spread load across PAIRS distinct user pairs -- enough that the
// service, not the rate limiter, is the bottleneck. The rate_limited check exists to prove that:
// if 429s appear, the throughput number is measuring Redis, not the settlement path, and is void.

import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const GATEWAY = __ENV.GATEWAY || 'http://gateway-service:8080';
const AUTH_DIRECT = __ENV.AUTH_DIRECT || 'http://auth-service:8080'; // setup only, dodges the 5 req/s signup bucket
const PAIRS = parseInt(__ENV.PAIRS || '40');                      // 40 pairs => ~400 iters/s ceiling before rate limits bite

const rateLimited = new Counter('rate_limited_429');
const createLatency = new Trend('settlement_create', true);
const claimLatency = new Trend('settlement_claim', true);
const ackLatency = new Trend('settlement_acknowledge', true);

// RATE=<n> holds a constant n lifecycles/s to find the sustainable knee; unset ramps to find
// the saturation point. Ramping tells you where it breaks, constant tells you what it can hold.
const RATE = __ENV.RATE ? parseInt(__ENV.RATE) : null;

const ramp = {
  executor: 'ramping-arrival-rate',
  startRate: 20,
  timeUnit: '1s',
  preAllocatedVUs: 100,
  maxVUs: 400,
  stages: [
    { target: 50, duration: '30s' },   // warm up: JIT, connection pools, Hibernate caches
    { target: 100, duration: '60s' },
    { target: 200, duration: '60s' },
    { target: 300, duration: '60s' },
    { target: 300, duration: '30s' },  // hold, so the reported p99 is a sustained number
  ],
};

const constant = {
  executor: 'constant-arrival-rate',
  rate: RATE,
  timeUnit: '1s',
  duration: '90s',
  preAllocatedVUs: 100,
  maxVUs: 400,
};

export const options = {
  scenarios: { lifecycle: RATE ? constant : ramp },
  summaryTrendStats: ['med', 'avg', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // A throughput claim is only honest if the requests actually succeeded.
    http_req_failed: ['rate<0.01'],
    rate_limited_429: ['count==0'],
    // Dropped iterations mean k6 couldn't even issue the load -- the system is past its knee
    // and the throughput number is a saturation artifact, not a sustainable rate.
    dropped_iterations: ['count==0'],
    settlement_create: ['p(99)<500'],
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

// Provision PAIRS*2 users up front and hand every VU the same token table.
export function setup() {
  const pairs = [];
  const stamp = Date.now();
  for (let i = 0; i < PAIRS; i++) {
    const users = [];
    for (const role of ['payer', 'receiver']) {
      const email = `load-${stamp}-${i}-${role}@squarely.test`;
      const res = post(`${AUTH_DIRECT}/auth/signup`, {
        email,
        // Handle is capped at 30 chars, so trim the stamp and use p/r for the role.
        username: `load.${stamp.toString().slice(-8)}.${i}.${role[0]}`,
        password: 'loadtest-password',
        displayName: `load ${i} ${role}`,
      });
      if (res.status !== 201) {
        fail(`signup failed (${res.status}) for ${email}: ${res.body}`);
      }
      const token = res.json('accessToken');
      // userId isn't in TokenResponse, so read it back from /auth/me.
      const me = http.get(`${AUTH_DIRECT}/auth/me`, {
        headers: { Authorization: `Bearer ${token}` },
      });
      if (me.status !== 200) fail(`/auth/me failed (${me.status}): ${me.body}`);
      users.push({ id: me.json('id'), token });
    }
    pairs.push({ payer: users[0], receiver: users[1] });
  }
  return { pairs };
}

export default function (data) {
  // Spread VUs across pairs so no single user's 20 req/s bucket is the limit.
  const pair = data.pairs[exec.vu.idInTest % data.pairs.length];
  const { payer, receiver } = pair;

  // 1. Create -- unique Idempotency-Key per iteration, so this is a real insert every time
  //    (a repeated key would short-circuit to the dedup read path and flatter the numbers).
  const key = `${exec.vu.idInTest}-${exec.vu.iterationInInstance}-${Date.now()}`;
  const created = post(
    `${GATEWAY}/settlements`,
    {
      groupId: null,
      fromUserId: payer.id,
      toUserId: receiver.id,
      amount: 12.34,
      currency: 'INR',
    },
    payer.token,
    { 'Idempotency-Key': key }
  );
  createLatency.add(created.timings.duration);
  if (created.status === 429) { rateLimited.add(1); return; }
  if (!check(created, { 'create 201': (r) => r.status === 201 })) return;

  const id = created.json('id');

  // 2. Claim (payer asserts "I've paid") -- optimistic-locked transition + event publish.
  const claimed = post(`${GATEWAY}/settlements/${id}/claim`, { utr: `UTR${id}` }, payer.token);
  claimLatency.add(claimed.timings.duration);
  if (claimed.status === 429) { rateLimited.add(1); return; }
  if (!check(claimed, { 'claim 200': (r) => r.status === 200 })) return;

  // 3. Acknowledge (receiver confirms) -- writes the settling ledger entry.
  const acked = post(`${GATEWAY}/settlements/${id}/acknowledge`, null, receiver.token);
  ackLatency.add(acked.timings.duration);
  if (acked.status === 429) { rateLimited.add(1); return; }
  check(acked, { 'acknowledge 200': (r) => r.status === 200 });
}
