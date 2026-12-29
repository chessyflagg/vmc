// SPDX-License-Identifier: GPL-3.0-only
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;

public class FrostPatch {
 static final String PK="com/deleted/xapocalypse/";
 static final String HELPER=PK+"VolcanoFrostHorde";
 static final String ENTITY="Lorg/bukkit/entity/EntityType;";
 static byte[] patch(byte[] in,String clazz,String method) {
  ClassReader r=new ClassReader(in); ClassWriter w=new ClassWriter(r,ClassWriter.COMPUTE_MAXS);
  int[] hits={0,0};
  r.accept(new ClassVisitor(Opcodes.ASM9,w) {
   @Override public MethodVisitor visitMethod(int a,String n,String d,String s,String[] e) {
    var mv=super.visitMethod(a,n,d,s,e);
    if(!n.equals(method)) return mv;
    return new MethodVisitor(Opcodes.ASM9,mv){
     @Override public void visitFieldInsn(int op,String owner,String name,String desc) {
      if(op==Opcodes.GETSTATIC && owner.equals("org/bukkit/entity/EntityType") && name.equals("ZOMBIE") && desc.equals(ENTITY)){
       super.visitInsn(Opcodes.DUP);
       super.visitVarInsn(Opcodes.ALOAD,0);
       super.visitFieldInsn(Opcodes.GETFIELD,PK+clazz,"plugin","L"+PK+"xApocalypse;");
       super.visitMethodInsn(Opcodes.INVOKESTATIC,HELPER,"choose","(Lorg/bukkit/Location;L"+PK+"xApocalypse;)"+ENTITY,false);
       hits[0]++; return;
      }
      super.visitFieldInsn(op,owner,name,desc);
     }
     @Override public void visitMethodInsn(int op,String owner,String name,String desc,boolean itf) {
      if(op==Opcodes.INVOKEVIRTUAL && owner.equals(PK+"xApocalypseUtils") && name.equals("assignZombieType") && desc.equals("(Lorg/bukkit/entity/Zombie;)V")){
       super.visitMethodInsn(Opcodes.INVOKESTATIC,HELPER,"assign","(L"+PK+"xApocalypseUtils;Lorg/bukkit/entity/Zombie;)V",false);hits[1]++;return;
      }
      super.visitMethodInsn(op,owner,name,desc,itf);
     }
    };
   }
  },0);
  if(!Arrays.equals(hits,new int[]{1,1}))throw new IllegalStateException(clazz+Arrays.toString(hits));
  System.out.println(clazz+" patched "+Arrays.toString(hits)); return w.toByteArray();
 }
 static JarEntry entry(String name){var e=new JarEntry(name);e.setTimeLocal(java.time.LocalDateTime.of(2026,12,22,12,37,12));return e;}
 public static void main(String[] a)throws Exception{
  try(JarFile source=new JarFile(a[0]); JarOutputStream out=new JarOutputStream(Files.newOutputStream(Path.of(a[1])))){
   if(source.stream().anyMatch(e->e.getName().matches("META-INF/.*\\.(SF|RSA|DSA|EC)"))) throw new IllegalStateException("signed jar");
   for(var entries=source.entries();entries.hasMoreElements();){
    JarEntry old=entries.nextElement();byte[] b=source.getInputStream(old).readAllBytes();
    if(old.getName().equals(PK+"HordeManager.class"))b=patch(b,"HordeManager","spawnZombiesNearPlayer");
    if(old.getName().equals(PK+"UndeadSpawner.class"))b=patch(b,"UndeadSpawner","trySpawnUndeadRise");
    out.putNextEntry(entry(old.getName()));out.write(b);out.closeEntry();
   }
   out.putNextEntry(entry(HELPER+".class"));out.write(Files.readAllBytes(Path.of(a[2])));out.closeEntry();
  }
 }
}
