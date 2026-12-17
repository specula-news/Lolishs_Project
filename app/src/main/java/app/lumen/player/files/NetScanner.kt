package app.lumen.player.files

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlin.random.Random

/**
 * Finds the computers that share folders on the TV's own network: every address of its subnet (at most the 254
 * around the TV) is tried on the file-sharing port (445, SMB 2/3, so Windows 10/11 PCs are found even when they
 * don't answer NetBIOS), a few dozen at a time, in a few seconds. A computer's name comes from NetBIOS (UDP 137)
 * or the network's own name lookup; otherwise its address is shown.
 */
object NetScanner {
	/** The TV's IPv4 address and the addresses to try (without the TV itself), or null when it has no network. */
	data class Subnet(val own: String, val targets: List<String>)

	private const val SMB_PORT = 445
	private const val CONNECT_MS = 450
	private const val PARALLEL = 48

	fun subnet(context: Context): Subnet? {
		val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
		val network = cm.activeNetwork ?: return null
		val lp = cm.getLinkProperties(network) ?: return null
		val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress } ?: return null
		val own = toInt(la.address.address)
		// A big network (a /16 at work, say) is only searched around the TV: its own /24.
		val prefix = la.prefixLength.coerceIn(24, 30)
		val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
		val net = own and mask
		val broadcast = net or mask.inv()
		val targets = ArrayList<String>()
		var a = net + 1
		while (a < broadcast) {
			if (a != own) targets += toText(a)
			a++
		}
		return Subnet(toText(own), targets)
	}

	/** Tries every address; [onFound] gets each one that answers on the file-sharing port, as soon as it does. */
	suspend fun sweep(subnet: Subnet, onFound: suspend (String) -> Unit) = coroutineScope {
		val gate = Semaphore(PARALLEL)
		for (ip in subnet.targets) {
			launch(Dispatchers.IO) {
				gate.withPermit {
					if (answers(ip, SMB_PORT)) onFound(ip)
				}
			}
		}
	}

	private fun answers(ip: String, port: Int): Boolean = try {
		Socket().use { s ->
			s.connect(InetSocketAddress(InetAddress.getByName(ip), port), CONNECT_MS)
			true
		}
	} catch (e: Exception) {
		false
	}

	/** The computer's name: NetBIOS first ("LI"), then the network's name lookup; null when neither knows it. */
	suspend fun nameOf(ip: String): String? = withContext(Dispatchers.IO) {
		netbiosName(ip) ?: withTimeoutOrNull(1500L) {
			runCatching {
				val n = InetAddress.getByName(ip).canonicalHostName
				n.takeIf { it.isNotBlank() && it != ip }?.substringBefore('.')?.uppercase(Locale.ROOT)
			}.getOrNull()
		}
	}

	/** A NetBIOS "node status" question to the computer itself (UDP 137): its file-server or workstation name. */
	fun netbiosName(ip: String): String? = try {
		DatagramSocket().use { sock ->
			sock.soTimeout = 700
			val id = Random.nextInt(0, 0xFFFF)
			val q = ByteArray(50)
			q[0] = (id shr 8).toByte()
			q[1] = id.toByte()
			q[5] = 1                                   // one question
			q[12] = 0x20                               // the name "*", NetBIOS-encoded: "CK" + "AA" * 15
			q[13] = 'C'.code.toByte()
			q[14] = 'K'.code.toByte()
			for (i in 15 until 45) q[i] = 'A'.code.toByte()
			q[45] = 0
			q[46] = 0
			q[47] = 0x21                               // NBSTAT
			q[48] = 0
			q[49] = 1                                  // IN
			sock.send(DatagramPacket(q, q.size, InetAddress.getByName(ip), 137))
			val buf = ByteArray(1024)
			val p = DatagramPacket(buf, buf.size)
			sock.receive(p)
			parseNodeStatus(buf, p.length)
		}
	} catch (e: Exception) {
		null
	}

	private fun parseNodeStatus(b: ByteArray, len: Int): String? {
		if (len < 57) return null
		var o = 12
		if ((b[o].toInt() and 0xC0) == 0xC0) o += 2
		else {
			while (o < len && b[o].toInt() != 0) o += (b[o].toInt() and 0xFF) + 1
			o += 1
		}
		o += 10                                         // type, class, TTL, data length
		if (o >= len) return null
		val count = b[o].toInt() and 0xFF
		o += 1
		var server: String? = null
		var workstation: String? = null
		for (i in 0 until count) {
			if (o + 18 > len) break
			val name = String(b, o, 15, Charsets.US_ASCII).trim()
			val suffix = b[o + 15].toInt() and 0xFF
			val group = (b[o + 16].toInt() and 0x80) != 0
			if (!group && name.isNotEmpty()) {
				if (suffix == 0x20 && server == null) server = name
				if (suffix == 0x00 && workstation == null) workstation = name
			}
			o += 18
		}
		return server ?: workstation
	}

	/** A name the discoverers found ("LI") as an IPv4 address, when the network can look it up. */
	suspend fun resolve(name: String): String? = withContext(Dispatchers.IO) {
		withTimeoutOrNull(1500L) {
			runCatching { InetAddress.getAllByName(name).firstOrNull { it is Inet4Address }?.hostAddress }.getOrNull()
		}
	}

	private fun toInt(b: ByteArray): Int =
		((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)

	private fun toText(a: Int): String = "${(a ushr 24) and 0xFF}.${(a ushr 16) and 0xFF}.${(a ushr 8) and 0xFF}.${a and 0xFF}"
}
