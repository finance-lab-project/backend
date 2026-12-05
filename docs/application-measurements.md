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

## Lighthouse comparison

The hosted synthetic baseline at `f3db3f3609` ran three passes each on mobile and desktop for Month, Year Summary, Investments and FIRE. Each route and profile had medians of 100 for performance, 100 for accessibility and 96 for best practices. The run used Google Chrome 158.0.8127.36 and the hosted acceptance script configured Lighthouse 12.8.2. The Ubuntu 26.04 x64 runner used image version 20261122.9.1. The baseline report contains category scores. [Hosted baseline job](https://github.com/finance-lab-project/finance-lab/actions/runs/46225504214/job/141229536674)

The hosted Lighthouse test repeats the same authenticated matrix and writes `lighthouse.json` with the candidate revision, Chrome and Lighthouse versions, runner metadata, per-pass category scores, medians, and point changes from the baseline. The comparison requires matching Chrome and Lighthouse versions, OS distribution and release, and CPU architecture. The runner image build and kernel are recorded for diagnosis. The test allows a five-point performance drop for run-to-run variation and flags any drop in the rounded accessibility or best-practices medians.

The candidate also measures `/login` and `/privacy` without an authenticated session, and requires `/guide` and `/project` to return directly to guests. It includes `/` and `/demo` when served directly to guests. Guest runs include SEO. The login and privacy templates previously omitted descriptions, so the candidate adds a page-specific description to each and requires the Lighthouse `meta-description` audit to pass on all six runs per page. The authenticated baseline has no guest measurements.

The hosted candidate run recorded a Year Summary desktop accessibility median of 95, five points below baseline, and flagged `target-size`. The Year Summary month links and section jump now use a 44-pixel minimum height at every viewport width. The browser test checks their rendered size on both profiles, and the Lighthouse comparison requires an accessibility median of 100. [Hosted candidate job](https://github.com/finance-lab-project/finance-lab/actions/runs/46320014032/job/141525699540)

The candidate job also flagged `robots-txt` on guest pages. The shared application security rules redirected guest requests for the missing file to the HTML sign-in page. The app now serves a public plain-text crawl policy for the login and privacy pages and their assets. The test requires a direct HTTP 200 and a passing `robots-txt` audit on every guest pass.

The candidate job reported `errors-in-console` across all authenticated journeys. The product had no favicon, so an authenticated request for Chromium's default `/favicon.ico` could return 404. The audited templates now declare a public favicon. The audit checks every authenticated pass for console errors and reports local source paths when Lighthouse supplies them. The original job reported audit IDs without console details, so the favicon attribution and post-fix scores still need hosted confirmation.

The hosted test now reads the served robots policy and checks crawl permission for `/login` and `/privacy`. It also checks that Month, Year Summary, Investments and FIRE each declare `/favicon.svg` in the rendered page head. Local tests confirmed the crawl assertion rejects a blanket disallow and policies that block either route individually. The guest crawlability audit also checks the HTML indexing directive on every measured guest route.

The [48-pass candidate at 2dbbdf99](https://github.com/finance-lab-project/finance-lab/actions/runs/46399121242/job/141780660462) measured eight routes on both profiles. Month, Year, Investments and FIRE each scored 100 for performance, accessibility and best practices, up from 96 for best practices. Privacy scored 100 in all four categories. Login scored 92 for accessibility because of touch target sizes. The landing page and demo each scored 91 for SEO because their descriptions were missing. The follow-up increases the sign-in link targets and adds localized descriptions. The audit checks both changes on every mobile and desktop pass. [Candidate artifact](https://github.com/finance-lab-project/finance-lab/actions/runs/46399121242/artifacts/15369414093)

## Year Summary improvement (#103)

The hosted synthetic run above identified Year Summary as the slowest screen by p95, at 20.163 ms (p50 15.624 ms). Inspection of `MonthStore.readYear` found one figures lookup per month for each of the 12 report months and each of the 12 rolling-average months. Some months occur in both sets. The hypothesis is that batching these lookups reduces JDBC statement and row-mapping overhead on the Year Summary request.

Under the same synthetic March 2027 report input, the figures-query count goes from 24 to 1 per request. The new query fetches the union of both month ranges for the active owner and maps each stored month once. The Maven regression below requires exactly one figures SELECT in the JDBC log for the Year Summary request, whose annual and rolling periods overlap in January and February 2027. The browser regression checks annual income and contributions, rolling values and recorded-month counts, using an overlapping report year and a future report year with no annual figures.

```sh
mvn -Dtest=MarchBudgetTest#yearSummarySelectsFiguresOnceWhenReportAndRollingWindowOverlap test
```

The December 1 hosted runs used Temurin 25, Ubuntu 26.04 image `20261122.9.1`, the same seed and the same 20-journey workload. Each run completed all 140 requests. These were separate hosted machines. Release-window waiting and implementation time fall outside both HTTP measurement windows.

| Year Summary run | Requests | Errors | p50 (ms) | p95 (ms) |
| --- | ---: | ---: | ---: | ---: |
| [Parent `7ad4180`](https://github.com/finance-lab-project/finance-lab/actions/runs/46614558408/job/142528151849) | 20 | 0 | 18.903 | 26.963 |
| [Candidate `07d4d25`](https://github.com/finance-lab-project/finance-lab/actions/runs/46628069388/job/142574969817) | 20 | 0 | 26.709 | 32.356 |

An isolated SQL check used one in-memory SQLite 3.54.0 connection on arm64 macOS with the repository schema, demo fixture and March 2027 reporting date. The queries from the two revisions returned identical figures for all 24 requested month slots for `owner-a`. SQLite statement tracing counted 24 queries before and one after. After 100 warm-ups per version, 2,000 paired runs alternated which version ran first. Median time for these lookups and mapping their results fell from 23.666 to 4.291 microseconds (p95 from 25.833 to 4.584). This check excludes JDBC, rendering and HTTP.

The change reduced database work. End-to-end median and p95 both rose in the hosted comparison. Repeat paired HTTP samples on one runner before claiming a page latency improvement. If that result persists, profile the remaining per-month plan and category reads.
