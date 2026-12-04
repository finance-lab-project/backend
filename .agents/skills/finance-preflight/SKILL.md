---
name: finance-preflight
description: Check a Finance Lab task's pinned source, dependencies and verification environment before coding, QA or release evidence collection.
---

1. Resolve each named repository and full input SHA. Read the repository's AGENTS.md, the assigned role and the relevant files at that revision. Check the target branch, issue claim and existing PR.
2. Identify the local test command, its toolchain and the hosted check from the repository. Check access to any required synthetic fixture or accepted design revision. Keep production credentials and private financial data outside the task.
3. Return a short evidence record with the revision, checks available, missing prerequisite and owner. Use hosted CI for a supported verification step that is unavailable locally. Continue independent checks and route product or operator decisions to their owner.
