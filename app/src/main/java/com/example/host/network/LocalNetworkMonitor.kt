package com.example.host.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.net.NetworkInterface

object LocalNetworkMonitor {
  /**
   * Returns the active local-network IPv4 address (Wi-Fi or Ethernet site-local address),
   * or null if no local LAN interface is active. Never exposes or prefers public/cellular IPs.
   */
  fun resolveLocalLanIpv4Address(context: Context): String? {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    if (cm != null) {
      val activeNetwork = cm.activeNetwork
      val caps = cm.getNetworkCapabilities(activeNetwork)
      val isLanTransport = caps != null && (
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
          caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        )
      if (isLanTransport) {
        val linkProps = cm.getLinkProperties(activeNetwork)
        val ipv4 = linkProps?.linkAddresses
          ?.map { it.address }
          ?.filterIsInstance<Inet4Address>()
          ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
        if (ipv4 != null) return ipv4.hostAddress
      }
    }

    // Fallback scan of local network interfaces (still strictly site-local IPv4 only).
    return try {
      NetworkInterface.getNetworkInterfaces()
        ?.toList()
        ?.asSequence()
        ?.filter { it.isUp && !it.isLoopback }
        ?.flatMap { it.inetAddresses.toList().asSequence() }
        ?.filterIsInstance<Inet4Address>()
        ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
        ?.hostAddress
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Best-effort, permission-safe heuristic to flag when this phone is acting as a Wi-Fi hotspot
   * (small-group use only per handover Sections 4.2 & 6 #10). Uses only public NetworkInterface
   * metadata without hidden reflection APIs.
   */
  fun isLikelyHotspotHost(lanIp: String?): Boolean {
    if (lanIp != null && (lanIp.startsWith("192.168.43.") || lanIp.startsWith("192.168.49."))) {
      return true
    }
    return try {
      NetworkInterface.getNetworkInterfaces()
        ?.toList()
        ?.any { iface ->
          val name = iface.name.lowercase()
          iface.isUp && !iface.isLoopback && (
            name.startsWith("ap") ||
              name.startsWith("swlan") ||
              name.startsWith("softap") ||
              name == "wlan1"
            )
        } == true
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Registers a [ConnectivityManager.NetworkCallback] for Wi-Fi / Ethernet changes and invokes
   * [onLanAddressChanged] with the latest resolved LAN IPv4 address (or null).
   *
   * Verification status: implemented, not device-tested on live Wi-Fi roam events.
   */
  fun registerNetworkChangeCallback(
    context: Context,
    onLanAddressChanged: (String?) -> Unit,
  ): AutoCloseable {
    val appContext = context.applicationContext
    val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
      ?: return AutoCloseable {}
    val request = NetworkRequest.Builder()
      .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
      .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
      .build()
    val callback = object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        onLanAddressChanged(resolveLocalLanIpv4Address(appContext))
      }

      override fun onLost(network: Network) {
        onLanAddressChanged(resolveLocalLanIpv4Address(appContext))
      }

      override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
        onLanAddressChanged(resolveLocalLanIpv4Address(appContext))
      }
    }
    return try {
      cm.registerNetworkCallback(request, callback)
      AutoCloseable {
        try {
          cm.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
      }
    } catch (_: Exception) {
      AutoCloseable {}
    }
  }
}
