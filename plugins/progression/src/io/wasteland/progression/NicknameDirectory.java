package io.wasteland.progression;

import io.wasteland.progression.season.CanonicalKV;
import io.wasteland.progression.season.DurableCanonicalStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.Normalizer;
import java.util.*;

/** UUID is the only identity. Raw names/nicknames are a local display and lookup directory, never permissions. */
final class NicknameDirectory implements AutoCloseable {
    static final String HEADER="WASTELAND-NICKNAMES|1";
    static final long DEFAULT_COOLDOWN_MS=72L*60*60*1000;
    private static final int MAX_ENTRIES=10000;
    private static final Set<String> RESERVED=Set.of("admin","administrator","console","server","owner","moderator","mod","op","cancel","reset","who","list","me","help","set","管理员","服主","系统","服务器","控制台","管理");
    record Entry(UUID id,String login,String nickname,long changedAt) {}
    enum Outcome { CHANGED, NO_CHANGE, INVALID, CONFLICT, COOLDOWN, UNAVAILABLE, UNKNOWN }
    record Result(Outcome outcome,long remainingMs) {}
    record Lookup(Entry entry,boolean ambiguous) {}
    final DurableCanonicalStore store;
    private Map<UUID,Entry> rows;
    NicknameDirectory(Path f)throws IOException {
        store=Files.exists(f,LinkOption.NOFOLLOW_LINKS)?DurableCanonicalStore.openExisting(f):DurableCanonicalStore.createNew(f,CanonicalKV.encode(HEADER,Map.of()));
        try{rows=decode(store.currentBody());}catch(IOException|RuntimeException e){store.close();throw e;}
    }
    boolean ready(){return store.fault().isEmpty();}
    static String key(String s){return Normalizer.normalize(s==null?"":s,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);}
    static String sanitized(String raw){
        if(raw==null)return null;
        String n=Normalizer.normalize(raw,Normalizer.Form.NFKC);
        if(n.codePointCount(0,n.length())<2||n.codePointCount(0,n.length())>12||RESERVED.contains(key(n)))return null;
        if(!n.codePoints().allMatch(c->c=='_'||(c>='0'&&c<='9')||(c>='A'&&c<='Z')||(c>='a'&&c<='z')||Character.UnicodeScript.of(c)==Character.UnicodeScript.HAN))return null;
        return n;
    }
    static boolean validLogin(String raw){return raw!=null&&raw.matches("[A-Za-z0-9_]{1,16}");}
    private static String enc(String s){return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));}
    private static String dec(String s){String v=new String(Base64.getUrlDecoder().decode(s),StandardCharsets.UTF_8);if(!enc(v).equals(s))throw new IllegalArgumentException("noncanonical nickname field");return v;}
    private static Map<UUID,Entry> decode(String body)throws IOException{
        var map=CanonicalKV.decode(HEADER,body);
        if(map.size()>MAX_ENTRIES)throw new IOException("too many nickname entries");
        Map<UUID,Entry> out=new HashMap<>();Set<String> aliases=new HashSet<>();
        for(var r:map.entrySet()){
            UUID id=UUID.fromString(r.getKey());if(!id.toString().equals(r.getKey()))throw new IOException("invalid UUID");
            String[] f=r.getValue().split(",",-1);if(f.length!=3)throw new IOException("invalid row");
            String login=dec(f[0]),nick=dec(f[1]);long ms=Long.parseLong(f[2]);
            if(!validLogin(login)||ms<0||(!nick.isEmpty()&&(!nick.equals(sanitized(nick))||!aliases.add(key(nick))||ms==0)))throw new IOException("invalid nickname record");
            out.put(id,new Entry(id,login,nick,ms));
        }
        return Map.copyOf(out);
    }
    private boolean save(Map<UUID,Entry> next){
        if(!ready()||next.size()>MAX_ENTRIES)return false;
        Map<String,String> vals=new TreeMap<>();
        next.forEach((id,e)->vals.put(id.toString(),enc(e.login())+","+enc(e.nickname())+","+e.changedAt()));
        try{store.persistBody(CanonicalKV.encode(HEADER,vals));rows=Map.copyOf(next);return true;}
        catch(RuntimeException e){return false;}
    }
    synchronized boolean observe(Map<UUID,String> observed){
        if(!ready())return false;
        Map<UUID,Entry> n=new HashMap<>(rows);
        for(var e:observed.entrySet()){
            if(e.getKey()==null||!validLogin(e.getValue()))continue;
            Entry old=n.get(e.getKey());
            if(old==null)n.put(e.getKey(),new Entry(e.getKey(),e.getValue(),"",0));
            else if(!old.login().equals(e.getValue()))n.put(e.getKey(),new Entry(old.id(),e.getValue(),old.nickname(),old.changedAt()));
        }
        return n.equals(rows)||save(n);
    }
    synchronized Entry get(UUID id){return ready()?rows.get(id):null;}
    synchronized List<Entry> entries(){return ready()?rows.values().stream().sorted(Comparator.comparing(e->key(e.login()))).toList():List.of();}
    private boolean rawCollision(Entry e,String nick){return rows.values().stream().anyMatch(o->!o.id().equals(e.id())&&key(o.login()).equals(key(nick)));}
    synchronized String alias(UUID id){
        Entry e=get(id);return e==null||e.nickname().isEmpty()||rawCollision(e,e.nickname())?"":e.nickname();
    }
    synchronized Lookup lookup(String name){
        if(!ready()||name==null||name.isBlank())return new Lookup(null,false);
        var precise=rows.values().stream().filter(e->e.login().equals(name)).toList();if(precise.size()==1)return new Lookup(precise.getFirst(),false);if(precise.size()>1)return new Lookup(null,true);
        String k=key(name);var raw=rows.values().stream().filter(e->key(e.login()).equals(k)).toList();
        if(raw.size()>1)return new Lookup(null,true);
        if(raw.size()==1)return new Lookup(raw.getFirst(),false);
        return rows.values().stream().filter(e->!e.nickname().isEmpty()&&key(e.nickname()).equals(k)&&!rawCollision(e,e.nickname())).findFirst().map(e->new Lookup(e,false)).orElse(new Lookup(null,false));
    }
    synchronized UUID exactAlias(String input){
        if(!ready()||input==null||input.isBlank())return null;
        String k=key(input);
        if(rows.values().stream().anyMatch(e->key(e.login()).equals(k)))return null;
        return rows.values().stream().filter(e->!e.nickname().isEmpty()&&key(e.nickname()).equals(k)&&!rawCollision(e,e.nickname())).map(Entry::id).findFirst().orElse(null);
    }
    synchronized Result change(UUID id,String raw,String requested,long now,long cooldown,boolean admin){
        if(!ready()||now<=0||cooldown<0)return new Result(Outcome.UNAVAILABLE,0);
        Entry e=rows.get(id);if(e==null||!e.login().equals(raw))return new Result(Outcome.UNKNOWN,0);
        String next=requested==null?"":sanitized(requested);
        if(next==null)return new Result(Outcome.INVALID,0);
        if(!next.isEmpty()&&key(next).equals(key(e.login())))return new Result(Outcome.INVALID,0);
        if(e.nickname().equals(next))return new Result(Outcome.NO_CHANGE,0);
        if(!next.isEmpty()&&(rawCollision(e,next)||rows.values().stream().anyMatch(o->!o.id().equals(e.id())&&!o.nickname().isEmpty()&&key(o.nickname()).equals(key(next)))))return new Result(Outcome.CONFLICT,0);
        long elapsed=now>=e.changedAt()?now-e.changedAt():0;
        if(!admin&&e.changedAt()>0&&elapsed<cooldown)return new Result(Outcome.COOLDOWN,cooldown-elapsed);
        Map<UUID,Entry> m=new HashMap<>(rows);m.put(id,new Entry(id,e.login(),next,now));
        return new Result(save(m)?Outcome.CHANGED:Outcome.UNAVAILABLE,0);
    }
    @Override public void close(){store.close();}
}
