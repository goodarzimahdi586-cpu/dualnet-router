package com.dualnet.router.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.dualnet.router.MainActivity
import com.dualnet.router.config.SingBoxConfigBuilder
import com.dualnet.router.data.AppRuleStore
import com.dualnet.router.network.DualNetworkManager
import com.dualnet.router.network.NetworkStatus
import dualnetwifi.Dualnetwifi
import dualnetwifi.SocketBinder
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.TunOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.reflect.Proxy
import java.net.InetSocketAddress

class DualNetVpnService : VpnService() {

    private lateinit var networkManager: DualNetworkManager
    private lateinit var connectivityManager: ConnectivityManager
    private var boxService: BoxService? = null
    private var tunPfd: ParcelFileDescriptor? = null

    override fun onCreate() {
        super.onCreate()
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        networkManager = DualNetworkManager(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForegroundCompat()
                startVpn()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DualNet Router فعال است")
            .setContentText("تفکیک همزمان وای‌فای و سیم‌کارت در حال اجراست")
            .setSmallIcon(android.R.drawable.stat_sys_vp_phone_call)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startVpn() {
        stopVpn()
        _isRunning.value = true

        networkManager.start()

        // 1. Start local Go SOCKS5 relay bound to Wi-Fi Network
        try {
            Dualnetwifi.startWifiSocks(WIFI_SOCKS_PORT, object : SocketBinder {
                override fun protectAndBindWifi(fd: Int): Boolean {
                    return protectAndBind(fd, networkManager.wifiNetwork)
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Wi-Fi SOCKS5 relay", e)
        }

        // 2. Initialize libbox
        try {
            val setupOptions = SetupOptions().apply {
                basePath = filesDir.absolutePath
                workingPath = filesDir.absolutePath
                tempPath = cacheDir.absolutePath
                fixAndroidStack = true
            }
            Libbox.setup(setupOptions)

            val store = AppRuleStore(this)
            val configJson = SingBoxConfigBuilder.buildConfig(
                proxyUri = store.getProxyUri(),
                appRules = store.getRules(),
                defaultMode = store.getDefaultMode(),
                wifiSocksPort = WIFI_SOCKS_PORT
            )

            val platformProxy = createPlatformInterfaceProxy()
            boxService = Libbox.newService(configJson, platformProxy).also {
                it.start()
            }
            Log.i(TAG, "DualNet sing-box started")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start sing-box", e)
            _lastError.value = e.message ?: "خطا در راه‌اندازی هسته شبکه"
            stopVpn()
        }
    }

    private fun stopVpn() {
        _isRunning.value = false
        try {
            boxService?.close()
        } catch (_: Exception) {
        }
        boxService = null

        try {
            tunPfd?.close()
        } catch (_: Exception) {
        }
        tunPfd = null

        try {
            Dualnetwifi.stopWifiSocks()
        } catch (_: Exception) {
        }

        if (::networkManager.isInitialized) {
            networkManager.stop()
        }
    }

    private fun protectAndBind(fd: Int, targetNetwork: Network?): Boolean {
        if (!protect(fd)) {
            return false
        }
        if (targetNetwork == null) {
            // Fallback to default protected socket if the target interface is temporarily down
            return true
        }
        return try {
            val pfd = ParcelFileDescriptor.adoptFd(fd)
            try {
                targetNetwork.bindSocket(pfd.fileDescriptor)
                true
            } finally {
                pfd.detachFd()
            }
        } catch (e: Exception) {
            Log.w(TAG, "bindSocket failed, falling back to default protected socket: ${e.message}")
            true
        }
    }

    /**
     * Uses a dynamic Proxy for libbox.PlatformInterface so minor version differences
     * in libbox's auxiliary methods never cause Kotlin compilation failures.
     */
    private fun createPlatformInterfaceProxy(): PlatformInterface {
        return Proxy.newProxyInstance(
            PlatformInterface::class.java.classLoader,
            arrayOf(PlatformInterface::class.java)
        ) { _, method, args ->
            when (method.name) {
                "openTun" -> {
                    val options = args?.getOrNull(0) as? TunOptions
                    openTun(options)
                }
                "usePlatformAutoDetectInterfaceControl" -> true
                "autoDetectInterfaceControl" -> {
                    val fd = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                    if (fd >= 0) {
                        protectAndBind(fd, networkManager.cellularNetwork)
                    }
                    Unit
                }
                "findConnectionOwner" -> {
                    val ipProto = (args?.getOrNull(0) as? Number)?.toInt() ?: 6
                    val srcAddr = args?.getOrNull(1) as? String ?: ""
                    val srcPort = (args?.getOrNull(2) as? Number)?.toInt() ?: 0
                    val dstAddr = args?.getOrNull(3) as? String ?: ""
                    val dstPort = (args?.getOrNull(4) as? Number)?.toInt() ?: 0
                    findConnectionOwner(ipProto, srcAddr, srcPort, dstAddr, dstPort)
                }
                "packageNameByUid" -> {
                    val uid = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                    packageManager.getPackagesForUid(uid)?.firstOrNull() ?: ""
                }
                "uidByPackageName" -> {
                    val pkg = args?.getOrNull(0) as? String ?: ""
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            packageManager.getPackageUid(pkg, PackageManager.PackageInfoFlags.of(0))
                        } else {
                            @Suppress("DEPRECATION")
                            packageManager.getPackageUid(pkg, 0)
                        }
                    } catch (_: Exception) {
                        -1
                    }
                }
                "useProcFS" -> false
                "underNetworkExtension" -> false
                "includeAllNetworks" -> false
                "writeLog" -> {
                    val msg = args?.getOrNull(0) as? String ?: ""
                    Log.d(TAG, msg)
                    Unit
                }
                else -> {
                    when (method.returnType) {
                        Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java -> false
                        Int::class.javaPrimitiveType, java.lang.Integer::class.java -> 0
                        Long::class.javaPrimitiveType, java.lang.Long::class.java -> 0L
                        String::class.java -> ""
                        else -> null
                    }
                }
            }
        } as PlatformInterface
    }

    private fun openTun(options: TunOptions?): Int {
        val builder = Builder()
            .setSession("DualNet Router")
            .setMtu(options?.mtu ?: 1400)
            .addAddress("172.19.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("172.19.0.2")

        // Critical: exclude our own app so Go sockets & local SOCKS5 never loop into TUN
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            Log.e(TAG, "addDisallowedApplication failed", e)
        }

        val pfd = builder.establish() ?: throw IllegalStateException("VpnService.Builder.establish() returned null")
        tunPfd = pfd
        return pfd.fd
    }

    private fun findConnectionOwner(
        ipProto: Int,
        srcAddr: String,
        srcPort: Int,
        dstAddr: String,
        dstPort: Int
    ): Int {
        return try {
            connectivityManager.getConnectionOwnerUid(
                ipProto,
                InetSocketAddress(srcAddr, srcPort),
                InetSocketAddress(dstAddr, dstPort)
            )
        } catch (_: Exception) {
            -1
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DualNet VPN Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "DualNetVpnService"
        private const val CHANNEL_ID = "dualnet_vpn_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WIFI_SOCKS_PORT = 10808

        const val ACTION_START = "com.dualnet.router.START"
        const val ACTION_STOP = "com.dualnet.router.STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()
    }
}
