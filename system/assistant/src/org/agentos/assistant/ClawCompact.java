package org.agentos.assistant;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A stdin/stdout filter for the single-primitive, 3-map, self-contained Rodin Raw PBR profile.
 * No filesystem paths, network, shared process, service access, or user IDs. Retain source files.
 * Preserves every indexed POSITION float bit, triangle and winding. Large GLBs only: partition
 * consecutive triangles into 16-bit index batches, normalized signed BYTE normals and ushort UVs.
 */
public final class ClawCompact {
    private static final int MiB = 1 << 20, LIMIT = 15 * MiB;
    private static final int GLB = 0x46546c67, JSON = 0x4e4f534a, BIN = 0x004e4942;
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;
    private final ByteBuffer out = ByteBuffer.allocate(LIMIT).order(LE);
    private ByteBuffer in;
    private final int[] start = new int[7], length = new int[7];
    private int vertices, count, indexWidth;
    private final JSONArray views = new JSONArray(), accessors = new JSONArray(), primitives = new JSONArray();
    private JSONObject doc;

    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException("UNSUPPORTED_GLB");
    }

    private void read(DataInputStream stream) throws Exception {
        byte[] header = new byte[20];
        stream.readFully(header);
        ByteBuffer h = ByteBuffer.wrap(header).order(LE);
        require(h.getInt()==GLB && h.getInt()==2);
        int total=h.getInt(), json=h.getInt();
        require(h.getInt()==JSON && total<=48*MiB && json>0 && json<=65536 && total>json+28
                && (total&3)==0 && (json&3)==0);
        byte[] text = new byte[json];
        stream.readFully(text);
        String schema = new String(text,StandardCharsets.UTF_8);
        require(schema.indexOf('\\')<0 && !schema.contains("\"uri\"") && !schema.contains("\"extensions\"")
                && !schema.contains("\"sparse\"") && !schema.contains("\"byteStride\""));
        doc = new JSONObject(schema);
        int bytes=total-json-28;
        require(Integer.reverseBytes(stream.readInt())==bytes && Integer.reverseBytes(stream.readInt())==BIN);
        require("2.0".equals(doc.getJSONObject("asset").getString("version"))
                && !doc.has("extensionsUsed") && !doc.has("extensionsRequired")
                && !doc.has("animations") && !doc.has("skins") && !doc.has("morphTargets")
                && doc.getJSONArray("nodes").length()==1 && doc.getJSONArray("nodes").getJSONObject(0).getInt("mesh")==0
                && doc.getJSONArray("buffers").length()==1
                && doc.getJSONArray("buffers").getJSONObject(0).getInt("byteLength")==bytes);
        JSONArray meshes=doc.getJSONArray("meshes");
        require(meshes.length()==1 && meshes.getJSONObject(0).getJSONArray("primitives").length()==1);
        JSONObject prim=meshes.getJSONObject(0).getJSONArray("primitives").getJSONObject(0);
        JSONObject attributes=prim.getJSONObject("attributes");
        require(prim.getInt("indices")==3 && prim.getInt("material")==0 && prim.optInt("mode",4)==4
                && !prim.has("targets") && attributes.length()==3 && attributes.getInt("POSITION")==0
                && attributes.getInt("NORMAL")==1 && attributes.getInt("TEXCOORD_0")==2);
        JSONArray texture=doc.getJSONArray("textures"), images=doc.getJSONArray("images");
        require(images.length()==3 && texture.length()==3 && doc.getJSONArray("materials").length()==1);
        JSONObject material=doc.getJSONArray("materials").getJSONObject(0);
        JSONObject pbr=material.getJSONObject("pbrMetallicRoughness");
        require(material.getJSONObject("normalTexture").getInt("index")==0
                && pbr.getJSONObject("baseColorTexture").getInt("index")==1
                && pbr.getJSONObject("metallicRoughnessTexture").getInt("index")==2);
        for (int i=0;i<3;i++) {
            require(texture.getJSONObject(i).getInt("source")==i && images.getJSONObject(i).getInt("bufferView")==i+4
                    && "image/png".equals(images.getJSONObject(i).getString("mimeType")));
        }
        JSONArray parts=doc.getJSONArray("bufferViews"), acc=doc.getJSONArray("accessors");
        require(parts.length()==7 && acc.length()==4);
        vertices=acc.getJSONObject(0).getInt("count");
        count=acc.getJSONObject(3).getInt("count");
        require(vertices>0 && vertices<=650000 && count>0 && count<=2100000 && count%3==0);
        int component=acc.getJSONObject(3).getInt("componentType");
        require(component==5123 || component==5125);
        indexWidth=component==5123 ? 2 : 4;
        String[] type={"VEC3","VEC3","VEC2","SCALAR"};
        int[] size={vertices*12,vertices*12,vertices*8,count*indexWidth};
        int offset=0;
        for (int i=0;i<7;i++) {
            JSONObject part=parts.getJSONObject(i);
            start[i]=part.optInt("byteOffset",0); length[i]=part.getInt("byteLength");
            require(part.getInt("buffer")==0 && start[i]==offset && length[i]>0 && length[i]<=bytes-offset);
            offset=(offset+length[i]+3)&~3;
            if (i<4) {
                JSONObject a=acc.getJSONObject(i);
                require(a.getInt("bufferView")==i && a.optInt("byteOffset",0)==0 && !a.has("normalized")
                        && a.getInt("count")== (i==3 ? count : vertices) && type[i].equals(a.getString("type"))
                        && a.getInt("componentType")== (i==3 ? component : 5126) && length[i]==size[i]);
            }
        }
        require(bytes==offset);
        in=ByteBuffer.allocate(bytes).order(LE);
        stream.readFully(in.array());
        require(stream.read()==-1);
    }

    private int index(int i) {
        int n=indexWidth==2 ? in.getShort(start[3]+2*i)&65535 : in.getInt(start[3]+4*i);
        require(n>=0 && n<vertices);
        return n;
    }

    private void pad() { while ((out.position()&3)!=0) out.put((byte)0); }

    private int view(int from, int usage) throws Exception {
        JSONObject obj=new JSONObject().put("buffer",0).put("byteOffset",from).put("byteLength",out.position()-from);
        if (usage!=0) obj.put("target",usage);
        views.put(obj);
        pad();
        return views.length()-1;
    }

    private JSONObject attribute(int from, int component, int n, String type) throws Exception {
        int id=view(from,"SCALAR".equals(type)?34963:34962);
        JSONObject a=new JSONObject().put("bufferView",id).put("componentType",component)
                .put("count",n).put("type",type);
        accessors.put(a);
        return a;
    }

    /** No attribute quantization for low-poly outputs. */
    private void copyMesh() throws Exception {
        for (int i=0;i<count;i++) index(i);
        for (int i=0;i<4;i++) {
            int pos=out.position();
            out.put(in.array(),start[i],length[i]);
            view(pos,i==3?34963:34962);
        }
    }

    private void partition() throws Exception {
        int[] table=new int[vertices], reverse=new int[65535];
        Arrays.fill(table,-1);
        for (int begin=0;begin<count;) {
            int used=0, end=begin;
            while (end<count && used<=65532) {
                for (int j=0;j<3;j++) {
                    int src=index(end++);
                    if (table[src]<0) { reverse[used]=src; table[src]=used++; }
                }
            }
            int a=accessors.length(),pos=out.position();
            float[] lo={Float.MAX_VALUE,Float.MAX_VALUE,Float.MAX_VALUE};
            float[] hi={-Float.MAX_VALUE,-Float.MAX_VALUE,-Float.MAX_VALUE};
            for (int j=0;j<used;j++) for (int dim=0;dim<3;dim++) {
                float v=in.getFloat(start[0]+12*reverse[j]+4*dim);
                require(Float.isFinite(v));
                lo[dim]=Math.min(lo[dim],v); hi[dim]=Math.max(hi[dim],v);
                out.putFloat(v);
            }
            JSONArray min=new JSONArray(),max=new JSONArray();
            for (int d=0;d<3;d++) { min.put((double)lo[d]); max.put((double)hi[d]); }
            attribute(pos,5126,used,"VEC3").put("min",min).put("max",max);
            pos=out.position();
            for (int j=0;j<used;j++) {
                for (int d=0;d<3;d++) {
                    float v=in.getFloat(start[1]+12*reverse[j]+4*d);
                    require(Math.abs(v)<=1.0001f);
                    out.put((byte)Math.round(v*127));
                }
                out.put((byte)0);
            }
            attribute(pos,5120,used,"VEC3").put("normalized",true);
            views.getJSONObject(views.length()-1).put("byteStride",4);
            pos=out.position();
            for (int j=0;j<used;j++) for (int d=0;d<2;d++) {
                float v=in.getFloat(start[2]+8*reverse[j]+4*d);
                require(v>=0 && v<=1);
                out.putShort((short)Math.round(v*65535));
            }
            attribute(pos,5123,used,"VEC2").put("normalized",true);
            pos=out.position();
            for (int j=begin;j<end;j++) out.putShort((short)table[index(j)]);
            attribute(pos,5123,end-begin,"SCALAR");
            for (int j=0;j<used;j++) table[reverse[j]]=-1;
            primitives.put(new JSONObject().put("material",0).put("indices",a+3).put("attributes",
                    new JSONObject().put("POSITION",a).put("NORMAL",a+1).put("TEXCOORD_0",a+2)));
            begin=end;
        }
        doc.put("accessors",accessors);
        doc.getJSONArray("meshes").getJSONObject(0).put("primitives",primitives);
        doc.put("extensionsUsed",new JSONArray().put("KHR_mesh_quantization"));
        doc.put("extensionsRequired",new JSONArray().put("KHR_mesh_quantization"));
    }

    private void texture(int i) throws Exception {
        int off=start[i+4], n=length[i+4];
        require(n>=32 && in.getInt(off)==0x474e5089 && in.getInt(off+4)==0x0a1a0a0d);
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inSampleSize=1; opts.inScaled=false; opts.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(in.array(),off,n,opts);
        require(opts.outWidth>0 && opts.outHeight>0 && opts.outWidth<=4096 && opts.outHeight<=4096);
        int extent=i==2 ? 512 : 1024;
        int max=Math.max(opts.outWidth,opts.outHeight);
        while (max/opts.inSampleSize>extent) opts.inSampleSize*=2;
        opts.inJustDecodeBounds=false;
        Bitmap bitmap=BitmapFactory.decodeByteArray(in.array(),off,n,opts);
        require(bitmap!=null);
        try {
            boolean alpha=bitmap.hasAlpha();
            ByteArrayOutputStream encoded=new ByteArrayOutputStream();
            require(bitmap.compress(alpha ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,
                    i==1 ? 92 : (i==0?94:88),encoded));
            int from=out.position();
            boolean keep=encoded.size()>=n;
            if (keep) out.put(in.array(),off,n); else out.put(encoded.toByteArray());
            doc.getJSONArray("images").getJSONObject(i).put("bufferView",view(from,0))
                    .put("mimeType",keep || alpha ? "image/png":"image/jpeg");
        } finally {bitmap.recycle();}
    }

    private void run(DataInputStream source, OutputStream destination) throws Exception {
        read(source);
        if (start[4]<=7*MiB) copyMesh(); else partition();
        for (int i=0;i<3;i++) texture(i);
        doc.put("bufferViews",views);
        doc.getJSONArray("buffers").getJSONObject(0).put("byteLength",out.position());
        byte[] json=doc.toString().getBytes(StandardCharsets.UTF_8);
        int padded=(json.length+3)&~3;
        int size=28+padded+out.position();
        require(size<=LIMIT);
        destination.write(ByteBuffer.allocate(20).order(LE).putInt(GLB).putInt(2).putInt(size)
                .putInt(padded).putInt(JSON).array());
        destination.write(json);
        for (int i=json.length;i<padded;i++) destination.write(32);
        destination.write(ByteBuffer.allocate(8).order(LE).putInt(out.position()).putInt(BIN).array());
        destination.write(out.array(),0,out.position());
        destination.flush();
    }

    static void compact(java.nio.file.Path input, java.nio.file.Path output) throws Exception {
        try (var in = new DataInputStream(java.nio.file.Files.newInputStream(input, java.nio.file.LinkOption.NOFOLLOW_LINKS));
             var out = java.nio.file.Files.newOutputStream(output, java.nio.file.StandardOpenOption.CREATE_NEW)) {
            new ClawCompact().run(in, out);
        }
    }

    public static void main(String[] args) {
        try {
            if (args.length==1 && "--probe".equals(args[0])) {
                Bitmap pixel=Bitmap.createBitmap(2,2,Bitmap.Config.ARGB_8888);
                try {
                    ByteArrayOutputStream png=new ByteArrayOutputStream();
                    require(pixel.compress(Bitmap.CompressFormat.PNG,100,png));
                    Bitmap decoded=BitmapFactory.decodeByteArray(png.toByteArray(),0,png.size(),new BitmapFactory.Options());
                    require(decoded!=null);
                    decoded.recycle();
                } finally {pixel.recycle();}
                System.out.println("CLAW_COMPACT_OK");
                return;
            }
            require(args.length==0);
            new ClawCompact().run(new DataInputStream(System.in),new FileOutputStream(FileDescriptor.out));
        } catch (Exception | OutOfMemoryError | StackOverflowError e) {
            System.err.println("CLAW_COMPACT_FAILED "+e.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
