package com.peretz.barkanflights

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** One flight option as Google Flights shows it (for a round trip: the outbound flights). */
data class Offer(
    val price: Int,
    val airlines: String,
    val flightNumbers: String,
    val depart: String,      // "2026-03-10 08:15"
    val arrive: String,
    val stops: Int,
    val minutes: Int,
    val token: String = "",  // Google's departure_token: asks for the return flights of this outbound flight
)

data class CheckResult(
    val at: Long,
    val lowest: Int?,
    val offers: List<Offer>,
    val url: String?,
    val level: String?,      // Google: "low", "typical" or "high"
    val typicalLow: Int?,
    val typicalHigh: Int?,
    val error: String?,
    val back: Offer? = null,  // the cheapest return flight that goes with the cheapest outbound flight
)

data class PricePoint(val day: String, val price: Int?)

/** One date pair of a flexible search, with what the last check of it found. */
data class Combo(val out: LocalDate, val ret: LocalDate?, val price: Int?, val at: Long, val url: String?, val offers: List<Offer>) {
    val key get() = "$out|${ret ?: ""}"
}

/** A saved search with its fixed parameters, filters and target price. */
data class Watch(
    val id: String = UUID.randomUUID().toString(),
    val from: String = "TLV",
    val to: String = "",
    val outbound: LocalDate = LocalDate.now().plusMonths(1),
    val ret: LocalDate? = LocalDate.now().plusMonths(1).plusDays(7),
    val adults: Int = 2,
    val children: Int = 0,
    val cabin: Int = 1,             // 1 economy, 2 premium economy, 3 business, 4 first
    val nonstop: Boolean = true,
    val elalOnly: Boolean = true,
    val target: Int = 0,            // per passenger, in the app's currency, including the bag add-on
    val active: Boolean = true,
    val notifiedPrice: Int? = null, // the last price we already notified about
    val history: List<PricePoint> = emptyList(),
    val last: CheckResult? = null,
    val bagExtra: Int = 0,          // per passenger: the price of a checked bag (e.g. El Al Lite to Classic/Flex)
    // Flexible dates: leave between [outbound] and [windowEnd], stay [minDays] to [maxDays] days
    val flex: Boolean = false,
    val windowEnd: LocalDate? = null,
    val minDays: Int = 5,
    val maxDays: Int = 8,
    val perRun: Int = 2,            // date pairs checked in each check (each is one search)
    val cursor: Int = 0,            // where the next check continues in the list of date pairs
    val combos: List<Combo> = emptyList(),
) {
    val expired get() = (if (flex) (windowEnd ?: outbound) else outbound).isBefore(LocalDate.now())

    /** The date pairs to check: one for fixed dates, every departure day and trip length for flexible ones. */
    fun allDates(): List<Pair<LocalDate, LocalDate?>> {
        if (!flex) return listOf(outbound to ret)
        val today = LocalDate.now()
        val end = windowEnd ?: outbound
        return generateSequence(outbound) { it.plusDays(1) }.takeWhile { !it.isAfter(end) }
            .filter { !it.isBefore(today) }
            .flatMap { d -> if (ret == null) sequenceOf(d to null) else (minDays..maxDays).asSequence().map { d to d.plusDays(it.toLong()) } }
            .take(MAX_COMBOS).toList()
    }

    /** The cheapest date pair found so far (flexible searches). */
    fun bestCombo(): Combo? = combos.filter { it.price != null }.minByOrNull { it.price!! }

    companion object {
        const val MAX_COMBOS = 80
    }
    val pax get() = (adults + children).coerceAtLeast(1)

    /** Google Flights prices are for all passengers together: the price per passenger, plus the bag add-on. */
    /** The Lite to Classic extra counts only in economy: premium and higher fares already include bags. */
    val classicExtra get() = if (cabin == 1) bagExtra else 0
    fun perPax(total: Int) = (total + pax - 1) / pax + classicExtra
    fun perPaxNoBag(total: Int) = (total + pax - 1) / pax
}

