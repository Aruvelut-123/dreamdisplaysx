package com.dreamdisplaysx.media.player.cdn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure-JVM tests for the CDN early-failure penalty: a host that dropped a live stream
 * mid-play is excluded from ranking for a cooldown window, and the score-cache entry is
 * dropped so the next probe re-ranks it. No network or libvlc involved.
 */
class CdnSpeedProbeTest {

    @Test
    fun `penalized host is not usable until cooldown elapses`() {
        val url = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/1.m4s"
        assertTrue(CdnSpeedProbe.isHostUsable(url), "host should start usable")

        CdnSpeedProbe.penalizeHost(url)
        assertFalse(CdnSpeedProbe.isHostUsable(url), "penalized host must be excluded")
    }

    @Test
    fun `non-bilibili or unknown hosts are never penalized`() {
        CdnSpeedProbe.penalizeHost(null)
        CdnSpeedProbe.penalizeHost("not a url")
        assertTrue(CdnSpeedProbe.isHostUsable(null))
        assertTrue(CdnSpeedProbe.isHostUsable("not a url"))
        assertTrue(CdnSpeedProbe.isHostUsable("https://example.com/video.mp4"))
    }

    @Test
    fun `penalizeHost is idempotent`() {
        val url = "https://upos-tf-all-hw.bilivideo.com/upgcxcode/2.m4s"
        CdnSpeedProbe.penalizeHost(url)
        CdnSpeedProbe.penalizeHost(url)
        assertFalse(CdnSpeedProbe.isHostUsable(url))
    }

    @Test
    fun `rewriteStreamUrls promotes upos backup over mcdn primary and demotes mcdn last`() {
        val mcdn = "https://xy171x43x247x146xy.mcdn.bilivideo.cn:8082/v1/resource/12345.m4s?agrr=1"
        val uposA = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/1/audio.m4s?os=bcache"
        val uposB = "https://upos-sz-mirrorhw.bilivideo.com/upgcxcode/1/audio.m4s?os=upos"

        val (primary, backups) = CdnSpeedProbe.rewriteStreamUrls(
            primary = mcdn,
            backups = listOf(uposA, uposB),
            mirrorHost = "upos-sz-mirror08c.bilivideo.com",
        )

        assertEquals("https://upos-sz-mirror08c.bilivideo.com/upgcxcode/1/audio.m4s?os=bcache", primary)
        assertEquals(listOf(uposA, uposB, mcdn), backups)
    }

    @Test
    fun `rewriteStreamUrls keeps distinct original upos backups without duplicating mirrorHost`() {
        val uposPrimary = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/2/video.m4s?os=upos"
        val uposBackup = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/2/video.m4s?os=upos"

        val (primary, backups) = CdnSpeedProbe.rewriteStreamUrls(
            primary = uposPrimary,
            backups = listOf(uposBackup),
            mirrorHost = "upos-sz-mirror08c.bilivideo.com",
        )

        assertEquals("https://upos-sz-mirror08c.bilivideo.com/upgcxcode/2/video.m4s?os=upos", primary)
        assertEquals(listOf(uposPrimary, uposBackup), backups)
    }

    @Test
    fun `rewriteStreamUrls proxies mcdn-only stream and preserves original as backup`() {
        val mcdn = "https://xy171x43x247x146xy.mcdn.bilivideo.cn:8082/v1/resource/999.m4s"

        val (primary, backups) = CdnSpeedProbe.rewriteStreamUrls(
            primary = mcdn,
            backups = emptyList(),
            mirrorHost = "upos-sz-mirror08c.bilivideo.com",
        )

        assertEquals("https://proxy-tf-all-ws.bilivideo.com?url=$mcdn", primary)
        assertEquals(listOf(mcdn), backups)
    }

    @Test
    fun `rewriteStreamUrls rewrites os=mcdn upgcxcode url to mirrorHost`() {
        val mcdnUpgc = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/3/video.m4s?os=mcdn"

        val (primary, backups) = CdnSpeedProbe.rewriteStreamUrls(
            primary = mcdnUpgc,
            backups = emptyList(),
            mirrorHost = "upos-sz-mirror08c.bilivideo.com",
        )

        assertEquals("https://upos-sz-mirror08c.bilivideo.com/upgcxcode/3/video.m4s?os=mcdn", primary)
        assertEquals(listOf(mcdnUpgc), backups)
    }

