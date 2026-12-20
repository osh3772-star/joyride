package star.osh3772.musephone

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Finds this phone's Tailscale address (100.64.0.0/10). Never returns LAN or public addresses. */
object Net {
    fun tailnetAddress(ctx: Context): InetAddress? {
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)!!
            for (n in cm.allNetworks) {
                val lp = cm.getLinkProperties(n) ?: continue
                for (la in lp.linkAddresses) {
                    val a = la.address
                    if (a is Inet4Address && Tailnet.isTailnet(a.address)) return a
                }
            }
        } catch (_: Exception) {}
        try {
            for (iface in NetworkInterface.getNetworkInterfaces() ?: return null) {
                if (!iface.isUp) continue
                for (a in iface.inetAddresses) if (a is Inet4Address && Tailnet.isTailnet(a.address)) return a
            }
        } catch (_: Exception) {}
        return null
    }

    fun tailscaleInstalled(ctx: Context): Boolean =
        try { ctx.packageManager.getPackageInfo("com.tailscale.ipn", 0); true } catch (_: Exception) { false }
}

/** Push-to-talk transcripts waiting for `phone wait-voice`. */
object VoiceInbox {
    private const val MAX = 20
    private const val TTL_MS = 10 * 60 * 1000L
    private val queue = java.util.concurrent.LinkedBlockingDeque<Pair<String, Long>>()

    fun add(text: String) {
        while (queue.size >= MAX) queue.pollFirst()
        queue.offerLast(text to System.currentTimeMillis())
        SessionService.current?.event("voice", org.json.JSONObject().put("pending", queue.size))
    }

    fun size(): Int { prune(); return queue.size }

    /** Blocks up to timeoutMs. Returns (text, epochMs) or null. */
    fun poll(timeoutMs: Long): Pair<String, Long>? {
        prune()
        return queue.pollFirst(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - TTL_MS
        while (true) { val head = queue.peekFirst() ?: return; if (head.second < cutoff) queue.pollFirst() else return }
    }
}
