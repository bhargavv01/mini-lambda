// Measures warm calls: the same function again and again, in containers that are already running.
import http from 'k6/http';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const PARAMS = { headers: { 'Content-Type': 'application/json' } };

// Our own metric, because k6's http_req_duration would include the cold starts at the beginning.
const warmDuration = new Trend('warm_duration', true); // true = the values are times

export const options = {
  vus: Number(__ENV.VUS || 1), // not above max-concurrency, or you measure the queue as well
  duration: __ENV.DURATION || '30s',
  summaryTrendStats: ['med', 'p(95)', 'min', 'max', 'count'], // med = p50
  thresholds: { checks: ['rate==1.0'] }, // k6 reports a failure if any check fails
};

export default function () {
  const response = http.post(`${BASE_URL}/invoke/hello`, '{"name": "k6"}', PARAMS);
  check(response, { 'status is 200': (r) => r.status === 200 });
  if (response.headers['X-Cold-Start'] === 'false') {
    warmDuration.add(response.timings.duration);
  }
}
