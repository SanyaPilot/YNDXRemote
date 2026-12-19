@file:Suppress("PropertyName")  // Models require underscores

package com.sanyapilot.yandexstation_controller.api

import android.annotation.SuppressLint
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocketListener
import okio.IOException
import java.net.ConnectException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class LoginResponse(
    val ok: Boolean,
    val errorId: Errors? = null
)

data class RequestResponse(
    val ok: Boolean,
    val errorId: Errors? = null,
    val response: Response?
)

enum class Errors {
    INVALID_TOKEN, TIMEOUT, BAD_REQUEST,
    INTERNAL_SERVER_ERROR, CONNECTION_ERROR, UNKNOWN,
    SESSION_REJECTED
}

enum class Methods {
    GET, POST, PUT, DELETE
}

@Serializable
data class PersistentCookie (
    val domain: String,
    val path: String,
    val cookie: String
)

class YandexCookieJar(cookies: List<PersistentCookie>): CookieJar {
    private val storage = mutableMapOf<Triple<String, String, String>, Cookie>()

    init {
        cookies.forEach { saved ->
            runCatching {
                val url = HttpUrl.Builder().scheme("https").host(saved.domain)
                    .encodedPath(saved.path).build()
                Cookie.parse(url, saved.cookie)?.let { saveFromResponse(url, listOf(it)) }
            }
        }
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (cookie in cookies) {
            val key = Triple(cookie.domain, cookie.path, cookie.name)
            if (cookie.expiresAt <= System.currentTimeMillis()) storage.remove(key)
            else storage[key] = cookie
        }
    }

    @Synchronized
    private fun active(): List<Cookie> {
        val now = System.currentTimeMillis()
        storage.values.removeAll { it.expiresAt <= now }
        return storage.values.toList()
    }

    override fun loadForRequest(url: HttpUrl) =
        active().filter { it.matches(url) }.sortedByDescending { it.path.length }

    fun getYandexCookiesString() = loadForRequest("https://passport.yandex.ru/".toHttpUrl())
        .joinToString("; ") { "${it.name}=${it.value}" }

    @Synchronized
    fun clearCookies() = storage.clear()

    fun dumpCookies() = active().map { PersistentCookie(it.domain, it.path, it.toString()) }
}

