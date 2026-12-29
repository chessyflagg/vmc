package io.wasteland.progression.season;

import io.wasteland.progression.season.NativeLandEntitlementPort.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.file.*;
import java.util.*;

/** Pure external lifecycle + REAL durable settlement notifications. No Bukkit or native DB. */
public final class LandRewardRuntimeTest {
    private static final UUID A = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID B = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static int checks;
    private static void check(boolean value, String why) { checks++; if (!value) throw new AssertionError(why); }
    private static FrozenChapterRules rules(String sid, int ch, boolean policy) {
        var r = FrozenChapterRules.freeze(sid, 1, ch, (ch - 1) / 4,
                ch == 1 ? List.of() : List.of(ch - 1),
                List.of(new GoalSpec("work", 1, true, "visit", 100, 100)), Map.of("COAL", 1));
        return policy ? r.withContentBindingUtf8("qa-land-runtime", "land-test/v1",
                "{\"rewardDefinition\":{\"landSharedPolicy\":\"p3-land-shared-v1\"}}") : r;
    }
    private static void finish(SeasonLedger s, int ch) {
        s.creditBatch(List.of(new EventCredit(ch,"work",A,"a"+ch,60),
                new EventCredit(ch,"work",B,"b"+ch,40)));
        check(s.isChapterCompleted(ch), "real durable chapter completion " + ch);
    }
    private static void next(SeasonLedger s, int ch, boolean policy) {
        if ((ch - 1) / 4 > s.currentEra()) {
            int era = s.currentEra();
            check(s.requestEraAdvance(A) && s.beginApplyEraAdvance() && s.confirmEraAdvance(era,true), "real era transition");
        }
        s.openChapter(rules(s.activeSeasonId(), ch, policy));
    }
    private static final class Clock implements LandRewardRuntime.Scheduler {
        final List<Job> jobs = new ArrayList<>();
        final class Job implements LandRewardRuntime.Task {
            final Runnable run; final boolean repeat; boolean cancelled;
            Job(Runnable run, boolean repeat) { this.run=run; this.repeat=repeat; }
            public void cancel() { cancelled=true; }
            void fire() { if (!cancelled) { if (!repeat) cancelled=true; run.run(); } }
        }
        public LandRewardRuntime.Task later(long delay, Runnable run) {
            check(LandRewardRuntime.JOIN_DELAYS.contains(delay), "bounded login delays");
            Job j=new Job(run,false); jobs.add(j); return j;
        }
        public LandRewardRuntime.Task repeat(long delay, Runnable run) {
            check(delay >= 1200, "no tick polling"); Job j=new Job(run,true); jobs.add(j); return j;
        }
        void step() { for (Job j : List.copyOf(jobs)) if (!j.repeat) j.fire(); }
        int pending() { return (int) jobs.stream().filter(j -> !j.cancelled).count(); }
    }
    private static final class Port implements NativeLandEntitlementPort {
        final Set<UUID> loaded = new HashSet<>();
        final Map<UUID,Integer> nodes = new HashMap<>();
        final Map<UUID,Integer> bases = new HashMap<>();
        boolean available=true, failApply;
        int reads, applies;
        public boolean planningAvailable() { return available; }
        public Observe observe(UUID id) {
            reads++;
            int old=nodes.getOrDefault(id,0); nodes.remove(id);
            if (!loaded.contains(id)) return new Observe(Status.UNTRUSTED,old,null);
            int base=bases.getOrDefault(id,9);
            return new Observe(Status.OK,old,new Snapshot(id,9,base,0,base));
        }
        public int unchangedEffective(UUID id, Snapshot b, long earned) {
            if (!loaded.contains(id) || bases.getOrDefault(id,9)!=b.total()) return -1;
            int target=(int)Math.min(25,b.total()+earned);
            return Math.max(b.total(),nodes.getOrDefault(id,0))==target ? target : -1;
        }
        public int apply(UUID id, int node, Snapshot b) {
            applies++; if(failApply)return -1; nodes.put(id,node); return node;
        }
        public void restore(UUID id,int node) { if(node>0)nodes.put(id,node);else nodes.remove(id); }
        public void clear(UUID id) { nodes.remove(id); }
        public void clearAll() { nodes.clear(); }
    }
    private static LandRewardRuntime runtime(SeasonLedger s, AccountEntitlementLedger a, Port p, Clock c,
                                             boolean[] gate, List<String> log) {
        return new LandRewardRuntime(s,a,p,c,()->gate[0],SeasonPluginGate::isQaMutationWhitelistedPlayer,log::add);
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=1)throw new IllegalArgumentException("explicit workspace fixture directory required");
        Path dir=Path.of(args[0]); Files.createDirectories(dir);
        lifecycle(dir); closedGate(dir); missingPolicy(dir); gateMatrix(dir); committedNotifications(dir); outsiderAndFault(dir);
        System.out.println("LAND_REWARD_RUNTIME_OK checks="+checks);
    }
    private static void lifecycle(Path dir) throws Exception {
        Path sf=dir.resolve("runtime-season"), af=dir.resolve("runtime-accounts");
        try(var s=SeasonLedger.createNew(sf,"qa_runtime",rules("qa_runtime",1,true));
            var a=AccountEntitlementLedger.createNew(af)) {
            Port p=new Port(); Clock c=new Clock(); boolean[] gate={true}; List<String> log=new ArrayList<>();
            var r=runtime(s,a,p,c,gate,log);
            r.start(List.of());
            r.joined(A); r.joined(A); // duplicate join cancels its own previous retry
            for(int i=0;i<8;i++)c.step();
            check(c.pending()==1,"only low-frequency fallback remains after finite login retries");
            check(a.landBaseline(A).isEmpty(),"missing native cache never becomes a zero baseline");
            p.loaded.add(A); r.safeEntry(A);
            check(a.landBaseline(A).orElseThrow().total()==9,"actual safe entry captures baseline");
            for(int ch=1;ch<=4;ch++){if(ch>1)next(s,ch,true);finish(s,ch);}
            check(a.landPlan("qa_runtime",4).isPresent(),"real ledger commit callback planned all predecessor policies");
            next(s,5,true); finish(s,5);
            check(a.landPlan("qa_runtime",5).isEmpty(),"offline unknown member holds whole plan");
            check(a.landMissingBaselines("qa_runtime",5).orElseThrow().contains(B),"pending request persists missing member");
            check(a.landEarnedUnits(A)==0,"online member cannot steal missing member share");
            next(s,6,true); finish(s,6);
            check(s.receiptStatus(6,A)==ReceiptStatus.AVAILABLE,"other rewards and mainline do not await land");
            check(a.landPlan("qa_runtime",6).isEmpty(),"later land plan cannot jump pending predecessor");
            byte[] pending=Files.readAllBytes(af); r.pulse(); r.pulse();
            check(Arrays.equals(pending,Files.readAllBytes(af)),"repeated pending checks do not rewrite ledger");
            r.joined(B); p.loaded.add(B); c.step();
            check(a.landEarnedUnits(A)==4 && a.landEarnedUnits(B)==2,"C5 then C6 book once with 2/1 and no invented third bucket");
            check(p.nodes.get(A)==13 && p.nodes.get(B)==11,"actual runtime projects after booking");
            check(log.stream().filter(x->x.startsWith("PLANNED c=5 ")).count()==1,"exactly one plan audit");
            int applies=p.applies; byte[] bytes=Files.readAllBytes(af);
            r.settlementChanged(); r.safeEntry(A); r.pulse();
            check(p.applies==applies && Arrays.equals(bytes,Files.readAllBytes(af)),"unchanged runtime avoids attachment and disk writes");
            p.loaded.remove(A); r.safeEntry(A);
            check(r.ownStatus(A).contains("native effective=待核对"),"cache loss never displays stale success");
            p.loaded.add(A); p.bases.put(A,14); r.safeEntry(A);
            check(p.nodes.get(A)==18,"external rights change recomputes without losing earned");
            p.failApply=true; p.bases.put(A,15); r.safeEntry(A);
            check(r.ownStatus(A).contains("待核对") && a.landEarnedUnits(A)==4,"failed projection keeps durable rights and honest status");
            p.failApply=false; r.safeEntry(A);
            r.nativeUnavailable(); p.available=false;
            check(p.nodes.isEmpty(),"native disable removes only own projection");
            r.pulse(); check(r.ownStatus(A).contains("待核对"),"native disable clears displayed effective");
            p.available=true; r.nativeAvailable(); c.step();
            check(p.nodes.get(A)==19,"native enable retries same cache-only path");
            r.quit(A); check(!p.nodes.containsKey(A),"quit clears own node");
            r.joined(A); r.close();
            check(c.pending()==0 && p.nodes.isEmpty(),"close cancels own fallback and all delayed retries");
            int reads=p.reads; for(Clock.Job j:c.jobs)j.fire(); r.settlementChanged();
            check(reads==p.reads,"late callbacks after close inert");
            next(s,7,true);finish(s,7);
            check(a.landPlan("qa_runtime",7).isEmpty(),"close unsubscribes actual ledger completion listener");
        }
        try(var s=SeasonLedger.openExisting(sf,"qa_runtime");var a=AccountEntitlementLedger.openExisting(af)) {
            Port p=new Port();p.loaded.addAll(List.of(A,B));Clock c=new Clock();
            var r=runtime(s,a,p,c,new boolean[]{true},new ArrayList<>());
            r.start(List.of(A,B));c.step();
            check(a.landEarnedUnits(A)==6 && a.landEarnedUnits(B)==3,"cold boot plans ONLY newly completed C7");
            check(p.nodes.get(A)==15,"cold boot projects from live base + durable earned, not old node");
            check(!r.ownStatus(A).contains(B.toString()),"owner status no external UUID");
            check(r.ownStatus(new UUID(0,99)).contains("未授权"),"outsider status refused");
            r.close();
        }
    }
    private static void closedGate(Path dir) throws Exception {
        try(var s=SeasonLedger.createNew(dir.resolve("off-s"),"off",rules("off",1,true));
            var a=AccountEntitlementLedger.createNew(dir.resolve("off-a"))) {
            Port p=new Port();Clock c=new Clock();boolean[] gate={false};
            var r=runtime(s,a,p,c,gate,new ArrayList<>());r.start(List.of(A));finish(s,1);
            check(c.pending()==0&&p.reads==0&&a.landPlan("off",1).isEmpty(),"gate off no tasks reads or plans");
            gate[0]=true;r.start(List.of(A));p.loaded.add(A);c.step();
            gate[0]=false;r.pulse();check(c.pending()==0&&p.nodes.isEmpty(),"revoked gate closes only land runtime");
        }
    }
    private static void missingPolicy(Path dir) throws Exception {
        try(var s=SeasonLedger.createNew(dir.resolve("old-s"),"old",rules("old",1,false));
            var a=AccountEntitlementLedger.createNew(dir.resolve("old-a"))) {
            Port p=new Port();Clock c=new Clock();var r=runtime(s,a,p,c,new boolean[]{true},new ArrayList<>());
            r.start(List.of());finish(s,1);next(s,2,true);finish(s,2);
            check(a.landPlan("old",1).isEmpty()&&a.landPlan("old",2).isEmpty(),"no invented zero policy plan and no predecessor bypass");
            r.close();
        }
    }
    private static void outsiderAndFault(Path dir) throws Exception {
        try(var s=SeasonLedger.createNew(dir.resolve("outsider-s"),"outsider",rules("outsider",1,true));
            var a=AccountEntitlementLedger.createNew(dir.resolve("outsider-a"))) {
            Port p=new Port();Clock c=new Clock();var r=runtime(s,a,p,c,new boolean[]{true},new ArrayList<>());
            r.start(List.of(new UUID(0,999)));
            s.creditObservation(1,"work",new UUID(0,999),"outsider-event",100);
            check(p.reads==0&&a.landPlan("outsider",1).isEmpty(),"non-whitelisted settlement never plans, outsider join never reads");
            r.close();
        }
        try(var s=SeasonLedger.createNew(dir.resolve("account-fault-s"),"account_fault",rules("account_fault",1,true));
            var a=AccountEntitlementLedger.createNew(dir.resolve("account-fault-a"))) {
            Port p=new Port();Clock c=new Clock();var r=runtime(s,a,p,c,new boolean[]{true},new ArrayList<>());
            r.start(List.of());
            a.setFaultHook((point,path)->{if(point==DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE)
                throw new java.io.IOException("account failure");});
            finish(s,1);
            check(a.fault().isPresent()&&a.landPlan("account_fault",1).isEmpty(),"land durable failure no partial plan");
            check(s.fault().isEmpty()&&s.receiptStatus(1,A)==ReceiptStatus.AVAILABLE,"account failure cannot pause mainline/shared rewards");
            r.close();
        }
    }
    private static void committedNotifications(Path dir) throws Exception {
        try(var s=SeasonLedger.createNew(dir.resolve("notify-s"),"notify",rules("notify",1,true))) {
            int[] calls={0}; Runnable listener=()->{calls[0]++;throw new IllegalStateException("isolated observer failure");};
            s.addCompletionListener(listener);finish(s,1);
            check(calls[0]==1&&s.receiptStatus(1,A)==ReceiptStatus.AVAILABLE,"observer failure cannot undo mainline or other rewards");
            s.beginClaim(1,A);check(calls[0]==1,"claim commits are not completion notifications");
            next(s,2,true);s.removeCompletionListener(listener);finish(s,2);
            check(calls[0]==1,"exact observer unsubscription");
        }
        try(var s=SeasonLedger.createNew(dir.resolve("notify-fault"),"notify_fault",rules("notify_fault",1,true))) {
            int[] calls={0};s.addCompletionListener(()->calls[0]++);
            s.setFaultHook((point,path)->{if(point==DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE)
                throw new java.io.IOException("synthetic disk fault");});
            try { finish(s,1);throw new AssertionError("expected durable failure"); }
            catch(RuntimeException expected) { check(calls[0]==0&&!s.isChapterCompleted(1),"failed durable commit never notifies land"); }
        }
    }
    private static void gateMatrix(Path dir) throws Exception {
        Path root=dir.resolve("gate");Files.createDirectories(root);
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(root,25579,"127.0.0.1",true,true,true),"missing marker blocked");
        Files.writeString(root.resolve(SeasonPluginGate.QA_MARKER_FILE),SeasonPluginGate.QA_MARKER_CONTENT);
        check(SeasonPluginGate.isQaTypedRewardsAuthorized(root,25579,"127.0.0.1",true,true,true),"full existing typed gate");
        check(!SeasonPluginGate.isQaLandNativeAuthorized(root,25579,"127.0.0.1",true,true,true,false),"new land opt-in defaults closed");
        check(SeasonPluginGate.isQaLandNativeAuthorized(root,25579,"127.0.0.1",true,true,true,true),"all land gates open");
        check(!SeasonPluginGate.isQaLandNativeAuthorized(root,25579,"127.0.0.1",true,true,false,true),"land flag cannot bypass typed gate");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(root,25565,"127.0.0.1",true,true,true),"wrong port");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(root,25579,"0.0.0.0",true,true,true),"wildcard bind");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(root,25579,"127.0.0.1",true,true,false),"typed opt-in required");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(root,25579,"127.0.0.1",false,true,true),"season flag required");
        check(!SeasonPluginGate.isQaTypedRewardsAuthorized(root,25579,"127.0.0.1",true,false,true),"mutations required");
    }
}
