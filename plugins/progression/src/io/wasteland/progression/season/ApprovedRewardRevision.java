package io.wasteland.progression.season;

import io.wasteland.progression.fullseason.FullSeasonJson;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * Cold-start, explicitly approved future-reward amendment chain.
 * Base release/migration/pointer pins are NEVER replaced by this optional chain.
 * Version 1 permits REWARD_ONLY amendments: gameplay binding hashes must remain identical.
 */
public final class ApprovedRewardRevision {
    private ApprovedRewardRevision() {}
    public static final String SCHEMA="p3-reward-revision-v1";
    public static final String RESEARCH_BOTTLE="RESEARCH_XP_BOTTLE";
    public static final String RELEASE_ID="reward.revision.id", RELEASE_SHA="reward.revision.sha256";
    private static final Set<String> FIELDS=Set.of("schema","status","mode","seasonId","revisionId",
            "parentRevisionId","parentRevisionSha256","parentCatalogSha256","catalogSha256",
            "firstChangedChapter","publicPlanSha256","compensationEntriesSha256","compensationSourceSha256",
            "approvalRef");
    private static final String BASE="-";
    private static final int MAX_REVISIONS=16;
    public record Revision(String id,String descriptorSha,String parentId,String parentDescriptorSha,
                           int firstChangedChapter,ApprovedSeasonRewardCatalog catalog,Path publicPlan,
                           String compensationEntriesSha,String compensationSourceSha,Path compensationPath) {
        public boolean hasCompensation(){return !BASE.equals(compensationEntriesSha);}
    }
    public record Chain(ApprovedSeasonRewardCatalog catalog,List<Revision> revisions) {
        public Chain{revisions=List.copyOf(revisions);}
        public Optional<Path> publicPlan(){return revisions.isEmpty()?Optional.empty():Optional.of(revisions.getLast().publicPlan());}
    }

