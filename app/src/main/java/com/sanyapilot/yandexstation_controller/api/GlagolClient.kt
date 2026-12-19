package com.sanyapilot.yandexstation_controller.api

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.UUID
import java.util.ArrayDeque
import kotlin.concurrent.thread

enum class GlagolErrors {
    DEVICE_NOT_DISCOVERED, TOKEN_ERROR, CONNECTION_ERROR
}

data class GlagolResponse(
    val ok: Boolean,
    val errorId: GlagolErrors? = null
)


@Serializable
data class GlagolMessage(
    val conversationToken: String,
    val id: String,
    val payload: GlagolPayload,
    val sentTime: ULong
)

@Serializable
data class StationResponse(
    val state: StationState
)

@Serializable
data class StationState(
    val aliceState: String = "",
    val canStop: Boolean = false,
    val playerState: PlayerState? = null,
    val playing: Boolean = false,
    val volume: Float = 0f
)

@Serializable
data class PlayerState(
    val duration: Float = 0f,
    val entityInfo: EntityInfo = EntityInfo(),
    val extra: PlayerExtra? = null,
    val hasNext: Boolean = false,
    val hasPause: Boolean = false,
    val hasPlay: Boolean = false,
    val hasPrev: Boolean = false,
    val hasProgressBar: Boolean = false,
    val playlistId: String = "",
    val playlistType: String = "",
    val progress: Float = 0f,
    val showPlayer: Boolean? = null,
    val subtitle: String = "",
    val title: String = "",
    val type: String = ""
)

@Serializable
data class EntityInfo(
    val id: String = "",
    val next: GenericTrack? = null,
    val prev: GenericTrack? = null,
    val repeatMode: String? = null,
    val shuffled: Boolean? = null,
    val type: String = ""
)

@Serializable
data class PlayerExtra(
    val coverURI: String? = null
)

@Serializable
data class GenericTrack(
    val id: String = "",
    val type: String = ""
)

@Serializable
data class GlagolPayload(
    val command: String,
    val text: String? = null,
    val volume: Float? = null,
    val position: Int? = null,
    val serverActionEventPayload: ServerActionEventPayload? = null,
    val action: String? = null,
    var scrollAmount: String? = null,
    var scrollExactValue: Int? = null,
    val type: String? = null,
    val id: String? = null,
    var offset: Float? = null
)

@Serializable
data class ServerActionEventPayload(
    val type: String,
    val name: String,
    val payload: ServerActionPayload
)

@Serializable
data class ServerActionPayload(
    val form_update: ServerActionForm,
    val resubmit: Boolean
)

@Serializable
data class ServerActionForm(
    val name: String,
    val slots: List<FormSlot>
)

@Serializable
data class FormSlot(
    val type: String,
    val name: String,
    val value: String
)

// Glagol local communication protocol


class GlagolClient(private val speaker: Speaker) : WebSocketListener() {
    companion object {
        private const val TAG = "GlagolClient"
    }

    private var localDevice: LocalDevice? = null
    private var token: String? = null
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private lateinit var ws: WebSocket
    private lateinit var listener: (data: StationState) -> Unit
    private var closedListener: ((Speaker) -> Unit)? = null
    private var failureListener: ((Speaker) -> Unit)? = null

    fun start(func: (data: StationState) -> Unit): GlagolResponse {
        localDevice = mDNSWorker.getDevice(speaker.id)
        if (localDevice == null)
            return GlagolResponse(false, GlagolErrors.DEVICE_NOT_DISCOVERED)

        token = Session.glagolToken(speaker) ?: return GlagolResponse(false, GlagolErrors.TOKEN_ERROR)
        listener = func
        val device = localDevice ?: return GlagolResponse(false, GlagolErrors.DEVICE_NOT_DISCOVERED)
        try {
            ws = Session.wsConnect(device, this)
        } catch (_: java.net.UnknownHostException) {
            return GlagolResponse(false, GlagolErrors.CONNECTION_ERROR)
        } catch (_: IllegalArgumentException) {
            return GlagolResponse(false, GlagolErrors.CONNECTION_ERROR)
        }

        return GlagolResponse(true)
    }

    fun stop() {
        if (this::ws.isInitialized) ws.close(1000, null)
    }

    fun send(payload: GlagolPayload) {
        if (!this::ws.isInitialized || token == null) return
        thread(start = true) {
            val message = GlagolMessage(
                conversationToken = token!!,
                id = UUID.randomUUID().toString(),
                payload = payload,
                sentTime = System.currentTimeMillis().toULong()
            )
            val encoded = json.encodeToString(message)
            ws.send(encoded)
            Log.d(TAG, "SENT MESSAGE")

        }
    }

    fun setOnSocketClosedListener(callback: (Speaker) -> Unit) {
        closedListener = callback
    }