internal fun JsonObject.field(name: String): String? =
    (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

object Session {
    private const val TAG = "QSession"
    private lateinit var cookieJar: YandexCookieJar
    private lateinit var cookieDumpCallback: (String, String) -> Unit
    private lateinit var client: OkHttpClient
    private val unsafeClient by lazy { getUnsafeOkHttpClient() }
    @Volatile private var iotCsrf: String? = null
    @Volatile private var musicToken: String? = null
    @Volatile private var xToken: String? = null
    private val json = Json { ignoreUnknownKeys = true }

    internal fun init(
        token: String?,
        cookies: String?,
        dumpCallback: (String, String) -> Unit,
        http: OkHttpClient = OkHttpClient()
    ) {
        iotCsrf = null
        musicToken = null
        xToken = token
        val saved = runCatching {
            json.decodeFromString<List<PersistentCookie>>(cookies ?: "[]")
        }.getOrDefault(emptyList())
        cookieJar = YandexCookieJar(saved)
        client = http.newBuilder()
            .cookieJar(cookieJar)
            .build()
        cookieDumpCallback = dumpCallback
    }

    // https://stackoverflow.com/questions/50961123/how-to-ignore-ssl-error-in-okhttp
    private fun getUnsafeOkHttpClient(): OkHttpClient {
        try {
            // Create a trust manager that does not validate certificate chains
            val trustAllCerts: Array<TrustManager> = arrayOf(
                @SuppressLint("CustomX509TrustManager")
                object : X509TrustManager {
                    @SuppressLint("TrustAllX509TrustManager")
                    @Throws(CertificateException::class)
                    override fun checkClientTrusted(chain: Array<X509Certificate?>?, authType: String?) {
                    }

                    @SuppressLint("TrustAllX509TrustManager")
                    @Throws(CertificateException::class)
                    override fun checkServerTrusted(chain: Array<X509Certificate?>?, authType: String?) {
                    }

                    override fun getAcceptedIssuers(): Array<X509Certificate?> {
                        return arrayOfNulls(0)
                    }
                }
            )

            // Install the all-trusting trust manager
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, trustAllCerts, SecureRandom())
            // Create an ssl socket factory with our all-trusting manager
            val sslSocketFactory: SSLSocketFactory = sslContext.socketFactory
            return OkHttpClient.Builder()
                .sslSocketFactory(sslSocketFactory, trustAllCerts[0] as X509TrustManager)
                .followRedirects(false)
                .pingInterval(55, java.util.concurrent.TimeUnit.SECONDS)
                .hostnameVerifier { _, _ -> true }
                .build()
        } catch (e: Exception) {
            throw RuntimeException(e)
        }
    }

    private inline fun authenticate(block: () -> LoginResponse): LoginResponse = try {
        block()
    } catch (e: java.net.SocketTimeoutException) {
        LoginResponse(false, Errors.TIMEOUT)
    } catch (e: IOException) {
        LoginResponse(false, Errors.CONNECTION_ERROR)
    } catch (e: IllegalArgumentException) {
        LoginResponse(false, Errors.UNKNOWN)
    }

    private fun postJson(url: String, body: RequestBody): JsonObject {
        val request = Request.Builder().url(url).post(body)
        return client.newCall(request.build()).execute().use {
            require(it.isSuccessful)
            json.parseToJsonElement(it.body.string()).jsonObject
        }
    }

    @Synchronized
    internal fun finishPassport(session: String): LoginResponse = authenticate {
        if (session.isBlank() || session.any { it == ';' || it.isWhitespace() })
            return@authenticate LoginResponse(false, Errors.SESSION_REJECTED)
        clearAllCookies()
        val host = "https://passport.yandex.ru/".toHttpUrl()
        val cookie = Cookie.Builder().name("Session_id").value(session)
            .domain("yandex.ru").path("/").secure().httpOnly().build()
        cookieJar.saveFromResponse(host, listOf(cookie))
        val response = loginCookies()
        if (!response.ok) cookieJar.clearCookies()
        response
    }

    private fun loginCookies(): LoginResponse {
        val cookieBody = FormBody.Builder()
            .add("client_id", "c0ebe342af7d48fbbbfcf2d2eedb8f9e")
            .add("client_secret", "ad0a908f0aa341a182a37ecd75bc319e")
            .build()

        val request = Request.Builder()
            .url("https://mobileproxy.passport.yandex.net/1/bundle/oauth/token_by_sessionid")
            .post(cookieBody)
            .addHeader("Ya-Client-Host", "passport.yandex.ru")
            .addHeader("Ya-Client-Cookie", cookieJar.getYandexCookiesString())
            .build()

        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return LoginResponse(false, Errors.SESSION_REJECTED)
            xToken = json.parseToJsonElement(resp.body.string()).jsonObject.field("access_token")
                ?: return LoginResponse(false, Errors.SESSION_REJECTED)
        }
        xToken?.let { cookieDumpCallback(it, json.encodeToString(cookieJar.dumpCookies())) }
        return LoginResponse(true)
    }

    @Synchronized
    private fun loginToken(): LoginResponse = authenticate {
        val token = xToken ?: return@authenticate LoginResponse(false, Errors.INVALID_TOKEN)
        val form = FormBody.Builder().add("type", "x-token")
            .add("retpath", "https://www.yandex.ru").build()
        val request = Request.Builder()
            .url("https://mobileproxy.passport.yandex.net/1/bundle/auth/x_token/")
            .post(form).header("Ya-Consumer-Authorization", "OAuth $token").build()
        val data = client.newCall(request).execute().use {
            if (it.code >= 500) return@authenticate LoginResponse(false, Errors.INTERNAL_SERVER_ERROR)
            json.parseToJsonElement(it.body.string()).jsonObject
        }
        if (data.field("status") != "ok") return@authenticate LoginResponse(false, Errors.INVALID_TOKEN)
        val host = requireNotNull(data.field("passport_host")).toHttpUrl()
        require(host.isHttps && host.host in setOf("passport.yandex.ru", "passport.yandex.com", "passport.yandex.kz", "passport.yandex.by", "passport.yandex.com.tr"))
        val url = host.newBuilder().encodedPath("/auth/session/")
            .addQueryParameter("track_id", requireNotNull(data.field("track_id"))).build()
        client.newBuilder().followRedirects(false).build()
            .newCall(Request.Builder().url(url).build()).execute().use {
                if (it.header("Location")?.contains("/auth/finish") != true)
                    return@authenticate LoginResponse(false, Errors.INVALID_TOKEN)
            }
        iotCsrf = null
        xToken?.let { cookieDumpCallback(it, json.encodeToString(cookieJar.dumpCookies())) }
        LoginResponse(true)
    }

    @Synchronized
    fun glagolToken(speaker: Speaker): String? {
        val token = xToken ?: return null
        val url = "https://quasar.yandex.net/glagol/token".toHttpUrl().newBuilder()
            .addQueryParameter("device_id", speaker.id)
            .addQueryParameter("platform", speaker.platform).build()
        try {
            repeat(2) {
                if (musicToken == null) {
                    val form = FormBody.Builder()
                        .add("client_id", "23cabbbdc6cd418abb4b39c32c41195d")
                        .add("client_secret", "53bc75238f0c4d08a118e51fe9203300")
                        .add("grant_type", "x-token").add("access_token", token).build()
                    musicToken = postJson("https://oauth.mobile.yandex.net/1/token", form)
                        .field("access_token") ?: return null
                }
                val request = Request.Builder().url(url)
                    .header("Authorization", "OAuth $musicToken").build()
                client.newCall(request).execute().use { response ->
                    if (response.code == 403 || response.code == 401) musicToken = null
                    else if (!response.isSuccessful) return null
                    else return json.parseToJsonElement(response.body.string()).jsonObject.field("token")
                }
            }
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return null
    }

    fun get(url: String): RequestResponse {
        return doRequest(Methods.GET, url)
    }
    fun post(url: String, body: RequestBody?): RequestResponse {
        return doRequest(Methods.POST, url, body)
    }
    fun put(url: String, body: RequestBody?): RequestResponse {
        return doRequest(Methods.PUT, url, body)
    }
    fun delete(url: String): RequestResponse {
        return doRequest(Methods.DELETE, url)
    }
    internal fun wsConnect(device: LocalDevice, listener: WebSocketListener): okhttp3.WebSocket {
        // Only the station discovered by Android NSD uses self-signed TLS.
        val address = java.net.InetAddress.getByName(device.host)
        require(address.isSiteLocalAddress || address.isLinkLocalAddress ||
            (address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc))
        val host = if (':' in device.host) "[${device.host}]" else device.host
        val request = Request.Builder()
            .url("wss://$host:${device.port}")
            .build()

        return unsafeClient.newWebSocket(request, listener)
    }
    private fun doRequest(method: Methods, url: String, body: RequestBody? = null, retry: Int = 2): RequestResponse {
        val request = Request.Builder()
            .url(url)


        if (method != Methods.GET) {
            val csrf = iotCsrf ?: try {
                val page = Request.Builder().url("https://yandex.ru/iot").build()
                client.newCall(page).execute().use {
                    Regex(""""csrfToken2"\s*:\s*"([^"]+)"""").find(it.body.string())?.groupValues?.get(1)
                }?.also { iotCsrf = it }
            } catch (_: IOException) {
                return RequestResponse(false, Errors.CONNECTION_ERROR, null)
            }
            if (csrf == null) return RequestResponse(false, Errors.UNKNOWN, null)
            request.header("x-csrf-token", csrf)
        }

        when (method) {
            Methods.GET -> request.get()
            Methods.POST -> request.post(body!!)
            Methods.PUT -> request.put(body!!)
            Methods.DELETE -> request.delete()
        }

        try {
            val resp = client.newCall(request.build()).execute()
            if (resp.isSuccessful) return RequestResponse(true, response = resp)
            if (resp.code == 401 && retry > 0) {
                resp.close()
                val login = loginToken()
                if (!login.ok) return RequestResponse(false, login.errorId, null)
                return doRequest(method, url, body, retry = 0)
            }
            if (resp.code == 403 && method != Methods.GET && retry > 0) {
                resp.close()
                iotCsrf = null
                return doRequest(method, url, body, retry - 1)
            }
            val error = when (resp.code) {
                400 -> Errors.BAD_REQUEST
                401 -> Errors.INVALID_TOKEN
                in 500..599 -> Errors.INTERNAL_SERVER_ERROR
                else -> Errors.UNKNOWN
            }
            return RequestResponse(false, error, resp)
        } catch (e: ConnectException) {
            Log.e(TAG, "Error performing request!\n${e.message}")
            return RequestResponse(false, Errors.CONNECTION_ERROR, null)
        } catch (e: IOException) {
            Log.e(TAG, "Error performing request!\n${e.message}")
            return RequestResponse(false, Errors.TIMEOUT, null)
        }
    }
    fun clearAllCookies() {
        xToken = null
        musicToken = null
        iotCsrf = null
        cookieJar.clearCookies()
    }
}