    public static String requireId(String id){
        if(id==null||!id.matches("[a-z0-9][a-z0-9_-]{0,31}"))throw new IllegalArgumentException("invalid reward revision ID");
        return id;
    }
    public static Chain load(Path dataDir,Map<String,String> release,ApprovedSeasonRewardCatalog base) throws IOException{
        String id=release.get(RELEASE_ID), sha=release.get(RELEASE_SHA);
        if(id==null&&sha==null){verifyNoDetached(dataDir.resolve("p3-season/revisions"),Set.of());return new Chain(base,List.of());}
        if(id==null||sha==null)throw new IllegalArgumentException("partial reward revision pin");
        requireId(id);ApprovedSeasonRewardCatalog.requireHash(sha,RELEASE_SHA);
        Path revisions=dataDir.resolve("p3-season").resolve("revisions");
        if(!Files.isDirectory(revisions,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("revision folder missing");
        var reverse=new ArrayList<Revision>();var seen=new HashSet<String>();
        String current=id,expected=sha;
        while(!BASE.equals(current)){
            if(reverse.size()>=MAX_REVISIONS||!seen.add(current))throw new IllegalArgumentException("reward revision chain cycle/limit");
            requireId(current);ApprovedSeasonRewardCatalog.requireHash(expected,"revision descriptor pin");
            Path dir=revisions.resolve(current);
            if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("revision directory missing");
            Path desc=dir.resolve("revision.json");
            checkRegular(desc,expected,128_000);
            var m=FullSeasonJson.readObjectFile(desc);
            if(!m.keySet().equals(FIELDS)||!SCHEMA.equals(str(m,"schema"))||
                !"APPROVED".equals(str(m,"status"))||!"REWARD_ONLY".equals(str(m,"mode"))||
                !current.equals(str(m,"revisionId"))||!base.seasonId().equals(str(m,"seasonId"))||
                str(m,"approvalRef").isBlank()||str(m,"approvalRef").length()>160)
                throw new IllegalArgumentException("invalid reward revision descriptor "+current);
            int from=FullSeasonJson.reqInt(m,"firstChangedChapter","revision");
            if(from<2||from>17)throw new IllegalArgumentException("invalid first changed chapter");
            String parent=str(m,"parentRevisionId"), parentSha=str(m,"parentRevisionSha256");
            if(BASE.equals(parent)!=BASE.equals(parentSha))throw new IllegalArgumentException("invalid revision parent");
            if(!BASE.equals(parent)) {requireId(parent);ApprovedSeasonRewardCatalog.requireHash(parentSha,"parent descriptor");}
            Path catalogFile=dir.resolve("approved-rewards.json");
            checkRegular(catalogFile,str(m,"catalogSha256"),2_000_000);
            var cat=ApprovedSeasonRewardCatalog.loadPinned(catalogFile,str(m,"catalogSha256"));
            if(!base.seasonId().equals(cat.seasonId()))throw new IllegalArgumentException("revision catalog season mismatch");
            Path plan=dir.resolve("public-plan.json");
            checkRegular(plan,str(m,"publicPlanSha256"),2_000_000);
            verifyPublicPlan(plan,cat);
            String entries=str(m,"compensationEntriesSha256"), source=str(m,"compensationSourceSha256");
            if(BASE.equals(entries)!=BASE.equals(source))throw new IllegalArgumentException("partial revision compensation");
            Path comp=dir.resolve("compensation.ledger");
            if(!BASE.equals(entries)){
                ApprovedSeasonRewardCatalog.requireHash(entries,"compensation entries");
                ApprovedSeasonRewardCatalog.requireHash(source,"compensation source");
                if(!Files.isRegularFile(comp,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("revision compensation missing");
            }else if(Files.exists(comp,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("unapproved revision compensation");
            // Preserve parent catalog hash for linkage (read back after chain traversal).
            reverse.add(new Revision(current,expected,parent,parentSha,from,cat,plan,entries,source,comp));
            current=parent;expected=parentSha;
        }
        verifyNoDetached(revisions,seen);
        Collections.reverse(reverse);
        var prev=base;
        for(var revision:reverse){
            Path desc=revisions.resolve(revision.id()).resolve("revision.json");
            checkRegular(desc,revision.descriptorSha(),128_000);
            var m=FullSeasonJson.readObjectFile(desc);
            if(!prev.catalogSha256().equals(str(m,"parentCatalogSha256")))throw new IllegalArgumentException("reward revision parent catalog mismatch");
            verifyRewardOnlyAmendment(prev,revision.catalog(),revision.firstChangedChapter());
            prev=revision.catalog();
        }
        return new Chain(prev,reverse);
    }
    private static void verifyNoDetached(Path dir,Set<String> chain)throws IOException{
        if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return;
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("invalid revision folder");
        try(var paths=Files.list(dir)){
            for(Path p:paths.toList())
                if(Files.exists(p.resolve("revision.json"),LinkOption.NOFOLLOW_LINKS)&&!chain.contains(p.getFileName().toString()))
                    throw new IllegalArgumentException("detached reward revision (rollback must preserve pin/ledger): "+p.getFileName());
        }
    }
    static String str(Map<String,Object> m,String k){return FullSeasonJson.reqString(m,k,"revision");}
    static void checkRegular(Path file,String expected,long max)throws IOException{
        ApprovedSeasonRewardCatalog.requireHash(expected,"revision artifact hash");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>max||!DurableCanonicalStore.sha256File(file).equals(expected))
            throw new IllegalArgumentException("reward revision file pin mismatch: "+file.getFileName());
    }
    public static void verifyRewardOnlyAmendment(ApprovedSeasonRewardCatalog before,ApprovedSeasonRewardCatalog after,int from){
        if(from<2||from>17||!before.seasonId().equals(after.seasonId()))throw new IllegalArgumentException("revision season/boundary mismatch");
        for(int ch=1;ch<=16;ch++){
            var a=before.chapter(ch);var b=after.chapter(ch);
            if(!a.gameplayBindingHash().equals(b.gameplayBindingHash()))throw new IllegalArgumentException("REWARD_ONLY gameplay binding changed C"+ch);
            if(ch<from&&!a.overlaySha256().equals(b.overlaySha256()))throw new IllegalArgumentException("early frozen reward changed C"+ch);
        }
    }
    private static boolean same(Object a,Object b){
        return a!=null&&b!=null&&FullSeasonJson.canonicalize(a).equals(FullSeasonJson.canonicalize(b));
    }
    /** Verify public amounts/choice IDs from the effective catalog; no duplicate independently edited numbers. */
    public static void verifyPublicPlan(Path p,ApprovedSeasonRewardCatalog catalog){
        var root=FullSeasonJson.readObjectFile(p);
        if(!"p3-public-plan-v1".equals(str(root,"schema"))||!catalog.seasonId().equals(str(root,"seasonId"))||
                !catalog.catalogSha256().equals(str(root,"catalogSha256")))throw new IllegalArgumentException("revision public identity mismatch");
        Set<Integer> seen=new HashSet<>();
        for(var raw:FullSeasonJson.reqArray(root,"chapters","public plan")){
            var c=FullSeasonJson.asObject(raw,"public chapter");int id=FullSeasonJson.reqInt(c,"id","public chapter");
            if(id<1||id>16||!seen.add(id))throw new IllegalArgumentException("revision public chapter mismatch");
            var over=FullSeasonJson.parseObject(catalog.overlayJson(id),"approved reward");
            if(!same(c.get("shared"),over.get("sharedVanilla"))||!same(c.get("floor"),over.get("personalFloor")))
                throw new IllegalArgumentException("revision public pool mismatch C"+id);
            var def=FullSeasonJson.reqObject(over,"rewardDefinition","overlay");
            for(String tier:List.of("tier10","tier35")){
                if(!same(c.get(tier+"Attached"),def.get(tier+"AttachedEntitlements")))
                    throw new IllegalArgumentException("revision public entitlement mismatch C"+id);
                Map<String,Map<String,Object>> canonical=new HashMap<>();
                for(var o:FullSeasonJson.reqArray(def,tier+"Choices","reward definition")){
                    var x=FullSeasonJson.asObject(o,"choice");canonical.put(str(x,"choiceId"),x);
                }
                Set<String> choices=new HashSet<>();
                for(var o:FullSeasonJson.reqArray(c,tier,"public chapter")){
                    var x=FullSeasonJson.asObject(o,"public choice");String key=str(x,"id");
                    var orig=canonical.get(key);if(orig==null||!choices.add(key))throw new IllegalArgumentException("revision choice mismatch "+key);
                    Object items=orig.get("rewards");
                    if(orig.containsKey("techBox")){
                        var box=FullSeasonJson.reqObject(orig,"techBox","choice");items=box.get("fallbackVanilla");
                        var publicBox=FullSeasonJson.reqObject(x,"box","public choice");
                        for(String k:List.of("categories","weights","pity","fallbackVanilla"))
                            if(!same(publicBox.get(k),box.get(k)))throw new IllegalArgumentException("revision public tech box mismatch "+key);
                    }
                    if(!same(items,x.get("items")))throw new IllegalArgumentException("revision public choice goods mismatch "+key);
                }
                if(!choices.equals(canonical.keySet()))throw new IllegalArgumentException("incomplete revision public choices");
            }
        }
        if(seen.size()!=16)throw new IllegalArgumentException("incomplete revised public plan");
    }
    public static String receiptId(String revision,UUID player){return "rr:"+requireId(revision)+":"+Objects.requireNonNull(player);}
    public static String revisionIdFromReceipt(String receipt,UUID player){
        String[] p=receipt.split(":",-1);
        if(p.length!=3||!"rr".equals(p[0])||!Objects.requireNonNull(player).toString().equals(p[2]))
            throw new IllegalArgumentException("revision receipt owner mismatch");
        return requireId(p[1]);
    }
    public static String shortToken(String receipt){
        String[] p=receipt.split(":",-1);
        if(p.length!=3||!"rr".equals(p[0]))throw new IllegalArgumentException("invalid revision receipt");
        UUID.fromString(p[2]);return "rr-"+requireId(p[1]);
    }
    public static CompensationLedger openCompensation(Revision rev)throws Exception{
        if(!rev.hasCompensation())throw new IllegalArgumentException("no approved compensation");
        var cl=CompensationLedger.openExisting(rev.compensationPath());boolean ok=false;
        try{
            if(!rev.id().equals(cl.migrationId())||!rev.compensationEntriesSha().equals(cl.entriesSha256())||
                    !rev.compensationSourceSha().equals(cl.sourceCampaignSha256())||cl.fault().isPresent())
                throw new IllegalArgumentException("revision compensation identity/hash mismatch");
            var entries=new ArrayList<CompensationLedger.CompensationEntry>();
            for(var e:cl.allEntries()){
                if(!receiptId(rev.id(),e.player()).equals(e.receiptId())||e.items().isEmpty()||
                        !Set.of(SeasonModels.ReceiptStatus.AVAILABLE,SeasonModels.ReceiptStatus.IN_FLIGHT,SeasonModels.ReceiptStatus.DONE).contains(e.status()))
                    throw new IllegalArgumentException("invalid revision compensation entry");
                for(var it:e.items().entrySet())if(it.getValue()<1||it.getValue()>4096||
                        !(RESEARCH_BOTTLE.equals(it.getKey())||UnifiedRewardCatalog.defaultPureItemKeyCheck(it.getKey())))
                    throw new IllegalArgumentException("invalid revision compensation material");
                entries.add(new CompensationLedger.CompensationEntry(e.receiptId(),e.player(),e.items(),e.breakdown()));
            }
            String body=CompensationLedger.buildCanonicalBody(rev.id(),SCHEMA,rev.compensationSourceSha(),entries);
            var immutable=CanonicalKV.decode(CompensationLedger.HEADER,body);
            if(!rev.compensationEntriesSha().equals(immutable.get("entries.sha256")))
                throw new IllegalArgumentException("revision compensation immutable goods mismatch");
            ok=true;return cl;
        }finally{if(!ok)cl.close();}
    }
}
