package com.example.core.network

import android.net.Network
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Creates OkHttpClient instances pinned per-Network using socketFactory + custom Dns.
 * Avoids global bindProcessToNetwork() so SoftAP LAN traffic and upstream HTTPS stay isolated.
 */
object PinnedOkHttpFactory {

    fun buildUpstreamClient(
        network: Network?,
        timeoutSec: Long = 20L,
        followRedirects: Boolean = true,
        followSslRedirects: Boolean = true
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followSslRedirects)
            .retryOnConnectionFailure(true)

        if (network != null) {
            builder.socketFactory(network.socketFactory)
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return network.getAllByName(hostname).toList()
                }
            })
        }
        return builder.build()
    }
}
