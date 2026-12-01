#!/usr/bin/env bash
# The caller supplies a running synthetic Spring fixture on loopback.
set -euo pipefail
root=$(pwd)
output=$root/target/acceptance-evidence/monitoring.txt
work=$(mktemp -d)
children=()
cleanup() {
    for pid in "${children[@]}"; do kill "$pid" 2>/dev/null || true; done
    wait || true
    rm -rf "$work"
}
trap cleanup EXIT
cd "$work"
# Extract archive-authenticated distribution binaries without installing services.
apt-get download prometheus promtool prometheus-node-exporter caddy > packages.log
for package in *.deb; do dpkg-deb -x "$package" tools; done
export PATH="$work/tools/usr/bin:$PATH"
mkdir textfile tsdb
printf 'pilot_backup_success 1\npilot_backup_finished_seconds %s\npilot_agent_heartbeat_seconds %s\n' \
    "$(date +%s)" "$(date +%s)" > textfile/operations.prom
node_exporter=prometheus-node-exporter
"$node_exporter" --web.listen-address=127.0.0.1:9100 --collector.disable-defaults \
    --collector.cpu --collector.meminfo --collector.filesystem --collector.textfile \
    --collector.textfile.directory="$work/textfile" > node.log 2>&1 &
node_pid=$!
children+=("$node_pid")
cat > Caddyfile <<EOF
{
    admin 127.0.0.1:2019
    auto_https off
}
http://127.0.0.1:18767 {
    bind 127.0.0.1
    reverse_proxy /synthetic-error 127.0.0.1:18769
    reverse_proxy 127.0.0.1:18766
}
http://127.0.0.1:18769 {
    bind 127.0.0.1
    respond 503
}
EOF
caddy run --config Caddyfile --adapter caddyfile > caddy.log 2>&1 &
children+=("$!")
for _ in {1..30}; do curl -fsS http://127.0.0.1:18767/login -o /dev/null && break; sleep 1; done
workload() {
    python3 - <<'PY'
import statistics, time, urllib.request
times = []
for i in range(110):
    if i == 10:
        measured_start = time.time()
    start = time.perf_counter()
    with urllib.request.urlopen("http://127.0.0.1:18767/login", timeout=5) as response:
        assert response.status == 200
        response.read()
    if i >= 10:
        times.append(1000 * (time.perf_counter() - start))
    time.sleep(0.06)
from pathlib import Path
Path("measurement-window").write_text(f"{measured_start} {time.time()}")
print(f"{statistics.median(times):.3f}")
PY
}
baseline=$(workload)
caddy adapt --config Caddyfile --adapter caddyfile | python3 -c '
import json, sys
config = json.load(sys.stdin)
servers = config["apps"]["http"]["servers"]
name, = [name for name, server in servers.items() if "127.0.0.1:18767" in server["listen"]]
servers["pilot"] = servers.pop(name)
servers["pilot"]["metrics"] = {}
json.dump(config, sys.stdout)' > monitored.json
caddy reload --config monitored.json
now=$(date +%s)
old=$((now-12*86400))
recent=$((now-86400))
printf '# TYPE retention_probe gauge\nretention_probe 1 %s\nretention_probe 2 %s\n# EOF\n' \
    "$old" "$recent" > backfill.om
promtool tsdb create-blocks-from openmetrics backfill.om tsdb >/dev/null
sed 's/scrape_interval: 30s/scrape_interval: 2s/; s/scrape_timeout: 5s/scrape_timeout: 1s/' \
    "$root/ops/monitoring/prometheus.yml" > staging.yml
promtool check config staging.yml
prometheus --config.file=staging.yml --web.listen-address=127.0.0.1:19090 \
    --storage.tsdb.path=tsdb --storage.tsdb.retention.time=7d --storage.tsdb.retention.size=256MB > prom.log 2>&1 &
prom_pid=$!
children+=("$prom_pid")
for _ in {1..45}; do curl -fsS http://127.0.0.1:19090/-/ready -o /dev/null && break; sleep 1; done
python3 - <<'PYTHON'
import json, time
from urllib.request import urlopen
for _ in range(30):
    with urlopen("http://127.0.0.1:19090/api/v1/query?query=up", timeout=3) as response:
        rows = json.load(response)["data"]["result"]
    if {r["metric"]["job"] for r in rows if r["value"][1] == "1"} == {"pilot-http", "pilot-host"}:
        break
    time.sleep(1)
else:
    raise SystemExit("Both scrape targets must be healthy before benchmarking.")
PYTHON
after=$(workload)
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18767/synthetic-error)" = 503
sleep 5
python3 - "$old" "$recent" "$baseline" "$after" "$prom_pid" "$node_pid" <<'PY' | tee "$output"
import json, os, sys
from pathlib import Path
from urllib.request import urlopen
from urllib.parse import urlencode
old, recent, baseline, after, *pids = sys.argv[1:]
def query(expr, **params):
    url = 'http://127.0.0.1:19090/api/v1/query?' + urlencode(dict(query=expr, **params))
    with urlopen(url, timeout=5) as response:
        return json.load(response)['data']['result']
start, end = map(float, Path("measurement-window").read_text().split())
rows = query(f'up[{int(end-start)+2}s]', time=end)
for job in ("pilot-http", "pilot-host"):
    samples = [stamp for row in rows if row["metric"]["job"] == job
               for stamp, value in row["values"] if start <= stamp <= end and value == "1"]
    assert len(samples) >= 2, f"{job} needs two successful scrapes during the measured workload"
    print(f'{job} overlapping_scrapes={len(samples)}')
for expr in ['node_cpu_seconds_total', 'node_memory_MemAvailable_bytes', 'node_filesystem_avail_bytes',
             'pilot_agent_heartbeat_seconds', 'pilot_backup_success', 'pilot_backup_finished_seconds',
             'caddy_http_request_duration_seconds_bucket{code="200"}',
             'caddy_http_request_duration_seconds_count{code=~"5.."}']:
    assert any(float(row['value'][1]) > 0 for row in query(expr)), expr
assert not query('retention_probe', time=old), 'expired block retained'
assert float(query('retention_probe', time=recent)[0]['value'][1]) == 2
print('retention_days=7 expired_age_days=12 retained_age_days=1 size_limit=256MB')
print(f'login_median_ms baseline={baseline} monitored={after} samples_each=100')
for name, pid in zip(['prometheus', 'node_exporter'], pids):
    fields = Path(f'/proc/{pid}/stat').read_text().rsplit(')', 1)[1].split()
    rss = int(fields[21]) * os.sysconf('SC_PAGE_SIZE')
    cpu = (int(fields[11]) + int(fields[12])) / os.sysconf('SC_CLK_TCK')
    print(f'{name} rss_bytes={rss} cpu_seconds_since_start={cpu:.3f}')
print('tsdb_allocated_bytes=', sum(p.stat().st_blocks * 512 for p in Path('tsdb').rglob('*') if p.is_file()))
PY
