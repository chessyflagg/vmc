package io.wasteland.progression;
import com.hydrazz.airdrop.AirdropProPlugin;
import com.hydrazz.airdrop.model.DropTier;
import org.bukkit.GameMode;
import org.bukkit.World;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** One low-frequency coordinator; relies on AirdropPro for all crate/loot/despawn work. */
final class SupplyEvents {
    private final AirdropProPlugin plugin;
    private final Path state;
    private long lastAttempt;
    SupplyEvents(AirdropProPlugin plugin,Path state)throws Exception{
        this.plugin=plugin;this.state=state;
        if(Files.exists(state))lastAttempt=Long.parseLong(Files.readString(state).trim());
        else{lastAttempt=System.currentTimeMillis();persist(lastAttempt);}
        if(lastAttempt<0||lastAttempt>System.currentTimeMillis()+86400000L)throw new IllegalStateException("invalid supply timestamp");
    }
    private void persist(long now)throws Exception{
        DifficultyProfiles.atomic(state,(Long.toString(now)+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    static int intervalMinutes(int era){return new int[]{45,40,35,30}[era];}
    static DropTier tier(int era,int roll){
        if(roll<0||roll>=100)throw new IllegalArgumentException("roll");
        return switch(era){case 0->DropTier.COMMON;
            case 1->roll<75?DropTier.COMMON:DropTier.RARE;
            case 2->roll<55?DropTier.COMMON:roll<90?DropTier.RARE:DropTier.MYTHIC;
            case 3->roll<20?DropTier.COMMON:roll<65?DropTier.RARE:roll<94?DropTier.MYTHIC:DropTier.LEGENDARY;
            default->throw new IllegalArgumentException("era");};
    }
    boolean hasActiveDrop(){return plugin.isEnabled()&&!plugin.getAirdropManager().getActiveDrops().isEmpty();}
    boolean eligible(World world,boolean bloodMoon,int onlineMin){
        return plugin.isEnabled()&&world!=null&&!bloodMoon&&!plugin.getConfig().getBoolean("auto-drops.enabled")
          &&world.getPlayers().stream().filter(p->p.getGameMode()==GameMode.SURVIVAL).count()>=onlineMin
          &&plugin.getServer().getTPS()[0]>=18.5&&plugin.getAirdropManager().getActiveDrops().isEmpty();
    }
    long secondsUntil(int era){return Math.max(0,(lastAttempt+intervalMinutes(era)*60000L-System.currentTimeMillis())/1000);}
    boolean run(int era,World world,boolean bloodMoon,int onlineMin)throws Exception{
        long now=System.currentTimeMillis();if(now-lastAttempt<intervalMinutes(era)*60000L||!eligible(world,bloodMoon,onlineMin))return false;
        // Reserve this opportunity before invoking external plugin. A crash may skip a drop,
        // but cannot cause duplicate scheduled drops or a restart loop.
        persist(now);lastAttempt=now;
        DropTier t=tier(era,ThreadLocalRandom.current().nextInt(100));
        plugin.getAirdropManager().spawnRandomDrop(t,"废土指挥部");
        return true;
    }
}