package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.SubscriptionUsageInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

class SubscriptionInfoParserTest {
    private val decode: (String) -> String = { String(Base64.getDecoder().decode(it), Charsets.UTF_8) }

    private fun parse(
        userInfo: String? = null,
        title: String? = null,
        support: String? = null,
        web: String? = null,
        announce: String? = null,
        body: String? = null,
    ) = SubscriptionInfoParser.parse(userInfo, title, support, web, announce, body, decode)

    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    @Test
    fun noHeadersGivesNull() {
        assertNull(parse())
        assertNull(parse(userInfo = "  ", title = "", support = "ftp://x", web = "javascript:alert(1)"))
    }

    @Test
    fun parsesStandardUserInfo() {
        val info = parse(userInfo = "upload=100; download=200; total=1000; expire=1893456000")!!
        assertEquals(100, info.upload)
        assertEquals(200, info.download)
        assertEquals(300, info.used)
        assertEquals(1000, info.total)
        assertEquals(1893456000, info.expire)
    }

    @Test
    fun toleratesCaseSpacesFloatsAndUnknownKeys() {
        val info = parse(userInfo = "Upload=1.5e3;DOWNLOAD = 10 ;foo=bar;total=-5;expire=")!!
        assertEquals(1500, info.upload)
        assertEquals(10, info.download)
        assertEquals(0, info.total)
        assertEquals(0, info.expire)
    }

    @Test
    fun expireInMillisecondsIsNormalizedToSeconds() {
        assertEquals(1893456000, parse(userInfo = "expire=1893456000000")!!.expire)
    }

    @Test
    fun garbageUserInfoWithoutOtherHeadersGivesNull() {
        assertNull(parse(userInfo = "hello world"))
    }

    @Test
    fun decodesBase64PlainAndPercentEncodedTitles() {
        val encoded = b64("اشتراک من")
        assertEquals("اشتراک من", parse(title = "base64:$encoded")!!.title)
        assertEquals("My Plan", parse(title = "My Plan")!!.title)
        assertEquals("My Plan", parse(title = "My%20Plan")!!.title)
    }

    @Test
    fun readsTheAnnounceHeaderPlainAndBase64() {
        assertEquals("今晚 02:00 维护", parse(announce = "今晚 02:00 维护")!!.announce)
        assertEquals("今晚 02:00 维护", parse(announce = "base64:${b64("今晚 02:00 维护")}")!!.announce)
        // The header alone is enough to draw the card.
        assertEquals("hello", parse(announce = "hello")!!.announce)
        assertNull(parse(announce = "   "))
    }

    @Test
    fun bareBase64PrefixIsNoAnnouncement() {
        assertNull(parse(announce = "base64:")?.announce)
        assertNull(parse(body = "#announce: base64:\nvless://x@y:443")?.announce)
    }

    @Test
    fun readsAnnouncementFromLeadingBodyComments() {
        val body = """
            #announce: 线路已升级，请更新订阅
            vless://uuid@example.com:443?type=tcp#香港
        """.trimIndent()
        assertEquals("线路已升级，请更新订阅", parse(body = body)!!.announce)
    }

    @Test
    fun acceptsNoticeAliasAndSlashComments() {
        assertEquals("维护中", parse(body = "//notice: 维护中\nvless://x@y:443")!!.announce)
        assertEquals("维护中", parse(body = "#notice: 维护中\nvless://x@y:443")!!.announce)
        assertEquals("维护中", parse(body = "#ANNOUNCE: 维护中\nvless://x@y:443")!!.announce)
    }

    @Test
    fun headerWinsOverBody() {
        val body = "#announce: from body\nvless://x@y:443"
        assertEquals("from header", parse(announce = "from header", body = body)!!.announce)
    }

    @Test
    fun firstNonCommentLineEndsTheScan() {
        val body = "vless://x@y:443\n#announce: too late"
        assertNull(parse(body = body)?.announce)
    }

    @Test
    fun decodesABase64SubscriptionBeforeReadingItsComments() {
        val body = b64("#announce: 已切换入口\nvless://x@y:443?type=tcp#香港")
        assertEquals("已切换入口", parse(body = body)!!.announce)
    }

    @Test
    fun commentTemplatesThatCarryNoKeyAreSkipped() {
        val body = "# 半山代理\n#announce: 公告正文\nvless://x@y:443"
        assertEquals("公告正文", parse(body = body)!!.announce)
    }

    @Test
    fun onlyHttpHttpsAndTgLinksAreAccepted() {
        assertEquals("https://t.me/support", parse(support = " https://t.me/support ")!!.supportUrl)
        assertEquals("tg://resolve?domain=x", parse(support = "tg://resolve?domain=x")!!.supportUrl)
        assertNull(SubscriptionInfoParser.sanitizeLink("javascript:alert(1)"))
        assertNull(SubscriptionInfoParser.sanitizeLink("intent://x#Intent;end"))
        assertNull(SubscriptionInfoParser.sanitizeLink("file:///etc/passwd"))
        assertNull(SubscriptionInfoParser.sanitizeLink("https://"))
        assertNull(SubscriptionInfoParser.sanitizeLink(null))
    }

    @Test
    fun detectsTelegramLinks() {
        assertTrue(SubscriptionInfoParser.isTelegramLink("https://t.me/abc"))
        assertTrue(SubscriptionInfoParser.isTelegramLink("tg://resolve?domain=abc"))
        assertFalse(SubscriptionInfoParser.isTelegramLink("https://example.com/t.me"))
        assertFalse(SubscriptionInfoParser.isTelegramLink(null))
    }

    @Test
    fun webPageFallsBackToSubscriptionUrl() {
        val base = SubscriptionUsageInfo(total = 1)
        assertEquals(
            "https://p.example/sub/abc",
            SubscriptionInfoParser.withWebPageFallback(base, "https://p.example/sub/abc").webPageUrl
        )
        val own = base.copy(webPageUrl = "https://p.example/info")
        assertEquals(
            "https://p.example/info",
            SubscriptionInfoParser.withWebPageFallback(own, "https://p.example/sub/abc").webPageUrl
        )
        assertNull(SubscriptionInfoParser.withWebPageFallback(base, "not a url").webPageUrl)
    }
}
