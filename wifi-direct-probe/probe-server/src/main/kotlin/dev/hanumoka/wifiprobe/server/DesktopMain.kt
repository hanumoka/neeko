package dev.hanumoka.wifiprobe.server

/** 폰 없이 PC 안에서 통신 규약을 시험할 때 쓴다. */
fun main() {
    ProbeServer(deviceInfo = { mapOf("model" to "desktop") }, onEvent = ::println).start()
    println("ready")
    Thread.currentThread().join()
}
