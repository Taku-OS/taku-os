package org.agentos.suiji

fun main() {
    val cases=org.json.JSONArray(java.io.File("out/cases.json").readText())
    java.io.File("out/accepted.tsv").printWriter().use { out ->
        repeat(cases.length()) {
            val row=cases.getJSONObject(it)
            if (Guard.accept(row.getString("raw"),row.getString("candidate"),row.getLong("duration"),
                (row.opt("confidence") as? Number)?.toDouble()))
                out.println(row.getString("name")+"\t"+row.getString("k"))
        }
    }
}
