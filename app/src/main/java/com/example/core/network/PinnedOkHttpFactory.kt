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

    fun buildUpstreamClient(network: Network?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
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
