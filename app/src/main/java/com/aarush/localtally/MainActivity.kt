package com.aarush.localtally

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import com.aarush.localtally.data.BackupFileReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.ShowChart
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.CompositionLocalProvider
import com.aarush.localtally.ui.LocalTallyViewModel
import com.aarush.localtally.ui.components.LocalCurrencyCode
import com.aarush.localtally.ui.components.LocalTallyBrandBar
import com.aarush.localtally.ui.screens.AlertsScreen
import com.aarush.localtally.ui.screens.LedgerScreen
import com.aarush.localtally.ui.screens.ProminentDisclosureDialog
import com.aarush.localtally.ui.screens.PulseScreen
import com.aarush.localtally.ui.screens.SettingsSheet
import com.aarush.localtally.ui.screens.VaultScreen
import com.aarush.localtally.ui.theme.LocalMonoColors
import com.aarush.localtally.ui.theme.LocalTallyTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val viewModel: LocalTallyViewModel by viewModels()

    private var pendingEncryptedPayload: String? = null
    private var pendingRestorePassphrase: String? = null

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val payload = pendingEncryptedPayload
        pendingEncryptedPayload = null
        if (uri != null && payload != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, "Encrypted backup saved", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Could not save backup: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val openBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val passphrase = pendingRestorePassphrase
        pendingRestorePassphrase = null
        if (uri != null && !passphrase.isNullOrEmpty()) {
            // Read off the main thread with a size cap: the picker can return any file, of any size.
            lifecycleScope.launch {
                val content = try {
                    withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(uri)?.let { BackupFileReader.readCapped(it) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Could not read backup: ${e.message}", Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (content.isNullOrBlank()) {
                    Toast.makeText(this@MainActivity, "Selected backup file is empty", Toast.LENGTH_LONG).show()
                    return@launch
                }
                viewModel.importEncryptedBackup(
                    encryptedEnvelope = content,
                    passphrase = passphrase,
                    onSuccess = { s ->
                        Toast.makeText(
                            this@MainActivity,
                            "Restored ${s.transactionsImported} transactions, ${s.merchantRulesImported} rules, ${s.muteRulesImported} mutes",
                            Toast.LENGTH_LONG
                        ).show()
                    },
                    onError = { err ->
                        Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                    }
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Leave the branded launch screen theme once the app is ready to draw.
        setTheme(R.style.Theme_LocalTally)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            LocalTallyTheme(appearance = settings.appearance) {
                // Re-draws every amount when the main currency changes.
                CompositionLocalProvider(LocalCurrencyCode provides settings.currencyCode) {
                LocalTallyRoot(
                    viewModel = viewModel,
                    onOpenNotificationListenerSettings = ::openNotificationAccessSettings,
                    onOpenBatterySettings = ::openBatteryOptimizationSettings,
                    onShareCsv = ::shareCsvExport,
                    onCreateEncryptedBackup = ::launchEncryptedBackupExport,
                    onRestoreEncryptedBackup = ::launchEncryptedBackupRestore
                )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshListenerStatus()
    }

    private fun launchEncryptedBackupExport(passphrase: String) {
        viewModel.exportEncryptedBackup(
            passphrase = passphrase,
            onReady = { encrypted ->
                pendingEncryptedPayload = encrypted
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                createBackupLauncher.launch("LocalTally-Backup-$stamp.localtally")
            },
            onError = { err ->
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun launchEncryptedBackupRestore(passphrase: String) {
        pendingRestorePassphrase = passphrase
        openBackupLauncher.launch(arrayOf("application/octet-stream", "application/json", "*/*"))
    }

    private fun openNotificationAccessSettings() {
        try {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Open Settings -> Notification access to enable LocalTally", Toast.LENGTH_LONG).show()
        }
    }

    private fun openBatteryOptimizationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun shareCsvExport(csvText: String) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_SUBJECT, "LocalTally Ledger Export")
            putExtra(Intent.EXTRA_TEXT, csvText)
        }
        startActivity(Intent.createChooser(sendIntent, "Export LocalTally CSV"))
    }
}

@Composable
private fun LocalTallyRoot(
    viewModel: LocalTallyViewModel,
    onOpenNotificationListenerSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onShareCsv: (String) -> Unit,
    onCreateEncryptedBackup: (String) -> Unit,
    onRestoreEncryptedBackup: (String) -> Unit
) {
    val mono = LocalMonoColors.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val listenerGranted by viewModel.listenerGranted.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showSettings by remember { mutableStateOf(false) }
    var showDisclosure by remember { mutableStateOf(false) }

    val tabs = listOf(
        "Pulse" to Icons.Outlined.ShowChart,
        "Ledger" to Icons.Outlined.ReceiptLong,
        "Vault" to Icons.Outlined.Key,
        "Alerts" to Icons.Outlined.Notifications
    )

    Scaffold(
        containerColor = mono.canvas,
        topBar = { LocalTallyBrandBar() },
        bottomBar = {
            NavigationBar(
                containerColor = mono.card,
                tonalElevation = 0.dp
            ) {
                tabs.forEachIndexed { idx, (label, icon) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = mono.inkPrimary,
                            selectedTextColor = mono.inkPrimary,
                            unselectedIconColor = mono.inkSecondary,
                            unselectedTextColor = mono.inkSecondary,
                            indicatorColor = mono.elevated
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> PulseScreen(
                    viewModel = viewModel,
                    listenerGranted = listenerGranted,
                    onRequestEnableListener = { showDisclosure = true },
                    onOpenSettings = { showSettings = true }
                )
                1 -> LedgerScreen(
                    viewModel = viewModel,
                    onOpenSettings = { showSettings = true }
                )
                2 -> VaultScreen(
                    viewModel = viewModel,
                    listenerGranted = listenerGranted,
                    onRequestEnableListener = { showDisclosure = true }
                )
                3 -> AlertsScreen(viewModel = viewModel)
            }
        }
    }

    if (showDisclosure) {
        ProminentDisclosureDialog(
            onAgree = {
                viewModel.acceptDisclosure()
                showDisclosure = false
                onOpenNotificationListenerSettings()
            },
            onDecline = {
                showDisclosure = false
            }
        )
    }

    if (showSettings) {
        SettingsSheet(
            viewModel = viewModel,
            listenerGranted = listenerGranted,
            onDismiss = { showSettings = false },
            onRequestEnableListener = {
                showSettings = false
                if (settings.disclosureAccepted) onOpenNotificationListenerSettings()
                else showDisclosure = true
            },
            onOpenBatterySettings = onOpenBatterySettings,
            onExportCsv = { viewModel.exportCsv(onShareCsv) },
            onCreateEncryptedBackup = onCreateEncryptedBackup,
            onRestoreEncryptedBackup = onRestoreEncryptedBackup
        )
    }
}
