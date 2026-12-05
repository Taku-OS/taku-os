#!/usr/bin/env python3
"""Execute fixed bridge profiles and real no-clobber bootstrap IO, without Android or camera access."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
SOURCE = ROOT / 'system/camera-pipeline/ai-effect/java/org/taku/camera/effect'
HARNESS = r'''
package org.taku.camera.effect;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.concurrent.*;
public class PixelProfileTest {
 static int checks;
 static void check(boolean b,String label){checks++;if(!b)throw new AssertionError(label);}
 interface Action{void run()throws Exception;}
 static void rejects(Action action,String label)throws Exception{try{action.run();throw new AssertionError(label);}catch(IllegalArgumentException|java.io.IOException expected){checks++;}}
 public static void main(String[]args)throws Exception{
  EffectBridgeProfile legacy=EffectBridgeProfile.select("");
  EffectBridgeProfile pixel=EffectBridgeProfile.select("pixel9-framework-v1");
  check(legacy.callerUid==1000&&!legacy.framework,"legacy callback identity preserved");
  check(legacy.service.endsWith("/internal/1"),"legacy service preserved");
  check(legacy.modelRotation(new Properties())==90,"legacy orientation preserved");
  check(pixel.callerUid==1047&&pixel.framework&&pixel.service.equals("media.camera"),"exact Pixel identity");
  check(pixel.runtimeRoot.equals("/data/misc/taku-camera-effect"),"Pixel uses its private misc type root");
  check(legacy.runtimeRoot.equals("/data/local/tmp/taku-camera-effect"),"legacy root is unchanged");
  check(EffectBridgeProfile.select("ranchu-v2").runtimeRoot.equals(legacy.runtimeRoot),"explicit emulator root is unchanged");
  check(EffectBridgeProfile.select(null).runtimeRoot.equals(legacy.runtimeRoot),"unset profile keeps emulator root");
  check(LutAsset.load(new Properties(),pixel)==LutAsset.warm(),"builtin warm LUT does not need a file");
  for(EffectBridgeProfile selected:List.of(legacy,pixel)){
   EffectBridgeProfile other=selected.framework?legacy:pixel;
   Properties lut=new Properties();String digest="a".repeat(64);
   lut.setProperty("lut_sha256",digest);lut.setProperty("recipe_sha256","b".repeat(64));lut.setProperty("builder_version","1");
   for(String value:List.of(other.runtimeRoot+"/lut-"+digest+".cube",selected.runtimeRoot+"/../lut-"+digest+".cube",selected.runtimeRoot+"-other/lut-"+digest+".cube")){
    lut.setProperty("lut_path",value);
    rejects(()->LutAsset.load(lut,selected),"LUT cannot cross profile root or escape by traversal/prefix");
   }
  }
  for(String value:List.of("media.camera","1047","pixel9-framework-v2","https://example.com"))
   rejects(()->EffectBridgeProfile.select(value),"untrusted endpoint or profile");
  rejects(()->pixel.modelRotation(new Properties()),"Pixel rotation must be calibrated");
  rejects(()->pixel.cameraRotations(new Properties()),"per-camera rotation map required");
  Properties cameraMap=new Properties();cameraMap.setProperty("camera_model_rotation.0","90");cameraMap.setProperty("camera_model_rotation.1","270");
  check(Arrays.equals(pixel.cameraRotations(cameraMap),new int[]{90,270}),"measured rear and front rotations stay distinct");
  for(int value:new int[]{0,90,180,270}){
   Properties p=new Properties();p.setProperty("model_rotation",String.valueOf(value));
   check(pixel.modelRotation(p)==value,"explicit quarter turns accepted");
  }
  for(String value:List.of("-90","360","45","garbage")){
   Properties p=new Properties();p.setProperty("model_rotation",value);
   rejects(()->pixel.modelRotation(p),"invalid rotation rejected");
  }
  Path root=Path.of(args[0]);Path source=root.resolve("default.properties"),target=root.resolve("config.properties");
  Path privateRoot=root.resolve("private-root");EffectConfigBootstrap.ensurePrivateDirectory(privateRoot);
  check(Files.getPosixFilePermissions(privateRoot).equals(PosixFilePermissions.fromString("rwx------")),"named root is mode0700");
  Files.writeString(privateRoot.resolve("preserved"),"existing-data");EffectConfigBootstrap.ensurePrivateDirectory(privateRoot);
  check(Files.readString(privateRoot.resolve("preserved")).equals("existing-data"),"existing private tree preserved");
  Files.setPosixFilePermissions(privateRoot,PosixFilePermissions.fromString("rwxr-xr-x"));
  rejects(()->EffectConfigBootstrap.ensurePrivateDirectory(privateRoot),"unsafe existing root is refused, not chmodded");
  Path rootLink=root.resolve("root-link");Files.createSymbolicLink(rootLink,privateRoot);
  rejects(()->EffectConfigBootstrap.ensurePrivateDirectory(rootLink),"named root symlink rejected");
  Files.writeString(source,"mode=lut\nmodel_rotation=270\ncamera_model_rotation.0=90\ncamera_model_rotation.1=270\nintensity=0\n");
  check(EffectConfigBootstrap.ensure(source,target,pixel),"first bootstrap publishes");
  check(Files.readString(target).equals(Files.readString(source)),"complete exact bytes");
  check(Files.getPosixFilePermissions(target).equals(PosixFilePermissions.fromString("rw-------")),"private mode0600");
  Files.writeString(source,"model_rotation=90\ncamera_model_rotation.0=90\ncamera_model_rotation.1=270\n");
  String original=Files.readString(target);
  check(!EffectConfigBootstrap.ensure(source,target,pixel),"existing config is not replaced");
  check(Files.readString(target).equals(original),"preserves exact existing configuration");
  check(!EffectConfigBootstrap.ensure(source,root.resolve("legacy.properties"),legacy),"legacy never bootstraps");
  Path malformed=root.resolve("invalid.properties");Files.writeString(malformed,"mode=lut\n");
  Path rejected=root.resolve("rejected.properties");
  rejects(()->EffectConfigBootstrap.ensure(malformed,rejected,pixel),"missing calibration rejected before write");
  check(!Files.exists(rejected),"invalid bootstrap creates no target");
  Path link=root.resolve("link.properties");Files.createSymbolicLink(link,target);
  rejects(()->EffectConfigBootstrap.ensure(source,link,pixel),"target symlink rejected");
  Path sourceLink=root.resolve("source-link");Files.createSymbolicLink(sourceLink,source);
  rejects(()->EffectConfigBootstrap.ensure(sourceLink,rejected,pixel),"source symlink rejected");
  Path parentLink=root.resolve("parent-link");Files.createSymbolicLink(parentLink,root);
  rejects(()->EffectConfigBootstrap.ensure(source,parentLink.resolve("new.properties"),pixel),"parent symlink rejected");
  Path huge=root.resolve("huge");Files.writeString(huge,"x".repeat(65537));
  rejects(()->EffectConfigBootstrap.ensure(huge,rejected,pixel),"oversized default rejected");
  Path concurrent=root.resolve("concurrent.properties");
  ExecutorService workers=Executors.newFixedThreadPool(2);CountDownLatch start=new CountDownLatch(1);
  List<Future<Boolean>> attempts=new ArrayList<>();
  for(int i=0;i<2;i++)attempts.add(workers.submit(()->{start.await();try{return EffectConfigBootstrap.ensure(source,concurrent,pixel);}catch(FileAlreadyExistsException race){return false;}}));
  start.countDown();int created=0;for(Future<Boolean> attempt:attempts)if(attempt.get(5,TimeUnit.SECONDS))created++;
  workers.shutdownNow();check(created==1,"one concurrent writer publishes");
  check(Files.readString(concurrent).equals(Files.readString(source)),"concurrent output is complete");
  try(var paths=Files.list(root)){check(paths.noneMatch(p->p.getFileName().toString().startsWith(".config-bootstrap-")),"only own temporary files cleaned");}
  System.out.println("Pixel Java profile/bootstrap: "+checks+" checks passed; no Android/camera/network");
 }
}
'''

def main():
    java_home = os.environ.get('JAVA_HOME')
    javac = str(Path(java_home) / 'bin/javac') if java_home else shutil.which('javac')
    java = str(Path(java_home) / 'bin/java') if java_home else shutil.which('java')
    with tempfile.TemporaryDirectory(prefix='taku-pixel-profile-') as temp:
        folder = Path(temp)
        harness = folder / 'PixelProfileTest.java'
        harness.write_text(HARNESS)
        subprocess.run([javac, '--release', '17', '-d', str(folder), str(harness),
                        str(SOURCE / 'EffectBridgeProfile.java'), str(SOURCE / 'EffectConfigBootstrap.java'),
                        str(SOURCE / 'LutAsset.java'), str(SOURCE / 'WarmLut.java'),
                        str(ROOT / 'system/camera-pipeline/lut/java/org/taku/camera/lut/CubeLut.java')], check=True)
        data = folder / 'data'
        data.mkdir()
        subprocess.run([java, '-cp', str(folder), 'org.taku.camera.effect.PixelProfileTest', str(data)], check=True)

if __name__ == '__main__':
    main()
