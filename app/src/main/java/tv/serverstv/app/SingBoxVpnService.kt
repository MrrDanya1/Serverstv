package tv.serverstv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.libbox.*
import io.nekohasekai.libbox.Notification as BoxNotification
import io.nekohasekai.libbox.NetworkInterface as BoxNetworkInterface
import java.net.Inet6Address
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.concurrent.Executors

class SingBoxVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    private val worker = Executors.newSingleThreadExecutor()
    private var commandServer: CommandServer? = null
    private var tunDescriptor: ParcelFileDescriptor? = null
    private var currentConfig: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var setupComplete = false
    @Volatile private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> worker.execute { stopBox() }
            ACTION_START -> {
                val source = intent.getStringExtra(EXTRA_CONFIG)
                if (source.isNullOrBlank()) {
                    sendStatus("error", "Пустая конфигурация сервера")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, notification("Запуск sing-box…"))
                sendStatus("starting", "Подготавливаю sing-box…")
                worker.execute { startBox(source) }
            }
        }
        return START_NOT_STICKY
    }

    private fun startBox(source: String) {
        try {
            stopCore(removeNotification = false)
            stopping = false
            val config = SingBoxConfig.fromStoredConfig(source)
            currentConfig = config
            if (!setupComplete) {
                val setup = SetupOptions().apply {
                    basePath = filesDir.absolutePath
                    workingPath = (getExternalFilesDir(null) ?: filesDir).absolutePath
                    tempPath = cacheDir.absolutePath
                    logMaxLines = 500
                    debug = false
                }
                Libbox.setup(setup)
                setupComplete = true
            }
            sendStatus("starting", "Запускаю сетевую службу…")
            val server = CommandServer(this, this)
            commandServer = server
            server.start()
            sendStatus("starting", "Создаю VPN-интерфейс…")
            server.startOrReloadService(
                config,
                OverrideOptions().apply {
                    excludePackage = StringArray(listOf(packageName).iterator())
                }
            )
            updateNotification("VPN подключён")
            sendStatus("connected", "Подключено через sing-box")
        } catch (failure: Throwable) {
            Log.e(TAG, "sing-box start failed", failure)
            stopCore()
            val message = failure.cause?.message ?: failure.message ?: failure.javaClass.simpleName
            updateNotification("Ошибка VPN")
            sendStatus("error", "$message (${failure.javaClass.simpleName})")
            stopSelf()
        }
    }

    private fun stopCore(removeNotification: Boolean = true) {
        stopping = true
        val server = commandServer
        commandServer = null
        if (server != null) {
            runCatching { server.closeService() }
            runCatching { server.close() }
        }
        closeTun()
        if (removeNotification) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun stopBox() {
        stopCore()
        currentConfig = null
        sendStatus("disconnected", "Отключено")
        stopSelf()
    }

    private fun closeTun() {
        try { tunDescriptor?.close() } catch (_: Exception) {}
        tunDescriptor = null
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true
    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) error("Android не смог исключить сокет из VPN")
    }

    override fun openTun(options: TunOptions): Int {
        val builder = Builder().setSession("ServersTV").setMtu(options.mtu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
        val ipv4 = mutableListOf<Pair<String, Int>>()
        val ipv6 = mutableListOf<Pair<String, Int>>()
        val v4 = options.inet4Address
        while (v4.hasNext()) { val item = v4.next(); ipv4.add(item.address() to item.prefix()) }
        val v6 = options.inet6Address
        while (v6.hasNext()) { val item = v6.next(); ipv6.add(item.address() to item.prefix()) }
        ipv4.forEach { builder.addAddress(it.first, it.second) }
        ipv6.forEach { builder.addAddress(it.first, it.second) }
        if (options.autoRoute) {
            if (ipv4.isNotEmpty()) builder.addRoute("0.0.0.0", 0)
            if (ipv6.isNotEmpty()) builder.addRoute("::", 0)
        }
        val dns = options.dnsServerAddress
        while (dns.hasNext()) runCatching { builder.addDnsServer(dns.next()) }
        val include = options.includePackage
        while (include.hasNext()) runCatching { builder.addAllowedApplication(include.next()) }
        val exclude = options.excludePackage
        while (exclude.hasNext()) runCatching { builder.addDisallowedApplication(exclude.next()) }
        runCatching { builder.addDisallowedApplication(packageName) }
        val descriptor = builder.establish() ?: error("Android не создал VPN-интерфейс")
        tunDescriptor = descriptor
        return descriptor.fd
    }

    override fun findConnectionOwner(ipProtocol: Int, sourceAddress: String, sourcePort: Int,
        destinationAddress: String, destinationPort: Int): ConnectionOwner =
        Libbox.findConnectionOwner(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        updateDefaultInterface(listener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && networkCallback == null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = updateDefaultInterface(listener)
                override fun onLost(network: Network) = updateDefaultInterface(listener)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    updateDefaultInterface(listener)
            }
            networkCallback = callback
            runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback) }
                .onFailure { Log.w(TAG, "Network callback registration failed", it) }
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        networkCallback?.let { callback ->
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
        }
        networkCallback = null
    }

    private fun updateDefaultInterface(listener: InterfaceUpdateListener) {
        val manager = getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork
        val name = network?.let { manager.getLinkProperties(it)?.interfaceName }.orEmpty()
        val index = runCatching { JavaNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        listener.updateDefaultInterface(name, index, false, false)
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val result = mutableListOf<BoxNetworkInterface>()
        val enumeration = JavaNetworkInterface.getNetworkInterfaces()
            ?: return InterfaceArray(emptyList<BoxNetworkInterface>().iterator())
        while (enumeration.hasMoreElements()) {
            val item = enumeration.nextElement()
            result.add(BoxNetworkInterface().apply {
                name = item.name
                index = item.index
                mtu = runCatching { item.mtu }.getOrDefault(1500)
                type = Libbox.InterfaceTypeOther
                flags = if (runCatching { item.isUp }.getOrDefault(false))
                    OsConstants.IFF_UP or OsConstants.IFF_RUNNING else 0
                addresses = StringArray(item.interfaceAddresses.mapNotNull { address ->
                    val host = address.address?.hostAddress ?: return@mapNotNull null
                    val cleanHost = if (address.address is Inet6Address) host.substringBefore('%') else host
                    "$cleanHost/${address.networkPrefixLength}"
                }.iterator())
                dnsServer = StringArray(emptyList<String>().iterator())
                dnsSearchDomain = StringArray(emptyList<String>().iterator())
                gateway = StringArray(emptyList<String>().iterator())
                metered = false
            })
        }
        return InterfaceArray(result.iterator())
    }

    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() {}
    override fun sendNotification(notification: BoxNotification) {
        Log.i(TAG, "sing-box notification: ${notification.title}: ${notification.body}")
    }
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun registerMyInterface(name: String?) {}
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() { error("Shell is not available on ServersTV") }
    override fun openShellSession(user: PlatformUser?, command: String?, environ: StringIterator?,
        term: String?, rows: Int, cols: Int): ShellSession { error("Shell is not available on ServersTV") }
    override fun lookupUser(username: String?): PlatformUser { error("User lookup is not available on ServersTV") }
    override fun lookupSFTPServer(): String = ""
    override fun readSystemSSHHostKey(): String = ""
    override fun tailscaleHostname(): String = Build.MODEL ?: "ServersTV"
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession { error("Bridge is not available on ServersTV") }
    override fun usePlatformAutoRedirect(): Boolean = false
    override fun createAutoRedirect(options: ByteArray?, handler: AutoRedirectHandler?): AutoRedirectSession {
        error("Auto redirect is not available on ServersTV")
    }

    override fun serviceStop() {
        if (stopping) return
        closeTun()
        sendStatus("disconnected", "Отключено")
        stopSelf()
    }
    override fun serviceReload() {
        val config = currentConfig ?: return
        worker.execute { startBox(config) }
    }
    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
    override fun setSystemProxyEnabled(isEnabled: Boolean) {}
    override fun triggerNativeCrash() {}
    override fun writeDebugMessage(message: String?) { Log.d(TAG, message.orEmpty()) }
    override fun connectSSHAgent(): Int = -1

    private fun sendStatus(state: String, detail: String) {
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName)
            .putExtra(EXTRA_STATUS, state).putExtra(EXTRA_DETAIL, detail))
    }

    private fun notification(message: String): Notification {
        val channelId = "serverstv_vpn"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channelId, "ServersTV VPN", NotificationManager.IMPORTANCE_LOW))
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId).setContentTitle("ServersTV")
                .setContentText(message).setSmallIcon(android.R.drawable.stat_sys_warning).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setContentTitle("ServersTV").setContentText(message)
                .setSmallIcon(android.R.drawable.stat_sys_warning).build()
        }
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(message))
    }

    override fun onRevoke() { worker.execute { stopBox() }; super.onRevoke() }
    override fun onDestroy() { worker.execute { stopCore() }; worker.shutdown(); super.onDestroy() }

    private class StringArray(private val iterator: Iterator<String>) : StringIterator {
        override fun len(): Int = 0
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): String = iterator.next()
    }
    private class InterfaceArray(private val iterator: Iterator<BoxNetworkInterface>) : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): BoxNetworkInterface = iterator.next()
    }

    companion object {
        const val ACTION_START = "tv.serverstv.app.START_VPN"
        const val ACTION_STOP = "tv.serverstv.app.STOP_VPN"
        const val ACTION_STATUS = "tv.serverstv.app.VPN_STATUS"
        const val EXTRA_CONFIG = "singbox_config"
        const val EXTRA_STATUS = "vpn_status"
        const val EXTRA_DETAIL = "vpn_detail"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "ServersTV-sing-box"
    }
}
