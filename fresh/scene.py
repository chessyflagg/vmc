#!/usr/bin/env python3
"""Provision deterministic functional sites in a newly generated world. No live-world input."""
import argparse, json, math, os, queue, re, socket, subprocess, sys, threading, time
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/"ops"))
import dev

def need(value,why):
    if not value:raise SystemExit(why)
def coord(x):return math.floor(float(x))
def plan(root):
    d=root/"plugins/WastelandProgression"; yaml=dev.yaml_module()
    cfg=yaml.safe_load((d/"config.yml").read_text());regions=yaml.safe_load((d/"regions.yml").read_text())["regions"]
    npcs=yaml.safe_load((root/"plugins/FancyNpcs/npcs.yml").read_text())["npcs"]
    catalog=json.loads((d/"p3-season/full-season-candidate.json").read_text(encoding="utf-8-sig"))
    cmds=[];checks=[];chunks=set()
    def area(x,z,a,b):
        for cx in range(min(x,a)//16,max(x,a)//16+1):
            for cz in range(min(z,b)//16,max(z,b)//16+1):chunks.add((cx,cz))
    def fill(x,y,z,a,b,c,block):
        area(x,z,a,c);cmds.append(f"fill {x} {y} {z} {a} {b} {c} minecraft:{block}")
    def setb(x,y,z,block,check=True):
        x,y,z=map(coord,(x,y,z));area(x,z,x,z);b=block.lower()
        cmds.append(f"setblock {x} {y} {z} minecraft:{b}")
        if check:checks.append((x,y,z,b))
    def pad(x,y,z,n=3):
        x,y,z=map(coord,(x,y,z));fill(x-n,y-1,z-n,x+n,y-1,z+n,"stone")
        fill(x-n,y,z-n,x+n,y+3,z+n,"air")
    # Existing authorized physical geometry is reused; not the old world's terrain or player constructions.
    # Small fixed pads on new seed, a functional camp and a protected water route.
    pad(11,72,13,6)
    for v in regions.values():
        x,y,z=v["bounds"]["center"]
        if not (88<=x<=204 and 60<=z<=140 and y==62):
            pad(x,y,z,5)
    for v in npcs.values():
        l=v["location"];x,y,z=(coord(l[k]) for k in ("x","y","z"))
        fill(x,y-1,z,x,y-1,z,"stone"); fill(x,y,z,x,y+1,z,"air")
        checks.append((x,y-1,z,"stone"));checks.append((x,y,z,"air"))
    for name in ("landmark_p1_dock_barrel","landmark_p1_east_camp_a","landmark_p1_east_camp_b"):
        l=catalog["siteRegistry"][name];pad(l["x"],l["y"],l["z"],2)
    l=catalog["siteRegistry"]["landmark_p1_dock_barrel"];setb(l["x"],l["y"],l["z"],"barrel")
    # Keep player-built shelter, fences, Slimefun facilities and donations genuinely earned.
    mon=cfg["monument"];setb(mon["x"],mon["y"]-1,mon["z"],"stone_bricks");setb(mon["x"],mon["y"],mon["z"],"lodestone")
    for a in regions["old_signal_station"].get("managed_anchors",{}).values():
        x,y,z=a["pos"];before=a["expected_before"][0]
        if before.lower().startswith("lantern"):setb(x,y-1,z,"stone_bricks",False)
        setb(x,y,z,before)
    setb(36,72,37,"stone_bricks")
    # The relay requires the known ordinary crafting table and native public furnace, but no SF machines.
    setb(190,64,158,"crafting_table")
    for line in cfg.get("season-production-c4-vanilla-furnaces",[]):
        loc=line.split("|")[1].split(",");x,y,z=map(int,loc[1:])
        setb(x,y-1,z,"stone_bricks",False);setb(x,y,z,"furnace")
    for line in cfg.get("season-production-later-node-markers",[]):
        parts=line.split("|");loc=parts[-1].split(",");x,y,z=map(int,loc[1:])
        setb(x,y-1,z,"stone_bricks",False);setb(x,y,z,parts[3])
    # Fixed C12 voyage region (new artificial reservoir, deliberately limited to route bounds).
    fill(88,59,60,204,59,140,"stone")
    fill(88,60,60,204,62,140,"water")
    fill(88,63,60,204,64,140,"air");fill(88,65,60,204,66,140,"air")
    checks.extend([(104,62,76,"water"),(192,62,100,"water"),(200,62,124,"water")])
    # Keep the selected terrain seed independent; only the small planned gameplay sites and reservoir are modified.
    cmds += ["setworldspawn 12 72 14","gamerule minecraft:keep_inventory true",
             "execute in minecraft:the_nether run gamerule minecraft:keep_inventory true",
             "execute in minecraft:the_end run gamerule minecraft:keep_inventory true"]
    # Keep unique final block checks; an overlapping later setblock wins.
    checks=list({(x,y,z):(x,y,z,b) for x,y,z,b in checks}.values())
    need(len(chunks)<=160,"scene exceeds bounded fresh-world chunk footprint")
    return cmds,checks,sorted(chunks)

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root",type=Path,required=True);parser.add_argument("--jdk",type=Path)
    parser.add_argument("--port",type=int,default=25591);parser.add_argument("--heap-mib",type=int,default=2048)
    parser.add_argument("--apply",action="store_true",help="generate the newly staged world's sites")
    a=parser.parse_args();root=a.root.resolve()
    need(not dev.within(root,ROOT) and not dev.within(ROOT,root),"independent instance required")
    need((root/".VMC-FRESH-ONLY").is_file() and (root/".VMC-FRESH-ONLY").read_text().strip()=="VMC-FRESH-C1-STATIC","not fresh profile")
    need(not (root/"wasteland").exists() and not (root/"world").exists(),"refuse changing any existing world; create a new stage")
    cmds,checks,chunks=plan(root)
    print("SCENE_PLAN",len(cmds),"commands",len(checks),"block checks",len(chunks),"chunks")
    if not a.apply:return
    need((root/"paper.jar").is_file() and dev.digest(root/"paper.jar")==dev.manifest()[0]["paper"]["sha256"],"exact Paper artifact required")
    need(dev.props(root/"eula.txt").get("eula")=="true","accept Minecraft EULA first")
    dev.free_port(a.port);need(1024<=a.heap_mib<=8192,"bounded heap")
    java=dev.java_path(a.jdk);empty=root/".fresh-scene-plugins";empty.mkdir()
    original=(root/"server.properties").read_bytes()
    # Fresh world generation deliberately starts Paper without any gameplay plugins or live instance.
    proc=subprocess.Popen([java,"-Xms512M","-Xmx"+str(a.heap_mib)+"M","-jar",str(root/"paper.jar"),"--nogui",
          "--host","127.0.0.1","--port",str(a.port),"--plugins",str(empty)],cwd=root,stdin=subprocess.PIPE,
          stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,bufsize=1)
    lines=queue.Queue()
    def reader():
        for line in proc.stdout:lines.put(line)
    threading.Thread(target=reader,daemon=True).start()
    tails=[]
    def wait_for(marker,seconds=120,reject=()):
        end=time.monotonic()+seconds
        while time.monotonic()<end:
            try:line=lines.get(timeout=1)
            except queue.Empty:
                if proc.poll() is not None:break
                continue
            tails.append(line.strip());del tails[:-12]
            if any(x in line for x in reject):raise RuntimeError("scene command failed: "+line[:180])
            if marker in line:return
        raise RuntimeError("timeout: "+marker+"; "+str(tails))
    def send(line):
        need(proc.poll() is None,"server stopped");proc.stdin.write(line+"\n");proc.stdin.flush()
    okay=False
    try:
        wait_for("Done (",180)
        for cx,cz in chunks:send(f"forceload add {cx*16} {cz*16}")
        # One bounded readiness check; avoid timing guesses for generated chunks.
        expr="execute "+" ".join(f"if loaded {cx*16} 64 {cz*16}" for cx,cz in chunks)+" run say VMC_FRESH_CHUNKS_READY"
        for attempt in range(12):
            send(expr)
            try:wait_for("VMC_FRESH_CHUNKS_READY",8);break
            except RuntimeError:
                if attempt==11:raise
        for command in cmds:send(command)
        send("say VMC_FRESH_PLACED")
        wait_for("VMC_FRESH_PLACED",120,("Unknown or incomplete command","That position is not loaded","Too many blocks","Invalid block"))
        # Representative, deterministic site checks through actual server commands.
        condition="execute "+" ".join(f"if block {x} {y} {z} minecraft:{b}" for x,y,z,b in checks)+" run say VMC_FRESH_BLOCKS_OK"
        send(condition);wait_for("VMC_FRESH_BLOCKS_OK",60)
        send("forceload remove all");send("save-all flush");send("stop")
        proc.wait(timeout=60);need(proc.returncode==0,"clean stop failed")
        okay=True
    finally:
        if proc.poll() is None:
            try:send("stop");proc.wait(timeout=30)
            except Exception:proc.terminate();proc.wait(timeout=20)
        (root/"server.properties").write_bytes(original)
    if okay:
        (root/"fresh-scene.ready").write_text("VMC-FRESH-SCENE-READY\n")
        (root/"fresh-scene-report.json").write_text(json.dumps({"status":"provisioned","commands":len(cmds),"checks":len(checks),"chunks":len(chunks),"new_world":True,"plugins_loaded":False},indent=2))
        print("FRESH_SCENE_READY; bare world stopped; no player state or gameplay plugin enabled")
if __name__=="__main__":main()
