package com.peretz.barkanflights

import java.time.format.DateTimeFormatter

val dayFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")

/** Common destinations (IATA code to Hebrew name). Any other 3-letter code can be typed in. */
val airports: List<Pair<String, String>> = listOf(
    "TLV" to "תל אביב", "ETM" to "אילת רמון",
    "JFK" to "ניו יורק JFK", "EWR" to "ניו יורק ניוארק", "BOS" to "בוסטון", "MIA" to "מיאמי",
    "LAX" to "לוס אנג'לס", "SFO" to "סן פרנסיסקו", "YYZ" to "טורונטו", "ORD" to "שיקגו",
    "LHR" to "לונדון היתרו", "LTN" to "לונדון לוטון", "CDG" to "פריז", "AMS" to "אמסטרדם",
    "FRA" to "פרנקפורט", "MUC" to "מינכן", "BER" to "ברלין", "ZRH" to "ציריך", "GVA" to "ז'נבה",
    "VIE" to "וינה", "PRG" to "פראג", "BUD" to "בודפשט", "WAW" to "ורשה", "KRK" to "קרקוב",
    "OTP" to "בוקרשט", "SOF" to "סופיה", "VAR" to "ורנה", "BEG" to "בלגרד", "ZAG" to "זאגרב",
    "ATH" to "אתונה", "SKG" to "סלוניקי", "HER" to "כרתים", "RHO" to "רודוס", "LCA" to "לרנקה", "PFO" to "פאפוס",
    "LIS" to "ליסבון", "MAD" to "מדריד", "BCN" to "ברצלונה", "FCO" to "רומא", "MXP" to "מילאנו",
    "VCE" to "ונציה", "NAP" to "נאפולי", "NCE" to "ניס", "MRS" to "מרסיי", "LYS" to "ליון",
    "CPH" to "קופנהגן", "ARN" to "שטוקהולם", "OSL" to "אוסלו", "HEL" to "הלסינקי", "DUB" to "דבלין",
    "BKK" to "בנגקוק", "HKT" to "פוקט", "NRT" to "טוקיו נריטה", "HND" to "טוקיו הנדה", "ICN" to "סיאול",
    "BOM" to "מומבאי", "DEL" to "דלהי", "GOI" to "גואה", "DXB" to "דובאי", "AUH" to "אבו דאבי",
    "MLE" to "מלדיביים", "SEZ" to "סיישל", "JNB" to "יוהנסבורג", "CPT" to "קייפטאון",
)

/** The dates for a notification: the cheapest pair of a flexible search, or the fixed dates. */
fun datesShort(w: Watch): String {
    val f = java.time.format.DateTimeFormatter.ofPattern("dd/MM")
    val c = if (w.flex) w.bestCombo() else null
    val out = c?.out ?: w.outbound
    val ret = if (c != null) c.ret else w.ret
    return out.format(f) + (ret?.let { "–" + it.format(f) } ?: "")
}

fun placeName(code: String): String = airports.firstOrNull { it.first == code }?.second ?: code
