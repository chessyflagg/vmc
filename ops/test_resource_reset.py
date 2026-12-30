from pathlib import Path
import importlib.util,tempfile,fcntl,json,tarfile,io,time,os
p=Path(__file__).resolve().parents[1]/'ops/resource_reset.py'
spec=importlib.util.spec_from_file_location('reset',p);m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
base={'schema':1,'world_key':m.KEY,'world_path':m.REL,'epoch':0,'state':'LOCKED','eligible':True,'auto_reset':True}
assert m.action_for(base,None)=='provision'
assert m.action_for({**base,'world_key':'minecraft:overworld'},None) is None
assert m.action_for({**base,'world_path':'wasteland/dimensions/minecraft/overworld'},None) is None
assert m.action_for({**base,'state':'OPEN','epoch':1},None) is None
assert m.action_for({**base,'state':'CLOSING','epoch':1},None)=='reset'
assert m.action_for({**base,'state':'CLOSING','epoch':1,'auto_reset':False},None) is None
assert m.action_for({**base,'state':'FAILED','epoch':1},None) is None
assert m.action_for({**base,'state':'FAILED','epoch':1},'rebuild')=='rebuild'
assert m.action_for({**base,'state':'OPEN','epoch':1},'supervised-reset')=='supervised-reset'
with tempfile.TemporaryDirectory(dir=p.parents[1]/'build') as td:
    a=Path(td)/'lock';b=Path(td)/'lock2'
    with m.locks([a,b]):
        try:
            with m.locks([a]):raise AssertionError("second lock admitted")
        except BlockingIOError:pass
    with m.locks([a,b]):pass
    epoch={**base,"epoch":1,"seed":123,"world_uid":"00000000-0000-4000-8000-000000000001"}
    arc=Path(td)/"cold.tar.gz"
    with tarfile.open(arc,"w:gz") as tar:
        for name,data in [(m.MANIFEST,json.dumps(epoch).encode()),(m.REL+"/region/r.0.0.mca",b"test")]:
            item=tarfile.TarInfo(name);item.size=len(data);tar.addfile(item,io.BytesIO(data))
    m.verify_cold(arc,epoch,lambda p:True)
    for bad,f in [({**epoch,"epoch":2},lambda p:True),(epoch,lambda p:False),(epoch,lambda p:True)]:
        if bad==epoch and f(arc):os.utime(arc,(time.time()-m.MAX_COLD_AGE-1,)*2)
        try:m.verify_cold(arc,bad,f);raise AssertionError("unsafe cold archive accepted")
        except ValueError:pass
    health=Path(td)/"health.json"
    m.health(health,epoch,"DEFERRED","players online",False)
    assert not json.loads(health.read_text())["alert"]
    m.health(health,epoch,"DEFERRED","players online",True)
    assert json.loads(health.read_text())["alert"]
print("RESOURCE_HOST_POLICY_PASS")
