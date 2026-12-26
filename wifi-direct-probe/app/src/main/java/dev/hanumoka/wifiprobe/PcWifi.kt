package dev.hanumoka.wifiprobe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper

/** PC가 만든 Wi-Fi에 이 앱만 접속한다. 폰에 저장된 Wi-Fi 목록은 바뀌지 않는다. */
class PcWifi(
    context: Context,
    private val onConnected: (Network) -> Unit,
    private val onFrequency: (Int) -> Unit,
    private val onLost: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    // 화면이 켜진 동안 Wi-Fi가 절전하느라 늦게 받는 일을 줄인다.
    private val lock = context.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "neeko:pc-wifi")
        .apply { setReferenceCounted(false) }
    private var callback: ConnectivityManager.NetworkCallback? = null

    val active get() = callback != null

    fun join(name: String, passphrase: String) {
        leave()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // PC가 만든 Wi-Fi에는 인터넷이 없다. 이 조건을 빼지 않으면 연결되지 않은 것으로 본다.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid(name).setWpa2Passphrase(passphrase).build())
            .build()
        val created = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                lock.acquire()
                onConnected(network)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (Build.VERSION.SDK_INT >= 31) (capabilities.transportInfo as? WifiInfo)?.let { onFrequency(it.frequency) }
            }

            override fun onLost(network: Network) = end("PC의 Wi-Fi와 연결이 끊겼습니다.")
            override fun onUnavailable() = end("PC의 Wi-Fi에 접속하지 못했습니다. PC 프로그램이 켜져 있는지와 암호를 확인하세요.")
        }
        callback = created
        connectivity.requestNetwork(request, created, main, 60_000)
    }

    fun leave() {
        callback?.let(connectivity::unregisterNetworkCallback)
        callback = null
        if (lock.isHeld) lock.release()
    }

    private fun end(message: String) {
        leave()
        onLost(message)
    }
}