/** The currency symbol used on screen and in notifications. */
object Money {
    @Volatile var symbol = "$"
    fun of(currency: String) = if (currency == "ILS") "₪" else "$"
    fun fmt(n: Int): String = symbol + java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(n)
}

val cabinNames = mapOf(1 to "תיירים", 2 to "פרימיום", 3 to "עסקים", 4 to "ראשונה")

// ======================================================================= Storage

class WatchStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("flights", Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString("api_key", "") ?: ""
        set(v) = prefs.edit().putString("api_key", v.trim()).apply()

    /** "USD" or "ILS". Changing it clears the stored prices, which were in the other currency. */
    var currency: String
        get() = prefs.getString("currency", "USD") ?: "USD"
        set(v) {
            if (v == currency) return
            prefs.edit().putString("currency", v).apply()
            saveAll(all().map { it.copy(history = emptyList(), last = null, notifiedPrice = null) })
        }

    /** Version 1.0.2 stored total prices in ₪: start over in dollars per passenger. */
    fun migrate() {
        if (!prefs.contains("currency")) {
            prefs.edit().putString("currency", "USD").apply()
            saveAll(all().map { it.copy(history = emptyList(), last = null, notifiedPrice = null) })
        }
        // v2: prices saved before the El Al check on our side may belong to other airlines; start over
        if (prefs.getInt("data_v", 1) < 2) {
            saveAll(all().map { it.copy(history = emptyList(), last = null, notifiedPrice = null, combos = emptyList(), cursor = 0) })
            prefs.edit().putInt("data_v", 2).apply()
        }
    }

    /** 1 or 2 checks a day. */
    var checksPerDay: Int
        get() = prefs.getInt("per_day", 1).coerceIn(1, 2)
        set(v) = prefs.edit().putInt("per_day", v.coerceIn(1, 2)).apply()

    /** Check times, minutes after midnight: the first is used once a day, both twice a day. */
    var time1: Int
        get() = prefs.getInt("time1", 8 * 60)
        set(v) = prefs.edit().putInt("time1", v).apply()
    var time2: Int
        get() = prefs.getInt("time2", 17 * 60)
        set(v) = prefs.edit().putInt("time2", v).apply()

    fun checkTimes(): List<Int> = (if (checksPerDay == 2) listOf(time1, time2) else listOf(time1)).distinct().sorted()

    /** When the last automatic check ran (0: never). */
    var lastRun: Long
        get() = prefs.getLong("last_run", 0L)
        set(v) = prefs.edit().putLong("last_run", v).apply()

    /** The next check time after [from]. */
    fun nextRun(from: java.time.ZonedDateTime = java.time.ZonedDateTime.now()): java.time.ZonedDateTime {
        val day = from.toLocalDate()
        return (0L..1L).flatMap { d -> checkTimes().map { m -> day.plusDays(d).atStartOfDay(from.zone).plusMinutes(m.toLong()) } }
            .first { it.isAfter(from.plusSeconds(60)) }
    }

    /** A notification after every check, with each search's price. */
    var dailySummary: Boolean
        get() = prefs.getBoolean("summary", true)
        set(v) = prefs.edit().putBoolean("summary", v).apply()

    /** A notification whenever the price drops, even above the target. */
    var dropAlerts: Boolean
        get() = prefs.getBoolean("drops", true)
        set(v) = prefs.edit().putBoolean("drops", v).apply()

    var notify: Boolean
        get() = prefs.getBoolean("notify", true)
        set(v) = prefs.edit().putBoolean("notify", v).apply()

    @Synchronized
    fun all(): List<Watch> = runCatching {
        val a = JSONArray(prefs.getString("watches", "[]"))
        (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::watchFrom) }
    }.getOrDefault(emptyList())

    @Synchronized
    fun saveAll(list: List<Watch>) {
        prefs.edit().putString("watches", JSONArray(list.map(::watchJson)).toString()).apply()
    }

    @Synchronized
    fun put(w: Watch) {
        val list = all()
        saveAll(if (list.any { it.id == w.id }) list.map { if (it.id == w.id) w else it } else list + w)
    }

    @Synchronized
    fun remove(id: String) = saveAll(all().filter { it.id != id })

    // ---- JSON

    private fun offerJson(o: Offer) = JSONObject().put("p", o.price).put("a", o.airlines).put("f", o.flightNumbers)
        .put("d", o.depart).put("r", o.arrive).put("s", o.stops).put("m", o.minutes).put("t", o.token)

    private fun offerFrom(o: JSONObject) = Offer(o.optInt("p"), o.optString("a"), o.optString("f"),
        o.optString("d"), o.optString("r"), o.optInt("s"), o.optInt("m"), o.optString("t"))

    private fun resultJson(r: CheckResult) = JSONObject().put("at", r.at).put("lowest", r.lowest ?: -1)
        .put("offers", JSONArray(r.offers.map(::offerJson))).put("url", r.url ?: "").put("level", r.level ?: "")
        .put("tl", r.typicalLow ?: -1).put("th", r.typicalHigh ?: -1).put("error", r.error ?: "")
        .apply { r.back?.let { put("back", offerJson(it)) } }

    private fun resultFrom(o: JSONObject): CheckResult {
        val offers = o.optJSONArray("offers")
        return CheckResult(
            o.optLong("at"), o.optInt("lowest", -1).takeIf { it >= 0 },
            offers?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::offerFrom) } } ?: emptyList(),
            o.optString("url").ifBlank { null }, o.optString("level").ifBlank { null },
            o.optInt("tl", -1).takeIf { it >= 0 }, o.optInt("th", -1).takeIf { it >= 0 },
            o.optString("error").ifBlank { null },
            o.optJSONObject("back")?.let(::offerFrom),
        )
    }

    private fun watchJson(w: Watch) = JSONObject()
        .put("id", w.id).put("from", w.from).put("to", w.to)
        .put("out", w.outbound.toString()).put("ret", w.ret?.toString() ?: "")
        .put("adults", w.adults).put("children", w.children).put("cabin", w.cabin)
        .put("nonstop", w.nonstop).put("elal", w.elalOnly).put("target", w.target).put("active", w.active)
        .put("notified", w.notifiedPrice ?: -1).put("bag", w.bagExtra)
        .put("flex", w.flex).put("wend", w.windowEnd?.toString() ?: "").put("min", w.minDays).put("max", w.maxDays)
        .put("per", w.perRun).put("cursor", w.cursor)
        .put("combos", JSONArray(w.combos.map { c ->
            JSONObject().put("o", c.out.toString()).put("r", c.ret?.toString() ?: "").put("p", c.price ?: -1)
                .put("at", c.at).put("u", c.url ?: "").put("f", JSONArray(c.offers.map(::offerJson)))
        }))
        .put("history", JSONArray(w.history.takeLast(120).map { JSONObject().put("d", it.day).put("p", it.price ?: -1) }))
        .apply { w.last?.let { put("last", resultJson(it)) } }

    private fun watchFrom(o: JSONObject): Watch? = runCatching {
        val h = o.optJSONArray("history")
        Watch(
            o.getString("id"), o.optString("from", "TLV"), o.optString("to"),
            LocalDate.parse(o.getString("out")), o.optString("ret").ifBlank { null }?.let(LocalDate::parse),
            o.optInt("adults", 1), o.optInt("children"), o.optInt("cabin", 1),
            o.optBoolean("nonstop"), o.optBoolean("elal", true), o.optInt("target"), o.optBoolean("active", true),
            o.optInt("notified", -1).takeIf { it >= 0 },
            h?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { PricePoint(it.optString("d"), it.optInt("p", -1).takeIf { p -> p >= 0 }) } } ?: emptyList(),
            o.optJSONObject("last")?.let(::resultFrom),
            o.optInt("bag"),
            o.optBoolean("flex"), o.optString("wend").ifBlank { null }?.let(LocalDate::parse),
            o.optInt("min", 5), o.optInt("max", 8), o.optInt("per", 2), o.optInt("cursor"),
            o.optJSONArray("combos")?.let { a ->
                (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { c ->
                    val f = c.optJSONArray("f")
                    Combo(LocalDate.parse(c.getString("o")), c.optString("r").ifBlank { null }?.let(LocalDate::parse),
                        c.optInt("p", -1).takeIf { it >= 0 }, c.optLong("at"), c.optString("u").ifBlank { null },
                        f?.let { fa -> (0 until fa.length()).mapNotNull { fa.optJSONObject(it)?.let(::offerFrom) } } ?: emptyList())
                }
            } ?: emptyList(),
        )
    }.getOrNull()
}

