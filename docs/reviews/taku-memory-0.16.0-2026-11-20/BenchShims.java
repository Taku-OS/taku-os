package org.agentos.memory;
import java.util.List;
/**
 * The 0.16 benches' calls into Recall as it was then, which production no longer offers: every vector is user evidence,
 * ranked over all time. Compile it with RecallBench.java or RecallBenchBig.java.
 */
final class BenchShims{
 static List<String> topK(float[] qv,long now){return Recall.topK(qv,0,now,false,Recall.LIST);}
 static void append(String id,long seen,float[] v){Recall.append(id,seen,v,false);}
}
