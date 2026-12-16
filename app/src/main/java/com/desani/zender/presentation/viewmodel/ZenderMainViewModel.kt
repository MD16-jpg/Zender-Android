package com.desani.zender.presentation.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.desani.zender.connectivity.ConnectionCapabilityDetector
import com.desani.zender.connectivity.LocalHotspotController
import com.desani.zender.connectivity.OfflineConnectionCoordinator
import com.desani.zender.data.preferences.UserPreferencesRepository
import com.desani.zender.data.repository.StorageSafRepository
import com.desani.zender.database.dao.PairedDeviceDao
import com.desani.zender.database.dao.TransferFileDao
import com.desani.zender.database.dao.TransferHistoryDao
import com.desani.zender.database.entity.AppSettingsEntity
import com.desani.zender.database.entity.PairedDeviceEntity
import com.desani.zender.database.entity.TransferHistoryEntity
import com.desani.zender.domain.model.AppNotificationItem
import com.desani.zender.domain.model.ConnectionMethod
import com.desani.zender.domain.model.DeviceCapabilityReport
import com.desani.zender.domain.model.PeerDevice
import com.desani.zender.domain.model.QrPairingPayload
import com.desani.zender.domain.model.TransferFileItem
import com.desani.zender.domain.model.ZenderErrorCode
import com.desani.zender.security.QrPayloadCodec
import com.desani.zender.security.SessionTokenManager
import com.desani.zender.security.TlsSocketFactoryProvider
import com.desani.zender.security.ZenderPermissionManager
import com.desani.zender.service.TransferForegroundService
import com.desani.zender.transfer.TransferEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class ZenderMainViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val preferencesRepository: UserPreferencesRepository,
    private val storageSafRepository: StorageSafRepository,
    private val connectionCoordinator: OfflineConnectionCoordinator,
    private val capabilityDetector: ConnectionCapabilityDetector,
    private val transferEngine: TransferEngine,
    private val transferHistoryDao: TransferHistoryDao,
    private val transferFileDao: TransferFileDao,
    private val pairedDeviceDao: PairedDeviceDao,
    private val sessionTokenManager: SessionTokenManager,
    private val tlsProvider: TlsSocketFactoryProvider,
    val permissionManager: ZenderPermissionManager
) : ViewModel() {

    val settings: StateFlow<AppSettingsEntity> = preferencesRepository.settingsFlow.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        AppSettingsEntity(
            deviceDisplayName = "Zender Android",
            themeMode = "DARK",
            defaultDownloadUri = "/storage/emulated/0/Download/Zender",
            soundEnabled = true,
            vibrationEnabled = true,
            autoAcceptTrustedPeers = false,
            maxFileSizeLimitMb = 51_200L,
            maxConcurrentTransfers = 2,
            showBilingualErrors = true,
            onboardingCompleted = false
        )
    )

    val selectedMethod: StateFlow<ConnectionMethod> = connectionCoordinator.selectedMethod
    val discoveredPeers: StateFlow<List<PeerDevice>> = connectionCoordinator.allDiscoveredPeers
    val connectedPeer: StateFlow<PeerDevice?> = connectionCoordinator.connectedPeer
    val hotspotState: StateFlow<LocalHotspotController.HotspotSessionState> =
        connectionCoordinator.localHotspotController.hotspotState
    val wifiDirectStatus: StateFlow<String> = connectionCoordinator.wifiDirectController.statusMessage
    val isReceiverActive: StateFlow<Boolean> = connectionCoordinator.isReceiverServerRunning

    val activeQueue: StateFlow<List<TransferFileItem>> = transferEngine.activeQueue
    val overallSpeedBytesPerSec: StateFlow<Long> = transferEngine.overallSpeedBytesPerSec
    val pendingIncomingOffer: StateFlow<TransferEngine.IncomingOfferRequest?> =
        transferEngine.pendingIncomingApproval

    val transferHistory: StateFlow<List<TransferHistoryEntity>> =
        transferHistoryDao.observeAllHistory().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val pairedDevices: StateFlow<List<PairedDeviceEntity>> =
        pairedDeviceDao.observePairedDevices().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _selectedSendFiles = MutableStateFlow<List<TransferFileItem>>(emptyList())
    val selectedSendFiles: StateFlow<List<TransferFileItem>> = _selectedSendFiles.asStateFlow()

    private val _receivedFilesList = MutableStateFlow<List<TransferFileItem>>(emptyList())
    val receivedFilesList: StateFlow<List<TransferFileItem>> = _receivedFilesList.asStateFlow()

    private val _capabilityReport = MutableStateFlow(capabilityDetector.inspectCapabilities())
    val capabilityReport: StateFlow<DeviceCapabilityReport> = _capabilityReport.asStateFlow()

    private val _storageQuota = MutableStateFlow(storageSafRepository.inspectStorageQuota())
    val storageQuota: StateFlow<StorageSafRepository.StorageQuotaBreakdown> = _storageQuota.asStateFlow()

    private val _activeQrPayload = MutableStateFlow<QrPairingPayload?>(null)
    val activeQrPayload: StateFlow<QrPairingPayload?> = _activeQrPayload.asStateFlow()

    private val _scannedQrConfirmationCandidate = MutableStateFlow<QrPairingPayload?>(null)
    val scannedQrConfirmationCandidate: StateFlow<QrPairingPayload?> = _scannedQrConfirmationCandidate.asStateFlow()

    private val _activeBannerError = MutableStateFlow<String?>(null)
    val activeBannerError: StateFlow<String?> = _activeBannerError.asStateFlow()

    private val _notifications = MutableStateFlow<List<AppNotificationItem>>(
        listOf(
            AppNotificationItem(
                id = "welcome_sec",
                title = "TLS 1.3 Ephemeral Certificate Active",
                message = "SHA-256 Fingerprint: ${tlsProvider.localCertificateSha256Fingerprint.take(24)}...",
                gujaratiSubtitle = "તમારું ઓફલાઇન કનેક્શન TLS અને SHA-256 દ્વારા સુરક્ષિત છે.",
                timestampMillis = System.currentTimeMillis()
            )
        )
    )
    val notifications: StateFlow<List<AppNotificationItem>> = _notifications.asStateFlow()

    init {
        refreshStorageAndCapabilities()
    }

    fun refreshStorageAndCapabilities() {
        viewModelScope.launch {
            _capabilityReport.value = capabilityDetector.inspectCapabilities()
            _storageQuota.value = storageSafRepository.inspectStorageQuota()
            _receivedFilesList.value = storageSafRepository.listReceivedZenderFiles()
        }
    }

    fun dismissBannerError() {
        _activeBannerError.value = null
    }

    fun postError(errorCode: ZenderErrorCode, customDetail: String? = null) {
        val includeGujarati = settings.value.showBilingualErrors
        val formatted = errorCode.formattedMessage(includeGujarati) +
            (if (!customDetail.isNullOrBlank()) "\n$customDetail" else "")
        _activeBannerError.value = formatted
        appendNotification(
            title = errorCode.name.replace('_', ' '),
            message = errorCode.englishMessage,
            gujarati = errorCode.gujaratiMessage,
            isError = true
        )
    }

    fun appendNotification(title: String, message: String, gujarati: String, isError: Boolean = false) {
        val item = AppNotificationItem(
            id = UUID.randomUUID().toString(),
            title = title,
            message = message,
            gujaratiSubtitle = gujarati,
            timestampMillis = System.currentTimeMillis(),
            isError = isError
        )
        _notifications.update { listOf(item) + it }
    }

    fun markAllNotificationsRead() {
        _notifications.update { list -> list.map { it.copy(isRead = true) } }
    }

    fun clearNotifications() {
        _notifications.value = emptyList()
    }

    fun selectConnectionMethod(method: ConnectionMethod) {
        connectionCoordinator.selectConnectionMethod(method)
        refreshStorageAndCapabilities()
    }

    fun startOfflineDiscovery() {
        val report = capabilityDetector.inspectCapabilities()
        _capabilityReport.value = report

        val method = selectedMethod.value
        val requiredPerms = permissionManager.getRequiredPermissionsForMethod(method)
        if (!permissionManager.arePermissionsGranted(requiredPerms)) {
            postError(ZenderErrorCode.PERMISSION_DENIED)
            return
        }

        when (method) {
            ConnectionMethod.WIFI_DIRECT,
            ConnectionMethod.LOCAL_WIFI_NSD -> {
                if (!report.isWifiEnabled) {
                    postError(ZenderErrorCode.WIFI_DISABLED)
                    return
                }
                if (report.sdkInt < 33 && !report.isLocationServiceEnabled) {
                    postError(ZenderErrorCode.LOCATION_MODE_DISABLED)
                    return
                }
            }
            ConnectionMethod.LOCAL_HOTSPOT -> {
                if (!report.isLocationServiceEnabled) {
                    postError(ZenderErrorCode.LOCATION_MODE_DISABLED)
                    return
                }
            }
            ConnectionMethod.BLUETOOTH_RFCOMM -> {
                if (!report.isBluetoothEnabled) {
                    postError(ZenderErrorCode.BLUETOOTH_DISABLED)
                    return
                }
            }
        }

        connectionCoordinator.startDiscoveryForSelectedMethod(settings.value.deviceDisplayName)
    }

    fun startReceiveMode() {
        val cfg = settings.value
        val targetDir = File(cfg.defaultDownloadUri).takeIf { it.exists() || it.mkdirs() }
            ?: connectionCoordinator.defaultDownloadDirectory()

        connectionCoordinator.startReceivingServer(
            deviceDisplayName = cfg.deviceDisplayName,
            downloadDirectory = targetDir,
            autoAccept = cfg.autoAcceptTrustedPeers,
            maxFileSizeMb = cfg.maxFileSizeLimitMb
        )
        generateNewQrPairingSession()
    }

    fun stopReceiveMode() {
        connectionCoordinator.stopReceivingServer()
        connectionCoordinator.localHotspotController.stopLocalHotspot()
    }

    fun generateNewQrPairingSession(): QrPairingPayload {
        val payload = connectionCoordinator.generateFreshQrPairingPayload(settings.value.deviceDisplayName)
        _activeQrPayload.value = payload
        return payload
    }

    fun onRawQrCodeScanned(rawText: String) {
        when (val result = QrPayloadCodec.decodeAndValidate(rawText, sessionTokenManager)) {
            is QrPayloadCodec.ValidationResult.Valid -> {
                // Require explicit user confirmation before pairing
                _scannedQrConfirmationCandidate.value = result.payload
            }
            is QrPayloadCodec.ValidationResult.Rejected -> {
                postError(ZenderErrorCode.QR_INVALID_OR_EXPIRED, result.reason)
            }
        }
    }

    fun confirmScannedQrPairing(payload: QrPairingPayload) {
        _scannedQrConfirmationCandidate.value = null
        val peer = connectionCoordinator.confirmQrPairing(payload)
        viewModelScope.launch {
            pairedDeviceDao.upsertPairedDevice(
                PairedDeviceEntity(
                    deviceId = peer.deviceId,
                    displayName = peer.displayName,
                    lastConnectionMethod = peer.connectionMethod.name,
                    tlsCertFingerprintSha256 = payload.tlsCertSha256Fingerprint,
                    firstPairedAtMillis = System.currentTimeMillis(),
                    lastConnectedAtMillis = System.currentTimeMillis(),
                    totalFilesExchanged = 0,
                    isTrustedPeer = true
                )
            )
        }
        appendNotification(
            title = "Paired with ${peer.displayName}",
            message = "Authenticated via SHA-256 certificate pinning (${peer.hostAddress}:${peer.port})",
            gujarati = "${peer.displayName} સાથે સુરક્ષિત રીતે જોડાણ થયું."
        )
    }

    fun rejectScannedQrPairing() {
        _scannedQrConfirmationCandidate.value = null
    }

    fun connectToDiscoveredPeer(peer: PeerDevice) {
        if (peer.connectionMethod == ConnectionMethod.WIFI_DIRECT && peer.hostAddress == null) {
            connectionCoordinator.wifiDirectController.connectToPeer(peer.deviceId) { ok, msg ->
                if (!ok) {
                    postError(ZenderErrorCode.DEVICE_UNAVAILABLE, msg)
                }
            }
        }
        connectionCoordinator.setActivePeer(peer)
    }

    fun connectManualIpPeer(displayName: String, ipAddress: String, portText: String) {
        val port = portText.toIntOrNull()?.takeIf { it in 1024..65535 } ?: 9443
        if (ipAddress.isBlank()) {
            postError(ZenderErrorCode.DEVICE_UNAVAILABLE, "Please enter a valid local IPv4 address.")
            return
        }
        connectionCoordinator.addManualPeerFallback(displayName, ipAddress, port)
    }

    fun onFilesSelectedFromSaf(uris: List<Uri>) {
        viewModelScope.launch {
            val resolved = storageSafRepository.resolveMultipleUris(uris)
            if (resolved.isEmpty()) {
                postError(ZenderErrorCode.FILE_READ_FAILURE)
            } else {
                _selectedSendFiles.update { current ->
                    (current + resolved).distinctBy { it.uriString }
                }
            }
        }
    }

    fun onFolderSelectedFromSaf(treeUri: Uri) {
        viewModelScope.launch {
            val resolved = storageSafRepository.resolveFolderTreeUri(treeUri)
            if (resolved.isEmpty()) {
                postError(ZenderErrorCode.FILE_READ_FAILURE, "Selected folder contains no readable files.")
            } else {
                _selectedSendFiles.update { current ->
                    (current + resolved).distinctBy { it.uriString }
                }
            }
        }
    }

    fun removeSelectedFile(fileId: String) {
        _selectedSendFiles.update { list -> list.filterNot { it.id == fileId } }
    }

    fun clearSelectedFiles() {
        _selectedSendFiles.value = emptyList()
    }

    fun enqueueAndStartTransfer(onTransferStarted: () -> Unit) {
        val files = _selectedSendFiles.value
        val peer = connectedPeer.value
        if (files.isEmpty()) return
        if (peer == null) {
            postError(ZenderErrorCode.DEVICE_UNAVAILABLE, "Please pair or select a nearby device first.")
            return
        }

        transferEngine.configureConcurrencyLimit(settings.value.maxConcurrentTransfers)
        transferEngine.enqueueFilesForSending(files)
        TransferForegroundService.startServiceIfNeeded(appContext)
        onTransferStarted()

        viewModelScope.launch {
            connectionCoordinator.sendQueuedFilesToPeer(
                peer = peer,
                files = files,
                maxFileSizeMb = settings.value.maxFileSizeLimitMb
            )
            refreshStorageAndCapabilities()
        }
    }

    fun pauseTransfer(fileId: String) = transferEngine.pauseTransfer(fileId)
    fun resumeTransfer(fileId: String) = transferEngine.resumeTransfer(fileId)
    fun cancelTransfer(fileId: String) = transferEngine.cancelTransfer(fileId)
    fun clearCompletedQueue() = transferEngine.clearCompletedFromQueue()

    fun clearAllHistory() {
        viewModelScope.launch {
            transferHistoryDao.clearAllHistory()
            transferFileDao.clearCompletedAndCancelled()
        }
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            preferencesRepository.setOnboardingCompleted(true)
        }
    }

    fun updateDeviceName(name: String) {
        viewModelScope.launch { preferencesRepository.updateDeviceName(name) }
    }

    fun updateThemeMode(mode: String) {
        viewModelScope.launch { preferencesRepository.updateThemeMode(mode) }
    }

    fun updateAutoAccept(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateAutoAccept(enabled) }
    }

    fun updateSoundAndVibration(sound: Boolean, vibration: Boolean) {
        viewModelScope.launch { preferencesRepository.updateSoundAndVibration(sound, vibration) }
    }

    fun updateTransferLimits(maxMb: Long, maxConcurrent: Int) {
        viewModelScope.launch {
            preferencesRepository.updateTransferLimits(maxMb, maxConcurrent)
            transferEngine.configureConcurrencyLimit(maxConcurrent)
        }
    }

    fun updateBilingualErrors(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateBilingualErrors(enabled) }
    }

    fun getLocalTlsFingerprint(): String = tlsProvider.localCertificateSha256Fingerprint
}