// ======================================================================= Google Flights through SerpApi

class FlightException(message: String) : Exception(message)

object SerpApi {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as? HttpsURLConnection ?: throw FlightException("HTTPS only")
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "BarkanFlights/${BuildConfig.VERSION_NAME}")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            return code to (stream?.bufferedReader()?.use { it.readText().take(5_000_000) } ?: "")
        } finally {
            conn.disconnect()
        }
    }

    private fun errorOf(code: Int, body: String): String {
        val msg = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
        return when {
            code == 401 || msg.contains("Invalid API key", true) -> "מפתח SerpApi לא תקין. בדוק אותו בהגדרות."
            code == 429 || msg.contains("run out of searches", true) -> "נגמרו החיפושים החינמיים של החודש ב-SerpApi."
            msg.isNotBlank() -> "SerpApi: $msg"
            else -> "שגיאה $code מ-SerpApi."
        }
    }

    /** Searches left this month (this call is free and does not use a search). */
    suspend fun searchesLeft(key: String): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val (code, body) = get("https://serpapi.com/account.json?api_key=${enc(key)}")
        if (code != HttpURLConnection.HTTP_OK) throw FlightException(errorOf(code, body))
        val o = JSONObject(body)
        o.optInt("plan_searches_left", o.optInt("total_searches_left")) to o.optInt("searches_per_month")
    }

    /** One Google Flights search with the watch's parameters (uses one search of the monthly quota). */
    suspend fun check(key: String, w: Watch, currency: String): CheckResult = withContext(Dispatchers.IO) {
        if (key.isBlank()) throw FlightException("חסר מפתח SerpApi. הוסף אותו בהגדרות.")
        val url = searchUrl(key, w, currency, null)
        val (code, body) = get(url)
        if (code != HttpURLConnection.HTTP_OK) throw FlightException(errorOf(code, body))
        val o = JSONObject(body)
        o.optString("error").takeIf { it.isNotBlank() }?.let { err ->
            // "Google Flights hasn't returned any results" is a normal answer: no flights match
            if (err.contains("hasn't returned any results", true) || err.contains("no results", true)) {
                return@withContext CheckResult(System.currentTimeMillis(), null, emptyList(),
                    o.optJSONObject("search_metadata")?.optString("google_flights_url"), null, null, null, null)
            }
            throw FlightException(errorOf(code, body))
        }
        val offers = offersOf(o, w)
        val insights = o.optJSONObject("price_insights")
        val range = insights?.optJSONArray("typical_price_range")
        CheckResult(
            System.currentTimeMillis(),
            // Only a price of a flight we can show (Google's own "lowest price" ignores our El Al check)
            offers.firstOrNull()?.price,
            offers.take(15),
            o.optJSONObject("search_metadata")?.optString("google_flights_url")?.takeIf { it.startsWith("https://") },
            insights?.optString("price_level")?.takeIf { it.isNotBlank() },
            range?.optInt(0)?.takeIf { it > 0 }, range?.optInt(1)?.takeIf { it > 0 },
            null,
        )
    }

    /**
     * The return flights that go with one outbound flight of a round trip (one search).
     * Each price is the whole round trip with that return flight.
     */
    suspend fun returns(key: String, w: Watch, currency: String, token: String): List<Offer> = withContext(Dispatchers.IO) {
        if (key.isBlank()) throw FlightException("חסר מפתח SerpApi. הוסף אותו בהגדרות.")
        val (code, body) = get(searchUrl(key, w, currency, token))
        if (code != HttpURLConnection.HTTP_OK) throw FlightException(errorOf(code, body))
        val o = JSONObject(body)
        o.optString("error").takeIf { it.isNotBlank() }?.let { err ->
            if (err.contains("hasn't returned any results", true) || err.contains("no results", true)) return@withContext emptyList()
            throw FlightException(errorOf(code, body))
        }
        offersOf(o, w)
    }

    private fun offersOf(o: JSONObject, w: Watch): List<Offer> =
        listOf("best_flights", "other_flights").flatMap { k ->
            val a = o.optJSONArray(k) ?: JSONArray()
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::offer) }
        }.distinctBy { it.flightNumbers + it.depart + it.price }.sortedBy { it.price }
            // Double-check the El Al filter on our side: every flight number must be LY
            .filter { !w.elalOnly || isElAl(it) }

    private fun searchUrl(key: String, w: Watch, currency: String, token: String?): String =
        buildString {
            append("https://serpapi.com/search.json?engine=google_flights&hl=en&gl=il&currency=").append(currency)
            append("&departure_id=").append(enc(w.from))
            append("&arrival_id=").append(enc(w.to))
            append("&outbound_date=").append(w.outbound)
            if (w.ret != null) append("&type=1&return_date=").append(w.ret) else append("&type=2")
            append("&adults=").append(w.adults)
            if (w.children > 0) append("&children=").append(w.children)
            append("&travel_class=").append(w.cabin)
            if (w.nonstop) append("&stops=1")
            if (w.elalOnly) append("&include_airlines=LY")
            if (token != null) append("&departure_token=").append(enc(token))
            append("&api_key=").append(enc(key))
        }

    private fun isElAl(o: Offer): Boolean {
        val numbers = o.flightNumbers.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return if (numbers.isNotEmpty()) numbers.all { it.uppercase().startsWith("LY") }
        else o.airlines.split(",").all { it.trim().replace(" ", "").equals("ElAl", ignoreCase = true) }
    }

    private fun offer(o: JSONObject): Offer? {
        val price = o.optInt("price").takeIf { it > 0 } ?: return null
        val legs = o.optJSONArray("flights") ?: return null
        val list = (0 until legs.length()).mapNotNull { legs.optJSONObject(it) }
        if (list.isEmpty()) return null
        return Offer(
            price,
            list.map { it.optString("airline") }.filter { it.isNotBlank() }.distinct().joinToString(", "),
            list.map { it.optString("flight_number") }.filter { it.isNotBlank() }.joinToString(", "),
            list.first().optJSONObject("departure_airport")?.optString("time") ?: "",
            list.last().optJSONObject("arrival_airport")?.optString("time") ?: "",
            list.size - 1,
            o.optInt("total_duration"),
            o.optString("departure_token"),
        )
    }
}