    fun setOnFailureListener(callback: (Speaker) -> Unit) {
        failureListener = callback
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        Log.d(TAG, "SOCKET OPENED")
        ws = webSocket

        // Sending init message
        val uuid = UUID.randomUUID().toString()
        Log.d(TAG, "Gen UUID: $uuid")
        val message = GlagolMessage(
            conversationToken = token!!,
            id = uuid,
            payload = GlagolPayload(command = "softwareVersion"),
            sentTime = System.currentTimeMillis().toULong()
        )
        val payload = json.encodeToString(message)
        ws.send(payload)

    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        Log.d(TAG, "RECEIVED MESSAGE")
        try {
            listener(json.decodeFromString<StationResponse>(text).state)
        } catch (e: SerializationException) {
            Log.e(TAG, "Station throws invalid response!")
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        Log.e(TAG, "Failure occurred while working with a WS!")
        t.printStackTrace()
        failureListener?.let { it(speaker) }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        closedListener?.let { it(speaker) }
    }
}

data class LocalDevice(
    val uuid: String,
    val host: String,
    val port: Int
)

// Thanks to Home Assistant!
// https://github.com/home-assistant/android/blob/16eabfe34f6be1110a3a3899562b3d680b9ad14d/app/src/main/java/io/homeassistant/companion/android/onboarding/discovery/HomeAssistantSearcher.kt
class StationSearcher constructor(
    context: Context,
) : NsdManager.DiscoveryListener {

    private val nsdManager: NsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager: WifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager

    companion object {
        private const val SERVICE_TYPE = "_yandexio._tcp"
        private const val TAG = "StationNSD"

    }

    private var isSearching = false
    private var multicastLock: WifiManager.MulticastLock? = null

    @Synchronized
    fun beginSearch() {
        if (isSearching) {
            return
        }
        isSearching = true
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, this)
        } catch (e: Exception) {
            Log.e(TAG, "Issue starting discover.", e)
            isSearching = false
            return
        }
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager.createMulticastLock(TAG)
                multicastLock?.setReferenceCounted(true)
                multicastLock?.acquire()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Issue acquiring multicast lock", e)
            // Discovery might still work so continue
        }
    }

    @Synchronized
    fun stopSearch() {
        if (!isSearching) {
            return
        }
        isSearching = false
        try {
            nsdManager.stopServiceDiscovery(this)
        } catch (e: Exception) {
            Log.e(TAG, "Issue stopping discovery", e)
        } finally {
            pending.clear()
            multicastLock?.let { if (it.isHeld) it.release() }
            multicastLock = null
        }
    }

    // Called as soon as service discovery begins.
    override fun onDiscoveryStarted(regType: String) {
        Log.d(TAG, "Service discovery started")
    }

    private val pending = ArrayDeque<NsdServiceInfo>()
    private val resolved = mutableMapOf<String, String>()
    private var resolving = false

    @Synchronized
    override fun onServiceFound(foundService: NsdServiceInfo) {
        if (!isSearching) return
        pending.addLast(foundService)
        resolveNext()
    }

    @Synchronized
    private fun resolveNext() {
        if (resolving) return
        val service = pending.pollFirst() ?: return
        resolving = true
        try {
            nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo?, code: Int) {
                    Log.w(TAG, "NSD resolve failed: $code")
                    finishResolve(null)
                }

                override fun onServiceResolved(info: NsdServiceInfo?) = finishResolve(info)
            })
        } catch (_: IllegalArgumentException) {
            finishResolve(null)
        }
    }

    @Synchronized
    private fun finishResolve(info: NsdServiceInfo?) {
        try {
            if (!isSearching) return
            val id = info?.attributes?.entries?.firstOrNull { it.key.equals("deviceId", true) }
                ?.value?.toString(Charsets.UTF_8) ?: return
            val host = info.host?.hostAddress ?: return
            if (id.isBlank() || info.port !in 1..65535) return
            resolved[info.serviceName] = id
            mDNSWorker.addDevice(LocalDevice(id, host, info.port))
        } finally {
            resolving = false
            resolveNext()
        }
    }

    @Synchronized
    override fun onServiceLost(service: NsdServiceInfo) {
        pending.removeAll { it.serviceName == service.serviceName }
        val id = resolved.remove(service.serviceName) ?: return
        if (id !in resolved.values) mDNSWorker.removeDevice(id)
    }

    override fun onDiscoveryStopped(serviceType: String) {
        Log.i(TAG, "Discovery stopped: $serviceType")
    }

    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
        Log.e(TAG, "Discovery failed: Error code:$errorCode")
        stopSearch()
    }

    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
        Log.e(TAG, "Discovery failed: Error code:$errorCode")
        stopSearch()
    }
}

object mDNSWorker {
    private val devices = java.util.concurrent.ConcurrentHashMap<String, LocalDevice>()
    private val listeners = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
    private val lostListeners = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
    private lateinit var helper: StationSearcher

    @Synchronized
    fun init(context: Context) {
        if (!isReady()) helper = StationSearcher(context.applicationContext)
    }
    fun reset() {
        stop()
        devices.clear()
        listeners.clear()
        lostListeners.clear()
    }

    fun stop() {
        if (isReady()) helper.stopSearch()
    }
    fun start() {
        helper.beginSearch()
    }
    fun isReady(): Boolean {
        return this::helper.isInitialized
    }
    fun addListener(uuid: String, listener: () -> Unit) {
        listeners[uuid] = listener
    }
    fun removeListener(uuid: String) {
        listeners.remove(uuid)
    }
    fun addOnLostListener(uuid: String, listener: () -> Unit) {
        lostListeners[uuid] = listener
    }
    fun removeOnLostListener(uuid: String) {
        lostListeners.remove(uuid)
    }
    fun removeAllListeners(uuid: String) {
        removeListener(uuid)
        removeOnLostListener(uuid)
    }
    fun addDevice(device: LocalDevice) {
        if (devices.put(device.uuid, device) != device) listeners[device.uuid]?.invoke()
    }

    fun removeDevice(uuid: String, callListener: Boolean = true) {
        if (devices.remove(uuid) != null && callListener) lostListeners[uuid]?.invoke()
    }

    fun getDevice(uuid: String): LocalDevice? = devices[uuid]
    fun deviceExists(uuid: String): Boolean = devices.containsKey(uuid)
}
