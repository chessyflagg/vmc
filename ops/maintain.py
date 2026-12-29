#!/usr/bin/env python3
"""VMC collaboration entry point: sync, prepare-release, and guarded deploy.
This tool never copies candidate files into a game instance itself."""
import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCHEMA = "vmc-maintenance-candidate-v1"
COMPONENTS = ("core", "extras", "guide-demo", "guide-instance", "packs")

def require(ok, message):
    if not ok:
        raise SystemExit(message)

def git(*args, check=True):
    return subprocess.run(["git", "-C", str(ROOT), *args], check=check,
                          text=True, capture_output=True)

def g(*args):
    return git(*args).stdout.strip()

def checkout():
    require(Path(g("rev-parse", "--show-toplevel")).resolve() == ROOT, "not the maintenance checkout")
    require(not (ROOT / "server.properties").exists() and not (ROOT / "wasteland").exists(),
            "refusing a game instance / production checkout")

def clean():
    checkout()
    require(not g("status", "--porcelain"), "dirty checkout: commit/stash/review your changes first")

def contained(child, parent):
    return child == parent or parent in child.parents

def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def inventory(root):
    result = {}
    for p in sorted(root.rglob("*")):
        require(not p.is_symlink(), "candidate contains a symlink: " + str(p.relative_to(root)))
        if p.is_file():
            key = p.relative_to(root).as_posix()
            if key != "candidate-manifest.json":
                result[key] = {"sha256": sha(p), "size": p.stat().st_size}
    return result

def sync(a):
    clean()
    require(g("symbolic-ref", "--short", "HEAD") == "main", "sync is for the maintenance main branch only")
    old = g("rev-parse", "HEAD")
    # No forced checkout, reset or branch deletion. Only fetch main and inspect commit.
    git("fetch", "--no-tags", "origin", "main")
    new = g("rev-parse", "FETCH_HEAD")
    require(git("merge-base", "--is-ancestor", old, new, check=False).returncode == 0,
            "local main is ahead or diverged; review manually, no files replaced")
    print("current", old, "remote", new)
    if old == new:
        print("Up to date; no deployment occurred.")
        return
    print(g("log", "--oneline", old + ".." + new))
    print(g("diff", "--stat", old, new))
    if a.check:
        print("Check only; working tree unchanged.")
        return
    git("merge", "--ff-only", new)
    print("SOURCE_SYNCED", g("rev-parse", "HEAD"), "No game files changed.")

def invoke(relative, *args):
    cmd = [sys.executable, "-B", str(ROOT / relative), *map(str, args)]
    subprocess.run(cmd, cwd=ROOT, check=True)

