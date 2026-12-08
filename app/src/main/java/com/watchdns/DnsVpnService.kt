package com.watchdns

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

class DnsVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.watchdns.START"
        const val ACTION_STOP = "com.watchdns.STOP"
        private const val CHANNEL_ID = "watchdns_ch"
        private const val CACHE_TTL_MS = 60_000L

        val SERVERS = listOf(
            "MALW DNS" to "https://dns.malw.link/dns-query",
            "GeoHide" to "https://dns.geohide.ru:444/dns-query",
            "ASTRACAT" to "https://dns.astracat.ru/dns-query"
        )

        @Volatile
        var isRunning: Boolean = false
    }

    private class CacheKey(val data: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is CacheKey && data.contentEquals(other.data)
        override fun hashCode(): Int = data.contentHashCode()
    }

    private class CacheEntry(val response: ByteArray, val expiresAt: Long)

    private val running = AtomicBoolean(false)
    private var vpnInterface: ParcelFileDescriptor? = null
    private var readerThread: Thread? = null
    private var executor: ExecutorService? = null
    private val dnsCache = ConcurrentHashMap<CacheKey, CacheEntry>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences("watchdns", Context.MODE_PRIVATE)
        val idx = prefs.getInt("server_idx", 0).coerceIn(0, SERVERS.lastIndex)
        val server = SERVERS[idx]

        startForegroundNote(server.first)
        startVpn(server.second)
        return START_STICKY
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    override fun onRevoke() {
        stopVpn()
        stopSelf()
        super.onRevoke()
    }

    private fun startForegroundNote(serverName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "WatchDNS",
                NotificationManager.IMPORTANCE_MIN
            )
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("WatchDNS активен")
            .setContentText("Сервер: $serverName")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    private fun startVpn(dohUrl: String) {
        stopVpn()
        System.setProperty("http.keepAlive", "true")

        val builder = Builder()
            .setSession("WatchDNS")
            .setMtu(1500)
            .addAddress("10.88.88.1", 32)
            .addDnsServer("10.88.88.2")
            .addRoute("10.88.88.2", 32)
            .addRoute("8.8.8.8", 32)
            .addRoute("8.8.4.4", 32)
            .addRoute("1.1.1.1", 32)

        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val pfd = builder.establish() ?: run {
            stopSelf()
            return
        }

        vpnInterface = pfd
        running.set(true)
        isRunning = true
        executor = Executors.newFixedThreadPool(4)

        readerThread = Thread({ runLoop(pfd, dohUrl) }, "WatchDNS-Reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopVpn() {
        running.set(false)
        isRunning = false
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
        executor?.shutdownNow()
        executor = null
        readerThread = null
        dnsCache.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun runLoop(pfd: ParcelFileDescriptor, dohUrl: String) {
        val input = FileInputStream(pfd.fileDescriptor)
        val output = FileOutputStream(pfd.fileDescriptor)
        val writeLock = Any()
        val buffer = ByteArray(2048)

        while (running.get()) {
            val len = try {
                input.read(buffer)
            } catch (_: Exception) {
                break
            }
            if (len <= 0) continue

            val packet = buffer.copyOf(len)
            executor?.execute {
                handlePacket(packet, dohUrl, output, writeLock)
            }
        }
    }

    private fun handlePacket(
        packet: ByteArray,
        dohUrl: String,
        output: FileOutputStream,
        writeLock: Any
    ) {
        if (packet.size < 28) return
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return

        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || packet.size < ihl + 8) return

        val protocol = packet[9].toInt() and 0xFF
        if (protocol != 17) return // Только UDP

        val srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
        val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        if (dstPort != 53) return // Только DNS

        val udpLen = ((packet[ihl + 4].toInt() and 0xFF) shl 8) or (packet[ihl + 5].toInt() and 0xFF)
        val dnsLen = udpLen - 8
        if (dnsLen <= 12 || ihl + 8 + dnsLen > packet.size) return

        val dnsQuery = packet.copyOfRange(ihl + 8, ihl + 8 + dnsLen)
        val dnsResponse = resolveWithCache(dohUrl, dnsQuery) ?: return

        val respPacket = buildUdpResponse(packet, srcPort, dstPort, dnsResponse)
        synchronized(writeLock) {
            try {
                if (running.get()) {
                    output.write(respPacket)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveWithCache(dohUrl: String, query: ByteArray): ByteArray? {
        val now = System.currentTimeMillis()
        val key = CacheKey(query.copyOfRange(2, query.size))
        val cached = dnsCache[key]

        if (cached != null && cached.expiresAt > now) {
            val copy = cached.response.copyOf()
            if (copy.size >= 2) {
                copy[0] = query[0]
                copy[1] = query[1]
            }
            return copy
        }

        val response = queryDoH(dohUrl, query) ?: return null
        if (dnsCache.size > 200) {
            dnsCache.clear()
        }
        dnsCache[key] = CacheEntry(response.copyOf(), now + CACHE_TTL_MS)
        return response
    }

    private fun queryDoH(dohUrl: String, query: ByteArray): ByteArray? {
        var conn: HttpsURLConnection? = null
        return try {
            conn = (URL(dohUrl).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 4000
                doOutput = true
                setRequestProperty("Content-Type", "application/dns-message")
                setRequestProperty("Accept", "application/dns-message")
            }
            conn.outputStream.use { it.write(query) }
            if (conn.responseCode == 200) {
                conn.inputStream.use { it.readBytes() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun buildUdpResponse(
        req: ByteArray,
        clientPort: Int,
        serverPort: Int,
        dnsResp: ByteArray
    ): ByteArray {
        val totalLen = 20 + 8 + dnsResp.size
        val out = ByteArray(totalLen)

        // Заголовок IPv4
        out[0] = 0x45.toByte()
        out[1] = 0x00
        out[2] = (totalLen ushr 8).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[4] = 0x00
        out[5] = 0x00
        out[6] = 0x40
        out[7] = 0x00
        out[8] = 64
        out[9] = 17 // UDP
        out[10] = 0
        out[11] = 0

        // Меняем местами IP отправителя и получателя
        System.arraycopy(req, 16, out, 12, 4)
        System.arraycopy(req, 12, out, 16, 4)

        val checksum = calcIpChecksum(out)
        out[10] = (checksum ushr 8).toByte()
        out[11] = (checksum and 0xFF).toByte()

        // Заголовок UDP
        out[20] = (serverPort ushr 8).toByte()
        out[21] = (serverPort and 0xFF).toByte()
        out[22] = (clientPort ushr 8).toByte()
        out[23] = (clientPort and 0xFF).toByte()

        val udpLen = 8 + dnsResp.size
        out[24] = (udpLen ushr 8).toByte()
        out[25] = (udpLen and 0xFF).toByte()
        out[26] = 0
        out[27] = 0

        System.arraycopy(dnsResp, 0, out, 28, dnsResp.size)
        return out
    }

    private fun calcIpChecksum(header: ByteArray): Int {
        var sum = 0
        var i = 0
        while (i < 20) {
            val word = ((header[i].toInt() and 0xFF) shl 8) or (header[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }
}
