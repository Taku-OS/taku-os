// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Original Taku film v1. All assets are resolved and hash checked before publication. */
public final class FilmPreset {
    public static final String CONFIG_KEY = "film_preset";
    public static final int MAX_JSON_BYTES = 65536;
    public final String canonicalJson, sha256, id, title, category;
    public final RecipeLut.Result recipe;
    public final double grainAmount, vignette, chromaticAberration, softFocus, sharpen;
    public final int grainSize;
    public final String frameStyle, dateFormat;
    public final boolean dateEnabled;
    public final int utcOffsetMinutes;
    private final Layer[] layers;
    final int[] texturePixels, layerBlends, layerOpacities, layerSeeds;
    final int frame;

    public static final class Layer {
        public final String assetId, sha256, blend, seedPolicy;
        public final double opacity;
        private Layer(String assetId, String sha256, double opacity, String blend, String seedPolicy) {
            this.assetId=assetId; this.sha256=sha256; this.opacity=opacity;
            this.blend=blend; this.seedPolicy=seedPolicy;
        }
        String json() {
            return "{\"assetId\":"+RecipeLut.quote(assetId)+",\"sha256\":"+RecipeLut.quote(sha256)
                +",\"opacity\":"+decimal(opacity)+",\"blend\":"+RecipeLut.quote(blend)
                +",\"seedPolicy\":"+RecipeLut.quote(seedPolicy)+"}";
        }
    }

