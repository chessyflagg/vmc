package io.wasteland.progression;
import java.util.*;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
public final class EntryUXQA {
 static int n;static void c(boolean ok,String label){if(!ok)throw new AssertionError(label);n++;System.out.println("PASS "+label);}
 static HandbookRewardView.Row r(ReceiptStatus st,int available,String label,String cmd){return new HandbookRewardView.Row("key","title","source",st,available,List.of(),List.of(new HandbookRewardView.Option(label,List.of(),cmd)));}
 public static void main(String[] a){
  c(ChapterHandbook.directReceipt(r(ReceiptStatus.AVAILABLE,1,"领取","wq claim s-c4")),"shared fixed receipt");
  c(ChapterHandbook.directReceipt(r(ReceiptStatus.AVAILABLE,1,"领取成长、展示及附带权益","wq claim pa-c4")),"P4 fixed receipt");
  c(ChapterHandbook.directReceipt(r(ReceiptStatus.AVAILABLE,1,"领取","wq activities claim event:123")),"activity fixed receipt");
  c(ChapterHandbook.directReceipt(r(ReceiptStatus.AVAILABLE,1,"领取","wq region claim r1 reward")),"region fixed receipt");
  c(!ChapterHandbook.directReceipt(r(ReceiptStatus.AVAILABLE,1,"唯一可选","wq claim pt-c4 item")),"single available choice still confirm");
  c(!ChapterHandbook.directReceipt(r(ReceiptStatus.AVAILABLE,1,"领取","wq box")),"random box still confirm");
  c(!ChapterHandbook.directReceipt(r(ReceiptStatus.IN_FLIGHT,0,"领取","wq claim s-c4")),"pending receipt not directly claimable");
  c(!ChapterHandbook.directReceipt(r(ReceiptStatus.DONE,0,"领取","wq claim s-c4")),"done receipt not directly claimable");
  c(!ChapterHandbook.directReceipt(r(ReceiptStatus.AVAILABLE,1,"领取","op admin")),"arbitrary command rejected");
  c(ActionDashboard.actionableQuest(NativeQuestViews.State.AVAILABLE)&&ActionDashboard.actionableQuest(NativeQuestViews.State.ACTIVE),"active and available first");
  c(!ActionDashboard.actionableQuest(NativeQuestViews.State.DONE)&&!ActionDashboard.actionableQuest(NativeQuestViews.State.LOCKED),"done and locked records");
  c(ActionDashboard.resourceReadPage(ActionDashboard.Page.TASK_RECORDS),"resource read-only archive allowed");
  c(ActionDashboard.safeNav("wq resource")&&!ActionDashboard.safeNav("op admin"),"resource shortcut and allowlist");
  System.out.println("ENTRY_UX_PASS "+n);
 }
}