/** The dates of the cheapest result: the watch itself, or for a flexible search its cheapest date pair. */
fun Watch.bestDates(): Watch =
    if (flex) bestCombo()?.let { copy(flex = false, outbound = it.out, ret = it.ret, last = null) } ?: this else this

/**
 * Runs one check (for a flexible search: [batch] date pairs, all of them with [allDates]) and then,
 * for a round trip, finds the return flight of the cheapest outbound flight, so the app can recommend
 * a whole trip. The return costs one more search, and only when the cheapest flight changed.
 */
suspend fun runCheck(store: WatchStore, w: Watch, allDates: Boolean = false, batch: Int = w.perRun): Watch {
    val updated = if (w.flex) runFlexCheck(store, w, allDates, batch) else runPlainCheck(store, w)
    val last = updated.last ?: return updated
    if (last.error != null) return updated
    val best = last.offers.firstOrNull() ?: return updated.also { store.put(it.copy(last = last.copy(back = null))) }
    val dates = updated.bestDates()
    if (dates.ret == null || best.token.isBlank()) return updated
    val before = w.last
    if (before?.back != null && before.offers.firstOrNull()?.let { it.flightNumbers == best.flightNumbers && it.depart == best.depart } == true &&
        w.bestDates().outbound == dates.outbound && w.bestDates().ret == dates.ret
    ) {
        return updated.copy(last = last.copy(back = before.back)).also { store.put(it) }
    }
    val back = try {
        SerpApi.returns(store.apiKey, dates, store.currency, best.token).firstOrNull()
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        null
    }
    return updated.copy(last = last.copy(back = back)).also { store.put(it) }
}

