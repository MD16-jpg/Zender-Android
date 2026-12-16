package com.desani.zender.presentation.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.desani.zender.data.repository.StorageSafRepository
import com.desani.zender.database.entity.AppSettingsEntity
import com.desani.zender.domain.model.AppNotificationItem
import com.desani.zender.presentation.components.FormatUtils
import com.desani.zender.presentation.components.ZenderBrandGradientBadge
import com.desani.zender.presentation.components.ZenderTopBar

/**
 * Screen 15: Notifications Screen
 * Displays bilingual English & Gujarati security alerts, pairing confirmations, and transfer events.
 */
@Composable
fun NotificationsScreen(
    notifications: List<AppNotificationItem>,
    onMarkAllRead: () -> Unit,
    onClearAll: () -> Unit,
    onBackClick: () -> Unit
) {
    Scaffold(
        topBar = {
            ZenderTopBar(
                title = "Notifications & Security Feed",
                subtitle = "${notifications.size} event(s)",
                onBackClick = onBackClick,
                actions = {
                    IconButton(onClick = onMarkAllRead) {
                        Icon(Icons.Default.DoneAll, contentDescription = "Mark all read")
                    }
                    IconButton(onClick = onClearAll) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "Clear notifications")
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (notifications.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Text(
                            text = "No active notifications or security alerts.",
                            modifier = Modifier.padding(18.dp),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            } else {
                items(notifications, key = { it.id }) { item ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (item.isError) MaterialTheme.colorScheme.errorContainer
                            else MaterialTheme.colorScheme.surface
                        )
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(item.title, fontWeight = FontWeight.Bold)
                            Text(item.message, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = item.gujaratiSubtitle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = FormatUtils.formatTimestamp(item.timestampMillis),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Screen 16: Storage Information Screen
 * Displays real StatFs internal storage quota, Zender downloads consumption, and free space verification.
 */
@Composable
fun StorageInfoScreen(
    storageQuota: StorageSafRepository.StorageQuotaBreakdown,
    onRefreshClick: () -> Unit,
    onOpenFileManagerClick: () -> Unit,
    onBackClick: () -> Unit
) {
    Scaffold(
        topBar = {
            ZenderTopBar(
                title = "Storage Information",
                subtitle = "StatFs Volume Telemetry & Zender Directory",
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Internal Shared Storage",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        LinearProgressIndicator(
                            progress = { storageQuota.usedFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(12.dp)
                                .clip(RoundedCornerShape(6.dp))
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("Total Capacity: ${FormatUtils.formatFileSize(storageQuota.totalBytes)}")
                        Text("Used Storage: ${FormatUtils.formatFileSize(storageQuota.usedBytes)}")
                        Text(
                            text = "Available Free Space: ${FormatUtils.formatFileSize(storageQuota.availableBytes)}",
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Zender Download Folder Metrics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Directory Path: ${storageQuota.downloadDirectoryPath}")
                        Text("Verified Received Files: ${storageQuota.zenderFileCount}")
                        Text("Total Zender Footprint: ${FormatUtils.formatFileSize(storageQuota.zenderDownloadedBytes)}")
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onOpenFileManagerClick) {
                                Text("Browse Zender Files")
                            }
                            OutlinedButton(onClick = onRefreshClick) {
                                Text("Recalculate")
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Screen 17: Settings Screen
 * Covers all Requirement 11 controls:
 * - Theme selection (Dark, Light, System)
 * - Device display name
 * - Default download directory
 * - Sound and vibration preferences
 * - Auto-accept disabled by default
 * - Configurable max file size limit & concurrent transfer limit
 * - Bilingual Gujarati + English error toggle
 * - Privacy information & Clear history option
 */
@Composable
fun SettingsScreen(
    settings: AppSettingsEntity,
    onUpdateDeviceName: (String) -> Unit,
    onUpdateTheme: (String) -> Unit,
    onUpdateAutoAccept: (Boolean) -> Unit,
    onUpdateSoundVibration: (Boolean, Boolean) -> Unit,
    onUpdateTransferLimits: (Long, Int) -> Unit,
    onUpdateBilingualErrors: (Boolean) -> Unit,
    onClearHistory: () -> Unit,
    onOpenAboutClick: () -> Unit,
    onBackClick: () -> Unit
) {
    var nameInput by remember(settings.deviceDisplayName) { mutableStateOf(settings.deviceDisplayName) }
    var maxSizeMbSlider by remember(settings.maxFileSizeLimitMb) {
        mutableFloatStateOf(settings.maxFileSizeLimitMb.toFloat().coerceIn(100f, 51200f))
    }
    var concurrentSlider by remember(settings.maxConcurrentTransfers) {
        mutableFloatStateOf(settings.maxConcurrentTransfers.toFloat().coerceIn(1f, 4f))
    }

    Scaffold(
        topBar = {
            ZenderTopBar(
                title = "Zender Settings",
                subtitle = "Preferences, Security Limits & DataStore",
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Theme Selection
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Appearance & Theme", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            listOf("DARK", "LIGHT", "SYSTEM").forEach { mode ->
                                FilterChip(
                                    selected = settings.themeMode.equals(mode, ignoreCase = true),
                                    onClick = { onUpdateTheme(mode) },
                                    label = { Text(mode) }
                                )
                            }
                        }
                    }
                }
            }

            // Device Display Name & Download Directory
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Device Identity & Storage Path", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it },
                            label = { Text("Peer Display Name") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Button(onClick = { onUpdateDeviceName(nameInput) }) {
                            Text("Save Display Name")
                        }
                        Text(
                            text = "Default Download Directory:\n${settings.defaultDownloadUri}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Security & Auto-Accept (Disabled by default)
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Security, Alerts & Language", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Auto-Accept from Pinned Peers", fontWeight = FontWeight.SemiBold)
                                Text(
                                    "Disabled by default so no file is ever transmitted without explicit confirmation.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.autoAcceptTrustedPeers,
                                onCheckedChange = onUpdateAutoAccept
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Bilingual English + Gujarati Error Messages", fontWeight = FontWeight.SemiBold)
                                Text(
                                    "અંગ્રેજી અને ગુજરાતી બંને ભાષામાં ઉપયોગી ભૂલ સંદેશાઓ બતાવો",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.showBilingualErrors,
                                onCheckedChange = onUpdateBilingualErrors
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Transfer Completion Sound", fontWeight = FontWeight.SemiBold)
                            Switch(
                                checked = settings.soundEnabled,
                                onCheckedChange = { onUpdateSoundVibration(it, settings.vibrationEnabled) }
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Haptic Vibration Feedback", fontWeight = FontWeight.SemiBold)
                            Switch(
                                checked = settings.vibrationEnabled,
                                onCheckedChange = { onUpdateSoundVibration(settings.soundEnabled, it) }
                            )
                        }
                    }
                }
            }

            // Configurable Transfer Limits
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Configurable Transfer Limits", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Max Single File Size Limit: ${maxSizeMbSlider.toLong()} MB")
                        Slider(
                            value = maxSizeMbSlider,
                            onValueChange = { maxSizeMbSlider = it },
                            onValueChangeFinished = {
                                onUpdateTransferLimits(maxSizeMbSlider.toLong(), concurrentSlider.toInt())
                            },
                            valueRange = 100f..51200f
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("Max Concurrent Transfers: ${concurrentSlider.toInt()}")
                        Slider(
                            value = concurrentSlider,
                            onValueChange = { concurrentSlider = it },
                            onValueChangeFinished = {
                                onUpdateTransferLimits(maxSizeMbSlider.toLong(), concurrentSlider.toInt())
                            },
                            valueRange = 1f..4f,
                            steps = 2
                        )
                    }
                }
            }

            // Privacy Information & Clear History
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Privacy & Data Governance", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            text = "Zender operates 100% offline. No internet connection, cloud server, analytics tracker, or user account is ever used. Ephemeral pairing secrets are kept strictly in RAM and never stored in Room or DataStore.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = onClearHistory) {
                                Text("Clear All History")
                            }
                            Button(onClick = onOpenAboutClick) {
                                Text("About Zender")
                            }
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}

/**
 * Screen 18: About Zender Screen
 * Displays complete application metadata, developer attribution (Akash Desani),
 * cryptographic certificate fingerprint, and offline architecture specifications.
 */
@Composable
fun AboutZenderScreen(
    localTlsFingerprint: String,
    onBackClick: () -> Unit
) {
    Scaffold(
        topBar = {
            ZenderTopBar(
                title = "About Zender",
                subtitle = "Application Architecture & Cryptographic Identity",
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        ZenderBrandGradientBadge(sizeDp = 80)
                        Spacer(modifier = Modifier.height(14.dp))
                        Text("ZENDER v1.0.0", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold)
                        Text("Package: com.desani.zender", style = MaterialTheme.typography.bodyMedium)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Lead Architect & Developer: Akash Desani",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.VerifiedUser, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Session TLS X.509 Certificate Fingerprint", fontWeight = FontWeight.Bold)
                        }
                        Text(
                            text = localTlsFingerprint.chunked(16).joinToString(" "),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Engineering Stack & Security Guarantees", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("• 100% Native Kotlin + Jetpack Compose Material 3")
                        Text("• MVVM + Clean Architecture with Hilt, Room, DataStore & Coroutines Flow")
                        Text("• 4 Offline Modules: Wi-Fi Direct (WifiP2pManager), Local-Only Hotspot, Same Wi-Fi NSD, and Bluetooth Classic RFCOMM Small-File Fallback")
                        Text("• Versioned 64 KB Chunked Binary Streaming Protocol with Resumable Offsets")
                        Text("• End-to-End SHA-256 File Integrity Verification & Path Traversal Sanitization")
                    }
                }
            }
        }
    }
}
