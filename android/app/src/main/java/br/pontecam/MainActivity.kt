package br.pontecam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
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
    private lateinit var imagePanel: ImagePanel
    private lateinit var quality: Spinner
    private lateinit var lensRow: LinearLayout
    private lateinit var prefs: SharedPreferences
    private var surfaceReady = false
    private var streamer: Streamer? = null

    // O que o aparelho oferece e o que está escolhido.
    private var profiles = emptyList<Profile>()
    private var profile: Profile? = null
    private var lenses = emptyList<Lens>()
    private var lens: Lens? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getPreferences(MODE_PRIVATE)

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
        fun action(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }
        host = field("IP do PC", prefs.getString("host", "192.168.0.10")!!, InputType.TYPE_CLASS_PHONE, 420)
        camera = field("Câmera nº", prefs.getString("camera", "1")!!, InputType.TYPE_CLASS_NUMBER, 110)
        bitrate = field("Mbps", prefs.getString("bitrate", "50")!!, InputType.TYPE_CLASS_NUMBER, 140)
        latency = field("Buffer SRT (ms)", prefs.getString("latency", "40")!!, InputType.TYPE_CLASS_NUMBER, 140)
        plugin = CheckBox(this).apply {
            text = "Plugin OBS"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("plugin", false)
        }
        button = action("Iniciar") { if (streamer == null) startStreaming() else stopStreaming() }
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }

        image = ImageSettings.load(prefs)
        imagePanel = ImagePanel(this, image) {
            image.save(prefs)
            streamer?.updateImage()
        }.apply { visibility = View.GONE }

        quality = Spinner(this)
        lensRow = LinearLayout(this)

        val connection = LinearLayout(this).apply {
            listOf(host, camera, bitrate, latency, plugin, button).forEach { addView(it) }
        }
        val picture = LinearLayout(this).apply {
            addView(quality)
            addView(lensRow)
            addView(action("Imagem") {
                imagePanel.visibility = if (imagePanel.visibility == View.GONE) View.VISIBLE else View.GONE
            })
            addView(action("Diagnóstico", ::showReport))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
            setBackgroundColor(0x66000000)
            addView(status)
            addView(picture)
            addView(connection)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surfaceView)
            addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(imagePanel, FrameLayout.LayoutParams(820, -1, Gravity.END).apply { bottomMargin = 360 })
        })

        loadDevice()

        val missing = listOf(Manifest.permission.CAMERA, "android.permission.ACCESS_LOCAL_NETWORK")
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    /** Monta as escolhas de qualidade com o que este aparelho aceita. */
    private fun loadDevice() {
        profiles = DeviceCaps.profiles(this)
        if (profiles.isEmpty()) {
            status.text = "Nenhuma combinação de câmera e codificador compatível. Veja o Diagnóstico."
            return
        }
        // Os medidores em tools/ forçam a qualidade com --es qualidade h264-2160p30.
        val wanted = intent.getStringExtra("qualidade") ?: prefs.getString("quality", null)
        selectProfile(profiles.firstOrNull { it.id == wanted } ?: profiles.first())

        quality.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            profiles.map { it.toString() })
        quality.setSelection(profiles.indexOf(profile))
        quality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                val chosen = profiles[position]
                if (chosen == profile) return
                prefs.edit().putString("quality", chosen.id).apply()
                restartAfter { selectProfile(chosen) }
            }
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
    }

    private fun selectProfile(chosen: Profile) {
        profile = chosen
        lenses = DeviceCaps.lenses(this, chosen)
        val wanted = prefs.getString("lens", null)
        lens = lenses.firstOrNull { it.id == wanted } ?: lenses.firstOrNull { it.label == "1x" }
        status.text = chosen.toString()
        showLenses()
        showControls()
    }

    private fun showLenses() {
        lensRow.removeAllViews()
        if (lenses.size < 2) return
        lenses.forEach { option ->
            lensRow.addView(Button(this).apply {
                text = option.label
                minWidth = 0
                alpha = if (option == lens) 1f else 0.5f
                setOnClickListener { selectLens(option) }
            })
        }
    }

    private fun selectLens(chosen: Lens) {
        val previous = lens ?: return
        if (chosen == previous) return
        prefs.edit().putString("lens", chosen.id).apply()
        // Mesma câmera: o zoom muda ao vivo. Outra câmera: é preciso reabrir.
        if (chosen.cameraId == previous.cameraId) {
            lens = chosen
            streamer?.setZoom(chosen)
            showLenses()
        } else {
            restartAfter {
                lens = chosen
                showLenses()
                showControls()
            }
        }
    }

    private fun showControls() {
        val current = profile ?: return
        val caps = DeviceCaps.cameras(this).firstOrNull { it.id == lens?.cameraId } ?: return
        imagePanel.show(caps, current.fps)
    }

    private fun restartAfter(change: () -> Unit) {
        val running = streamer != null
        stopStreaming()
        change()
        // Dá tempo de a câmera fechar antes de abrir de novo.
        if (running) surfaceView.postDelayed({ if (streamer == null) startStreaming() }, 500)
    }

    private fun showReport() {
        val report = DeviceCaps.report(this)
        report.lines().forEach { Log.i("PonteCam", "diagnostico: $it") }
        AlertDialog.Builder(this)
            .setTitle("Diagnóstico do aparelho")
            .setMessage(report)
            .setPositiveButton("Compartilhar") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
                startActivity(Intent.createChooser(send, "Enviar diagnóstico"))
            }
            .setNegativeButton("Fechar", null)
            .show()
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
        val currentProfile = profile ?: return
        val currentLens = lens ?: return
        val mbps = (bitrate.text.toString().toIntOrNull() ?: 50).coerceIn(5, 100)
        val buffer = (latency.text.toString().toIntOrNull() ?: 40).coerceIn(10, 2000)
        // Cada celular usa uma porta: câmera 1 = 9002, câmera 2 = 9003...
        val number = (camera.text.toString().toIntOrNull() ?: 1).coerceIn(1, 8)
        prefs.edit()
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
            currentProfile, currentLens, lenses,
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
