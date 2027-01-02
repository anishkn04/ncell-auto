package com.ncell.mod

import com.ncell.mod.core.NepalTime
import com.ncell.mod.core.NcellException
import com.ncell.mod.api.AccountApi.ResolvedDeeplink
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.time.*
import java.time.format.DateTimeFormatter

val zone: ZoneId = ZoneId.of("Asia/Kathmandu")
const val DAY = 86_400_000L
fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
fun stamp(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone)
    .format(DateTimeFormatter.ofPattern("d MMM, HH:mm"))
fun start(ms: Long) = day(ms).atTime(0, 5).atZone(zone).toInstant().toEpochMilli()
fun resumeAfterTomorrow(now: Long) =
    day(now).plusDays(2).atTime(0,5).atZone(zone).toInstant().toEpochMilli()

// Keep the raw deadline for Undo. Also catch work that was due today but ran late.
fun applySkip(now: Long, due: Long, resume: Long): Long {
    if (resume <= now || due >= resume) return due
    val skippedMidnight = day(resume).minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return if (maxOf(now,due) >= skippedMidnight) resume else due
}

fun acceptsDaily(pack: Pack, pin: String?, awaitingFirst: Boolean) =
    pack.daily && (if (pin == null) awaitingFirst else pin == pack.identity)

private fun <T> readDaily(call: () -> T) = runCatching(call).onFailure {
    if (it is NcellException.NotLoggedIn || it is NcellException.SessionExpired) throw it
}

fun dailyPreview(now: Long, last: Long, resume: Long, skipUntil: Long?,
                 catalog: () -> Candidate?, recent: () -> List<Record>): Preview {
    if (skipUntil != null) {
        val eligible = nextDue(now,last,true)
        return Preview(null,maxOf(skipUntil,eligible),"Scheduled · Daily 100 MB",eligible)
    }
    val offer = readDaily(catalog)
    val candidate = offer.getOrNull()
    val records = readDaily(recent)
    val prior = records.getOrDefault(emptyList()).latestDaily(candidate?.pack)
    val eligible = nextDue(now,maxOf(last,prior),true)
    val checkAt = when {
        candidate != null || eligible > now -> eligible
        offer.isFailure -> now + 1_800_000
        else -> now + 3_600_000
    }
    val due = applySkip(now,checkAt,resume)
    val message = when {
        offer.isFailure -> "Couldn’t check Daily 100 MB"
        candidate == null -> "Waiting for the free 100 MB offer"
        due > now -> "Eligible from ${stamp(due)}"
        records.isFailure -> "History unavailable"
        else -> "Ready · Rs. 0"
    }
    return Preview(candidate,due,message,checkAt,historyVerified=records.isSuccess)
}

fun coordinated(own: Long, data: Long?): Long =
    if (data != null && day(data) == day(own)) maxOf(data,own) else own

fun compareAppVersions(a: String, b: String): Int {
    fun parsed(raw: String): Pair<List<Int>, Int> {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val base = clean.substringBefore('-')
        val revision = Regex("(?i)(?:^|-|\\.)auto\\.(\\d+)$").find(clean)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        return base.split('.').map { it.toIntOrNull() ?: 0 } to (revision ?: 0)
    }
    val (pa, ra) = parsed(a)
    val (pb, rb) = parsed(b)
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val va = pa.getOrElse(i) { 0 }
        val vb = pb.getOrElse(i) { 0 }
        if (va != vb) return va.compareTo(vb)
    }
    return ra.compareTo(rb)
}

fun nextDue(now: Long, last: Long, daily: Boolean): Long {
    if (last <= 0 || day(last) < day(now).minusDays(1)) return start(now)
    val tomorrow = start(last) + DAY
    return if (daily) maxOf(tomorrow, last + DAY + 60_000) else tomorrow
}

fun JSONObject?.field(vararg keys: String): String =
    keys.firstNotNullOfOrNull { key -> this?.opt(key)?.toString()?.trim()
        ?.takeUnless { it == "null" || it.isBlank() } }.orEmpty()
fun JSONArray.rows() = (0 until length()).map { getJSONObject(it) }
fun JSONObject.array(vararg keys: String) = keys.firstNotNullOfOrNull { optJSONArray(it) }

private fun amount(raw: String): BigDecimal? =
    raw.takeIf { it.matches(Regex("""[0-9]{1,8}(\.[0-9]{1,6})?""")) }
        ?.toBigDecimal()?.stripTrailingZeros()

private val dailySize = Regex("""(?i)(?<![\d.])100\s*MB\b""")

data class Pack(
    val code: String, val name: String, val title: String, val price: BigDecimal,
    val validity: String, val detail: String, val category: Long,
    val shake: String = "", val link: ResolvedDeeplink? = null, val term: Int = 0
) {
    val free get() = price.signum() == 0
    val daily get() = free && code == "5021027" && shake.isEmpty() &&
        dailySize.containsMatchIn("$title $name")
    val identity get() = "$code|$name|$title"
}

