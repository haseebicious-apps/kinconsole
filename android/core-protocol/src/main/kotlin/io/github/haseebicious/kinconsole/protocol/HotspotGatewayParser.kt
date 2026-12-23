package io.github.haseebicious.kinconsole.protocol

/**
 * Pure platform-independent route representation parsed from Android `LinkProperties.routes`.
 */
data class NetworkRouteInfo(
    val isDefaultRoute: Boolean,
    val destinationPrefixLength: Int,
    val gatewayHostAddress: String?,
    val isIpv4Gateway: Boolean,
)

object HotspotGatewayParser {
    /**
     * Extracts the parent hotspot's IPv4 RFC 1918 default gateway address
     * (e.g., 192.168.43.1, 192.168.137.1, 10.x.x.1, 172.16.x.1),
     * ignoring IPv6 routes, non-default routes, and public gateways.
     */
    fun findRfc1918DefaultIpv4Gateway(routes: List<NetworkRouteInfo>): String? {
        for (route in routes) {
            if (!route.isIpv4Gateway) continue
            if (!route.isDefaultRoute && route.destinationPrefixLength != 0) continue
            val gw = route.gatewayHostAddress?.trim() ?: continue
            if (PinnedTlsVerifier.isRfc1918PrivateIpv4(gw)) {
                return gw
            }
        }
        return null
    }
}
