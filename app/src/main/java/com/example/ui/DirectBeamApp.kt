package com.example.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.ui.components.TransferProgressDialog
import com.example.ui.components.WifiStatusHeaderCard
import com.example.ui.screens.DevicePickerSheet
import com.example.ui.screens.ReceiveScreen
import com.example.ui.screens.SendScreen
import com.example.viewmodel.AppTab
import com.example.viewmodel.DirectBeamViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DirectBeamApp(viewModel: DirectBeamViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val discoveryPermission = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { viewModel.onPermissionsResult() }
    )

    LaunchedEffect(Unit) {
        if (!uiState.wifiDirectState.hasRequiredPermissions) {
            permissionLauncher.launch(discoveryPermission)
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.consumeSnackbar()
    }

    if (uiState.activeTab == AppTab.RECEIVE) {
        BackHandler {
            viewModel.selectTab(AppTab.SEND)
        }
    }

    val openWifiDirectSettings: () -> Unit = {
        val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    val readyCount = remember(uiState.devices) {
        uiState.devices.count { it.canSendImmediately }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                CenterAlignedTopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Bolt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    },
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background
                    )
                )
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        NavigationBarItem(
                            selected = uiState.activeTab == AppTab.SEND,
                            onClick = { viewModel.selectTab(AppTab.SEND) },
                            icon = {
                                Icon(
                                    imageVector = if (uiState.activeTab == AppTab.SEND) {
                                        Icons.AutoMirrored.Rounded.Send
                                    } else {
                                        Icons.AutoMirrored.Outlined.Send
                                    },
                                    contentDescription = stringResource(R.string.tab_send)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_send)) },
                            modifier = Modifier.testTag("nav_send_tab")
                        )
                        NavigationBarItem(
                            selected = uiState.activeTab == AppTab.RECEIVE,
                            onClick = { viewModel.selectTab(AppTab.RECEIVE) },
                            icon = {
                                Icon(
                                    imageVector = if (uiState.activeTab == AppTab.RECEIVE) {
                                        Icons.Rounded.DownloadForOffline
                                    } else {
                                        Icons.Outlined.DownloadForOffline
                                    },
                                    contentDescription = stringResource(R.string.tab_receive)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_receive)) },
                            modifier = Modifier.testTag("nav_receive_tab")
                        )
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(modifier = Modifier.fillMaxHeight()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        NavigationRailItem(
                            selected = uiState.activeTab == AppTab.SEND,
                            onClick = { viewModel.selectTab(AppTab.SEND) },
                            icon = {
                                Icon(
                                    imageVector = if (uiState.activeTab == AppTab.SEND) {
                                        Icons.AutoMirrored.Rounded.Send
                                    } else {
                                        Icons.AutoMirrored.Outlined.Send
                                    },
                                    contentDescription = stringResource(R.string.tab_send)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_send)) },
                            modifier = Modifier.testTag("rail_send_tab")
                        )
                        NavigationRailItem(
                            selected = uiState.activeTab == AppTab.RECEIVE,
                            onClick = { viewModel.selectTab(AppTab.RECEIVE) },
                            icon = {
                                Icon(
                                    imageVector = if (uiState.activeTab == AppTab.RECEIVE) {
                                        Icons.Rounded.DownloadForOffline
                                    } else {
                                        Icons.Outlined.DownloadForOffline
                                    },
                                    contentDescription = stringResource(R.string.tab_receive)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_receive)) },
                            modifier = Modifier.testTag("rail_receive_tab")
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 720.dp)
                    ) {
                        WifiStatusHeaderCard(
                            wifiState = uiState.wifiDirectState,
                            readyDeviceCount = readyCount,
                            onOpenWifiSettings = openWifiDirectSettings,
                            onRequestPermission = { permissionLauncher.launch(discoveryPermission) },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )

                        when (uiState.activeTab) {
                            AppTab.SEND -> SendScreen(
                                selectedFiles = uiState.selectedFiles,
                                totalSelectedBytes = uiState.totalSelectedBytes,
                                onFilesPicked = viewModel::addSelectedUris,
                                onRemoveFile = viewModel::removeSelectedFile,
                                onClearFiles = viewModel::clearSelectedFiles,
                                onSendClick = viewModel::openDevicePicker,
                                modifier = Modifier.weight(1f)
                            )

                            AppTab.RECEIVE -> ReceiveScreen(
                                wifiState = uiState.wifiDirectState,
                                isListening = uiState.isReceiverListening,
                                receivedFiles = uiState.receivedFiles,
                                onCreateGroup = viewModel::createWifiDirectGroup,
                                onDisconnectGroup = viewModel::disconnectWifiDirectGroup,
                                onOpenWifiSettings = openWifiDirectSettings,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }

    if (uiState.isDevicePickerOpen) {
        DevicePickerSheet(
            devices = uiState.devices,
            wifiState = uiState.wifiDirectState,
            pendingAutoSendName = uiState.pendingAutoSendName,
            isBrowserShareRunning = uiState.isBrowserShareRunning,
            browserShareUrl = uiState.browserShareUrl,
            onRefreshDevices = viewModel::refreshDevices,
            onDeviceClick = viewModel::onDeviceClicked,
            onToggleBrowserShare = viewModel::toggleBrowserShare,
            onSendManualIp = viewModel::sendToManualIp,
            onOpenWifiSettings = openWifiDirectSettings,
            onDismiss = viewModel::closeDevicePicker
        )
    }

    TransferProgressDialog(
        progress = uiState.transferProgress,
        onCancel = viewModel::cancelActiveTransfer,
        onDismiss = viewModel::dismissTransferProgress
    )
}
