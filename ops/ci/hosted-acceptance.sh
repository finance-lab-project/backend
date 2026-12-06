#!/usr/bin/env bash
set -euo pipefail
shopt -s nullglob
evidence_dir="$PWD/target/acceptance-evidence"
mkdir -p "$evidence_dir"
revision=$(git rev-parse HEAD)
printf '%s\n' "$revision" > "$evidence_dir/revision.txt"
unit_tests=(src/test/js/*.test.cjs)
if (( ${#unit_tests[@]} )); then
    node --test "${unit_tests[@]}" | tee "$evidence_dir/javascript.tap"
fi

# MarchBudgetTest prints only synthetic aggregate measurements for this scenario.
for report in target/surefire-reports/TEST-*.xml; do
    python3 - "$report" "$evidence_dir" <<'PY'
from pathlib import Path
import sys
import xml.etree.ElementTree as ET
for case in ET.parse(sys.argv[1]).iter("testcase"):
    if case.get("name") == "measuresSyntheticScreenTraffic" and case.find("system-out") is not None:
        lines = (case.findtext("system-out") or "").splitlines()
        start = next((i for i, line in enumerate(lines) if line.startswith("Synthetic workload release=")), None)
        if start is not None:
            selected = [lines[start]] + [line for line in lines[start+1:] if " p50Ms=" in line and " p95Ms=" in line]
            Path(sys.argv[2], "workload.txt").write_text("\n".join(selected) + "\n")
PY
done

work=$(mktemp -d)
app_pid=''
cleanup() {
    if [[ -n "$app_pid" ]]; then kill "$app_pid" 2>/dev/null || true; wait "$app_pid" 2>/dev/null || true; fi
    rm -rf "$work"
}
trap cleanup EXIT
export BUDGET_OWNER_A_PASSWORD="$(openssl rand -hex 16)"
export BUDGET_OWNER_B_PASSWORD="$(openssl rand -hex 16)"
export ACCEPTANCE_EVIDENCE="$evidence_dir"
export CHROME_BIN="$(command -v google-chrome)"
"$CHROME_BIN" --version | tee "$evidence_dir/chrome.txt"
packages=(playwright-core@1.56.1)
audit_tests=(src/test/lighthouse/*.test.cjs)
if (( ${#audit_tests[@]} )); then packages+=(lighthouse@12.8.2); fi
npm install --prefix "$work/tools" --ignore-scripts --no-audit --no-fund "${packages[@]}"
export NODE_PATH="$work/tools/node_modules"
export PATH="$work/tools/node_modules/.bin:$PATH"

jars=(target/*.jar)
if (( ${#jars[@]} != 1 )); then echo "Expected one Maven-built application JAR" >&2; exit 1; fi
mvn --batch-mode --no-transfer-progress dependency:build-classpath \
    -DincludeScope=runtime "-Dmdep.outputFile=$work/runtime-classpath"
python3 ops/ci/check-packaged-notices.py "${jars[0]}" "$work/runtime-classpath" \
    | tee "$evidence_dir/packaged-notices.txt"

start_app() {
    local profile="$1" port="$2"
    export BUDGET_DB="$work/$profile.sqlite"
    export ACCEPTANCE_BASE_URL="http://127.0.0.1:$port"
    java --enable-native-access=ALL-UNNAMED -jar "${jars[0]}" "--spring.profiles.active=$profile" \
        --server.address=127.0.0.1 "--server.port=$port" >"$work/$profile.log" 2>&1 &
    app_pid=$!
    for attempt in {1..90}; do
        if ! kill -0 "$app_pid" 2>/dev/null; then echo "$profile process exited during startup" >&2; return 1; fi
        if curl -fsS "$ACCEPTANCE_BASE_URL/login" -o /dev/null 2>/dev/null; then return; fi
        sleep 1
    done
    echo "$profile did not become ready" >&2
    return 1
}

start_app fixture 18766
bash "${OBSERVABILITY_CHECKOUT:-target-dependencies/observability}/ops/monitoring/staging.sh"
node --test src/test/fixture/contributor-package.test.cjs | tee "$evidence_dir/contributor-fixture.tap"
test -s "$BUDGET_DB"
kill "$app_pid"
wait "$app_pid" || true
app_pid=''

start_app demo 18765
browser_tests=(src/test/browser/*.test.cjs)
node --test --test-concurrency=1 --test-reporter=tap "${browser_tests[@]}" "${audit_tests[@]}" | tee "$evidence_dir/browser.tap"
printf 'Hosted verification passed for %s\n' "$revision"
