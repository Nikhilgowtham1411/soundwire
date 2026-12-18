package com.nikhil.soundwire

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.IOException
import java.io.InputStream
import java.net.*
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * LISTEN  : hear a PC / TV on this phone (type the code shown there)
 * CAPTURE : share this device's sound (phone audio or TV audio); this device shows the code
 * MIC     : share the phone mic; this device shows the code
 * Protocol: UDP 50505 "SWFIND" -> "SWHERE <TYPE>", TCP 50506 "SW2 <code>\n" -> "OK <rate> <channels>\n" + raw PCM16
 */
class AudioService : Service() {
    companion object {
        const val LISTEN = "listen"
        const val CAPTURE = "capture"
        const val MIC = "mic"
        private const val DISCOVERY_PORT = 50505
        private const val STREAM_PORT = 50506
        private const val RATE = 48000

        /** Keeps ~300ms of audio; only if it grows past ~600ms, old audio is dropped so delay does not build up. */
        fun pushDrop(queue: ArrayBlockingQueue<ByteArray>, chunk: ByteArray) {
            if (queue.size > 60) while (queue.size > 30) queue.poll()
            queue.offer(chunk)
        }

        @Volatile var running = false
        @Volatile var status = ""
        @Volatile var shownCode = ""
        @Volatile var shownAddress = ""
        @Volatile var listener: (() -> Unit)? = null
    }

    private class Client(val socket: Socket) {
        val queue = ArrayBlockingQueue<ByteArray>(100)
        @Volatile var alive = true
        fun offer(chunk: ByteArray) = pushDrop(queue, chunk)
    }

    private class Session {
        @Volatile var alive = true
        @Volatile var failure: String? = null
        @Volatile var socket: Socket? = null
        @Volatile var server: ServerSocket? = null
        @Volatile var discovery: DatagramSocket? = null
        @Volatile var projection: MediaProjection? = null
        val clients = CopyOnWriteArrayList<Client>()
        var capturing = false
        fun close() {
            alive = false
            runCatching { socket?.close() }
            runCatching { server?.close() }
            runCatching { discovery?.close() }
            clients.forEach { it.alive = false; runCatching { it.socket.close() } }
        }
    }

