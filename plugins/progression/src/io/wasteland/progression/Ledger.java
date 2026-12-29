package io.wasteland.progression;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

/** Durable, single-writer campaign state; no Bukkit dependencies. */
public final class Ledger implements AutoCloseable {
    public record Goal(String key, int target, boolean donation) {
        public Goal { key=token(key); if(target<1) throw new IllegalArgumentException("target"); }
    }
    public record Era(String id, List<Goal> goals) {
        public Era { id=token(id); goals=List.copyOf(goals); if(goals.stream().map(Goal::key).distinct().count()!=goals.size()) throw new IllegalArgumentException("duplicate goal"); }
    }
    public record Donation(String id, int era, String player, String goal, int quantity) {}
    public record Receipt(String id, String status) {}
    public record View(int era, String eraId, boolean ready, String transition, boolean paused,
                       Map<String,Integer> counts, Map<String,Integer> caps, Optional<Donation> pendingDonation) {}
    public static final List<Era> DEFAULT_ERAS=List.of(
        new Era("salvage", List.of(new Goal("planks",64,true),new Goal("stone",64,true),new Goal("iron",12,true))),
        new Era("rebuild", List.of(new Goal("iron",64,true),new Goal("redstone",32,true),new Goal("copper",16,true),new Goal("power",1,false))),
        new Era("industry", List.of(new Goal("cold_sample",8,false),new Goal("shipment",1,false),new Goal("relay",1,false))),
        new Era("counterattack", List.of())
    );
    private final Path path; private final List<Era> eras;
    private final FileChannel channel; private final FileLock lock;
    private Properties state;
    private boolean closed; private boolean faulted;
    private static String token(String s) {
        if(s==null||!s.matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("invalid key");
        return s;
    }
    private static String uuid(String s) { return UUID.fromString(s).toString(); }
    private static String id(String s) { return token(s); }
    private static int num(Properties p,String k) {return Integer.parseInt(p.getProperty(k,"0"));}
    private static Properties cloneOf(Properties p) {Properties n=new Properties(); n.putAll(p);return n;}
    private String fingerprint() {return UUID.nameUUIDFromBytes(eras.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();}
    public Ledger(Path path,List<Era> eras)throws IOException {
        this.path=path.toAbsolutePath().normalize();this.eras=List.copyOf(eras);
        if(this.eras.size()<2 || this.eras.getLast().goals().size()!=0 || this.eras.subList(0,this.eras.size()-1).stream().anyMatch(e->e.goals().isEmpty()))throw new IllegalArgumentException("era definitions");
        Files.createDirectories(this.path.getParent());
        channel=FileChannel.open(this.path.resolveSibling(this.path.getFileName()+".lock"),CREATE,WRITE);
        FileLock got=null;
        try {got=channel.tryLock(); if(got==null)throw new IOException("campaign already loaded");}
        catch(Exception e){channel.close();throw new IOException("campaign lock",e);}
        lock=got;
        try {
            if(Files.exists(this.path)){try(InputStream in=Files.newInputStream(this.path)){state=new Properties();state.load(in);} validate(state);}
            else {state=new Properties();state.setProperty("schema","1");state.setProperty("definitions",fingerprint());state.setProperty("era","0");state.setProperty("transition","NONE"); state.setProperty("paused","false");persist(state);}
        } catch(Exception e){close();throw new IOException("campaign load: refusing to reset invalid state",e);}
    }
    private int era(Properties p){return num(p,"era");}
    private Goal goal(Properties p,String key) {
        return eras.get(era(p)).goals.stream().filter(g->g.key.equals(key)).findFirst().orElseThrow(()->new IllegalArgumentException("unknown current goal "+key));
    }
    private String prefix(int era){return "era."+era+".";}
    private String countKey(int era,String key){return prefix(era)+"count."+token(key);}
    private String contributionKey(int era,String player,String key){return prefix(era)+"contrib."+uuid(player)+"."+token(key);}
    private String eventKey(int era,String event){return prefix(era)+"event."+id(event);}
    private String receiptKey(int era,String player){return prefix(era)+"reward."+uuid(player);}
    private boolean ready(Properties p) {int e=era(p);return e<eras.size()-1 && eras.get(e).goals.stream().allMatch(g->num(p,countKey(e,g.key))>=g.target);}
    private Optional<Donation> pending(Properties p) {
        String tx=p.getProperty("donation.id");
        return tx==null?Optional.empty():Optional.of(new Donation(id(tx),num(p,"donation.era"),uuid(p.getProperty("donation.player")),token(p.getProperty("donation.goal")),num(p,"donation.quantity")));
    }
    private void validate(Properties p) {
        if(!"1".equals(p.getProperty("schema"))||!fingerprint().equals(p.getProperty("definitions"))||!p.containsKey("era"))throw new IllegalStateException("schema or definition mismatch");
        int e=era(p);if(e<0||e>=eras.size())throw new IllegalStateException("era");
        String tr=p.getProperty("transition");if(!Set.of("NONE","REQUESTED","APPLYING").contains(tr))throw new IllegalStateException("transition");
        if(!Set.of("true","false").contains(p.getProperty("paused")))throw new IllegalStateException("pause flag");
        if(!tr.equals("NONE")&&!ready(p))throw new IllegalStateException("transition without ready objectives");
        for(int i=0;i<=e;i++)for(Goal g:eras.get(i).goals){
            int n=num(p,countKey(i,g.key));if(n<0||n>g.target||(i<e&&n!=g.target))throw new IllegalStateException("count range");
            int sum=0;String pr=prefix(i)+"contrib.";
            for(String k:p.stringPropertyNames()) if(k.startsWith(pr)&&k.endsWith("."+g.key)){int x=num(p,k);if(x<1)throw new IllegalStateException("contribution");sum=Math.addExact(sum,x);}
            if(sum!=n)throw new IllegalStateException("count vs contributions");
        }
        pending(p).ifPresent(d->{Goal g=goal(p,d.goal);if(!g.donation||d.era!=e||d.quantity<1||d.quantity>g.target-num(p,countKey(e,d.goal))||!tr.equals("NONE"))throw new IllegalStateException("invalid donation transaction");});
        for(String k:p.stringPropertyNames())if(k.contains(".reward.")&&!Set.of("AVAILABLE","IN_FLIGHT","DONE").contains(p.getProperty(k)))throw new IllegalStateException("reward status");
    }
    private void persist(Properties p)throws IOException {
        validate(p);Path tmp=Files.createTempFile(path.getParent(),path.getFileName().toString()+".",".tmp");
        try {
            try(FileOutputStream out=new FileOutputStream(tmp.toFile())){p.store(out,"WastelandProgression, schema 1");out.getFD().sync();}
            Files.move(tmp,path,ATOMIC_MOVE,REPLACE_EXISTING);
            // Linux supports fsync on directories; on Windows the file move is still atomic.
            try(FileChannel dir=FileChannel.open(path.getParent(),READ)){dir.force(true);}catch(AccessDeniedException|UnsupportedOperationException ignored){}
        }finally{Files.deleteIfExists(tmp);}
    }
    private void commit(Consumer<Properties> change)throws IOException {
        if(closed||faulted)throw new IllegalStateException("closed or storage fault; reopen and reconcile"); Properties n=cloneOf(state);change.accept(n);try{persist(n);}catch(IOException ex){faulted=true;throw ex;}state=n;
    }
    private boolean blocked(){return faulted||Boolean.parseBoolean(state.getProperty("paused"))||!state.getProperty("transition").equals("NONE")||pending(state).isPresent();}
    public synchronized View view(){
        int e=era(state);Map<String,Integer> counts=new LinkedHashMap<>(),caps=new LinkedHashMap<>();
        for(Goal g:eras.get(e).goals){counts.put(g.key,num(state,countKey(e,g.key)));caps.put(g.key,g.target);}
        return new View(e,eras.get(e).id,ready(state),state.getProperty("transition"),Boolean.parseBoolean(state.getProperty("paused")),Collections.unmodifiableMap(counts),Collections.unmodifiableMap(caps),pending(state));
    }
    public synchronized Map<String,Integer> contributions(int era,String player){
        uuid(player);if(era<0||era>=eras.size())throw new IllegalArgumentException("era");
        var m=new LinkedHashMap<String,Integer>();for(Goal g:eras.get(era).goals){int n=num(state,contributionKey(era,player,g.key));if(n>0)m.put(g.key,n);}return Collections.unmodifiableMap(m);
    }
    private void add(Properties p,int e,String player,String key,int amount,String event){
        String ck=countKey(e,key),pk=contributionKey(e,player,key);
        p.setProperty(ck,Integer.toString(Math.addExact(num(p,ck),amount)));
        p.setProperty(pk,Integer.toString(Math.addExact(num(p,pk),amount)));
        p.setProperty(eventKey(e,event),"1");
    }
    /** Prepare donation before touching Minecraft inventory. A recovered pending transaction blocks all progress until reconciled. */
    public synchronized Optional<Donation> reserveDonation(int expectedEra,String event,String player,String key,int offered)throws IOException{
        id(event);uuid(player);if(expectedEra!=era(state)||blocked()||offered<1||state.containsKey(eventKey(expectedEra,event)))return Optional.empty();
        Goal g=goal(state,key); if(!g.donation)return Optional.empty(); int amount=Math.min(offered,g.target-num(state,countKey(expectedEra,key))); if(amount<1)return Optional.empty();
        Donation d=new Donation(event,expectedEra,player,key,amount);
        commit(p->{p.setProperty("donation.id",d.id);p.setProperty("donation.era",Integer.toString(d.era));p.setProperty("donation.player",d.player);p.setProperty("donation.goal",d.goal);p.setProperty("donation.quantity",Integer.toString(d.quantity));});
        return Optional.of(d);
    }
    /** Call only after inventory write is confirmed; no automatic retry after a crash. */
    public synchronized boolean resolveDonation(String tx,boolean debited)throws IOException{
        Optional<Donation> pend=pending(state); if(pend.isEmpty()||!pend.get().id.equals(tx))return false; Donation d=pend.get();
        commit(p->{if(debited)add(p,d.era,d.player,d.goal,d.quantity,d.id); for(String k:List.of("id","era","player","goal","quantity"))p.remove("donation."+k);});
        return true;
    }
    /** Trusted plugin event only; callers must pass stable milestone or entity ID. */
    public synchronized int credit(int expectedEra,String event,String player,String key,int amount)throws IOException{
        id(event);uuid(player);if(expectedEra!=era(state)||blocked()||amount<1||state.containsKey(eventKey(expectedEra,event)))return 0;
        Goal g=goal(state,key);if(g.donation)return 0;int n=Math.min(amount,g.target-num(state,countKey(expectedEra,key)));if(n<1)return 0;
        commit(p->add(p,expectedEra,player,key,n,event));return n;
    }
    /** Explicit request after world objectives are done. */
    public synchronized boolean requestAdvance()throws IOException{
        if(blocked()||!ready(state))return false;commit(p->p.setProperty("transition","REQUESTED"));return true;
    }
    public synchronized boolean beginApply(boolean safeDawn,boolean bloodMoon,boolean profileValid)throws IOException{
        if(!safeDawn||bloodMoon||!profileValid||Boolean.parseBoolean(state.getProperty("paused"))||!state.getProperty("transition").equals("REQUESTED")||pending(state).isPresent())return false;
        commit(p->p.setProperty("transition","APPLYING"));return true;
    }
    /** Confirm only after target profile reload and readback; re-running after success is harmless. */
    public synchronized boolean confirmApply(int expectedEra,boolean verified)throws IOException{
        if(!verified||expectedEra!=era(state)||!state.getProperty("transition").equals("APPLYING"))return false;
        int e=era(state);Set<String> participants=new HashSet<>();String prefix=prefix(e)+"contrib.";
        for(String k:state.stringPropertyNames())if(k.startsWith(prefix))participants.add(k.substring(prefix.length()).split("\\.")[0]);
        commit(p->{for(String u:participants)p.setProperty(receiptKey(e,u),"AVAILABLE");p.setProperty("era",Integer.toString(e+1));p.setProperty("transition","NONE");});
        return true;
    }
    /** Operator can retry only after the previous difficulty profile is verified restored. */
    public synchronized boolean abortApply(boolean previousProfileVerified)throws IOException{
        if(!previousProfileVerified||!state.getProperty("transition").equals("APPLYING"))return false;commit(p->p.setProperty("transition","REQUESTED"));return true;
    }
    public synchronized void pause(boolean pause)throws IOException{commit(p->p.setProperty("paused",Boolean.toString(pause)));}
    public synchronized Optional<Receipt> receipt(int completedEra,String player){
        String k=receiptKey(completedEra,player),v=state.getProperty(k);return v==null?Optional.empty():Optional.of(new Receipt(k,v));
    }
    public synchronized Optional<Receipt> beginClaim(int completedEra,String player)throws IOException{
        String k=receiptKey(completedEra,player);if(completedEra<0||completedEra>=era(state)||!"AVAILABLE".equals(state.getProperty(k)))return Optional.empty();
        commit(p->p.setProperty(k,"IN_FLIGHT"));return Optional.of(new Receipt(k,"IN_FLIGHT"));
    }
    /** Confirm only after delivery; reconcile ambiguous interrupted claims manually. */
    public synchronized boolean resolveClaim(int completedEra,String player,boolean delivered)throws IOException{
        String k=receiptKey(completedEra,player);if(!"IN_FLIGHT".equals(state.getProperty(k)))return false;
        commit(p->p.setProperty(k,delivered?"DONE":"AVAILABLE"));return true;
    }
    @Override public synchronized void close()throws IOException{
        if(!closed){closed=true;try{lock.release();}finally{channel.close();}}
    }
}
