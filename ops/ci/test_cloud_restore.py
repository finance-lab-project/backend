"""Rehearse the SQLite backup and protected restore with synthetic data and loopback S3."""

import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from uuid import uuid4

import boto3
from moto.server import ThreadedMotoServer


ROOT = Path(__file__).resolve().parents[2]
BACKUP = ROOT / "ops/backup-budget"
SNAPSHOT = ROOT / "ops/budget-snapshot.py"
RECEIPT = re.compile(
    r"^Weekly budget backup verified\. Object key: (database/sqlite/[\w.-]+\.sqlite\.age)"
    r" SHA-256: ([0-9a-f]{64})$", re.MULTILINE
)
REFERENCE = {
    "month": "2020-03", "category": "food", "plan": 4000, "actual": 2500,
    "opening_buffer": -1500, "yearly_spending": 8000,
}


class RestoreRehearsal(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.source = self.work / "source.sqlite"
        credentials = self.work / "backup-config"
        credentials.mkdir()
        self.recovery = self.work / "recovery"
        self.recovery.mkdir()
        self.identity = self.recovery / "age-identity"
        self.backup_reference = credentials / "reference.json"
        self.restore_reference = self.recovery / "reference.json"
        for reference in (self.backup_reference, self.restore_reference):
            reference.write_text(json.dumps(REFERENCE))

        with sqlite3.connect(self.source) as db:
            db.execute("PRAGMA foreign_keys = ON")
            db.executescript((ROOT / "src/main/resources/sql/init/schema.sql").read_text())
            db.executemany(
                "INSERT INTO category_month (owner, period, category, plan, actual)"
                " VALUES ('pilot-owner', ?, 'food', 4000, ?)",
                [("2020-02", 5500), ("2020-03", 2500)],
            )
        server = ThreadedMotoServer(ip_address="127.0.0.1", port=0, verbose=False)
        server.start()
        self.addCleanup(server.stop)
        host, port = server.get_host_and_port()
        endpoint = f"http://{host}:{port}"
        self.s3 = boto3.client(
            "s3", endpoint_url=endpoint, region_name="us-east-1",
            aws_access_key_id="synthetic", aws_secret_access_key="synthetic",
        )
        self.bucket = f"synthetic-recovery-{uuid4().hex}"
        self.s3.create_bucket(Bucket=self.bucket)
        (credentials / "aws-credentials").write_text(
            "[default]\naws_access_key_id=synthetic\naws_secret_access_key=synthetic\n"
        )
        self.env = {
            "PATH": os.environ["PATH"], "HOME": str(self.work),
            "AWS_EC2_METADATA_DISABLED": "true", "AWS_DEFAULT_REGION": "us-east-1",
            "BUDGET_DB": str(self.source), "RUNTIME_DIRECTORY": str(self.work),
            "CREDENTIALS_DIRECTORY": str(credentials), "S3_ENDPOINT": endpoint,
            "BACKUP_BUCKET": self.bucket,
        }
        self.command("age-keygen", "-o", self.identity)
        recipient = self.command("age-keygen", "-y", self.identity).stdout
        (credentials / "age-recipient").write_text(recipient)

    def command(self, *args, check=True):
        return subprocess.run(args, env=self.env, capture_output=True, text=True, check=check)

    def verified_receipt(self):
        result = self.command("bash", BACKUP)
        matches = RECEIPT.findall(result.stdout)
        self.assertEqual(len(matches), 1, "expected one verified backup receipt")
        return matches[0]

    def restore(self, receipt):
        key, digest = receipt
        archive = self.recovery / "budget.sqlite.age"
        self.s3.download_file(self.bucket, key, str(archive))
        self.assertEqual(hashlib.sha256(archive.read_bytes()).hexdigest(), digest)
        snapshot = self.recovery / "decrypted.sqlite"
        self.command("age", "-d", "-i", self.identity, "-o", snapshot, archive)
        self.command(sys.executable, SNAPSHOT, "check", snapshot, "--reference", self.restore_reference)
        accepted = self.recovery / "accepted.sqlite"
        self.command(sys.executable, SNAPSHOT, "create", snapshot, accepted)
        return accepted

    def test_matching_reference(self):
        receipt = self.verified_receipt()
        self.source.unlink()  # Recovery must use the object named in the receipt.
        accepted = self.restore(receipt)
        self.command(sys.executable, SNAPSHOT, "check", accepted, "--reference", self.restore_reference)
        print("Synthetic restore verified. Simulated publication gate passed.")

    def test_backup_reference_mismatch(self):
        self.backup_reference.write_text(json.dumps({**REFERENCE, "actual": 2501}))
        result = self.command("bash", BACKUP, check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Budget reference mismatch for actual.", result.stderr.splitlines())
        self.assertIn("Weekly budget backup failed during verification.", result.stderr.splitlines())
        self.assertEqual(self.s3.list_objects_v2(Bucket=self.bucket)["KeyCount"], 1)
        self.assertIsNone(RECEIPT.search(result.stdout))
        print("Backup held after upload and readback. No verified receipt was issued.")

    def test_restore_reference_mismatch(self):
        receipt = self.verified_receipt()
        self.restore_reference.write_text(json.dumps({**REFERENCE, "actual": 2501}))
        with self.assertRaises(subprocess.CalledProcessError) as error:
            self.restore(receipt)
        self.assertEqual(error.exception.stderr.strip(), "Budget reference mismatch for actual.")
        self.assertFalse((self.recovery / "accepted.sqlite").exists())
        print("Protected restore held after decryption. No recovery copy was accepted.")


if __name__ == "__main__":
    unittest.main()
