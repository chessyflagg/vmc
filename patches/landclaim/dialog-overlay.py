#!/usr/bin/env python3
"""Pinned LandClaim 4.0.2 Java dialog display translation; no executable code changes."""
import argparse
import hashlib
import json
import struct
import zipfile
from pathlib import Path

BASE = '8f4d84fda10216dc0aad91289541587c3cf32c7aa6a66d5d1a088312bc4f7c49'
CLASS = 'org/ayosynk/landClaimPlugin/gui/dialog/ClaimDialogs.class'
# Explicit CONSTANT_String slots in the exact official 4.0.2 artifact.
# Member, CoOwner, NewRole, default claim name, input IDs, enum values,
# permission nodes, regexes and callbacks are deliberately not translated.
TEXT = {
    395: ('<color:#A0A0A0>Owner <color:#00E262>\x01 <color:#A0A0A0>· Chunks <color:#FFFFFF>\x01<color:#A0A0A0>/<color:#FFFFFF>\x01 <color:#A0A0A0>· Warps <color:#FFFFFF>\x01',
          '<color:#A0A0A0>所有者 <color:#00E262>\x01 <color:#A0A0A0>· 区块 <color:#FFFFFF>\x01<color:#A0A0A0>/<color:#FFFFFF>\x01 <color:#A0A0A0>· 传送点 <color:#FFFFFF>\x01'),
    468: ('Entities', '展示实体'),
    470: ('Particles', '粒子'),
    472: ('<color:#00E262><b>Borders <color:#A0A0A0>· <color:#FFFFFF>\x01', '<color:#00E262><b>边界显示 <color:#A0A0A0>· <color:#FFFFFF>\x01'),
    490: ('<color:#00E262>ON', '<color:#00E262>开启'),
    492: ('<color:#E20000>OFF', '<color:#E20000>关闭'),
    494: ('<color:#E20000><b>PvP <color:#A0A0A0>· \x01', '<color:#E20000><b>玩家对战 <color:#A0A0A0>· \x01'),
    511: ('<color:#E2B700><b>TNT <color:#A0A0A0>· \x01', '<color:#E2B700><b>TNT爆炸 <color:#A0A0A0>· \x01'),
    525: ('<color:#00E262><b>Mob Spawning <color:#A0A0A0>· \x01', '<color:#00E262><b>生物生成 <color:#A0A0A0>· \x01'),
    539: ('<color:#00E262><b>Fluid Flow <color:#A0A0A0>· \x01', '<color:#00E262><b>跨界流体 <color:#A0A0A0>· \x01'),
    553: ('<color:#E2B700>HIDDEN', '<color:#E2B700>隐藏'),
    555: ('<color:#00E262>VISIBLE', '<color:#00E262>可见'),
    557: ('<color:#FFFFFF><b>Locator Bar <color:#A0A0A0>· \x01', '<color:#FFFFFF><b>玩家定位栏 <color:#A0A0A0>· \x01'),
    560: ('<color:#A0A0A0>Hide players inside this claim from the 1.21.6+ Locator Bar', '<color:#A0A0A0>在原版玩家定位栏中隐藏此领地内的玩家'),
    650: ('<color:#A0A0A0>Save name and owner alias', '<color:#A0A0A0>保存领地名称与所有者别名'),
    660: ('<color:#E2B700>Reset Claim Name', '<color:#E2B700>恢复默认领地名称'),
    662: ('<color:#A0A0A0>Restore default player claim name', '<color:#A0A0A0>恢复玩家领地的默认名称'),
    712: ('<color:#A0A0A0>Save title text and display modes', '<color:#A0A0A0>保存标题文字及显示方式'),
    772: ('<color:#00E262>Role Name', '<color:#00E262>角色名称'),
    796: ('<color:#E2B700>Priority <color:#A0A0A0>(number)', '<color:#E2B700>优先级 <color:#A0A0A0>（数字）'),
    837: ('<color:#A0A0A0>Editing built-in role <color:#00E262>\x01', '<color:#A0A0A0>正在编辑内置角色 <color:#00E262>\x01'),
    840: ('<color:#A0A0A0>Configure role name, hierarchy priority, and permission flags', '<color:#A0A0A0>设置角色名称、权限优先级及具体权限'),
    1240: ('<color:#00E262>Enable Enter & Exit Titles', '<color:#00E262>启用进出领地标题'),
    1257: ('<color:#00E262>Entry Title Text', '<color:#00E262>进入领地时的文字'),
    1264: ('<color:#A0A0A0>Entry Slot', '<color:#A0A0A0>进入时的显示位置'),
    1268: ('<color:#FFFFFF>Title', '<color:#FFFFFF>主标题'),
    1273: ('<color:#00E262>Subtitle', '<color:#00E262>副标题'),
    1287: ('<color:#FFFFFF>Exit Title Text', '<color:#FFFFFF>离开领地时的文字'),
    1294: ('<color:#A0A0A0>Exit Slot', '<color:#A0A0A0>离开时的显示位置'),
    1340: ('<color:#00E262>Claim Name', '<color:#00E262>领地名称'),
    1344: ('<color:#FFFFFF>Owner Alias <color:#A0A0A0>(blank = reset)', '<color:#FFFFFF>所有者别名 <color:#A0A0A0>（留空重置）'),
}

