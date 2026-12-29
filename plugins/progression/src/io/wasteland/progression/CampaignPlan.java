package io.wasteland.progression;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class CampaignPlan {
    record Goal(int chapter,String key,String title,String kind,String arg,int target) {
        boolean donation(){return Set.of("donate","sf","medicine","airdrop").contains(kind);}
    }
    record Chapter(int id,int era,String title,List<Integer> prerequisites,List<Goal> goals){}
    final List<Chapter> chapters;
    final Map<String,Goal> goals;
    final String fingerprint;
    static CampaignPlan read(InputStream stream)throws IOException{
        if(stream==null)throw new IOException("missing campaign.tsv");
        String raw;
        try(stream){raw=new String(stream.readAllBytes(),StandardCharsets.UTF_8);}
        return new CampaignPlan(raw);
    }
    CampaignPlan(String raw){
        record Draft(int id,int era,String title,List<Integer> pre,List<Goal> goals){}
        var drafts=new LinkedHashMap<Integer,Draft>();var map=new LinkedHashMap<String,Goal>();
        for(String row:raw.split("\\R")){
            if(row.isBlank()||row.startsWith("#"))continue;
            String[] a=row.split("\\|",-1);
            if(a[0].equals("C")&&a.length==5){
                int id=Integer.parseInt(a[1]),era=Integer.parseInt(a[2])-1;
                if(id!=drafts.size()+1||era<0||era>3)throw new IllegalArgumentException("chapter order");
                var pre=a[4].isBlank()?List.<Integer>of():Arrays.stream(a[4].split(",")).map(Integer::parseInt).toList();
                if(pre.stream().anyMatch(p->p>=id||!drafts.containsKey(p)||drafts.get(p).era()!=era))throw new IllegalArgumentException("prerequisites");
                drafts.put(id,new Draft(id,era,a[3],pre,new ArrayList<>()));
            } else if(a[0].equals("G")&&a.length==7){
                int ch=Integer.parseInt(a[1]),target=Integer.parseInt(a[6]);
                if(!drafts.containsKey(ch)||!a[2].matches("[a-z0-9_]{1,48}")||target<1||target>100000||!Set.of("donate","sf","medicine","place","sfplace","harvest","kill","visit","airdrop","voyage").contains(a[4]))throw new IllegalArgumentException("goal "+row);
                Goal g=new Goal(ch,a[2],a[3],a[4],a[5],target);
                if(map.putIfAbsent(g.key(),g)!=null)throw new IllegalArgumentException("duplicate goal");
                drafts.get(ch).goals().add(g);
            }else throw new IllegalArgumentException("invalid row "+row);
        }
        chapters=drafts.values().stream().map(c->new Chapter(c.id(),c.era(),c.title(),List.copyOf(c.pre()),List.copyOf(c.goals()))).toList();
        if(chapters.size()!=16||chapters.stream().anyMatch(c->c.goals().isEmpty())||chapters.stream().map(Chapter::era).distinct().count()!=4)throw new IllegalArgumentException("incomplete plan");
        goals=Collections.unmodifiableMap(map);
        fingerprint=UUID.nameUUIDFromBytes(chapters.toString().getBytes(StandardCharsets.UTF_8)).toString();
    }
    Chapter chapter(int id){if(id<1||id>chapters.size())throw new IllegalArgumentException("chapter");return chapters.get(id-1);}
    List<Chapter> era(int e){return chapters.stream().filter(c->c.era()==e).toList();}
    static int difficulty(int e){return Math.min(e,3);}
}

