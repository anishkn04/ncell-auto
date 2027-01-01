package com.ncell.mod

import android.app.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.*
import com.ncell.mod.api.*
import com.ncell.mod.core.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class AutoApp : Application() {
    val store by lazy { SessionStore(this) }
    val auth by lazy { AuthManager(store) }
    val lock = Any()
    fun claims(number: String) = Claims(this, number)
}

enum class Reward(val label: String) { DATA("Daily 100 MB"), SHAKE("Shake & Win") }

data class Candidate(val pack: Pack, val raw: JSONObject)
data class Preview(
    val candidate: Candidate?,
    val due: Long,
    val note: String,
    val eligible: Long = due,
    val savedPin: String? = null,
    val historyVerified: Boolean = true,
)

class Claims(private val app: AutoApp, private val number: String) {
    val prefs = app.getSharedPreferences("claims_$number", Context.MODE_PRIVATE)
    private val auth get() = app.auth
    private val now get() = System.currentTimeMillis()
    fun enabled(r: Reward) = prefs.getBoolean(r.name,false)
    fun note(r: Reward) = prefs.getString("note$r",null) ?: "Off"
    fun due(r: Reward) = prefs.getLong("due$r",0)
    fun resumeAt() = prefs.getLong("resumeData",0L)
    fun setResumeAt(time: Long) {
        if (!active() || !enabled(Reward.DATA)) return
        prefs.edit().putLong("resumeData",time).remove("skipFromOff").apply()
        schedule()
    }

    fun scheduled(r: Reward): Long {
        if (prefs.getBoolean("skipFromOff",false) && now < resumeAt()) {
            return if (r == Reward.DATA) maxOf(due(r),resumeAt()) else due(r)
        }
        if (r == Reward.DATA) return applySkip(now,due(r),resumeAt())
        // Keep Shake on its usual schedule even when data skips a day.
        val data = if (r == Reward.SHAKE && enabled(Reward.DATA)) due(Reward.DATA) else null
        return coordinated(due(r),data)
    }
    private fun last(r: Reward) = prefs.getLong("last$r",0)
    private fun active() = app.store.activeMsisdnHint() == number
    private fun <T> read(call: (AccountSession) -> T): T = auth.authenticated {
        check(it.msisdn == number) { "Account changed" }
        call(it)
    }

    fun toggle(r: Reward, preview: Preview?, skipUntil: Long? = null) {
        check(active())
        val on = preview != null
        val edit = prefs.edit().putBoolean(r.name,on)
        if (on) {
            val check = requireNotNull(preview)
            if (r == Reward.DATA) {
                val pin = check.candidate?.pack?.identity ?: requireNotNull(check.savedPin)
                edit.putString("pin",pin)
            }
            if (skipUntil != null) {
                require(r == Reward.DATA && skipUntil > now)
                edit.putLong("resumeData",skipUntil).putBoolean("skipFromOff",true)
            }
            edit.putLong("due$r", check.eligible).putString("note$r",
                if (skipUntil != null) "Scheduled · Daily 100 MB" else check.note)
        }
        edit.apply()
        schedule()
    }

    fun schedule(fromWorker: Boolean = false) {
        if (!active()) return
        val wm = WorkManager.getInstance(app)
        val next = Reward.entries.filter(::enabled).minOfOrNull(::scheduled)
        if (next == null) {
            wm.cancelUniqueWork("claims")
            wm.cancelUniqueWork("safety")
            return
        }
        val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        // A periodic wake-up recovers if Android kills the process between saving a result and scheduling.
        wm.enqueueUniquePeriodicWork("safety",ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ClaimWorker>(6,TimeUnit.HOURS).setConstraints(online)
                .setInputData(workDataOf("watchdog" to true)).setInitialDelay(6,TimeUnit.HOURS).build())
        wm.enqueueUniqueWork("claims", if (fromWorker) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ClaimWorker>().setConstraints(online)
                .setInitialDelay((next-now).coerceAtLeast(0),TimeUnit.MILLISECONDS).build())
    }

