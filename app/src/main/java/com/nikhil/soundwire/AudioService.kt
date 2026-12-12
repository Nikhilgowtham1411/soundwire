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
import java.io.InputStream
import java.net.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AudioService : Service() {
    companion object {
        const val PLAY = "play"
        const val CAPTURE = "capture"
        const val MIC = "mic"
        private const val DISCOVERY_PORT = 50505
        private const val STREAM_PORT = 50506

        @Volatile var running = false
        @Volatile var status = ""
        @Volatile var listener: (() -> Unit)? = null
    }

    private class Session {
        @Volatile var alive = true
        @Volatile var socket: Socket? = null
        @Volatile var projection: MediaProjection? = null
        fun close() {
            alive = false
            runCatching { socket?.close() }
        }
    }

    private var session: Session? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val mode = intent.getStringExtra("mode") ?: PLAY
        val code = intent.getStringExtra("code") ?: ""
        val ip = intent.getStringExtra("ip") ?: ""
        session?.close()
        val s = Session()
        session = s
        running = true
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
            report("Failed: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        acquireLocks()
        report("Searching for PC...")
        thread { run(s, mode, code, ip) }
        return START_NOT_STICKY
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
            .setContentTitle("SoundWire is running")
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
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "soundwire:wifi").apply { acquire() }
    }

    private fun report(text: String) {
        status = text
        listener?.invoke()
    }

    private fun run(s: Session, mode: String, code: String, ip: String) {
        var message = "Disconnected"
        try {
            val hosts = if (ip.isNotEmpty()) listOf(ip) else discover()
            if (hosts.isEmpty()) error("PC not found. Same Wi-Fi? Or type the PC IP")
            val channels = if (mode == MIC) 1 else 2
            val hello = "SW1 $code ${if (mode == PLAY) "PLAY" else "SEND"} 48000 $channels\n"
            var reply = ""
            for (host in hosts) {
                if (!s.alive) return
                val socket = Socket()
                s.socket = socket
                try {
                    socket.connect(InetSocketAddress(host, STREAM_PORT), 4000)
                    socket.tcpNoDelay = true
                    socket.soTimeout = 8000
                    socket.getOutputStream().write(hello.toByteArray())
                    reply = readLine(socket.getInputStream())
                } catch (e: Exception) {
                    reply = "ERR Cannot reach PC at $host. Check Windows firewall"
                }
                if (reply.startsWith("OK ")) break
                socket.close()
            }
            if (!reply.startsWith("OK ")) error(reply.removePrefix("ERR ").ifEmpty { "PC did not answer" })
            val parts = reply.split(" ")
            val socket = s.socket!!
            if (mode == PLAY) {
                report("Connected: PC sound is playing here")
                play(s, socket.getInputStream(), parts[1].toInt(), parts[2].toInt())
            } else {
                report("Connected: sending to PC")
                send(s, socket, mode, channels)
            }
        } catch (e: Exception) {
            message = e.message ?: "Disconnected"
        } finally {
            s.close()
            s.projection?.stop()
            // a newer session may have replaced this one
            if (session === s) {
                report(message)
                stopSelf()
            }
        }
    }

    private fun discover(): List<String> {
        val found = linkedSetOf<String>()
        DatagramSocket().use { udp ->
            udp.broadcast = true
            udp.soTimeout = 500
            val targets = mutableListOf(InetAddress.getByName("255.255.255.255"))
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { nic ->
                nic.interfaceAddresses.forEach { a -> a.broadcast?.let { targets += it } }
            }
            val hello = "SWFIND".toByteArray()
            repeat(3) {
                targets.forEach { t ->
                    runCatching { udp.send(DatagramPacket(hello, hello.size, t, DISCOVERY_PORT)) }
                }
                try {
                    while (true) {
                        val packet = DatagramPacket(ByteArray(64), 64)
                        udp.receive(packet)
                        if (String(packet.data, 0, packet.length) == "SWHERE") {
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

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 200) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        return line.toString().trim()
    }

    private fun play(s: Session, input: InputStream, rate: Int, channels: Int) {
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
            .setBufferSizeInBytes(maxOf(min, size * 4))
            .build()
        // small queue: old audio is dropped so delay does not keep growing
        val queue = ArrayBlockingQueue<ByteArray>(20)
        val player = thread {
            while (s.alive) {
                val chunk = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                track.write(chunk, 0, chunk.size)
            }
        }
        try {
            track.play()
            while (s.alive) {
                val chunk = ByteArray(size)
                var read = 0
                while (read < size) {
                    val n = input.read(chunk, read, size - read)
                    if (n < 0) return
                    read += n
                }
                while (!queue.offer(chunk)) queue.poll()
            }
        } finally {
            s.alive = false
            player.join(1000)
            track.release()
        }
    }

    @SuppressLint("MissingPermission")
    private fun send(s: Session, socket: Socket, mode: String, channels: Int) {
        val rate = 48000
        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setChannelMask(mask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val size = rate / 100 * channels * 2
        val buffer = maxOf(AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT), size * 4)
        val record = if (mode == CAPTURE && Build.VERSION.SDK_INT >= 29) {
            val config = AudioPlaybackCaptureConfiguration.Builder(s.projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(buffer)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } else {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format)
                .setBufferSizeInBytes(buffer)
                .build()
        }
        try {
            record.startRecording()
            val output = socket.getOutputStream()
            val chunk = ByteArray(size)
            while (s.alive) {
                val n = record.read(chunk, 0, size)
                if (n < 0) error("Audio capture failed")
                output.write(chunk, 0, n)
            }
        } finally {
            record.release()
        }
    }

    override fun onDestroy() {
        session?.close()
        session = null
        running = false
        if (status.startsWith("Connected") || status.startsWith("Searching")) status = "Stopped"
        wakeLock?.release()
        wifiLock?.release()
        wakeLock = null
        wifiLock = null
        listener?.invoke()
        super.onDestroy()
    }
}
