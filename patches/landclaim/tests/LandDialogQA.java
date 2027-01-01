package vmc.qa;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.ayosynk.landClaimPlugin.LandClaimPlugin;
import org.ayosynk.landClaimPlugin.models.ClaimProfile;
import org.ayosynk.landClaimPlugin.gui.dialog.ClaimDialogs;
public final class LandDialogQA extends JavaPlugin {
  private final AtomicReference<Object> shown=new AtomicReference<>();
  private int checks;
  private void ok(boolean x,String label){if(!x)throw new AssertionError(label);checks++;getLogger().info("LAND_DIALOG_QA "+label);}
  @Override public void onEnable(){
    if(Bukkit.getPort()!=25591||!"127.0.0.1".equals(Bukkit.getIp())||!Bukkit.hasWhitelist()||!Files.isRegularFile(Path.of("QA_ONLY"))||!Bukkit.getOnlinePlayers().isEmpty()){Bukkit.shutdown();return;}
    Bukkit.getScheduler().runTaskLater(this,()->{try{run();getLogger().info("LAND_DIALOG_PASS "+checks);}catch(Throwable t){getLogger().log(java.util.logging.Level.SEVERE,"LAND_DIALOG_FAIL",t);}finally{Bukkit.shutdown();}},30L);
  }
  private String text(){
    Object d=shown.getAndSet(null);
    if(d==null)throw new AssertionError("native dialog not displayed");
    try{
      Method m=d.getClass().getMethod("getHandle");
      Object h=m.invoke(d);
      try{h=h.getClass().getMethod("value").invoke(h);}catch(NoSuchMethodException ignored){}
      return String.valueOf(h);
    }catch(ReflectiveOperationException e){throw new IllegalStateException(d.getClass().getName(),e);}
  }
  private void contains(String s,String... parts){for(String p:parts)if(!s.contains(p))throw new AssertionError("missing "+p+" in "+s.substring(0,Math.min(s.length(),2500)));}
  private void run() {
    LandClaimPlugin plugin=(LandClaimPlugin)Bukkit.getPluginManager().getPlugin("LandClaimPlugin");
    ok(plugin!=null&&plugin.isEnabled(),"actual plugin enabled");
    UUID id=UUID.fromString("11111111-1111-1111-1111-111111111111");
    Inventory inventory=Bukkit.createInventory(null,9);
    InventoryView view=(InventoryView)Proxy.newProxyInstance(InventoryView.class.getClassLoader(),new Class[]{InventoryView.class},(o,m,a)->{if(m.getName().equals("getTopInventory"))return inventory;throw new UnsupportedOperationException(m.getName());});
    Player p=(Player)Proxy.newProxyInstance(Player.class.getClassLoader(),new Class[]{Player.class},(o,m,a)->switch(m.getName()){
      case "getUniqueId"->id;
      case "getName","toString"->"SyntheticQA";
      case "isOp"->false;
      case "isOnline","isValid"->true;
      case "getOpenInventory"->view;
      case "hasPermission"->String.valueOf(a[0]).startsWith("landclaim.menu.");
      case "showDialog"->{shown.set(a[0]);yield null;}
      case "sendMessage","closeInventory"->null;
      case "equals"->o==a[0];
      case "hashCode"->System.identityHashCode(o);
      case "getWorld"->Bukkit.getWorlds().getFirst();
      case "getLocation"->Bukkit.getWorlds().getFirst().getSpawnLocation();
      default->throw new UnsupportedOperationException(m.getName());
    });
    ClaimProfile profile=new ClaimProfile(id,"QA claim");
    profile.setOwnerAlias("SyntheticQA");
    profile.setPvpEnabled(false);profile.setTntEnabled(false);profile.setMobSpawningEnabled(true);
    profile.setFluidFlowEnabled(false);profile.setHideFromLocatorBar(false);profile.setVisualizationMode("DISPLAY_ENTITY");
    ClaimDialogs.openClaimSettings(p,profile,plugin);
    String first=text();contains(first,"所有者","区块","传送点","边界显示","展示实体","玩家对战","TNT爆炸","生物生成","跨界流体","玩家定位栏","可见","开启","关闭","隐藏此领地内的玩家");ok(true,"non-OP owned native settings labels + tooltip");
    profile.setPvpEnabled(true);profile.setTntEnabled(true);profile.setMobSpawningEnabled(false);
    profile.setFluidFlowEnabled(true);profile.setHideFromLocatorBar(true);profile.setVisualizationMode("PARTICLE");
    ClaimDialogs.openClaimSettings(p,profile,plugin);
    String second=text();contains(second,"粒子","隐藏","开启","关闭");ok(true,"other switch states and particle mode");
    ClaimDialogs.openRenameDialog(p,profile,plugin);contains(text(),"领地名称","所有者别名","恢复默认领地名称");ok(true,"native rename dialog");
    ClaimDialogs.openTitleSettings(p,profile,plugin);contains(text(),"启用进出领地标题","进入领地时的文字","主标题","副标题","离开领地时的文字");ok(true,"native title dialog");
    ClaimDialogs.openRoleSetup(p,profile,plugin,null);contains(text(),"角色名称","优先级");ok(true,"native role dialog");
    ok(profile.getName().equals("QA claim")&&profile.getOwnerId().equals(id),"unchanged synthetic claim identity");
  }
}
