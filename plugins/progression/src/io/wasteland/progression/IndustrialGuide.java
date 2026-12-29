package io.wasteland.progression;
import com.google.gson.Gson;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.bukkit.Material;

/** Player-facing startup guide; website copy is generated from this same resource. */
final class IndustrialGuide {
    record Card(int slot,String material,String title,List<String> lines,boolean requiresFastMachines) {}
    record Spec(int schema,String questId,String title,String intro,List<Card> cards,List<Card> routes) {}
    private static final Spec DATA=load();
    static Spec data(){return DATA;}
    private static Spec load(){
        try(var in=IndustrialGuide.class.getResourceAsStream("/industrial-start.json")){
            if(in==null)return null;
            Spec s=new Gson().fromJson(new InputStreamReader(in,StandardCharsets.UTF_8),Spec.class);
            if(s==null||s.schema()!=1||!s.questId().matches("vol[0-9]{2}")||s.cards()==null||s.cards().size()!=3)return null;
            Set<Integer> slots=new HashSet<>();
            for(Card c:s.cards())if(!Set.of(19,23,25).contains(c.slot())||!slots.add(c.slot())||Material.matchMaterial(c.material())==null||c.title()==null||c.lines()==null||(c.lines().size()<3||c.lines().size()>4)||c.lines().stream().anyMatch(x->x==null||x.isBlank()))return null;
            if(s.routes()!=null){ Set<Integer> r=new HashSet<>(); if(s.routes().size()!=3)return null; for(Card c:s.routes())if(!Set.of(11,13,15).contains(c.slot())||!r.add(c.slot())||Material.matchMaterial(c.material())==null||c.title()==null||c.title().isBlank()||c.lines()==null||c.lines().size()<3||c.lines().size()>4||c.lines().stream().anyMatch(x->x==null||x.isBlank()))return null; }
            return s;
        }catch(Exception ex){return null;}
    }
}
