package com.peretz.barkanflights

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private val Blue = Color(0xFF0D47A1)
private val Green = Color(0xFF2E7D32)
private val Back = Color(0xFFF2F5FA)
private val stampFmt = DateTimeFormatter.ofPattern("dd/MM HH:mm")

private fun money(n: Int) = PriceWorker.money(n)

private fun openUrl(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

private fun route(w: Watch) = "${placeName(w.from)} ← ${placeName(w.to)}"

private fun datesLine(w: Watch) =
    if (w.flex) {
        "יציאה בין ${w.outbound.format(dayFmt)} ל-${(w.windowEnd ?: w.outbound).format(dayFmt)}" +
            (if (w.ret != null) ", ${w.minDays}" + (if (w.maxDays != w.minDays) " עד ${w.maxDays}" else "") + " ימים" else " (כיוון אחד)")
    } else {
        w.outbound.format(dayFmt) + (w.ret?.let { " עד " + it.format(dayFmt) } ?: " (כיוון אחד)")
    }

private fun comboDates(c: Combo) = c.out.format(dayFmt) + (c.ret?.let { " עד " + it.format(dayFmt) } ?: "")

private fun peopleLine(w: Watch) = buildString {
    append(if (w.adults == 1) "מבוגר אחד" else "${w.adults} מבוגרים")
    if (w.children > 0) append(if (w.children == 1) ", ילד אחד" else ", ${w.children} ילדים")
    append(" · ").append(cabinNames[w.cabin])
}

private fun filtersLine(w: Watch) = listOfNotNull(
    if (w.nonstop) "ישירות בלבד" else "כולל עצירות",
    if (w.elalOnly) "אל על בלבד" else "כל החברות",
).joinToString(" · ")

private fun levelText(level: String?) = when (level) {
    "low" -> "נמוך מהרגיל"
    "typical" -> "רגיל"
    "high" -> "גבוה מהרגיל"
    else -> null
}

/** A Google Flights link that works even before the first check. */
private fun googleUrl(w: Watch): String = w.last?.url ?: run {
    val q = "Flights from ${w.from} to ${w.to} on ${w.outbound}" + (w.ret?.let { " through $it" } ?: " one way") +
        (if (w.elalOnly) " on El Al" else "") + (if (w.nonstop) " nonstop" else "")
    "https://www.google.com/travel/flights?hl=iw&curr=" + (if (Money.symbol == "₪") "ILS" else "USD") + "&q=" + Uri.encode(q)
}

// ======================================================================= App

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(store: WatchStore) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    Money.symbol = Money.of(store.currency)
    var watches by remember { mutableStateOf(store.all()) }
    var editing by remember { mutableStateOf<Watch?>(null) }
    var showing by remember { mutableStateOf<String?>(null) }
    var settings by remember { mutableStateOf(store.apiKey.isBlank()) }
    var checking by remember { mutableStateOf(setOf<String>()) }
    var left by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var resumes by remember { mutableIntStateOf(0) }

    // Reload when the app comes back to the screen: the daily check may have updated prices
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumes++
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(resumes) {
        watches = store.all()
        if (store.apiKey.isNotBlank()) left = runCatching { SerpApi.searchesLeft(store.apiKey) }.getOrNull()
    }

    fun check(w: Watch, allDates: Boolean = false) {
        checking = checking + w.id
        scope.launch {
            val updated = runCheck(store, w, allDates)
            val price = updated.last?.lowest?.let { updated.perPax(it) }
            if (updated.last?.error == null && price != null && updated.target > 0 && price <= updated.target &&
                (updated.notifiedPrice == null || price < updated.notifiedPrice)
            ) store.put(updated.copy(notifiedPrice = price))
            watches = store.all()
            checking = checking - w.id
            left = runCatching { SerpApi.searchesLeft(store.apiKey) }.getOrNull()
        }
    }

    MaterialTheme(colorScheme = lightColorScheme(primary = Blue, onPrimary = Color.White, secondaryContainer = Color(0xFFD6E4FF))) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Barkan Flights") },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Blue, titleContentColor = Color.White, actionIconContentColor = Color.White),
                    actions = { IconButton(onClick = { settings = true }) { Icon(Icons.Default.Settings, "הגדרות") } },
                )
            },
            floatingActionButton = {
                ExtendedFloatingActionButton(
                    onClick = { editing = Watch() },
                    icon = { Icon(Icons.Default.Add, null) },
                    text = { Text("חיפוש חדש") },
                )
            },
            containerColor = Back,
        ) { pad ->
            LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(bottom = 90.dp)) {
                item { UpdateBanner() }
                item {
                    val active = watches.count { it.active && !it.expired }
                    val text = buildString {
                        left?.let { (l, total) -> append("נשארו $l מתוך $total חיפושים החודש. ") }
                        val per = if (store.checksPerDay == 2) "פעמיים ביום" else "פעם ביום"
                        val fmt = DateTimeFormatter.ofPattern("dd/MM HH:mm")
                        if (store.lastRun > 0) append("בדיקה אחרונה: " + Instant.ofEpochMilli(store.lastRun).atZone(ZoneId.systemDefault()).format(fmt) + " · ")
                        append("הבאה: " + store.nextRun().format(fmt) + ". ")
                        append(if (active == 1) "חיפוש פעיל אחד, נבדק $per" else "$active חיפושים פעילים, כל אחד נבדק $per")
                        append(" (כ-${active * 30 * store.checksPerDay} חיפושים בחודש).")
                    }
                    Text(text, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), fontSize = 13.sp, color = Color.Gray)
                }
                if (store.apiKey.isBlank()) item {
                    Card(Modifier.fillMaxWidth().padding(10.dp).clickable { settings = true },
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3C4))) {
                        Text("כדי לחפש טיסות צריך להדביק בהגדרות את מפתח SerpApi. לחץ כאן.", Modifier.padding(14.dp))
                    }
                }
                if (watches.isEmpty()) item {
                    Text("עוד אין חיפושים. לחץ \"חיפוש חדש\" כדי להגדיר יעד, תאריכים, פילטרים ומחיר יעד.",
                        Modifier.padding(16.dp), fontSize = 16.sp)
                }
                items(watches, key = { it.id }) { w ->
                    WatchCard(w, busy = w.id in checking, onOpen = { showing = w.id }, onCheck = { check(w) })
                }
            }
        }

        watches.firstOrNull { it.id == showing }?.let { w ->
            DetailsDialog(
                w, busy = w.id in checking,
                onClose = { showing = null },
                onCheck = { check(w) },
                onCheckAll = { check(w, allDates = true) },
                onEdit = { showing = null; editing = w },
                onDelete = { store.remove(w.id); watches = store.all(); showing = null },
            )
        }
        editing?.let { w ->
            EditDialog(w, isNew = watches.none { it.id == w.id }, checksPerDay = store.checksPerDay, onClose = { editing = null }) { saved ->
                // Changed parameters make the old prices meaningless
                val old = watches.firstOrNull { it.id == saved.id }
                val sameSearch = old != null && old.from == saved.from && old.to == saved.to && old.outbound == saved.outbound &&
                    old.ret == saved.ret && old.adults == saved.adults && old.children == saved.children && old.cabin == saved.cabin &&
                    old.nonstop == saved.nonstop && old.elalOnly == saved.elalOnly && old.flex == saved.flex &&
                    old.windowEnd == saved.windowEnd && old.minDays == saved.minDays && old.maxDays == saved.maxDays
                val final = if (old == null || sameSearch) saved else saved.copy(history = emptyList(), last = null, notifiedPrice = null, combos = emptyList(), cursor = 0)
                store.put(final)
                watches = store.all()
                editing = null
                // A new or changed search: check every date pair once, so the best one is known right away
                if (store.apiKey.isNotBlank() && final.active && final.last == null && !final.expired) check(final, allDates = true)
            }
        }
        if (settings) SettingsDialog(store, onClose = { settings = false; resumes++ })
    }
}