    private fun data(): Candidate? {
        val cats = read(AccountApi::queryCategories).rows().filter { it.field("name") == "GSM_DATA" }
        val items = cats.flatMap { cat ->
            val id = cat.getLong("id")
            read { AccountApi.categoryPlans(it,id) }.rows().mapNotNull { raw ->
                parsePack(raw,id)?.takeIf { it.daily }?.let { Candidate(it,raw) }
            }
        }
        if (items.isNotEmpty()) return items.singleOrNull()
        // Keep the original decimal value: Lite rounds campaign prices for display.
        return read(AccountApi::bestOffers).rows().mapNotNull { campaign ->
            val raw = AccountApi.normalizeBestOffer(campaign)
            raw.getJSONObject("productOfferingPrice").put("price",campaign.field("price"))
            parsePack(raw,0)?.takeIf { it.daily }?.let { Candidate(it,raw) }
        }.singleOrNull()
    }

    private fun shake(): Candidate? {
        val json = read(AccountApi::shakeOffers)
        val offers = json.array("availableShakeOffers","shakeOffersList","shakeOffers")
            ?: json.optJSONObject("payload")?.array("availableShakeOffers","shakeOffersList")
            ?: return null
        return offers.rows().firstNotNullOfOrNull { offer ->
            var link: AccountApi.ResolvedDeeplink? = null
            var raw = offer.optJSONObject("queryDataPackage")
            if (raw == null || raw.optJSONObject("techInfo").field("subscriptionCode").isEmpty()) {
                val url = offer.field("deeplink")
                if (url.isBlank()) return@firstNotNullOfOrNull null
                val resolved = AccountApi.resolveProductDeeplink(url) ?: return@firstNotNullOfOrNull null
                if (resolved.linkId.isEmpty()) return@firstNotNullOfOrNull null
                link = resolved
                raw = read { AccountApi.productByCode(it,resolved.productCode) }
            }
            val product = requireNotNull(raw)
            parsePack(product,-1,offer,link)?.let { Candidate(it,product) }
        }
    }

    private fun recent() = history(read { HistoryApi.packHistory(it,days=3,pageSize=100) })

    // A claimed pack can vanish from the catalog. Only schedule a future lookup
    // from a saved identity. The worker still requires a fresh candidate to submit.
    fun setupPreview(r: Reward): Preview {
        val live = preview(r)
        if (r != Reward.DATA || live.candidate != null) return live
        val pin = prefs.getString("pin",null) ?: return live
        val eligible = savedDataDue(now,last(r),pin) ?: return live
        val due = applySkip(now,eligible,resumeAt())
        return Preview(null,due,"Daily 100 MB is unavailable now. Recheck the saved free pack (5021027) from ${stamp(due)}.",eligible,pin)
    }

    fun preview(r: Reward): Preview {
        val candidate = if (r == Reward.DATA) data() else shake()
        if (candidate == null) return Preview(null,now+3_600_000,"No verified free offer")
        val pack = candidate.pack
        // Ncell sometimes returns a successful history response with no history
        // list, or a transient HTTP error. Still preview the live offer and make
        // the uncertainty explicit. A successful activation is persisted locally.
        val records = runCatching { recent() }
        val prior = maxOf(last(r),records.getOrDefault(emptyList()).latest(pack))
        if (r == Reward.SHAKE) {
            val blocked = app.getSharedPreferences("ncell_mod_prefs",Context.MODE_PRIVATE)
                .getString("shake_blocked_$number","{}")
            val until = JSONObject(blocked ?: "{}").optLong(pack.shake,0)
            if (until > now) return Preview(candidate,until,"Already claimed · check after ${stamp(until)}")
        }
        val eligible = nextDue(now,prior,r == Reward.DATA)
        val due = if (r == Reward.DATA) applySkip(now,eligible,resumeAt()) else eligible
        val message = when {
            !records.isSuccess -> "History unavailable · ${records.exceptionOrNull()?.message.orEmpty().take(90)}"
            due > now -> "Eligible from ${stamp(due)}"
            else -> "Ready · Rs. 0"
        }
        return Preview(candidate,due,message,eligible,historyVerified=records.isSuccess)
    }

