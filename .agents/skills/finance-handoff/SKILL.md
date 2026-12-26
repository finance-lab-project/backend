---
name: finance-handoff
description: Prepare, validate or resume a pinned Finance Lab issue handoff when assigning a stage or retrying interrupted work.
---

1. Read the canonical issue and the linked acceptance decisions. Confirm Anton selected this issue. Find its existing handoff, branch and PR before creating anything. Verify the stage owner and dependencies.
2. Record the version 1 handoff fields in the canonical issue. Use the repository's existing manifest format when present.

   | Field | What the next owner needs |
   | --- | --- |
   | Issue, stage, owner | Canonical issue URL, current stage and one executor |
   | Inputs | Repository, full commit SHA, relevant paths and accepted evidence |
   | Scope, dependencies | Included changes, exclusions, prerequisite issues and status |
   | Acceptance, tests | Observable examples, repository commands or hosted jobs |
   | Output, next | PR or review URL, resulting SHA, remaining blocker and next owner |

3. Verify that each source path exists at its specified revision. Run finance-preflight before implementation. If an input moved, reconcile the change and refresh the handoff before assignment.
4. On retry, update the existing handoff and resume its branch or PR. Return the next owner and one concrete action to the coordinator. Anton owns issue selection and the decision to move a draft into review.
