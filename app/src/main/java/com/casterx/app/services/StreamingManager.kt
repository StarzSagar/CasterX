package com.casterx.app.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.util.Log
import com.casterx.app.data.VideoRepository
import com.casterx.app.domain.SelectedVideo
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class StreamingStatus {
    STOPPED,
    STARTING,
    RUNNING,
    ERROR,
}

data class StreamingUiState(
    val status: StreamingStatus = StreamingStatus.STOPPED,
    val url: String? = null,
    val videoName: String? = null,
    val videoUri: Uri? = null,
    val error: String? = null,
)

class StreamingManager(
    context: Context,
    private val videoRepository: VideoRepository,
    private val port: Int = DEFAULT_PORT,
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = context.applicationContext
        .getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val lifecycleLock = Any()
    private val _state = MutableStateFlow(StreamingUiState())
    val state: StateFlow<StreamingUiState> = _state.asStateFlow()
    private val wifiNetworkAddresses = ConcurrentHashMap<Network, InetAddress>()

    val isRequestActive: Boolean
        get() = requested

    @Volatile
    private var currentServer: VideoHttpServer? = null

    @Volatile
    private var currentWifiAddress: InetAddress? = null

    @Volatile
    private var selectedVideo: SelectedVideo? = null

    @Volatile
    private var requested = false

    @Volatile
    private var closed = false

    private var networkMonitorJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshWifiNetwork(network)

        override fun onLost(network: Network) {
            wifiNetworkAddresses.remove(network)
            scheduleNetworkRefresh()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            refreshWifiNetwork(network, linkProperties)
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                refreshWifiNetwork(network)
            } else {
                wifiNetworkAddresses.remove(network)
                scheduleNetworkRefresh()
            }
        }
    }

    init {
        require(port in 0..65_535) { "The streaming port must be between 0 and 65535." }
        connectivityManager.registerNetworkCallback(
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build(),
            networkCallback,
        )
        scheduleNetworkRefresh()
    }

    fun start(video: SelectedVideo?) {
        if (closed) return
        selectedVideo = video
        requested = true
        ensureNetworkMonitor()
        _state.value = StreamingUiState(
            status = StreamingStatus.STARTING,
            videoName = video?.displayName,
            videoUri = video?.uri,
        )
        scope.launch {
            mutex.withLock {
                if (!closed && requested) startLocked()
            }
        }
    }

    fun stop() {
        requested = false
        networkMonitorJob?.cancel()
        networkMonitorJob = null
        scope.launch {
            mutex.withLock {
                stopServerLocked()
                _state.value = StreamingUiState()
            }
        }
    }

    fun onSelectedVideoChanged(video: SelectedVideo?) {
        selectedVideo = video
        if (video == null) {
            requested = false
            networkMonitorJob?.cancel()
            networkMonitorJob = null
            scope.launch {
                mutex.withLock {
                    stopServerLocked()
                    _state.value = StreamingUiState()
                }
            }
        } else if (requested) {
            _state.value = StreamingUiState(
                status = StreamingStatus.STARTING,
                videoName = video.displayName,
                videoUri = video.uri,
            )
            scope.launch {
                mutex.withLock {
                    if (!closed && requested) startLocked()
                }
            }
        }
    }

    fun close() {
        val serverToStop: VideoHttpServer?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            serverToStop = currentServer
            currentServer = null
        }
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (exception: IllegalArgumentException) {
            Log.w(TAG, "The Wi-Fi network callback was already unregistered", exception)
        }
        serverToStop?.stop()
        scope.cancel()
    }

    private suspend fun startLocked() {
        val video = selectedVideo
        if (video == null) {
            stopServerLocked()
            requested = false
            networkMonitorJob?.cancel()
            networkMonitorJob = null
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                error = "Select a lecture before starting the server.",
            )
            return
        }

        stopServerLocked()
        _state.value = StreamingUiState(
            status = StreamingStatus.STARTING,
            videoName = video.displayName,
            videoUri = video.uri,
        )
        val address = findWifiIpv4()
        currentWifiAddress = address
        if (address == null) {
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                error = "Connect to Wi-Fi to start local video streaming.",
            )
            return
        }

        lateinit var server: VideoHttpServer
        server = VideoHttpServer(
            source = videoRepository.createStreamingSource(video),
            mimeType = video.mimeType,
            bindAddress = address,
            port = port,
            onVideoUnavailable = { reportVideoUnavailable(server, video) },
        )
        try {
            server.start()
            synchronized(lifecycleLock) {
                if (closed) {
                    server.stop()
                    return
                }
                currentServer = server
            }
            val host = address.hostAddress
                ?: throw IOException("The Wi-Fi address could not be determined.")
            _state.value = StreamingUiState(
                status = StreamingStatus.RUNNING,
                url = "http://$host:${server.localPort}/video",
                videoName = video.displayName,
                videoUri = video.uri,
            )
        } catch (exception: IOException) {
            server.stop()
            failRequest()
            Log.e(TAG, "Unable to start the local video server", exception)
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                error = "Couldn't start streaming. Check Wi-Fi and make sure the video is still accessible.",
            )
        } catch (exception: SecurityException) {
            server.stop()
            failRequest()
            Log.e(TAG, "Access to the selected video was denied", exception)
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                error = "The selected video is no longer accessible. Select it again.",
            )
        } catch (exception: IllegalStateException) {
            server.stop()
            failRequest()
            Log.e(TAG, "The selected video source could not be opened", exception)
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                error = "The selected video source could not be opened. Select it again.",
            )
        } catch (exception: IllegalArgumentException) {
            server.stop()
            failRequest()
            Log.e(TAG, "The streaming server configuration is invalid", exception)
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                error = "The streaming server configuration is invalid.",
            )
        } catch (exception: UnsupportedOperationException) {
            server.stop()
            failRequest()
            Log.e(TAG, "The video provider does not support streaming", exception)
            _state.value = StreamingUiState(
                status = StreamingStatus.ERROR,
                videoName = video.displayName,
                error = "This video provider does not support streaming. Select another video.",
            )
        }
    }

    private fun stopServerLocked() {
        val serverToStop: VideoHttpServer?
        synchronized(lifecycleLock) {
            serverToStop = currentServer
            currentServer = null
        }
        serverToStop?.stop()
    }

    private fun failRequest() {
        requested = false
        networkMonitorJob?.cancel()
        networkMonitorJob = null
    }

    private fun reportVideoUnavailable(server: VideoHttpServer, video: SelectedVideo) {
        if (closed) return
        scope.launch {
            mutex.withLock {
                if (closed ||
                    !requested ||
                    currentServer !== server ||
                    selectedVideo?.uri != video.uri
                ) {
                    return@withLock
                }
                requested = false
                networkMonitorJob?.cancel()
                networkMonitorJob = null
                stopServerLocked()
                _state.value = StreamingUiState(
                    status = StreamingStatus.ERROR,
                    videoName = video.displayName,
                    error = "The selected video is no longer accessible. Select it again.",
                )
            }
        }
    }

    private fun scheduleNetworkRefresh() {
        if (closed) return
        scope.launch {
            reconcileWifiAddress(findWifiIpv4())
        }
    }

    private fun ensureNetworkMonitor() {
        if (networkMonitorJob?.isActive == true) return
        networkMonitorJob = scope.launch {
            while (requested && !closed) {
                delay(NETWORK_POLL_INTERVAL_MILLIS)
                if (requested && !closed) {
                    reconcileWifiAddress(findWifiIpv4())
                }
            }
        }
    }

    private suspend fun reconcileWifiAddress(address: InetAddress?) {
        mutex.withLock {
            if (closed) return
            val changed = currentWifiAddress != address
            currentWifiAddress = address
            if (requested && changed) {
                if (address == null) {
                    stopServerLocked()
                    _state.value = StreamingUiState(
                        status = StreamingStatus.ERROR,
                        videoName = selectedVideo?.displayName,
                        error = "Wi-Fi disconnected. The streaming server was stopped.",
                    )
                } else {
                    startLocked()
                }
            }
        }
    }

    private fun refreshWifiNetwork(network: Network, properties: LinkProperties? = null) {
        val linkProperties = properties ?: connectivityManager.getLinkProperties(network)
        val address = linkProperties?.linkAddresses
            ?.asSequence()
            ?.map { it.address }
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
        if (address == null) {
            wifiNetworkAddresses.remove(network)
        } else {
            wifiNetworkAddresses[network] = address
        }
        scheduleNetworkRefresh()
    }

    private fun findWifiIpv4(): InetAddress? {
        if (!wifiManager.isWifiEnabled) return null
        val activeNetwork = connectivityManager.activeNetwork
        if (activeNetwork != null) {
            val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val activeAddress = connectivityManager.getLinkProperties(activeNetwork)
                    ?.linkAddresses
                    ?.asSequence()
                    ?.map { it.address }
                    ?.filterIsInstance<Inet4Address>()
                    ?.firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                if (activeAddress != null) return activeAddress
            }
        }
        for ((network, knownAddress) in wifiNetworkAddresses) {
            val capabilities = connectivityManager.getNetworkCapabilities(network)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                wifiNetworkAddresses.remove(network, knownAddress)
                continue
            }
            val address = connectivityManager.getLinkProperties(network)
                ?.linkAddresses
                ?.asSequence()
                ?.map { it.address }
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress }
            if (address != null) {
                wifiNetworkAddresses[network] = address
                return address
            }
            wifiNetworkAddresses.remove(network, knownAddress)
        }
        return null
    }

    private companion object {
        const val TAG = "StreamingManager"
        const val DEFAULT_PORT = 8765
        const val NETWORK_POLL_INTERVAL_MILLIS = 1_500L
    }
}
