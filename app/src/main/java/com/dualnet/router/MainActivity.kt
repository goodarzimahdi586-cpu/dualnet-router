package com.dualnet.router

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.dualnet.router.config.ProxyUriParser
import com.dualnet.router.data.AppRuleStore
import com.dualnet.router.data.RouteMode
import com.dualnet.router.vpn.DualNetVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class InstalledApp(
    val name: String,
    val packageName: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    DualNetScreen()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DualNetScreen() {
    val context = LocalContext.current
    val store = remember { AppRuleStore(context) }

    val isRunning by DualNetVpnService.isRunning.collectAsState()
    val lastError by DualNetVpnService.lastError.collectAsState()

    var proxyUri by remember { mutableStateOf(store.getProxyUri()) }
    var rules by remember { mutableStateOf(store.getRules()) }
    var defaultMode by remember { mutableStateOf(store.getDefaultMode()) }
    var searchQuery by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<InstalledApp>>(emptyList()) }

    val parsedType = remember(proxyUri) {
        ProxyUriParser.parseToOutbound(proxyUri)?.get("type")?.toString()?.uppercase()
    }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { it.packageName != context.packageName && (it.flags and ApplicationInfo.FLAG_SYSTEM == 0 || it.packageName == "com.android.vending" || it.packageName == "com.android.chrome") }
                .map {
                    InstalledApp(
                        name = pm.getApplicationLabel(it).toString(),
                        packageName = it.packageName
                    )
                }
                .sortedBy { it.name.lowercase() }
        }
    }

    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val intent = Intent(context, DualNetVpnService::class.java).apply {
                action = DualNetVpnService.ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("DualNet Router", fontWeight = FontWeight.Bold) },
                actions = {
                    val pm = context.getSystemService(PowerManager::class.java)
                    val ignoring = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
                    if (!ignoring) {
                        TextButton(onClick = {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                            context.startActivity(intent)
                        }) {
                            Text("بهینه‌سازی باتری")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            // Connection Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (isRunning) Color(0xFFE8F5E9) else MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isRunning) "متصل — تفکیک شبکه فعال" else "قطع — آماده اتصال",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "وای‌فای + سیم‌کارت همزمان (sing-box)",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (!lastError.isNullOrBlank()) {
                            Text(
                                text = lastError!!,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            if (isRunning) {
                                val stopIntent = Intent(context, DualNetVpnService::class.java).apply {
                                    action = DualNetVpnService.ACTION_STOP
                                }
                                context.startService(stopIntent)
                            } else {
                                store.setProxyUri(proxyUri)
                                val prepIntent = VpnService.prepare(context)
                                if (prepIntent != null) {
                                    vpnLauncher.launch(prepIntent)
                                } else {
                                    val startIntent = Intent(context, DualNetVpnService::class.java).apply {
                                        action = DualNetVpnService.ACTION_START
                                    }
                                    ContextCompat.startForegroundService(context, startIntent)
                                }
                            }
                        }
                    ) {
                        Icon(Icons.Default.PowerSettingsNew, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (isRunning) "قطع" else "شروع")
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Proxy URI Input
            OutlinedTextField(
                value = proxyUri,
                onValueChange = {
                    proxyUri = it
                    store.setProxyUri(it)
                },
                label = { Text("لینک کانفیگ (VLESS / VMess / Trojan)") },
                placeholder = { Text("vless://... یا vmess://... یا trojan://...") },
                supportingText = {
                    Text(
                        when {
                            proxyUri.isBlank() -> "اختیاری: برای اپ‌های فیلترشده روی سیم‌کارت لازم است"
                            parsedType != null -> "پروتکل شناسایی شد: $parsedType ✓"
                            else -> "فرمت لینک معتبر نیست"
                        }
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(8.dp))

            // Default Route Mode
            Text("مسیر پیش‌فرض سایر برنامه‌ها:", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RouteModeChip("وای‌فای", defaultMode == RouteMode.WIFI_DIRECT) {
                    defaultMode = RouteMode.WIFI_DIRECT
                    store.setDefaultMode(RouteMode.WIFI_DIRECT)
                }
                RouteModeChip("سیم‌کارت + پروکسی", defaultMode == RouteMode.CELLULAR_PROXY) {
                    defaultMode = RouteMode.CELLULAR_PROXY
                    store.setDefaultMode(RouteMode.CELLULAR_PROXY)
                }
                RouteModeChip("سیم‌کارت مستقیم", defaultMode == RouteMode.CELLULAR_DIRECT) {
                    defaultMode = RouteMode.CELLULAR_DIRECT
                    store.setDefaultMode(RouteMode.CELLULAR_DIRECT)
                }
            }

            Spacer(Modifier.height(8.dp))

            // App Search
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("جستجوی برنامه (اینستاگرام، تلگرام، ADM...)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(8.dp))

            val filtered = remember(apps, searchQuery) {
                if (searchQuery.isBlank()) apps
                else apps.filter {
                    it.name.contains(searchQuery, ignoreCase = true) ||
                        it.packageName.contains(searchQuery, ignoreCase = true)
                }
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filtered, key = { it.packageName }) { app ->
                    val currentMode = rules[app.packageName] ?: defaultMode
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = app.name,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = app.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                RouteModeChip("وای‌فای", currentMode == RouteMode.WIFI_DIRECT) {
                                    store.setRule(app.packageName, RouteMode.WIFI_DIRECT)
                                    rules = store.getRules()
                                }
                                RouteModeChip("سیم‌کارت + پروکسی", currentMode == RouteMode.CELLULAR_PROXY) {
                                    store.setRule(app.packageName, RouteMode.CELLULAR_PROXY)
                                    rules = store.getRules()
                                }
                                RouteModeChip("سیم‌کارت", currentMode == RouteMode.CELLULAR_DIRECT) {
                                    store.setRule(app.packageName, RouteMode.CELLULAR_DIRECT)
                                    rules = store.getRules()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RouteModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelSmall) }
    )
}
