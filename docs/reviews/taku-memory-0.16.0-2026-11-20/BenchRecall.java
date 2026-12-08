package org.agentos.memory;

import java.util.List;

/**
 * The two shorthands these benches used to find in Recall itself: production Recall keeps only the explicit forms, which
 * say whether a vector is one of Taku's replies and how deep a list goes.
 */
final class BenchRecall {
 private BenchRecall(){}
 /** The evidence vector list as 0.16 ranked it: everything up to now, not Taku's replies, Recall.LIST deep. */
 static List<String> topK(float[] qv,long now){return Recall.topK(qv,0,now,false,Recall.LIST);}
 /** A bench vector, which is never one of Taku's replies. */
 static void append(String id,long seen,float[] v){Recall.append(id,seen,v,false);}
}
