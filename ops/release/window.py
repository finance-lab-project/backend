"""Select a reviewed release from this Moscow week and its existing GitHub draft."""
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
from zoneinfo import ZoneInfo

REPO = "finance-lab-project/backend"


def gh(*args, **kwargs):
    return subprocess.check_output(["gh", *args], **kwargs)


def api(path):
    return json.loads(gh("api", f"repos/{REPO}/{path}"))


def select(week, root):
    path = root / "windows" / f"{week}.json"
    if not path.exists():
        return None
    spec = json.loads(path.read_text())
    tag = spec["tag"]
    sha = spec["commit"]
    digest = spec["jar_sha256"]
    if not (re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag) and re.fullmatch("[a-f0-9]{40}", sha)
            and all(re.fullmatch("[a-f0-9]{64}", spec[k]) for k in ("jar_sha256", "previous_jar_sha256"))):
        raise ValueError("Invalid release manifest")
    pages = json.loads(gh("api", "--paginate", "--slurp", f"repos/{REPO}/releases?per_page=100"))
    release, = [r for page in pages for r in page if r["tag_name"] == tag]
    jar = f"finance-lab-{tag[1:]}.jar"
    asset, = [a for a in release["assets"] if a["name"] == jar and a["state"] == "uploaded"]
    if asset["digest"] != "sha256:" + digest or release["prerelease"]:
        raise ValueError("Release asset differs from approved candidate")
    # A pre-existing tag can override target_commitish at publication.
    tags = api("git/matching-refs/tags/" + tag)
    exact = [t for t in tags if t["ref"] == "refs/tags/" + tag]
    if exact:
        target = exact[0]["object"]
        while target["type"] == "tag":
            target = api("git/tags/" + target["sha"])["object"]
        if target["type"] != "commit" or target["sha"] != sha:
            raise ValueError("Existing tag points elsewhere")
    if release["draft"]:
        target = release["target_commitish"]
        if target != sha:
            branch = "release-candidates/" + tag + "-source"
            if target != branch:
                raise ValueError("Unexpected draft target branch")
            resolved = api("git/ref/heads/" + branch)["object"]
            if resolved["type"] != "commit" or resolved["sha"] != sha:
                raise ValueError("Draft does not target the reviewed commit")
    elif not exact:
        raise ValueError("Published release is missing its expected tag")
    ref = f"refs/heads/release/{week}"
    prefix = "git/matching-refs/heads/release/" + week
    existing = [r for r in api(prefix) if r["ref"] == ref]
    if not existing:
        try:
            gh("api", "--method", "POST", f"repos/{REPO}/git/refs", "-f", "ref=" + ref, "-f", "sha=" + sha)
        except subprocess.CalledProcessError:
            # A concurrent creator is acceptable only at the same commit.
            pass
        existing = [r for r in api(prefix) if r["ref"] == ref]
    if len(existing) != 1 or existing[0]["object"]["sha"] != sha:
        raise ValueError("Weekly branch differs from reviewed manifest")
    return {**spec, "week": week, "release_id": release["id"], "asset_id": asset["id"],
            "draft": release["draft"]}


def fetch_jar(choice, dest):
    with dest.open("xb") as out:
        subprocess.run(["gh", "api", "-H", "Accept: application/octet-stream",
                        f"repos/{REPO}/releases/assets/{choice['asset_id']}"], check=True, stdout=out)
    with dest.open("rb") as src:
        if hashlib.file_digest(src, "sha256").hexdigest() != choice["jar_sha256"]:
            raise ValueError("Downloaded JAR differs from approved digest")


def publish(proof):
    choice = select(proof["week"], Path(__file__).parent)
    if not choice or choice['release_id'] != proof['release_id'] or choice['commit'] != proof['commit']:
        raise ValueError("Release identity changed after production acceptance")
    if choice['draft']:
        gh("api", "--method", "PATCH", f"repos/{REPO}/releases/{choice['release_id']}",
           "-F", "draft=false", "-f", "target_commitish=" + choice['commit'])
    result = select(proof["week"], Path(__file__).parent)
    if result["draft"] or result["release_id"] != choice["release_id"]:
        raise ValueError("Published release could not be verified")
    print("Published", result["tag"], result["commit"])


if __name__ == "__main__":
    if sys.argv[1] == "select":
        iso = datetime.now(ZoneInfo("Europe/Moscow")).isocalendar()
        choice = select(f"{iso.year}-W{iso.week:02}", Path(__file__).parent)
        Path(sys.argv[2]).write_text(json.dumps(choice))
    elif sys.argv[1] == "fetch":
        fetch_jar(json.loads(Path(sys.argv[2]).read_text()), Path(sys.argv[3]))
    elif sys.argv[1] == "publish":
        publish(json.loads(sys.argv[2]))
    else:
        raise SystemExit("Unknown command")