    private FilmPreset(Map<String,Object> root, RecipeLut.Result admittedRecipe) {
        keys(root,"preset","presetVersion","id","title","category","recipe","spatial","layers","frame","dateStamp");
        number(root.get("presetVersion"),"presetVersion",1,1);
        id=text(root.get("id"),"id",64);
        if (!id.matches("[a-z0-9][a-z0-9.-]{0,63}")) throw bad("id must be a bounded identifier");
        title=text(root.get("title"),"title",80);
        category=text(root.get("category"),"category",40);
        if (!category.matches("[a-z0-9][a-z0-9-]{0,39}")) throw bad("category must be a bounded identifier");
        String recipeJson=json(object(root.get("recipe"),"recipe"));
        // Parsing above still rejects duplicate keys, and every preset field is
        // validated below. Only an exactly canonical embedded recipe can reuse
        // this caller's validated result. A fresh cube uses its private validated
        // samples, independent of the admitted cube's exposed engine array.
        // All other text goes
        // through the original strict compiler, including unknown recipe fields.
        recipe=admittedRecipe!=null&&recipeJson.equals(admittedRecipe.canonicalJson)
                ?admittedRecipe.copyValidatedForReuse():RecipeLut.compile(recipeJson);
        Map<String,Object> spatial=optional(root,"spatial");
        keys(spatial,"spatial","grainAmount","grainSize","vignette","chromaticAberration","softFocus","sharpen");
        grainAmount=optionalNumber(spatial,"grainAmount",0,0,.12);
        grainSize=integer(spatial.getOrDefault("grainSize",BigDecimal.ONE),"grainSize",1,8);
        vignette=optionalNumber(spatial,"vignette",0,0,.85);
        chromaticAberration=optionalNumber(spatial,"chromaticAberration",0,0,.02);
        softFocus=optionalNumber(spatial,"softFocus",0,0,1);
        sharpen=optionalNumber(spatial,"sharpen",0,0,1);
        Object list=root.getOrDefault("layers",Collections.emptyList());
        if (!(list instanceof List<?>)) throw bad("layers must be an array");
        List<?> items=(List<?>)list;
        if (items.size()>4) throw bad("At most four texture layers are supported");
        layers=new Layer[items.size()];
        texturePixels=new int[items.size()*128*128];
        layerBlends=new int[items.size()]; layerOpacities=new int[items.size()]; layerSeeds=new int[items.size()];
        for(int i=0;i<items.size();i++) {
            Map<String,Object> value=object(items.get(i),"layers["+i+"]");
            keys(value,"layer","assetId","sha256","opacity","blend","seedPolicy");
            String assetId=text(value.get("assetId"),"assetId",64);
            FilmAssets.Asset asset=FilmAssets.get(assetId);
            if(asset==null) throw bad("Unknown builtin asset: "+assetId);
            String hash=text(value.get("sha256"),"sha256",64);
            if(!hash.matches("[a-f0-9]{64}")||!hash.equals(asset.sha256)) throw bad("Asset hash mismatch: "+assetId);
            String blend=text(value.getOrDefault("blend","screen"),"blend",16);
            int mode=Arrays.asList("screen","multiply","overlay","soft-light").indexOf(blend);
            if(mode<0) throw bad("Unsupported layer blend");
            String seed=text(value.getOrDefault("seedPolicy","fixed"),"seedPolicy",24);
            if(!seed.equals("fixed")&&!seed.equals("timestamp-bucket")) throw bad("Unsupported seedPolicy");
            double opacity=optionalNumber(value,"opacity",1,0,1);
            if(asset.width!=128||asset.height!=128||asset.pixels.length!=128*128)
                throw bad("Builtin texture dimensions must be 128x128");
            layers[i]=new Layer(assetId,hash,opacity,blend,seed);
            System.arraycopy(asset.pixels,0,texturePixels,i*128*128,128*128);
            layerBlends[i]=mode; layerOpacities[i]=(int)Math.round(opacity*65536);
            layerSeeds[i]=seed.equals("fixed")?0:1;
        }
        Map<String,Object> frameValue=optional(root,"frame"); keys(frameValue,"frame","style");
        frameStyle=text(frameValue.getOrDefault("style","none"),"frame.style",12);
        frame=Arrays.asList("none","film","polaroid","ripped","white").indexOf(frameStyle);
        if(frame<0) throw bad("Unsupported frame style");
        Map<String,Object> date=optional(root,"dateStamp"); keys(date,"dateStamp","enabled","format","utcOffsetMinutes");
        Object enabled=date.getOrDefault("enabled",Boolean.FALSE);
        if(!(enabled instanceof Boolean)) throw bad("dateStamp.enabled must be boolean");
        dateEnabled=(Boolean)enabled;
        dateFormat=text(date.getOrDefault("format","yy.mm.dd"),"dateStamp.format",8);
        if(!dateFormat.equals("yy.mm.dd")) throw bad("Unsupported date format");
        utcOffsetMinutes=integer(date.getOrDefault("utcOffsetMinutes",BigDecimal.ZERO),"utcOffsetMinutes",-840,840);
        StringBuilder out=new StringBuilder("{\"presetVersion\":1,\"id\":").append(RecipeLut.quote(id))
            .append(",\"title\":").append(RecipeLut.quote(title)).append(",\"category\":").append(RecipeLut.quote(category))
            .append(",\"recipe\":").append(recipe.canonicalJson).append(",\"spatial\":{\"grainAmount\":").append(decimal(grainAmount))
            .append(",\"grainSize\":").append(grainSize).append(",\"vignette\":").append(decimal(vignette))
            .append(",\"chromaticAberration\":").append(decimal(chromaticAberration)).append(",\"softFocus\":").append(decimal(softFocus))
            .append(",\"sharpen\":").append(decimal(sharpen)).append("},\"layers\":[");
        for(int i=0;i<layers.length;i++) { if(i>0)out.append(',');out.append(layers[i].json()); }
        canonicalJson=out.append("],\"frame\":{\"style\":").append(RecipeLut.quote(frameStyle))
            .append("},\"dateStamp\":{\"enabled\":").append(dateEnabled).append(",\"format\":\"yy.mm.dd\",\"utcOffsetMinutes\":")
            .append(utcOffsetMinutes).append("}}").toString();
        sha256=RecipeLut.sha256(canonicalJson.getBytes(StandardCharsets.UTF_8));
    }
    public static FilmPreset parse(String json) {
        return parse(json,null);
    }
    /** Validated computation hint. Exact canonical matches use a fresh cube from
     * private builder samples, even if the admitted cube's engine array changed.
     * No cross-request cache or trust in caller-provided JSON is established. */
    public static FilmPreset parse(String json, RecipeLut.Result admittedRecipe) {
        if(json==null||json.length()>MAX_JSON_BYTES||json.getBytes(StandardCharsets.UTF_8).length>MAX_JSON_BYTES)
            throw bad("Film preset must be at most 65536 UTF-8 bytes");
        return new FilmPreset(object(new RecipeLut.Json(json).parse(),"preset"),admittedRecipe);
    }
    public static FilmPreset from(Properties values) {
        return from(values,null);
    }
    /** Same safe computation-hint contract as {@link #parse(String, RecipeLut.Result)}. */
    public static FilmPreset from(Properties values, RecipeLut.Result admittedRecipe) {
        if(values==null) throw bad("Configuration required");
        String value=values.getProperty(CONFIG_KEY); return value==null?null:parse(value,admittedRecipe);
    }
    public Layer[] layers() { return layers.clone(); }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> object(Object value,String path) {
        if(!(value instanceof Map<?,?>)) throw bad(path+" must be an object");return (Map<String,Object>)value;
    }
    private static Map<String,Object> optional(Map<String,Object> value,String key) {
        return value.containsKey(key)?object(value.get(key),key):new LinkedHashMap<>();
    }
    private static void keys(Map<String,Object> value,String path,String...allowed) {
        for(String key:value.keySet())if(!Arrays.asList(allowed).contains(key))throw bad("Unknown field: "+path+"."+key);
    }
    private static String text(Object value,String name,int limit) {
        if(!(value instanceof String))throw bad(name+" must be a string");String s=(String)value;
        if(s.isEmpty()||s.length()>limit||s.chars().anyMatch(c->c<32||c==127))throw bad("Invalid "+name);return s;
    }
    private static double optionalNumber(Map<String,Object> value,String key,double fallback,double min,double max) {
        return value.containsKey(key)?number(value.get(key),key,min,max):fallback;
    }
    private static double number(Object value,String name,double min,double max) {
        if(!(value instanceof BigDecimal))throw bad(name+" must be a JSON number");BigDecimal n=(BigDecimal)value;double d=n.doubleValue();
        if(!Double.isFinite(d)||n.compareTo(BigDecimal.valueOf(min))<0||n.compareTo(BigDecimal.valueOf(max))>0||d==0&&n.signum()!=0)
            throw bad(name+" outside finite range "+min+".."+max);return d==0?0:d;
    }
    private static int integer(Object value,String name,int min,int max) {
        double n=number(value,name,min,max);if(n!=Math.rint(n))throw bad(name+" must be integer");return (int)n;
    }
    private static String decimal(double d) { return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString(); }
    private static String json(Object value) {
        if(value instanceof Map<?,?>) {StringBuilder out=new StringBuilder("{");boolean first=true;
            for(Map.Entry<?,?> entry:((Map<?,?>)value).entrySet()) {if(!first)out.append(',');first=false;
                out.append(RecipeLut.quote((String)entry.getKey())).append(':').append(json(entry.getValue()));}return out.append('}').toString();}
        if(value instanceof List<?>) {StringBuilder out=new StringBuilder("[");boolean first=true;
            for(Object item:(List<?>)value) {if(!first)out.append(',');first=false;out.append(json(item));}return out.append(']').toString();}
        if(value instanceof String)return RecipeLut.quote((String)value);
        return String.valueOf(value);
    }
    private static IllegalArgumentException bad(String message) { return new IllegalArgumentException(message); }
}
