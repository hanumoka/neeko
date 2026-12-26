package dev.hanumoka.wifiprobe

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import dev.hanumoka.wifiprobe.server.ProbeServer
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.time.LocalTime
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {
    private lateinit var wifiDirect: WifiDirectGroup
    private var server: ProbeServer? = null

    private lateinit var status: TextView
    private lateinit var credentials: TextView
    private lateinit var addresses: TextView
    private lateinit var log: TextView
    private lateinit var band: Spinner
    private lateinit var button: Button
    private lateinit var pcPassphrase: EditText
    private lateinit var pcButton: Button
    private lateinit var pcWifi: PcWifi

    @Volatile private var frequency = 0
    private var active = false
    private var afterPermission: (() -> Unit)? = null

    private val bands = listOf(
        Triple("5GHz (권장)", WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, 0),
        Triple("자동", WifiP2pConfig.GROUP_OWNER_BAND_AUTO, 0),
        Triple("2.4GHz", WifiP2pConfig.GROUP_OWNER_BAND_2GHZ, 0),
        // PC나 폰이 쓰는 공유기와 같은 주파수를 골라 비교할 때 쓴다.
        Triple("5180MHz (36번 채널)", WifiP2pConfig.GROUP_OWNER_BAND_AUTO, 5180),
        Triple("5240MHz (48번 채널)", WifiP2pConfig.GROUP_OWNER_BAND_AUTO, 5240),
        Triple("5745MHz (149번 채널)", WifiP2pConfig.GROUP_OWNER_BAND_AUTO, 5745),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildScreen()
        wifiDirect = WifiDirectGroup(this, ::showGroup, ::note)
        pcWifi = PcWifi(this, ::onPcWifi, { frequency = it }, ::leavePc)
        showGroup(null)
        startServer(null)
    }

    /**
     * [network]를 주면 이 앱의 통신을 그 Wi-Fi로 보낸다. PC의 Wi-Fi에는 인터넷이 없어서, 정해 주지 않으면
     * 폰이 먼저 보내는 데이터가 이동통신으로 나간다. 이미 만든 소켓에는 적용되지 않으므로 서버를 다시 켠다.
     */
    private fun startServer(network: Network?) {
        server?.close()
        server = null
        if (!getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(network)) {
            note("폰의 VPN 등 때문에 통신할 Wi-Fi를 정하지 못했습니다. 답장은 PC가 연 연결로 보냅니다.")
        }
        try {
            server = ProbeServer(deviceInfo = ::deviceInfo, onEvent = { runOnUiThread { note(it) } }).also { it.start() }
            note("측정 준비가 되었습니다. 측정하는 동안 이 화면을 켜 두세요.")
        } catch (e: IOException) {
            note("측정 서버를 켜지 못했습니다: ${e.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        showAddresses()
    }

    override fun onDestroy() {
        server?.close()
        pcWifi.leave()
        wifiDirect.close()
        super.onDestroy()
    }

    private fun buildScreen() {
        val pad = dp(20)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun text(size: Float, top: Int = 12) = TextView(this).apply {
            textSize = size
            setTextIsSelectable(true)
            setTextColor(getColor(R.color.text))
            column.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
        }
        status = text(18f, 0)
        credentials = text(22f).apply { typeface = Typeface.MONOSPACE }
        band = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, bands.map { it.first })
        }
        column.addView(band, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(12) })
        button = Button(this).apply { setOnClickListener { if (active) stopGroup() else startWithPermission(::startGroup) } }
        column.addView(button, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(8) })
        pcPassphrase = EditText(this).apply {
            hint = "PC에 표시된 암호"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(getPreferences(MODE_PRIVATE).getString("pcPassphrase", ""))
        }
        column.addView(pcPassphrase, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        pcButton = Button(this).apply {
            text = "PC가 만든 Wi-Fi에 접속"
            setOnClickListener { startWithPermission(::joinPc) }
        }
        column.addView(pcButton, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(8) })
        addresses = text(14f, 20)
        log = text(14f, 20)

        setContentView(ScrollView(this).apply {
            addView(column)
            setOnApplyWindowInsetsListener { view, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                }
                insets
            }
        })
    }

    private fun startWithPermission(action: () -> Unit) {
        // 안드로이드 12까지는 Wi-Fi Direct에 정확한 위치 권한이 필요하고, 대략적 위치와 함께 요청해야 한다.
        val permissions = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (checkSelfPermission(permissions[0]) != PackageManager.PERMISSION_GRANTED) {
            afterPermission = action
            requestPermissions(permissions, 1)
            return
        }
        if (!wifiDirect.supported) return note("이 기기는 Wi-Fi Direct를 지원하지 않습니다.")
        if (!getSystemService(WifiManager::class.java).isWifiEnabled) return note("폰의 Wi-Fi를 켠 뒤 다시 눌러 주세요. 공유기에 연결할 필요는 없습니다.")
        action()
    }

    private fun startGroup() {
        setActive(true)
        status.text = "Wi-Fi를 만드는 중입니다…"
        val (_, chosenBand, chosenFrequency) = bands[band.selectedItemPosition]
        wifiDirect.start(NETWORK_NAME, passphrase(), chosenBand, chosenFrequency)
    }

    private fun joinPc() {
        val passphrase = pcPassphrase.text.toString().trim()
        if (passphrase.length !in 8..63) return note("PC 프로그램에 표시된 암호를 입력하세요.")
        setActive(true)
        status.text = "PC의 Wi-Fi에 접속하는 중입니다…"
        pcWifi.join(PC_NETWORK_NAME, passphrase)
    }

    private fun onPcWifi(network: Network) {
        status.text = "PC의 Wi-Fi에 접속했습니다."
        getPreferences(MODE_PRIVATE).edit().putString("pcPassphrase", pcPassphrase.text.toString().trim()).apply()
        note("PC의 Wi-Fi에 접속했습니다.")
        startServer(network)
        showAddresses()
    }

    private fun leavePc(message: String) {
        pcWifi.leave()
        showGroup(null)
        note(message)
        startServer(null)
    }

    private fun stopGroup() {
        if (pcWifi.active) return leavePc("PC의 Wi-Fi에서 나왔습니다.")
        wifiDirect.stop()
        note("Wi-Fi를 껐습니다.")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            afterPermission?.invoke()
        } else {
            val name = if (Build.VERSION.SDK_INT >= 33) "주변 기기" else "정확한 위치"
            note("「$name」 권한이 없으면 Wi-Fi를 만들 수 없습니다. 폰 설정에서 이 앱에 허용해 주세요.")
        }
    }

    private fun showGroup(group: WifiP2pGroup?) {
        frequency = group?.frequency ?: 0
        setActive(group != null)
        if (group == null) {
            status.text = "폰이 Wi-Fi를 만들거나, PC가 만든 Wi-Fi에 접속합니다."
            credentials.visibility = View.GONE
        } else {
            status.text = "Wi-Fi가 켜졌습니다. 주파수 ${group.frequency}MHz, 접속한 기기 ${group.clientList.size}대"
            credentials.text = "이름  ${group.networkName}\n암호  ${group.passphrase}"
            credentials.visibility = View.VISIBLE
        }
        showAddresses()
    }

    private fun setActive(value: Boolean) {
        active = value
        button.text = if (value) "Wi-Fi 끄기" else "Wi-Fi 만들기"
        band.isEnabled = !value
        pcButton.isEnabled = !value
    }

    private fun showAddresses() {
        val found = try {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { nic -> nic.inetAddresses.asSequence().filterIsInstance<Inet4Address>().map { "${it.hostAddress} (${nic.name})" } }
                .toList()
        } catch (e: IOException) {
            emptyList()
        }
        addresses.text = "핫스팟이나 같은 공유기로 시험할 때 쓰는 폰 주소\n" + found.ifEmpty { listOf("없음") }.joinToString("\n")
    }

    /** PC가 접속했을 때 결과와 함께 남길 폰의 상태다. */
    private fun deviceInfo(): Map<String, Any?> {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val network = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return mapOf(
            "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "android" to Build.VERSION.RELEASE,
            "frequencyMHz" to frequency,
            "phoneInternet" to when {
                network == null || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "none"
                network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                else -> "other"
            },
        )
    }

    /** 설치할 때 한 번 만든 암호를 계속 쓴다. 헷갈리는 글자(0, o, 1, l, i)는 뺀다. */
    private fun passphrase(): String {
        val prefs = getPreferences(MODE_PRIVATE)
        prefs.getString("passphrase", null)?.let { return it }
        val letters = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
        return String(CharArray(10) { letters[random.nextInt(letters.length)] }).also { prefs.edit().putString("passphrase", it).apply() }
    }

    private fun note(message: String) {
        val time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        log.text = ("$time  $message\n" + log.text).lineSequence().take(30).joinToString("\n")
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val NETWORK_NAME = "DIRECT-zm-probe"
        const val PC_NETWORK_NAME = "DIRECT-zm-neeko"
    }
}
