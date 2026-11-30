# Application measurements

Run the synthetic workload from a checkout of the release you want to measure, using JDK 25 and Maven. Supply the release tag or source revision as the release label.

```sh
mvn -Dtest=MarchBudgetTest#measuresSyntheticScreenTraffic \
  -Dbudget.measurement.release=RELEASE_OR_REVISION test
```

The test starts a loopback server with seeded demo data and a disposable SQLite database. After sign-in and one warm-up pass, one client visits Month, History, Investments, Year, Settings and FIRE in sequence. It repeats the six requests 20 times. A separate anonymous client sends a `HEAD /` probe after each pass, expecting HTTP 200 from the public landing page. The measured window excludes startup, sign-in and warm-up. This workload measures sequential reads and does not establish capacity under concurrent traffic.

Keep the report header with the route rows. The header records the release, UTC window, attempted and completed synthetic journeys, and request totals. The expected sample is 120 screen requests and 20 probes, for 140 HTTP attempts. Each row reports count, errors, and nearest-rank p50/p95 in milliseconds, from sending the request through consuming the response body. Unexpected statuses, timeouts and transport failures count as errors and contribute to the latency sample. The test fails on errors without enforcing latency thresholds.

The report includes process CPU time spent during the window when available, initial JVM heap use, and maximum heap use sampled after each journey. The test client and server share the JVM, and the sampled heap can miss transient peaks. Compare releases under the same workload and comparable machine conditions.

## Traffic definitions

- A real visit is one human browsing session on the public or demo site, regardless of how many page requests it makes. Synthetic journeys and automated probes contribute zero real visits.
- An HTTP request is one attempt to fetch a resource. A visit can generate multiple requests, including assets, redirects and errors.
- A health probe is an automated availability request. Report it separately from screen requests and visits. It still contributes to the total HTTP request count.

Real-visit counts are unavailable until the privacy inventory defines the approved session signal, handling of automated traffic, and retention. Public and demo collection remains gated on that inventory. Measurement dimensions must exclude financial data and personal labels. Use fixed route templates and aggregate counts, with no query strings, financial identifiers, account names, client addresses or session identifiers in reports.

## Captured baseline

The [hosted verification job](https://github.com/finance-lab-project/finance-lab/actions/runs/46225637830/job/141229951252) measured revision `7e7e5ef60ff4f7b27ff897181a6c8e77c58c532d` on 2026-11-29 from 04:38:13.590812235 to 04:38:14.605921859 UTC. All 20 synthetic journeys completed. The 140 measured attempts comprised 120 screen requests and 20 probes. The synthetic workload accounted for zero human visits. Production traffic was outside the measurement.

| Route | Requests | Errors | p50 (ms) | p95 (ms) |
| --- | ---: | ---: | ---: | ---: |
| `GET /months/{month}` | 20 | 0 | 8.068 | 12.012 |
| `GET /history/{month}` | 20 | 0 | 9.038 | 11.853 |
| `GET /investments/{month}` | 20 | 0 | 4.674 | 5.904 |
| `GET /years/{year}` | 20 | 0 | 15.624 | 20.163 |
| `GET /settings` | 20 | 0 | 5.223 | 7.351 |
| `GET /fire` | 20 | 0 | 3.971 | 5.136 |
| `HEAD /` | 20 | 0 | 2.061 | 2.626 |

The JVM used 3,360 ms of process CPU during the window. Heap usage was 63,252,464 bytes at the start and reached 92,612,592 bytes at the highest sample. This baseline predates verification of the probe's redirect destination. After the public landing page was introduced, the probe began expecting HTTP 200. A separate check verifies the sign-in redirect for a private budget route.
