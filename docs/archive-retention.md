# Archive retention review

**December 4 disposition.** The owner moved the legacy repositories into private personal archives. The inventory below records the November 29 review. Historical GitHub links may require owner access. The [repository decision](repository-boundaries.md) identifies the active development and release paths.

On 29 November 2026, all five public archives contained commits outside the active repository’s main history at `a2d0c2f`. Keep the three repositories needed to reconstruct the former application. Preserve the two planning repositories until their open issues and inbound links have a maintained home. This review authorizes no cleanup.

| Public archive | Commits outside active main | Branches | Issues (open / total) | GitHub releases / Git tags | Decision and supporting evidence |
| --- | ---: | ---: | ---: | ---: | --- |
| [app](https://github.com/finance-lab-project/app/tree/43d51524ad1c8938b57624b1a9ee393da72d42e4) | 70 | 17 | 1 / 7 | 0 / 0 | **Keep.** The [active README](../README.md) points to the [archived application](https://github.com/finance-lab-project/app). Architecture evidence cites its commits and PRs. Its Maven application consumes the former Budget module. |
| [budget](https://github.com/finance-lab-project/budget/tree/9551d917d69dcf415fe51a7eda4ae669a2756ec7) | 20 | 8 | 0 / 4 | 0 / 0 | **Keep.** Its POM uses the archived ORM. Its verification project and saved-history scenarios preserve how the former Budget implementation was tested. |
| [orm](https://github.com/finance-lab-project/orm/tree/8daaf91d07d2e30b563322b22a0c6da7545578e5) | 8 | 4 | 0 / 3 | 0 / 0 | **Keep.** It supplies the former Budget module’s PostgreSQL mapper. The active SQLite application has a different persistence implementation. |
| [fire](https://github.com/finance-lab-project/fire/tree/b6eccb02dbef9f82f71cf76f5bf0c9384f85c2da) | 2 | 1 | 1 / 1 | 0 / 0 | **Copy before reconsidering retention.** Preserve the planning README and open issue with provenance. The archived app links here. The README describes a possible future Portfolio adapter. |
| [portfolio](https://github.com/finance-lab-project/portfolio/tree/acbb1d2de166332abc9097c5c098387461776637) | 2 | 1 | 1 / 1 | 0 / 0 | **Copy before reconsidering retention.** Preserve the planning scope and open issue with provenance. The archived app links here, and Portfolio was outside the former Budget release’s runtime dependencies. |

### Evidence and scope

The connected account’s paginated organization search selected archived repositories. The table covers its public results. Private repository decisions are returned to the owner separately. For each public archive, the audit fetched every advertised branch and tag into isolated local refs and counted distinct reachable commit IDs absent from the active main revision. Identical content can appear under different commit IDs after a squash or a copy. Issue counts exclude pull requests and include closed issues in the total. Release counts come from GitHub Releases, separately from Git tags.

The dependency review used the archived READMEs and Maven manifests, the [active POM](../pom.xml) and the [architecture evidence](architecture-evolution/evidence.md). The current POM does not declare the former application, Budget or ORM artifacts. The old dependency chain still matters to anyone reproducing the archived application.

The **copy** decisions are proposals. Before considering deletion, preserve the named artifacts and issue discussions, verify the copies, and account for links from read-only archives. Actual deletion requires separate approval for the exact repository names.
