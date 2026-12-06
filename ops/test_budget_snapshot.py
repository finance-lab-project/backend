import importlib.util
from pathlib import Path
import sqlite3
import unittest

spec = importlib.util.spec_from_file_location("snapshot", Path(__file__).with_name("budget-snapshot.py"))
snapshot = importlib.util.module_from_spec(spec)
spec.loader.exec_module(snapshot)


class SnapshotOwnerTests(unittest.TestCase):
    def test_current_and_historical_snapshots_check_only_the_pilot(self):
        ref = dict(month="2024-01", category="food", plan=10, actual=8, opening_buffer=0, yearly_spending=8)
        for owner in (snapshot.PILOT_OWNER, snapshot.LEGACY_PILOT_OWNER):
            with self.subTest(owner=owner), sqlite3.connect(":memory:") as db:
                db.execute("CREATE TABLE category_month(owner, period, category, plan, actual)")
                db.executemany("INSERT INTO category_month VALUES (?, '2024-01', 'food', 10, ?)", [(owner,8), ("other",50)])
                snapshot.check_figures(db, ref)
                other = snapshot.PILOT_OWNER if owner == snapshot.LEGACY_PILOT_OWNER else snapshot.LEGACY_PILOT_OWNER
                db.execute("INSERT INTO category_month VALUES (?, '2024-01', 'food', 10, 8)", (other,))
                with self.assertRaises(snapshot.SnapshotError):
                    snapshot.check_figures(db, ref)
