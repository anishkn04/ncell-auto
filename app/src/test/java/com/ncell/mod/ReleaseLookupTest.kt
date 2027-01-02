package com.ncell.mod

import com.ncell.mod.ui.releaseFromRedirect
import com.ncell.mod.ui.useReleaseCache
import org.junit.Assert.*
import org.junit.Test

class ReleaseLookupTest {
    private val path = "/anishkn04/ncell-auto/releases/tag/v1.1.3-auto.10"

    @Test fun redirectPinsBothAssetsToTheSameRelease() {
        val info = requireNotNull(releaseFromRedirect(302,"https://github.com$path"))
        assertEquals(info,releaseFromRedirect(307,path))
        assertTrue(compareAppVersions(info.tag,"1.1.3-auto.9") > 0)
        val base = "https://github.com/anishkn04/ncell-auto/releases/download/v1.1.3-auto.10"
        assertEquals("$base/ncell-auto-v1.1.3-auto.10.apk",info.apkUrl)
        assertEquals("$base/SHA256SUMS",info.sha256Url)
    }

    @Test fun rejectsUnexpectedRedirects() {
        assertNull(releaseFromRedirect(403,path))
        for (location in listOf(null, "https://example.com$path", "http://github.com$path",
            "$path/extra", "$path?redirect=1", path.replace("anishkn04","another"))) {
            assertNull(releaseFromRedirect(302,location))
        }
    }

    @Test fun manualChecksBypassSixHourCache() {
        assertTrue(useReleaseCache(false,0))
        assertFalse(useReleaseCache(true,0))
        assertFalse(useReleaseCache(false,-1))
        assertFalse(useReleaseCache(false,21_600_000))
    }
}
