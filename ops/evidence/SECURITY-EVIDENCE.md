# Security test of the listening process

| Probe | Result |
| --- | --- |
| Unauthenticated GET /portfolio/policies | HTTP 401 |
| Unsigned POST /integration/callbacks/payments | HTTP 403 |
| Health on the listening port | HTTP 200 |

The probes ran against LAPTOP-JKFSS76U port 65128, the process started for this measurement.
