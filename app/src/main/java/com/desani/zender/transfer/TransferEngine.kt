package com.desani.zender.transfer

import android.content.Context
import android.net.Uri
import android.os.StatFs
import com.desani.zender.database.dao.TransferFileDao
import com.desani.zender.database.dao.TransferHistoryDao
import com.desani.zender.database.entity.TransferFileEntity
import com.desani.zender.database.entity.TransferHistoryEntity
import com.desani.zender.domain.model.ConnectionMethod
import com.desani.zender.domain.model.FileCategory
import com.desani.zender.domain.model.PeerDevice
import com.desani.zender.domain.model.TransferDirection
import com.desani.zender.domain.model.TransferFileItem
import com.desani.zender.domain.model.TransferStatus
import com.desani.zender.domain.model.ZenderErrorCode
import com.desani.zender.security.FileNameSanitizer
import com.desani.zender.security.SessionTokenManager
import com.desani.zender.security.Sha256Verifier
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Production chunked binary transfer engine with:
 * - Versioned message framing
 * - Authenticated session handshake
 * - Bounded 64 KB buffers (never loads full files into RAM)
 * - Safe chunk offset resume verification
 * - End-to-end streaming SHA-256 verification before marking COMPLETED
 * - Configurable concurrent transfer limits via Semaphore
 */
