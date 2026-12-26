package dev.hanumoka.wifiprobe

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** 폰이 Wi-Fi Direct로 작은 Wi-Fi를 만들고 없애는 일을 맡는다. 권한은 부르는 쪽에서 먼저 받는다. */
@SuppressLint("MissingPermission")
class WifiDirectGroup(
    private val context: Context,
    private val onChange: (WifiP2pGroup?) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val channel = manager?.initialize(context, context.mainLooper) { onMessage("Wi-Fi Direct 기능이 꺼졌습니다. 앱을 다시 켜 주세요.") }
    private var wanted = false
    private var listening = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    val supported get() = manager != null && channel != null

    init {
        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    /** [frequency]가 0이면 [band] 안에서 폰이 고른다. 대역과 주파수는 함께 지정할 수 없다. */
    fun start(networkName: String, passphrase: String, band: Int, frequency: Int) {
        wanted = true
        val config = WifiP2pConfig.Builder()
            .setNetworkName(networkName)
            .setPassphrase(passphrase)
            .apply { if (frequency > 0) setGroupOperatingFrequency(frequency) else setGroupOperatingBand(band) }
            .build()
        // 이전에 만든 연결이 남아 있으면 새로 만들 수 없으므로 먼저 지운다.
        remove { create(config, attemptsLeft = 3) }
    }

    fun stop() {
        wanted = false
        main.removeCallbacksAndMessages(null)
        if (supported) listen(false)
        remove { onChange(null) }
    }

    fun close() {
        stop()
        context.unregisterReceiver(receiver)
    }

    private fun create(config: WifiP2pConfig, attemptsLeft: Int) {
        if (!wanted) return
        manager!!.createGroup(channel!!, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onMessage("Wi-Fi를 만들도록 요청했습니다.")
                pollUntilReady(20)
            }

            override fun onFailure(reason: Int) {
                if (reason == WifiP2pManager.BUSY && attemptsLeft > 1) {
                    main.postDelayed({ create(config, attemptsLeft - 1) }, 1000)
                } else {
                    wanted = false
                    onMessage("Wi-Fi를 만들지 못했습니다. ${explain(reason)}")
                    onChange(null)
                }
            }
        })
    }

    /** 요청이 받아들여진 뒤 실제 이름과 주파수가 정해질 때까지 확인한다. */
    private fun pollUntilReady(attemptsLeft: Int) {
        if (!wanted) return
        manager!!.requestGroupInfo(channel!!) { group ->
            when {
                !wanted -> Unit
                group != null -> show(group)
                attemptsLeft > 0 -> main.postDelayed({ pollUntilReady(attemptsLeft - 1) }, 500)
                else -> {
                    wanted = false
                    onMessage("요청은 받아들여졌지만 Wi-Fi가 만들어지지 않았습니다. 다른 주파수를 골라 보세요.")
                    onChange(null)
                }
            }
        }
    }

    private fun refresh() {
        if (!wanted) return
        manager!!.requestGroupInfo(channel!!) { group -> if (wanted && group != null) show(group) }
    }

    private fun show(group: WifiP2pGroup) {
        listen(group.clientList.isEmpty())
        onChange(group)
    }

    /**
     * 접속한 기기가 없는 동안만, 다른 기기가 Wi-Fi Direct로 찾을 때 폰이 응답하게 한다.
     * 응답하려면 폰이 잠깐씩 다른 주파수로 옮겨 가야 하므로 접속한 뒤에는 멈춘다.
     */
    private fun listen(value: Boolean) {
        if (Build.VERSION.SDK_INT < 33 || listening == value) return
        listening = value
        val result = object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit
            override fun onFailure(reason: Int) {
                if (value) {
                    listening = false
                    onMessage("다른 기기가 이 폰을 찾게 하지 못했습니다. ${explain(reason)}")
                }
            }
        }
        if (value) manager!!.startListening(channel!!, result) else manager!!.stopListening(channel!!, result)
    }

    private fun remove(then: () -> Unit) {
        if (!supported) return then()
        manager!!.removeGroup(channel!!, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = then()
            override fun onFailure(reason: Int) = then() // 지울 연결이 없을 때도 실패로 온다.
        })
    }

    private fun explain(reason: Int) = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "이 기기는 Wi-Fi Direct를 지원하지 않습니다."
        WifiP2pManager.BUSY -> "Wi-Fi가 다른 작업을 하고 있습니다. Wi-Fi와 핫스팟 상태를 확인하세요."
        else -> "이유 번호 $reason. 고른 주파수를 쓸 수 없는 상태일 수 있습니다. 다른 주파수로 다시 눌러 보세요."
    }
}