// ======================================================================= Cards

@Composable
private fun WatchCard(w: Watch, busy: Boolean, onOpen: () -> Unit, onCheck: () -> Unit) {
    val last = w.last
    val price = last?.lowest?.let { w.perPax(it) }
    val hit = price != null && w.target > 0 && price <= w.target
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp).clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = when {
            !w.active || w.expired -> Color(0xFFEEEEEE)
            hit -> Color(0xFFE8F5E9)
            else -> Color.White
        }),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(route(w), Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                when {
                    w.expired -> Text("התאריך עבר", color = Color.Gray, fontSize = 13.sp)
                    !w.active -> Text("מושהה", color = Color.Gray, fontSize = 13.sp)
                }
            }
            Text(datesLine(w), fontSize = 14.sp)
            Text(peopleLine(w) + " · " + filtersLine(w), fontSize = 13.sp, color = Color.DarkGray)
            if (w.flex) w.bestCombo()?.let { Text("הכי זול: " + comboDates(it), fontSize = 14.sp, fontWeight = FontWeight.Medium) }
            Recommendation(w)
            Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 4.dp)) {
                Column(Modifier.weight(1f)) {
                    when {
                        price != null -> Row(verticalAlignment = Alignment.Bottom) {
                            Text(money(price), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = if (hit) Green else Color.Black)
                            Text(" לנוסע" + if (w.classicExtra > 0) ", כולל Classic" else "", fontSize = 13.sp, color = Color.Gray)
                        }
                    }
                    when {
                        price != null -> {}
                        last != null && last.error == null -> Text("לא נמצאו טיסות מתאימות", color = Color.Gray)
                        else -> Text("עוד לא נבדק", color = Color.Gray)
                    }
                    Text(
                        (if (w.target > 0) "יעד: ${money(w.target)}" else "בלי מחיר יעד") +
                            (levelText(last?.level)?.let { " · Google: $it" } ?: ""),
                        fontSize = 13.sp, color = if (hit) Green else Color.Gray,
                    )
                    last?.let { Text("נבדק: " + Instant.ofEpochMilli(it.at).atZone(ZoneId.systemDefault()).format(stampFmt), fontSize = 12.sp, color = Color.Gray) }
                    last?.error?.let { Text(it, fontSize = 13.sp, color = Color(0xFFC62828)) }
                }
                OutlinedButton(enabled = !busy && !w.expired, onClick = onCheck) { Text(if (busy) "בודק..." else "בדוק עכשיו") }
            }
        }
    }
}

