# Run from any directory; no server access or build publication.
from pathlib import Path
from html.parser import HTMLParser
import ast,html,json,sys,tempfile
sys.dont_write_bytecode=True
ROOT=Path(__file__).resolve().parents[2]
GUIDE=ROOT/'release/guide'
# The production full builder imports unrelated ZoneInfo(Asia/Shanghai) at startup.
# Exercise its exact two projection functions in isolation, without Windows tzdata.
import pathlib,types
tree=ast.parse((GUIDE/'build.py').read_text(encoding='utf-8'))
nodes=[n for n in tree.body if isinstance(n,ast.FunctionDef) and n.name in ('current_tool_settings','p4_supplement')]
assert len(nodes)==2
namespace=dict(ROOT=GUIDE,C=GUIDE/'content',json=json,pathlib=pathlib,E=html.escape)
exec(compile(ast.Module(body=nodes,type_ignores=[]),str(GUIDE/'build.py'),'exec'),namespace)
build=types.SimpleNamespace(current_tool_settings=namespace['current_tool_settings'],p4_supplement=namespace['p4_supplement'])
source=ROOT/'progression/resources/p4-supplement.json'
projection=GUIDE/'content/p4-supplement.json'
assert source.read_bytes()==projection.read_bytes()
spec=json.loads(source.read_text(encoding='utf-8'))
assert len(spec['milestones'])==6
for file in ('build.py',):
    ast.parse((GUIDE/file).read_text(encoding='utf-8'))
a=ROOT/'guide-locale/resources/commands.json'
b=GUIDE/'content/p3-commands.json'
assert a.read_bytes()==b.read_bytes()
commands={row['command']:row for row in json.loads(a.read_text(encoding='utf-8'))}
assert all(c in commands for c in ('/menu tech','/wq industry','/wq industry register','/wq industry cargo','/wq industry claim <里程碑ID>'))
class IDs(HTMLParser):
    def __init__(self): super().__init__();self.ids=set()
    def handle_starttag(self,tag,attrs):
        i=dict(attrs).get('id')
        if i:
            assert i not in self.ids,i
            self.ids.add(i)
with tempfile.TemporaryDirectory() as d:
    config=Path(d)/'Items.yml'
    config.write_text('PICKAXE_OF_THE_SEEKER:\n  max-range: 6\nPICKAXE_OF_VEIN_MINING:\n  max-blocks: 16\n',encoding='utf-8')
    actual=build.current_tool_settings(spec,config)
    assert actual[('PICKAXE_OF_VEIN_MINING','max-blocks')]==16
    game={'quests':[{'id':'vol22'}]}
    page=build.p4_supplement(game,config)
    ids=IDs();ids.feed(page)
    assert 'industrial-milestones' in ids.ids and 'equipment-tips' in ids.ids
    assert '连采上限：16 块' in page and '连采上限 24 块' not in page
    for m in spec['milestones']:
        assert 'industry-'+m['id'] in ids.ids
        assert html.escape(m['requirement']) in page
        assert html.escape(m['note']) in page
        for reward in m['rewards']['items']:
            assert html.escape(reward['name']+' ×'+str(reward['amount'])) in page
        if m['rewards']['xp']:assert '研究经验 '+str(m['rewards']['xp'])+' 点' in page
    for x in spec['equipmentTips']:
        assert html.escape(x['name']) in page and html.escape(x['search']) in page
    for x in spec['researchCosts']:
        assert html.escape(x['name']) in page
    assert build.p4_supplement({'quests':[]},config)==''
    config.write_text('broken: [',encoding='utf-8')
    assert build.current_tool_settings(spec,config)=={}
print("P4_GUIDE_PROJECTION_PASS",len(spec['milestones']),len(spec['equipmentTips']),len(spec['researchCosts']),len(commands))
