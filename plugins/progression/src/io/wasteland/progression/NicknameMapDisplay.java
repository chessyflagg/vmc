package io.wasteland.progression;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.plugin.Plugin;
import de.bluecolored.bluemap.api.plugin.PlayerDisplayNameProvider;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.logging.Logger;

/** Official BlueMap display-only provider; never creates markers or changes visibility. */
final class NicknameMapDisplay implements AutoCloseable {
    private final BiFunction<UUID,String,String> display;
    private final Logger log;
    private final Consumer<BlueMapAPI> enabled=this::enable;
    private final Consumer<BlueMapAPI> disabled=this::disable;
    private Plugin owner;
    private PlayerDisplayNameProvider before,installed;
    private boolean closed;
    NicknameMapDisplay(BiFunction<UUID,String,String> display,Logger log){
        this.display=display;this.log=log;
        BlueMapAPI.onEnable(enabled);
        BlueMapAPI.onDisable(disabled);
    }
    static String project(UUID id,PlayerDisplayNameProvider before,BiFunction<UUID,String,String> display){
        String raw=before.get(id);
        if(raw==null||raw.isBlank())return raw;
        try{return display.apply(id,raw);}
        catch(RuntimeException|LinkageError ex){return raw;}
    }
    private synchronized void enable(BlueMapAPI api){
        if(closed)return;
        try{
            Plugin next=api.getPlugin();if(next==null)return;
            if(next==owner&&next.getPlayerDisplayNameProvider()==installed)return;
            restore();
            PlayerDisplayNameProvider previous=next.getPlayerDisplayNameProvider();
            if(previous==null)return;
            PlayerDisplayNameProvider wrapper=id->project(id,previous,display);
            next.setPlayerDisplayNameProvider(wrapper);
            owner=next;before=previous;installed=wrapper;
            log.info("BLUEMAP_NICKNAME_DISPLAY_READY");
        }catch(RuntimeException|LinkageError ex){log.warning("BlueMap nickname provider unavailable: "+ex.getClass().getSimpleName());}
    }
    private synchronized void disable(BlueMapAPI api){restore();}
    private void restore(){
        try{if(owner!=null&&owner.getPlayerDisplayNameProvider()==installed)owner.setPlayerDisplayNameProvider(before);}
        catch(RuntimeException|LinkageError ex){log.warning("BlueMap nickname restore unavailable: "+ex.getClass().getSimpleName());}
        owner=null;before=null;installed=null;
    }
    @Override public void close(){
        synchronized(this){closed=true;restore();}
        // Do not acquire the API's static listener lock while holding this provider's lock.
        BlueMapAPI.unregisterListener(enabled);BlueMapAPI.unregisterListener(disabled);
    }
}
