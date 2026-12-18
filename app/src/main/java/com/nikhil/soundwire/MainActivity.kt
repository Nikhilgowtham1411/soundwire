package com.nikhil.soundwire

import android.Manifest
import android.app.Activity
import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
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
    private val isTv by lazy {
        getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }
    private val k by lazy { if (isTv) 1.5f else 1f }
    private lateinit var modeGroup: RadioGroup
    private lateinit var hearMode: RadioButton
    private lateinit var sendMode: RadioButton
    private lateinit var listenPanel: LinearLayout
    private lateinit var hostPanel: LinearLayout
    private lateinit var srcPc: RadioButton
    private lateinit var srcTv: RadioButton
    private lateinit var phoneAudio: RadioButton
    private lateinit var mic: RadioButton
    private lateinit var hostGroup: RadioGroup
    private lateinit var code: EditText
    private lateinit var ip: EditText
    private lateinit var codeView: TextView
    private lateinit var addrView: TextView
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
        fun text(parent: LinearLayout, t: String, size: Float) = TextView(this).apply {
            text = t; textSize = size * k; setPadding(0, pad / 2, 0, pad / 4)
        }.also { parent.addView(it) }
        fun radio(group: RadioGroup, t: String) = RadioButton(this).apply {
            text = t; textSize = 17f * k; id = View.generateViewId()
        }.also { group.addView(it) }

        text(root, if (isTv) "AirSound TV" else "AirSound", 30f).gravity = Gravity.CENTER

        modeGroup = RadioGroup(this)
        hearMode = radio(modeGroup, "Hear on this phone (from PC / TV)")
        sendMode = radio(modeGroup, "Send this phone's sound (to PC)")
        if (!isTv) root.addView(modeGroup)

        // hear on this phone: type the code shown on the PC / TV
        listenPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        text(listenPanel, "Hear sound from", 14f)
        val sourceGroup = RadioGroup(this).also { listenPanel.addView(it) }
        srcPc = radio(sourceGroup, "PC")
        srcTv = radio(sourceGroup, "TV")
        text(listenPanel, "Code shown on that device", 14f)
        code = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            textSize = 30f * k; gravity = Gravity.CENTER; hint = "000000"
        }.also { listenPanel.addView(it) }
        text(listenPanel, "Its IP (optional)", 14f)
        ip = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "leave empty for auto find"
            setText(prefs.getString("ip", ""))
        }.also { listenPanel.addView(it) }
        root.addView(listenPanel)

        // send this phone's / TV's sound: this device shows the code
        hostPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (isTv) {
            text(hostPanel, "Shares the TV sound. Press START, then enter the code on your phone or PC.", 16f)
        } else {
            text(hostPanel, "Send", 14f)
        }
        hostGroup = RadioGroup(this)
        phoneAudio = radio(hostGroup, "Phone audio (music, video, games)")
        mic = radio(hostGroup, "Phone mic")
        if (Build.VERSION.SDK_INT < 29) phoneAudio.isEnabled = false
        if (!isTv) hostPanel.addView(hostGroup)
        codeView = text(hostPanel, "", 44f).apply {
            gravity = Gravity.CENTER; setTextColor(Color.parseColor("#4ADE80"))
        }
        addrView = text(hostPanel, "", 14f).apply { gravity = Gravity.CENTER }
        root.addView(hostPanel)

        button = Button(this).apply { textSize = 18f * k }.also { root.addView(it) }
        status = text(root, "", 16f).apply { gravity = Gravity.CENTER; setTextColor(Color.parseColor("#60A5FA")) }

        hearMode.isChecked = true
        srcPc.isChecked = true
        phoneAudio.isChecked = Build.VERSION.SDK_INT >= 29
        mic.isChecked = Build.VERSION.SDK_INT < 29
        modeGroup.setOnCheckedChangeListener { _, _ -> refresh() }
        button.setOnClickListener {
            if (AudioService.running) stopService(Intent(this, AudioService::class.java)) else connect()
        }
        setContentView(ScrollView(this).apply { addView(root) })
        button.requestFocus()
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

    private fun hosting() = isTv || sendMode.isChecked

    private fun refresh() {
        val running = AudioService.running
        listenPanel.visibility = if (hosting()) View.GONE else View.VISIBLE
        hostPanel.visibility = if (hosting()) View.VISIBLE else View.GONE
        hostGroup.visibility = if (running) View.GONE else View.VISIBLE
        for (i in 0 until modeGroup.childCount) modeGroup.getChildAt(i).isEnabled = !running
        button.text = when {
            running -> "STOP"
            hosting() -> "START"
            else -> "CONNECT"
        }
        val shown = AudioService.shownCode
        if (running && hosting() && shown.length == 6) {
            val what = if (isTv) "Enter this code on your phone or PC" else "Enter this code on the PC"
            codeView.text = "${shown.substring(0, 3)} ${shown.substring(3)}"
            addrView.text = "$what\n(IP if needed: ${AudioService.shownAddress})"
        } else {
            codeView.text = ""
            addrView.text = ""
        }
        status.text = AudioService.status
    }

    private fun mode() = when {
        !hosting() -> AudioService.LISTEN
        isTv || phoneAudio.isChecked -> AudioService.CAPTURE
        else -> AudioService.MIC
    }

    private fun connect() {
        if (mode() == AudioService.LISTEN && code.text.length != 6) {
            status.text = "Enter the 6 digit code"
            return
        }
        getPreferences(MODE_PRIVATE).edit().putString("ip", ip.text.toString().trim()).apply()
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && !isTv) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (mode() != AudioService.LISTEN) wanted += Manifest.permission.RECORD_AUDIO
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1) else proceed()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        if (mode() != AudioService.LISTEN &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            status.text = "Audio permission is needed to share sound"
            return
        }
        proceed()
    }

    private fun proceed() {
        if (mode() == AudioService.CAPTURE) {
            try {
                val manager = getSystemService(MediaProjectionManager::class.java)
                startActivityForResult(manager.createScreenCaptureIntent(), 2)
            } catch (e: ActivityNotFoundException) {
                status.text = "This device does not allow audio capture"
            }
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
            .putExtra("source", if (srcTv.isChecked) "TV" else "PC")
            .putExtra("type", if (isTv) "TV" else "PHONE")
            .putExtra("projection", projection)
        startForegroundService(intent)
    }
}
