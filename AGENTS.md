# Finance Lab backend contributors

Read the [shared Finance Lab instructions](.github/copilot-instructions.md) together with this file. The shared profiles and skills in this checkout are pinned in [the governance revision](.github/finance-lab-agents.rev).

This repository owns the Java/Spring modular monolith, SQLite persistence, database migrations, versioned Budget API and backend tests. Preserve exact money semantics, month boundaries and behavior on existing data. The hosted `verify` job uses Java 25, Maven verification and the synthetic acceptance suite. Use the actual workflow and pinned fixture for the change.

Use the [product backlog](https://github.com/finance-lab-project/product#product-backlog) for public work. Anton selects the issue. Open one draft PR in each affected repository against `main` with `Refs finance-lab-project/product#N`. Keep one handoff in that issue, including review, checks and merged revisions. Keep it open until all components and required product pins are accepted. Anton marks drafts ready and merges after passing CI and independent Codex or Copilot review on the current head.

Preserve the existing [baseline](https://github.com/finance-lab-project/backend/issues/2), [release decision](https://github.com/finance-lab-project/backend/issues/3) and [cutover record](https://github.com/finance-lab-project/backend/issues/5). Only Anton authorizes production.
