import json, socket, struct, sys
def vi(n):
    n &= 0xffffffff
    a=bytearray()
    while n>=128:
        a.append((n&127)|128);n>>=7
    a.append(n);return bytes(a)
h=sys.argv[1] if len(sys.argv)>1 else '127.0.0.1'
port=25565
def recv(n):
    out=b''
    while len(out)<n:
        x=s.recv(n-len(out))
        if not x: raise EOFError('Minecraft socket closed')
        out+=x
    return out
def readvar():
    x=0
    for i in range(5):
        b=recv(1)[0];x|=(b&127)<<(7*i)
        if b<128:return x
    raise ValueError('invalid VarInt')
with socket.create_connection((h,port),5) as s:
    s.settimeout(5)
    a=h.encode()
    b=b'\x00'+vi(-1)+vi(len(a))+a+struct.pack('!H',port)+b'\x01'
    s.sendall(vi(len(b))+b+b'\x01\x00')
    n=readvar()
    assert 0<n<500000 and readvar()==0
    data=json.loads(recv(readvar()))
    print(json.dumps({k:data.get(k) for k in ['version','description','players','enforcesSecureChat']},ensure_ascii=True))
