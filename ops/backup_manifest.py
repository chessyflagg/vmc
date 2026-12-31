#!/usr/bin/env python3
"""Private cold-backup target contract. No server actions; usable against a synthetic root."""
import argparse
import ast
import hashlib
import json
from pathlib import Path
import tarfile

# Required for the current server generation. Preserve original broad runtime scopes.
PRIVATE_RUNTIME = ("wasteland", "plugins", "data-storage", "paper.jar", "server.properties")
GUIDE_MODULES = tuple("guide/" + n for n in (
    "build.py", "game_data.py", "game_pages.py", "p3_pages.py",
    "p4_policy_projection.py", "refresh_status.py", "region_public_reader.py", "notice.py",
))
GUIDE_SOURCE = ("guide/content", "guide/assets", "guide/packs", "guide/skins",
                *GUIDE_MODULES,
                "guide/content/changelog.json", "guide/content/p3-plan.json",
                "guide/content/p3-commands.json", "guide/content/p4-world-reward-policy.json",
                "guide/content/p4-world-reward-policy-v4.json", "guide/content/tech.tsv",
                "guide/content/start.html", "guide/content/admin.html",
                "guide/content/feedback.html", "guide/content/play.html",
                "guide/content/commands.json", "guide/content/tech-intro.html",
                "guide/content/tech-sources.html", "guide/content/mechanical-index.tsv",
                "guide/content/fastmachines-index.tsv", "guide/content/industrial-start.json",
                "guide/content/p4-supplement.json", "guide/content/combat-salvage.json",
                "guide/assets/app.js", "guide/assets/style.css",
                "guide/serve.sh", "guide/tick.sh", "guide/httpd.conf", "guide/README.md")
REQUIRED_ROOTS = (*PRIVATE_RUNTIME, "backup_manifest.py", "daily-backup.py")
REQUIRED = (*REQUIRED_ROOTS, *GUIDE_SOURCE)
DIRS = frozenset(("wasteland", "plugins", "data-storage", "guide/content", "guide/assets", "guide/packs", "guide/skins"))

# Keep prior optional scopes; generated BlueMap compatibility pages can be rebuilt.
OPTIONAL = ("config", "bukkit.yml", "spigot.yml", "commands.yml", "permissions.yml",
            "ops.json", "whitelist.json", "banned-ips.json", "banned-players.json", "usercache.json",
            "eula.txt", "README.md", "PLAYER-GUIDE-zh.html", "TECHNOLOGY.md",
            "MIGRATION-VERIFICATION.txt", "UPGRADE-4186-VERIFICATION.txt", "UPGRADE-TINKER-VERIFICATION.txt",
            "bluemap/web/tech-zh.html", "bluemap/web/guide-zh.html",
            "status.py", "start.sh", "run-java.sh", "stop.sh", "restart.sh", "watchdog.py",
            "log-maintenance.sh", "logrotate.conf", "guide/VERIFICATION.txt", "guide/UX-MAINTENANCE.md",
            "backup.py", "backup-config.json", "daily_backup_live.py", "maintenance_alert.py", "STORAGE-MAINTENANCE.md", "STAGED", "VARIANTS_READY",
            "upgrade-2641-stage/frost-delta.zip", "upgrade-2641-stage/FrostPatch.java")

def valid_entry(root, name, directory=False):
    p = root / name
    # Reject explicit symlinks on the path; do not traverse private runtime trees.
    rel = Path(name)
    if rel.is_absolute() or ".." in rel.parts:
        raise ValueError("non-relative backup entry")
    for n in (p, *p.parents):
        if n == root: break
        if n.is_symlink(): raise ValueError("symlink backup entry: " + name)
    if directory and not p.is_dir(): raise FileNotFoundError("required directory: " + name)
    if not directory and not p.is_file(): raise FileNotFoundError("required file: " + name)
    return p

def audit_local_imports(root):
    """AST-only audit: current guide-local Python imports must be listed, not merely present."""
    guide = root / "guide"
    known = {Path(n).stem for n in GUIDE_MODULES}
    available = {p.stem for p in guide.glob("*.py")}  # metadata only
    for n in GUIDE_MODULES:
        tree = ast.parse((root/n).read_text(encoding="utf-8"), filename=n)
        for node in ast.walk(tree):
            modules = [a.name.split(".")[0] for a in node.names] if isinstance(node, ast.Import) else (
                [node.module.split(".")[0]] if isinstance(node, ast.ImportFrom) and node.module else [])
            for mod in modules:
                if mod in available and mod not in known:
                    raise ValueError(f"{n}: guide-local import {mod} absent from backup manifest")

def targets(root):
    root = Path(root).resolve(strict=True)
    for n in REQUIRED: valid_entry(root,n,n in DIRS)
    audit_local_imports(root)
    # Store directories recursively once, not duplicate child paths; all child members
    # still get checked in the archive. Retain preexisting optional scope.
    ordered = list(dict.fromkeys((*REQUIRED, *OPTIONAL)))
    result = []
    for n in ordered:
        p=root/n
        if not p.exists() and not p.is_symlink(): continue
        valid_entry(root,n,p.is_dir())
        if any(parent in DIRS for parent in (str(x) for x in Path(n).parents)): continue
        result.append(n)
    return result

def verify_archive(path, selected):
    """Read tar member metadata once; check every selected root and required guide member.
    A successful tar traversal + outer SHA is not an exhaustive restore test."""
    wanted = set(REQUIRED) | set(selected)
    found=set()
    with tarfile.open(path,'r|gz') as t:
        for m in t:
            name=m.name.removeprefix("./").rstrip("/")
            if name in wanted:
                # Required entries must restore to same type, not a dangling link.
                if name in REQUIRED and ((name in DIRS and not m.isdir()) or
                                         (name not in DIRS and not (m.isfile() or m.islnk()))):
                    raise ValueError("wrong archive member type: " + name)
                found.add(name)
    missing = wanted - found
    if missing: raise ValueError("missing archive entries: " + ", ".join(sorted(missing)))
    return len(found)

if __name__ == "__main__":
    parser=argparse.ArgumentParser(description="Read-only cold-backup source manifest audit")
    parser.add_argument("--root", type=Path, required=True)
    a=parser.parse_args()
    print(json.dumps({"targets":targets(a.root),"required":list(REQUIRED)},indent=2))
