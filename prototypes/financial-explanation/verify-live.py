"""Run the synthetic direct and MCP cases with a signed-in ChatGPT subscription."""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent

SCENARIOS = ("complete", "missing-observation")
PATHS = ("direct", "mcp")
QUESTION = ("Explain the implied opening balance and the balance after the expense. "
            "Cite the synthetic fixture and the supplied figures. Identify any missing input.")


def run_case(scenario, path):
    node = shutil.which("node")
    if not node:
        raise RuntimeError("Node.js is required for the synthetic fixture")
    codex = shutil.which("codex")
    if not codex:
        raise RuntimeError("The signed-in Codex CLI is required for live verification")
    env = {key: os.environ[key] for key in os.environ
           if key not in {"OPENAI_API_KEY", "CODEX_API_KEY", "OPENAI_BASE_URL"}}
    args = [codex, "-a", "never", "exec", "--ignore-user-config", "--ephemeral",
            "--skip-git-repo-check", "--sandbox", "read-only", "--disable", "apps",
            "--disable", "shell_tool", "--disable", "unified_exec", "-c", 'web_search="disabled"',
            "-c", 'model_provider="openai"', "-c", 'forced_login_method="chatgpt"', "--json"]
    if path == "direct":
        figures = subprocess.check_output(
            [node, "-e", "console.log(JSON.stringify(require('./fixture.cjs')"
             ".readOpeningBalance({scenario: process.argv[1]})))", scenario], cwd=HERE, text=True)
        prompt = f"{QUESTION} Use only these figures, without tools.\n{figures}"
    else:
        args += ["-c", "mcp_servers.fixture.command=" + json.dumps(node),
                 "-c", "mcp_servers.fixture.args=" + json.dumps([str(HERE / "mcp-server.cjs")]),
                 "-c", 'mcp_servers.fixture.enabled_tools=["read_opening_balance"]',
                 "-c", "mcp_servers.fixture.required=true"]
        prompt = (f"Read scenario {scenario} once with the fixture server's read_opening_balance tool. "
                  f"Use only the returned figures. {QUESTION}")
    with tempfile.TemporaryDirectory() as work:
        output = Path(work, "answer.txt")
        result = subprocess.run(args + ["-o", str(output), "-"], cwd=work, env=env, input=prompt,
                                text=True, stdout=subprocess.PIPE, timeout=240, check=True)
        answer = output.read_text().strip()
    events = [json.loads(line) for line in result.stdout.splitlines() if line.strip()]
    turns = [e for e in events if e.get("type") == "turn.completed"]
    if len(turns) != 1 or not answer:
        raise RuntimeError("No completed model turn with an answer")
    calls = []
    for event in events:
        if event.get("type") != "item.completed":
            continue
        item = event["item"]
        if item["type"] in ("reasoning", "agent_message", "plan", "todo_list"):
            continue
        if item["type"] != "mcp_tool_call" or item.get("server") != "fixture":
            raise RuntimeError("Unexpected model action: " + item["type"])
        if (item.get("tool") != "read_opening_balance" or item.get("arguments") != {"scenario": scenario}
                or item.get("status") != "completed" or item.get("error")
                or (item.get("result") or {}).get("isError")):
            raise RuntimeError("The expected synthetic fixture read did not complete")
        calls.append(item)
    if len(calls) != (1 if path == "mcp" else 0):
        raise RuntimeError("Unexpected fixture tool call count")
    return {"scenario": scenario, "path": path, "answer": answer, "completed_model_turns": len(turns),
            "mcp_calls": len(calls), "usage": turns[0].get("usage"),
            "underlying_model_request_count": None, "price_per_call": None}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=SCENARIOS)
    parser.add_argument("--path", choices=PATHS)
    options = parser.parse_args()
    try:
        for scenario in ([options.scenario] if options.scenario else SCENARIOS):
            for path in ([options.path] if options.path else PATHS):
                print(json.dumps(run_case(scenario, path), ensure_ascii=False), flush=True)
    except (RuntimeError, OSError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
