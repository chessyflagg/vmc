package io.wasteland.tpacoupon;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import pt.henrique.tphandler.TPHandler;
import pt.henrique.tphandler.i18n.LangManager;

final class NicknameLangBridge extends LangManager implements AutoCloseable {
    private static final Set<String> PLAYER_KEYS=Set.of("tpa-sent","tpa-request-sent","tpa-received","tpa-timeout","tpa-timeout-target","tpa-denied","tpa-denied-sender","tpa-accepted","tpa-accepted-sender","tpa-accept-countdown-requester","tpa-accept-countdown-bar","warmup-bar-target","tpa-cancelled-other-moved","tpa-cancelled-by-requester");
    private final TPHandler tp;
    private final LangManager original;
    private final Field field;
    private final Function<String,String> display;
    private NicknameLangBridge(TPHandler tp,LangManager original,Field field,Function<String,String> display){
        super(tp,tp.getPlayerSettingsHook()); // virtual load() no-ops while original is null
        this.tp=tp;this.original=original;this.field=field;this.display=display;
    }
    static NicknameLangBridge install(TPHandler tp,Function<String,String> display)throws ReflectiveOperationException{
        Field f=TPHandler.class.getDeclaredField("langManager");
        if(!f.trySetAccessible()||f.getType()!=LangManager.class)throw new IllegalStateException("language field signature");
        LangManager old=tp.getLangManager();
        if(old==null||old.getClass()!=LangManager.class||f.get(tp)!=old)throw new IllegalStateException("language manager already customized");
        var adapter=new NicknameLangBridge(tp,old,f,display);f.set(tp,adapter);return adapter;
    }
    static Map<String,String> mapped(String key,Map<String,String> values,Function<String,String> display){
        if(values==null||!PLAYER_KEYS.contains(key)||!values.containsKey("player"))return values;
        String raw=values.get("player");if(raw==null)return values;
        String name;
        try{name=display.apply(raw);}catch(RuntimeException|LinkageError ex){return values;}
        if(name==null||name.equals(raw))return values;
        var next=new HashMap<>(values);next.put("player",name);return next;
    }
    Map<String,String> m(String key,Map<String,String> values){return mapped(key,values,display);}
    @Override public void load(){if(original!=null)original.load();}
    @Override public String getPlayerLocale(Player p){return original.getPlayerLocale(p);}
    @Override public String getRaw(Player p,String k,Map<String,String> v){return original.getRaw(p,k,m(k,v));}
    @Override public String getRaw(Player p,String k){return original.getRaw(p,k);}
    @Override public Component get(Player p,String k,Map<String,String> v){return original.get(p,k,m(k,v));}
    @Override public Component get(Player p,String k){return original.get(p,k);}
    @Override public Component getNoPrefix(Player p,String k,Map<String,String> v){return original.getNoPrefix(p,k,m(k,v));}
    @Override public Component getNoPrefix(Player p,String k){return original.getNoPrefix(p,k);}
    @Override public void send(Player p,String k,Map<String,String> v){original.send(p,k,m(k,v));}
    @Override public void send(Player p,String k){original.send(p,k);}
    @Override public void send(CommandSender s,String k,Map<String,String> v){original.send(s,k,s instanceof Player?m(k,v):v);}
    @Override public void send(CommandSender s,String k){original.send(s,k);}
    @Override public String getRaw(String k,Map<String,String> v){return original.getRaw(k,v);}
    @Override public String getRaw(String k){return original.getRaw(k);}
    @Override public Component get(String k,Map<String,String> v){return original.get(k,v);}
    @Override public Component get(String k){return original.get(k);}
    @Override public Component getNoPrefix(String k,Map<String,String> v){return original.getNoPrefix(k,v);}
    @Override public Component getNoPrefix(String k){return original.getNoPrefix(k);}
    @Override public void close(){try{if(field.get(tp)==this)field.set(tp,original);}catch(ReflectiveOperationException ex){throw new IllegalStateException(ex);}}
}
