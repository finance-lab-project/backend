"""Build a single public HTML file from a local pilot probe and verified release receipts."""
import argparse
import datetime as dt
import http.client
import json
import os
import re
import tempfile
import time
from pathlib import Path

RELEASE_URL = "https://github.com/finance-lab-project/finance-lab/releases/tag/"


def release_history(path):
    receipts = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(receipts, list):
        raise ValueError("Expected a release history array")
    history = []
    for receipt in receipts:
        version = receipt["version"]
        date = dt.date.fromisoformat(receipt["date"]).isoformat()
        if not isinstance(version, str) or not re.fullmatch(r"v[0-9]{1,6}(\.[0-9]{1,6}){2}", version):
            raise ValueError("Invalid verified release tag")
        history.append((date, version))
    # Receipts are appended in deployment order, including rollbacks.
    return history[-20:][::-1]


def probe(port):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    start = time.monotonic()
    try:
        conn.request("GET", "/login")
        with conn.getresponse() as response:
            available = response.status == 200
        return available, round((time.monotonic() - start) * 1000)
    except (OSError, http.client.HTTPException):
        return False, None
    finally:
        conn.close()


def render(observed, available, elapsed, history):
    rows = "".join(f'<li>{day} · <a href="{RELEASE_URL}{tag}">{tag}</a></li>'
                   for day, tag in history)
    version = history[0][1] if history else "Unknown"
    status = "Available" if available else "Unavailable"
    latency = f"{elapsed} ms" if elapsed is not None else "Unknown"
    return f"""<!doctype html>
<html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<meta http-equiv="refresh" content="60"><title>Finance Lab status</title>
<style>body{{max-width:42rem;margin:3rem auto;padding:0 1rem;font:1rem/1.6 system-ui}}
dt{{font-weight:bold}}dd{{margin:0 0 1rem}}</style>
<main><h1>Finance Lab status</h1>
<p id="status">Freshness unknown</p>
<dl><dt>Last observation (UTC)</dt><dd><time>{observed.isoformat()}</time></dd>
<dt>Last pilot login probe</dt><dd>{status}</dd>
<dt>Response time to headers</dt><dd>{latency}</dd>
<dt>Last verified deployed version</dt><dd>{version}</dd></dl>
<h2>Verified release history</h2><ul>{rows}</ul></main>
<script>
function update() {{
  const age = Date.now() - Date.parse(document.querySelector('time').textContent);
  document.querySelector('#status').textContent = age >= 0 && age < 180000
    ? 'Current · {status}' : 'Stale · current availability unknown';
}}
update();
setInterval(update, 1000);
</script></html>
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--releases", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--port", type=int, default=18084)
    args = parser.parse_args()
    history = release_history(args.releases)
    observed = dt.datetime.now(dt.timezone.utc)
    available, elapsed = probe(args.port)
    html = render(observed, available, elapsed, history)
    with tempfile.NamedTemporaryFile(dir=args.output.parent, delete=False) as tmp:
        name = tmp.name
    try:
        Path(name).write_text(html, encoding="utf-8")
        os.chmod(name, 0o644)
        os.replace(name, args.output)
    finally:
        Path(name).unlink(missing_ok=True)


if __name__ == "__main__":
    main()
