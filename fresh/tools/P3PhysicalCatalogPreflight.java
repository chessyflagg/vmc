package io.wasteland.progression;
import io.wasteland.progression.era1.*;
import io.wasteland.progression.era2.*;
import io.wasteland.progression.fullseason.*;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.later.*;
import io.wasteland.progression.later.LaterChapterModels.*;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Offline planned gameplay compilation. Site files are candidates, not proof of actual deployment or authorization. */
public final class P3PhysicalCatalogPreflight {
    private static final String WORLD="wasteland";
    public static Map<Integer,FrozenChapterRules> compile(Path folder) throws Exception {
        var era1=Era1Compiler.compile(Era1JsonLoader.loadProductionCandidate(folder.resolve("era1-production-candidate.json")));
        if(!era1.report().activationAllowed())throw new IllegalStateException("Era1 compiler blockers: "+era1.report().blockers());
        String sid=era1.seasonId();
        var rules=new TreeMap<Integer,FrozenChapterRules>();
        era1.chapters().forEach((id,c)->rules.put(id,c.frozenRules()));
        var sites=new TreeMap<String,LaterSeasonPolicy.SiteSpec>();
        for(String line:Files.readAllLines(folder.resolve("site-bindings.lines"),StandardCharsets.UTF_8)){
            var spec=LaterSeasonPolicy.parseSiteSpec(line);
            if(spec==null||sites.put(spec.refId(),spec)!=null)throw new IllegalArgumentException("invalid site spec "+line);
        }
        var routes=new TreeMap<String,LaterRouteGeometry>();
        for(String line:Files.readAllLines(folder.resolve("routes.lines"),StandardCharsets.UTF_8)){
            var geo=LaterSeasonPolicy.parseRouteSpec(line);
            if(geo==null||routes.put(line.split("\\|",-1)[0],geo)!=null)throw new IllegalArgumentException("invalid route spec");
        }
        var e=sites.get("TBD_FIELD_SURVEY_ENGINEER_NPC");var h=sites.get("candidate_w1_west_hub");
        var m=sites.get("TBD_FIELD_SURVEY_MEDIC_NPC");var t=sites.get("npc_signal_terminal");
        Path full=folder.resolve("full-season-candidate.json");
        Path source=folder.resolve("packets");
        rules.put(5,Era2C5Catalog.compileProductionFromFullSeason(full,sid,
                Era2C5SiteFixture.of(WORLD,e.npcId(),e.x(),e.y(),e.z(),h.x(),h.y(),h.z())).frozenRules());
        rules.put(6,Era2C6Catalog.compileProductionFromFullSeason(full,sid,
                Era2C6SiteFixture.of(WORLD,e.npcId(),e.x(),e.y(),e.z(),h.x(),h.y(),h.z(),t.x(),t.y(),t.z())).frozenRules());
        rules.put(7,Era2C7Catalog.compileProduction(source.resolve("C7-CANONICAL-SOURCE.json"),full,sid,
                Era2C7SiteFixture.of(WORLD,m.npcId(),UUID.fromString(m.npcUuid()),m.x(),m.y(),m.z(),h.x(),h.y(),h.z(),59,62,43)).frozenRules());
        rules.put(8,Era2C8Catalog.compileProduction(source.resolve("C8-CANONICAL-SOURCE.json"),full,sid,
                new Era2C8SiteFixture(WORLD,true,t.npcId(),UUID.fromString(t.npcUuid()),Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                        Era2C8Models.TERMINAL_X,Era2C8Models.TERMINAL_Y,Era2C8Models.TERMINAL_Z,
                        Era2C8Models.ROUTE_CHECKPOINTS,Era2C8Models.ROUTE_VOYAGE_BOUNDS,
                        Era2C8Models.GENERATOR_X,Era2C8Models.GENERATOR_Y,Era2C8Models.GENERATOR_Z)).frozenRules());
        for(int ch=9;ch<=16;ch++){
            Path p=source.resolve("C"+ch+"-CANONICAL-SOURCE.json");
            var raw=FullSeasonJson.readObjectFile(p);
            var chapterRaw=FullSeasonJson.reqObject(raw,"chapter","$.chapter");
            var goals=LaterChapterModels.parseGoals(FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw)),ch);
            var refs=new TreeSet<String>();var npcRefs=new TreeSet<String>();
            var geos=new TreeMap<String,LaterRouteGeometry>();
            for(var g:goals){
                refs.addAll(g.siteRefs());
                if(g.operationKind()==OperationKind.NPC_INTERACT)npcRefs.addAll(g.siteRefs());
                if(g.operationKind()==OperationKind.BOAT_ROUTE_RUN||g.operationKind()==OperationKind.VOYAGE_WATER_CHUNKS)
                    geos.put(g.goalId(),Objects.requireNonNull(routes.get(g.goalId()),"missing geometry"));
            }
            var binds=new TreeMap<String,LaterSiteFixture.Binding>();
            for(String ref:refs){
                var s=Objects.requireNonNull(sites.get(ref),"missing "+ref);
                boolean npc=npcRefs.contains(ref);
                if(npc!=s.hasNpc())throw new IllegalArgumentException("NPC shape mismatch "+ref+" ch"+ch);
                binds.put(ref,new LaterSiteFixture.Binding(ref,s.x(),s.y(),s.z(),npc?s.npcId():null,
                        npc?UUID.fromString(s.npcUuid()):null));
            }
            rules.put(ch,LaterCatalog.compileProduction(ch,p,full,sid,LaterSiteFixture.of(WORLD,binds,geos)).frozenRules());
        }
        if(rules.size()!=16)throw new IllegalStateException("incomplete chapter catalog");
        return Map.copyOf(rules);
    }
    public static void main(String[] args)throws Exception{
        Path dir=Path.of(args[0]);Map<Integer,FrozenChapterRules> rules=compile(dir);
        for(var r:new TreeMap<>(rules).values()) System.out.println(r.chapterId()+"|"+r.seasonId()+"|"+r.contentBinding().combinedBindingHash()+"|"+r.rulesHash()+"|"+r.goals().size());
        System.out.println("P3 16 CHAPTER PLANNED GAMEPLAY COMPILATION PASS (not live proof)");
    }
}
