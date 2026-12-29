// Pure-logic check for RecipeCompletionUtils.maxCraftable (no server required).
// Run: compile with deps/*.jar + fastutil/error_prone/checker-qual on classpath,
// then run with candidate jar on classpath (first). Stubs Bukkit.server / Tag.SHULKER_BOXES
// and uses a minimal ItemStack subclass; 8 cases A-F (see checks in main).
import com.balugaq.jeg.api.recipe_complete.source.ContainerInteractor;
import com.balugaq.jeg.utils.RecipeCompletionUtils;
import it.unimi.dsi.fastutil.ints.IntSet;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.Tag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import sun.misc.Unsafe;
import java.lang.reflect.*;
import java.util.*;

public class LogicTest {
  static class Fake extends ItemStack {
    final Material type; int amount; final int max;
    Fake(Material t, int a, int m) { super(); type=t; amount=a; max=m; }
    @Override public Material getType() { return type; }
    @Override public int getAmount() { return amount; }
    @Override public void setAmount(int a) { amount=a; }
    @Override public int getMaxStackSize() { return max; }
    @Override public boolean hasItemMeta() { return false; }
    @Override public Fake clone() { return new Fake(type, amount, max); }
    @Override public int hashCode() { return type.hashCode() * 31 + max; }
    @Override public boolean equals(Object o) { return o instanceof Fake f && f.type == type && f.max == max; }
  }
  static class UnsupportedChoice implements RecipeChoice {
    @Override public ItemStack getItemStack() { return new Fake(Material.STONE, 1, 64); }
    @Override public RecipeChoice clone() { return new UnsupportedChoice(); }
    @Override public boolean test(ItemStack s) { return false; }
  }
  static class Interactor implements ContainerInteractor {
    final Map<Integer, ItemStack> slots;
    Interactor(Map<Integer, ItemStack> slots) { this.slots = slots; }
    @Override public ItemStack getExistingStack(int slot) { return slots.get(slot); }
    @Override public boolean fits(ItemStack stack, int i) { throw new UnsupportedOperationException(); }
    @Override public void pushItem(ItemStack stack, int i, IntSet s) { throw new UnsupportedOperationException(); }
  }
  static Object def(Class<?> c) {
    if (c == boolean.class) return false;
    if (c == int.class) return 0;
    if (c == long.class) return 0L;
    if (c == double.class) return 0d;
    if (c == float.class) return 0f;
    if (c == short.class) return (short) 0;
    if (c == byte.class) return (byte) 0;
    if (c == char.class) return '\0';
    return null;
  }
  static void putStatic(Field f, Object v) throws Exception {
    Unsafe u = unsafe();
    u.putObject(u.staticFieldBase(f), u.staticFieldOffset(f), v);
  }
  static Unsafe unsafe() throws Exception {
    Field f = Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true);
    return (Unsafe) f.get(null);
  }
  @SuppressWarnings("unchecked")
  static void stub() throws Exception {
    Server server = (Server) Proxy.newProxyInstance(LogicTest.class.getClassLoader(), new Class<?>[]{Server.class},
      (p, m, a) -> m.getName().equals("getMinecraftVersion") ? "1.21.4" : def(m.getReturnType()));
    putStatic(Bukkit.class.getDeclaredField("server"), server);
    Tag<Material> tag = (Tag<Material>) Proxy.newProxyInstance(LogicTest.class.getClassLoader(), new Class<?>[]{Tag.class},
      (p, m, a) -> m.getName().equals("isTagged") ? false : def(m.getReturnType()));
    Object ignored = Tag.SHULKER_BOXES; // force Tag <clinit> before overriding
    putStatic(Tag.class.getDeclaredField("SHULKER_BOXES"), tag);
  }
  static int fails = 0;
  static void check(String name, int expected, int[] slots, Map<Integer, ItemStack> inv, boolean unordered, int maxTimes, List<RecipeChoice> choices) {
    try {
      var r = RecipeCompletionUtils.maxCraftable(maxTimes, unordered, slots, new Interactor(inv), choices);
      boolean ok = r.leftInt() == expected;
      if (!ok) fails++;
      System.out.println((ok ? "PASS " : "FAIL ") + name + " expected=" + expected + " got=" + r.leftInt());
    } catch (Throwable t) {
      fails++;
      System.out.println("THROW " + name + " -> " + t);
    }
  }
  static RecipeChoice c(Material m) {
    try {
      Unsafe u = unsafe();
      var ex = (RecipeChoice.ExactChoice) u.allocateInstance(RecipeChoice.ExactChoice.class);
      Field f = RecipeChoice.ExactChoice.class.getDeclaredField("choices");
      u.putObject(ex, u.objectFieldOffset(f), List.of(new Fake(m, 1, 64)));
      return ex;
    } catch (Exception e) { throw new RuntimeException(e); }
  }
  static Map<Integer, ItemStack> inv(Object... kv) {
    Map<Integer, ItemStack> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((Integer) kv[i], (ItemStack) kv[i + 1]);
    return m;
  }
  public static void main(String[] args) throws Exception {
    stub();
    int[] s9 = {0,1,2,3,4,5,6,7,8};
    // A. Gold Pan-like shaped recipe with blank choices, partially filled dispenser
    check("A goldpan-shaped-blanks", 54, s9, inv(0, new Fake(Material.STONE, 10, 64), 1, new Fake(Material.BOWL, 2, 64)), false, 64,
      Arrays.asList(c(Material.STONE), c(Material.BOWL), c(Material.STONE), c(Material.STONE), c(Material.STONE), c(Material.STONE), null, null, null));
    // B1. index-to-index: distinct ingredients already in correct slots
    check("B1 index-aligned-distinct", 54, s9, inv(0, new Fake(Material.STONE, 10, 64), 1, new Fake(Material.BOWL, 2, 64)), false, 64,
      Arrays.asList(c(Material.STONE), c(Material.BOWL), null, null, null, null, null, null, null));
    // B2. swapped ingredients must fail (wrong item in slot)
    check("B2 swapped-rejected", 0, s9, inv(0, new Fake(Material.BOWL, 2, 64), 1, new Fake(Material.STONE, 10, 64)), false, 64,
      Arrays.asList(c(Material.STONE), c(Material.BOWL), null, null, null, null, null, null, null));
    // C. blank choice slot occupied by unrelated item is ignored
    check("C blank-slot-occupied", 64, s9, inv(1, new Fake(Material.DIRT, 5, 64)), false, 64,
      Arrays.asList(c(Material.STONE), null, null, null, null, null, null, null, null));
    // D1. unsupported (non Material/Exact) choice skipped in ordered mode
    check("D1 ordered-unsupported-skipped", 54, s9, inv(1, new Fake(Material.STONE, 10, 64)), false, 64,
      Arrays.asList(new UnsupportedChoice(), c(Material.STONE), null, null, null, null, null, null, null));
    // D2. unsupported choice skipped in unordered batch
    check("D2 unordered-unsupported-skipped", 64, new int[]{0}, inv(), true, 64,
      Arrays.asList(new UnsupportedChoice(), c(Material.STONE)));
    // E. unordered: full ingredient slot, zero capacity -> must be 0 (old best=1 bug)
    check("E unordered-no-space", 0, new int[]{0}, inv(0, new Fake(Material.STONE, 64, 64)), true, 64,
      Arrays.asList(c(Material.STONE)));
    // F. ordered: matching stack already at max stack size -> 0
    check("F ordered-full-stack", 0, s9, inv(0, new Fake(Material.STONE, 64, 64)), false, 64,
      Arrays.asList(c(Material.STONE)));
    System.out.println(fails == 0 ? "ALL_PASS" : ("FAILURES=" + fails));
    if (fails != 0) System.exit(1);
  }
}



