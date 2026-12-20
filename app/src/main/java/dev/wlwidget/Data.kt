package dev.wlwidget

import android.content.Context
import androidx.compose.ui.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.cos
import kotlin.math.pow

const val MAX_ENTRIES = 4
const val TIMES_SHOWN = 3
const val NEARBY_STOPS = 3
const val NEARBY_METERS = 800

private const val API = "https://www.wienerlinien.at/ogd_realtime/monitor"
private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ")

/** One line at one station. [dirs] maps the API's direction code (H/R) to its destination; two dirs = both directions. */
data class Entry(val diva: String, val station: String, val line: String, val type: String, val dirs: List<Pair<String, String>>)
data class Departure(val at: Long, val realtime: Boolean)
data class DirTimes(val towards: String, val departures: List<Departure>)
data class Stop(val diva: String, val name: String, val lat: Double, val lon: Double)

fun Context.prefs() = getSharedPreferences("wl", Context.MODE_PRIVATE)
fun Context.entries() = entriesFromJson(prefs().getString("entries", null))

fun entriesToJson(entries: List<Entry>): String = JSONArray(entries.map { e ->
    JSONObject().put("diva", e.diva).put("station", e.station).put("line", e.line).put("type", e.type)
        .put("dirs", JSONArray(e.dirs.map { JSONArray(listOf(it.first, it.second)) }))
}).toString()

fun entriesFromJson(s: String?): List<Entry> {
    val a = JSONArray(s ?: return emptyList())
    return List(a.length()) { i ->
        val o = a.getJSONObject(i)
        val d = o.getJSONArray("dirs")
        Entry(o.getString("diva"), o.getString("station"), o.getString("line"), o.getString("type"),
            List(d.length()) { j -> d.getJSONArray(j).let { it.getString(0) to it.getString(1) } })
    }
}

/** Blocking. Fetches live departures for all given stations in one request. */
fun fetchMonitor(divas: Collection<String>): String {
    val c = URL(API + "?" + divas.joinToString("&") { "diva=$it" }).openConnection() as HttpURLConnection
    c.connectTimeout = 8_000
    c.readTimeout = 8_000
    try {
        if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
        val body = c.inputStream.bufferedReader().readText()
        JSONObject(body).getJSONObject("data").getJSONArray("monitors") // reject error replies so they never replace good data
        return body
    } finally {
        c.disconnect()
    }
}

/** (station DIVA, line object) for every line in a monitor reply. */
fun lines(json: String): List<Pair<String, JSONObject>> {
    val monitors = JSONObject(json).optJSONObject("data")?.optJSONArray("monitors") ?: return emptyList()
    return (0 until monitors.length()).flatMap { i ->
        val m = monitors.getJSONObject(i)
        val diva = m.getJSONObject("locationStop").getJSONObject("properties").getString("name")
        val ls = m.getJSONArray("lines")
        List(ls.length()) { diva to ls.getJSONObject(it) }
    }
}

/** Every stop in the bundled list. Read once per process: about 2,000 rows. */
fun Context.stops(): List<Stop> = stopsCache ?: assets.open("stations.csv").bufferedReader().readLines()
    .map { it.split(';').let { (diva, name, lat, lon) -> Stop(diva, name, lat.toDouble(), lon.toDouble()) } }.also { stopsCache = it }
private var stopsCache: List<Stop>? = null

/** Squared distance in degrees of latitude. Flat-earth is plenty within one city. */
private fun dist2(s: Stop, lat: Double, lon: Double) = (s.lat - lat).pow(2) + ((s.lon - lon) * cos(Math.toRadians(lat))).pow(2)

/** DIVA of the configured station closest to ([lat], [lon]), or null if no station has a position. */
fun nearestStation(entries: List<Entry>, stops: List<Stop>, lat: Double, lon: Double): String? {
    val divas = entries.map { it.diva }.toSet()
    return stops.filter { it.diva in divas }.minByOrNull { dist2(it, lat, lon) }?.diva
}

/** Up to [NEARBY_STOPS] stops within [NEARBY_METERS] of ([lat], [lon]), closest first. */
fun nearbyStops(stops: List<Stop>, lat: Double, lon: Double): List<Stop> {
    val max = (NEARBY_METERS / 111_320.0).pow(2) // metres per degree of latitude
    return stops.filter { dist2(it, lat, lon) <= max }.sortedBy { dist2(it, lat, lon) }.take(NEARBY_STOPS)
}

/** Departures per direction of [e], merged across platforms and sorted. */
fun departures(all: List<Pair<String, JSONObject>>, e: Entry): List<DirTimes> {
    val matching = all.filter { (diva, l) -> diva == e.diva && l.getString("name") == e.line }.map { it.second }
    return e.dirs.map { (dir, towards) ->
        DirTimes(towards, matching.filter { it.optString("direction") == dir }.flatMap { l ->
            val deps = l.optJSONObject("departures")?.optJSONArray("departure") ?: JSONArray()
            (0 until deps.length()).mapNotNull { k ->
                val t = deps.getJSONObject(k).optJSONObject("departureTime") ?: return@mapNotNull null
                val s = t.optString("timeReal").ifEmpty { t.optString("timePlanned") }.ifEmpty { return@mapNotNull null }
                Departure(OffsetDateTime.parse(s, TIME).toInstant().toEpochMilli(), t.has("timeReal"))
            }
        }.sortedBy { it.at })
    }
}

/** Every line serving station [diva], each with all its directions: for the setup screen and nearby stops. */
fun lineOptions(all: List<Pair<String, JSONObject>>, diva: String, station: String): List<Entry> =
    all.filter { it.first == diva }.map { it.second }.groupBy { it.getString("name") }.map { (name, ls) ->
        Entry(diva, station, name, ls.first().optString("type"),
            ls.map { it.optString("direction") to it.optString("towards").trim() }.distinctBy { it.first })
    }

private const val GRACE_MS = 30_000L
private const val MINUTE_MS = 60_000L

fun upcoming(d: DirTimes, now: Long) = d.departures.filter { it.at >= now - GRACE_MS }.take(TIMES_SHOWN)

fun minutes(at: Long, now: Long) = ((at - now) / MINUTE_MS).coerceAtLeast(0).toInt()

/** First instant a displayed minute changes, or a train leaves the "now" grace period. */
fun nextChange(up: List<Departure>, now: Long): Long? = up.minOfOrNull { dep ->
    val remaining = dep.at - now
    // At exactly 4:00 the label is still 4. It becomes 3 one millisecond later.
    if (remaining >= MINUTE_MS) now + remaining % MINUTE_MS + 1 else dep.at + GRACE_MS + 1
}

/** Monotonic timestamps. A missing timestamp or an elapsed clock reset after reboot means no wait. */
fun remainingMs(last: Long, now: Long, intervalMs: Long): Long {
    if (last < 0 || last > now) return 0
    return (intervalMs - (now - last)).coerceAtLeast(0)
}

fun lineColor(line: String, type: String) = Color(
    when (line) {
        "U1" -> 0xFFE3000F; "U2" -> 0xFFA862A4; "U3" -> 0xFFEE7D00
        "U4" -> 0xFF319F49; "U5" -> 0xFF2E9FA4; "U6" -> 0xFF9D6930
        else -> when {
            type.startsWith("ptTram") -> 0xFFC8102E
            type == "ptTrainS" -> 0xFF0089C4
            type.startsWith("ptBus") || type == "ptRufBus" -> 0xFF1F3F6E
            else -> 0xFF555555
        }
    }
)
