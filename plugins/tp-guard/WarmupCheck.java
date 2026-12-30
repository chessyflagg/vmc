import org.bukkit.Location;
import org.bukkit.World;
import java.lang.reflect.*;
public class WarmupCheck {
 static World world() {
  return (World)Proxy.newProxyInstance(World.class.getClassLoader(),new Class[]{World.class},(p,m,a)->{
   if(m.getName().equals("equals"))return p==a[0];
   if(m.getName().equals("hashCode"))return System.identityHashCode(p);
   if(m.getName().equals("getName"))return "test";
   return null;
  });
 }
 static void check(boolean b,String s){if(!b)throw new AssertionError(s);}
 public static void main(String[] args)throws Exception {
  World w=world(), other=world();
  Location origin=new Location(w,10,72,10,0,0), look=new Location(w,10,72,10,180,70);
  Location jitter=new Location(w,10.1,72.05,10.1,90,0), moved=new Location(w,10.31,72,10), jump=new Location(w,10,72.4,10), otherWorld=new Location(other,10,72,10);
  String[][] specs={{"io.wasteland.tpguard.Camp","withinWarmup"},{"io.wasteland.progression.travel.NativeTravelCouponService","samePosition"},{"io.wasteland.progression.ResourceWorldService","withinWarmup"}};
  int n=0;
  for(String[] spec:specs){Method m=Class.forName(spec[0]).getDeclaredMethod(spec[1],Location.class,Location.class);m.setAccessible(true);for(Location target:new Location[]{look,jitter}){check((boolean)m.invoke(null,origin,target),spec[0]+" look/jitter");n++;}for(Location target:new Location[]{moved,jump,otherWorld,null}){check(!(boolean)m.invoke(null,origin,target),spec[0]+" movement/world");n++;}}
  Method exact=Class.forName("io.wasteland.tpguard.Camp").getDeclaredMethod("samePosition",Location.class,Location.class);exact.setAccessible(true);check(!(boolean)exact.invoke(null,origin,jitter),"arrival remains exact");n++;
  System.out.println("WARMUP_POLICY_PASS "+n);
 }
}
