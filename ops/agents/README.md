# Development intake

Use the [product backlog](https://github.com/finance-lab-project/product#product-backlog) for new work. Anton selects the issue and merges reviewed contributions. Record each component PR, its verified revision and remaining dependencies in that issue.

The [cutover record](https://github.com/finance-lab-project/finance-lab/issues/245) preserves the previous handoffs. The [legacy worker procedure](https://github.com/finance-lab-project/backend/blob/d0671edae70c4536385d3029d6fd70abc3e0026b/ops/agents/README.md) is historical. Keep automatic pickup and merge disabled. [Retirement tracking](https://github.com/finance-lab-project/product/issues/89) covers the remaining automation.

## Historical product-owner view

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