def digest(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

def parse(b):
    if b[:4] != b'\xca\xfe\xba\xbe':
        raise ValueError('not a Java class')
    count = struct.unpack_from('>H', b, 8)[0]
    i, k, pool = 10, 1, {}
    widths = {3:4,4:4,5:8,6:8,7:2,8:2,9:4,10:4,11:4,12:4,15:3,16:2,17:4,18:4,19:2,20:2}
    while k < count:
        start = i
        tag = b[i]; i += 1
        if tag == 1:
            length = struct.unpack_from('>H', b, i)[0]; i += 2
        else:
            length = widths[tag]
        pool[k] = (tag, b[i:i+length], start, i+length)
        i += length
        k += 2 if tag in (5,6) else 1
    return count, pool, i

def overlay(b):
    count, pool, end = parse(b)
    additions = []
    redirect = {}
    for idx, (old, new) in TEXT.items():
        tag, ref, _, _ = pool[idx]
        if tag != 8:
            raise ValueError(f'not a CONSTANT_String: {idx}')
        key = struct.unpack('>H', ref)[0]
        if pool[key][:2] != (1,old.encode()):
            raise ValueError(f'original literal differs: {idx}')
        if old.count('\x01') != new.count('\x01') or old.count('\x02') != new.count('\x02'):
            raise ValueError('changed string-concat recipe placeholders')
        # Append private UTF8 entries; original entries may be shared by identifiers.
        raw = new.encode('utf8')
        redirect[idx] = count + len(additions)
        additions.append(b'\x01'+struct.pack('>H',len(raw))+raw)
    out = bytearray(b[:8]+struct.pack('>H',count+len(additions)))
    for k, (tag,value,a,z) in pool.items():
        out.extend(b'\x08'+struct.pack('>H',redirect[k]) if k in redirect else b[a:z])
    out.extend(b''.join(additions)); out.extend(b[end:])
    new_count, new_pool, new_end = parse(out)
    assert new_count == count+len(TEXT)
    assert bytes(out[new_end:]) == b[end:]  # all methods/fields/attributes and executable bytecode
    assert {k for k in pool if new_pool[k][:2]!=pool[k][:2]} == set(TEXT)
    for idx,(_,new) in TEXT.items():
        assert new_pool[redirect[idx]][:2] == (1,new.encode())
    return bytes(out)

def main():
    a=argparse.ArgumentParser(description=__doc__)
    a.add_argument('base',type=Path)
    a.add_argument('out',type=Path)
    args=a.parse_args()
    if digest(args.base)!=BASE or args.out.exists():
        raise SystemExit('requires exact official LandClaim 4.0.2 SHA256 and a new output')
    with zipfile.ZipFile(args.base) as z:
        if any(n.upper().startswith('META-INF/') and n.upper().endswith(('.SF','.RSA','.DSA','.EC')) for n in z.namelist()):
            raise SystemExit('signed JAR; cannot apply overlay')
        if len(z.namelist())!=len(set(z.namelist())) or CLASS not in z.namelist():
            raise SystemExit('unexpected JAR structure')
        changed=overlay(z.read(CLASS))
        with zipfile.ZipFile(args.out,'x') as w:
            w.comment=z.comment
            for e in z.infolist():
                w.writestr(e,changed if e.filename==CLASS else z.read(e.filename))
    with zipfile.ZipFile(args.base) as z, zipfile.ZipFile(args.out) as w:
        assert w.testzip() is None and z.namelist()==w.namelist()
        assert {n for n in z.namelist() if z.read(n)!=w.read(n)}=={CLASS}
        print(json.dumps({'result':'DISPLAY_ONLY','literals':len(TEXT),'classes_changed':1,'base_sha256':BASE,'output_sha256':digest(args.out),'class_sha256':hashlib.sha256(w.read(CLASS)).hexdigest()},ensure_ascii=False))
if __name__=='__main__':
    main()