    @Test
    fun `rewriteStreamUrls leaves non-bilibili streams untouched`() {
        val primaryIn = "https://cdn.example.com/video.mp4"
        val backupsIn = listOf("https://backup.example.com/video.mp4")

        val (primary, backups) = CdnSpeedProbe.rewriteStreamUrls(
            primary = primaryIn,
            backups = backupsIn,
            mirrorHost = "upos-sz-mirror08c.bilivideo.com",
        )

        assertEquals(primaryIn, primary)
        assertEquals(backupsIn, backups)
    }

    @Test
    fun `rewriteStreamUrls inserts fallbackMirrorHosts before api originals without duplicating mirrorHost`() {
        val mcdn = "https://xy171x43x247x146xy.mcdn.bilivideo.cn:8082/v1/resource/555.m4s"
        val mountain = "https://hzf5301b.edge.mountaintoys.cn/upgcxcode/5/video.m4s?os=mcdn"
        val uposOrig = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/5/video.m4s?os=upos"

        val (primary, backups) = CdnSpeedProbe.rewriteStreamUrls(
            primary = mcdn,
            backups = listOf(mountain, uposOrig),
            mirrorHost = "upos-tf-all-hw.bilivideo.com",
            fallbackMirrorHosts = listOf(
                "upos-tf-all-hw.bilivideo.com",
                "upos-sz-mirror08h.bilivideo.com",
                "upos-sz-mirror08ct.bilivideo.com",
                "upos-sz-mirror08c.bilivideo.com",
            ),
        )

        assertEquals("https://upos-tf-all-hw.bilivideo.com/upgcxcode/5/video.m4s?os=upos", primary)
        assertEquals(
            listOf(
                "https://upos-sz-mirror08h.bilivideo.com/upgcxcode/5/video.m4s?os=upos",
                "https://upos-sz-mirror08ct.bilivideo.com/upgcxcode/5/video.m4s?os=upos",
                "https://upos-sz-mirror08c.bilivideo.com/upgcxcode/5/video.m4s?os=upos",
                uposOrig,
                mountain,
                mcdn,
            ),
            backups,
        )
    }

    @Test
    fun `selectFallbackMirrors prioritizes standard mirrors ahead of tf and skips pcdn`() {
        val ranked = listOf(
            "upos-tf-all-hw.bilivideo.com",
            "upos-tf-all-tx.bilivideo.com",
            "hzf5301b.edge.mountaintoys.cn",
            "xy116x196x153x27xy.mcdn.bilivideo.cn",
            "1.2.3.4",
            "upos-sz-mirror08h.bilivideo.com",
            "upos-sz-mirror08ct.bilivideo.com",
            "upos-sz-mirror08c.bilivideo.com",
        )

        val fallbacks = CdnSpeedProbe.selectFallbackMirrors(
            rankedHosts = ranked,
            bestHost = "upos-tf-all-hw.bilivideo.com",
            limit = 3,
        )

        assertEquals(
            listOf(
                "upos-sz-mirror08h.bilivideo.com",
                "upos-sz-mirror08ct.bilivideo.com",
                "upos-sz-mirror08c.bilivideo.com",
            ),
            fallbacks,
        )
    }

    @Test
    fun `isPcdnHost detects mcdn mountaintoys szbdyd and raw ip hosts`() {
        assertTrue(CdnSpeedProbe.isPcdnHost("xy116x196x153x27xy.mcdn.bilivideo.cn"))
        assertTrue(CdnSpeedProbe.isPcdnHost("hzf5301b.edge.mountaintoys.cn"))
        assertTrue(CdnSpeedProbe.isPcdnHost("foo.szbdyd.com"))
        assertTrue(CdnSpeedProbe.isPcdnHost("123.45.67.89"))
        assertFalse(CdnSpeedProbe.isPcdnHost("upos-sz-mirror08h.bilivideo.com"))
        assertFalse(CdnSpeedProbe.isPcdnHost("upos-tf-all-hw.bilivideo.com"))
    }
}
