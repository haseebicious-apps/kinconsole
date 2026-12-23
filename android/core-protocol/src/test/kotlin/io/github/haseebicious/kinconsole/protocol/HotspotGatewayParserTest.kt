package io.github.haseebicious.kinconsole.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HotspotGatewayParserTest {

    @Test
    fun extractsDefaultIpv4Rfc1918GatewayAndIgnoresIpv6AndNonDefault() {
        val routes = listOf(
            // IPv6 default route must be ignored
            NetworkRouteInfo(isDefaultRoute = true, destinationPrefixLength = 0, gatewayHostAddress = "fe80::1", isIpv4Gateway = false),
            // Non-default IPv4 route must be ignored
            NetworkRouteInfo(isDefaultRoute = false, destinationPrefixLength = 24, gatewayHostAddress = "192.168.43.0", isIpv4Gateway = true),
            // Public default IPv4 gateway must be ignored for hotspot direct mode
            NetworkRouteInfo(isDefaultRoute = true, destinationPrefixLength = 0, gatewayHostAddress = "203.0.113.1", isIpv4Gateway = true),
            // Valid parent phone hotspot IPv4 default gateway
            NetworkRouteInfo(isDefaultRoute = true, destinationPrefixLength = 0, gatewayHostAddress = "192.168.43.1", isIpv4Gateway = true),
        )

        assertEquals("192.168.43.1", HotspotGatewayParser.findRfc1918DefaultIpv4Gateway(routes))

        // Returns null when only IPv6 or non-default routes exist
        val noValidRoutes = listOf(
            NetworkRouteInfo(isDefaultRoute = true, destinationPrefixLength = 0, gatewayHostAddress = "fe80::1", isIpv4Gateway = false),
            NetworkRouteInfo(isDefaultRoute = false, destinationPrefixLength = 16, gatewayHostAddress = "192.168.1.1", isIpv4Gateway = true),
        )
        assertNull(HotspotGatewayParser.findRfc1918DefaultIpv4Gateway(noValidRoutes))
    }
}
