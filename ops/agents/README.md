# Finance Lab sprint worker

For live status, see the [cutover record for the current development queue](https://github.com/finance-lab-project/finance-lab/issues/245) and the [December 5 release record](https://github.com/finance-lab-project/finance-lab/issues/118) for release operations.

Choose the GitHub issue form for the executor that can perform the acceptance check.

| Issue form | Responsible executor | Scope |
| --- | --- | --- |
| Product sprint work | Mac product worker | Application code, tests and product documentation |
| Infrastructure work | Finance Lab infrastructure executor | Sprint controller, CI, repository operations, release tooling and monitoring |
| Release work | Weekly production release operator | Candidate selection, scheduled promotion and live verification |

Each form has its own start-date heading. Existing product issues use `### Sprint start (Moscow)`. To transfer an open issue, replace that heading with `### Infrastructure start (Moscow)` or `### Release start (Moscow)`, keeping its date, criteria and dependencies. Use exactly one heading. The installed product worker skips both operator forms. For a mixed issue, assign the executor that owns delivery and split out independently deliverable work where needed. Building a backup notification belongs to infrastructure. Running the backup and reporting a production outcome belongs to release.

The infrastructure executor checks its queue hourly using the connected GitHub account. It checks prerequisites, resumes existing work, and delivers repository changes through reviewed PRs. It can prepare a rehearsal or checkpoint for a release operator. The release operator picks up release issues in its existing Saturday window. A queue entry never authorizes an early deployment. Each executor keeps the issue's status comment and board card current. A transfer is queued until the receiving executor actually claims it.

From a trusted checkout, `python3 ops/agents/worker.py --list-queue infrastructure` lists dated, open owner-authored issues, including those waiting on prerequisites. Use `product` or `release` for the other queues. This command only reads GitHub.

### Product worker

Anton authorizes product work by opening a **Product sprint work** issue. Select the release milestone as usual and enter the first date the worker may start, the outcome, acceptance examples, and any prerequisite issues. The worker accepts open issues authored by `anton415` in `finance-lab-project/finance-lab`. A normal issue or a future sprint date does not start an agent. Dates use Moscow time. The controller saves issue status on the Mac before publishing it to project 11 and one updatable issue comment. The controller reconciles blocked issues before scheduling the next worker. Editing a blocked issue's title or description moves it to Todo while it waits for a slot. The worker moves it to In Progress when claimed. Dependencies use Todo. CI, review and allowance waits use In Progress. A blocker requiring maintainer action uses Blocked. The status comment names the responsible party, the next action and any known PR and CI checks. Later polls retry each unfinished publication. The installed GitHub CLI account needs write access to the sprint project to synchronize its Status field. Editing its title or description makes it eligible again.

Every five minutes while the Mac is awake, a local process checks for work. Empty polls use GitHub only. For eligible work it runs the ChatGPT-signed-in Codex CLI with API key environment variables removed. The implementer edits an isolated copy. The reviewer gets a fresh, read-only session and the PR diff after Maven passes. The controller posts the decision through a default-branch workflow using the built-in `github-actions[bot]` identity. Only the review job requests `pull-requests: write` and GitHub supplies its temporary token. The Mac model has no reviewer token. It requires a matching issue branch, PR author, repository, and review commit. GitHub requires a pull request, a successful `verify` check, and an up-to-date branch for merges to main. The sole maintainer can merge after CI. For automated sprint merges the worker also requires the independent review for the current commit. After two ordinary repairs, a fresh repair session receives the review or CI finding and must reproduce it
with a regression test on the existing branch. Two unsuccessful specialist attempts require a scope
or retry decision. An empty implementation diff schedules an independent read-only acceptance review
of the current main revision. Completion requires a successful verify job and evidence for each example.
The controller rechecks the issue and revision before closing redundant work. Failed acceptance feeds
the repair path. Existing checkpoints for both recoverable stops resume on the next eligible poll. The worker does not deploy releases.

### Local verification limits

The implementation decision `ci_required` publishes pending edits and tests through the same PR path as an implementation. The required `verify` job runs on the PR head and supplies its URL and revision to independent review. A failing suite returns to the repair path. When there is no diff to publish and a hosted check still needs to be supplied, the controller assigns its `verification` status to infrastructure. The product issue retains its owner and branch. Infrastructure adds or locates the specific check and records its result in the issue, waking the existing product scheduler. This also recovers earlier installed workers that discarded a temporary patch after reporting a local-only blocker. A real specification decision still follows the normal owner path.

## Install on the Mac

Use the ChatGPT desktop app's Codex CLI, Python 3.9 or later, Git, and an authenticated GitHub CLI for `anton415`. Confirm automatic credit reload is off in ChatGPT **Settings → Usage**. A dedicated checkout at the merged setup revision is sufficient. In GitHub organization **Settings → Actions → General → Workflow permissions**, enable **Allow GitHub Actions to create and approve pull requests**. Verify the same checkbox in the Finance Lab repository settings. Keep the default token permissions read-only. The organization setting can affect repositories that inherit it.

Run these commands from the checkout root.

```sh
python3 ops/agents/install.py --configure-github --auto-reload-is-off
python3 ops/agents/worker.py --check
```

The installer enables squash auto-merge. It installs classic protection on an unprotected main branch and preserves existing rules. The installer and worker verify that the repository permits Actions to approve a PR. Before requesting a merge, the worker matches the bot, decision, commit and review text to the independent local verdict. The required Maven job is `verify` from GitHub Actions. The worker also verifies these settings before handling an issue.

The Mac keeps its worker files and progress under `~/Library/Application Support/FinanceLabSprint`. The installed LaunchAgent is `com.finance-lab.sprint-worker`. GitHub CLI credentials stay on the Mac. The review workflow runs on a standard GitHub-hosted runner and never checks out or executes PR code. The reviewer and implementer share the same ChatGPT allowance. Before each model call the worker checks Codex's account limit response, requires a verified zero paid-credit balance and pauses once reported usage reaches 95% of a window. Unreadable usage, a paid balance, or unavailable authentication causes it to wait. Credit reload must stay off. GitHub and account usage may change between a check and a run.

```sh
launchctl print "gui/$(id -u)/com.finance-lab.sprint-worker"
tail -n 30 "$HOME/Library/Application Support/FinanceLabSprint/worker.log"
```

To stop the worker across logins, unload the agent and remove its plist. Issue and PR history remain on GitHub.

```sh
launchctl bootout "gui/$(id -u)/com.finance-lab.sprint-worker"
rm "$HOME/Library/LaunchAgents/com.finance-lab.sprint-worker.plist"
```

## Product-owner view

On the worker Mac, run `python3 ops/agents/owner_view.py` from a trusted checkout.
The installer also puts `owner_view.py` beside the worker in its private `bin` directory.
It lists due issues across all three lanes. Product reports use the checkpoints that feed project 11 and the latest owner status comment.
A newer published update can release a dependency between worker polls. Infrastructure and release reports
use the owner status comment. New operator reports identify their lane with a separate
`<!-- finance-lab:executor=infrastructure -->` or `<!-- finance-lab:executor=release -->` line below the status marker.
When the issue heading changes, the previous executor’s report remains in the timeline until the receiver reports. Operator heartbeat and earlier
operator transitions are unavailable from that comment. The final section collects outstanding human decisions.
Use `python3 ops/agents/owner_view.py --timeline 84` for one issue's retained transitions,
including after closure. Historical entries describe what the controller reported at the time.
Older installations have only the last transition until the updated worker is installed.
The heartbeat records poll starts. After three missed five-minute intervals it shows as
stale. A long run or sleeping Mac can delay a poll. Issue timestamps independently show the
last transition. The view runs locally using the existing account and repository.

### Owner notifications on the worker Mac

After the updated worker is installed, its normal poll requests a Notification Center
banner for review readiness, completion, a verification request, or a blocker needing
attention. The notice includes the issue, available PR, outcome, responsible party
and next action. Editing a blocked issue's title or body is the existing owner-response
path. The controller requeues it and clears its old prompt. If another transition has
already replaced a notice in the same poll, its banner points to the issue for the
current action.

Read current notices, including completed issues, with
`python3 ops/agents/owner_view.py --notifications`. The existing `--timeline N`
view retains earlier transitions. Delivery uses the Mac's existing notification
settings. A checkpoint reserves one banner attempt before invoking Notification
Center. A crash or suppressed banner can leave only the durable notice in the
local inbox. Replaying a checkpoint does not send another banner.

### Private monthly operating report

Run this on the worker Mac with a private copy of the latest Yandex Cloud Billing
resource-detail CSV for the period. Use a single complete export snapshot, including
any corrections. Restrict its folder ID to the Finance Lab project. Keep inputs and
output outside the checkout, shared artifacts and public issues.

```sh
umask 077
python3 ops/agents/operating_report.py --month 2026-11 --folder "$project_folder" \
  --billing-csv "$private_resource_csv" > "$private_report"
```

Cloud rows use the export's Moscow charge date, resource ID and currency. Known net
charges sum `cost + credit` using decimal arithmetic. Credits already include the
individual discount components. A null resource represents folder-level or unattributed
charges. Missing or invalid amounts count as incomplete rows and the known total covers
only rows with both amounts. An empty list means no matching records. The report
reflects the supplied export, which can be revised before the billing period settles.
[Provider CSV schema](https://yandex.cloud/en/docs/billing/operations/get-folder-report#format)
and [expense definition](https://yandex.cloud/en/docs/billing/usage/api-ref/grpc/ConsumptionCore/getResourceUsageReport).

After the updated worker is installed, each issue-scoped Codex invocation records its
start, role, result and elapsed seconds in the worker's private `runs.sqlite`.
The original allowance preflight still runs before a model invocation. A poll that
waits for allowance, GitHub or CI uses no model and contributes no run. A retry is
another invocation for the same issue, role, specification and target revision.
Repairs count implementation calls with repair feedback or a specialist assignment.
A repair on a new revision can be its first invocation. These counts overlap.

Usage is attributed only from that invocation's completed-turn events. Per-field
sample counts distinguish observed zero, missing and known totals. Failed invocations
have unknown token totals. A killed worker can leave a started run with unknown
duration and result. The ledger contains no prompts, answers or provider credentials.
It covers the installed product worker from installation onward. Other executors,
older sessions and aggregate account limits cannot supply per-issue token counts.
Included-subscription usage has no inferred per-token charge and is reported separately
from cloud expense. Use `--runs PATH` to select another private copy of the ledger.
