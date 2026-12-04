#!/usr/bin/env bash
set -euo pipefail
revision=${1:?Pass the full Finance Lab commit SHA}
destination=${2:?Pass a new output directory}
if [[ ! $revision =~ ^[0-9a-f]{40}$ ]] || [[ $(git rev-parse --verify "$revision^{commit}") != "$revision" ]]; then
    echo "The requested revision must be a full commit SHA in this checkout." >&2
    exit 1
fi
if [[ -e $destination ]]; then
    echo "Choose a new output directory to avoid mixing previews." >&2
    exit 1
fi
mkdir -p "$(dirname "$destination")"
output_parent=$(cd "$(dirname "$destination")" && pwd)
destination="$output_parent/$(basename "$destination")"
work=$(mktemp -d "$output_parent/.budget-preview.XXXXXX")
app_pid=''
cleanup() {
    if [[ -n $app_pid ]]; then
        kill "$app_pid" 2>/dev/null || true
        wait "$app_pid" 2>/dev/null || true
    fi
    rm -rf "$work"
}
trap cleanup EXIT
capture="$(cd "$(dirname "$0")" && pwd)/capture.cjs"
export PREVIEW_STARTED_AT="$(date -u +%FT%TZ)"
export CHROME_BIN="${CHROME_BIN:-$(command -v google-chrome)}"
mkdir "$work/source" "$work/result"
git archive "$revision" | tar -x -C "$work/source"
(cd "$work/source" && mvn -B -ntp -DskipTests package)
shopt -s nullglob
jars=("$work"/source/target/*.jar)
if (( ${#jars[@]} != 1 )); then echo "Expected one packaged application" >&2; exit 1; fi
npm install --prefix "$work/tools" --ignore-scripts --no-audit --no-fund playwright-core@1.56.1
export NODE_PATH="$work/tools/node_modules"
export BUDGET_DB="$work/demo.sqlite"
export BUDGET_OWNER_A_PASSWORD="$(openssl rand -hex 16)"
export BUDGET_OWNER_B_PASSWORD="$(openssl rand -hex 16)"
(cd "$work" && exec java --enable-native-access=ALL-UNNAMED -jar "${jars[0]}" \
    --spring.profiles.active=demo --server.address=127.0.0.1 --server.port=0) >"$work/demo.log" 2>&1 &
app_pid=$!
port=''
for attempt in {1..90}; do
    if ! kill -0 "$app_pid" 2>/dev/null; then echo "Demo exited during startup" >&2; exit 1; fi
    port=$(sed -nE 's/.*Tomcat started on port ([0-9]+).*/\1/p' "$work/demo.log" | tail -1)
    if [[ -n $port ]] && curl -fsS "http://127.0.0.1:$port/demo" -o /dev/null 2>/dev/null; then break; fi
    sleep 1
done
if [[ -z $port ]]; then echo "Demo did not start" >&2; exit 1; fi
node "$capture" "$revision" "http://127.0.0.1:$port" "$work/result"
mv "$work/result" "$destination"
