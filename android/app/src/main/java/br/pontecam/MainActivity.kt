package br.pontecam

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView
    private lateinit var host: EditText
    private lateinit var bitrate: EditText
    private lateinit var latency: EditText
    private lateinit var button: Button
    private lateinit var plugin: CheckBox
    private lateinit var status: TextView
    private lateinit var camera: EditText
    private lateinit var image: ImageSettings
    private var surfaceReady = false
    private var streamer: Streamer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getPreferences(MODE_PRIVATE)

        surfaceView = SurfaceView(this).apply {
            holder.setFixedSize(1920, 1080)
            holder.addCallback(this@MainActivity)
        }

        fun field(hintText: String, value: String, type: Int, width: Int) = EditText(this).apply {
            hint = hintText
            setText(value)
            inputType = type
            minWidth = width
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
        }
        host = field("IP do PC", prefs.getString("host", "192.168.0.10")!!, InputType.TYPE_CLASS_PHONE, 420)
        bitrate = field("Mbps", prefs.getString("bitrate", "50")!!, InputType.TYPE_CLASS_NUMBER, 140)
        latency = field("Buffer SRT (ms)", prefs.getString("latency", "40")!!, InputType.TYPE_CLASS_NUMBER, 140)
        plugin = CheckBox(this).apply {
            text = "Plugin OBS"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("plugin", false)
        }
        button = Button(this).apply {
            text = "Iniciar"
            setOnClickListener { if (streamer == null) startStreaming() else stopStreaming() }
        }
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            text = "4K30 HEVC"
        }

        camera = field("Câmera nº", prefs.getString("camera", "1")!!, InputType.TYPE_CLASS_NUMBER, 110)
        image = ImageSettings.load(prefs)
        val imagePanel = ImagePanel(this, image) {
            image.save(prefs)
            streamer?.updateImage()
        }.apply { visibility = View.GONE }
        val imageButton = Button(this).apply {
            text = "Imagem"
            setOnClickListener {
                imagePanel.visibility = if (imagePanel.visibility == View.GONE) View.VISIBLE else View.GONE
            }
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf(host, camera, bitrate, latency, plugin, button, imageButton).forEach { addView(it) }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
            setBackgroundColor(0x66000000)
            addView(status)
            addView(controls)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surfaceView)
            addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(imagePanel, FrameLayout.LayoutParams(820, -1, Gravity.END).apply { bottomMargin = 240 })
        })

        val missing = listOf(Manifest.permission.CAMERA, "android.permission.ACCESS_LOCAL_NETWORK")
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    private fun startStreaming() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Libere a permissão da câmera"
            return
        }
        val address = host.text.toString().trim()
        if (address.isEmpty() || !surfaceReady) {
            status.text = "Informe o IP do PC"
            return
        }
        val mbps = (bitrate.text.toString().toIntOrNull() ?: 50).coerceIn(5, 100)
        val buffer = (latency.text.toString().toIntOrNull() ?: 40).coerceIn(10, 2000)
        // Cada celular usa uma porta: câmera 1 = 9002, câmera 2 = 9003...
        val number = (camera.text.toString().toIntOrNull() ?: 1).coerceIn(1, 8)
        getPreferences(MODE_PRIVATE).edit()
            .putString("camera", number.toString())
            .putString("host", address)
            .putString("bitrate", mbps.toString())
            .putString("latency", buffer.toString())
            .putBoolean("plugin", plugin.isChecked)
            .apply()

        streamer = Streamer(this, surfaceView.holder.surface, address, 9000, mbps * 1_000_000,
            buffer,
            // Os medidores em tools/ forçam o modo com --ez plugin.
            intent.getBooleanExtra("plugin", plugin.isChecked),
            9001 + number,
            image,
        ) { message ->
            runOnUiThread { status.text = message }
        }.also { it.start() }
        button.text = "Parar"
    }

    private fun stopStreaming() {
        streamer?.stop()
        streamer = null
        button.text = "Iniciar"
    }

    override fun onStop() {
        super.onStop()
        stopStreaming()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stopStreaming()
    }
}
