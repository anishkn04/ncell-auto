package com.ncell.mod

import com.ncell.mod.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ClaimTest {
    private fun at(s:String) = NepalTime.parseDate(s)!!.time
    private fun product(price:String = "0",name:String = "Free 100 MB") = JSONObject()
        .put("productName",name).put("subscriptionCode","5021027")
        .put("productOfferingPrice",JSONObject().put("price",price))
    private val daily = parsePack(product(),1)!!

    @Test fun coordinateChecks() {
        val morning = at("2027-01-01 00:05:00")
        val afternoon = at("2027-01-01 14:01:00")
        assertEquals(afternoon,coordinated(morning,afternoon))
        assertEquals(morning,coordinated(morning,afternoon+DAY))
        assertEquals(morning,coordinated(morning,null))
    }
    @Test fun cooldown() {
        val prior = at("2026-12-31 14:00:30")
        assertEquals(at("2027-01-01 14:01:30"),nextDue(at("2027-01-01 09:00:00"),prior,true))
        assertEquals(at("2027-01-01 00:05:00"),nextDue(prior,prior,false))
    }
    @Test fun skipResets() {
        val reset = at("2027-01-02 00:05:00")
        assertEquals(reset,nextDue(reset,at("2026-12-31 22:00:00"),true))
        assertEquals(reset,nextDue(reset,0,true))
    }
    @Test fun malformedOrMissingPrice() {
        for (bad in listOf("","-1","FREE","NaN","1e-100","null")) assertNull(parsePack(product(bad),1))
        val p = product()
        p.remove("productOfferingPrice")
        assertNull(parsePack(p,1))
        assertFalse(parsePack(product("0.01"),1)!!.daily)
        assertFalse(parsePack(product(name="Free 1100 MB"),1)!!.daily)
        assertNull(parsePack(product().put("autoRenew",true),1))
    }
    @Test fun shake() {
        val offer = JSONObject().put("shakeOfferId","a")
        assertNull(parsePack(product("10"),1,offer))
        assertNull(parsePack(product("10"),1,offer.put("offerAmount",0)))
        assertNotNull(parsePack(product("10"),1,offer.put("discountedPrice",0)))
        assertNull(parsePack(product(),1,offer.put("expiryTime",1)))
    }
    @Test fun historyMatch() {
        val set = history(JSONObject("""{"subscriptionHistoryList":[{"productName":"Free 100 MB","subscribedDate":"2027-01-01 14:30:00"}]}"""))
        assertEquals(at("2027-01-01 14:30:00"),set.latest(daily))
        assertTrue(runCatching { history(JSONObject()) }.isFailure)
    }
    @Test fun dryRunAndPaidNeverDispatch() {
        val never = { error("Unexpected dispatch") }
        assertFalse(dispatch(false,true,daily,false,never,never))
        assertFalse(dispatch(true,true,parsePack(product("30"),1)!!,false,never,never))
        assertFalse(dispatch(true,true,daily,true,never,never))
    }
    @Test fun timeoutReservesOnce() {
        var reserved = false
        var calls = 0
        repeat(2) {
            runCatching {
                dispatch(true,true,daily,reserved,{ reserved=true; true }) {
                    calls++
                    throw java.io.IOException()
                }
            }
        }
        assertEquals(1,calls)
    }
    @Test fun loginInput() {
        assertEquals("9800000000",PhoneNumber.normalize("+977 9800000000"))
        assertFalse(PhoneNumber.isValidQuick("wrong"))
        assertTrue(AccountSession("9800000000","device","expired",null,1).isExpired())
    }
    @Test fun sessionRoundtripAndExpiry() {
        val now = System.currentTimeMillis()
        val expires = NepalTime.parseExpiryEpochMs(120)!!
        assertTrue(expires >= now+120000)
        val mock = AccountSession("9800000000","device","example-access","example-refresh",expires)
        val restored = AccountSession.fromJson(JSONObject(mock.toJson().toString()))
        assertEquals(mock,restored)
        assertFalse(restored!!.isExpired())
        assertNull(AccountSession.fromJson(mock.toJson().put("accessToken","")))
    }
    @Test fun reserveMustPersistBeforeRequest() {
        var sent = false
        assertTrue(runCatching { dispatch(true,true,daily,false,{false},{sent = true}) }.isFailure)
        assertFalse(sent)
    }
    @Test fun nepalBoundary() {
        assertEquals("2027-01-01",day(at("2027-01-01T18:14:59Z")).toString())
        assertEquals("2027-01-02",day(at("2027-01-01T18:15:00Z")).toString())
    }
    @Test fun liveCatalogAndHistoryShapes() {
        val raw = product("0.00","FREE 100MB_NcellApp").put("displayInfo",JSONObject().put("displayName","FREE 100MB Data"))
        assertTrue(parsePack(raw,1)!!.daily)
        assertFalse(parsePack(raw.put("subscriptionCode","unrelated"),1)!!.daily)
        assertTrue(history(JSONObject("""{"productSubscriptionHistoryResponse":[]}""")).isEmpty())
    }

    @Test fun historyCheckFailureDoesNotBlockOfferPreview() {
        val candidate = Candidate(daily, product())
        val preview = dailyPreview(at("2027-01-01 12:00:00"),0,0,null,
            { candidate },{ history(JSONObject()) })
        assertFalse(preview.historyVerified)
        assertNotNull(preview.candidate)
        assertTrue(preview.note.contains("History unavailable"))
    }
    @Test fun shakeFreeUnitRequiresExplicitZero() {
        val offer = JSONObject().put("shakeOfferId","sample")
        val raw = JSONObject("""{"ncellName":"Free Unlimited TikTok_SCA","techInfo":{"subscriptionCode":"5022133"},"productOfferingPriceList":[{"price":"0.00","priceUom":"FREE"}]}""")
        assertTrue(parsePack(raw,-1,offer)!!.free)
        val price = raw.getJSONArray("productOfferingPriceList").getJSONObject(0)
        price.put("price","1")
        assertNull(parsePack(raw,-1,offer))
        price.remove("price")
        assertNull(parsePack(raw,-1,offer))
    }

    @Test fun skipTomorrowAndUndo() {
        val now = at("2027-01-01 17:40:00")
        val due = at("2027-01-02 17:35:55")
        val resume = resumeAfterTomorrow(now)
        assertEquals(at("2027-01-03 00:05:00"),resume)
        assertEquals(resume,applySkip(now,due,resume))
        assertEquals(due,applySkip(now,due,0))
        assertEquals(now,applySkip(now,now,resume))
        assertEquals(due,coordinated(at("2027-01-02 00:05:00"),due))
    }

    @Test fun delayedWorkCannotRunOnSkippedDay() {
        val now = at("2026-12-31 21:00:00")
        val resume = resumeAfterTomorrow(now)
        assertEquals(at("2027-01-02 00:05:00"),resume)
        for (t in listOf("2027-01-01 00:00:00","2027-01-01 23:59:59","2027-01-02 00:04:59")) {
            assertEquals(resume,applySkip(at(t),now,resume))
        }
        assertTrue(applySkip(resume,now,resume) <= resume)
    }

    @Test fun manualClaimThenEnableRespectsCooldown() {
        val claimed = at("2027-01-01 14:30:18")
        val enable = at("2027-01-01 18:00:00")
        val prior = maxOf(claimed,emptyList<Record>().latest(daily))
        assertEquals(at("2027-01-02 14:31:18"),nextDue(enable,prior,true))
        val resume = resumeAfterTomorrow(enable)
        val manualDuringSkip = at("2027-01-02 13:00:00")
        assertEquals(at("2027-01-03 13:01:00"),applySkip(manualDuringSkip,
            nextDue(manualDuringSkip,manualDuringSkip,true),resume))
        assertEquals(resume,nextDue(resume,claimed,true))
    }
    @Test fun claimedPackHiddenUntilTomorrow() {
        val now = at("2027-01-01 17:45:00")
        val last = at("2027-01-01 17:34:55")
        val due = at("2027-01-02 17:35:55")
        assertEquals(due,dailyPreview(now,last,0,null,{ null },{ error("offline") }).due)
        for (record in listOf(Record("","5021027",last),Record("Free 100MB","",last))) {
            val hidden = dailyPreview(now,0,0,null,{ null },{ listOf(record) })
            assertEquals(due,hidden.due)
            assertNull(hidden.candidate)
        }
    }

    @Test(expected = NcellException.SessionExpired::class)
    fun sessionFailureIsNotAnUnavailableOffer() {
        dailyPreview(at("2027-01-01 17:45:00"),0,0,null,
            { Candidate(daily,product()) },{ throw NcellException.SessionExpired() })
    }

    @Test fun skipFromOffNeedsNoNetwork() {
        val now = at("2027-01-01 17:45:00")
        var calls = 0
        val check = dailyPreview(now,0,0,resumeAfterTomorrow(now),
            { calls++; null },{ calls++; emptyList() })
        assertEquals(0,calls)
        assertEquals(at("2027-01-03 00:05:00"),check.due)
        assertTrue(check.eligible <= now)
    }

    @Test fun missingOfferRetriesThenAcceptsOnlyVerifiedDaily() {
        val now = at("2027-01-01 17:45:00")
        val missing = dailyPreview(now,0,0,null,{ null },{ error("no history") })
        assertEquals(now+3_600_000,missing.due)
        assertFalse(missing.historyVerified)
        val offline = dailyPreview(now,0,0,null,{ error("offline") },{ emptyList() })
        assertEquals(now+1_800_000,offline.due)
        val live = dailyPreview(missing.due,0,0,null,{ Candidate(daily,product()) },{ emptyList() })
        assertTrue(live.due <= missing.due)
        assertTrue(acceptsDaily(live.candidate!!.pack,null,true))
        assertFalse(acceptsDaily(daily,null,false))
        assertTrue(acceptsDaily(daily,daily.identity,false))
        assertFalse(acceptsDaily(daily,"old identity",true))
        assertFalse(acceptsDaily(parsePack(product("10"),1)!!,null,true))
        assertFalse(acceptsDaily(daily.copy(code="other"),null,true))
        assertFalse(acceptsDaily(daily.copy(shake="reward"),null,true))
    }

    @Test fun updaterDetectsAutoReleaseRevisions() {
        assertTrue(compareAppVersions("v1.1.3-auto.8", "1.1.3-auto.7") > 0)
        assertEquals(0,compareAppVersions("v1.1.3-auto.7", "1.1.3-auto.7"))
        assertTrue(compareAppVersions("v1.1.3-auto.6", "1.1.3-auto.7") < 0)
        assertTrue(compareAppVersions("v1.1.4-auto.1", "1.1.3-auto.7") > 0)
    }
}
