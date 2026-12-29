package io.wasteland.progression;
import java.util.*;
public final class P4GuideLoreTest {
    static void check(boolean condition,String message){if(!condition)throw new AssertionError(message);}
    static int width(String text){return text.codePoints().map(cp->cp<128?1:2).sum();}
    public static void main(String[] args){
        String sample="奖励：研究经验 315 点；识别原生配方与设备权限；SLIMEFUN ELECTRIC_FURNACE；当前位置登记已完成；首次货运奖励有效。";
        List<String> lines=ActionDashboard.wrapLore(sample);
        check(lines.size()>1,"long mixed line must wrap");
        check(lines.stream().allMatch(line->width(line)<=56),"bounded lore width");
        check(String.join("",lines).equals(sample),"wrap must retain all text");
        check(!ActionDashboard.safeNav("wq industry claim first_power"),"claim must use typed action, never arbitrary native navigation");
        check(!ActionDashboard.safeNav("wq industry cargo"),"cargo must use typed action");
        System.out.println("P4_GUIDE_LORE_PASS 5");
    }
}
