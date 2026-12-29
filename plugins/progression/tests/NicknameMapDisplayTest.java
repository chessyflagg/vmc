package io.wasteland.progression;
import java.util.UUID;
public final class NicknameMapDisplayTest{
 static void ck(boolean x){if(!x)throw new AssertionError();}
 public static void main(String[] args){
  UUID id=UUID.randomUUID();
  ck(NicknameMapDisplay.project(id,u->"Alpha",(u,r)->"小明 ("+r+")").equals("小明 (Alpha)"));
  ck(NicknameMapDisplay.project(id,u->null,(u,r)->"小明")==null);
  ck(NicknameMapDisplay.project(id,u->"",(u,r)->"小明").isEmpty());
  ck(NicknameMapDisplay.project(id,u->"Alpha",(u,r)->{throw new IllegalStateException();}).equals("Alpha"));
  System.out.println("NICKNAME_MAP_PASS 4");
 }
}