    private fun report(r: Reward, text: String, next: Long, notify: Boolean = false) {
        val changed = note(r) != text
        check(prefs.edit().putString("note$r",text).putLong("due$r",next).commit())
        if (!notify || !changed || !active()) return
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) return
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("claims","Free claims",NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(app,0,android.content.Intent(app, MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        manager.notify(81+r.ordinal,Notification.Builder(app,"claims").setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(r.label).setContentText(text).setContentIntent(open).setAutoCancel(true).build())
    }

    // Share the once-only reservation with the original manual free claim buttons.
    fun manual(r: Reward, send: () -> JSONObject): JSONObject = manual(r,null,send)

    fun manual(r: Reward, pack: Pack?, send: () -> JSONObject): JSONObject = synchronized(app.lock) {
        check(active()) { "Account changed" }
        val at = now
        val daily = r == Reward.DATA
        check(nextDue(at,last(r),daily)<=at) { "Already attempted. Check pack history." }
        check(prefs.edit().putLong("last$r",at).putLong("due$r",nextDue(at,at,daily))
            .putString("note$r","Manual attempt · check history").commit())
        send().also {
            val done = now
            val edit = prefs.edit()
            if (daily && pack?.daily == true) edit.putString("pin",pack.identity)
            edit.putLong("last$r",done).putLong("due$r",nextDue(done,done,daily))
                .putString("note$r","Claimed manually · ${stamp(done)}").commit()
        }
    }

    fun run(stopped: () -> Boolean) = synchronized(app.lock) {
        val batch = Reward.entries.filter { enabled(it) && scheduled(it) <= now }
        for (r in batch) {
            if (!enabled(r) || !active() || stopped() || scheduled(r)>now) continue
            try {
                val result = preview(r)
                val candidate = result.candidate
                if (candidate == null || result.due > now) {
                    report(r,result.note,result.due,candidate == null)
                    continue
                }
                val p = candidate.pack
                if (r == Reward.DATA && p.identity != prefs.getString("pin",null)) {
                    report(r,"Offer changed · review on Home",now+3_600_000,true)
                    continue
                }
                val acc = app.store.activeAccount() ?: throw NcellException.NotLoggedIn()
                val at = now
                val next = nextDue(at,at,r == Reward.DATA)
                if (prefs.getLong("code.${p.code}",0L) >= start(at)-300000L) {
                    report(r,"Already submitted today",start(at)+DAY)
                    continue
                }
                if (acc.isExpired()) throw NcellException.SessionExpired()
                if (!active() || acc.msisdn != number || stopped() || !enabled(r)) continue
                if (r == Reward.DATA && scheduled(r) > at) continue
                val sent = dispatch(true,true,p,nextDue(at,last(r),r==Reward.DATA)>at,{
                    prefs.edit().putLong("code.${p.code}",at).putLong("last$r",at).putLong("due$r",next)
                        .putString("note$r","Pending · ${stamp(at)}").commit()
                }) {
                    // Never wrap a subscription in authenticated(), which can replay a request.
                    AccountApi.subscribe(acc,candidate.raw,
                        medium = when { p.link != null -> "LINK"; r==Reward.SHAKE -> "SHAKE"; else -> "APP" },
                        linkId = p.link?.linkId ?: if (r==Reward.SHAKE) "00000000000000000" else "0000000000000000",
                        overridePrice = if (r == Reward.SHAKE) p.price.toPlainString() else null,termCode=p.term,deeplinkClickId=p.link?.clickId.orEmpty())
                }
                if (sent) {
                    val done = now
                    if (r == Reward.SHAKE) runCatching { AccountApi.logShakeOfferSubscription(acc,p.shake) }
                    val verified = runCatching { recent().latest(p) >= at-60_000 }.getOrDefault(false)
                    prefs.edit().putLong("last$r",done).commit()
                    val status = if (verified) "Verified" else "Accepted · history pending"
                    report(r,"$status · ${p.title} · ${stamp(done)}",nextDue(done,done,r==Reward.DATA),true)
                }
            } catch (e: Exception) {
                val pending = note(r).startsWith("Pending")
                val message = when {
                    pending -> "Unconfirmed · check history. No retry today."
                    e is NcellException.SessionExpired || e is NcellException.NotLoggedIn -> "Sign in again"
                    else -> "Check failed · ${e.message.orEmpty().take(85)}"
                }
                report(r,message,if (pending) due(r) else now+1_800_000,true)
            }
        }
    }
}

class ClaimWorker(context: Context, params: WorkerParameters) : Worker(context,params) {
    override fun doWork(): Result {
        val app = applicationContext as AutoApp
        val number = app.store.activeMsisdnHint() ?: return Result.success()
        val claims = app.claims(number)
        claims.run { isStopped }
        if (!isStopped) claims.schedule(fromWorker = !inputData.getBoolean("watchdog",false))
        return Result.success()
    }
}
