package com.kidwatch.mirror.network

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Provides an OkHttpClient with built-in AdGuard DNS-over-HTTPS (94.140.14.14 / 94.140.15.15)
 * so domains like *.workers.dev work out-of-the-box on Indonesian ISPs without requiring
 * the user to manually configure Private DNS in Android system settings.
 * Automatically falls back to system DNS for local IPs or if DoH is unreachable.
 */
object NetworkClientFactory {

    private val adGuardDoh: DnsOverHttps by lazy {
        val bootstrapClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://dns.adguard-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("94.140.14.14"),
                InetAddress.getByName("94.140.15.15")
            )
            .build()
    }

    private val resilientDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // Skip DoH for literal local IPs or localhost
            if (hostname == "localhost" ||
                hostname.startsWith("192.168.") ||
                hostname.startsWith("10.") ||
                hostname.startsWith("127.")
            ) {
                return Dns.SYSTEM.lookup(hostname)
            }
            return try {
                val results = adGuardDoh.lookup(hostname)
                if (results.isNotEmpty()) results else Dns.SYSTEM.lookup(hostname)
            } catch (_: Throwable) {
                Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    fun createWebSocketClient(pingIntervalSec: Long): OkHttpClient {
        return OkHttpClient.Builder()
            .dns(resilientDns)
            .pingInterval(pingIntervalSec, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}
