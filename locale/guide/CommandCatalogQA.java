package io.wasteland.guide;
import java.io.*;
import java.nio.file.*;
import java.util.*;
public final class CommandCatalogQA {
 static int n; static void c(boolean ok,String label){if(!ok)throw new AssertionError(label);n++;System.out.println("PASS "+label);}
 public static void main(String[] a)throws Exception{
  var cat=CommandHelp.parse(Files.newBufferedReader(Path.of(a[0])));
  c(cat.rows().size()==135,"all indexed player entries");
  c(CommandHelp.common(cat).stream().map(CommandHelp.Row::command).limit(4).toList().equals(List.of("/menu","/cmd","/tpa <玩家名>","/home")),"same prioritized four commands");
  c(CommandHelp.common(cat).size()==10,"common list bounded");
  c(CommandHelp.matches(cat,"任务").size()==34,"exact group not broad search");
  var p=CommandHelp.query("任务 --page 4");c(p.query().equals("任务")&&p.page()==4,"page navigation");
  var tasks=CommandHelp.matches(cat,p.query());c(tasks.subList(24,32).size()==8&&tasks.subList(32,34).size()==2,"all 34 task commands reachable");
  c(CommandHelp.matches(cat,"wq resource").stream().anyMatch(r->r.command().equals("/wq resource")),"resource command search");
  c(CommandHelp.matches(cat,"xt").stream().anyMatch(r->r.command().equals("/xt toggleTracked")),"tracker command search");
  c(CommandHelp.matches(cat,"tpa").stream().anyMatch(r->r.command().endsWith(" fast")),"fast TPA indexed");
  c(CommandHelp.matches(cat,"nick").stream().filter(r->r.command().equals("/nick <昵称>")).allMatch(r->r.description().contains("24小时")),"nickname updated");
  c(CommandHelp.query(" /cmd ").query().equals("cmd"),"leading slash normalized");
  try{CommandHelp.parse(new StringReader("[]"));throw new AssertionError("empty catalog");}catch(IllegalArgumentException e){c(true,"invalid catalog fails closed");}
  System.out.println("COMMAND_CATALOG_PASS "+n);
 }
}
