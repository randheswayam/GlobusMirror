// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.randheswayam.airmirror.model.DiscoveredPc
import com.randheswayam.airmirror.protocol.AirMirrorProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

class NsdDiscoveryManager(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val _discoveredPcs = MutableStateFlow<List<DiscoveredPc>>(emptyList())
    val discoveredPcs: StateFlow<List<DiscoveredPc>> = _discoveredPcs.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var udpProbeJob: Job? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val resolving = AtomicBoolean(false)

    fun startDiscovery() {
        startUdpBroadcastDiscovery()
        if (discoveryListener != null) return
        try {
            multicastLock = wifiManager.createMulticastLock("AirMirrorMdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock acquire failed", e)
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains("airmirror")) {
                    resolveQueue.add(service)
                    drainResolveQueue()
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                _discoveredPcs.update { list ->
                    list.filterNot { it.name == service.serviceName }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS start failed ($errorCode); relying on offline UDP discovery")
                stopMdnsOnly()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }

        discoveryListener = listener
        try {
            nsdManager.discoverServices(
                AirMirrorProtocol.MDNS_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
        } catch (e: Exception) {
            Log.w(TAG, "discoverServices unavailable; relying on offline UDP discovery", e)
            discoveryListener = null
        }
    }

    /**
     * Works 100% offline across Wi-Fi routers without internet, Phone Mobile Hotspot
     * (even when mobile data & Wi-Fi client mode are off), Windows Hotspot, and USB tethering.
     */
    private fun startUdpBroadcastDiscovery() {
        if (udpProbeJob?.isActive == true) return
        udpProbeJob = scope.launch {
            while (isActive) {
                for (pc in discoverPcsOnceOffline()) {
                    upsertDiscovered(pc)
                }
                delay(2_200L)
            }
        }
    }

    private fun upsertDiscovered(pc: DiscoveredPc) {
        _discoveredPcs.update { current ->
            listOf(pc) + current.filterNot { it.host == pc.host }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue() {
        if (!resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolving.set(false)
            return
        }
        try {
            nsdManager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        resolving.set(false)
                        drainResolveQueue()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val host = serviceInfo.host?.hostAddress
                        val port = serviceInfo.port
                        if (!host.isNullOrBlank() && !host.startsWith("127.") && port > 0) {
                            upsertDiscovered(
                                DiscoveredPc(
                                    name = serviceInfo.serviceName,
                                    host = host,
                                    port = port,
                                ),
                            )
                        }
                        resolving.set(false)
                        drainResolveQueue()
                    }
                },
            )
        } catch (_: Exception) {
            resolving.set(false)
            drainResolveQueue()
        }
    }

    private fun stopMdnsOnly() {
        discoveryListener?.let { listener ->
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        discoveryListener = null
        resolveQueue.clear()
        resolving.set(false)
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    fun stopDiscovery() {
        udpProbeJob?.cancel()
        udpProbeJob = null
        stopMdnsOnly()
    }

    companion object {
        private const val TAG = "NsdDiscoveryManager"
        private const val DISCOVER_REQ = "AIRMIRROR_DISCOVER_V1"
        private const val DISCOVER_RESP_PREFIX = "AIRMIRROR_PC_V1"

        /**
         * Single-shot offline UDP subnet discovery probe. Used both by home-screen discovery
         * and by MirrorForegroundService when USB is unplugged so the phone immediately finds
         * the PC's live Wi-Fi / Hotspot IP even on multi-adapter PCs.
         */
        fun discoverPcsOnceOffline(
            controlPort: Int = AirMirrorProtocol.DEFAULT_CONTROL_PORT,
            timeoutMs: Int = 300,
        ): List<DiscoveredPc> {
            val reqBytes = DISCOVER_REQ.toByteArray(Charsets.UTF_8)
            val targets = LinkedHashSet<InetAddress>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        if (ia.address is Inet4Address) {
                            ia.broadcast?.let { targets.add(it) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching { targets.add(InetAddress.getByName("192.168.137.1")) }

            val found = ArrayList<DiscoveredPc>()
            try {
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    sock.soTimeout = timeoutMs
                    for (addr in targets) {
                        runCatching {
                            sock.send(DatagramPacket(reqBytes, reqBytes.size, addr, controlPort))
                        }
                    }
                    val buf = ByteArray(256)
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try {
                            sock.receive(pkt)
                        } catch (_: Exception) {
                            break
                        }
                        val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        if (msg.startsWith("$DISCOVER_RESP_PREFIX|")) {
                            val parts = msg.split("|")
                            val host = pkt.address?.hostAddress
                            val name = parts.getOrNull(1)?.ifBlank { host ?: "PC" } ?: "PC"
                            val port = parts.getOrNull(2)?.toIntOrNull() ?: controlPort
                            if (!host.isNullOrBlank() && !host.startsWith("127.") && found.none { it.host == host }) {
                                found.add(DiscoveredPc(name = name, host = host, port = port))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return found
        }
    }
}
