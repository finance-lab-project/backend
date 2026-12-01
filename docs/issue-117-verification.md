# Synthetic opening-balance explanation

Run the comparison from the repository root with Node.js. The acceptance tests also use Python 3 to check the live verifier's help without a signed-in account.

```sh
node prototypes/financial-explanation/compare.cjs complete
node prototypes/financial-explanation/compare.cjs missing-observation
node --test src/test/browser/financial-explanation.test.cjs
```

The direct caller invokes the fixture reader in process. The MCP client starts a separate stdio server, initializes the session, discovers its single tool and invokes `read_opening_balance` over JSON-RPC. The tool invokes the same fixture reader. The operation accepts one scenario and returns only its synthetic source reference, currency and three inputs. Both callers pass the returned data to the same offline reference formatter. [MCP tools specification](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)

## Offline observations

| Scenario | Figures received by each caller | Verified explanation on both paths |
| --- | --- | --- |
| Complete | −50,000 RUB recorded net movement, 100,000 RUB observed balance, 5,000 RUB subsequent expense | 100,000 − (−50,000) = 150,000 RUB implied opening balance. 100,000 − 5,000 = 95,000 RUB after the expense. |
| Missing observation | −50,000 RUB recorded net movement, null observed balance, 5,000 RUB subsequent expense | Identifies the missing observed balance and leaves the opening balance and balance after the expense unknown. |

The fixture uses the figures reproduced in Issue #117 and cites the Issue #79 opening-balance example in both explanations. [Issue #79](https://github.com/finance-lab-project/finance-lab/issues/79)

| Path | Fixture reads per scenario | MCP tool calls per scenario | Model calls per scenario | Model usage | Subscription price per call |
| --- | ---: | ---: | ---: | --- | --- |
| Direct | 1 | 0 | 0 | Unavailable | Unavailable |
| MCP | 1 | 1 | 0 | Unavailable | Unavailable |

The fixture reader counts successful reads where they occur. The MCP server reports its process-local read count in response metadata and the client counts each outgoing `tools/call`, including rejected calls. Initialization and discovery are protocol exchanges. The acceptance test checks that discovery exposes only `read_opening_balance` and that a rejected write call does not read the fixture. These counts describe offline execution. No model cost estimate was made.

## Model-backed verification on December 1, 2026

The owner ran the signed-in Mac verifier at `8a2167b` against the Issue #79 synthetic fixture. Four isolated conversations returned answers. The table and [four JSON records](evidence/issue-117-live-2026-12-01.jsonl) were transcribed from the terminal screenshot supplied by the owner.

| Scenario | Path | Answer against the fixture | Completed turns | MCP reads | Input tokens | Cached input tokens | Output tokens |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| Complete | Direct | 150,000 RUB opening, 95,000 RUB after the expense | 1 | 0 | 20,944 | 10,368 | 130 |
| Complete | MCP | 150,000 RUB opening, 95,000 RUB after the expense | 1 | 1 | 63,233 | 52,096 | 217 |
| Missing observation | Direct | Identified the missing balance. Supplied formulas and an explicitly hypothetical zero-balance example. | 1 | 0 | 20,951 | 10,368 | 129 |
| Missing observation | MCP | Identified the missing balance, supplied formulas and left both amounts unknown. | 1 | 1 | 63,243 | 41,600 | 183 |

Both complete answers cited the fixture and used 100,000 − (−50,000) and 100,000 − 5,000. Both missing-observation answers kept the actual amounts unknown. The direct answer's extra example is conditional and is not an observed account balance. MCP obtained the figures through one read per conversation. The direct path received them in its prompt. MCP used more input tokens in these two runs. The CLI reported zero cache-write and reasoning-output tokens across all four runs. The underlying model request counts and subscription prices per call were unavailable.

### Run the live comparison

On a Mac with Python 3, Node.js and the Codex CLI signed in with ChatGPT, run the following from the checkout for PR #152.

```sh
set -o pipefail
python3 prototypes/financial-explanation/verify-live.py | tee issue-117-live.jsonl
```

Each case starts a separate temporary conversation with the CLI configured to require ChatGPT login. The verifier clears API key and endpoint overrides from the CLI environment. The direct prompt receives the fixture reader's figures. The MCP prompt receives the scenario name and obtains the figures through the local read-only tool. Each completed case prints one JSON record containing the answer, completed turns, tool calls and CLI-reported token usage. Compare the answers with the two expected outcomes above. The CLI does not expose a per-request price or an underlying model request count. To repeat just one case, pass, for example, `--scenario missing-observation --path mcp`.
