package com.nikhil.soundwire

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private lateinit var code: EditText
    private lateinit var ip: EditText
    private lateinit var pcToPhone: RadioButton
    private lateinit var phoneToPc: RadioButton
    private lateinit var sources: RadioGroup
    private lateinit var phoneAudio: RadioButton
    private lateinit var mic: RadioButton
    private lateinit var button: Button
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getPreferences(MODE_PRIVATE)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun text(t: String, size: Float) = TextView(this).apply {
            text = t; textSize = size; setPadding(0, pad / 2, 0, pad / 4)
        }.also { root.addView(it) }
        fun radio(group: RadioGroup, t: String) = RadioButton(this).apply {
            text = t; textSize = 17f; id = View.generateViewId()
        }.also { group.addView(it) }

        text("SoundWire", 30f).gravity = Gravity.CENTER
        text("Code shown on PC", 14f)
        code = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            textSize = 30f; gravity = Gravity.CENTER; hint = "000000"
        }.also { root.addView(it) }
        text("PC IP (optional)", 14f)
        ip = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "leave empty for auto find"
            setText(prefs.getString("ip", ""))
        }.also { root.addView(it) }

        text("Direction", 14f)
        val direction = RadioGroup(this).also { root.addView(it) }
        pcToPhone = radio(direction, "PC sound → hear on Mobile")
        phoneToPc = radio(direction, "Mobile sound → hear on PC")

        sources = RadioGroup(this).apply { setPadding(pad, 0, 0, 0) }.also { root.addView(it) }
        phoneAudio = radio(sources, "Phone audio (music, video, games)")
        mic = radio(sources, "Phone mic")
        if (Build.VERSION.SDK_INT < 29) phoneAudio.isEnabled = false

        direction.setOnCheckedChangeListener { _, _ ->
            sources.visibility = if (phoneToPc.isChecked) View.VISIBLE else View.GONE
        }
        direction.check(pcToPhone.id)
        sources.visibility = View.GONE
        sources.check(if (Build.VERSION.SDK_INT < 29) mic.id else phoneAudio.id)

        button = Button(this).apply { textSize = 18f }.also { root.addView(it) }
        button.setOnClickListener {
            if (AudioService.running) stopService(Intent(this, AudioService::class.java)) else connect()
        }
        status = text("", 16f).apply { gravity = Gravity.CENTER; setTextColor(Color.parseColor("#60A5FA")) }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        AudioService.listener = { runOnUiThread { refresh() } }
        refresh()
    }

    override fun onPause() {
        AudioService.listener = null
        super.onPause()
    }

    private fun refresh() {
        button.text = if (AudioService.running) "STOP" else "CONNECT"
        status.text = AudioService.status
    }

    private fun mode() = when {
        pcToPhone.isChecked -> AudioService.PLAY
        mic.isChecked -> AudioService.MIC
        else -> AudioService.CAPTURE
    }

    private fun connect() {
        if (code.text.length != 6) {
            status.text = "Enter the 6 digit code"
            return
        }
        getPreferences(MODE_PRIVATE).edit().putString("ip", ip.text.toString().trim()).apply()
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (mode() != AudioService.PLAY) wanted += Manifest.permission.RECORD_AUDIO
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1) else proceed()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        if (mode() != AudioService.PLAY &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            status.text = "Audio permission is needed to send phone sound"
            return
        }
        proceed()
    }

    private fun proceed() {
        if (mode() == AudioService.CAPTURE) {
            val manager = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(manager.createScreenCaptureIntent(), 2)
        } else {
            start(null)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != 2) return
        if (resultCode == RESULT_OK && data != null) start(data)
        else status.text = "Permission denied"
    }

    private fun start(projection: Intent?) {
        val intent = Intent(this, AudioService::class.java)
            .putExtra("mode", mode())
            .putExtra("code", code.text.toString())
            .putExtra("ip", ip.text.toString().trim())
            .putExtra("projection", projection)
        startForegroundService(intent)
    }
}