// ======================================================================= Details

@Composable
private fun DetailsDialog(w: Watch, busy: Boolean, onClose: () -> Unit, onCheck: () -> Unit, onCheckAll: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    val ctx = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmAll by remember { mutableStateOf(false) }
    FullDialog(route(w), onClose) {
        val last = w.last
        Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(datesLine(w), fontSize = 16.sp)
            Text(peopleLine(w) + " · " + filtersLine(w), fontSize = 14.sp, color = Color.DarkGray)
            Text((if (w.target > 0) "מחיר יעד: ${money(w.target)} לנוסע" else "בלי מחיר יעד") +
                (if (w.classicExtra > 0) ". המחירים כוללים תוספת מעבר ל-Classic של ${money(w.bagExtra)} לנוסע." else ""), fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy && !w.expired, onClick = onCheck) { Text(if (busy) "בודק..." else "בדוק עכשיו") }
                OutlinedButton(onClick = { openUrl(ctx, googleUrl(w)) }) { Text("פתח ב-Google Flights") }
            }
            if (w.flex) {
                val n = w.allDates().size
                OutlinedButton(enabled = !busy && !w.expired && n > 0, onClick = {
                    if (confirmAll) { confirmAll = false; onCheckAll() } else confirmAll = true
                }) { Text(if (confirmAll) "לחץ שוב: $n חיפושים מהמכסה" else "בדוק את כל $n התאריכים עכשיו") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onEdit) { Text("עריכה") }
                TextButton(onClick = { if (confirmDelete) onDelete() else confirmDelete = true }) {
                    Text(if (confirmDelete) "לחץ שוב למחיקה" else "מחק", color = Color(0xFFC62828))
                }
            }
            HorizontalDivider()
            if (last?.offers?.isNotEmpty() == true) {
                Text("ההמלצה", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Recommendation(w)
                HorizontalDivider()
            }

            if (last != null) {
                last.error?.let { Text(it, color = Color(0xFFC62828)) }
                val level = levelText(last.level)
                if (level != null || last.typicalLow != null) {
                    Text(
                        listOfNotNull(
                            level?.let { "לפי Google המחיר עכשיו $it" },
                            if (last.typicalLow != null && last.typicalHigh != null) "טווח רגיל: ${money(w.perPaxNoBag(last.typicalLow))} עד ${money(w.perPaxNoBag(last.typicalHigh))} לנוסע, Lite" else null,
                        ).joinToString(". "),
                        fontSize = 14.sp,
                    )
                }
                if (w.flex) FlexTable(w)
                Text(if (w.flex) "הטיסות בתאריכים הזולים" else "הטיסות הזולות", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text("המחירים לנוסע" + (if (w.ret != null) ", הלוך-חזור" else "") + (if (w.classicExtra > 0) ", כולל תוספת ה-Classic" else "") +
                    (if (w.ret != null) ". המחיר הוא של הלוך וחזור. בכל כרטיס מוצגת טיסת ההלוך, והכפתור \"הצג טיסות חזור\" מציג את טיסות החזור שאפשר לשלב איתה (חיפוש אחד)." else "."), fontSize = 12.sp, color = Color.Gray)
                if (last.offers.isEmpty()) Text("לא נמצאו טיסות שמתאימות לפילטרים.", color = Color.Gray)
                val bestDates = w.bestDates()
                last.offers.forEach { o -> OfferRow(o, w, bestDates) }
            } else {
                Text("עוד לא נבדק. לחץ \"בדוק עכשיו\".", color = Color.Gray)
            }

            if (w.history.isNotEmpty()) {
                HorizontalDivider()
                Text("היסטוריית מחירים", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                val hist = w.history.reversed()
                hist.forEachIndexed { i, p ->
                    val now: Int? = p.price
                    val before: Int? = hist.getOrNull(i + 1)?.price
                    val arrow = if (now == null || before == null) "" else if (now < before) " ↓" else if (now > before) " ↑" else ""
                    Row {
                        Text(runCatching { LocalDate.parse(p.day).format(dayFmt) }.getOrDefault(p.day), Modifier.weight(1f), fontSize = 14.sp)
                        Text((p.price?.let { money(w.perPax(it)) } ?: "אין טיסות") + arrow, fontSize = 14.sp,
                            color = when {
                                arrow == " ↓" -> Green
                                arrow == " ↑" -> Color(0xFFC62828)
                                else -> Color.Black
                            })
                    }
                }
            }
        }
    }
}

/** Every date pair of a flexible search with its price, cheapest first; tap one to open it in Google Flights. */
@Composable
private fun FlexTable(w: Watch) {
    val ctx = LocalContext.current
    val known = w.combos.associateBy { it.key }
    val rows = w.allDates().map { (o, r) -> known["$o|${r ?: ""}"] ?: Combo(o, r, null, 0L, null, emptyList()) }
        .sortedWith(compareBy<Combo>({ it.price == null }, { it.price ?: 0 }, { it.out }))
    var open by remember { mutableStateOf<String?>(null) }
    Text("כל התאריכים", fontWeight = FontWeight.Bold, fontSize = 17.sp)
    Text("לחיצה על שורה מציגה את הטיסות בתאריכים האלה.", fontSize = 12.sp, color = Color.Gray)
    rows.forEach { c ->
        val p: Int? = c.price
        Column(Modifier.fillMaxWidth().clickable { open = if (open == c.key) null else c.key }.padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(comboDates(c), Modifier.weight(1f), fontSize = 14.sp)
            Text(
                when {
                    c.at == 0L -> "עוד לא נבדק"
                    p == null -> "אין טיסות"
                    else -> money(w.perPax(p))
                } + if (c.at > 0) "  (" + Instant.ofEpochMilli(c.at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd/MM")) + ")" else "",
                fontSize = 14.sp,
                color = if (p != null && w.target > 0 && w.perPax(p) <= w.target) Green else Color.Black,
            )
        }
        c.offers.firstOrNull()?.let { Text(offerLine(it), fontSize = 12.sp, color = Color.DarkGray, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        if (open == c.key) {
            Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (c.offers.isEmpty()) Text(if (c.at == 0L) "עוד לא נבדק." else "לא נמצאו טיסות.", fontSize = 13.sp, color = Color.Gray)
                c.offers.forEach { o -> OfferRow(o, w, w.copy(flex = false, outbound = c.out, ret = c.ret, last = null)) }
                TextButton(onClick = { openUrl(ctx, c.url ?: googleUrl(w.copy(flex = false, outbound = c.out, ret = c.ret, last = null))) }) {
                    Text("פתח את התאריכים האלה ב-Google Flights")
                }
            }
        }
        }
    }
    HorizontalDivider()
}

/** The cheapest whole trip found: outbound flight and, for a round trip, its return flight. */
@Composable
private fun Recommendation(w: Watch) {
    val last = w.last ?: return
    val out = last.offers.firstOrNull() ?: return
    val back = last.back
    fun leg(name: String, o: Offer) = name + ": " + offerLine(o) + " · " +
        listOf(o.depart, o.arrive).joinToString(" ← ") { s ->
            runCatching { java.time.LocalDateTime.parse(s.replace(' ', 'T')).format(DateTimeFormatter.ofPattern("dd/MM HH:mm")) }.getOrDefault(s)
        }
    Text(leg("הלוך", out), fontSize = 13.sp, color = Color.DarkGray)
    if (w.bestDates().ret != null) {
        if (back != null) Text(leg("חזור", back), fontSize = 13.sp, color = Color.DarkGray)
        else Text("חזור: לחץ על החיפוש ואז \"הצג טיסות חזור\".", fontSize = 13.sp, color = Color.Gray)
    }
}

/** "El Al · LY 2371" (airline and flight numbers of one offer). */
private fun offerLine(o: Offer) = listOf(o.airlines, o.flightNumbers).filter { it.isNotBlank() }.joinToString(" · ")

@Composable
private fun OfferRow(o: Offer, w: Watch, dates: Watch = w) {
    val target = w.target
    val price = w.perPax(o.price)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var back by remember(o) { mutableStateOf<List<Offer>?>(null) }
    var loading by remember(o) { mutableStateOf(false) }
    var error by remember(o) { mutableStateOf<String?>(null) }
    fun time(s: String) = s.substringAfter(' ', s)
    fun day(s: String) = runCatching { LocalDate.parse(s.substringBefore(' ')).format(DateTimeFormatter.ofPattern("dd/MM")) }.getOrDefault("")
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Column(Modifier.padding(10.dp)) {
            if (dates.ret != null) Text("הלוך", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Blue)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(money(price), fontWeight = FontWeight.Bold, fontSize = 18.sp, color = if (target > 0 && price <= target) Green else Color.Black)
                Spacer(Modifier.width(10.dp))
                Text(o.airlines, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text("יציאה ${day(o.depart)} ${time(o.depart)} · נחיתה ${day(o.arrive)} ${time(o.arrive)}", fontSize = 14.sp)
            Text(
                listOf(
                    when (o.stops) { 0 -> "ישירה"; 1 -> "עצירה אחת"; else -> "${o.stops} עצירות" },
                    if (o.minutes > 0) "%d:%02d שעות".format(o.minutes / 60, o.minutes % 60) else "",
                    o.flightNumbers,
                ).filter { it.isNotBlank() }.joinToString(" · "),
                fontSize = 13.sp, color = Color.Gray,
            )
            if (dates.ret != null && o.token.isNotBlank()) {
                val list = back
                if (list == null) {
                    TextButton(enabled = !loading, onClick = {
                        loading = true; error = null
                        scope.launch {
                            try {
                                val store = WatchStore(ctx)
                                back = SerpApi.returns(store.apiKey, dates, store.currency, o.token)
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                error = (e as? FlightException)?.message ?: "אין חיבור לאינטרנט. אם זה חוזר, הפעל בדיקה חדשה ונסה שוב."
                            } finally {
                                loading = false
                            }
                        }
                    }) { Text(if (loading) "מחפש..." else "הצג טיסות חזור (חיפוש אחד)") }
                    error?.let { Text(it, fontSize = 13.sp, color = Color(0xFFC62828)) }
                } else {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    Text("חזור", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Blue)
                    if (list.isEmpty()) Text("לא נמצאו טיסות חזור מתאימות.", fontSize = 13.sp, color = Color.Gray)
                    list.take(6).forEach { r ->
                        val total = w.perPax(r.price)
                        Column(Modifier.padding(vertical = 3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(money(total), fontWeight = FontWeight.Bold, fontSize = 15.sp,
                                    color = if (target > 0 && total <= target) Green else Color.Black)
                                Spacer(Modifier.width(8.dp))
                                Text(offerLine(r), Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text("יציאה ${day(r.depart)} ${time(r.depart)} · נחיתה ${day(r.arrive)} ${time(r.arrive)}" +
                                when (r.stops) { 0 -> " · ישירה"; 1 -> " · עצירה אחת"; else -> " · ${r.stops} עצירות" },
                                fontSize = 13.sp, color = Color.Gray)
                        }
                    }
                    Text("המחיר ליד כל טיסת חזור הוא של הלוך וחזור יחד, לנוסע.", fontSize = 12.sp, color = Color.Gray)
                }
            }
        }
    }
}

// ======================================================================= Edit

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditDialog(start: Watch, isNew: Boolean, checksPerDay: Int, onClose: () -> Unit, onSave: (Watch) -> Unit) {
    var w by remember { mutableStateOf(start) }
    var targetText by remember { mutableStateOf(if (start.target > 0) start.target.toString() else "") }
    var bagText by remember { mutableStateOf(if (start.bagExtra > 0) start.bagExtra.toString() else "") }
    var pickAirport by remember { mutableStateOf<Boolean?>(null) }   // true: from, false: to
    var pickDate by remember { mutableStateOf<Boolean?>(null) }      // true: outbound, false: return
    val problem = when {
        w.to.length != 3 -> "בחר יעד."
        w.from == w.to -> "המוצא והיעד זהים."
        w.outbound.isBefore(LocalDate.now()) -> "תאריך היציאה כבר עבר."
        !w.flex && w.ret != null && w.ret!!.isBefore(w.outbound) -> "תאריך החזרה לפני תאריך היציאה."
        w.flex && (w.windowEnd ?: w.outbound).isBefore(w.outbound) -> "סוף טווח היציאה לפני תחילתו."
        w.flex && w.minDays > w.maxDays -> "המשך המינימלי ארוך מהמקסימלי."
        else -> null
    }

    FullDialog(if (isNew) "חיפוש חדש" else "עריכת חיפוש", onClose) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Label("מסלול")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { pickAirport = true }, Modifier.weight(1f)) { Text("מ: " + placeName(w.from)) }
                OutlinedButton(onClick = { pickAirport = false }, Modifier.weight(1f)) { Text("אל: " + (if (w.to.isBlank()) "בחר" else placeName(w.to))) }
            }

            Label("תאריכים")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("הלוך-חזור", Modifier.weight(1f))
                Switch(checked = w.ret != null, onCheckedChange = { on -> w = w.copy(ret = if (on) w.outbound.plusDays(7) else null) })
            }
            SwitchRow("תאריכים גמישים", w.flex) { on ->
                w = w.copy(flex = on, windowEnd = if (on) (w.windowEnd ?: w.outbound.plusDays(7)) else w.windowEnd)
            }
            if (!w.flex) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { pickDate = true }, Modifier.weight(1f)) { Text("יציאה: " + w.outbound.format(dayFmt)) }
                    if (w.ret != null) OutlinedButton(onClick = { pickDate = false }, Modifier.weight(1f)) { Text("חזרה: " + w.ret!!.format(dayFmt)) }
                }
            } else {
                Text("יציאה בין", fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { pickDate = true }, Modifier.weight(1f)) { Text(w.outbound.format(dayFmt)) }
                    OutlinedButton(onClick = { pickDate = false }, Modifier.weight(1f)) { Text((w.windowEnd ?: w.outbound).format(dayFmt)) }
                }
                if (w.ret != null) {
                    Stepper("משך מינימלי (ימים)", w.minDays, 1, 60) { w = w.copy(minDays = it, maxDays = maxOf(it, w.maxDays)) }
                    Stepper("משך מקסימלי (ימים)", w.maxDays, 1, 60) { w = w.copy(maxDays = it, minDays = minOf(it, w.minDays)) }
                }
                Stepper("מינימום תאריכים לבדיקה", w.perRun, 1, 10) { w = w.copy(perRun = it) }
                val n = w.copy(outbound = maxOf(w.outbound, LocalDate.now())).allDates().size
                val rounds = if (n == 0) 0 else (n + w.perRun - 1) / w.perRun
                Text(
                    "$n צירופי תאריכים" + (if (n >= Watch.MAX_COMBOS) " (המקסימום)" else "") +
                        ". כל צירוף הוא חיפוש אחד מהמכסה. בשמירה כל הצירופים נבדקים פעם אחת. " +
                        "בבדיקה האוטומטית האפליקציה בודקת בתורם כמה צירופים שהמכסה החודשית מאפשרת, " +
                        "ולפחות ${minOf(w.perRun, n)}, כך שכל הצירופים מתעדכנים לכל המאוחר פעם ב-$rounds בדיקות. אין צורך לשנות את המספר הזה.",
                    fontSize = 13.sp, color = Color.Gray,
                )
            }

            Label("נוסעים ומחלקה")
            Stepper("מבוגרים", w.adults, 1, 9) { w = w.copy(adults = it) }
            Stepper("ילדים (2 עד 11)", w.children, 0, 8) { w = w.copy(children = it) }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                cabinNames.forEach { (n, name) ->
                    FilterChip(selected = w.cabin == n, onClick = { w = w.copy(cabin = n) }, label = { Text(name) })
                }
            }

            Label("פילטרים")
            SwitchRow("אל על בלבד", w.elalOnly) { w = w.copy(elalOnly = it) }
            SwitchRow("טיסות ישירות בלבד", w.nonstop) { w = w.copy(nonstop = it) }

            Label("מחיר יעד")
            OutlinedTextField(
                value = targetText,
                onValueChange = { t -> targetText = t.filter { it.isDigit() }.take(7) },
                label = { Text("${Money.symbol} לנוסע") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            Text("תקבל התראה כשהמחיר הזול ביותר לנוסע" + (if (w.cabin == 1) ", כולל תוספת ה-Classic," else "") + " יהיה במחיר הזה או פחות.", fontSize = 13.sp, color = Color.Gray)
            if (w.cabin != 1) Text("במחלקת ${cabinNames[w.cabin]} אין כרטיס Lite: המזוודה כבר כלולה במחיר, ולכן לא מתווספת תוספת Classic.", fontSize = 13.sp, color = Color.Gray)
            if (w.cabin == 1) {
            Label("מעבר ל-Classic")
            OutlinedTextField(
                value = bagText,
                onValueChange = { t -> bagText = t.filter { it.isDigit() }.take(5) },
                label = { Text("תוספת Lite ל-Classic לנוסע, ${Money.symbol}" + if (w.ret != null) " (הלוך וחזור יחד)" else "") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            Text("Google Flights מציג את המחיר הזול ביותר, שבאל על הוא בדרך כלל Lite בלי מזוודה. " +
                "כתוב כאן כמה עולה המעבר מ-Lite ל-Classic (מזוודה ובחירת מושב), והסכום יתווסף לכל מחיר. השאר ריק אם אין צורך.",
                fontSize = 13.sp, color = Color.Gray)
            }
            SwitchRow("בדיקה יומית פעילה", w.active) { w = w.copy(active = it) }

            problem?.let { Text(it, color = Color(0xFFC62828)) }
            Button(
                enabled = problem == null,
                onClick = { onSave(w.copy(target = targetText.toIntOrNull() ?: 0, bagExtra = bagText.toIntOrNull() ?: 0)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (isNew) "שמור ובדוק עכשיו" else "שמור") }
        }
    }

    pickAirport?.let { from ->
        AirportDialog(onClose = { pickAirport = null }) { code ->
            w = if (from) w.copy(from = code) else w.copy(to = code)
            pickAirport = null
        }
    }
    pickDate?.let { outbound ->
        val initial = if (outbound) w.outbound else if (w.flex) (w.windowEnd ?: w.outbound) else (w.ret ?: w.outbound)
        val state = rememberDatePickerState(initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        DatePickerDialog(
            onDismissRequest = { pickDate = null },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { ms ->
                        val d = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                        w = when {
                            outbound && w.flex -> {
                                val span = java.time.temporal.ChronoUnit.DAYS.between(w.outbound, w.windowEnd ?: w.outbound).coerceAtLeast(0)
                                w.copy(outbound = d, windowEnd = d.plusDays(span), ret = w.ret?.let { d.plusDays(w.minDays.toLong()) })
                            }
                            outbound -> {
                                val keep = w.ret?.let { r -> java.time.temporal.ChronoUnit.DAYS.between(w.outbound, r) }
                                w.copy(outbound = d, ret = keep?.let { d.plusDays(it.coerceAtLeast(0)) })
                            }
                            w.flex -> w.copy(windowEnd = d)
                            else -> w.copy(ret = d)
                        }
                    }
                    pickDate = null
                }) { Text("אישור") }
            },
            dismissButton = { TextButton(onClick = { pickDate = null }) { Text("ביטול") } },
        ) { DatePicker(state = state) }
    }
}

