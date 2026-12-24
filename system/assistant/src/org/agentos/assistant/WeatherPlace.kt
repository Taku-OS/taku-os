package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * A place that a geocoder found for a name. The first result is often another place: Suzhou is 宿州 before it is 苏州, and
 * 东京 is a village in Jiangsu. So a result counts only if its own name, with its region and country, accounts for all of
 * the name that was asked for. The label says which place it is.
 */
internal class WeatherPlace(val at: String, val label: String) {
    companion object {
        /** What an administrative area is called besides its name. */
        private val KIND = Regex("(特别行政区|特别市|维吾尔自治区|壮族自治区|回族自治区|自治区|自治州|地区|新区|[市省县区州都府])$")
        private val AREAS = listOf("admin1","admin2","admin3","country")
        private val BETWEEN = Regex("[\\s,，·省市区县州国的]")

        private fun bare(name: String) = KIND.replace(name,"").takeIf { it.length >= 2 } ?: name

        /**
         * Of [results], in English and found without the region, the ids of those that lie where [place] says. Without
         * this 昆山 in Jiangsu is a village of the same name elsewhere.
         */
        fun within(place: String, results: JSONArray): Set<Long> {
            val areas = place.split(',').drop(1).map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty)
            return (0 until results.length()).map(results::getJSONObject).filter { result ->
                val names = AREAS.map { result.optString(it).lowercase(Locale.ROOT) }.filter(String::isNotEmpty)
                areas.all { area -> names.any { it == area || it.startsWith("$area ") || area.startsWith("$it ") } }
            }.map { it.getLong("id") }.toSet()
        }

        /** [simplified] turns traditional characters into simplified ones. The geocoder mixes them. */
        fun pick(name: String, results: JSONArray, allowed: Set<Long>? = null, simplified: (String) -> String): WeatherPlace? {
            fun plain(text: String) = simplified(text.substringBefore(" or ").trim())
            val asked = plain(name).lowercase(Locale.ROOT)
            for (i in 0 until results.length()) {
                val result = results.getJSONObject(i)
                if (allowed != null && result.getLong("id") !in allowed) continue
                val names = (listOf("name")+AREAS).map { plain(result.optString(it)) }
                val own = bare(names[0].lowercase(Locale.ROOT))
                if (own.isEmpty() || own !in asked) continue
                val rest = names.drop(1).map { bare(it.lowercase(Locale.ROOT)) }.filter(String::isNotEmpty)
                    .fold(asked.replaceFirst(own,"")) { left,area -> left.replaceFirst(area,"") }
                if (BETWEEN.replace(rest,"").isNotEmpty()) continue
                val label = listOf(names[0],names[1],names.last()).filter(String::isNotEmpty)
                    .fold(emptyList<String>()) { said,area -> if (said.any { bare(it) == bare(area) }) said else said+area }
                return WeatherPlace("${result.getDouble("latitude")},${result.getDouble("longitude")}",label.joinToString(" · "))
            }
            return null
        }
    }
}
