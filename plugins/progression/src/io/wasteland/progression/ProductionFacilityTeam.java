package io.wasteland.progression;

import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.era1.Era1C4WiringPolicy.TeamFacilitySpec;
import io.wasteland.progression.season.SeasonDefensePolicy;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;

/** Explicit, bounded on-site team-order representative, never guesses the owner of async output. */
final class ProductionFacilityTeam {
    record Registration(UUID representative,long registeredAt) {}
    private volatile Registration registration;
    private long handoffAfter;
    // Do not change C4's existing legacy registration path. C5/C6 call the bounded idle handoff.
    boolean registerWhenIdle(JavaPlugin plugin,Player player,List<TeamFacilitySpec> facilities,boolean queueEmpty){
        if(!Bukkit.isPrimaryThread()||player==null)return false;
        UUID id=player.getUniqueId();var current=registration;
        if(current!=null&&current.representative().equals(id))return onSite(plugin,player,facilities);
        if(!queueEmpty||!onSite(plugin,player,facilities)||!idle(plugin,facilities,id))return false;
        long now=System.currentTimeMillis();
        if(current!=null){
            var prev=Bukkit.getPlayer(current.representative());
            if(prev!=null&&prev.isOnline())return false;
            // Offline representative releases lazily. A second attempt after the drain interval is required.
            registration=null;handoffAfter=now+5000L;return false;
        }
        if(now<handoffAfter)return false;
        return register(plugin,player,facilities);
    }
    boolean releaseWhenIdle(JavaPlugin plugin,Player player,List<TeamFacilitySpec> facilities,boolean queueEmpty){
        if(!Bukkit.isPrimaryThread()||player==null||!player.getUniqueId().equals(representative())
                ||!queueEmpty||!onSite(plugin,player,facilities)||!idle(plugin,facilities,player.getUniqueId()))return false;
        registration=null;handoffAfter=System.currentTimeMillis()+5000L;return true;
    }
    private static boolean onSite(JavaPlugin plugin,Player p,List<TeamFacilitySpec> facilities){
        if(facilities.isEmpty())return false;
        boolean near=false;var l=p.getLocation();
        for(var f:facilities){
            if(!isValidFacility(plugin,f,p.getUniqueId()))return false;
            if(l.getWorld()!=null&&f.world().equals(l.getWorld().getName())&&l.distanceSquared(new Location(l.getWorld(),f.x()+.5,f.y()+.5,f.z()+.5))<=64)near=true;
        }
        return near;
    }
    private static boolean idle(JavaPlugin plugin,List<TeamFacilitySpec> facilities,UUID id){
        try{
            for(var f:facilities){
                if(!isValidFacility(plugin,f,id))return false;
                var world=Bukkit.getWorld(f.world());var loc=new Location(world,f.x(),f.y(),f.z());
                var item=io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(f.machineId());
                // The regulator is not a processing machine; only its exact registered identity is needed.
                if("ENERGY_REGULATOR".equals(f.machineId()))continue;
                int[] inputs,outputs;
                if(item instanceof me.mrCookieSlime.Slimefun.Objects.SlimefunItem.abstractItems.AContainer m){
                    if(m.getMachineProcessor().getOperation(loc)!=null)return false;
                    inputs=m.getInputSlots();outputs=m.getOutputSlots();
                }else if(item instanceof me.mrCookieSlime.Slimefun.Objects.SlimefunItem.abstractItems.AGenerator m){
                    if(m.getMachineProcessor().getOperation(loc)!=null)return false;
                    inputs=m.getInputSlots();outputs=m.getOutputSlots();
                }else return false;
                var menu=com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getMenu(loc);
                if(menu==null)return false;
                for(int[] slots:List.of(inputs,outputs))for(int i:slots){
                    var stack=menu.getItemInSlot(i);if(stack!=null&&!stack.getType().isAir()&&stack.getAmount()>0)return false;
                }
            }
            return true;
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    UUID representative(){var r=registration;return r==null?null:r.representative();}
    Set<UUID> members(){UUID u=representative();return u==null?Set.of():Set.of(u);}
    boolean accepts(long observed){var r=registration;return r!=null&&observed>r.registeredAt();}
    boolean register(JavaPlugin plugin,Player player,List<TeamFacilitySpec> facilities) {
        if(!Bukkit.isPrimaryThread()||player==null||facilities.isEmpty())return false;
        var prev=registration;
        if(prev!=null&&!prev.representative().equals(player.getUniqueId())
                &&Bukkit.getPlayer(prev.representative())!=null&&Bukkit.getPlayer(prev.representative()).isOnline())return false;
        boolean nearby=false;
        for(var spec:facilities) {
            if(!isValidFacility(plugin,spec,player.getUniqueId()))return false;
            Location l=player.getLocation();
            if(l.getWorld()!=null&&spec.world().equals(l.getWorld().getName())
                    &&l.distanceSquared(new Location(l.getWorld(),spec.x()+.5,spec.y()+.5,spec.z()+.5))<=64)nearby=true;
        }
        if(!nearby)return false;
        registration=new Registration(player.getUniqueId(),System.currentTimeMillis());return true;
    }
    static boolean isValidFacility(JavaPlugin plugin,TeamFacilitySpec spec,UUID player) {
        if(!Bukkit.isPrimaryThread()||spec==null||player==null)return false;
        try {
            var w=Bukkit.getWorld(spec.world());
            if(w==null||!w.isChunkLoaded(spec.x()>>4,spec.z()>>4)||spec.y()<w.getMinHeight()||spec.y()>=w.getMaxHeight())return false;
            if(!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun"))return false;
            var b=w.getBlockAt(spec.x(),spec.y(),spec.z());
            var data=com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getBlock(b.getLocation());
            if(data==null||!data.isDataLoaded()||data.isPendingRemove()||!spec.machineId().equals(data.getSfId()))return false;
            var sf=io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(spec.machineId());
            if(sf==null||sf.isDisabled()||sf.isDisabledIn(w))return false;
            return isAuthorizedLocation(plugin,b.getLocation(),player);
        } catch(RuntimeException|LinkageError ex) {return false;}
    }
    static boolean isAuthorizedLocation(JavaPlugin plugin,Location location,UUID player) {
        if(!Bukkit.isPrimaryThread()||location==null||location.getWorld()==null||player==null)return false;
        try {
            String world=location.getWorld().getName();int x=location.getBlockX(), z=location.getBlockZ();
            if(!location.getWorld().isChunkLoaded(x>>4,z>>4))return false;
            if(!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin"))return false;
            var api=LandClaimAPI.getInstance();if(api==null)return false;
            var claim=api.getClaimAt(world,x>>4,z>>4);
            if(claim!=null)return api.isOwner(claim,player);
            var regions=plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if(regions==null||!regions.isBusinessAvailable()||!regions.isProtectionActive())return false;
            var region=regions.getRegionAt(location).orElse(null);
            return region!=null&&region.operationalState()==RegionOperationalState.ACTIVE
                    &&SeasonDefensePolicy.isAuthorizedSite(region,region.id(),world,
                        regions.isProtectedCoreChunk(world,x>>4,z>>4));
        } catch(RuntimeException|LinkageError ex) {return false;}
    }
}