@Singleton
class TransferEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transferFileDao: TransferFileDao,
    private val transferHistoryDao: TransferHistoryDao,
    private val sessionTokenManager: SessionTokenManager
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeQueue = MutableStateFlow<List<TransferFileItem>>(emptyList())
    val activeQueue: StateFlow<List<TransferFileItem>> = _activeQueue.asStateFlow()

    private val _overallSpeedBytesPerSec = MutableStateFlow(0L)
    val overallSpeedBytesPerSec: StateFlow<Long> = _overallSpeedBytesPerSec.asStateFlow()

    private val _pendingIncomingApproval = MutableStateFlow<IncomingOfferRequest?>(null)
    val pendingIncomingApproval: StateFlow<IncomingOfferRequest?> = _pendingIncomingApproval.asStateFlow()

    private val pausedFileIds = ConcurrentHashMap.newKeySet<String>()
    private val cancelledFileIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var concurrencySemaphore = Semaphore(2)

    data class IncomingOfferRequest(
        val sessionId: String,
        val peerName: String,
        val fileName: String,
        val fileSizeBytes: Long,
        val mimeType: String,
        val expectedSha256: String,
        val responseCallback: (Boolean) -> Unit
    )

    fun configureConcurrencyLimit(maxConcurrent: Int) {
        concurrencySemaphore = Semaphore(maxConcurrent.coerceIn(1, 4))
    }

    fun enqueueFilesForSending(files: List<TransferFileItem>) {
        _activeQueue.update { current ->
            val existingIds = current.map { it.id }.toSet()
            current + files.filterNot { existingIds.contains(it.id) }
        }
    }

    fun pauseTransfer(fileId: String) {
        pausedFileIds.add(fileId)
        updateQueueItemStatus(fileId, TransferStatus.PAUSED)
    }

    fun resumeTransfer(fileId: String) {
        pausedFileIds.remove(fileId)
        updateQueueItemStatus(fileId, TransferStatus.IN_PROGRESS)
    }

    fun cancelTransfer(fileId: String) {
        cancelledFileIds.add(fileId)
        pausedFileIds.remove(fileId)
        updateQueueItemStatus(fileId, TransferStatus.CANCELLED, ZenderErrorCode.USER_CANCELLED.formattedMessage())
    }

    fun cancelAllActiveTransfers() {
        _activeQueue.value.forEach { item ->
            if (!item.status.isTerminal) {
                cancelTransfer(item.id)
            }
        }
    }

    fun clearCompletedFromQueue() {
        _activeQueue.update { list -> list.filterNot { it.status == TransferStatus.COMPLETED } }
    }

    /**
     * Executes an outgoing file transfer over an authenticated socket stream
     * (TLS TCP socket or RFCOMM Bluetooth stream).
     */
    suspend fun sendFileOverStream(
        fileItem: TransferFileItem,
        peer: PeerDevice,
        sessionId: String,
        sessionNonce: String,
        localCertFingerprint: String,
        rawInput: InputStream,
        rawOutput: java.io.OutputStream,
        maxAllowedFileSizeMb: Long = 51_200L
    ): Result<TransferFileItem> = withContext(Dispatchers.IO) {
        concurrencySemaphore.withPermit {
            val dataIn = DataInputStream(BufferedInputStream(rawInput))
            val dataOut = DataOutputStream(BufferedOutputStream(rawOutput))
            val startedAt = System.currentTimeMillis()

            try {
                val maxBytes = maxAllowedFileSizeMb * 1024L * 1024L
                if (fileItem.sizeBytes > maxBytes) {
                    val msg = ZenderErrorCode.FILE_SIZE_LIMIT_EXCEEDED.formattedMessage()
                    updateQueueItemStatus(fileItem.id, TransferStatus.FAILED, msg)
                    return@withPermit Result.failure(IOException(msg))
                }

                updateQueueItemStatus(fileItem.id, TransferStatus.HANDSHAKING)

                // 1. Authenticated Session Handshake
                val hmac = sessionTokenManager.computeHandshakeHmac(
                    keyMaterial = "ZENDER_V1_AUTH",
                    sessionId = sessionId,
                    nonce = sessionNonce,
                    certFingerprint = localCertFingerprint
                )
                val helloJson = JSONObject().apply {
                    put("sessionId", sessionId)
                    put("nonce", sessionNonce)
                    put("senderName", android.os.Build.MODEL ?: "Zender Phone")
                    put("certFp", localCertFingerprint)
                    put("hmac", hmac)
                }
                TransferProtocolFrame.writeFrame(
                    output = dataOut,
                    type = TransferProtocolFrame.FrameType.HELLO_HANDSHAKE,
                    payload = helloJson.toString().toByteArray(Charsets.UTF_8)
                )

                val ackFrame = TransferProtocolFrame.readFrame(dataIn)
                if (ackFrame.type != TransferProtocolFrame.FrameType.HANDSHAKE_ACK) {
                    throw IOException("Peer rejected session handshake.")
                }

                // 2. Pre-calculate source SHA-256 using streaming 64 KB buffer
                val sourceUri = Uri.parse(fileItem.uriString)
                val expectedSha256 = fileItem.sha256Checksum ?: computeUriSha256(sourceUri)
                    ?: throw IOException(ZenderErrorCode.FILE_READ_FAILURE.formattedMessage())

                // 3. Exchange File Metadata Offer
                val metaJson = JSONObject().apply {
                    put("fileId", fileItem.id)
                    put("fileName", fileItem.sanitizedFileName)
                    put("mimeType", fileItem.mimeType)
                    put("sizeBytes", fileItem.sizeBytes)
                    put("relativePath", fileItem.relativePath)
                    put("sha256", expectedSha256)
                }
                TransferProtocolFrame.writeFrame(
                    output = dataOut,
                    type = TransferProtocolFrame.FrameType.FILE_METADATA_OFFER,
                    payload = metaJson.toString().toByteArray(Charsets.UTF_8)
                )

                val metaRespFrame = TransferProtocolFrame.readFrame(dataIn)
                if (metaRespFrame.type != TransferProtocolFrame.FrameType.FILE_METADATA_RESPONSE) {
                    throw IOException("Unexpected frame waiting for metadata response: ${metaRespFrame.type}")
                }
                val metaResp = JSONObject(String(metaRespFrame.payload, Charsets.UTF_8))
                val accepted = metaResp.optBoolean("accepted", false)
                if (!accepted) {
                    val reason = metaResp.optString("reason", "Peer declined file transfer.")
                    updateQueueItemStatus(fileItem.id, TransferStatus.CANCELLED, reason)
                    return@withPermit Result.failure(IOException(reason))
                }

                // Safe resume offset negotiated with peer
                val resumeOffset = metaResp.optLong("resumeOffsetBytes", 0L).coerceIn(0L, fileItem.sizeBytes)

                // 4. Chunked Binary Streaming (64 KB bounded buffer)
                updateQueueItemStatus(fileItem.id, TransferStatus.IN_PROGRESS)
                val chunkBuffer = ByteArray(TransferProtocolFrame.STREAM_CHUNK_SIZE_BYTES)
                var currentOffset = resumeOffset
                var lastSpeedTickMillis = System.currentTimeMillis()
                var bytesSinceLastTick = 0L

                openSourceStreamAtOffset(sourceUri, resumeOffset).use { fileStream ->
                    while (coroutineContext.isActive && currentOffset < fileItem.sizeBytes) {
                        if (cancelledFileIds.contains(fileItem.id)) {
                            TransferProtocolFrame.writeFrame(
                                dataOut,
                                TransferProtocolFrame.FrameType.CANCEL_TRANSFER,
                                ByteArray(0)
                            )
                            throw CancellationException(ZenderErrorCode.USER_CANCELLED.formattedMessage())
                        }

                        while (pausedFileIds.contains(fileItem.id)) {
                            if (cancelledFileIds.contains(fileItem.id)) {
                                break
                            }
                            kotlinx.coroutines.delay(250L)
                        }
                        if (cancelledFileIds.contains(fileItem.id)) {
                            TransferProtocolFrame.writeFrame(
                                dataOut,
                                TransferProtocolFrame.FrameType.CANCEL_TRANSFER,
                                ByteArray(0)
                            )
                            throw CancellationException(ZenderErrorCode.USER_CANCELLED.formattedMessage())
                        }

                        val bytesRead = fileStream.read(chunkBuffer)
                        if (bytesRead == -1) {
                            throw IOException("Source file ended before all expected bytes were read.")
                        }
                        if (bytesRead == 0) {
                            continue
                        }
                        if (bytesRead.toLong() > fileItem.sizeBytes - currentOffset) {
                            throw IOException("Source file size changed during transfer.")
                        }

                        TransferProtocolFrame.writeChunkFrame(
                            output = dataOut,
                            chunkOffset = currentOffset,
                            buffer = chunkBuffer,
                            length = bytesRead
                        )
                        currentOffset += bytesRead
                        bytesSinceLastTick += bytesRead

                        val now = System.currentTimeMillis()
                        val elapsedMs = (now - lastSpeedTickMillis).coerceAtLeast(1L)
                        if (elapsedMs >= 250L || currentOffset == fileItem.sizeBytes) {
                            val speedBps = (bytesSinceLastTick * 1000L) / elapsedMs
                            val remainingBytes = (fileItem.sizeBytes - currentOffset).coerceAtLeast(0L)
                            val etaSec = if (speedBps > 0L) remainingBytes / speedBps else -1L

                            updateQueueProgress(
                                fileId = fileItem.id,
                                bytesTransferred = currentOffset,
                                speedBps = speedBps,
                                etaSeconds = etaSec
                            )
                            _overallSpeedBytesPerSec.value = speedBps
                            transferFileDao.updateProgress(
                                fileId = fileItem.id,
                                offsetBytes = currentOffset,
                                status = TransferStatus.IN_PROGRESS.name,
                                timestamp = now
                            )
                            lastSpeedTickMillis = now
                            bytesSinceLastTick = 0L
                        }
                    }
                }

                // 5. Send EOF Digest Frame & await peer SHA-256 verification
                updateQueueItemStatus(fileItem.id, TransferStatus.VERIFYING_HASH)
                val eofJson = JSONObject().apply {
                    put("fileId", fileItem.id)
                    put("totalBytes", currentOffset)
                    put("sha256", expectedSha256)
                }
                TransferProtocolFrame.writeFrame(
                    output = dataOut,
                    type = TransferProtocolFrame.FrameType.FILE_EOF_DIGEST,
                    payload = eofJson.toString().toByteArray(Charsets.UTF_8)
                )

                val verifyFrame = TransferProtocolFrame.readFrame(dataIn)
                if (verifyFrame.type != TransferProtocolFrame.FrameType.FILE_VERIFICATION_RESULT) {
                    throw IOException("Unexpected frame while waiting for file verification.")
                }
                val verifyJson = JSONObject(String(verifyFrame.payload, Charsets.UTF_8))
                val hashMatched = verifyJson.optBoolean("verified", false)
                if (!hashMatched) {
                    val err = ZenderErrorCode.HASH_MISMATCH.formattedMessage()
                    updateQueueItemStatus(fileItem.id, TransferStatus.FAILED, err)
                    return@withPermit Result.failure(IOException(err))
                }

                val completedAt = System.currentTimeMillis()
                val durationSec = ((completedAt - startedAt) / 1000L).coerceAtLeast(1L)
                val avgSpeed = fileItem.sizeBytes / durationSec

                val completedItem = fileItem.copy(
                    bytesTransferred = fileItem.sizeBytes,
                    sha256Checksum = expectedSha256,
                    status = TransferStatus.COMPLETED,
                    speedBytesPerSec = avgSpeed,
                    etaSeconds = 0L
                )
                replaceQueueItem(completedItem)

                transferHistoryDao.upsertHistory(
                    TransferHistoryEntity(
                        sessionId = "${sessionId}_${fileItem.id}",
                        direction = TransferDirection.OUTGOING.name,
                        fileName = fileItem.sanitizedFileName,
                        fileSizeBytes = fileItem.sizeBytes,
                        mimeType = fileItem.mimeType,
                        startedAtMillis = startedAt,
                        completedAtMillis = completedAt,
                        status = TransferStatus.COMPLETED.name,
                        peerDeviceName = peer.displayName,
                        peerDeviceId = peer.deviceId,
                        sha256Checksum = expectedSha256,
                        connectionMethod = peer.connectionMethod.name,
                        bytesTransferred = fileItem.sizeBytes,
                        averageSpeedBytesPerSec = avgSpeed,
                        savedUriOrPath = fileItem.uriString,
                        failureReason = null
                    )
                )

                Result.success(completedItem)
            } catch (e: CancellationException) {
                updateQueueItemStatus(fileItem.id, TransferStatus.CANCELLED, ZenderErrorCode.USER_CANCELLED.formattedMessage())
                Result.failure(e)
            } catch (e: Exception) {
                val errMsg = e.message ?: ZenderErrorCode.INTERRUPTED_TRANSFER.formattedMessage()
                updateQueueItemStatus(fileItem.id, TransferStatus.FAILED, errMsg)
                transferHistoryDao.upsertHistory(
                    TransferHistoryEntity(
                        sessionId = "${sessionId}_${fileItem.id}",
                        direction = TransferDirection.OUTGOING.name,
                        fileName = fileItem.sanitizedFileName,
                        fileSizeBytes = fileItem.sizeBytes,
                        mimeType = fileItem.mimeType,
                        startedAtMillis = startedAt,
                        completedAtMillis = System.currentTimeMillis(),
                        status = TransferStatus.FAILED.name,
                        peerDeviceName = peer.displayName,
                        peerDeviceId = peer.deviceId,
                        sha256Checksum = fileItem.sha256Checksum ?: "",
                        connectionMethod = peer.connectionMethod.name,
                        bytesTransferred = fileItem.bytesTransferred,
                        averageSpeedBytesPerSec = 0L,
                        savedUriOrPath = fileItem.uriString,
                        failureReason = errMsg
                    )
                )
                Result.failure(e)
            } finally {
                _overallSpeedBytesPerSec.value = 0L
            }
        }
    }

    /**
     * Receives an incoming file transfer from an authenticated stream, writing chunks
     * to a bounded partial file, verifying SHA-256 before moving to final destination,
     * and safely resolving duplicate filenames.
     */
    suspend fun receiveFileFromStream(
        rawInput: InputStream,
        rawOutput: java.io.OutputStream,
        connectionMethod: ConnectionMethod,
        destinationDirectory: File,
        autoAccept: Boolean = false,
        maxAllowedFileSizeMb: Long = 51_200L
    ): Result<TransferFileItem> = withContext(Dispatchers.IO) {
        val dataIn = DataInputStream(BufferedInputStream(rawInput))
        val dataOut = DataOutputStream(BufferedOutputStream(rawOutput))
        val startedAt = System.currentTimeMillis()
        var currentFileId = UUID.randomUUID().toString()
        var peerDisplayName = "Nearby Android"

        try {
            // 1. Validate Handshake
            val helloFrame = TransferProtocolFrame.readFrame(dataIn)
            if (helloFrame.type != TransferProtocolFrame.FrameType.HELLO_HANDSHAKE) {
                throw IOException("Expected HELLO_HANDSHAKE frame.")
            }
            val helloJson = JSONObject(String(helloFrame.payload, Charsets.UTF_8))
            val sessionId = helloJson.optString("sessionId", "")
            val nonce = helloJson.optString("nonce", "")
            peerDisplayName = helloJson.optString("senderName", "Android Peer")
            val peerCertFp = helloJson.optString("certFp", "")
            val peerHmac = helloJson.optString("hmac", "")

            val expectedHmac = sessionTokenManager.computeHandshakeHmac(
                keyMaterial = "ZENDER_V1_AUTH",
                sessionId = sessionId,
                nonce = nonce,
                certFingerprint = peerCertFp
            )
            if (peerHmac != expectedHmac) {
                throw IOException("Session HMAC authentication failed!")
            }

            TransferProtocolFrame.writeFrame(
                output = dataOut,
                type = TransferProtocolFrame.FrameType.HANDSHAKE_ACK,
                payload = JSONObject().put("status", "OK").toString().toByteArray(Charsets.UTF_8)
            )

            // 2. Read File Metadata Offer
            val offerFrame = TransferProtocolFrame.readFrame(dataIn)
            if (offerFrame.type != TransferProtocolFrame.FrameType.FILE_METADATA_OFFER) {
                throw IOException("Expected FILE_METADATA_OFFER frame.")
            }
            val offerJson = JSONObject(String(offerFrame.payload, Charsets.UTF_8))
            currentFileId = offerJson.optString("fileId", currentFileId)
            val rawFileName = offerJson.optString("fileName", "received_file.bin")
            val sanitizedFileName = FileNameSanitizer.sanitizeFileName(rawFileName)
            val relativeSubDir = FileNameSanitizer.sanitizeRelativeDirectory(offerJson.optString("relativePath", ""))
            val mimeType = offerJson.optString("mimeType", "application/octet-stream")
            val fileSizeBytes = offerJson.optLong("sizeBytes", 0L)
            val expectedSha256 = offerJson.optString("sha256", "").lowercase()

            // 3. Enforce max file size & storage availability
            val maxBytes = maxAllowedFileSizeMb * 1024L * 1024L
            if (fileSizeBytes < 0L || fileSizeBytes > maxBytes || expectedSha256.isBlank()) {
                val err = ZenderErrorCode.FILE_SIZE_LIMIT_EXCEEDED.formattedMessage()
                sendMetadataRejection(dataOut, err)
                return@withContext Result.failure(IOException(err))
            }

            if (!destinationDirectory.exists()) {
                destinationDirectory.mkdirs()
            }
            val statFs = StatFs(destinationDirectory.absolutePath)
            if (statFs.availableBytes < fileSizeBytes + (16L * 1024L * 1024L)) {
                val err = ZenderErrorCode.INSUFFICIENT_STORAGE.formattedMessage()
                sendMetadataRejection(dataOut, err)
                return@withContext Result.failure(IOException(err))
            }

            // 4. Require explicit user confirmation unless autoAccept is enabled by user for trusted peer
            val userApproved = if (autoAccept) {
                true
            } else {
                awaitUserApproval(
                    sessionId = sessionId,
                    peerName = peerDisplayName,
                    fileName = sanitizedFileName,
                    fileSizeBytes = fileSizeBytes,
                    mimeType = mimeType,
                    expectedSha256 = expectedSha256
                )
            }

            if (!userApproved) {
                sendMetadataRejection(dataOut, "User declined incoming file transfer.")
                return@withContext Result.failure(IOException("Transfer declined by user."))
            }

            // 5. Check safe partial file for resumable chunk offset
            val targetSubDir = if (relativeSubDir.isNotEmpty()) {
                File(destinationDirectory, relativeSubDir).apply { mkdirs() }
            } else {
                destinationDirectory
            }
            val partialFile = File(targetSubDir, ".zender_part_${currentFileId}_$sanitizedFileName")
            val existingEntity = transferFileDao.getFileById(currentFileId)
            val resumeOffset = if (
                partialFile.exists() &&
                existingEntity != null &&
                existingEntity.expectedSha256 == expectedSha256 &&
                partialFile.length() <= fileSizeBytes
            ) {
                partialFile.length()
            } else {
                if (partialFile.exists()) partialFile.delete()
                0L
            }

            val incomingItem = TransferFileItem(
                id = currentFileId,
                uriString = partialFile.toURI().toString(),
                fileName = rawFileName,
                sanitizedFileName = sanitizedFileName,
                mimeType = mimeType,
                sizeBytes = fileSizeBytes,
                category = categorizeMimeType(mimeType, sanitizedFileName),
                relativePath = relativeSubDir,
                sha256Checksum = expectedSha256,
                bytesTransferred = resumeOffset,
                status = TransferStatus.IN_PROGRESS
            )
            enqueueFilesForSending(listOf(incomingItem))

            transferFileDao.upsertTransferFile(
                TransferFileEntity(
                    fileId = currentFileId,
                    batchSessionId = sessionId,
                    direction = TransferDirection.INCOMING.name,
                    sourceUri = "",
                    originalFileName = rawFileName,
                    sanitizedFileName = sanitizedFileName,
                    mimeType = mimeType,
                    sizeBytes = fileSizeBytes,
                    verifiedChunkOffsetBytes = resumeOffset,
                    expectedSha256 = expectedSha256,
                    calculatedSha256 = null,
                    status = TransferStatus.IN_PROGRESS.name,
                    peerDeviceId = peerCertFp.take(16),
                    peerDeviceName = peerDisplayName,
                    connectionMethod = connectionMethod.name,
                    destinationUri = partialFile.absolutePath,
                    updatedAtMillis = System.currentTimeMillis(),
                    errorMessage = null
                )
            )

            // Send metadata acceptance + resumeOffset
            val acceptJson = JSONObject().apply {
                put("accepted", true)
                put("resumeOffsetBytes", resumeOffset)
            }
            TransferProtocolFrame.writeFrame(
                output = dataOut,
                type = TransferProtocolFrame.FrameType.FILE_METADATA_RESPONSE,
                payload = acceptJson.toString().toByteArray(Charsets.UTF_8)
            )

            // 6. Stream binary chunks into RandomAccessFile at verified offsets
            var bytesReceived = resumeOffset
            var lastTickMillis = System.currentTimeMillis()
            var bytesSinceTick = 0L

            RandomAccessFile(partialFile, "rw").use { raf ->
                raf.seek(resumeOffset)
                while (coroutineContext.isActive) {
                    val frame = TransferProtocolFrame.readFrame(dataIn)
                    when (frame.type) {
                        TransferProtocolFrame.FrameType.FILE_CHUNK_DATA -> {
                            if (frame.payload.size < 8) {
                                throw IOException("Malformed FILE_CHUNK_DATA frame.")
                            }
                            val chunkOffset = ByteBuffer.wrap(frame.payload, 0, 8).long
                            val dataLen = frame.payload.size - 8
                            if (
                                chunkOffset < 0L ||
                                chunkOffset > fileSizeBytes ||
                                dataLen <= 0 ||
                                dataLen.toLong() > fileSizeBytes - chunkOffset
                            ) {
                                throw IOException("Invalid file chunk offset or length.")
                            }
                            if (chunkOffset != bytesReceived) {
                                throw IOException("Received file chunk offset does not match the expected resume position.")
                            }
                            raf.write(frame.payload, 8, dataLen)
                            bytesReceived += dataLen
                            bytesSinceTick += dataLen

                            val now = System.currentTimeMillis()
                            val elapsedMs = (now - lastTickMillis).coerceAtLeast(1L)
                            if (elapsedMs >= 250L || bytesReceived == fileSizeBytes) {
                                val speedBps = (bytesSinceTick * 1000L) / elapsedMs
                                val remaining = (fileSizeBytes - bytesReceived).coerceAtLeast(0L)
                                val eta = if (speedBps > 0L) remaining / speedBps else -1L
                                updateQueueProgress(currentFileId, bytesReceived, speedBps, eta)
                                _overallSpeedBytesPerSec.value = speedBps
                                lastTickMillis = now
                                bytesSinceTick = 0L
                            }
                        }

                        TransferProtocolFrame.FrameType.FILE_EOF_DIGEST -> {
                            val eofJson = JSONObject(String(frame.payload, Charsets.UTF_8))
                            val eofFileId = eofJson.optString("fileId", "")
                            val eofTotalBytes = eofJson.optLong("totalBytes", -1L)
                            val eofSha256 = eofJson.optString("sha256", "").lowercase()
                            if (
                                eofFileId != currentFileId ||
                                eofTotalBytes != fileSizeBytes ||
                                bytesReceived != fileSizeBytes ||
                                eofSha256 != expectedSha256
                            ) {
                                throw IOException("File transfer ended with incomplete or mismatched data.")
                            }
                            break
                        }

                        TransferProtocolFrame.FrameType.CANCEL_TRANSFER -> {
                            throw CancellationException(ZenderErrorCode.USER_CANCELLED.formattedMessage())
                        }

                        else -> Unit
                    }
                }
            }

            // 7. Full SHA-256 verification before marking success
            updateQueueItemStatus(currentFileId, TransferStatus.VERIFYING_HASH)
            val actualSha256 = FileInputStream(partialFile).use { Sha256Verifier.computeSha256(it) }
            val isVerified = Sha256Verifier.verifyHash(expectedSha256, actualSha256)

            val verifyResultJson = JSONObject().apply {
                put("fileId", currentFileId)
                put("verified", isVerified)
                put("actualSha256", actualSha256)
            }
            TransferProtocolFrame.writeFrame(
                output = dataOut,
                type = TransferProtocolFrame.FrameType.FILE_VERIFICATION_RESULT,
                payload = verifyResultJson.toString().toByteArray(Charsets.UTF_8)
            )

            if (!isVerified) {
                partialFile.delete()
                val err = ZenderErrorCode.HASH_MISMATCH.formattedMessage()
                updateQueueItemStatus(currentFileId, TransferStatus.FAILED, err)
                throw IOException(err)
            }

            // 8. Safe Duplicate Resolution & Final Rename
            val finalFile = FileNameSanitizer.resolveUniqueFileInDirectory(targetSubDir, sanitizedFileName)
            if (!partialFile.renameTo(finalFile)) {
                partialFile.copyTo(finalFile, overwrite = false)
                partialFile.delete()
            }

            val completedAt = System.currentTimeMillis()
            val durationSec = ((completedAt - startedAt) / 1000L).coerceAtLeast(1L)
            val avgSpeed = fileSizeBytes / durationSec

            val completedItem = incomingItem.copy(
                sanitizedFileName = finalFile.name,
                bytesTransferred = fileSizeBytes,
                status = TransferStatus.COMPLETED,
                speedBytesPerSec = avgSpeed,
                etaSeconds = 0L,
                savedUriString = finalFile.absolutePath
            )
            replaceQueueItem(completedItem)

            transferHistoryDao.upsertHistory(
                TransferHistoryEntity(
                    sessionId = "${sessionId}_$currentFileId",
                    direction = TransferDirection.INCOMING.name,
                    fileName = finalFile.name,
                    fileSizeBytes = fileSizeBytes,
                    mimeType = mimeType,
                    startedAtMillis = startedAt,
                    completedAtMillis = completedAt,
                    status = TransferStatus.COMPLETED.name,
                    peerDeviceName = peerDisplayName,
                    peerDeviceId = peerCertFp.take(16),
                    sha256Checksum = actualSha256,
                    connectionMethod = connectionMethod.name,
                    bytesTransferred = fileSizeBytes,
                    averageSpeedBytesPerSec = avgSpeed,
                    savedUriOrPath = finalFile.absolutePath,
                    failureReason = null
                )
            )

            Result.success(completedItem)
        } catch (e: Exception) {
            val errMsg = e.message ?: ZenderErrorCode.INTERRUPTED_TRANSFER.formattedMessage()
            updateQueueItemStatus(currentFileId, TransferStatus.FAILED, errMsg)
            Result.failure(e)
        } finally {
            _overallSpeedBytesPerSec.value = 0L
        }
    }

    private suspend fun awaitUserApproval(
        sessionId: String,
        peerName: String,
        fileName: String,
        fileSizeBytes: Long,
        mimeType: String,
        expectedSha256: String
    ): Boolean {
        val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
        _pendingIncomingApproval.value = IncomingOfferRequest(
            sessionId = sessionId,
            peerName = peerName,
            fileName = fileName,
            fileSizeBytes = fileSizeBytes,
            mimeType = mimeType,
            expectedSha256 = expectedSha256,
            responseCallback = { approved ->
                _pendingIncomingApproval.value = null
                deferred.complete(approved)
            }
        )
        return kotlinx.coroutines.withTimeoutOrNull(45_000L) {
            deferred.await()
        } ?: run {
            _pendingIncomingApproval.value = null
            false
        }
    }

    private fun sendMetadataRejection(dataOut: DataOutputStream, reason: String) {
        val rejectJson = JSONObject().apply {
            put("accepted", false)
            put("reason", reason)
        }
        TransferProtocolFrame.writeFrame(
            output = dataOut,
            type = TransferProtocolFrame.FrameType.FILE_METADATA_RESPONSE,
            payload = rejectJson.toString().toByteArray(Charsets.UTF_8)
        )
    }

    private fun computeUriSha256(uri: Uri): String? {
        return try {
            if (uri.scheme == "file") {
                val file = File(uri.path ?: return null)
                FileInputStream(file).use { Sha256Verifier.computeSha256(it) }
            } else {
                context.contentResolver.openInputStream(uri)?.use {
                    Sha256Verifier.computeSha256(it)
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun openSourceStreamAtOffset(uri: Uri, offsetBytes: Long): InputStream {
        val stream = if (uri.scheme == "file") {
            FileInputStream(File(uri.path!!))
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw IOException(ZenderErrorCode.FILE_READ_FAILURE.formattedMessage())
        }
        var remainingToSkip = offsetBytes
        while (remainingToSkip > 0) {
            val skipped = stream.skip(remainingToSkip)
            if (skipped > 0) {
                remainingToSkip -= skipped
            } else {
                // Some content-provider streams do not implement skip(); consume a small
                // bounded buffer instead so the negotiated resume offset is still exact.
                val discardBuffer = ByteArray(8 * 1024)
                val bytesRead = stream.read(discardBuffer, 0, minOf(discardBuffer.size.toLong(), remainingToSkip).toInt())
                if (bytesRead < 0) {
                    stream.close()
                    throw IOException("Unable to seek source file to the resume position.")
                }
                if (bytesRead == 0) continue
                remainingToSkip -= bytesRead.toLong()
            }
        }
        return BufferedInputStream(stream, TransferProtocolFrame.STREAM_CHUNK_SIZE_BYTES)
    }

    private fun updateQueueItemStatus(fileId: String, status: TransferStatus, errorMessage: String? = null) {
        _activeQueue.update { list ->
            list.map { item ->
                if (item.id == fileId) item.copy(status = status, errorMessage = errorMessage) else item
            }
        }
    }

    private fun updateQueueProgress(fileId: String, bytesTransferred: Long, speedBps: Long, etaSeconds: Long) {
        _activeQueue.update { list ->
            list.map { item ->
                if (item.id == fileId) {
                    item.copy(
                        bytesTransferred = bytesTransferred,
                        speedBytesPerSec = speedBps,
                        etaSeconds = etaSeconds,
                        status = TransferStatus.IN_PROGRESS
                    )
                } else {
                    item
                }
            }
        }
    }

    private fun replaceQueueItem(updated: TransferFileItem) {
        _activeQueue.update { list ->
            list.map { if (it.id == updated.id) updated else it }
        }
    }

    companion object {
        fun categorizeMimeType(mimeType: String, fileName: String): FileCategory {
            val lowerMime = mimeType.lowercase()
            val lowerName = fileName.lowercase()
            return when {
                lowerMime.startsWith("image/") -> FileCategory.PHOTOS
                lowerMime.startsWith("video/") -> FileCategory.VIDEOS
                lowerMime.startsWith("audio/") -> FileCategory.MUSIC
                lowerName.endsWith(".apk") || lowerMime == "application/vnd.android.package-archive" -> FileCategory.APPS_APK
                lowerName.endsWith(".zip") || lowerName.endsWith(".tar") || lowerName.endsWith(".rar") || lowerName.endsWith(".7z") -> FileCategory.ARCHIVES
                lowerMime.startsWith("text/") || lowerName.endsWith(".pdf") || lowerName.endsWith(".doc") || lowerName.endsWith(".docx") || lowerName.endsWith(".xls") || lowerName.endsWith(".xlsx") || lowerName.endsWith(".ppt") || lowerName.endsWith(".pptx") -> FileCategory.DOCUMENTS
                else -> FileCategory.OTHER
            }
        }
    }
}
