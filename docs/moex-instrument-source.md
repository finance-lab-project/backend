# Moscow Exchange instrument reference data

The source reviewed for issue #88 is Moscow Exchange's Information and Statistical Server (ISS) securities directory, with `iss/securities.json` as the candidate lookup endpoint for ticker, ISIN, name and instrument classification.

The [Russian ISS terms](https://www.moex.com/a2193) permit familiarization and require an agreement with Moscow Exchange for other uses. The [Moscow Exchange website agreement, section 4](https://www.moex.com/a7156) also restricts redistribution and public availability of market data.

| Product use | Verification |
| --- | --- |
| Private ledger lookup, in-app display and retention of an ISS identifier on a saved transaction | The published familiarization permission has been verified. No agreement covering these product uses has been verified. |
| Public demo lookup, display and distribution of ISS reference fields | No public display or redistribution permission has been verified. |
| Public demo and CI lookup, display and saved identifiers from the bundled synthetic catalogue | The fixtures are authored for Finance Lab and contain no ISS data. |

The application bundles a synthetic catalogue for the demo. Live ISS requests and display require verification of the exact reference fields, audiences, storage and display rights under the applicable agreement. The ledger stores the selected synthetic ISIN in the existing instrument field, which is also used for manual entry.

For owner trade imports, set `BUDGET_TRADE_IMPORT_CATALOGUE_FILE` to the path of a local UTF-8 TSV file containing instrument identifiers you are authorized to use and retain. Use one ticker and ISIN per line, separated by a tab, with no header. Matching ignores case. Multiple catalogue rows for the same ISIN identify one instrument. A ticker associated with different ISINs is ambiguous. Include identifiers and ticker mappings appropriate to the dates of the imported trades. If the file is unset, unreadable or malformed, the import retains complete rows with a catalogue-unavailable reason.
