package io.wasteland.progression;

import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.TranslationArgument;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

/** Only vanilla translation slots are projected; other plugins' custom/hidden messages are untouched. */
final class NicknameEventDisplay {
    private NicknameEventDisplay(){}
    static Component joinQuit(Component original,String name,boolean join){
        if(!(original instanceof TranslatableComponent t))return original;
        if(join?!(t.key().equals("multiplayer.player.joined")||t.key().equals("multiplayer.player.joined.renamed")):!t.key().equals("multiplayer.player.left"))return original;
        if(t.arguments().isEmpty())return original;
        var a=new ArrayList<>(t.arguments());replace(a,0,name);
        return t.arguments(a);
    }
    static Component death(Component original,String victim,String killerRaw,String killerAlias,String killerFriendly){
        if(!(original instanceof TranslatableComponent t)||!t.key().startsWith("death.")||t.arguments().isEmpty())return original;
        var a=new ArrayList<>(t.arguments());
        if(victim!=null)replace(a,0,victim);
        if(killerFriendly!=null&&a.size()>1&&a.get(1).value() instanceof Component c){
            String plain=PlainTextComponentSerializer.plainText().serialize(c);
            if(plain.equals(killerRaw)||!killerAlias.isBlank()&&plain.equals(killerAlias))replace(a,1,killerFriendly);
        }
        return t.arguments(a);
    }
    private static void replace(List<TranslationArgument> args,int i,String name){
        if(args.get(i).value() instanceof Component c)args.set(i,TranslationArgument.component(Component.text(name).style(c.style())));
    }
}
