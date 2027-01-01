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
}
