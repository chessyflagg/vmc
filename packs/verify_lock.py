#!/usr/bin/env python3
"""Validate the archived v2 lock only, not graphics/runtime or upstream availability."""
import argparse, json, re, urllib.parse
from pathlib import Path, PurePosixPath
def verify(lock):
    assert lock["schema"]=="wasteland-client-packs-v2"
    assert lock["official_downloads_only"] is True and lock["bundles_jars"] is False
    levels={0:"light",1:"standard",2:"immersive"}
    base=lock["baseline"]; mods=lock["modules"]; all_entries=base+[m["entry"] for m in mods]
    assert all(type(m["level"]) is int and m["level"] in levels for m in mods)
    paths=set()
    for entry in all_entries:
        p=entry["path"]; parts=PurePosixPath(p).parts
        assert not PurePosixPath(p).is_absolute() and ".." not in parts and "\\" not in p and len(parts)==2
        assert parts[0] in ("mods","resourcepacks","shaderpacks") and p not in paths;paths.add(p)
        assert type(entry["fileSize"]) is int and entry["fileSize"]>0
        assert re.fullmatch("[a-f0-9]{40}",entry["hashes"]["sha1"]) and re.fullmatch("[a-f0-9]{128}",entry["hashes"]["sha512"])
        assert entry["downloads"] and all((lambda u:u.scheme=="https" and u.hostname=="cdn.modrinth.com" and not u.username and not u.password)(urllib.parse.urlsplit(s)) for s in entry["downloads"])
    assert len(lock["packs"])==3 and {p["tier"] for p in lock["packs"]}==set(levels.values())
    for level,tier in levels.items():
        selected=base+[m["entry"] for m in mods if m["level"]<=level]
        p=next(p for p in lock["packs"] if p["tier"]==tier)
        assert p["files"]==len(selected)
        for kind in ("mods","resourcepacks","shaderpacks"):
            assert p[kind]==sum(e["path"].startswith(kind+"/") for e in selected)
    return len(all_entries)
if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("lock",type=Path);a=p.parse_args()
    lock=json.loads(a.lock.read_text(encoding="utf-8-sig"))
    print("PACK_LOCK_STATIC_PASS",verify(lock),"unique official manifest entries; no download or runtime test")
