package io.wasteland.progression;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import org.bukkit.plugin.java.JavaPlugin;
/** Presentation only: shared by the native task view and website; never mutates a frozen goal. */
final class MidgameGuide {
    private static final Properties DATA=new Properties();
    static {
        try(var in=MidgameGuide.class.getResourceAsStream("/midgame-guide.properties")){
            if(in!=null)DATA.load(new InputStreamReader(in,StandardCharsets.UTF_8));
        }catch(IOException ex){throw new ExceptionInInitializerError(ex);}
    }
    static boolean vanilla(JavaPlugin p){
        return p.getConfig().getBoolean("season-production-c4-vanilla-route",false)
            && !p.getConfig().getStringList("season-production-c4-vanilla-furnaces").isEmpty();
    }
    static String title(JavaPlugin p,String goal,String original){
        return "c4_team_furnace_order".equals(goal)&&!vanilla(p)?original:DATA.getProperty(goal+".title",original);
    }
    static String hint(JavaPlugin p,String goal,String original){
        return "c4_team_furnace_order".equals(goal)&&!vanilla(p)?original:DATA.getProperty(goal+".hint",original);
    }
}
