package io.wasteland.progression;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.StandardOpenOption.*;

/** Single-writer durable V3 ledger. Separate from V2 expansion ledger. */
final class CampaignLedger implements AutoCloseable {
    record Donation(String tx,String player,String name,String goal,int amount){}
    record Credit(String player,String name,String goal,String event,int amount){}
    record Rank(String id,String name,double score,int chapters){}
    final CampaignPlan plan;
    private final Path path;
    private final FileChannel channel;
    private final FileLock lock;
    private Properties state;
    private boolean closed,fault;
    CampaignLedger(Path path,CampaignPlan plan)throws IOException{
        this.path=path.toAbsolutePath();this.plan=plan;
        Files.createDirectories(path.toAbsolutePath().getParent());
        channel=FileChannel.open(path.resolveSibling(path.getFileName()+".lock"),CREATE,WRITE);
        FileLock l;
        try{l=channel.tryLock();if(l==null)throw new IOException("campaign already open");}catch(Exception e){channel.close();throw new IOException("campaign lock",e);}
        lock=l;
        try{
            if(Files.exists(path)){state=new Properties();try(var in=Files.newInputStream(path)){state.load(in);}validate(state);}
            else {state=new Properties();state.setProperty("schema","3");state.setProperty("fingerprint",plan.fingerprint);state.setProperty("era","0");state.setProperty("transition","NONE");state.setProperty("paused","false");persist(state);}
        }catch(Exception e){close();throw new IOException("refusing to reset invalid campaign",e);}
    }
    static String uuid(String u){return UUID.fromString(u).toString();}
    static String token(String s){if(s==null||!s.matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("key");return s;}
    static String name(String s){if(s==null||!s.matches("[\\p{L}\\p{N}_-]{1,32}"))throw new IllegalArgumentException("player name");return s;}
    private int n(Properties p,String k){return Integer.parseInt(p.getProperty(k,"0"));}
    private int era(Properties p){return n(p,"era");}
    int era(){return era(state);}
    int difficulty(){return CampaignPlan.difficulty(era());}
    String transition(){return state.getProperty("transition");}
    boolean paused(){return Boolean.parseBoolean(state.getProperty("paused"));}
    boolean completed(){return era()==4;}
    private String countKey(String g){return "count."+g;}
    private String contribKey(String g,String u){return "contrib."+g+"."+uuid(u);}
    private String eventKey(String e){return "event."+token(e);}
    private String receiptKey(String r,String u){return "receipt."+token(r)+"."+uuid(u);}
    private int count(Properties p,String g){return n(p,countKey(g));}
    int count(String g){return count(state,g);}
    int contribution(String g,String u){return n(state,contribKey(g,u));}
    /** Immutable, read-only completed chapter contribution snapshot; no legacy state modifications. */
    Map<String,Map<UUID,Integer>> chapterContributions(int ch) {
        if(!done(ch))throw new IllegalArgumentException("chapter not completed");
        var out = new LinkedHashMap<String,Map<UUID,Integer>>();
        var ids = participants(state,ch);
        for(var g:plan.chapter(ch).goals()) {
            var map = new LinkedHashMap<UUID,Integer>();
            for(String u:ids) {
                int amount=contribution(g.key(),u);
                if(amount>0)map.put(UUID.fromString(u),amount);
            }
            out.put(g.key(),Map.copyOf(map));
        }
        return Map.copyOf(out);
    }
    String playerName(String u){return state.getProperty("name."+uuid(u),"unknown");}
    private boolean done(Properties p,int ch){return plan.chapter(ch).goals().stream().allMatch(g->count(p,g.key())==g.target());}
    boolean done(int ch){return done(state,ch);}
    private boolean open(Properties p,CampaignPlan.Goal g){
        var c=plan.chapter(g.chapter());
        return era(p)==c.era()&&c.prerequisites().stream().allMatch(i->done(p,i))&&count(p,g.key())<g.target();
    }
    boolean open(CampaignPlan.Goal g){return !blocked()&&open(state,g);}
    boolean chapterOpen(int ch){var c=plan.chapter(ch);return era()==c.era()&&c.prerequisites().stream().allMatch(this::done);}
    List<CampaignPlan.Goal> openGoals(String kind){return plan.goals.values().stream().filter(g->g.kind().equals(kind)&&open(g)).toList();}
    private boolean ready(Properties p){return era(p)<4&&plan.era(era(p)).stream().allMatch(c->done(p,c.id()));}
    boolean ready(){return ready(state);}
    private Optional<Donation> pending(Properties p){
        String tx=p.getProperty("donation.tx");
        return tx==null?Optional.empty():Optional.of(new Donation(token(tx),uuid(p.getProperty("donation.player")),name(p.getProperty("donation.name")),token(p.getProperty("donation.goal")),n(p,"donation.amount")));
    }
    Optional<Donation> pending(){return pending(state);}
    boolean blocked(){return fault||closed||paused()||!transition().equals("NONE")||pending().isPresent()||completed();}
    private Set<String> participants(Properties p,int ch){
        Set<String> out=new TreeSet<>();
        for(var g:plan.chapter(ch).goals()){
            String pr="contrib."+g.key()+".";
            for(String k:p.stringPropertyNames())if(k.startsWith(pr))out.add(uuid(k.substring(pr.length())));
        }
        return out;
    }
    private double score(Properties p,int ch,String u){
        var goals=plan.chapter(ch).goals();double score=0;
        // Equal weight per objective, normalized by target. No material quantity advantage.
        for(var g:goals)score+=100.0/goals.size()*n(p,contribKey(g.key(),u))/g.target();
        return score;
    }
    double score(int ch,String u){return score(state,ch,u);}
    private List<Rank> rankings(Properties p,int e){
        var chapters=plan.era(e);Set<String> ids=new TreeSet<>();
        chapters.forEach(c->ids.addAll(participants(p,c.id())));
        var out=new ArrayList<Rank>();
        for(String id:ids){double total=0;int ch=0;for(var c:chapters){double s=score(p,c.id(),id);total+=s;if(s>=5.0-1e-8)ch++;}
            out.add(new Rank(id,p.getProperty("name."+id,"unknown"),total,ch));}
        out.sort(Comparator.comparingDouble(Rank::score).reversed().thenComparing(Rank::name).thenComparing(Rank::id));
        return List.copyOf(out);
    }
    List<Rank> rankings(int e){return rankings(state,e);}
    List<Rank> chapterRanks(int ch){
        var out=new ArrayList<Rank>();for(String id:participants(state,ch))out.add(new Rank(id,playerName(id),score(ch,id),1));
        out.sort(Comparator.comparingDouble(Rank::score).reversed().thenComparing(Rank::name));return List.copyOf(out);
    }
    private boolean eligible(Properties p,int e,Rank r){return r.chapters()>=2||plan.era(e).stream().anyMatch(c->score(p,c.id(),r.id())>=30.0-1e-8);}
    private void validate(Properties p){
        if(!"3".equals(p.getProperty("schema"))||!plan.fingerprint.equals(p.getProperty("fingerprint"))||!p.containsKey("era"))throw new IllegalStateException("schema/definition mismatch");
        int e=era(p);if(e<0||e>4||!Set.of("NONE","REQUESTED","APPLYING").contains(p.getProperty("transition"))||!Set.of("true","false").contains(p.getProperty("paused")))throw new IllegalStateException("state");
        if(!"NONE".equals(p.getProperty("transition"))&&(!ready(p)||p.getProperty("applicant")==null))throw new IllegalStateException("invalid transition");
        Map<String,Integer> sums=new HashMap<>();
        Set<String> keys=p.stringPropertyNames();
        for(String k:keys)if(k.startsWith("contrib.")){
            int split=k.indexOf('.',8);if(split<0)throw new IllegalStateException("contribution key");
            String g=k.substring(8,split);if(!plan.goals.containsKey(g))throw new IllegalStateException("unknown contribution");
            uuid(k.substring(split+1));int q=n(p,k);if(q<1)throw new IllegalStateException("contribution");
            sums.merge(g,q,Math::addExact);
        }
        for(var g:plan.goals.values()){
            int x=count(p,g.key()),ge=plan.chapter(g.chapter()).era();
            if(x<0||x>g.target()||(ge<e&&x!=g.target())||(ge>e&&x!=0))throw new IllegalStateException("count "+g.key());
            if(x!=sums.getOrDefault(g.key(),0))throw new IllegalStateException("contribution sum "+g.key());
            if(x>0&&plan.chapter(g.chapter()).prerequisites().stream().anyMatch(c->!done(p,c)))throw new IllegalStateException("locked contribution");
        }
        for(int i=0;i<e;i++)if(p.getProperty("history."+i+".pioneer")==null||p.getProperty("history."+i+".at")==null)throw new IllegalStateException("missing history");
        pending(p).ifPresent(d->{var g=plan.goals.get(d.goal());if(g==null||!g.donation()||!open(p,g)||d.amount()<1||d.amount()>g.target()-count(p,g.key())||!"NONE".equals(p.getProperty("transition")))throw new IllegalStateException("invalid pending donation");});
        for(String k:p.stringPropertyNames())if(k.startsWith("receipt.")&&!Set.of("AVAILABLE","IN_FLIGHT","DONE").contains(p.getProperty(k)))throw new IllegalStateException("receipt");
    }
    private void persist(Properties p)throws IOException{
        validate(p);Path tmp=Files.createTempFile(path.getParent(),path.getFileName()+".",".tmp");
        try{try(FileOutputStream out=new FileOutputStream(tmp.toFile())){p.store(out,"Wasteland campaign v3");out.getFD().sync();}
            Files.move(tmp,path,ATOMIC_MOVE,REPLACE_EXISTING);
            try(FileChannel dir=FileChannel.open(path.getParent(),READ)){dir.force(true);}catch(AccessDeniedException|UnsupportedOperationException ignored){}
        }finally{Files.deleteIfExists(tmp);}
    }
    private void commit(Consumer<Properties> action)throws IOException{
        if(closed||fault)throw new IllegalStateException("ledger unavailable");
        Properties p=new Properties();p.putAll(state);action.accept(p);
        try{persist(p);}catch(IOException e){fault=true;throw e;}state=p;
    }
    private void add(Properties p,String u,String playerName,CampaignPlan.Goal g,String event,int amount){
        String cnt=countKey(g.key()),con=contribKey(g.key(),u);
        p.setProperty(cnt,Integer.toString(n(p,cnt)+amount));
        p.setProperty(con,Integer.toString(n(p,con)+amount));
        p.setProperty("name."+uuid(u),name(playerName));
        p.setProperty(eventKey(event),"1");
        if(done(p,g.chapter())){
            p.setProperty("chapter."+g.chapter()+".at",Instant.now().toString());
            for(String id:participants(p,g.chapter()))if(score(p,g.chapter(),id)>=5.0-1e-8)p.setProperty(receiptKey("c"+g.chapter(),id),"AVAILABLE");
        }
    }
    Optional<Donation> reserve(String tx,String player,String playerName,String key,int offered)throws IOException{
        token(tx);uuid(player);name(playerName);var g=plan.goals.get(key);
        if(blocked()||g==null||!g.donation()||!open(state,g)||offered<1||state.containsKey(eventKey(tx)))return Optional.empty();
        int x=Math.min(offered,g.target()-count(g.key()));Donation d=new Donation(tx,player,playerName,key,x);
        commit(p->{p.setProperty("donation.tx",tx);p.setProperty("donation.player",player);p.setProperty("donation.name",playerName);p.setProperty("donation.goal",key);p.setProperty("donation.amount",Integer.toString(x));});return Optional.of(d);
    }
    boolean resolveDonation(String tx,boolean debited)throws IOException{
        var opt=pending();if(opt.isEmpty()||!opt.get().tx().equals(tx))return false;var d=opt.get();
        commit(p->{if(debited)add(p,d.player(),d.name(),plan.goals.get(d.goal()),d.tx(),d.amount());for(String k:List.of("tx","player","name","goal","amount"))p.remove("donation."+k);});return true;
    }
    int credit(Credit credit)throws IOException{return creditBatch(List.of(credit));}
    int creditBatch(List<Credit> credits)throws IOException{
        if(blocked()||credits.isEmpty())return 0;
        int[] total={0};
        // Avoid disk writes for irrelevant events.
        if(credits.stream().noneMatch(c->{var g=plan.goals.get(c.goal());return g!=null&&(!g.donation()||g.kind().equals("airdrop"))&&open(state,g)&&c.amount()>0&&!state.containsKey(eventKey(c.event()));}))return 0;
        commit(p->{for(Credit c:credits){
            var g=plan.goals.get(c.goal());if(g==null||(g.donation()&&!g.kind().equals("airdrop"))||!open(p,g)||c.amount()<1||p.containsKey(eventKey(c.event())))continue;
            int amount=Math.min(c.amount(),g.target()-count(p,g.key()));add(p,c.player(),c.name(),g,c.event(),amount);total[0]+=amount;
        }});return total[0];
    }
    boolean request(String player,String playerName)throws IOException{
        if(blocked()||!ready())return false;var ranks=rankings(era());var chosen=ranks.stream().filter(r->r.id().equals(uuid(player))).findFirst();
        if(chosen.isEmpty())return false;
        boolean normal=ranks.stream().anyMatch(r->r.chapters()>=2&&eligible(state,era(),r));
        if(normal&&chosen.get().chapters()<2)return false;
        if(!normal&&!eligible(state,era(),chosen.get())&&!ranks.getFirst().id().equals(player))return false;
        commit(p->{p.setProperty("applicant",uuid(player));p.setProperty("name."+player,name(playerName));p.setProperty("transition","REQUESTED");});return true;
    }
    boolean beginApply()throws IOException{if(paused()||pending().isPresent()||!transition().equals("REQUESTED"))return false;commit(p->p.setProperty("transition","APPLYING"));return true;}
    boolean confirm(int expected,boolean verified)throws IOException{
        if(!verified||era()!=expected||!transition().equals("APPLYING"))return false;
        int e=era();var ranks=rankings(e);String applicant=state.getProperty("applicant");
        commit(p->{p.setProperty("history."+e+".pioneer",uuid(applicant));p.setProperty("history."+e+".name",p.getProperty("name."+applicant));p.setProperty("history."+e+".at",Instant.now().toString());
            for(var r:ranks)if(eligible(p,e,r))p.setProperty(receiptKey("e"+(e+1),r.id()),"AVAILABLE");
            p.setProperty(receiptKey("p"+(e+1),applicant),"AVAILABLE");
            var winners=ranks.stream().filter(r->r.score()>=60-1e-8&&r.chapters()>=2).toList();
            double cutoff=winners.size()>3?winners.get(2).score():-1;
            for(var r:winners)if(r.score()>=cutoff-1e-8){p.setProperty(receiptKey("d"+(e+1),r.id()),"AVAILABLE");p.setProperty("history."+e+".dist."+r.id(),"1");}
            p.remove("applicant");p.setProperty("era",Integer.toString(e+1));p.setProperty("transition","NONE");});return true;
    }
    boolean abort(boolean verified)throws IOException{if(!verified||!transition().equals("APPLYING"))return false;commit(p->p.setProperty("transition","REQUESTED"));return true;}
    void pause(boolean b)throws IOException{commit(p->p.setProperty("paused",Boolean.toString(b)));}
    String receipt(String id,String u){return state.getProperty(receiptKey(id,u),"NONE");}
    boolean beginClaim(String id,String u)throws IOException{if(!"AVAILABLE".equals(receipt(id,u)))return false;commit(p->p.setProperty(receiptKey(id,u),"IN_FLIGHT"));return true;}
    boolean resolveClaim(String id,String u,boolean delivered)throws IOException{if(!"IN_FLIGHT".equals(receipt(id,u)))return false;commit(p->p.setProperty(receiptKey(id,u),delivered?"DONE":"AVAILABLE"));return true;}
    List<String> available(String u){return state.stringPropertyNames().stream().filter(k->k.startsWith("receipt.")&&k.endsWith("."+uuid(u))&&state.getProperty(k).equals("AVAILABLE")).map(k->k.split("\\.")[1]).sorted().toList();}
    boolean hasContribution(String u){String suffix="."+uuid(u);return state.stringPropertyNames().stream().anyMatch(k->k.startsWith("contrib.")&&k.endsWith(suffix)&&n(state,k)>0);}
    boolean hasAnyHonor(){for(int i=0;i<4;i++)if(!pioneer(i).isBlank())return true;return false;}
    String pioneer(int e){return state.getProperty("history."+e+".pioneer","");}
    String pioneerName(int e){return state.getProperty("history."+e+".name","");}
    String completedAt(int e){return state.getProperty("history."+e+".at","");}
    boolean distinguished(int e,String id){return state.containsKey("history."+e+".dist."+uuid(id));}
    String title(String u){return state.getProperty("title."+uuid(u),"");}
    boolean selectTitle(String u,int e)throws IOException{if(e==-1){if(!title(u).isBlank())commit(p->p.remove("title."+uuid(u)));return true;}if(e<0||e>3||!pioneer(e).equals(u))return false;if(!title(u).equals(Integer.toString(e)))commit(p->p.setProperty("title."+uuid(u),Integer.toString(e)));return true;}
    public void close()throws IOException{if(!closed){closed=true;try{lock.release();}finally{channel.close();}}}
}