fun parsePack(p: JSONObject, category: Long, offer: JSONObject? = null,
              link: ResolvedDeeplink? = null): Pack? {
    val tech = p.optJSONObject("techInfo")
    val display = p.optJSONObject("displayInfo") ?: p.optJSONArray("displayInfo")?.optJSONObject(0)
    val code = tech.field("subscriptionCode").ifEmpty { p.field("subscriptionCode") }
    val name = p.field("ncellName","productName").ifEmpty { display.field("displayName") }
    if (code.isBlank() || name.isBlank()) return null
    val prices = listOfNotNull(p.optJSONObject("productOfferingPrice")) +
        p.optJSONArray("productOfferingPriceList")?.rows().orEmpty()
    val base = prices.map {
        val n = amount(it.field("price")) ?: return null
        val unit = it.field("priceUom").uppercase()
        if (unit !in setOf("", "NPR", "RS", "RS.") && !(unit == "FREE" && n.signum() == 0)) return null
        n
    }.distinct().singleOrNull() ?: return null
    val id = offer.field("shakeOfferId","id")
    var effective = base
    if (offer != null) {
        if (id.isEmpty()) return null
        val discounts = listOf("discountedPrice", "offerAmount").filter { !offer.isNull(it) }
            .map { amount(offer.field(it)) ?: return null }.distinct()
        if (discounts.size > 1) return null
        effective = discounts.firstOrNull() ?: base
        if (effective.signum() != 0 || (base.signum() > 0 && offer.isNull("discountedPrice"))) return null
        if (discounts.isEmpty() && !offer.isNull("price") && amount(offer.field("price")) != base) return null
        if (discounts.isEmpty() && !offer.isNull("originalPrice") && amount(offer.field("originalPrice")) != base) return null
        val expiry = offer.field("expiryTime", "offerEndDate")
        if (expiry.isNotEmpty()) {
            val end = expiry.toLongOrNull()?.let { if (it < 10000000000L) it*1000 else it }
                ?: NepalTime.parseDate(expiry)?.time ?: return null
            if (end <= System.currentTimeMillis()+30_000) return null
        }
    }
    val detail = display.field("description").ifEmpty { p.field("description") }
        .replace(Regex("<[^>]*>")," ").replace(Regex("""\s+""")," ").trim()
    val title = display.field("displayName").ifEmpty { name }
    val terms = p.array("productOfferingTerms", "offeringTerms")?.toString().orEmpty()
    if (effective.signum() == 0 && (Regex("(?i)auto.?renew|recurring|recharg[e] required")
            .containsMatchIn("$detail $title $terms") || p.optBoolean("autoRenew") || tech?.optBoolean("autoRenew") == true)) return null
    return Pack(code,name,title,effective,"${tech.field("validity")} ${tech.field("validityUom")}".trim(),
        detail,category,id,link,if (offer != null && terms.contains("inapp_loyalty",true)) 1 else 0)
}

data class Record(val name: String, val code: String, val time: Long)
fun history(json: JSONObject): List<Record> {
    val root = json.optJSONObject("productSubscriptionHistoryResponse") ?: json
    val list = json.optJSONArray("productSubscriptionHistoryResponse") ?: root.array("subscriptionHistoryList","productSubscriptionHistoryList","historyList")
        ?: error("Ncell did not return pack history")
    check(list.length() < 100) { "History is incomplete" }
    return list.rows().map { row ->
        val date = row.field("subscribedDate","transactionDate","date")
        val name = row.field("productName","ncellName","displayName")
        val code = row.field("subscriptionCode")
        check(code.isNotBlank() || name.isNotBlank()) { "Unidentified pack in recent history" }
        val at = NepalTime.parseDate(date)?.time ?: error("Unrecognized history time")
        check(at > 0L) { "Invalid history time" }
        Record(name,code,if (date.contains(':')) at else start(at)+DAY-300001)
    }
}
fun List<Record>.latestDaily(pack: Pack?): Long = if (pack != null) latest(pack) else
    filter { it.code == "5021027" || dailySize.containsMatchIn(it.name) }.maxOfOrNull { it.time } ?: 0L

fun List<Record>.latest(pack: Pack): Long = filter {
    it.code == pack.code || it.name.equals(pack.name,true) || it.name.equals(pack.title,true) ||
        (pack.daily && Regex("""(?i)(?<!\d)100\s*MB\b""").containsMatchIn(it.name))
}.maxOfOrNull { it.time } ?: 0L

// Persist the reservation before dispatch. An ambiguous transport result must never replay a POST.
fun dispatch(live: Boolean, automatic: Boolean, pack: Pack, reserved: Boolean,
             reserve: () -> Boolean, send: () -> Unit): Boolean {
    if (!live || reserved || (automatic && (!pack.free || (!pack.daily && pack.shake.isEmpty())))) return false
    check(reserve()) { "Could not save the attempt" }
    send()
    return true
}
