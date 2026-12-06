// Open-loop load test of POST /api/orders: every order buys a different ticket.
//
// Each rate step is its own constant-arrival-rate scenario, so the end-of-test
// summary reports every step separately (k6 prints a tag-filtered metric only
// when a threshold names it). Steps run one after another with a short rest.
//
//   MODE=direct   (default) order-service:8083, X-User-Id set here, as the gateway would
//   MODE=gateway  api-gateway:8090, logs in once (TEST_USER / TEST_PASSWORD from the
//                 environment) and sends the access token as a Bearer header
//
//   STEPS=10,20,40   rates in orders/s     HOLD=60  seconds per step
//   REST=10          seconds between steps PRICE=100.00  must equal face price × 1.0
//   WARMUP=5         orders/s of an ungraded first step (0 = none), WARMUP_HOLD=30 seconds
//
// A graded step that passes its stop mark (p95 > 2 s, > 5 % errors, > 5 % of
// its iterations dropped) aborts the whole run.
//
// The tickets come from data/tickets.json (tests/load/export-tickets.sh).
// Sagas finish after the HTTP call returns; check them with SQL afterwards.
import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { SharedArray } from 'k6/data';

const MODE  = __ENV.MODE || 'direct';
const BASE  = MODE === 'direct' ? 'http://order-service:8083' : 'http://api-gateway:8090';
const PRICE = __ENV.PRICE || '100.00';
const USERS = Number(__ENV.USERS || 1000);
const STEPS = (__ENV.STEPS || '10,20,40').split(',').map(Number);
const HOLD  = Number(__ENV.HOLD || 60);
const REST  = Number(__ENV.REST || 10);
const WARMUP      = Number(__ENV.WARMUP || 5);         // orders/s; 0 skips the warm-up
const WARMUP_HOLD = Number(__ENV.WARMUP_HOLD || 30);

// Read once, shared read-only by every VU.
const tickets = new SharedArray('tickets', () => JSON.parse(open('./data/tickets.json')));

// A warm-up step first, not graded: freshly started services are slow until
// the JIT, the connection pools and the Kafka consumers settle.
const steps = [];
if (WARMUP > 0) {
  steps.push({ name: 'khoi_dong', rate: WARMUP, hold: WARMUP_HOLD, graded: false });
}
STEPS.forEach((rate, i) => steps.push({ name: `buoc${i + 1}_${rate}`, rate, hold: HOLD, graded: true }));

// iterationInTest restarts at 0 in every scenario, so each step gets its own
// slice of the ticket list: step n starts where the slices of steps 1..n-1 end.
const scenarios   = {};
const thresholds  = { checks: ['rate>0.99'] };
const firstTicket = {};
let ticketsNeeded = 0;
let startAt = 0;

steps.forEach((s) => {
  scenarios[s.name] = {
    executor: 'constant-arrival-rate',
    exec: 'muaVeKhacNhau',
    rate: s.rate,
    timeUnit: '1s',
    duration: `${s.hold}s`,
    startTime: `${startAt}s`,
    // Little's law: VUs in use = rate × response time. 2 VUs per order/s covers
    // 2 s responses, past the stop mark; 5 per order/s is the ceiling, so k6
    // itself never eats the Docker VM's memory at high rates.
    preAllocatedVUs: Math.max(20, s.rate * 2),
    maxVUs: Math.max(100, s.rate * 5),
    gracefulStop: '5s',
  };
  // A constant-arrival-rate step can start one iteration more than
  // rate × duration (one lands right on the boundary), so each slice gets one
  // extra second of tickets; without it the next step's first order would buy
  // the same ticket as this step's last.
  firstTicket[s.name] = ticketsNeeded;
  ticketsNeeded += s.rate * (s.hold + 1);
  const stepStart = startAt;
  startAt += s.hold + REST;

  if (!s.graded) {
    return;
  }
  // Each metric gets a pass mark and, looser, a stop mark: far past the pass
  // mark the remaining steps would only measure a system already falling over,
  // so the run stops there and the failure gets looked at instead. k6 counts
  // delayAbortEval from the start of the whole run, so it is set to 15 s into
  // this step: a stop mark is not judged on the step's first handful of samples.
  const judgeFrom = `${stepStart + 15}s`;
  const step = `scenario:${s.name},name:tao_don`;
  thresholds[`http_req_duration{${step}}`] = [
    'p(95)<500',
    { threshold: 'p(95)<2000', abortOnFail: true, delayAbortEval: judgeFrom },
  ];
  thresholds[`http_req_failed{${step}}`] = [
    'rate<0.01',
    { threshold: 'rate<0.05', abortOnFail: true, delayAbortEval: judgeFrom },
  ];
  thresholds[`dropped_iterations{scenario:${s.name}}`] = [
    'count<1',
    { threshold: `count<${Math.ceil(s.rate * s.hold * 0.05)}`, abortOnFail: true },
  ];
});

if (ticketsNeeded > tickets.length) {
  throw new Error(`These steps need ${ticketsNeeded} tickets; data/tickets.json has ${tickets.length}`);
}

export const options = { scenarios, thresholds };

export function setup() {
  if (MODE === 'direct') {
    return {};
  }
  const res = http.post(`${BASE}/api/auth/login`,
    JSON.stringify({ emailOrUsername: __ENV.TEST_USER, password: __ENV.TEST_PASSWORD }),
    { headers: { 'Content-Type': 'application/json' } });
  if (res.status !== 200 || !res.cookies.access_token) {
    throw new Error(`Login failed: HTTP ${res.status}`);
  }
  return { token: res.cookies.access_token[0].value };
}

export function muaVeKhacNhau(data) {
  const step = exec.scenario.name;
  const n    = exec.scenario.iterationInTest;
  const i    = firstTicket[step] + n;

  const headers = {
    'Content-Type': 'application/json',
    'X-Trace-Id':   `loadtest-${step}-${n}`,
  };
  if (MODE === 'direct') {
    headers['X-User-Id'] = `loadtest-user-${i % USERS}`;
  } else {
    headers.Authorization = `Bearer ${data.token}`;
  }

  const res = http.post(`${BASE}/api/orders`,
    JSON.stringify({ ticketId: tickets[i], requestedPrice: PRICE }),
    { headers, tags: { name: 'tao_don' }, timeout: '30s' });

  check(res, {
    'trả 201': (r) => r.status === 201,
    'đơn đang PENDING': (r) => r.status === 201 && r.json('data.status') === 'PENDING',
  });
}
