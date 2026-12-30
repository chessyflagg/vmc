#!/usr/bin/env python3
import struct,tempfile
from pathlib import Path
from boundary_audit import header,inside,outside,region_bounds,overlap,nbt
assert region_bounds(-1,-2)==[-512,-1,-1024,-513]
assert inside([-12000,11999,-12000,11999],12000)
assert not inside([-12000,12000,0,0],12000)
assert outside([12512,13023,0,511],12512)
assert not outside([12288,12799,0,511],12512)
assert overlap([0,511,0,511],[511,512,511,512])
with tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parent) as td:
 p=Path(td)/'r.0.0.mca'
 raw=bytearray(8192);raw[:4]=(2*256+1).to_bytes(4,'big')
 p.write_bytes(raw+b'\x00'*32)
 assert header(p)[0]==[(0,2,1,0)] # Minecraft may leave a partial last sector
 raw[4:8]=raw[:4];p.write_bytes(raw+b'\x00'*32)
 try:header(p);raise AssertionError('overlap accepted')
 except ValueError as e:assert 'overlap' in str(e)
 raw[4:8]=(99*256+1).to_bytes(4,'big');p.write_bytes(raw+b'\x00'*32)
 try:header(p);raise AssertionError('allocated sector beyond EOF accepted')
 except ValueError as e:assert 'invalid region sector' in str(e)
print('HEADER_BOUNDARY_GUARDS_PASS')
