# Production evidence

Measured by `ProductionEvidenceTest` on 2026-12-06.

| Evidence | Result | Measurement |
|---|---|---|
| Penetration test | PASS | 6 of 6 probes passed (authentication, authorisation, injection, headers) |
| Availability | PASS | 100 of 100 health probes up (1.000), target 99.9% |
| Recovery | PASS | capture 1 ms (RPO target 15 min), restore 1 ms (RTO target 2 h) |
| Load | PASS | 25 users for 120 s, 8840 requests, p95 422 ms against 3000 ms, error rate 0.0000 |