private suspend fun runPlainCheck(store: WatchStore, w: Watch): Watch {
    val result = try {
        SerpApi.check(store.apiKey, w, store.currency)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        val msg = (e as? FlightException)?.message ?: "אין חיבור לאינטרנט, או ש-SerpApi לא עונה."
        CheckResult(System.currentTimeMillis(), null, emptyList(), w.last?.url, null, null, null, msg)
    }
    val updated = if (result.error != null) {
        w.copy(last = result.copy(offers = w.last?.offers.orEmpty(), lowest = w.last?.lowest))
    } else {
        val today = LocalDate.now().toString()
        w.copy(last = result, history = w.history.filter { it.day != today } + PricePoint(today, result.lowest))
    }
    store.put(updated)
    return updated
}

/**
 * A flexible search: checks the next [Watch.perRun] date pairs in turn (each one search),
 * so that over a few checks every pair is refreshed without using up the monthly quota.
 */
private suspend fun runFlexCheck(store: WatchStore, w: Watch, allDates: Boolean, size: Int): Watch {
    val dates = w.allDates()
    val now = System.currentTimeMillis()
    if (dates.isEmpty()) {
        val u = w.copy(last = CheckResult(now, null, emptyList(), null, null, null, null, "כל תאריכי היציאה כבר עברו."))
        store.put(u)
        return u
    }
    val start = w.cursor % dates.size
    val batch = (0 until if (allDates) dates.size else minOf(maxOf(size, 1), dates.size)).map { dates[(start + it) % dates.size] }
    var error: String? = null
    val fresh = batch.mapNotNull { (o, r) ->
        try {
            val res = SerpApi.check(store.apiKey, w.copy(outbound = o, ret = r, flex = false), store.currency)
            Combo(o, r, res.lowest, now, res.url, res.offers.take(6))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            error = (e as? FlightException)?.message ?: "אין חיבור לאינטרנט, או ש-SerpApi לא עונה."
            null
        }
    }
    val valid = dates.map { "${it.first}|${it.second ?: ""}" }.toSet()
    val combos = (w.combos.filter { it.key in valid && fresh.none { f -> f.key == it.key } } + fresh)
        .sortedWith(compareBy({ it.out }, { it.ret }))
    val best = combos.filter { it.price != null }.minByOrNull { it.price!! }
    val result = CheckResult(now, best?.price, best?.offers.orEmpty(), best?.url, null, null, null,
        if (fresh.isEmpty()) error else null)
    val today = LocalDate.now().toString()
    val updated = w.copy(
        combos = combos, cursor = start + batch.size, last = result,
        history = if (fresh.isEmpty()) w.history else w.history.filter { it.day != today } + PricePoint(today, best?.price),
    )
    store.put(updated)
    return updated
}
