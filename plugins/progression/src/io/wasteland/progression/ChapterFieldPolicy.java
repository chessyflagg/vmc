package io.wasteland.progression;
import java.util.*;
/** Native scene restrictions shared by the existing verified C7/C12/C14 clear lanes. */
final class ChapterFieldPolicy {
    private ChapterFieldPolicy(){}
    static boolean near(double x,double z,double cx,double cz,double radius){
        return Double.isFinite(x)&&Double.isFinite(z)&&Double.isFinite(cx)&&Double.isFinite(cz)
            &&Math.hypot(x-cx,z-cz)<=radius;
    }
    static boolean c7(double x,double z,double campX,double campZ){return near(x,z,campX,campZ,96);}
    static boolean c12(double x,double z,int minX,int maxX,int minZ,int maxZ){
        return Double.isFinite(x)&&Double.isFinite(z)&&x>=minX-64&&x<=maxX+64&&z>=minZ-64&&z<=maxZ+64;
    }
    static boolean c14(double x,double z,double labX,double labZ,String variant){
        return near(x,z,labX,labZ,48)||Set.of("SWARMER","MINER","NURSE","PSYCHOPATH","SCORCHED","TANK","RUNNER","SPITTER","VETERAN","WEBBER","BURSTER","FROST").contains(variant==null?"":variant);
    }
}
