"""Private monthly cloud expense and included-subscription run coverage."""
import argparse
import csv
import datetime as dt
import json
import sqlite3
from collections import defaultdict
from contextlib import closing
from decimal import Decimal, InvalidOperation
from pathlib import Path

MOSCOW = dt.timezone(dt.timedelta(hours=3))
SCHEMA = """CREATE TABLE IF NOT EXISTS runs (
    id INTEGER PRIMARY KEY, started TEXT NOT NULL, issue INTEGER NOT NULL,
    role TEXT NOT NULL, operation TEXT NOT NULL, repair INTEGER NOT NULL,
    result TEXT, seconds REAL, input_tokens INTEGER, output_tokens INTEGER)"""


def begin_run(database, issue, role, operation, repair):
    # The worker already holds the exclusive poll lock and uses a private root.
    with closing(sqlite3.connect(database)) as db, db:
        db.execute(SCHEMA)
        return db.execute("INSERT INTO runs(started,issue,role,operation,repair) VALUES(?,?,?,?,?)",
                          (dt.datetime.now(MOSCOW).isoformat(), issue, role, operation, int(repair))).lastrowid


def end_run(database, run, result, seconds, tokens):
    with closing(sqlite3.connect(database)) as db, db:
        db.execute("UPDATE runs SET result=?, seconds=?, input_tokens=?, output_tokens=? WHERE id=?",
                   (result, seconds, *tokens, run))


def turn_tokens(stream):
    totals = [0, 0]
    found = False
    stream.seek(0)
    for line in stream:
        try:
            event = json.loads(line)
        except (ValueError, UnicodeError):
            return None, None
        if not isinstance(event, dict):
            return None, None
        if event.get("type") != "turn.completed":
            continue
        found = True
        usage = event.get("usage")
        for i, key in enumerate(("input_tokens", "output_tokens")):
            value = usage.get(key) if isinstance(usage, dict) else None
            if type(value) is not int or value < 0:
                totals[i] = None
            elif totals[i] is not None:
                totals[i] += value
    return tuple(totals) if found else (None, None)


def cloud_expense(stream, folder, month):
    rows = csv.DictReader(stream)
    required = {"folder_id", "resource_id", "date", "currency", "cost", "credit"}
    if not required.issubset(rows.fieldnames or []):
        raise ValueError("Expected a Yandex per-resource expense CSV.")
    groups = defaultdict(lambda: {"rows": 0, "missing_amount_rows": 0, "known_net_charge": Decimal(0)})
    for row in rows:
        if row["folder_id"] != folder:
            continue
        if dt.date.fromisoformat(row["date"]).strftime("%Y-%m") != month:
            continue
        currency = row["currency"]
        if currency not in {"RUB", "KZT", "USD"}:
            raise ValueError("Missing or unsupported billing currency.")
        group = groups[(currency, row["resource_id"] or None)]
        group["rows"] += 1
        try:
            cost, credit = (Decimal(row[key]) for key in ("cost", "credit"))
            if not cost.is_finite() or not credit.is_finite():
                raise InvalidOperation
        except (InvalidOperation, TypeError):
            group["missing_amount_rows"] += 1
            continue
        group["known_net_charge"] += cost + credit
    result = []
    for (currency, resource), group in groups.items():
        known = group["rows"] - group["missing_amount_rows"]
        result.append(dict(group, currency=currency, resource=resource,
                           known_net_charge=str(group["known_net_charge"]) if known else None))
    return result


def included_usage(database, month):
    if not database.is_file():
        return {"ledger_available": False, "issues": []}
    groups = {}
    # Determine repeat attempts across month boundaries before filtering by month.
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        db.row_factory = sqlite3.Row
        rows = db.execute("""SELECT * FROM (
            SELECT *, ROW_NUMBER() OVER(PARTITION BY issue,role,operation ORDER BY id) AS attempt
            FROM runs) WHERE substr(started,1,7)=? ORDER BY issue, role, id""", (month,))
        for row in rows:
            key = row["issue"], row["role"]
            group = groups.setdefault(key, {"issue": key[0], "role": key[1], "runs": 0, "retries": 0,
                                            "repairs": 0, "failed": 0, "unfinished": 0})
            group["runs"] += 1
            group["retries"] += row["attempt"] > 1
            group["repairs"] += row["repair"]
            group["failed"] += row["result"] == "failed"
            group["unfinished"] += row["result"] is None
            for field in ("seconds", "input_tokens", "output_tokens"):
                sample = group.setdefault(field, {"known_total": None, "samples": 0, "missing": 0})
                if row[field] is None:
                    sample["missing"] += 1
                else:
                    sample["samples"] += 1
                    sample["known_total"] = (sample["known_total"] or 0) + row[field]
    return {"ledger_available": True, "issues": list(groups.values())}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--billing-csv", type=Path, required=True)
    parser.add_argument("--folder", required=True)
    parser.add_argument("--month", required=True)
    parser.add_argument("--runs", type=Path, default=Path.home() /
                        "Library/Application Support/FinanceLabSprint/runs.sqlite")
    args = parser.parse_args()
    try:
        month = dt.date.fromisoformat(args.month + "-01").strftime("%Y-%m")
        if not args.folder.strip() or month != args.month:
            raise ValueError
        with args.billing_csv.open(encoding="utf-8-sig", newline="") as stream:
            charges = cloud_expense(stream, args.folder, month)
        report = {"month_moscow": month, "folder_id": args.folder, "cloud_actuals": charges,
                  "included_subscription_usage": included_usage(args.runs, month)}
    except (OSError, ValueError, TypeError, csv.Error, sqlite3.Error):
        parser.exit(1, "Could not read the private billing or run data. Check the inputs and schemas.\n")
    print(json.dumps(report, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
