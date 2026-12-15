// Measures cold starts: one request at a time, each in a new container.
// The application must be started so that it stops idle containers at once, see docs/NEXT-STEPS.md.
import http from 'k6/http';
import { check, sleep } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';

export const options = {
  vus: 1, // one virtual user, so that cold starts do not compete with each other
  iterations: Number(__ENV.ITERATIONS || 50),
  summaryTrendStats: ['med', 'p(95)', 'min', 'max', 'count'], // med = p50
  thresholds: { checks: ['rate==1.0'] }, // k6 reports a failure if any check fails
};

export default function () {
  const response = http.post(`${BASE_URL}/invoke/hello`, '{"name": "k6"}', {
    headers: { 'Content-Type': 'application/json' },
  });
  check(response, {
    'status is 200': (r) => r.status === 200,
    // Without this check you could measure warm calls by accident and never notice.
    'was a cold start': (r) => r.headers['X-Cold-Start'] === 'true',
  });
  sleep(2); // gives the reaper time to remove the container. Not part of the measured duration.
}
