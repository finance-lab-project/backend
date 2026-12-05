"""Exercise the production entry point with disposable transport and a real age/SQLite restore."""
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from zoneinfo import ZoneInfo

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
REF = {"month":"2020-03","category":"food","plan":4000,"actual":2500,
       "opening_buffer":0,"yearly_spending":2500}
MOCK = """#!/usr/bin/env python3
import json, os, pathlib, shutil, sys
p = pathlib.Path(os.environ['FIXTURE'])
cmd = pathlib.Path(sys.argv[0]).name
args = sys.argv[1:]
spec = json.loads((p/'spec').read_text())
with (p/'events').open('a') as f:
    print(cmd, ('backup' if 'backup' in args else 'deploy' if 'deploy' in args else ''), file=f)
if cmd == 'ssh' and 'backup' in args:
    if os.environ['SCENARIO'] == 'backup-failed': sys.exit(1)
    print((p/'receipt').read_text())
elif cmd == 'aws':
    shutil.copyfile(p/'cipher', args[-2])
elif cmd == 'gh':
    api = args[-1]
    if 'matching-refs/heads' in api: print(json.dumps([{'ref':'refs/heads/release/'+api.split('/')[-1],'object':{'sha':spec['commit']}}]))
    elif 'matching-refs/' in api: print('[]')
    elif '/git/ref/' in api: print(json.dumps({'object':{'sha':spec['commit']}}))
    elif '/releases?' in api: print((p/'draft').read_text())
    elif '/releases/assets/' in api: sys.stdout.buffer.write((p/'jar').read_bytes())
    else: sys.exit(4)
elif cmd == 'ssh' and 'deploy' in args:
    fields=args[args.index('deploy')+1:]
    if sys.stdin.buffer.read() != (p/'jar').read_bytes() or os.environ['SCENARIO']=='deploy-failed': sys.exit(3)
    print('DEPLOYED', *fields[:4])
elif cmd == 'curl': print('302' if os.environ['SCENARIO']=='login-redirect' else '200')
else: sys.exit(2)
"""


class PipelineTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.p = p = Path(self.tmp.name)
        (p/"bin").mkdir()
        for cmd in ("ssh","aws","gh","curl"):
            tool = p/"bin"/cmd
            tool.write_text(MOCK)
            tool.chmod(0o700)
        self.scripts = scripts = p/"ops/release"
        scripts.mkdir(parents=True)
        for file in ("run-window","window.py","recover.py"):
            shutil.copyfile(HERE/file, scripts/file)
        shutil.copyfile(ROOT/"ops/budget-snapshot.py", p/"ops/budget-snapshot.py")
        (scripts/"windows").mkdir()
        jar = b"synthetic release bytes"
        (p/"jar").write_bytes(jar)
        digest = hashlib.sha256(jar).hexdigest()
        spec = {"tag":"v0.5.0", "commit":"a"*40, "jar_sha256":digest, "previous_jar_sha256":"b"*64}
        (p/"spec").write_text(json.dumps(spec))
        day = datetime.now(ZoneInfo("Europe/Moscow")).isocalendar()
        self.manifest = scripts/"windows"/f"{day.year}-W{day.week:02}.json"
        self.manifest.write_text(json.dumps(spec))
        (p/"draft").write_text(json.dumps([[{"tag_name":spec["tag"],"id":7,"draft":True,
            "prerelease":False,"target_commitish":spec["commit"],"assets":[{"id":3,"state":"uploaded",
            "name":"finance-lab-0.5.0.jar","digest":"sha256:"+digest}]}]]))
        db = p/"source.sqlite"
        with sqlite3.connect(db) as conn:
            conn.executescript((ROOT/"src/main/resources/sql/init/schema.sql").read_text())
            conn.execute("INSERT INTO category_month(owner,period,category,plan,actual) "
                         "VALUES ('pilot-owner','2020-03','food',4000,2500)")
        key = p/"identity"
        subprocess.run(["age-keygen","-o",key],check=True,capture_output=True)
        pub = subprocess.check_output(["age-keygen","-y",key],text=True).strip()
        subprocess.run(["age","-r",pub,"-o",p/"cipher",db],check=True)
        db.unlink()
        sha = hashlib.sha256((p/"cipher").read_bytes()).hexdigest()
        (p/"receipt").write_text(json.dumps({"key":"database/sqlite/20261205T000000Z-"+sha+".sqlite.age","sha256":sha}))
        self.env = {**os.environ,"PATH":str(p/"bin")+":"+os.environ["PATH"],"FIXTURE":str(p),
                    "RUNNER_TEMP":str(p),"PILOT_KEY":"synthetic","PILOT_KNOWN_HOSTS":"synthetic",
                    "PILOT_SSH_DEST":"synthetic@pilot","GITHUB_RUN_ID":"12","GITHUB_RUN_ATTEMPT":"1",
                    "S3_ENDPOINT":"fixture","BACKUP_BUCKET":"fixture","RECOVERY_AGE_IDENTITY":key.read_text(),
                    "RECOVERY_REFERENCE":json.dumps(REF),"GITHUB_OUTPUT":str(p/"output")}

    def exercise(self, scenario, success, deploy, proof):
        result = subprocess.run(["bash",self.scripts/"run-window"],env={**self.env,"SCENARIO":scenario},
                                text=True,capture_output=True)
        self.assertEqual(result.returncode==0,success,result.stdout+result.stderr)
        events = (self.p/"events").read_text()
        self.assertEqual("ssh deploy" in events,deploy)
        self.assertEqual((self.p/"output").exists(),proof)
        if proof:
            self.assertIn('"release_id":7',(self.p/"output").read_text())

    def test_matching_restore_reaches_publication_gate(self):
        self.exercise("pass",True,True,True)

    def test_backup_failure(self):
        self.exercise("backup-failed",False,False,False)

    def test_wrong_saved_amount(self):
        self.env["RECOVERY_REFERENCE"] = json.dumps({**REF,"actual":2501})
        self.exercise("wrong-reference",False,False,False)

    def test_wrong_ciphertext(self):
        (self.p/"cipher").write_bytes(b"altered")
        self.exercise("corruption",False,False,False)

    def test_failed_deployment(self):
        self.exercise("deploy-failed",False,True,False)

    def test_login_redirect(self):
        self.exercise("login-redirect",False,True,False)

    def test_no_candidate(self):
        self.manifest.unlink()
        self.exercise("no-candidate",True,False,False)
