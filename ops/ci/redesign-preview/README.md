# Budget redesign preview

The Designer requests a full Finance Lab commit SHA on the current Paperclip issue. Run **Redesign Budget preview** in GitHub Actions with that SHA. Changes to the harness itself also run a preview of the pull request's base revision. The workflow builds a fresh archive of the selected commit, starts the demo with a temporary SQLite database and captures the Russian March 2027 guest Budget. A local run uses the same command on a machine with Java 25, Maven, npm, and Chrome.

```sh
bash ops/ci/redesign-preview/run.sh <full-commit-sha> /tmp/budget-preview-<unique-name>
```

Download the ZIP from the successful job summary. Extract it and open `budget.html#budget` (or open the file and choose **Бюджет**). Resize the window or use the two PNGs at the requested viewport sizes. This read-only offline copy preserves the Budget view. Sign-in and language changes require the original application. The runner checks the grocery row and compares both offline screenshots to the live page before it publishes the files.

Attach desktop.png, phone.png and the preview to the design card. Include the full SHA, manifest and run link, and record when the Designer received them. Lead time starts at the original preview request. The manifest's start/end timestamps cover the build and capture only. Keep participant observations and design approval on the design card.
