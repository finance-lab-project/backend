---
name: finance-review
description: Review a Finance Lab implementation independently or reconcile a merge receipt against the reviewed revision.
---

1. Identify the implementer from its pinned handoff and commits. Begin after Anton marks the PR ready. Obtain one independent review from Codex or Copilot for this revision. Compare the base and head SHA, issue scope, accepted examples, changed paths and tests.
2. Report reproducible findings with a file or behavior reference. Submit the verdict for the full head SHA and record the actual reviewer separately from the implementer. A request for review is still pending evidence.
3. Check unresolved review threads, the required Actions result and any repository approval requirement. If the head changes, obtain a fresh review from either provider. Leave the merge to Anton.
4. After the authorized merge, compare the first-parent patch to the reviewed change, verify the integrated revision and return the merge SHA and CI evidence for the single sprint receipt.
