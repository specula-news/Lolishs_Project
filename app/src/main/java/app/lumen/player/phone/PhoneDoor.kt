package app.lumen.player.phone

import org.json.JSONObject
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A door on the home network for Lolflix on the phone: it finds this TV by it, and talks through it, one line of JSON at a time.
 * Lolflix has one while it is on the screen ([LOLFLIX]); LolHome has one all the time ([HOME]) and opens Lolflix for the phone.
 * Only for the home's own addresses, and only for who says hello first, so a web page can't say anything here. What is said only
 * plays and stops films: nothing can be read or changed. The same file is in Lolflix and LolHome (but for its first line): change both.
 */
class PhoneDoor(private val port: Int, private val log: (String) -> Unit, private val on: Listener) {
	interface Listener {
		/** Who this is, for a phone that asks. Not on the main thread, as everything here. */
		fun hello(): JSONObject
		fun came(guest: Guest) = Unit
		fun said(guest: Guest, o: JSONObject)
	}

	/** A phone at the door. */
	inner class Guest internal constructor(private val socket: Socket) {
		var name = ""
			internal set
		// (A phone that doesn't listen any more must not hold up anything: what it has missed by then is too late anyway.)
		private val out = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue(60), { r -> Thread(r, "phone-out").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())

		fun say(o: JSONObject) {
			val line = (o.toString() + "\n").toByteArray()
			try {
				out.execute {
					try {
						socket.getOutputStream().apply {
							write(line)
							flush()
						}
					} catch (e: Exception) {
						close()
					}
				}
			} catch (e: RejectedExecutionException) {
				close()
			}
		}

		/** After what was said last. */
		internal fun leave() {
			try {
				out.execute { close() }
			} catch (e: RejectedExecutionException) {
				close()
			}
		}

		fun close() {
			guests.remove(this)
			runCatching { socket.close() }
			out.shutdown()
		}
	}

	private val guests = CopyOnWriteArrayList<Guest>()
	@Volatile private var alive = false
	private var door: ServerSocket? = null
	/** (Closed and opened again at once: the one before must not go on.) */
	@Volatile private var run = 0

	/** Somebody has said hello and is still there. */
	val busy: Boolean get() = guests.isNotEmpty()

	@Synchronized
	fun start() {
		if (alive) return
		alive = true
		val mine = ++run
		Thread({ serve(mine) }, "phone-door").apply { isDaemon = true }.start()
	}

	@Synchronized
	fun stop() {
		if (!alive) return
		alive = false
		runCatching { door?.close() }
		door = null
		for (g in guests) {
			g.say(JSONObject().put("t", "bye"))
			g.leave()
		}
	}

	fun tell(o: JSONObject) = guests.forEach { it.say(o) }

	private fun serve(mine: Int) {
		while (alive && run == mine) {
			val d = try {
				ServerSocket().apply {
					reuseAddress = true
					bind(InetSocketAddress(port), 12)
				}
			} catch (e: Exception) {
				log("phone: door $port: ${e.javaClass.simpleName} ${e.message}")
				if (!rest(3_000)) return
				continue
			}
			synchronized(this) {
				if (!alive || run != mine) return d.close()
				door = d
			}
			while (alive && run == mine) {
				val s = try {
					d.accept()
				} catch (e: Exception) {
					break
				}
				if (!home(s) || open.get() >= 12) {
					runCatching { s.close() }
					continue
				}
				open.incrementAndGet()
				Thread({
					try {
						one(s)
					} catch (e: Exception) {
						// it went away in the middle
					} finally {
						open.decrementAndGet()
						runCatching { s.close() }
					}
				}, "phone-in").apply { isDaemon = true }.start()
			}
			runCatching { d.close() }
			if (alive && run == mine && !rest(2_000)) return
		}
	}

	private val open = AtomicInteger()

	private fun rest(ms: Long): Boolean = try {
		Thread.sleep(ms)
		alive
	} catch (e: InterruptedException) {
		false
	}

	private fun home(s: Socket): Boolean = s.inetAddress.let { it.isSiteLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress }

	private fun one(s: Socket) {
		s.soTimeout = 5_000
		s.tcpNoDelay = true
		val from = s.getInputStream().buffered()
		val first = line(from) ?: return
		val kind = first.optString("t")
		if (first.optString("to") != "lolflix" || kind != "who" && kind != "hello") return
		val guest = Guest(s)
		guest.say(on.hello())
		if (kind == "who") {
			guest.leave()
			Thread.sleep(200) // (the phone hangs up first)
			return
		}
		guest.name = first.optString("name").filter { !it.isISOControl() }.take(40)
		guests.add(guest)
		try {
			if (!alive) return
			log("phone: ${guest.name} is here")
			on.came(guest)
			s.soTimeout = 50_000 // (it says something every 15 s)
			while (alive) {
				val o = line(from) ?: return
				if (o.optString("t") != "ping") on.said(guest, o) else guest.say(JSONObject().put("t", "pong"))
			}
		} finally {
			guest.close()
			log("phone: ${guest.name} is gone")
		}
	}

	/** The next thing said; null: that was all, or it is no phone of ours. */
	private fun line(from: InputStream): JSONObject? {
		val b = java.io.ByteArrayOutputStream()
		while (true) {
			val c = from.read()
			if (c < 0) return null
			if (c == '\n'.code) break
			if (b.size() > 4_000) return null
			b.write(c)
		}
		return try {
			JSONObject(b.toString("UTF-8"))
		} catch (e: Exception) {
			null
		}
	}

	companion object {
		const val LOLFLIX = 18860
		const val HOME = 18861
	}
}
