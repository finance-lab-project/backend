[![Build and tests](https://github.com/finance-lab-project/backend/actions/workflows/verify.yml/badge.svg?branch=main&event=push)](https://github.com/finance-lab-project/backend/actions/workflows/verify.yml?query=branch%3Amain+event%3Apush) [![Latest release](https://img.shields.io/github/v/release/finance-lab-project/finance-lab?label=latest%20release)](https://github.com/finance-lab-project/finance-lab/releases/latest)

# Finance Lab

Plan a month in rubles, review spending for the year, track investment balances and income, and measure progress toward financial independence. Finance Lab runs on desktop and phone with a Russian-language interface. It uses Java 25, Spring Boot, Thymeleaf and SQLite.

[Try the demo](#run-the-local-fixture) · [Latest published release](https://github.com/finance-lab-project/finance-lab/releases/latest) · [Architecture decision](https://github.com/finance-lab-project/docs/blob/main/docs/implementation-approach.md)

![Finance Lab’s monthly Budget screen in Russian, showing the March 2027 demo budget and category spending.](https://github.com/finance-lab-project/docs/raw/main/docs/images/march-budget.png)

[Finance Lab v0.4.0](https://github.com/finance-lab-project/finance-lab/releases/tag/v0.4.0) is live in the single-owner pilot. Budget carries category balances into the next month and handles the January rollover. Investments tracks month-end balances and credited income alongside Budget contributions. FIRE shows progress toward separate capital and monthly passive-income goals.

## Run the local fixture

Try the published v0.4.0 demo with JDK 25, curl, OpenSSL, shasum and a POSIX shell. The example creates a separate temporary directory and a fresh SQLite database. It runs with synthetic data and two disposable accounts.

```sh
demo_dir="$(mktemp -d)" && cd "$demo_dir" || exit 1
release_url="https://github.com/finance-lab-project/finance-lab/releases/download/v0.4.0"
curl -fLO "$release_url/finance-lab-0.4.0.jar" &&
  curl -fLO "$release_url/finance-lab-0.4.0.jar.sha256" &&
  shasum -a 256 -c finance-lab-0.4.0.jar.sha256 || exit 1
export BUDGET_DB="$demo_dir/demo.sqlite"
export BUDGET_OWNER_A_PASSWORD="$(openssl rand -hex 12)"
export BUDGET_OWNER_B_PASSWORD="$(openssl rand -hex 12)"
printf 'owner-a password: %s\n' "$BUDGET_OWNER_A_PASSWORD"
java --enable-native-access=ALL-UNNAMED -jar finance-lab-0.4.0.jar --spring.profiles.active=demo
```

Open [the local budget](http://127.0.0.1:8080/) and sign in as `owner-a` with the printed password. March 2027 opens with 50,000 ₽ of actual income, 10,000 ₽ of investment contributions and 6,000 ₽ spent on food. Choose **Редактировать** to change a figure, then **Сохранить** to see the updated month. Stop the app with Ctrl+C. For a source build, empty budget or two-device walkthrough, see the [fixture guide](https://github.com/finance-lab-project/docs/blob/main/docs/budget-pilot-guide.md#run-the-local-fixture).

## Contributing

Search [product issues](https://github.com/finance-lab-project/product/issues) before [opening a request](https://github.com/finance-lab-project/product/issues/new?template=work.yml&labels=component%3Abackend). Describe one outcome and list all affected components. Use the [private reporting form](https://github.com/finance-lab-project/finance-lab/security/advisories/new) for sensitive reports.

Fork and clone the repository, then create a branch from `main`. Follow the [source build and local run instructions](https://github.com/finance-lab-project/docs/blob/main/docs/budget-pilot-guide.md#run-the-local-fixture) with JDK 25 and Maven 3.9 or newer. Use the synthetic demo to reproduce the behavior and check your change.

Open a draft PR against `main` with `Refs finance-lab-project/product#N` and your verification results. Keep that issue open until the full outcome is accepted. See the [product review and merge rules](https://github.com/finance-lab-project/product#product-backlog). Include a regression test for behavior changes and use synthetic data in examples and screenshots.

Finance Lab source and documentation are licensed under the [MIT License](LICENSE) (SPDX `MIT`). Retain applicable copyright, license and attribution notices for third-party components, including those carried in dependency JARs. If your change adds third-party code, assets or data, document the source and applicable terms and include any required notices. See the existing [Moscow Exchange](https://github.com/finance-lab-project/docs/blob/main/docs/moex-instrument-source.md) and [Sber](https://github.com/finance-lab-project/docs/blob/main/docs/sber-retail-savings-source.md) source assessments.

Report suspected vulnerabilities privately using the instructions in [SECURITY.md](SECURITY.md).

### Hosted acceptance checks

The [Build and tests workflow](https://github.com/finance-lab-project/backend/actions/workflows/verify.yml) runs on pull requests targeting `main`. Its required `verify` job runs Maven verification with the versions in the POM. It checks the packaged runtime dependencies against the original Maven JARs and records their notice files. It starts the built JAR with the `fixture` profile and a fresh temporary database, signs in with both disposable accounts, and checks their empty budgets. The job also runs the Node tests in `src/test/js` and starts the seeded demo separately for `src/test/browser` and, when present, `src/test/lighthouse`. Browser tests can reuse `demoPage` and `signIn` from `src/test/browser/fixture.cjs`. If Maven Central, loopback sockets or Chromium are unavailable locally, use the workflow results for the tested revision.

## Documentation

[Wiki home](https://github.com/finance-lab-project/finance-lab/wiki) is a short guide to the demo, architecture and release process.

- [Budget scope](https://github.com/finance-lab-project/docs/blob/main/docs/product-scope.md) and [monthly workflow with examples](https://github.com/finance-lab-project/docs/blob/main/docs/budget-v1-user-journey.md)
- [Workbook acceptance map](https://github.com/finance-lab-project/docs/blob/main/docs/workbook-acceptance-map.md)
- [Screen designs](https://github.com/finance-lab-project/docs/blob/main/docs/budget-v1-screen-sketches.md) and [prototype walkthrough](https://github.com/finance-lab-project/docs/blob/main/docs/budget-v1-prototype-review.md)
- [Implementation decision](https://github.com/finance-lab-project/docs/blob/main/docs/implementation-approach.md) and [product workflow](https://github.com/finance-lab-project/product#product-backlog)

## Releases

[Published releases](https://github.com/finance-lab-project/finance-lab/releases) include the deployed revision, user-visible changes, JAR and checksum. The [weekly release procedure](https://github.com/finance-lab-project/docs/blob/main/docs/budget-pilot-guide.md#releases) covers the Saturday backup, deployment verification and recovery. The [v0.4.0 delivery baseline](https://github.com/finance-lab-project/finance-lab/issues/63) records how long the six shipped features took to reach production.

## Run the private pilot

The [private pilot runbook](https://github.com/finance-lab-project/docs/blob/main/docs/private-pilot.md) covers owner sign-in, the persistent database and the systemd service. The [backup procedure](https://github.com/finance-lab-project/docs/blob/main/docs/sqlite-backup.md) covers the weekly SQLite backup.

<a id="issue-9-verification--14-november-2026"></a>

[November 2026 phone, browser and persistence checks](https://github.com/finance-lab-project/docs/blob/main/docs/budget-pilot-guide.md#issue-9-verification--14-november-2026)

## Development layout

The [repository decision](https://github.com/finance-lab-project/docs/blob/main/docs/repository-boundaries.md) describes where the first React and Budget API changes belong and how they will move into dedicated repositories.
