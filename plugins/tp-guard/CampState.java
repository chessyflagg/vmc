package io.wasteland.tpguard;
import java.util.UUID;
record CampState(UUID world,double x,double y,double z,float yaw,float pitch,int used,long ready) {
    static final int FREE=5,COST=55;
    static final long COOLDOWN=300_000L;
    CampState {
        if(world==null || !Double.isFinite(x)||!Double.isFinite(y)||!Double.isFinite(z)
          ||!Float.isFinite(yaw)||!Float.isFinite(pitch)||used<1||ready<0
          ||Math.abs(x)>30_000_000||Math.abs(z)>30_000_000||Math.abs(y)>4096)throw new IllegalArgumentException("invalid camp");
    }
    int resetCost(){return used<FREE?0:COST;}
    int freeLeft(){return Math.max(0,FREE-used);}
    boolean sameBlock(UUID w,double a,double b,double c){return world.equals(w)&&Math.floor(x)==Math.floor(a)&&Math.floor(y)==Math.floor(b)&&Math.floor(z)==Math.floor(c);}
    long cooldownSeconds(long now){return ready<=now?0:(ready-now+999)/1000;}
    CampState cooldown(long now){return new CampState(world,x,y,z,yaw,pitch,used,Math.addExact(now,COOLDOWN));}
    String encode(){return "v1|"+world+"|"+x+"|"+y+"|"+z+"|"+yaw+"|"+pitch+"|"+used+"|"+ready;}
    static CampState decode(String raw){
        if(raw==null)return null;String[] a=raw.split("\\|",-1);
        if(a.length!=9||!a[0].equals("v1"))throw new IllegalArgumentException("unknown camp record");
        return new CampState(UUID.fromString(a[1]),Double.parseDouble(a[2]),Double.parseDouble(a[3]),Double.parseDouble(a[4]),Float.parseFloat(a[5]),Float.parseFloat(a[6]),Integer.parseInt(a[7]),Long.parseLong(a[8]));
    }
}
