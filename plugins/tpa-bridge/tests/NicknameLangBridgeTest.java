package io.wasteland.tpacoupon;
import java.util.Map;
import java.util.function.Function;
public final class NicknameLangBridgeTest {
 static void ck(boolean b){if(!b)throw new AssertionError();}
 public static void main(String[] args){
  var params=Map.of("player","Alpha","timeout","60");
  Function<String,String> name=raw->raw.equals("Alpha")?"小明 (Alpha)":raw;
  for(String key:new String[]{"tpa-sent","tpa-request-sent","tpa-received","tpa-timeout","tpa-timeout-target","tpa-denied","tpa-denied-sender","tpa-accepted","tpa-accepted-sender","tpa-accept-countdown-requester","tpa-accept-countdown-bar","warmup-bar-target","tpa-cancelled-other-moved","tpa-cancelled-by-requester"}){
   var p=NicknameLangBridge.mapped(key,params,name);
   ck(p.get("player").equals("小明 (Alpha)")&&p.get("timeout").equals("60"));
  }
  ck(params.get("player").equals("Alpha"));
  ck(NicknameLangBridge.mapped("admin-player",params,name)==params);
  ck(NicknameLangBridge.mapped("tpa-received",params,r->r)==params);
  ck(NicknameLangBridge.mapped("tpa-received",params,r->{throw new IllegalStateException();})==params);
  ck(NicknameLangBridge.mapped("tpa-received",Map.of("time","60"),name).get("time").equals("60"));
  System.out.println("NICKNAME_TPA_MESSAGES_PASS 19");
 }
}