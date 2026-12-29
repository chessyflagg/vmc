package io.wasteland.tpacoupon;
import java.util.UUID;
import pt.henrique.tphandler.tpa.TpaRequest;
public final class IncomingPromptTest {
  static void check(boolean v){if(!v)throw new AssertionError();}
  public static void main(String[] args){
    UUID a=UUID.randomUUID(),b=UUID.randomUUID(),c=UUID.randomUUID();
    TpaRequest r=new TpaRequest(a,b,60000);
    var p=new TpaCouponDurablePlugin.IncomingPrompt(r,"token");
    check(p.matches(b,"wak-token",r,true));
    check(!p.matches(b,"wak-wrong",r,true));
    check(!p.matches(c,"wak-token",r,true));
    check(!p.matches(b,"wak-token",null,true));
    check(!p.matches(b,"wak-token",new TpaRequest(a,b,60000),true));
    check(!p.matches(b,"wak-token",new TpaRequest(c,b,60000),true));
    check(!p.matches(b,"wak-token",r,false));
    TpaRequest expired=new TpaRequest(a,b,-1000);
    check(!new TpaCouponDurablePlugin.IncomingPrompt(expired,"token").matches(b,"wak-token",expired,true));
    System.out.println("TPA_BUTTON_BINDING_PASS 8");
  }
}