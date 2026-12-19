package com.sanyapilot.yandexstation_controller

import com.sanyapilot.yandexstation_controller.api.*
import com.sanyapilot.yandexstation_controller.device.settings.*
import com.sanyapilot.yandexstation_controller.misc.stationConfigs
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import com.sanyapilot.yandexstation_controller.login_screen.passportSession

class RemoteTest {
    private val decode = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    private fun mock(handler: (Request) -> Pair<Int, String>) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, data) = handler(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("mock").body(data.toResponseBody())
                .apply { if (code == 302) header("Location", "https://passport.yandex.ru/auth/finish") }
                .build()
        }.build()

    @Test fun refreshRetriesOnce() {
        var requests = 0
        var saved = false
        Session.init("previous", "broken", { _, _ -> saved = true }, mock {
            when (it.url.encodedPath) {
                "/devices" -> { requests++; 401 to "{}" }
                "/1/bundle/auth/x_token/" -> 200 to """{"status":"ok","track_id":"t","passport_host":"https://passport.yandex.ru"}"""
                "/auth/session/" -> 302 to ""
                else -> error("unexpected")
            }
        })
        val result = Session.get("https://iot.quasar.yandex.ru/devices")
        result.response?.close()
        assertTrue(saved)
        assertEquals(2, requests)
        assertEquals(Errors.INVALID_TOKEN, result.errorId)
    }

    @Test fun cookiesReplaceAndExpire() {
        val jar = YandexCookieJar(emptyList())
        val url = "https://passport.yandex.ru/".toHttpUrl()
        fun save(value: String) = jar.saveFromResponse(url, listOf(requireNotNull(Cookie.parse(url, value))))
        save("a=1; Path=/")
        save("a=2; Path=/")
        save("other=3; Path=/private")
        assertEquals("a=2", YandexCookieJar(jar.dumpCookies()).getYandexCookiesString())
        save("a=; Path=/; Max-Age=0")
        assertEquals("", jar.getYandexCookiesString())
    }

    @Test fun glagolRenewsRejectedToken() {
        var issued = 0
        Session.init("saved", null, { _, _ -> }, mock {
            if (it.url.host == "oauth.mobile.yandex.net") {
                issued++
                200 to """{"access_token":"music$issued"}"""
            } else {
                assertEquals("OAuth music$issued", it.header("Authorization"))
                assertEquals("test&1", it.url.queryParameter("device_id"))
                if (issued == 1) 403 to "{}" else 200 to """{"token":"conversation"}"""
            }
        })
        val speaker = Speaker("test&1","abc","Test","orion")
        assertEquals("conversation", Session.glagolToken(speaker))
        assertEquals(2, issued)
        Session.clearAllCookies()
        assertNull(Session.glagolToken(speaker))
    }

    @Test fun incompleteAndDuplicateDevices() {
        val data = decode.decodeFromString<DevicesResponse>("""{"households":[{"all":[
            {"id":"a","type":"devices.types.smart_speaker.yandex.station.orion","quasar_info":{"platform":"orion"}},
            {"id":"b","type":"devices.types.smart_speaker","quasar_info":{"device_id":"one","platform":"orion"}},
            {"id":"c","type":"devices.types.light"},
            {"id":"d","type":"devices.types.smart_speaker","quasar_info":{"device_id":"two","platform":"future"}},
            {"id":"e","type":"devices.types.smart_speaker"}
        ]},{"sharing_info":{"owner_id":"42"},"all":[{"id":"f","type":"devices.types.smart_speaker"}]}]}""")
        val calls = mutableListOf<String>()
        val devices = data.speakers {
            calls.add(it)
            if (it == "a") QuasarInfo("one", "orion") else null
        }
        assertEquals(listOf("a","e"), calls)
        assertEquals(listOf("one","two"), devices.map { it.id })
    }

    @Test fun newPlatformsHaveProfiles() {
        for (key in listOf("orion","plum","pickle","bergamot","mango")) assertNotNull(stationConfigs[key])
    }

    @Test fun partialPlaybackState() {
        val result = decode.decodeFromString<StationResponse>("""{"state":{"playing":true,"playerState":{"title":"Radio"}}}""")
        assertEquals("Radio", result.state.playerState?.title)
    }

    @Test fun dndChecksRanges() {
        assertEquals(DNDTime(7, 5), parseDndTime("07:05:00+0530"))
        assertNull(parseDndTime("24:61"))
        assertNull(parseDndTime(""))
    }
    @Test fun iotCsrfIsRenewedAfterForbidden() {
        var count = 0
        Session.init("saved", null, { _, _ -> }, mock {
            if (it.url.encodedPath == "/iot") {
                count++
                200 to """<script>{"csrfToken2":"csrf$count"}</script>"""
            } else {
                assertEquals("csrf$count", it.header("x-csrf-token"))
                if (count == 1) 403 to "{}" else 200 to "{}"
            }
        })
        val result = Session.post("https://iot.quasar.yandex.ru/settings", FormBody.Builder().build())
        result.response?.close()
        assertTrue(result.ok)
        assertEquals(2, count)
    }
    @Test fun passportExchangesSessionOnce() {
        var saved = false
        Session.init(null, null, { t, _ -> saved = t == "ok" }, mock {
            assertEquals("mobileproxy.passport.yandex.net", it.url.host)
            assertEquals("Session_id=mock==", it.header("Ya-Client-Cookie"))
            200 to """{"access_token":"ok"}"""
        })
        assertFalse(Session.finishPassport("").ok)
        assertTrue(Session.finishPassport("mock==").ok)
        assertTrue(saved)
        Session.clearAllCookies()
    }

    @Test fun rejectedPassportDoesNotPersist() {
        Session.init(null, null, { _, _ -> fail() }, mock { 200 to """{"status":"error"}""" })
        assertEquals(Errors.SESSION_REJECTED, Session.finishPassport("mock").errorId)
    }
    @Test fun passportWaitsForSignedInSession() {
        assertNull(passportSession(null))
        assertNull(passportSession("other=1; notSession_id=unrelated"))
        assertNull(passportSession("Session_id=deleted"))
        assertNull(passportSession("Session_id=; other=1"))
        assertEquals("mock==", passportSession("other=1; Session_id=mock==; extra=2"))
    }
}
