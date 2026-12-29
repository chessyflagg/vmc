package io.wasteland.progression;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
public final class NicknameEventDisplayTest {
 static void ck(boolean b){if(!b)throw new AssertionError();}
 static String arg(Component c,int i){return PlainTextComponentSerializer.plainText().serialize((Component)((TranslatableComponent)c).arguments().get(i).value());}
 public static void main(String[] args){
  var join=Component.translatable("multiplayer.player.joined",Component.text("Alpha")).color(NamedTextColor.YELLOW);
  var projected=NicknameEventDisplay.joinQuit(join,"小明 (Alpha)",true);
  ck(arg(projected,0).equals("小明 (Alpha)"));ck(projected.color()==NamedTextColor.YELLOW);
  var rename=Component.translatable("multiplayer.player.joined.renamed",Component.text("Alpha"),Component.text("Former"));
  ck(arg(NicknameEventDisplay.joinQuit(rename,"小明 (Alpha)",true),1).equals("Former"));
  var quit=Component.translatable("multiplayer.player.left",Component.text("Alpha"));
  ck(arg(NicknameEventDisplay.joinQuit(quit,"小明 (Alpha)",false),0).equals("小明 (Alpha)"));
  ck(NicknameEventDisplay.joinQuit(null,"小明 (Alpha)",true)==null);
  var custom=Component.text("Alpha custom");ck(NicknameEventDisplay.joinQuit(custom,"小明 (Alpha)",true)==custom);
  var death=Component.translatable("death.attack.player.item",Component.text("Alpha"),Component.text("Beta"),Component.text("剑"));
  var d=NicknameEventDisplay.death(death,"小明 (Alpha)","Beta","小乙","小乙 (Beta)");
  ck(arg(d,0).equals("小明 (Alpha)"));ck(arg(d,1).equals("小乙 (Beta)"));ck(arg(d,2).equals("剑"));
  var mob=Component.translatable("death.attack.mob",Component.text("Alpha"),Component.text("Zombie"));
  ck(arg(NicknameEventDisplay.death(mob,"小明 (Alpha)","Beta","小乙","小乙 (Beta)"),1).equals("Zombie"));
  ck(NicknameEventDisplay.death(custom,"小明 (Alpha)",null,null,null)==custom);
  System.out.println("NICKNAME_EVENTS_PASS 11");
 }
}