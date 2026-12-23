package io.github.haseebicious.kinconsole

import io.github.haseebicious.kinconsole.shared.network.SignalingClient
import org.junit.Assert.assertEquals
import org.junit.Test

class SignalingClientUrlTest {
    @Test
    fun convertsWssUrlToHttpsBaseCleanly() {
        assertEquals("https://kc.example.com", SignalingClient.wssToHttpsBase("wss://kc.example.com/ws"))
        assertEquals("https://kc.example.com:8443", SignalingClient.wssToHttpsBase("wss://kc.example.com:8443/ws"))
        assertEquals("https://kc.example.com", SignalingClient.wssToHttpsBase("wss://kc.example.com/"))
    }
}
