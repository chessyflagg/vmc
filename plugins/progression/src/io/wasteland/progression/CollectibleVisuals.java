package io.wasteland.progression;
import java.util.Map;
import java.util.List;
import org.bukkit.Material;
import org.bukkit.inventory.meta.ItemMeta;
/** Original cosmetic model selectors; never a reward identity or entitlement. */
final class CollectibleVisuals {
    private CollectibleVisuals(){}
    static final String DAWN="volcano:dawn_clock_v1", FOUNDRY="volcano:foundry_badge_v1";
    private record Visual(Material material,String model){}
    private static final Map<String,Visual> MEMENTOS=Map.of(
        "MEMENTO_WORKSHOP_BADGE",new Visual(Material.IRON_NUGGET,FOUNDRY),
        "MEMENTO_FIRST_SIGNAL_RADIO",new Visual(Material.CLOCK,"volcano:signal_radio_v1"),
        "MEMENTO_ERA2_SUPPLY_MONUMENT",new Visual(Material.COMPASS,"volcano:route_compass_v1"),
        "MEMENTO_FROST_CORE_TROPHY",new Visual(Material.AMETHYST_SHARD,"volcano:frost_core_v1"),
        "MEMENTO_GRID_EMBLEM",new Visual(Material.CLOCK,"volcano:grid_meter_v1"));
    static boolean foremanBadge(Material material,ItemMeta meta){return material==Material.IRON_NUGGET&&set(meta,"volcano:foreman_badge_v1");}
    static boolean relayCompass(Material material,ItemMeta meta){return material==Material.COMPASS&&set(meta,"volcano:relay_survey_compass_v1");}
    static boolean dawnClock(Material material,ItemMeta meta){return material==Material.CLOCK && set(meta,DAWN);}
    static boolean springLantern(Material material,ItemMeta meta){return material==Material.LANTERN && set(meta,"volcano:spring_lantern_v1");}
    static boolean memento(Material material,ItemMeta meta,String id){
        Visual visual=id==null?null:MEMENTOS.get(id);return visual!=null&&material==visual.material()&&set(meta,visual.model());
    }
    private static boolean set(ItemMeta meta,String id){
        if(meta==null)return false;
        var data=meta.getCustomModelDataComponent();
        if(!data.getStrings().isEmpty())return data.getStrings().equals(List.of(id));
        data.setStrings(List.of(id));meta.setCustomModelDataComponent(data);return true;
    }
}
