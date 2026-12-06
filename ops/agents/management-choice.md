# Choosing how to manage agent-led development

**Decision proposed for #99, 29 November 2026.** Keep the Mac controller as the sole product scheduler and GitHub Issues and project 11 as the shared tracker. Use the [read-only owner view](owner_view.py), merged in PR #137, to see which issues need a decision across all three lanes. It can read a checkpoint without claiming a second copy of the work. The current constraint is one repository, one active product issue and one existing ChatGPT subscription.

## What happens when the owner has to decide?

The fixture in [test_management_trace.py](test_management_trace.py) exercises the status and issue-edit code and the owner view from main revision `e73f10d`. The example issue concerns rounding a synthetic amount. Run `python3 -m unittest discover -s ops/agents -p test_management_trace.py -v` from the repository root.

| Transition | Evidence in the replay |
| --- | --- |
| Claim | The controller opens one marked issue comment and projects In Progress. |
| Review | The same comment links the synthetic PR and names the next action. |
| Blocker | Missing precision moves the card to Blocked and adds the precision request to the owner view’s human-decision queue. The fixture discards the local comment acknowledgement after publication and reloads the checkpoint. Matching remote content prevents a second write. |
| Owner decision | Editing the issue body to specify two decimal places changes the specification digest. The controller clears the block, replaces the obsolete prompt and reports Todo. The human-decision queue is empty on the next read. |
| Completion | After a simulated second claim and review, the fixture publishes Done twice. Across the trace there is one comment creation, six edits and seven board publications. The repeated completion produces zero additional writes. |

The replay uses local fake board and comment destinations. It measures publication behavior. CI, independent review and merge are inputs to this example. In live operation a verified head and the review rules still govern completion. The other platforms below were evaluated against this same trace from their documentation. Resource figures are vendor examples, and operating costs are qualitative.

## Alternatives for the same incident

| Option and role | What the owner would see | Recovery and duplicate delivery | License, resources and operating work |
| --- | --- | --- | --- |
| Existing worker plus custom read-only view | The issue, PR and current action stay together. The view shows heartbeat and decision history where checkpoints retain them. | The worker owns the spec digest and delivery receipts. The view can be rebuilt from those records. Older checkpoints and operator comments have limited history. | Reuses the Mac, Python, existing GitHub checks and subscription. No additional service license or database. Maintainer owns the Python code, Mac availability and checkpoint storage. |
| OpenProject Community, project tracking | A work package could show the claim, review, blocked status and owner decision to a planning team. | An adapter would have to map the issue to a stable work-package ID and reconcile updates after an outage. The Mac would still own review and resumption. Two editable trackers would need an authority rule. | Free GPLv3 community edition. A small vendor example includes PostgreSQL, web and background workers and 20 GB of disk before attachments. Adds hosting, patching, backups and synchronization. |
| n8n, integration orchestration | An execution could expose the GitHub event, decision branch and failed delivery step. A link back to the issue would give the owner review context. | Failed executions can replay prior input. A wrapper would need to identify the issue, head and transition and consult delivery receipts before repeating a GitHub write. Keep the Mac as the only model executor. | Community code is largely under the Sustainable Use License for internal or personal use, with enterprise exclusions. Self-hosting adds a runtime, persistent execution data, backups and connector maintenance. |
| Camunda 8, process orchestration | A process instance could show a review task, an owner task for precision and the transition to completion. An exhausted technical retry becomes an incident. | Job timeouts can redeliver work. A GitHub job worker would still need an idempotent write and a current-head check before resuming. | A local development evaluation is possible. Production use needs an applicable license. Operating a persistent orchestration cluster and a custom job worker adds more maintenance than the current single-issue flow. |

All four designs can leave model calls behind the signed-in Mac CLI. The alternatives require integration code to preserve that boundary and respect allowance pauses. An API-key model node would introduce a separate billing path. The least costly improvement for this trace is to expose the existing receipts and owner actions while retaining one place that may resume work. Revisit the choice if multiple teams need a shared planning system or independent long-running processes require coordinated recovery.

### Evidence

- [Controller and board contracts](README.md), [status publisher](board_status.py), [worker](worker.py), [owner-view PR](https://github.com/finance-lab-project/finance-lab/pull/137)
- [OpenProject Community](https://community.openproject.org/projects/openproject), [system requirements and sizing examples](https://www.openproject.org/docs/installation-and-operations/system-requirements/)
- [n8n license](https://github.com/n8n-io/n8n/blob/master/LICENSE.md), [execution history and retries](https://docs.n8n.io/workflows/executions/all-executions/)
- [Camunda job workers and redelivery](https://docs.camunda.io/docs/components/concepts/job-workers/), [incidents](https://docs.camunda.io/docs/components/concepts/incidents/), [licensing](https://camunda.com/blog/2024/10/camunda-licensing-what-you-need-to-know/)
