// Creates the data the load test buys from: one dedicated event, open for
// sales, SECTIONS × 2,000 tickets at a fixed face price, and a price rule whose
// multiplier can never move (maxSurge = 1.0), so the price the test sends is
// always the price pricing-service expects.
//
// It talks to ticket-service and pricing-service directly inside the Docker
// network and sets the identity headers the gateway would normally inject.
// Run it with tests/load/run.sh prepare; it prints EVENT_ID=... at the end.
import http from 'k6/http';

const TICKET   = __ENV.TICKET_URL  || 'http://ticket-service:8082';
const PRICING  = __ENV.PRICING_URL || 'http://pricing-service:8085';
const SECTIONS = Number(__ENV.SECTIONS || 15);   // 15 sections × 2,000 seats = 30,000 tickets
const SEATS    = 2000;                           // the most one /batch call accepts
const PRICE    = 100.00;

export const options = {
  vus: 1,
  iterations: 1,                                 // run the default function exactly once
};

const AS_ADMIN = {
  'Content-Type': 'application/json',
  'X-User-Id':   'loadtest-admin',
  'X-User-Role': 'ADMIN',
};

function expect(res, status, step) {
  if (res.status !== status) {
    throw new Error(`${step}: HTTP ${res.status} ${res.body}`);
  }
  return res;
}

export default function () {
  const now  = Date.now();
  const iso  = (ms) => new Date(ms).toISOString();
  const day  = 86400 * 1000;
  const name = `LOADTEST ${iso(now)}`;
  const eventDate = iso(now + 60 * day);

  // 1. The event. Sales opened an hour ago and stay open for 30 days.
  const created = expect(http.post(`${TICKET}/api/tickets/events`, JSON.stringify({
    name,
    salesOpenAt:  iso(now - 3600 * 1000),
    salesCloseAt: iso(now + 30 * day),
    eventDate,
    category: 'LOADTEST',
  }), { headers: AS_ADMIN }), 201, 'create event');
  const eventId = created.json('data.eventId');

  // 2. Open it, otherwise every order is refused with 422 "not open for sales".
  const opened = expect(http.patch(`${TICKET}/api/tickets/events/${eventId}/open`, null,
    { headers: AS_ADMIN }), 200, 'open event');
  if (opened.json('data.openForSales') !== true) {
    throw new Error(`open event: still not open for sales: ${opened.body}`);
  }

  // 3. The tickets, one section per call.
  for (let s = 1; s <= SECTIONS; s++) {
    const section = `S${String(s).padStart(2, '0')}`;
    expect(http.post(`${TICKET}/api/tickets/batch`, JSON.stringify({
      eventId, eventName: name, section,
      seatStart: 1, seatEnd: SEATS, facePrice: PRICE,
    }), { headers: AS_ADMIN, timeout: '120s' }), 201, `create section ${section}`);
  }

  // 4. The price rule. Without one the event sells at face price and
  //    its price never moves with demand.
  expect(http.post(`${PRICING}/api/pricing/rules`, JSON.stringify({
    eventId, eventName: name, maxSurge: 1.0, totalTickets: SECTIONS * SEATS, eventDate,
  }), { headers: AS_ADMIN }), 200, 'create price rule');

  console.log(`EVENT_ID=${eventId}`);
}
