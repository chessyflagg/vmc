package io.wasteland.progression;

import io.wasteland.progression.api.*;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.*;

/** Only gates creation of future regional weeklies. Existing cycles remain immutable. */
final class RegionalWeeklyPolicy {
    static final String SURVEY="regional_survey";
    static Map<String,String> gates(YamlConfiguration rotation,List<Expansion.Template> templates){
        Map<String,String> out=new LinkedHashMap<>();
        for(var t:templates){
            String path="weekly."+t.id()+".requires-region";
            boolean hasSurvey=t.goals().stream().anyMatch(g->g.id().equals(SURVEY));
            if(!rotation.contains(path)){
                if(hasSurvey)throw new IllegalArgumentException("regional survey without region "+t.id());
                continue;
            }
            String id=rotation.getString(path);
            if(id==null||!id.matches("[a-z0-9_]{1,48}")||!hasSurvey||
                t.goals().stream().filter(g->g.type().equals("visit")).count()!=1||
                t.goals().stream().noneMatch(g->g.id().equals(SURVEY)&&g.type().equals("visit"))||
                t.goals().stream().noneMatch(g->g.type().equals("kill")&&g.arg().equals("managed_local")))
                throw new IllegalArgumentException("invalid regional weekly "+t.id());
            out.put(t.id(),id);
        }
        return Map.copyOf(out);
    }
    static boolean ready(RegionSnapshot r,String id,String world,Expansion.Template t){
        if(r==null||!r.id().equals(id)||!r.publicVisible()||!r.world().equals(world)||
            r.state()!=RegionState.RESTORED||r.operationalState()!=RegionOperationalState.ACTIVE||
            !"NONE".equals(r.transitionState()))return false;
        // Unloaded chunks are routine; don't require a player at the station when the weekly rotates.
        if(!(r.verifiedReady()&&RegionVerificationState.VERIFIED.name().equals(r.verificationState()))&&
            !RegionVerificationState.WAITING_UNLOADED.name().equals(r.verificationState()))return false;
        var g=t.goals().stream().filter(x->x.type().equals("visit")&&x.id().equals(SURVEY)).findFirst().orElse(null);
        if(g==null)return false;
        int[] p=Expansion.position(g.arg());
        return p[0]==r.centerX()&&p[1]==r.centerY()&&p[2]==r.centerZ()&&
            p[3]<=r.activeRadius();
    }
    static boolean isRegional(ExpansionLedger.Cycle c){
        return "weekly".equals(c.category())&&c.goals().stream().anyMatch(g->g.id().equals(SURVEY)&&g.type().equals("visit"));
    }
}
