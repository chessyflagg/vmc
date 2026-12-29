import java.nio.file.*;
import java.util.*;
import java.lang.reflect.*;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.launch.*;
import net.fabricmc.loader.impl.game.GameProvider;
import net.fabricmc.loader.impl.metadata.*;
import net.fabricmc.loader.impl.discovery.*;
public class ResolvePack {
  @SuppressWarnings("unchecked")
  static <T> T proxy(Class<T> c, InvocationHandler h) {return (T) Proxy.newProxyInstance(c.getClassLoader(),new Class[]{c},h);}
  public static void main(String[] args)throws Exception{
    Path root=Path.of(args[0]).toAbsolutePath();
    FabricLauncherBase.setLauncher(proxy(FabricLauncher.class,(p,m,a)->switch(m.getName()){
      case "getEnvironmentType" -> EnvType.CLIENT;
      case "isDevelopment" -> false;
      case "getClassPath" -> List.of();
      case "getTargetClassLoader" -> ResolvePack.class.getClassLoader();
      default -> throw new UnsupportedOperationException(m.getName());
    }));
    var mc=new GameProvider.BuiltinMod(List.of(root),new BuiltinModMetadata.Builder("minecraft","26.4.1").setName("Minecraft").build());
    var loader=FabricLoaderImpl.INSTANCE;
    loader.setGameProvider(proxy(GameProvider.class,(p,m,a)->switch(m.getName()){
      case "getLaunchDirectory" -> root;
      case "getGameId" -> "minecraft";
      case "getGameName" -> "Minecraft";
      case "getRawGameVersion","getNormalizedGameVersion" -> "26.4.1";
      case "getBuiltinMods" -> List.of(mc);
      case "isEnabled","canOpenErrorGui","hasAwtSupport" -> false;
      default -> throw new UnsupportedOperationException(m.getName());
    }));
    var discoverer=new ModDiscoverer(new VersionOverrides(),new DependencyOverrides(root.resolve("config")));
    discoverer.addCandidateFinder(new DirectoryModCandidateFinder(root.resolve("mods"),false));
    Map<String,Set<ModCandidateImpl>> disabled=new HashMap<>();
    var discovered=discoverer.discoverMods(loader,disabled);
    var resolved=ModResolver.resolve(discovered,EnvType.CLIENT,disabled);
    System.out.println("FABRIC_RESOLVER_PASS "+root.getFileName()+" discovered="+discovered.size()+" selected="+resolved.size());
    for(var c:resolved)System.out.println(c.getId()+" "+c.getVersion().getFriendlyString());
  }
}
