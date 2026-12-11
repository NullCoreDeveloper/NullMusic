package echo.music.iad1tya.utils

import com.music.innertube.YouTube
import com.music.innertube.models.IpVersion
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import okhttp3.Dns
import okhttp3.OkHttpClient

/**
 * Applies the app's current IP version preference and dynamic proxy settings to an OkHttp client so
 * stream resolution, PoToken generation and media chunk fetching always share the same egress IP.
 */
fun OkHttpClient.Builder.applyYouTubeNetworkConfig(
  ipVersionProvider: () -> IpVersion = { YouTube.ipVersion },
): OkHttpClient.Builder =
  dns(
      object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
          val addresses = Dns.SYSTEM.lookup(hostname)
          return when (ipVersionProvider()) {
            IpVersion.IPV4 -> addresses.filter { it is Inet4Address }.ifEmpty { addresses }
            IpVersion.IPV6 -> addresses.filter { it is Inet6Address }.ifEmpty { addresses }
            IpVersion.AUTO -> addresses
          }
        }
      },
    )
    .proxySelector(
      object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> =
          listOfNotNull(YouTube.proxy ?: Proxy.NO_PROXY)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
      },
    )
    .proxyAuthenticator { _, response ->
      YouTube.proxyAuth?.let { auth ->
        response.request.newBuilder().header("Proxy-Authorization", auth).build()
      } ?: response.request
    }
