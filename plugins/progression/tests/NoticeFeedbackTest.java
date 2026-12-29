package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
public class NoticeFeedbackTest {
 public static void main(String[] args)throws Exception{
  Path root=Path.of(args[0]);Files.createDirectories(root);Path privateFile=root.resolve("private.json"),p1=root.resolve("public/board.json"),p2=root.resolve("mirror/board.json");
  var s=new FeedbackStore(privateFile,List.of(p1,p2));long now=1798172000L;UUID a=UUID.randomUUID(),b=UUID.randomUUID();
  s.refresh(now);assert Files.exists(p1)&&Files.readString(p1).equals(Files.readString(p2));
  assert s.submit(a,"QA_User","测试反馈",now).ok();var e=s.list(false).get(0);
  assert e.status().equals("pending")&&e.player().equals("QA_User")&&e.uuid().equals(a.toString());
  String pub=Files.readString(p1);assert pub.contains("测试反馈")&&pub.contains("pending")&&!pub.contains("QA_User")&&!pub.contains(a.toString())&&!pub.contains("publicSummary");
  assert !s.submit(a,"QA_User","再提交",now+1).ok();
  assert !s.submit(b,"QA_Other","联系 https://example.com/test",now+1).ok();
  assert !s.submit(b,"QA_Other","联系 abc@example.com",now+1).ok();
  assert s.status(e.id(),"working",now+2).ok();assert Files.readString(p1).contains("working");
  assert s.status(e.id(),"resolved",now+3).ok();assert JsonParser.parseString(Files.readString(p1)).getAsJsonObject().get("pending_count").getAsInt()==0;
  assert s.review(e.id(),"pending",null,true,now+4).ok();assert s.show(e.id()).text().equals("测试反馈")&&!Files.readString(p1).contains("测试反馈");
  assert !s.submit(b,"QA_Other","x".repeat(181),now+5).ok();
  for(int i=1;i<=5;i++)assert s.submit(b,"QA_Other","合法反馈 "+i,now+100+i*61).ok();
  assert !s.submit(b,"QA_Other","第六条",now+500).ok();
  s.refresh(now+FeedbackStore.CLOSED_RETENTION+10);assert s.show(e.id())==null;
  assert s.list(true).size()==5;assert !Files.readString(p1).contains("QA_Other");
  assert NoticeFeed.cue(now,now-60,now+45);assert !NoticeFeed.cue(now,now-151,now+45);assert !NoticeFeed.cue(now,now,now);assert NoticeFeed.id("20261225-test");
  System.out.println("FEEDBACK AND NOTICE UNIT TESTS PASS");
 }
}