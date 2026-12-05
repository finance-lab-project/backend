# Private pilot monitoring

The pilot already routes traffic through Caddy. Its site-handler histogram measures
client-facing latency and HTTP status, including errors returned by the application.
This gives the pilot one observation point without adding Actuator dependencies or
a management port to the Spring Boot application. It covers proxied requests;
the synthetic JVM workload in [the baseline](../../docs/application-measurements.md)
continues to measure screen timings and process CPU/heap. No logging investigation
currently needs raw requests or budgets, so this configuration collects metrics only.

## Private sources and storage

On a private staging host enable Caddy HTTP server metrics (`apps.http.servers.<name>.metrics = {}` in its JSON configuration) and keep its admin
listener at `127.0.0.1:2019`. Leave per-host labels off. Keep the admin API and
all monitoring listeners outside the public reverse-proxy routes. The scrape filter
selects the dedicated pilot HTTP server named `pilot` and its outer `subroute`
handler. Match the actual dedicated server name and outer handler in the adapted
private config before use. Selecting one layer prevents duplicated counts from
nested handlers. Avoid sharing this selector with unrelated virtual hosts.

Run node_exporter as an unprivileged account with the following arguments (Debian
packages call the executable `prometheus-node-exporter`).

```sh
node_exporter --web.listen-address=127.0.0.1:9100 --collector.disable-defaults \
  --collector.cpu --collector.meminfo --collector.filesystem --collector.textfile \
  --collector.textfile.directory="$private_textfile_dir"
```

Once per minute run `python3 ops/monitoring/operations_metrics.py "$private_textfile_dir" "$heartbeat_copy"`.
Use a directory accessible only to the writer and exporter with shared group read access.
The script reads the backup unit's last exit timestamp and result through read-only
systemctl. The service returns success after encrypted readback and reference verification.
Missing or unloaded unit information produces an absent sample. Check both age and result.
For the agent input, transfer only the Mac controller's timestamp-only `heartbeat.json`
through an existing authorized private channel. Keep its original timestamp on retries.
If there is no such transfer, leave it absent. A fresh scrape cannot refresh an old heartbeat.

Run a private Prometheus instance with the supplied allowlist.

```sh
prometheus --config.file=ops/monitoring/prometheus.yml --web.listen-address=127.0.0.1:19090 \
  --storage.tsdb.path="$private_tsdb_dir" --storage.tsdb.retention.time=7d \
  --storage.tsdb.retention.size=256MB
```

The first retention limit reached applies. Block cleanup is asynchronous and the WAL
and active head need additional disk headroom. On the small pilot, use Prometheus's
private expression browser directly, or use Grafana Explore on a separate private host
with an authenticated operator tunnel to Prometheus as its data source. Keep anonymous
Grafana access disabled. The initial footprint below excludes a Grafana process.

| Signal | PromQL |
| --- | --- |
| HTTP 5xx responses per second | `sum(rate(caddy_http_request_duration_seconds_count{code=~"5.."}[5m]))` |
| Proxy handling failures per second | `sum(rate(caddy_http_request_errors_total[5m]))` |
| HTTP p95 seconds | `histogram_quantile(0.95, sum by (le) (rate(caddy_http_request_duration_seconds_bucket[5m])))` |
| CPU busy fraction | `1 - avg(rate(node_cpu_seconds_total{mode="idle"}[5m]))` |
| Memory available bytes | `node_memory_MemAvailable_bytes` |
| Root disk available bytes | `node_filesystem_avail_bytes{mountpoint="/"}` |
| Backup failed, stale or unknown | `(pilot_backup_success == 0) or (time() - pilot_backup_finished_seconds > 8*86400) or absent(pilot_backup_success)` |
| Mac heartbeat stale or unknown | `(time() - pilot_agent_heartbeat_seconds > 900) or absent(pilot_agent_heartbeat_seconds)` |

## Staging measurement

The hosted acceptance suite runs `staging.sh` against the disposable Spring fixture.
It benchmarks 100 warmed login-page requests before and after enabling Caddy metrics
and Prometheus scraping, checks a synthetic upstream 503 and validates host, backup
and agent series. It preloads 12-day-old and one-day-old blocks and queries both after
startup to exercise seven-day retention. The accelerated two-second scrape is for this
short test. The shipped configuration uses 30 seconds.

See `monitoring.txt` in the workflow's head-specific acceptance artifact for latency
medians, monitoring process RSS, startup-inclusive CPU seconds and allocated TSDB bytes.
A short sequential workload on a shared runner cannot predict a weekly pilot load.

## Anonymous pilot status

For the weekly release operator, the status page is a single static file for
`/status/`. Serve only the generated index at that route, with directory listing
disabled and `Cache-Control: no-store`. Keep monitoring, inputs and application
routes separate. The generator needs no account, network credentials or Grafana
access. A loopback GET of the pilot's login route measures HTTP availability and
time to response headers from the pilot host. External DNS and TLS are checked
separately during release verification.

After each verified deployment, append the Moscow deployment date and public
release tag to a private JSON array in deployment order, including rollbacks.
For example, a synthetic receipt is `[{"date":"2026-01-10","version":"v0.0.1"}]`.
Use an empty array before the first verified release. The page shows the last
20 receipts and links each tag to its release evidence in this repository.

Using the existing operator account, generate the file every minute in a
dedicated static directory once the weekly operator enables the route:

```sh
python3 ops/monitoring/public_status.py --releases "$private_receipts" --output "$status_dir/index.html"
```

A failed probe reports unavailable. If collection stops, the last observation
becomes stale after three minutes. With scripting disabled the page identifies
freshness as unknown. Missing or malformed receipts leave the previous file in
place. A signed-out browser outside the pilot should check the HTTPS route, the
timestamp, and the release link after promotion. CI rehearses the same page
with an isolated HTTP server, synthetic receipts and a fresh browser context.
