#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Run the production Vela compositor on a host JVM; no Android or ADB use.

Asymmetric fixtures pin sensor-to-upright direction, GL texture center sampling,
and pixel behavior. They do not claim that a model can segment a real person.
"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parents[1]
ROOT = HERE.parents[2]
SOURCE = HERE / 'java/org/taku/camera/effect/PortraitCompositor.java'


def java_home():
    candidates = [os.environ.get('JAVA_HOME'), '/opt/homebrew/opt/openjdk@21',
                  '/opt/homebrew/opt/openjdk', '/opt/homebrew/opt/openjdk@23']
    for candidate in candidates:
        if candidate and (Path(candidate) / 'bin/javac').is_file():
            return Path(candidate)
    executable = shutil.which('javac')
    if executable:
        return Path(executable).resolve().parent.parent
    raise RuntimeError('A JDK is required for the actual production compositor test')


HARNESS = r'''
package org.taku.camera.effect;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.lang.reflect.Array;
import java.lang.reflect.Field;

public final class VelaCompositorTest {
    static int planCases;
    static long comparedPixels;
    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static void near(float actual, float expected, float tolerance, String message) {
        if (!Float.isFinite(actual) || Math.abs(actual - expected) > tolerance)
            throw new AssertionError(message + ": actual=" + actual + "; expected=" + expected);
    }
    static void invalid(Runnable operation, String message) {
        try { operation.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError(message + ": accepted invalid arguments");
    }
    static void pixels(int[] actual, int[] expected, String message) {
        check(actual.length==expected.length,message+": different array lengths");
        for(int i=0;i<actual.length;i++) if(actual[i]!=expected[i])
            throw new AssertionError(message+": pixel="+i+" actual="+Integer.toHexString(actual[i])+
                " expected="+Integer.toHexString(expected[i]));
    }
    static void sampleDirection(float[] mask, int width, int height, int rotation, float[] expected) {
        for (int y=0; y<height; y++) for (int x=0; x<width; x++) {
            float actual=PortraitCompositor.sampleMask(mask,2,3,x,y,width,height,rotation);
            near(actual,expected[y*width+x],1.01f/255f,"sensor direction " + rotation + ": " + x + "," + y);
        }
    }
    static void transferCurve() {
        near(PortraitCompositor.smoothstep(-1f),0f,0f,"negative confidence is background");
        near(PortraitCompositor.smoothstep(.25f),0f,0f,"low endpoint");
        near(PortraitCompositor.smoothstep(.525f),.5f,.00001f,"transition midpoint");
        near(PortraitCompositor.smoothstep(.8f),1f,0f,"high endpoint");
        near(PortraitCompositor.smoothstep(2f),1f,0f,"high confidence is foreground");
        int middle=PortraitCompositor.confidenceByte(.5f) & 255;
        check(middle==127,"Vela floors the 8-bit mask rather than rounding");
        check((PortraitCompositor.confidenceByte(Float.NaN)&255)==0,"NaN cannot create foreground");
        check((PortraitCompositor.confidenceByte(-1f)&255)==0,"negative mask clamp");
        check((PortraitCompositor.confidenceByte(2f)&255)==255,"positive mask clamp");
    }
    static void directionAndTextureCenters() {
        // Asymmetric upright mask: rows 0,.2 / .4,.6 / .8,1. Pixel-center
        // rotations have hard-coded expected positions, exposing mirrored axes.
        float[] mask={0f,.2f,.4f,.6f,.8f,1f};
        sampleDirection(mask,2,3,0,new float[]{0f,.2f,.4f,.6f,.8f,1f});
        sampleDirection(mask,3,2,90,new float[]{.2f,.6f,1f,0f,.4f,.8f});
        sampleDirection(mask,2,3,180,new float[]{1f,.8f,.6f,.4f,.2f,0f});
        sampleDirection(mask,3,2,270,new float[]{.8f,.4f,0f,1f,.6f,.2f});
        float[] checker={0f,1f,1f,0f};
        near(PortraitCompositor.sampleMask(checker,2,2,0,0,1,1,0),.5f,.00001f,
             "GL_LINEAR averages four texels at image center");
        near(PortraitCompositor.sampleMask(new float[]{.5f},1,1,0,0,9,7,0),127f/255f,.00001f,
             "GL_CLAMP_TO_EDGE retains a constant one-texel mask");
        invalid(()->PortraitCompositor.sampleMask(mask,2,3,0,0,2,3,45),"unsupported rotation");
        invalid(()->PortraitCompositor.sampleMask(new float[5],2,3,0,0,2,3,0),"truncated mask");
        invalid(()->PortraitCompositor.sampleMask(mask,2,3,-1,0,2,3,0),"negative pixel index");
        invalid(()->PortraitCompositor.sampleMask(mask,2,3,0,3,2,3,0),"pixel outside height");
    }
    static void productionFastPathDirection() {
        float[] mask={1f,0f,0f,1f,0f,0f};
        byte[] quantized=new byte[6]; PortraitCompositor.quantizeMask(mask,quantized);
        int[][] visible={{1,0,0,1,0,0},{0,1,0,1,0,0},{0,0,1,0,0,1},{0,0,1,0,1,0}};
        for(int step=0;step<4;step++) {
            int rotation=step*90, width=step%2==0?2:3, height=step%2==0?3:2;
            int[] source=new int[6], expected=new int[6], direct=new int[6], fast=new int[6];
            Arrays.fill(source,0xffebe6da);
            for(int i=0;i<6;i++) expected[i]=visible[step][i]==1?0xffebe6da:0xff16d68c;
            PortraitCompositor.composite(source,null,0xff16d68c,width,height,mask,2,3,rotation,direct);
            PortraitCompositor.compositeQuantized(source,null,0xff16d68c,width,height,quantized,2,3,rotation,true,fast);
            pixels(fast,expected,"actual production byte-mask rotation " + rotation);
            pixels(direct,expected,"float convenience path agrees with the pinned orientation " + rotation);
        }
        // Cover interpolation between quantized pixels in the fast path too,
        // with a resized output, an image background, and an opaque fallback.
        float[] probabilities={.02f,.96f,.37f,.81f,.64f,Float.NaN};
        PortraitCompositor.quantizeMask(probabilities,quantized);
        int[] source=new int[35], background=new int[35], direct=new int[35], fast=new int[35];
        for(int i=0;i<35;i++) { source[i]=0x00112233+i*31; background[i]=0x00cc6622-i*29; }
        for(int rotation:new int[]{0,90,180,270}) {
            PortraitCompositor.composite(source,background,0xff16d68c,7,5,probabilities,2,3,rotation,direct);
            PortraitCompositor.compositeQuantized(source,background,0xff16d68c,7,5,quantized,2,3,rotation,true,fast);
            pixels(fast,direct,"resized production fast path agrees at rotation " + rotation);
        }
        PortraitCompositor.compositeQuantized(source,background,0xff16d68c,7,5,quantized,2,3,90,false,fast);
        for(int i=0;i<35;i++) check(fast[i]==(source[i]|0xff000000),"fast no-person fallback " + i);
    }
    static void personGateThreshold() {
        float[] mask=new float[100]; mask[0]=.65f;
        check(!PortraitCompositor.analyzeMask(mask,10,10).personPresent,"exact .65 does not meet strict person confidence");
        mask[0]=.65001f;
        PortraitCompositor.Stats stats=PortraitCompositor.analyzeMask(mask,10,10);
        check(stats.personPresent,"exactly one percent high-confidence pixels qualifies");
        near(stats.personRatio,.01f,0f,"person metric threshold");
        float[] larger=new float[101]; larger[0]=1f;
        check(!PortraitCompositor.analyzeMask(larger,101,1).personPresent,"less than one percent stays original");
    }
    static Object[] axisArrays(PortraitCompositor.SamplingPlan plan) throws Exception {
        List<Object> arrays=new ArrayList<>();
        int elements=0;
        for(String axisName:new String[]{"horizontal","vertical"}) {
            Field axisField=plan.getClass().getDeclaredField(axisName); axisField.setAccessible(true);
            Object axis=axisField.get(plan);
            int extent=axisName.equals("horizontal")?plan.width:plan.height;
            for(Field field:axis.getClass().getDeclaredFields()) {
                if(!field.getType().isArray()) continue;
                field.setAccessible(true); Object array=field.get(axis);
                check(Array.getLength(array)==extent,"sampling cache stores only one raw-axis extent");
                elements+=Array.getLength(array); arrays.add(array);
            }
        }
        check(arrays.size()==6 && elements==3*(plan.width+plan.height),
              "geometry storage is two index/weight axes, not a full-frame allocation");
        return arrays.toArray();
    }
    static void comparePlan(int width,int height,int mw,int mh,int rotation,int variants,Random random) throws Exception {
        PortraitCompositor.SamplingPlan plan=new PortraitCompositor.SamplingPlan(width,height,mw,mh,rotation);
        check(plan.matches(width,height,mw,mh,rotation),"same geometry matches cached plan");
        check(!plan.matches(width+1,height,mw,mh,rotation) && !plan.matches(width,height+1,mw,mh,rotation)
            && !plan.matches(width,height,mw+1,mh,rotation) && !plan.matches(width,height,mw,mh+1,rotation)
            && !plan.matches(width,height,mw,mh,(rotation+90)%360),"every geometry component participates in cache identity");
        Object[] identities=axisArrays(plan);
        int count=width*height;
        int[] source=new int[count],background=new int[count],scalar=new int[count],planned=new int[count];
        byte[] mask=new byte[mw*mh];
        for(int variant=0;variant<variants;variant++) {
            for(int i=0;i<count;i++) { source[i]=random.nextInt(); background[i]=random.nextInt(); }
            random.nextBytes(mask); mask[0]=0; mask[mask.length-1]=(byte)255;
            int[] back=variant%2==0?null:background;
            boolean person=variant!=2;
            PortraitCompositor.compositeQuantized(source,back,0xff16d68c,width,height,mask,mw,mh,rotation,person,scalar);
            PortraitCompositor.compositeQuantized(source,back,0xff16d68c,mask,plan,person,planned);
            pixels(planned,scalar,"cached/scalar exact RGB agreement "+width+"x"+height+" mask="+mw+"x"+mh+" rotation="+rotation+" variant="+variant);
            Object[] after=axisArrays(plan);
            for(int i=0;i<identities.length;i++) check(after[i]==identities[i],"fresh frame/mask/background do not replace cached geometry arrays");
            planCases++; comparedPixels+=count;
        }
    }
    static void samplingPlanMatchesScalar() throws Exception {
        Random random=new Random(0x56454c41L);
        int[][] shapes={{1,1},{1,7},{7,1},{2,3},{7,5},{8,7},{63,47}};
        int[][] masks={{1,1},{1,3},{3,1},{2,3},{7,5},{16,16}};
        for(int[] shape:shapes) for(int[] mask:masks) for(int rotation:new int[]{0,90,180,270})
            comparePlan(shape[0],shape[1],mask[0],mask[1],rotation,3,random);
        for(int[] shape:new int[][]{{640,480},{480,640},{1280,720}})
            for(int rotation:new int[]{0,90,180,270}) comparePlan(shape[0],shape[1],128,128,rotation,3,random);
        invalid(()->new PortraitCompositor.SamplingPlan(0,1,2,3,0),"zero raw width");
        invalid(()->new PortraitCompositor.SamplingPlan(2,3,-1,3,0),"negative mask width");
        invalid(()->new PortraitCompositor.SamplingPlan(2,3,2,3,45),"invalid plan rotation");
        invalid(()->PortraitCompositor.compositeQuantized(new int[6],null,0xff16d68c,new byte[6],null,true,new int[6]),"null sampling plan");
        PortraitCompositor.SamplingPlan plan=new PortraitCompositor.SamplingPlan(2,3,2,3,0);
        for(int rotation:new int[]{0,90,180,270}) for(int endpoint:new int[]{0,255}) {
            PortraitCompositor.SamplingPlan endPlan=new PortraitCompositor.SamplingPlan(2,3,2,3,rotation);
            int[] source={0,0x00112233,0x7f445566,0xffffffff,0xff000000,0x12abcdef};
            int[] background={0x12776655,0x7fffffff,0x12000000,0x00123456,0xffccbbaa,0x88776655};
            byte[] mask=new byte[6]; Arrays.fill(mask,(byte)endpoint);
            int[] result=new int[6];
            PortraitCompositor.compositeQuantized(source,background,0xff16d68c,mask,endPlan,true,result);
            for(int i=0;i<6;i++) check(result[i]==((endpoint==0?background[i]:source[i])|0xff000000),
                "alpha endpoint bypass preserves exact RGB and forces opaque output");
        }
        invalid(()->PortraitCompositor.compositeQuantized(new int[6],null,0xff16d68c,new byte[5],plan,true,new int[6]),"cached path truncated mask");
        invalid(()->PortraitCompositor.compositeQuantized(new int[5],null,0xff16d68c,new byte[6],plan,true,new int[6]),"cached path truncated source");
        invalid(()->PortraitCompositor.compositeQuantized(new int[6],new int[5],0xff16d68c,new byte[6],plan,true,new int[6]),"cached path truncated background");
        invalid(()->PortraitCompositor.compositeQuantized(new int[6],null,0xff16d68c,new byte[6],plan,true,new int[5]),"cached path truncated output");
    }
    static void actualPixelComposition() {
        int green=0xff16d68c, original=0x10203040;
        int[] source={original,original,original,original};
        int[] output=new int[4];
        PortraitCompositor.Stats stats=PortraitCompositor.composite(source,null,green,4,1,
            new float[]{1f,.25f,.525f,.8f},4,1,0,output);
        check(stats.personPresent,"high-confidence foreground makes this a person fixture");
        check(output[0]==0xff203040 && output[3]==0xff203040,"opaque foreground preserves source RGB");
        check(output[1]==green,"background reproduces exact requested #16D68C");
        int red=(output[2]>>>16)&255, g=(output[2]>>>8)&255, blue=output[2]&255;
        // At the quantized midpoint a~.49064, so this source/green pair gives
        // approximately (27,133,103), rather than raw-confidence alpha.
        check(Math.abs(red-27)<=1 && Math.abs(g-133)<=1 && Math.abs(blue-103)<=1,
              "new alpha curve is used in actual output: " + Integer.toHexString(output[2]));
        near(stats.foregroundRatio,.75f,.00001f,"foreground metric remains raw >.5 fraction");
        near(stats.backgroundRatio,.25f,.00001f,"background metric complements foreground");
        int[] image={0x00334455,0x00667788,0x0099aabb,0x00ccddee};
        PortraitCompositor.composite(source,image,green,4,1,new float[]{1f,0f,1f,0f},4,1,0,output);
        pixels(output,new int[]{0xff203040,0xff667788,0xff203040,0xffccddee},
               "image background uses the same matte and opaque output");
        stats=PortraitCompositor.composite(source,null,green,4,1,new float[]{.5f,.5f,.5f,.5f},4,1,0,output);
        check(!stats.personPresent,"weak mask cannot trigger background replacement");
        pixels(output,new int[]{0xff203040,0xff203040,0xff203040,0xff203040},
               "no-person fallback preserves current raw RGB");
        stats=PortraitCompositor.composite(source,null,green,4,1,new float[]{Float.NaN,0f,0f,0f},4,1,0,output);
        check(!stats.personPresent,"nonfinite confidence cannot turn fallback into effect");
        pixels(output,new int[]{0xff203040,0xff203040,0xff203040,0xff203040},"NaN fallback");
        invalid(()->PortraitCompositor.composite(new int[3],null,green,4,1,new float[4],4,1,0,new int[4]),
                "short source cannot be sampled");
        invalid(()->PortraitCompositor.composite(source,new int[3],green,4,1,new float[4],4,1,0,new int[4]),
                "short background cannot be sampled");
        invalid(()->PortraitCompositor.composite(source,null,green,4,1,new float[4],4,1,0,new int[3]),
                "short output cannot be written");
    }
    public static void main(String[] args) throws Exception {
        transferCurve(); directionAndTextureCenters(); productionFastPathDirection();
        personGateThreshold(); actualPixelComposition(); samplingPlanMatchesScalar();
        System.out.println("PASS actual production Vela compositor: alpha, rotations, pixel centers, fallback, bounded/reused plan arrays; exact scalar comparisons="+planCases+", pixels="+comparedPixels);
    }
}
'''


class VelaCompositorTests(unittest.TestCase):
    def test_production_math_direction_and_pixels(self):
        self.assertTrue(SOURCE.is_file(), 'Production PortraitCompositor.java is required')
        java = java_home()
        output = ROOT / 'out/camera-pipeline-p0/ai-effect/vela-host-tests'
        output.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=output) as temporary:
            work = Path(temporary)
            harness = work / 'VelaCompositorTest.java'
            harness.write_text(HARNESS)
            subprocess.run([str(java / 'bin/javac'), '--release', '17', '-Xlint:all',
                            '-d', str(work), str(SOURCE), str(harness)], check=True)
            subprocess.run([str(java / 'bin/java'), '-Xmx128m', '-cp', str(work),
                            'org.taku.camera.effect.VelaCompositorTest'], check=True)


if __name__ == '__main__':
    unittest.main()