@Composable
private fun Label(text: String) = Text(text, fontWeight = FontWeight.Bold, color = Blue, fontSize = 15.sp)

@Composable
private fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), fontSize = 16.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Stepper(text: String, value: Int, min: Int, max: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), fontSize = 16.sp)
        OutlinedButton(enabled = value > min, onClick = { onChange(value - 1) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text("−") }
        Text("$value", Modifier.width(36.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        OutlinedButton(enabled = value < max, onClick = { onChange(value + 1) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text("+") }
    }
}

@Composable
private fun AirportDialog(onClose: () -> Unit, onPick: (String) -> Unit) {
    var q by remember { mutableStateOf("") }
    val code = q.trim().uppercase().takeIf { it.length == 3 && it.all { c -> c in 'A'..'Z' } }
    val matches = airports.filter { (c, n) -> q.isBlank() || c.contains(q.trim(), ignoreCase = true) || n.contains(q.trim()) }
    FullDialog("בחירת שדה תעופה", onClose) {
        Column(Modifier.padding(10.dp)) {
            OutlinedTextField(
                value = q, onValueChange = { q = it.take(30) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("עיר בעברית או קוד שדה באנגלית (למשל JFK)") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
            )
            if (code != null && airports.none { it.first == code }) {
                TextButton(onClick = { onPick(code) }) { Text("השתמש בקוד $code") }
            }
            LazyColumn {
                items(matches, key = { it.first }) { (c, n) ->
                    Row(Modifier.fillMaxWidth().clickable { onPick(c) }.padding(vertical = 12.dp, horizontal = 6.dp)) {
                        Text(n, Modifier.weight(1f), fontSize = 16.sp)
                        Text(c, color = Color.Gray)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

// ======================================================================= Settings

private fun hhmm(m: Int) = "%02d:%02d".format(m / 60, m % 60)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsDialog(store: WatchStore, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf(store.apiKey) }
    var show by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var notify by remember { mutableStateOf(store.notify) }
    var currency by remember { mutableStateOf(store.currency) }
    var perDay by remember { mutableIntStateOf(store.checksPerDay) }
    var t1 by remember { mutableIntStateOf(store.time1) }
    var t2 by remember { mutableIntStateOf(store.time2) }
    var pickTime by remember { mutableIntStateOf(0) }
    var drops by remember { mutableStateOf(store.dropAlerts) }
    var summary by remember { mutableStateOf(store.dailySummary) }
    var busy by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("הגדרות") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("מפתח SerpApi", fontWeight = FontWeight.Bold)
                Text("ההרשמה חינמית, עם מכסת חיפושים חודשית. המפתח נשמר רק בטלפון הזה.", fontSize = 13.sp, color = Color.Gray)
                OutlinedTextField(
                    value = key, onValueChange = { key = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("API key") },
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "הסתר" else "הצג") } },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy && key.isNotBlank(), onClick = {
                        busy = true
                        store.apiKey = key
                        scope.launch {
                            status = try {
                                val (l, total) = SerpApi.searchesLeft(key)
                                "המפתח תקין. נשארו $l מתוך $total חיפושים החודש."
                            } catch (e: Exception) {
                                (e as? FlightException)?.message ?: "לא הצלחתי לבדוק. בדוק את החיבור לאינטרנט."
                            }
                            busy = false
                        }
                    }) { Text(if (busy) "בודק..." else "שמור ובדוק") }
                    TextButton(onClick = { openUrl(ctx, "https://serpapi.com/manage-api-key") }) { Text("איפה המפתח?") }
                }
                status?.let { Text(it, fontSize = 14.sp) }
                HorizontalDivider()
                Text("מטבע", fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("USD" to "דולר $", "ILS" to "שקל ₪").forEach { (c, name) ->
                        FilterChip(selected = currency == c, onClick = {
                            currency = c
                            store.currency = c
                            Money.symbol = Money.of(c)
                        }, label = { Text(name) })
                    }
                }
                Text("החלפת מטבע מוחקת את המחירים שנשמרו. מחירי היעד לא מומרים, עדכן אותם בעצמך.", fontSize = 12.sp, color = Color.Gray)
                HorizontalDivider()
                Text("בדיקה אוטומטית", fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "פעם ביום", 2 to "פעמיים ביום").forEach { (n, name) ->
                        FilterChip(selected = perDay == n, onClick = {
                            perDay = n
                            store.checksPerDay = n
                            PriceWorker.scheduleNext(ctx.applicationContext, androidx.work.ExistingWorkPolicy.REPLACE)
                        }, label = { Text(name) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { pickTime = 1 }) { Text("שעה: " + hhmm(t1)) }
                    if (perDay == 2) OutlinedButton(onClick = { pickTime = 2 }) { Text("שעה: " + hhmm(t2)) }
                }
                Text(if (perDay == 2) "כל חיפוש פעיל צורך כ-60 חיפושים בחודש." else "כל חיפוש פעיל צורך כ-30 חיפושים בחודש.",
                    fontSize = 12.sp, color = Color.Gray)
                Text("התראות", fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("כשהמחיר מגיע ליעד", Modifier.weight(1f))
                    Switch(checked = notify, onCheckedChange = { notify = it; store.notify = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("על כל ירידה במחיר", Modifier.weight(1f))
                    Switch(checked = drops, onCheckedChange = { drops = it; store.dropAlerts = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("סיכום בסוף כל בדיקה", Modifier.weight(1f))
                    Switch(checked = summary, onCheckedChange = { summary = it; store.dailySummary = it })
                }
                Text("כל בדיקה, אוטומטית או \"בדוק עכשיו\", היא חיפוש אחד מהמכסה. הבדיקה האוטומטית מדלגת על חיפוש שנבדק בשעות האחרונות.",
                    fontSize = 13.sp, color = Color.Gray)
                Text("גרסה ${BuildConfig.VERSION_NAME}", fontSize = 13.sp, color = Color.Gray)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("סגור") } },
    )
    if (pickTime != 0) {
        val start = if (pickTime == 1) t1 else t2
        val state = rememberTimePickerState(initialHour = start / 60, initialMinute = start % 60, is24Hour = true)
        AlertDialog(
            onDismissRequest = { pickTime = 0 },
            title = { Text("שעת בדיקה") },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    val m = state.hour * 60 + state.minute
                    if (pickTime == 1) { t1 = m; store.time1 = m } else { t2 = m; store.time2 = m }
                    PriceWorker.scheduleNext(ctx.applicationContext, androidx.work.ExistingWorkPolicy.REPLACE)
                    pickTime = 0
                }) { Text("אישור") }
            },
            dismissButton = { TextButton(onClick = { pickTime = 0 }) { Text("ביטול") } },
        )
    }
}

// ======================================================================= Shared

@Composable
private fun FullDialog(title: String, onClose: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Back) {
            Column {
                Row(Modifier.fillMaxWidth().background(Blue).padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f).padding(horizontal = 8.dp), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = onClose) { Icon(Icons.Default.Close, "סגור", tint = Color.White) }
                }
                content()
            }
        }
    }
}

@Composable
private fun UpdateBanner() {
    val ctx = LocalContext.current
    var info by remember { mutableStateOf<Updater.Info?>(null) }
    val owner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    var resumes by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumes++
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(resumes) { info = withContext(Dispatchers.IO) { Updater.check() } }
    val u = info ?: return
    Card(Modifier.fillMaxWidth().padding(6.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3C4))) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("יש גרסה חדשה: ${u.versionName}", Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Button(onClick = { Updater.open(ctx, u) }) { Text("עדכן") }
        }
    }
}
