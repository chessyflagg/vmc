package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
public final class NicknameDirectoryTest {
 static void ok(boolean b,String m){if(!b)throw new AssertionError(m);}
 static NicknameDirectory.Outcome change(NicknameDirectory n,UUID u,String raw,String name,long now,boolean admin){return n.change(u,raw,name,now,NicknameDirectory.DEFAULT_COOLDOWN_MS,admin).outcome();}
 public static void main(String[] args)throws Exception{
  Path f=Files.createTempDirectory("nickname-test").resolve("names.ledger");
  UUID a=new UUID(0,1),b=new UUID(0,2),c=new UUID(0,3);
  long now=1800000000000L,cd=NicknameDirectory.DEFAULT_COOLDOWN_MS;
  try(var n=new NicknameDirectory(f)){
   ok(n.observe(Map.of(a,"Alice",b,"Bob")),"observe");
   ok(change(n,a,"Alice","管理员",now,false)==NicknameDirectory.Outcome.INVALID,"reserved");
   ok(change(n,a,"Alice","§c黑客",now,false)==NicknameDirectory.Outcome.INVALID,"format injection");
   ok(change(n,a,"Alice","Bob",now,false)==NicknameDirectory.Outcome.CONFLICT,"login conflict");
   ok(change(n,a,"Alice","ＡＢＣ",now,false)==NicknameDirectory.Outcome.CHANGED,"normalize fullwidth");
   ok(n.alias(a).equals("ABC"),"normalization");
   ok(n.exactAlias("abc").equals(a),"alias exact lower");
   ok(n.lookup("Alice").entry().id().equals(a)&&n.lookup("abc").entry().login().equals("Alice"),"bidirectional");
   ok(change(n,b,"Bob","abc",now,false)==NicknameDirectory.Outcome.CONFLICT,"case-insensitive alias conflict");
   ok(change(n,a,"Alice","小明",now+1,false)==NicknameDirectory.Outcome.COOLDOWN,"cooldown");
   ok(change(n,a,"Alice",null,now+1,false)==NicknameDirectory.Outcome.COOLDOWN,"reset same cooldown");
   ok(n.observe(Map.of(c,"ABC")),"future raw name");
   ok(n.alias(a).isEmpty()&&n.exactAlias("ABC")==null&&n.lookup("ABC").entry().id().equals(c),"raw collision fail safe");
   ok(change(n,a,"Alice","小明",now+cd,false)==NicknameDirectory.Outcome.CHANGED,"after cooldown");
   ok(n.exactAlias("小明").equals(a)&&n.lookup("Alice").entry().nickname().equals("小明"),"new alias");
   ok(change(n,b,"Bob","小明",now,false)==NicknameDirectory.Outcome.CONFLICT,"duplicate Chinese");
  }
  try(var n=new NicknameDirectory(f)){
   ok(n.alias(a).equals("小明")&&n.lookup("小明").entry().login().equals("Alice"),"cold reload");
   ok(change(n,a,"Alice",null,now+cd+10,true)==NicknameDirectory.Outcome.CHANGED,"admin reset");
   ok(n.exactAlias("小明")==null&&n.lookup("Alice").entry().nickname().isEmpty(),"reset identity preserved");
   ok(change(n,b,"Bob","小明",now+cd+20,false)==NicknameDirectory.Outcome.CHANGED,"alias may be reused after reset");
   ok(n.lookup("小明").entry().id().equals(b),"new receiver exact");
   ok(!n.lookup("not-created").ambiguous()&&n.lookup("not-created").entry()==null,"no fictitious players");
  }
  try(var n=new NicknameDirectory(f)){
   ok(n.alias(b).equals("小明"),"cold reload second");
   ok(change(n,b,"Bob","新名",now+cd+21,false)==NicknameDirectory.Outcome.COOLDOWN,"cooldown persisted");
  }
  byte[] bytes=Files.readAllBytes(f);bytes[bytes.length-10]^=1;Files.write(f,bytes);
  try(var n=new NicknameDirectory(f)){throw new AssertionError("corrupt file accepted");}catch(java.io.IOException expected){}
  System.out.println("NICKNAME_DIRECTORY_TEST_PASS");
 }
}
