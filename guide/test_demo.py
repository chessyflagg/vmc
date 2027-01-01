#!/usr/bin/env python3
"""One standard-library clean-checkout demo check; never reads a game instance."""
import hashlib,json,pathlib,subprocess,sys,tempfile,shutil
from html.parser import HTMLParser

ROOT=pathlib.Path(__file__).resolve().parent.parent
BUILD=ROOT/'guide/build.py'
SNAPSHOT=ROOT/'guide/content/game-data.json'
def invoke(*args):
    return subprocess.run([sys.executable,str(BUILD),*map(str,args)],cwd=ROOT,capture_output=True,text=True)
class LocalRefs(HTMLParser):
    def __init__(self):super().__init__();self.refs=[]
    def handle_starttag(self,tag,attrs):
        for k,v in attrs:
            if k in ('href','src') and v:self.refs.append(v)
def main():
    saved=hashlib.sha256(SNAPSHOT.read_bytes()).hexdigest()
    with tempfile.TemporaryDirectory(prefix='vmc-demo-test-') as tmp:
        base=pathlib.Path(tmp);out=base/'output'
        result=invoke('--demo','--output',out)
        assert result.returncode==0,result.stderr
        assert '0 pack files' in result.stdout,result.stdout
        pages=list(out.rglob('*.html'))
        assert len(pages)>=18,(len(pages),result.stdout)
        assert (out/'index.html').is_file()
        refs=[]
        for p in pages:
            d=p.read_text();assert 'data-demo="true"' in d and '离线演示' in d,p.name
            parser=LocalRefs();parser.feed(d);refs.extend(parser.refs)
        assert not any(x.startswith(('/guide/packs/','/guide/assets/skins/')) for x in refs)
        assert not list(out.rglob('*.mrpack'))
        assert not list(out.rglob('*.png'))
        for n in ('status.json','world.json','feedback.json'):
            assert not (out/'guide'/n).exists(),n
        snapshot=json.loads(SNAPSHOT.read_text())
        rows=json.loads((out/'guide/assets/tech-index.json').read_text())
        assert rows and all(len(row)==4 for row in rows)
        quests=(out/'guide/quests.html').read_text()
        assert all('id="quest-'+q['id']+'"' in quests for q in snapshot['quests'])
        assert quests.count("data-family=")==42
        assert len({q["daily_family"] for q in snapshot["quests"] if q.get("weekday")})==21
        assert "每天三组，每组二选一" in quests
        assert "每90分钟与自动事件共用一次机会" in (out/"guide/events.html").read_text()
        tech=(out/"tech-zh.html").read_text()
        assert "工程师委托可选，不做也可发展工业" in tech and "镍锭、银锭、大马士革钢锭" in tech
        assert "同频道输出节点贴箱" in tech and "60秒核验" in tech
        world=(out/'guide/world.html').read_text();rewards=(out/'guide/rewards.html').read_text()
        assert 'id="contribution-legacy"' in world and 'id="contribution-p4"' in world
        assert all('id="reward-c'+str(i)+'"' in rewards for i in range(1,17))
        assert '演示不提供皮肤图片或下载' in rewards
        assert '演示不提供文件' in (out/'guide/start.html').read_text()
        start=(out/'guide/start.html').read_text()
        assert '个人下一步' in start and '/menu tasks' in start and '/menu tech' in start
        assert '联络员附近 <code>13,72,12</code>' in start
        assert 'id="newyear2027"' in (out/'guide/events.html').read_text()
        # Bad combinations must fail instead of publishing or silently falling back.
        assert invoke('--demo','--publish').returncode==2
        assert invoke('--demo','--instance-root',base).returncode==2
        assert invoke('--demo','--output',ROOT/'guide/public/forbidden-demo').returncode==2
        foreign=base/'not-demo';foreign.mkdir();(foreign/'marker.txt').write_text('untouched')
        assert invoke('--demo','--output',foreign).returncode==2
        assert (foreign/'marker.txt').read_text()=='untouched'
        # Missing required actual-instance inputs must fail and must not emit a demo.
        instance=base/'empty-instance';instance.mkdir();target=base/'instance-output'
        assert invoke('--instance-root',instance,'--output',target).returncode!=0
        assert not target.exists()
        assert invoke('--instance-root',instance,'--publish').returncode==2
        assert hashlib.sha256(SNAPSHOT.read_bytes()).hexdigest()==saved
        node=shutil.which('node')
        if node:subprocess.run([node,'--check',str(ROOT/'guide/assets/app.js')],check=True)
        print(f'DEMO PASS: {len(pages)} HTML pages, {len(snapshot["quests"])} task rows, {len(rows)} tech entries; local links/anchors validated by generator; snapshots unchanged, no production access')
        print('JavaScript syntax checked' if node else 'Node not installed; browser/JS runtime not exercised')
if __name__=='__main__':main()