def prepare(a):
    clean()
    start = g("rev-parse", "HEAD")
    components = list(dict.fromkeys(a.component))
    out = a.out.resolve()
    require(not contained(out, ROOT) and not contained(ROOT, out),
            "candidate output must be separate from checkout")
    for path in (a.server_root, a.instance_root, a.deps, *a.extra_deps, a.resource_jars, a.private_resources):
        if path is not None:
            p = path.resolve()
            require(not contained(out, p) and not contained(p, out), "output overlaps an instance/input directory")
    require(not out.exists() or (out.is_dir() and not any(out.iterdir())), "output must be new/empty")
    if "core" in components or "extras" in components:
        require(a.jdk is not None and (a.deps is not None or a.server_root is not None),
                "core/extras need --jdk and --deps or --server-root")
    if "extras" in components and "core" not in components:
        require(a.progression_jar is not None, "extras alone needs a previously reviewed --progression-jar, or select core as well")
    if "guide-instance" in components:
        require(a.instance_root is not None, "guide-instance requires --instance-root")
        require(a.instance_root.resolve() != ROOT, "instance cannot be the maintenance checkout")
    # Create a new output only after argument preflight; no successful manifest on a failed build.
    out.mkdir(parents=True, exist_ok=True)
    if "core" in components:
        dep = ("--deps", a.deps) if a.deps else ("--server-root", a.server_root)
        invoke("build/build.py", "--jdk", a.jdk, *dep, "--out", out/"core", "--verify")
    if "extras" in components:
        progression = out/"core"/"progression.jar" if "core" in components else a.progression_jar
        dep = []
        if a.deps:
            for d in [a.deps, *a.extra_deps]:
                dep.extend(("--deps", d))
        else:
            require(not a.extra_deps, "--extra-deps is only for --deps")
            dep.extend(("--server-root", a.server_root))
        resource = ("--resource-jars", a.resource_jars) if a.resource_jars else (
            ("--private-resources", a.private_resources) if a.private_resources else ())
        invoke("build/build-extras.py", "--jdk", a.jdk, *dep, "--out", out/"extras",
               "--progression-jar", progression, *resource, "--modules", *a.extra_modules, "--verify")
    if "guide-demo" in components:
        invoke("guide/build.py", "--demo", "--output", out/"guide-demo")
    if "guide-instance" in components:
        invoke("guide/build.py", "--instance-root", a.instance_root, "--output", out/"guide-instance")
    if "packs" in components:
        invoke("packs/build_packs.py", "--out", out/"packs")
    clean()
    require(g("rev-parse", "HEAD") == start, "source revision changed during build")
    manifest = {"schema": SCHEMA, "source_commit": start, "components": components,
                "files": inventory(out), "status": "candidate-only",
                "note": "Sanitized source / preview artifacts. No automatic deployment; review instance mapping and migration."}
    require(manifest["files"], "empty candidate")
    (out/"candidate-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2)+"\n", encoding="utf-8")
    print("CANDIDATE_READY", out/"candidate-manifest.json", "source", start)

def deploy(a):
    checkout()
    m = a.manifest.resolve()
    require(m.name == "candidate-manifest.json", "expected candidate-manifest.json")
    require(not contained(m, ROOT), "candidate must be outside checkout")
    doc = json.loads(m.read_text(encoding="utf-8"))
    commit = doc.get("source_commit", "")
    require(doc.get("schema") == SCHEMA and doc.get("status") == "candidate-only", "invalid candidate schema/status")
    require(isinstance(commit, str) and len(commit) == 40 and all(c in "0123456789abcdef" for c in commit), "invalid commit")
    require(git("cat-file", "-e", commit+"^{commit}", check=False).returncode == 0, "candidate commit not in this checkout")
    require(doc.get("files") and inventory(m.parent) == doc["files"], "candidate file set/hash changed")
    require(doc.get("components") and all(c in COMPONENTS for c in doc["components"]), "unknown component")
    instance = a.instance_root.resolve()
    require(instance.is_dir() and (instance/"server.properties").is_file() and (instance/"plugins").is_dir(),
            "invalid instance root")
    require(not contained(instance, ROOT) and not contained(ROOT, instance)
            and not contained(m.parent, instance) and not contained(instance, m.parent),
            "checkout, candidate and real instance must be separate")
    manifest_sha = sha(m)
    print("PREFLIGHT_OK", commit, len(doc["files"]), "files", "instance", instance, "manifest_sha256", manifest_sha)
    print("Review actual instance config/IDs, version pins, compatibility, backup, notice, and rollback. Demo files never deploy.")
    if not a.apply:
        print("Preview only; no changes. Installation requires a reviewed instance-specific driver and explicit confirmation.")
        return
    require("guide-demo" not in doc["components"], "demo candidates cannot be deployed")
    clean()
    require(a.driver is not None and a.driver_sha is not None and a.approved_commit == commit
            and a.manifest_sha is not None and a.manifest_sha.lower() == manifest_sha,
            "--apply needs reviewed --driver/--driver-sha, --manifest-sha and matching --approved-commit")
    driver = a.driver.resolve()
    require(driver.is_file() and driver.suffix == ".py" and not contained(driver, ROOT)
            and not contained(driver, instance) and not contained(driver, m.parent),
            "use a locally reviewed Python release driver outside source, candidate and instance")
    require(sha(driver) == a.driver_sha.lower(), "release driver checksum mismatch")
    require(sys.stdin.isatty(), "installation requires an interactive owner/operator confirmation")
    print("Driver", driver, "SHA256", a.driver_sha)
    require(input("Type exact candidate commit to approve the reviewed driver: ").strip() == commit, "cancelled")
    require(sha(driver) == a.driver_sha.lower() and sha(m) == manifest_sha and inventory(m.parent) == doc["files"],
            "candidate or driver changed after approval")
    # Driver is local, reviewed for this release. It owns fresh backup/notice/migration, installation and health checks.
    # Absolutely no generic JAR replacement or ledger restore in this front end.
    subprocess.run([sys.executable, "-B", str(driver), "--manifest", str(m), "--instance-root", str(instance)],
                   cwd=driver.parent, check=True)
    print("DRIVER_RETURNED_OK; verify the release driver's health and result record.")

def main():
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest="action", required=True)
    s = sub.add_parser("sync", help="fast-forward maintenance main only"); s.add_argument("--check", action="store_true")
    s.set_defaults(fn=sync)
    b = sub.add_parser("prepare-release", help="build explicitly selected candidate components")
    b.add_argument("--component", action="append", choices=COMPONENTS, required=True)
    b.add_argument("--out", type=Path, required=True)
    b.add_argument("--jdk", type=Path)
    d = b.add_mutually_exclusive_group(); d.add_argument("--deps", type=Path); d.add_argument("--server-root", type=Path)
    b.add_argument("--extra-deps", type=Path, action="append", default=[])
    b.add_argument("--extra-modules", nargs="+", choices=("tp-guard","guide-locale","mechanical-locale"),
                   default=["tp-guard","guide-locale","mechanical-locale"])
    b.add_argument("--progression-jar", type=Path)
    r = b.add_mutually_exclusive_group(); r.add_argument("--resource-jars", type=Path); r.add_argument("--private-resources", type=Path)
    b.add_argument("--instance-root", type=Path); b.set_defaults(fn=prepare)
    j = sub.add_parser("deploy", help="verify candidate; execute only explicit reviewed local driver")
    j.add_argument("--manifest", type=Path, required=True); j.add_argument("--instance-root", type=Path, required=True)
    j.add_argument("--apply", action="store_true"); j.add_argument("--approved-commit")
    j.add_argument("--driver", type=Path); j.add_argument("--driver-sha"); j.add_argument("--manifest-sha"); j.set_defaults(fn=deploy)
    a = p.parse_args(); a.fn(a)

if __name__ == "__main__":
    main()
