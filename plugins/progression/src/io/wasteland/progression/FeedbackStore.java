package io.wasteland.progression;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.stream.Collectors;

final class FeedbackStore {
    static final int LIMIT=300, MAX_TEXT=180, MAX_SUMMARY=180, PER_DAY=5;
    static final long COOLDOWN=60, CLOSED_RETENTION=60L*86400;
    static final Set<String> STATES=Set.of("pending","working","resolved","declined");
    private static final Gson GSON=new GsonBuilder().disableHtmlEscaping().create();
    record Entry(String id,String uuid,String player,long createdAt,String text,String status,String publicSummary,long updatedAt){}
    record PublicEntry(String id,String summary,String status,long created_at,long updated_at){}
    record Board(long checked_at,int pending_count,int published_count,List<PublicEntry> entries){}
    record Result(boolean ok,String message){}
    private final Path privateFile;
    private final List<Path> publicFiles;
    FeedbackStore(Path privateFile,List<Path> publicFiles){this.privateFile=privateFile;this.publicFiles=List.copyOf(publicFiles);}
    static boolean validText(String s,int max){
        return s!=null&&!s.isBlank()&&s.codePointCount(0,s.length())<=max&&s.codePoints().noneMatch(c->c<32||(c>=127&&c<=159)||c==167||c==0x202e||c==0x202d);
    }
    private static boolean closed(Entry e){return e.status.equals("resolved")||e.status.equals("declined");}
    private static boolean idOk(String id){return id!=null&&id.matches("F-[a-z0-9]{6,24}");}
    private List<Entry> read() throws IOException {
        if(!Files.exists(privateFile))return new ArrayList<>();
        if(Files.isSymbolicLink(privateFile)||!Files.isRegularFile(privateFile)||Files.size(privateFile)>1_048_576)throw new IOException("invalid feedback file");
        try{
            List<Entry> entries=GSON.fromJson(Files.readString(privateFile),new TypeToken<List<Entry>>(){}.getType());
            if(entries==null||entries.size()>LIMIT)throw new IOException("invalid feedback count");
            Set<String> used=new HashSet<>();
            for(Entry e:entries){
                if(e==null||!idOk(e.id)||!used.add(e.id)||!validText(e.player,32)||!validText(e.text,MAX_TEXT)||e.uuid==null||e.createdAt<=0||e.updatedAt<e.createdAt||e.status==null||!STATES.contains(e.status)||e.publicSummary!=null&&!validText(e.publicSummary,MAX_SUMMARY))throw new IOException("invalid feedback row");
                UUID.fromString(e.uuid);
            }
            return new ArrayList<>(entries);
        }catch(RuntimeException e){throw new IOException("malformed feedback store");}
    }
    private static void atomic(Path path,String text,boolean shared) throws IOException {
        Files.createDirectories(path.getParent());
        if(Files.isSymbolicLink(path))throw new IOException("refusing symlink");
        Path tmp=Files.createTempFile(path.getParent(),".feedback-",".tmp");
        try{
            Files.writeString(tmp,text+"\n",StandardCharsets.UTF_8);
            if(Files.getFileStore(tmp).supportsFileAttributeView("posix"))Files.setPosixFilePermissions(tmp,PosixFilePermissions.fromString(shared?"rw-r--r--":"rw-------"));
            Files.move(tmp,path,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(tmp);}
    }
    private static void prune(List<Entry> rows,long now){rows.removeIf(e->closed(e)&&e.updatedAt<now-CLOSED_RETENTION);}
    private void write(List<Entry> rows) throws IOException {atomic(privateFile,GSON.toJson(rows),false);}
    private void publishBoard(List<Entry> rows,long now) throws IOException {
        var published=rows.stream().filter(e->e.publicSummary!=null).sorted(Comparator.comparingLong(Entry::updatedAt).reversed()).toList();
        List<PublicEntry> publicRows=published.stream().limit(100).map(e->new PublicEntry(e.id,e.publicSummary,e.status,e.createdAt,e.updatedAt)).toList();
        Board board=new Board(now,(int)rows.stream().filter(e->!closed(e)).count(),published.size(),publicRows);
        String json=GSON.toJson(board);
        for(Path out:publicFiles)atomic(out,json,true);
    }
    private boolean sync(List<Entry> rows,long now){try{publishBoard(rows,now);return true;}catch(IOException ex){return false;}}
    synchronized Result submit(UUID user,String player,String text,long now) throws IOException {
        if(!validText(text,MAX_TEXT)||!validText(player,32))return new Result(false,"反馈内容须为 1 至 180 个文字，不能含控制字符。");
        if(text.matches("(?is).*(https?://|www[.]|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+[.][A-Za-z]{2,}|[0-9]{11,}|sk-[A-Za-z0-9_-]{12,}).*"))return new Result(false,"公开反馈不可包含链接、邮箱、长号码或疑似密钥。");
        List<Entry> rows=read();prune(rows,now);
        long last=rows.stream().filter(e->e.uuid.equals(user.toString())).mapToLong(Entry::createdAt).max().orElse(0L);
        if(now-last<COOLDOWN)return new Result(false,"请等待 "+Math.max(1,COOLDOWN-(now-last))+" 秒后再反馈。");
        if(rows.stream().filter(e->e.uuid.equals(user.toString())&&e.createdAt>now-86400).count()>=PER_DAY)return new Result(false,"今天的反馈次数已达上限，请明天再试。");
        if(rows.size()>=LIMIT)return new Result(false,"反馈暂满，请稍后再试。");
        String id="F-"+UUID.randomUUID().toString().replace("-","").substring(0,10);
        rows.add(new Entry(id,user.toString(),player,now,text,"pending",text,now));write(rows);
        boolean synced=sync(rows,now);
        return new Result(true,"已收到反馈 "+id+"。"+(synced?"已匿名公示，待处理。":"已保存，网页公示暂未同步。"));
    }
    synchronized Result review(String id,String status,String summary,boolean hide,long now) throws IOException {
        if(!idOk(id))return new Result(false,"反馈编号无效。");
        if(!hide&&(!STATES.contains(status)||!validText(summary,MAX_SUMMARY)))return new Result(false,"使用 pending / working / resolved / declined，公开摘要最多 180 字。");
        List<Entry> rows=read();
        for(int i=0;i<rows.size();i++){Entry e=rows.get(i);if(!e.id.equals(id))continue;
            rows.set(i,new Entry(e.id,e.uuid,e.player,e.createdAt,e.text,hide?e.status:status,hide?null:summary,Math.max(now,e.updatedAt)));
            prune(rows,now);write(rows);boolean synced=sync(rows,now);
            return new Result(true,(hide?"已取消公示。":"已保存审核状态和公示摘要。")+(synced?"":" 网页暂未同步，请使用 feedbackadmin sync。"));
        }
        return new Result(false,"找不到反馈编号。");
    }
    synchronized Result status(String id,String status,long now) throws IOException {
        if(!idOk(id)||status==null||!STATES.contains(status))return new Result(false,"编号或状态无效。");
        List<Entry> rows=read();
        for(int i=0;i<rows.size();i++){Entry e=rows.get(i);if(!e.id.equals(id))continue;
            rows.set(i,new Entry(e.id,e.uuid,e.player,e.createdAt,e.text,status,e.publicSummary,Math.max(now,e.updatedAt)));
            prune(rows,now);write(rows);boolean synced=sync(rows,now);
            return new Result(true,"处理状态已更新。"+(synced?"":" 公示暂未同步，请使用 feedbackadmin sync。"));
        }
        return new Result(false,"找不到反馈编号。");
    }
    synchronized List<Entry> list(boolean all) throws IOException{return read().stream().filter(e->all||!closed(e)).sorted(Comparator.comparingLong(Entry::createdAt).reversed()).toList();}
    synchronized Entry show(String id) throws IOException{return read().stream().filter(e->e.id.equals(id)).findFirst().orElse(null);}
    synchronized void refresh(long now) throws IOException {List<Entry> rows=read();int size=rows.size();prune(rows,now);if(size!=rows.size())write(rows);publishBoard(rows,now);}
}