    @Volatile private var session: Session? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val mode = intent.getStringExtra("mode") ?: LISTEN
        session?.close()
        val s = Session()
        session = s
        running = true
        shownCode = ""
        shownAddress = ""
        try {
            goForeground(mode)
            if (mode == CAPTURE) {
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>("projection")!!
                s.projection = getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(Activity.RESULT_OK, data)
                s.projection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (s.alive) stopSelf()
                    }
                }, null)
            }
        } catch (e: Exception) {
            session = null
            s.close()
            report("Failed: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        acquireLocks()
        if (mode == LISTEN) {
            val code = intent.getStringExtra("code") ?: ""
            val ip = intent.getStringExtra("ip") ?: ""
            val source = intent.getStringExtra("source") ?: "PC"
            launch(s) { listen(s, code, ip, source) }
        } else {
            val type = intent.getStringExtra("type") ?: "PHONE"
            launch(s) { host(s, mode, type) }
        }
        return START_NOT_STICKY
    }

    private fun launch(s: Session, body: () -> Unit) = thread {
        var message = "Disconnected"
        try {
            body()
        } catch (e: SocketTimeoutException) {
            message = "Connection lost"
        } catch (e: Exception) {
            message = e.message ?: "Disconnected"
        } finally {
            s.close()
            s.projection?.stop()
            // user pressed STOP, or a newer session replaced this one: stay silent
            if (session === s) {
                session = null
                report(s.failure ?: message)
                stopSelf()
            }
        }
    }

    private fun goForeground(mode: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("audio", "Streaming", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, "audio")
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle("AirSound is running")
            .setContentText("Tap to open")
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            val type = when (mode) {
                CAPTURE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                MIC -> if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            startForeground(1, notification, type)
        } else {
            startForeground(1, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock != null) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "soundwire:audio").apply { acquire() }
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "soundwire:wifi").apply { acquire() }
        multicastLock = wifi.createMulticastLock("soundwire:multicast").apply {
            setReferenceCounted(false); acquire()
        }
    }

    private fun report(text: String) {
        status = text
        listener?.invoke()
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 200) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        return line.toString().trim()
    }

    // ---------------------------------------------------------------- LISTEN (hear PC / TV here)

    private fun listen(s: Session, code: String, ip: String, source: String) {
        report("Searching for $source...")
        val hosts = if (ip.isNotEmpty()) listOf(ip) else discover(source)
        if (!s.alive) return
        if (hosts.isEmpty()) error("$source not found. Same Wi-Fi? Is it started? Or type its IP")
        var reply = ""
        for (host in hosts) {
            if (!s.alive) return
            val socket = Socket()
            s.socket = socket
            try {
                socket.connect(InetSocketAddress(host, STREAM_PORT), 4000)
                socket.tcpNoDelay = true
                socket.soTimeout = 8000
                socket.getOutputStream().write("SW2 $code\n".toByteArray())
                reply = readLine(socket.getInputStream())
            } catch (e: Exception) {
                reply = "ERR Cannot reach $host. Is it started? Windows firewall?"
            }
            if (reply.startsWith("OK ")) break
            socket.close()
        }
        if (!reply.startsWith("OK ")) error(reply.removePrefix("ERR ").ifEmpty { "No answer" })
        val parts = reply.split(" ")
        play(s, s.socket!!.getInputStream(), parts[1].toInt(), parts[2].toInt(), source)
    }

    private fun discover(kind: String): List<String> {
        val found = linkedSetOf<String>()
        DatagramSocket().use { udp ->
            udp.broadcast = true
            udp.soTimeout = 400
            val targets = mutableListOf(InetAddress.getByName("255.255.255.255"))
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { nic ->
                nic.interfaceAddresses.forEach { a -> a.broadcast?.let { targets += it } }
            }
            val hello = "SWFIND".toByteArray()
            repeat(4) {
                targets.forEach { t ->
                    runCatching { udp.send(DatagramPacket(hello, hello.size, t, DISCOVERY_PORT)) }
                }
                try {
                    while (true) {
                        val packet = DatagramPacket(ByteArray(64), 64)
                        udp.receive(packet)
                        val parts = String(packet.data, 0, packet.length).trim().split(" ")
                        if (parts.size == 2 && parts[0] == "SWHERE" && parts[1] == kind) {
                            packet.address.hostAddress?.let { found += it }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                }
                if (found.isNotEmpty()) return found.toList()
            }
        }
        return found.toList()
    }

    private fun play(s: Session, input: InputStream, rate: Int, channels: Int, source: String) {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val size = rate / 100 * channels * 2
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(min, rate * channels * 2 / 5))
            .build()
        val queue = ArrayBlockingQueue<ByteArray>(100)
        val player = thread {
            var buffering = true // wait for ~120ms of audio first, and again after any underrun
            while (s.alive) {
                if (buffering) {
                    if (queue.size >= 12) buffering = false else { Thread.sleep(5); continue }
                }
                val chunk = queue.poll(50, TimeUnit.MILLISECONDS)
                if (chunk == null) { buffering = true; continue }
                track.write(chunk, 0, chunk.size)
            }
        }
        try {
            track.play()
            report("Connected: hearing $source sound here")
            var lastSound = System.currentTimeMillis()
            var silent = false
            while (s.alive) {
                val chunk = ByteArray(size)
                var read = 0
                while (read < size) {
                    val n = input.read(chunk, read, size - read)
                    if (n < 0) return
                    read += n
                }
                pushDrop(queue, chunk)
                val now = System.currentTimeMillis()
                if (peak(chunk, size) > 100) {
                    lastSound = now
                    if (silent) { silent = false; report("Connected: hearing $source sound here") }
                } else if (!silent && now - lastSound > 5000) {
                    silent = true
                    report("Connected, but no sound is arriving. Play something on the $source " +
                        "(if the app blocks capture or the audio is passthrough, it stays silent)")
                }
            }
        } finally {
            s.alive = false
            player.join(1000)
            track.release()
        }
    }

    // ---------------------------------------------------------------- HOST (share phone / TV sound)

    private fun host(s: Session, mode: String, type: String) {
        val code = "%06d".format(SecureRandom().nextInt(1_000_000))
        val server = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(STREAM_PORT)) }
        } catch (e: BindException) {
            error("Port $STREAM_PORT is busy. Close other AirSound apps and retry")
        }
        s.server = server
        if (!s.alive) server.close()
        shownCode = code
        shownAddress = localIps()
        report("Waiting for connection...")
        thread { discoveryLoop(s, type) }
        val fails = HashMap<String, MutableList<Long>>()
        while (s.alive) {
            val c = try {
                server.accept()
            } catch (e: IOException) {
                break
            }
            thread { handleClient(s, c, code, mode, fails) }
        }
    }

    private fun localIps(): String =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .joinToString(", ") { it.hostAddress ?: "" }

    private fun discoveryLoop(s: Session, type: String) {
        try {
            val udp = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
            s.discovery = udp
            if (!s.alive) udp.close()
            val reply = "SWHERE $type".toByteArray()
            val buf = ByteArray(64)
            while (s.alive) {
                val p = DatagramPacket(buf, buf.size)
                udp.receive(p)
                if (String(p.data, 0, p.length).trim() == "SWFIND") {
                    udp.send(DatagramPacket(reply, reply.size, p.address, p.port))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun handleClient(
        s: Session, c: Socket, code: String, mode: String, fails: HashMap<String, MutableList<Long>>
    ) {
        val client = Client(c)
        var added = false
        try {
            c.soTimeout = 10000
            c.tcpNoDelay = true
            val out = c.getOutputStream()
            val parts = readLine(c.getInputStream()).split(" ")
            if (parts.size != 2 || parts[0] != "SW2") return
            val ip = c.inetAddress.hostAddress ?: ""
            val now = System.currentTimeMillis()
            val blocked = synchronized(fails) {
                val list = fails.getOrPut(ip) { mutableListOf() }
                list.removeAll { now - it > 60000 }
                list.size >= 5
            }
            if (blocked) {
                out.write("ERR Too many wrong codes, wait 1 minute\n".toByteArray())
                return
            }
            if (parts[1] != code) {
                synchronized(fails) { fails.getOrPut(ip) { mutableListOf() }.add(now) }
                Thread.sleep(1000)
                out.write("ERR Wrong code\n".toByteArray())
                return
            }
            val channels = if (mode == MIC) 1 else 2
            out.write("OK $RATE $channels\n".toByteArray())
            c.soTimeout = 0
            s.clients.add(client)
            added = true
            report("Connected: ${s.clients.size} listening")
            startCapture(s, mode)
            while (s.alive && client.alive) {
                val chunk = client.queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                out.write(chunk)
            }
        } catch (_: Exception) {
        } finally {
            client.alive = false
            runCatching { c.close() }
            if (added) {
                s.clients.remove(client)
                if (s.alive) {
                    report(
                        if (s.clients.isEmpty()) "Waiting for connection..."
                        else "Connected: ${s.clients.size} listening"
                    )
                }
            }
        }
    }

    private fun peak(buf: ByteArray, n: Int): Int {
        var max = 0
        var i = 0
        while (i + 1 < n) {
            val v = Math.abs((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8))
            if (v > max) max = v
            i += 2
        }
        return max
    }

    private fun startCapture(s: Session, mode: String) {
        synchronized(s) {
            if (s.capturing || !s.alive) return
            s.capturing = true
        }
        thread { capture(s, mode) }
    }

    private fun capture(s: Session, mode: String) {
        var record: AudioRecord? = null
        try {
            val channels = if (mode == MIC) 1 else 2
            record = buildRecord(s, mode, channels)
            record.startRecording()
            val size = RATE / 100 * channels * 2
            val buf = ByteArray(size)
            var lastSound = System.currentTimeMillis()
            var lastReport = 0L
            while (s.alive && s.clients.isNotEmpty()) {
                val n = record.read(buf, 0, size)
                if (n < 0) error("Audio capture failed ($n)")
                if (n == 0) continue
                val chunk = buf.copyOf(n)
                s.clients.forEach { it.offer(chunk) }
                val now = System.currentTimeMillis()
                if (peak(buf, n) > 100) lastSound = now
                if (now - lastReport > 1500) {
                    lastReport = now
                    val count = s.clients.size
                    report(
                        if (now - lastSound > 4000)
                            "Connected ($count listening) but NO SOUND is captured. Play something here. " +
                                "If still silent: that app blocks capture, or set the audio output to PCM / Stereo " +
                                "(not Dolby / passthrough)"
                        else "Connected: $count listening, sound OK"
                    )
                }
            }
        } catch (e: Exception) {
            s.failure = "Capture failed: ${e.message}"
            s.close()
        } finally {
            record?.release()
            synchronized(s) { s.capturing = false }
            // a listener may have joined just as capture ended
            if (s.alive && s.clients.isNotEmpty()) startCapture(s, mode)
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildRecord(s: Session, mode: String, channels: Int): AudioRecord {
        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val format = AudioFormat.Builder()
            .setSampleRate(RATE)
            .setChannelMask(mask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val size = RATE / 100 * channels * 2
        val buffer = maxOf(AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT), size * 4)
        val builder = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(buffer)
        if (mode == CAPTURE) {
            if (Build.VERSION.SDK_INT < 29) error("Capturing device sound needs Android 10 or newer")
            val config = AudioPlaybackCaptureConfiguration.Builder(s.projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            builder.setAudioPlaybackCaptureConfig(config)
        } else {
            builder.setAudioSource(MediaRecorder.AudioSource.MIC)
        }
        val record = builder.build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            error("Could not start audio capture (mic busy or not allowed)")
        }
        return record
    }

    override fun onDestroy() {
        val s = session
        session = null
        if (s != null) {
            s.close()
            s.projection?.stop()
            status = "Stopped"
        }
        running = false
        shownCode = ""
        shownAddress = ""
        wakeLock?.release()
        wifiLock?.release()
        multicastLock?.release()
        wakeLock = null
        wifiLock = null
        multicastLock = null
        listener?.invoke()
        super.onDestroy()
    }
}
