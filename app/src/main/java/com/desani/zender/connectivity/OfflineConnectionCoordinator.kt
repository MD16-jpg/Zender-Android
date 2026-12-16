package com.desani.zender.connectivity

import android.content.Context
import android.os.Environment
import com.desani.zender.domain.model.ConnectionMethod
import com.desani.zender.domain.model.PeerDevice
import com.desani.zender.domain.model.QrPairingPayload
import com.desani.zender.domain.model.TransferFileItem
import com.desani.zender.security.QrPayloadCodec
import com.desani.zender.security.SessionTokenManager
import com.desani.zender.security.TlsSocketFactoryProvider
import com.desani.zender.transfer.TransferEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLServerSocket

/**
 * Coordinates all 4 offline transports (Wi-Fi Direct, Local-Only Hotspot, Same Wi-Fi NSD,
 * Bluetooth RFCOMM) plus Manual IP/Port fallback and QR code pairing.
 */
@Singleton
class OfflineConnectionCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    val capabilityDetector: ConnectionCapabilityDetector,
    val wifiDirectController: WifiDirectController,
    val localHotspotController: LocalHotspotController,
    val localNetworkNsdController: LocalNetworkNsdController,
    val bluetoothRfcommController: BluetoothRfcommController,
    private val tlsSocketFactoryProvider: TlsSocketFactoryProvider,
    private val sessionTokenManager: SessionTokenManager,
    private val transferEngine: TransferEngine
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _selectedMethod = MutableStateFlow(ConnectionMethod.WIFI_DIRECT)
    val selectedMethod: StateFlow<ConnectionMethod> = _selectedMethod.asStateFlow()

    private val _connectedPeer = MutableStateFlow<PeerDevice?>(null)
    val connectedPeer: StateFlow<PeerDevice?> = _connectedPeer.asStateFlow()

    private val _activeQrPayload = MutableStateFlow<QrPairingPayload?>(null)
    val activeQrPayload: StateFlow<QrPairingPayload?> = _activeQrPayload.asStateFlow()

    private val _isReceiverServerRunning = MutableStateFlow(false)
    val isReceiverServerRunning: StateFlow<Boolean> = _isReceiverServerRunning.asStateFlow()

    private val _manualFallbackPeers = MutableStateFlow<List<PeerDevice>>(emptyList())

    val allDiscoveredPeers: StateFlow<List<PeerDevice>> = combine(
        wifiDirectController.discoveredPeers,
        localNetworkNsdController.nsdPeers,
        bluetoothRfcommController.bluetoothPeers,
        _manualFallbackPeers
    ) { p2p, nsd, bt, manual ->
        (manual + nsd + p2p + bt).distinctBy { it.deviceId }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var serverJob: Job? = null
    private var activeTlsServerSocket: SSLServerSocket? = null

    fun selectConnectionMethod(method: ConnectionMethod) {
        _selectedMethod.value = method
    }

    fun startDiscoveryForSelectedMethod(deviceDisplayName: String) {
        when (_selectedMethod.value) {
            ConnectionMethod.WIFI_DIRECT -> {
                wifiDirectController.startPeerDiscovery()
                localNetworkNsdController.startDiscovery()
            }
            ConnectionMethod.LOCAL_HOTSPOT -> {
                localHotspotController.startLocalHotspot()
            }
            ConnectionMethod.LOCAL_WIFI_NSD -> {
                localNetworkNsdController.registerLocalService(
                    displayName = deviceDisplayName,
                    port = WifiDirectController.DEFAULT_TRANSFER_PORT,
                    certFingerprintPrefix = tlsSocketFactoryProvider.localCertificateSha256Fingerprint
                )
                localNetworkNsdController.startDiscovery()
            }
            ConnectionMethod.BLUETOOTH_RFCOMM -> {
                bluetoothRfcommController.startDiscovery()
            }
        }
    }

    /**
     * Adds a peer via Manual IP & Port fallback when automatic multicast/P2P discovery
     * is blocked by OEM battery policies or AP isolation.
     */
    fun addManualPeerFallback(displayName: String, ipAddress: String, port: Int): PeerDevice {
        val peer = PeerDevice(
            deviceId = "manual_${ipAddress}_$port",
            displayName = displayName.ifBlank { "Manual Peer ($ipAddress)" },
            hostAddress = ipAddress.trim(),
            port = port,
            connectionMethod = _selectedMethod.value,
            isAuthenticated = false,
            signalStrengthLevel = 4
        )
        _manualFallbackPeers.value = _manualFallbackPeers.value.filterNot { it.deviceId == peer.deviceId } + peer
        _connectedPeer.value = peer
        return peer
    }

    /**
     * Generates a fresh, short-lived (2-minute) QR pairing session without exposing any passwords.
     */
    fun generateFreshQrPairingPayload(deviceDisplayName: String): QrPairingPayload {
        val session = sessionTokenManager.createEphemeralSession()
        val hotspotState = localHotspotController.hotspotState.value
        val hostIp = when {
            hotspotState.isActive -> hotspotState.hostGatewayIp
            wifiDirectController.connectionInfo.value?.groupFormed == true ->
                wifiDirectController.connectionInfo.value?.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
            else -> capabilityDetector.resolveActiveLocalIpv4Address() ?: "192.168.49.1"
        }

        val payload = QrPairingPayload(
            protocolVersion = QrPayloadCodec.CURRENT_PROTOCOL_VERSION,
            sessionId = session.sessionId,
            sessionTokenHash = session.tokenHashSha256,
            ephemeralChallengeNonce = session.challengeNonce,
            peerDisplayName = deviceDisplayName,
            connectionMethod = _selectedMethod.value,
            hostAddress = hostIp,
            port = WifiDirectController.DEFAULT_TRANSFER_PORT,
            hotspotSsidHint = hotspotState.ssid,
            tlsCertSha256Fingerprint = tlsSocketFactoryProvider.localCertificateSha256Fingerprint,
            issuedAtEpochMillis = session.issuedAtMillis,
            expiresAtEpochMillis = session.expiresAtMillis
        )
        _activeQrPayload.value = payload
        return payload
    }

    fun confirmQrPairing(payload: QrPairingPayload): PeerDevice {
        val peer = PeerDevice(
            deviceId = "qr_${payload.sessionId.take(12)}",
            displayName = payload.peerDisplayName,
            hostAddress = payload.hostAddress,
            port = payload.port,
            connectionMethod = payload.connectionMethod,
            isAuthenticated = true,
            tlsCertificateFingerprint = payload.tlsCertSha256Fingerprint
        )
        _connectedPeer.value = peer
        return peer
    }

    fun setActivePeer(peer: PeerDevice) {
        _connectedPeer.value = peer
    }

    /**
     * Starts an authenticated TLS receiver socket listener (and optional Bluetooth RFCOMM fallback listener).
     */
    fun startReceivingServer(
        deviceDisplayName: String,
        downloadDirectory: File = defaultDownloadDirectory(),
        autoAccept: Boolean = false,
        maxFileSizeMb: Long = 51_200L
    ) {
        if (_isReceiverServerRunning.value) return
        _isReceiverServerRunning.value = true

        localNetworkNsdController.registerLocalService(
            displayName = deviceDisplayName,
            port = WifiDirectController.DEFAULT_TRANSFER_PORT,
            certFingerprintPrefix = tlsSocketFactoryProvider.localCertificateSha256Fingerprint
        )

        serverJob = scope.launch {
            try {
                val tlsServer = tlsSocketFactoryProvider.createTlsServerSocket(
                    port = WifiDirectController.DEFAULT_TRANSFER_PORT,
                    expectedPeerFingerprintSha256 = null
                )
                activeTlsServerSocket = tlsServer

                while (isActive && _isReceiverServerRunning.value) {
                    val clientSocket = runCatching { tlsServer.accept() }.getOrNull() ?: break

                    // Tune the accepted TLS socket for sustained large-file transfers.
                    clientSocket.tcpNoDelay = true
                    clientSocket.keepAlive = true
                    clientSocket.sendBufferSize = 1024 * 1024
                    clientSocket.receiveBufferSize = 1024 * 1024
                    clientSocket.soTimeout = 120_000

                    launch {
                        clientSocket.use { sock ->
                            transferEngine.receiveFileFromStream(
                                rawInput = sock.inputStream,
                                rawOutput = sock.outputStream,
                                connectionMethod = _selectedMethod.value,
                                destinationDirectory = downloadDirectory,
                                autoAccept = autoAccept,
                                maxAllowedFileSizeMb = maxFileSizeMb
                            )
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                _isReceiverServerRunning.value = false
            }
        }
    }

    fun stopReceivingServer() {
        _isReceiverServerRunning.value = false
        runCatching { activeTlsServerSocket?.close() }
        activeTlsServerSocket = null
        serverJob?.cancel()
        serverJob = null
    }

    /**
     * Sends all queued files to the connected peer using TLS-pinned sockets or Bluetooth RFCOMM fallback.
     */
    suspend fun sendQueuedFilesToPeer(
        peer: PeerDevice,
        files: List<TransferFileItem>,
        maxFileSizeMb: Long = 51_200L
    ): List<Result<TransferFileItem>> = withContext(Dispatchers.IO) {
        val results = mutableListOf<Result<TransferFileItem>>()
        val session = sessionTokenManager.createEphemeralSession()

        for (fileItem in files) {
            val result = if (peer.connectionMethod == ConnectionMethod.BLUETOOTH_RFCOMM && !peer.bluetoothMacAddress.isNullOrBlank()) {
                val btSocket = bluetoothRfcommController.connectRfcommClient(peer.bluetoothMacAddress)
                if (btSocket == null) {
                    Result.failure( IllegalStateException("Bluetooth RFCOMM connection failed to ${peer.displayName}"))
                } else {
                    btSocket.use { sock ->
                        transferEngine.sendFileOverStream(
                            fileItem = fileItem,
                            peer = peer,
                            sessionId = session.sessionId,
                            sessionNonce = session.challengeNonce,
                            localCertFingerprint = tlsSocketFactoryProvider.localCertificateSha256Fingerprint,
                            rawInput = sock.inputStream,
                            rawOutput = sock.outputStream,
                            maxAllowedFileSizeMb = maxFileSizeMb
                        )
                    }
                }
            } else {
                val hostIp = peer.hostAddress
                    ?: wifiDirectController.connectionInfo.value?.groupOwnerAddress?.hostAddress
                    ?: "192.168.49.1"

                runCatching {
                    tlsSocketFactoryProvider.connectTlsClientSocket(
                        host = hostIp,
                        port = peer.port,
                        expectedPeerFingerprintSha256 = peer.tlsCertificateFingerprint
                    ).use { tlsSocket ->
                        transferEngine.sendFileOverStream(
                            fileItem = fileItem,
                            peer = peer,
                            sessionId = session.sessionId,
                            sessionNonce = session.challengeNonce,
                            localCertFingerprint = tlsSocketFactoryProvider.localCertificateSha256Fingerprint,
                            rawInput = tlsSocket.inputStream,
                            rawOutput = tlsSocket.outputStream,
                            maxAllowedFileSizeMb = maxFileSizeMb
                        ).getOrThrow()
                    }
                }
            }
            results.add(result)
        }
        results
    }

    fun defaultDownloadDirectory(): File {
        val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val zenderDir = File(publicDownloads, "Zender")
        return if (zenderDir.exists() || zenderDir.mkdirs()) {
            zenderDir
        } else {
            File(context.filesDir, "ZenderDownloads").apply { mkdirs() }
        }
    }
}
