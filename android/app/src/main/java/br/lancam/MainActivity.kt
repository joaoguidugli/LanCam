package br.lancam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.text.style.ForegroundColorSpan
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.util.Locale

class MainActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView

    private val scanner by lazy { QrScanner(surfaceView) }
    private lateinit var framing: FramingOverlay
    private lateinit var status: TextView
    private lateinit var startButton: TextView
    private lateinit var imageButton: TextView
    private lateinit var settingsButton: TextView
    private lateinit var gridButton: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var leftBar: LinearLayout
    private lateinit var rightBar: LinearLayout
    private lateinit var imagePanel: ImagePanel
    private lateinit var settingsPanel: ScrollView
    private lateinit var blackout: TextView
    private lateinit var deviceInfo: TextView
    private lateinit var tally: View

    private lateinit var host: EditText

    private lateinit var pairing: EditText
    private lateinit var camera: EditText
    private lateinit var bitrate: EditText
    private lateinit var latency: EditText
    private var pluginMode = false
    private lateinit var resolution: Spinner
    private lateinit var codec: Spinner

    private lateinit var image: ImageSettings
    private lateinit var prefs: SharedPreferences
    private var surfaceReady = false
    private var streamer: Streamer? = null     // câmera aberta (prévia e envio)
    private var live = false
    private var standbyLink: Link? = null      // ligação em espera, sem transmitir
    private var standbyStatus: String? = null
    private var autoStartPending = false
    private var recording = false
    private lateinit var recordButton: TextView
    private lateinit var recordInfo: TextView
    @Volatile private var publishedControls = "[]"
    private lateinit var audioSlot: FrameLayout
    private lateinit var latencySlot: LinearLayout

    // O que o aparelho oferece e o que está escolhido.
    private var profiles = emptyList<Profile>()
    private var profile: Profile? = null
    private var lenses = emptyList<Lens>()
    private var lens: Lens? = null

    private var controlsHidden = false
    private var swallowGesture = false
    private var noteUntil = 0L
    private lateinit var scanCard: TextView
    private var sessions = 0
    private val hideControls = Runnable { setControlsHidden(true) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getPreferences(MODE_PRIVATE)
        // Antes de tudo: assim uma falha na própria abertura também fica registrada.
        AppLog.init(this, prefs.getBoolean("log", false))?.let {
            Toast.makeText(this, "O app fechou sozinho. Registro em Downloads/LanCam/$it", Toast.LENGTH_LONG).show()
        }
        image = ImageSettings.load(prefs)
        setContentView(buildScreen())
        loadDevice()

        val missing = listOf(Manifest.permission.CAMERA, "android.permission.ACCESS_LOCAL_NETWORK")
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    private fun buildScreen(): View {
        surfaceView = SurfaceView(this).apply {
            holder.setFixedSize(1920, 1080)
            holder.addCallback(this@MainActivity)
        }
        framing = FramingOverlay(this, ::tapPreview, ::releaseFocus).apply { grid = prefs.getBoolean("grid", false) }
        val stage = StageLayout(this).apply {
            addView(surfaceView)
            addView(framing)
        }

        status = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
        }
        lensRow = LinearLayout(this)
        deviceInfo = TextView(this).apply {
            textSize = 12f
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
        }
        // Andamento da leitura do QR, grande o bastante para ver de braço esticado.
        scanCard = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            background = Ui.rounded(context, Ui.PANEL)
            val pad = Ui.dp(context, 16)
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
            setOnClickListener { cancelScan() }
        }
        // Moldura do tally: só na tela, nunca no vídeo. Não recebe toques.
        tally = View(this).apply { visibility = View.GONE }

        gridButton = Ui.tile(this, R.drawable.ic_grid, "Grade") {
            framing.grid = !framing.grid
            prefs.edit().putBoolean("grid", framing.grid).apply()
            Ui.setSelected(gridButton, framing.grid)
        }
        Ui.setSelected(gridButton, framing.grid)
        val darkButton = Ui.tile(this, R.drawable.ic_dark, "Tela preta") { setBlackout(true) }
        startButton = Ui.tile(this, R.drawable.ic_play, "Iniciar") {
            if (live) stopLive() else goLive()
        }
        recordButton = Ui.tile(this, R.drawable.ic_record, "Gravar") {
            if (recording) stopRecording() else startRecording(askAudio = true)
        }
        recordInfo = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            visibility = View.GONE
        }
        imageButton = Ui.tile(this, R.drawable.ic_tune, "Imagem") { togglePanel(imagePanel) }
        settingsButton = Ui.tile(this, R.drawable.ic_settings, "Ajustes") { togglePanel(settingsPanel) }
        leftBar = column(gridButton, darkButton)
        rightBar = column(startButton, recordButton, imageButton, settingsButton)

        imagePanel = ImagePanel(this, image) {
            applyImageChange()
        }.apply { visibility = View.GONE }
        settingsPanel = buildSettings().apply { visibility = View.GONE }
        blackout = buildBlackout()

        val edge = Ui.dp(this, 10)
        fun place(width: Int, height: Int, gravity: Int, left: Int = 0, right: Int = 0) =
            FrameLayout.LayoutParams(width, height, gravity).apply { setMargins(left, edge, right, edge) }

        val bar = Ui.dp(this, 68) + 2 * edge
        return FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(stage, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(status, place(-2, -2, Gravity.TOP or Gravity.START, left = bar))
            addView(deviceInfo, place(-2, -2, Gravity.TOP or Gravity.END, right = bar))
            addView(recordInfo, place(-2, -2, Gravity.BOTTOM or Gravity.START, left = bar))
            addView(lensRow, place(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            addView(leftBar, place(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START, left = edge))
            addView(rightBar, place(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END, right = edge))
            val panelWidth = Ui.dp(context, 300)
            addView(imagePanel, place(panelWidth, -1, Gravity.END, right = bar))
            addView(settingsPanel, place(panelWidth, -1, Gravity.END, right = bar))
            addView(scanCard, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = Ui.dp(context, 64) })
            addView(blackout, FrameLayout.LayoutParams(-1, -1))
            addView(tally, FrameLayout.LayoutParams(-1, -1)) // por cima até da tela preta
        }
    }

    private fun applyImageChange() {
        image.save(prefs)
        if (image.manualFocus) framing.focus = null
        streamer?.updateImage()
        publishControls()
    }

    /** Os controles do celular e os do painel do OBS são esta mesma lista. */
    private fun controls(): List<Control> {
        val current = profile ?: return emptyList()
        val caps = currentCaps() ?: return emptyList()
        return buildList {
            add(Control.Section("Câmera"))
            // No painel do OBS vira o botão de iniciar e parar.
            add(Control.Toggle("live", "Transmitir", live) {
                if (it != live) { if (it) goLive() else stopLive() }
            })
            if (lenses.size > 1) {
                add(Control.Choice("lens", "Lente", lenses.mapIndexed { index, it -> it.label to index },
                    lenses.indexOf(lens)) { selectLens(lenses[it]) })
            }
            add(Control.Toggle("blackout", "Tela preta no celular", blackout.visibility == View.VISIBLE, ::setBlackout))
            if (caps.offersLowLatency(current.fps)) {
                add(Control.Toggle("lowLatency", "Baixo atraso (muda a imagem)", lowLatencyWanted, ::setLowLatency))
            }
            add(Control.Toggle("record", "Gravar no celular", recording) {
                // Comando de longe não abre pedido de permissão na tela: sem microfone, grava só a imagem.
                if (it) startRecording(askAudio = false) else stopRecording()
            })
            addAll(imageControls(image, caps, current.fps))
            add(Control.Section("Áudio"))
            // A permissão só se concede na tela do celular.
            if (hasAudioPermission) add(Control.Toggle("audio", "Enviar áudio ao OBS", audioWanted, ::setAudio))
            else add(Control.Note("Para enviar áudio, ligue-o uma vez no celular."))
        }
    }

    /** Cópia em texto, feita na thread da tela, para o envio ler quando quiser. */
    private fun publishControls() {
        publishedControls = controls().toJson().toString()
    }

    /** Comando vindo do painel do OBS. */
    private fun remoteCommand(text: String) {
        val command = runCatching { JSONObject(text) }.getOrNull() ?: return
        AppLog.i("comando do PC: $text")
        val changed = controls().applyCommand(command)
        if (!changed) return AppLog.w("comando recusado: $text")
        // Transmissão, lente, baixo atraso, tela preta, gravação e áudio já se resolvem sozinhos; o resto é imagem.
        if (command.optString("id") !in listOf("live", "lens", "lowLatency", "blackout", "record", "audio")) {
            applyImageChange()
            showControls()
        } else {
            publishControls()
        }
    }

    /** Padrão de estúdio: vermelho no programa, verde só na prévia. */
    private fun showTally(state: Int) {
        val color = when (state) {
            DirectSender.TALLY_PROGRAM -> Ui.TALLY_PROGRAM
            DirectSender.TALLY_PREVIEW -> Ui.TALLY_PREVIEW
            else -> {
                tally.visibility = View.GONE
                return
            }
        }
        tally.background = GradientDrawable().apply {
            cornerRadius = Ui.dp(this@MainActivity, 22).toFloat()
            setStroke(Ui.dp(this@MainActivity, 6), color)
        }
        tally.visibility = View.VISIBLE
    }

    private var deviceReads = 0
    private var wasHeating = false

    private val updateDeviceInfo = object : Runnable {
        override fun run() {
            val state = DeviceState.read(this@MainActivity)
            deviceInfo.text = state.label()
            deviceInfo.setTextColor(if (state.heating || state.lowBattery) Ui.WARNING else Color.WHITE)
            // No registro: a cada minuto e quando começa ou para de aquecer.
            if (deviceReads++ % 12 == 0 || state.heating != wasHeating) AppLog.i("aparelho: ${state.json()}")
            wasHeating = state.heating
            deviceInfo.postDelayed(this, 5000)
        }
    }

    private fun column(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        views.forEach { view ->
            addView(view, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(context, 10) })
        }
    }

    /** Conexão, qualidade e diagnóstico: o que se ajusta antes de entrar no ar. */
    private fun buildSettings(): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = Ui.dp(context, 14)
            setPadding(pad, 0, pad, pad)
        }
        fun field(title: String, key: String, fallback: String, type: Int) = EditText(this).apply {
            setText(prefs.getString(key, fallback))
            inputType = type
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
            setTextColor(Color.WHITE)
            content.addView(Ui.caption(context, title))
            content.addView(this)
        }

        content.addView(Ui.caption(this, "Resolução e quadros"))
        resolution = Spinner(this)
        content.addView(resolution)
        content.addView(Ui.caption(this, "Codec"))
        codec = Spinner(this)
        content.addView(codec)
        latencySlot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(latencySlot)
        content.addView(Ui.caption(this,
            if (DeviceCaps.hasHardwareAv1()) "AV1: o app ainda não envia." else "AV1: este aparelho não codifica."))
        pluginMode = prefs.getBoolean("plugin", false)
        content.addView(Ui.caption(this, "Envio"))
        // Cada modo mostra só os campos que usa.
        val pluginOnly = mutableListOf<View>()
        val srtOnly = mutableListOf<View>()
        fun showModeFields() {
            pluginOnly.forEach { it.visibility = if (pluginMode) View.VISIBLE else View.GONE }
            srtOnly.forEach { it.visibility = if (pluginMode) View.GONE else View.VISIBLE }
        }
        content.addView(Ui.pillToggle(this, listOf("Plugin OBS", "SRT"), if (pluginMode) 0 else 1) {
            pluginMode = it == 0
            prefs.edit().putBoolean("plugin", pluginMode).apply()
            showModeFields()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 6) })
        host = field("IP do PC", "host", "", InputType.TYPE_CLASS_PHONE)
        host.hint = "ex.: 192.168.0.10"
        // Vazio vale o padrão, que aparece apagado no campo.
        bitrate = field("Bitrate (Mbps)", "bitrateMbps", "", InputType.TYPE_CLASS_NUMBER)
        bitrate.hint = "$DEFAULT_MBPS (padrão)"
        listOf(host, bitrate).forEach { it.setHintTextColor(Ui.HINT) }
        var first = content.childCount
        content.addView(Ui.tile(this, R.drawable.ic_qr, "Ler QR do OBS", ::scanPairing),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 14) })
        pairing = field("Código de pareamento (Propriedades da fonte no OBS)", "pairing", "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        pairing.hint = "XXXX-XXXX-XXXX"
        pairing.setHintTextColor(Ui.HINT)
        camera = field("Câmera nº (várias câmeras)", "camera", "1", InputType.TYPE_CLASS_NUMBER)
        for (i in first until content.childCount) pluginOnly.add(content.getChildAt(i))
        first = content.childCount
        content.addView(Ui.caption(this, "Enviar áudio do celular ao OBS"))
        audioSlot = FrameLayout(this)
        content.addView(audioSlot, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 6) })
        showAudioChoice()
        for (i in first until content.childCount) pluginOnly.add(content.getChildAt(i))
        first = content.childCount
        latency = field("Buffer SRT (ms)", "latency", "40", InputType.TYPE_CLASS_NUMBER)
        for (i in first until content.childCount) srtOnly.add(content.getChildAt(i))
        showModeFields()
        content.addView(Ui.caption(this, "Iniciar sozinho ao abrir o app"))
        content.addView(Ui.pillToggle(this, listOf("Desligado", "Ligado"), if (prefs.getBoolean("autoStart", false)) 1 else 0) {
            prefs.edit().putBoolean("autoStart", it == 1).apply()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 6) })
        content.addView(Ui.tile(this, R.drawable.ic_info, "Diagnóstico", ::showReport),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 14) })
        content.addView(Ui.caption(this, "Registro de problemas"))
        content.addView(Ui.pillToggle(this, listOf("Desligado", "Ligado"), if (AppLog.enabled) 1 else 0) {
            prefs.edit().putBoolean("log", it == 1).apply()
            AppLog.setEnabled(this, it == 1)
            AppLog.i("registro ligado: $profile, lente ${lens?.label}, $image")
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 6) })
        content.addView(Ui.caption(this, "Sem imagem nem áudio. Inclui modelo, ajustes e IP do PC."))
        content.addView(Ui.tile(this, R.drawable.ic_log, "Compartilhar registro", ::shareLog),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8) })

        return ScrollView(this).apply {
            background = Ui.rounded(context, Ui.PANEL)
            addView(content)
        }
    }

    private val lowLatencyWanted get() = prefs.getBoolean("lowLatency", false)

    /** Só aparece nas câmeras que têm o modo. */
    private fun showLatencyChoice() {
        latencySlot.removeAllViews()
        val fps = profile?.fps ?: return
        if (currentCaps()?.offersLowLatency(fps) != true) return
        latencySlot.addView(Ui.caption(this, "Baixo atraso"))
        latencySlot.addView(Ui.pillToggle(this, listOf("Desligado", "Ligado"), if (lowLatencyWanted) 1 else 0) {
            setLowLatency(it == 1)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 6) })
        latencySlot.addView(Ui.caption(this, "Responde mais rápido, com mais contraste e menos detalhe fino."))
    }

    /** Vale já: a câmera é reaberta e, se estava gravando, começa um arquivo novo. */
    private fun setLowLatency(on: Boolean) {
        if (on == lowLatencyWanted) return
        prefs.edit().putBoolean("lowLatency", on).apply()
        reopenAfter { showControls() }
        // Depois que o botão terminar de tratar o toque.
        surfaceView.post { showLatencyChoice() }
    }

    private val hasAudioPermission
        get() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private val audioWanted get() = prefs.getBoolean("audio", false) && hasAudioPermission

    private fun showAudioChoice() {
        audioSlot.removeAllViews()
        audioSlot.addView(Ui.pillToggle(this, listOf("Desligado", "Ligado"), if (audioWanted) 1 else 0) {
            if (it == 1 && !hasAudioPermission) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_REQUEST)
            else setAudio(it == 1)
        })
    }

    /** Vale na hora, inclusive no ar. */
    private fun setAudio(on: Boolean) {
        prefs.edit().putBoolean("audio", on).apply()
        streamer?.setAudio(on)
        showAudioChoice()
        publishControls()
    }

    /** Cobre a prévia e baixa o brilho; o envio continua. Dois toques para voltar. */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildBlackout() = TextView(this).apply {
        setBackgroundColor(Color.BLACK)
        setTextColor(0xFF6B6E75.toInt())
        gravity = Gravity.CENTER
        visibility = View.GONE
        val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                showBlackoutHint()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                setBlackout(false)
                return true
            }
        })
        setOnTouchListener { _, event -> gestures.onTouchEvent(event) }
    }

    private val clearHint = Runnable { blackout.text = "" }

    private fun showBlackoutHint() {
        blackout.text = "Toque duas vezes para voltar"
        blackout.removeCallbacks(clearHint)
        blackout.postDelayed(clearHint, 2500)
    }

    private fun setBlackout(on: Boolean) {
        blackout.visibility = if (on) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (on) showBlackoutHint()
        publishControls()
    }

    /** Lê o QR do painel do OBS: preenche IP, número da câmera e código de uma vez. */
    private fun scanPairing() {
        if (live) return showNote("Pare a transmissão para parear")
        if (streamer == null) return showNote("Libere a permissão da câmera")
        if (panelOpen) togglePanel(settingsPanel)
        showScanCard("Procurando o QR…\nAponte para o painel do OBS  ·  toque aqui para cancelar")
        AppLog.i("QR: procurando")
        scanner.start(
            onFound = ::pairWith,
            onOther = { showScanCard("Este QR não é do LanCam\nUse o do painel do OBS  ·  toque para cancelar", Ui.WARNING) },
            onTimeout = { showScanCard("Não achei o QR\nTente de novo em Ajustes", Ui.WARNING, 5000) },
        )
    }

    private fun pairWith(info: PairingInfo) {
        val pc = info.host()
        AppLog.i("QR lido: câmera ${info.camera}, PC $pc")
        scanCard.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        host.setText(pc)
        camera.setText(info.camera.toString())
        pairing.setText(info.code.chunked(4).joinToString("-"))
        showScanCard("✓ QR lido\nCâmera ${info.camera}  ·  PC $pc\nConectando ao OBS…")
        standbyLink = null   // reconecta mesmo que nada tenha mudado
        updateStandby()
        confirmPairing(info.camera, pc, SystemClock.uptimeMillis() + 8000)
    }

    /** Só diz "pareado" depois que o OBS respondeu. */
    private fun confirmPairing(number: Int, pc: String, until: Long) {
        scanStep = Runnable {
            val state = standbyStatus
            when {
                state?.startsWith("Conectado") == true ->
                    showScanCard("✓ Pareado com o OBS\nCâmera $number  ·  PC $pc", forMs = 4000)
                SystemClock.uptimeMillis() < until -> confirmPairing(number, pc, until)
                else -> showScanCard("QR lido, mas o OBS não respondeu\n${state.orEmpty()}", Ui.WARNING, 6000)
            }
        }.also { scanCard.postDelayed(it, 300) }
    }

    private var scanStep: Runnable? = null
    private val hideScanCard = Runnable { scanCard.visibility = View.GONE }

    private fun showScanCard(text: String, color: Int = Color.WHITE, forMs: Long = 0) {
        scanCard.removeCallbacks(hideScanCard)
        scanCard.text = text
        scanCard.setTextColor(color)
        scanCard.visibility = View.VISIBLE
        if (forMs > 0) scanCard.postDelayed(hideScanCard, forMs)
    }

    private fun cancelScan() {
        scanner.stop()
        scanStep?.let(scanCard::removeCallbacks)
        scanCard.removeCallbacks(hideScanCard)
        scanCard.visibility = View.GONE
    }
    private fun togglePanel(panel: View) {
        // Abrir um painel desiste da leitura do QR.
        cancelScan()
        val settingsWereOpen = settingsPanel.visibility == View.VISIBLE
        val open = panel.visibility != View.VISIBLE
        imagePanel.visibility = View.GONE
        settingsPanel.visibility = View.GONE
        if (open) panel.visibility = View.VISIBLE
        Ui.setSelected(imageButton, imagePanel.visibility == View.VISIBLE)
        Ui.setSelected(settingsButton, settingsPanel.visibility == View.VISIBLE)
        scheduleHide()
        // IP, modo ou número da câmera podem ter mudado.
        if (settingsWereOpen && settingsPanel.visibility != View.VISIBLE) updateStandby()
    }

    private val panelOpen get() = imagePanel.visibility == View.VISIBLE || settingsPanel.visibility == View.VISIBLE

    /** Durante o envio, os botões somem depois de alguns segundos sem toque. */
    private fun scheduleHide() {
        val view = surfaceView
        view.removeCallbacks(hideControls)
        if ((live || recording) && !panelOpen) view.postDelayed(hideControls, 6000)
    }

    private fun setControlsHidden(hidden: Boolean) {
        controlsHidden = hidden
        val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        listOf(leftBar, rightBar, lensRow).forEach { it.visibility = visibility }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Com os botões escondidos, o primeiro toque só os traz de volta: não pode apertar um
            // "Parar" invisível nem mexer no foco. A tela preta trata os próprios toques.
            swallowGesture = controlsHidden && blackout.visibility != View.VISIBLE
            if (controlsHidden) setControlsHidden(false)
            scheduleHide()
        }
        return swallowGesture || super.dispatchTouchEvent(event)
    }

    private fun tapPreview(x: Float, y: Float) {
        if (panelOpen) return togglePanel(if (imagePanel.visibility == View.VISIBLE) imagePanel else settingsPanel)
        val current = streamer ?: return
        val caps = currentCaps() ?: return
        if (!caps.canTapFocus) return
        if (image.manualFocus) {
            showNote("Foco manual ligado: mude em Imagem para focar com o toque")
            return
        }
        // A imagem pode estar girada ou espelhada em relação ao sensor.
        val degrees = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val front = !caps.isBack
        val turn = (caps.sensorOrientation + (if (front) degrees else -degrees) + 360) % 360
        var sensorX = if (front) 1 - x else x
        var sensorY = y
        if (turn == 180) {
            sensorX = 1 - sensorX
            sensorY = 1 - sensorY
        }
        framing.focus = x to y
        current.focusAt(sensorX, sensorY)
    }

    private fun releaseFocus() {
        if (framing.focus == null) return
        framing.focus = null
        streamer?.releaseFocus()
    }

    /** Monta as escolhas de qualidade com o que este aparelho aceita. */
    private fun loadDevice() {
        profiles = DeviceCaps.profiles(this)
        if (profiles.isEmpty()) {
            AppLog.w("nenhuma combinação de câmera e codificador compatível")
            showStatus("Nenhuma combinação de câmera e codificador compatível. Veja o Diagnóstico.")
            return
        }
        // Os medidores em tools/ forçam a qualidade com --es qualidade h264-2160p30.
        val wanted = intent.getStringExtra("qualidade")?.takeIf { testing } ?: prefs.getString("quality", null)
        selectProfile(profiles.firstOrNull { it.id == wanted } ?: profiles.first())
        showQualityMenus()
    }

    /** Dois menus: resolução e, para ela, os codecs que o aparelho aceita. */
    private fun showQualityMenus() {
        val current = profile ?: return
        val resolutions = profiles.map { it.resolution }.distinct()
        fill(resolution, resolutions, resolutions.indexOf(current.resolution)) { position ->
            val options = profiles.filter { it.resolution == resolutions[position] }
            changeProfile(options.firstOrNull { it.codec == profile?.codec } ?: options.first())
        }
        val codecs = profiles.filter { it.resolution == current.resolution }
        val names = codecs.map { if (it.codec == Codec.HEVC) "HEVC (H.265)" else "H.264" }
        fill(codec, names, codecs.indexOf(current)) { position -> changeProfile(codecs[position]) }
    }

    private fun fill(spinner: Spinner, items: List<String>, selected: Int, onChoose: (Int) -> Unit) {
        spinner.onItemSelectedListener = null
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        spinner.setSelection(selected)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                if (position != selected) onChoose(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
    }

    private fun changeProfile(chosen: Profile) {
        if (chosen == profile) return
        prefs.edit().putString("quality", chosen.id).apply()
        reopenAfter { selectProfile(chosen) }
        // Depois que o menu terminar de tratar a escolha.
        surfaceView.post { showQualityMenus() }
    }

    private fun selectProfile(chosen: Profile) {
        profile = chosen
        lenses = DeviceCaps.lenses(this, chosen)
        val wanted = prefs.getString("lens", null)
        lens = lenses.firstOrNull { it.id == wanted } ?: lenses.firstOrNull { it.label == "1x" }
        showIdle()
        showLenses()
        showControls()
    }

    private fun showLenses() {
        lensRow.removeAllViews()
        if (lenses.size < 2) return
        lenses.forEach { option ->
            val pill = TextView(this).apply {
                text = option.label
                textSize = 13f
                gravity = Gravity.CENTER
                minWidth = Ui.dp(context, 48)
                val pad = Ui.dp(context, 10)
                setPadding(pad, pad, pad, pad)
                isClickable = true
                setOnClickListener { selectLens(option) }
            }
            Ui.setSelected(pill, option == lens)
            lensRow.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@MainActivity, 8) })
        }
    }

    private fun selectLens(chosen: Lens) {
        val previous = lens ?: return
        if (chosen == previous) return
        prefs.edit().putString("lens", chosen.id).apply()
        framing.focus = null
        // Mesma câmera: o zoom muda ao vivo. Outra câmera: é preciso reabrir.
        if (chosen.cameraId == previous.cameraId) {
            lens = chosen
            streamer?.setZoom(chosen)
            showLenses()
            publishControls()
        } else {
            reopenAfter {
                lens = chosen
                showLenses()
                showControls()
            }
        }
    }

    private fun currentCaps() = DeviceCaps.cameras(this).firstOrNull { it.id == lens?.cameraId }

    private fun showControls() {
        val current = profile ?: return
        val caps = currentCaps() ?: return
        imagePanel.show(caps, current.fps)
        showLatencyChoice()
        publishControls()
    }

    private fun showIdle() {
        showStatus(standbyStatus ?: "$profile  ·  pronto")
    }

    /** Mudança que exige reabrir a câmera; se estava no ar, volta ao ar. */
    private fun reopenAfter(change: () -> Unit) {
        val wasLive = live
        val wasRecording = recording
        closeCamera()
        change()
        // Dá tempo de a câmera fechar antes de abrir de novo.
        surfaceView.postDelayed({
            openCamera()
            if (wasLive) goLive()
            if (wasRecording) startRecording(askAudio = false) // num arquivo novo
        }, 500)
    }

    /** Aviso passageiro: fica alguns segundos antes de o estado do envio voltar. */
    private fun showNote(message: String, forMs: Long = 3000) {
        noteUntil = SystemClock.uptimeMillis() + forMs
        showStatus(message)
        // Parado, nenhum estado de envio vem substituir o aviso.
        status.postDelayed({ if (!live && SystemClock.uptimeMillis() >= noteUntil) showIdle() }, forMs + 100)
    }

    /** Ponto branco quando está tudo certo, âmbar quando não. */
    private fun showStatus(message: String) {
        val text = SpannableString("●  $message")
        val fine = message.startsWith("Conectado") && !message.contains("sem relógio") || message.endsWith("pronto")
        text.setSpan(ForegroundColorSpan(if (fine) Color.WHITE else Ui.WARNING), 0, 1, 0)
        status.text = text
    }

    /** Mostra o diagnóstico legível e oferece aplicar a recomendação. */
    private fun showReport() {
        val summary = DeviceCaps.summary(this)
        val technical = DeviceCaps.report(this)
        technical.lines().forEach { AppLog.i("diagnostico: $it", toFile = false) } // o arquivo já o leva
        // Linhas em maiúsculas são títulos.
        val styled = SpannableStringBuilder()
        summary.lines().forEach { line ->
            val start = styled.length
            styled.append(line).append('\n')
            if (line.length > 3 && line == line.uppercase() && line.any { it.isLetter() }) {
                styled.setSpan(StyleSpan(Typeface.BOLD), start, styled.length, 0)
                styled.setSpan(ForegroundColorSpan(Ui.WARNING), start, styled.length, 0)
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Diagnóstico")
            .setMessage(styled)
            .setNeutralButton("Compartilhar") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "$summary\n\n--- Detalhes técnicos ---\n$technical")
                startActivity(Intent.createChooser(send, "Enviar diagnóstico"))
            }
            .setNegativeButton("Fechar", null)
        profiles.firstOrNull()?.let { best ->
            dialog.setPositiveButton("Usar recomendado") { _, _ -> useRecommended(best) }
        }
        dialog.show()
    }

    private fun shareLog() {
        runCatching {
            val (name, uri) = AppLog.export(this)
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(name, uri)
            startActivity(Intent.createChooser(send, "Enviar registro"))
        }.onFailure {
            AppLog.e("compartilhar o registro", it)
            showNote("Não consegui criar o arquivo do registro")
        }
    }

    private fun useRecommended(best: Profile) {
        bitrate.setText(DeviceCaps.recommendedMbps(best).toString())
        prefs.edit().putString("quality", best.id).putString("bitrateMbps", bitrate.text.toString()).apply()
        reopenAfter {
            selectProfile(best)
            showQualityMenus()
        }
    }

    private val hasCameraPermission
        get() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun wantedBitrate() = (bitrate.text.toString().toIntOrNull() ?: DEFAULT_MBPS).coerceIn(5, 100) * 1_000_000

    /** Abre a câmera para a prévia, sem enviar nada. */
    private fun openCamera() {
        if (streamer != null || !surfaceReady || !hasCameraPermission) return
        val currentProfile = profile ?: return
        val currentLens = lens ?: return
        streamer = Streamer(this, surfaceView.holder.surface, currentProfile, wantedBitrate(), currentLens, lenses, image,
            lowLatencyWanted) {
            message -> runOnUiThread { showStatus(message) }
        }.also {
            it.onFocusFailed = {
                runOnUiThread {
                    framing.focus = null
                    showNote("Não consegui focar aí: voltei ao automático")
                }
            }
            it.setAudio(audioWanted)
            it.open()
        }
        updateStandby()
        if (autoStartPending) {
            autoStartPending = false
            surfaceView.post { if (!live) goLive() }
        }
    }

    private fun closeCamera() {
        cancelScan()
        stopRecording()
        stopLive(standby = false)
        streamer?.close()
        streamer = null
        framing.focus = null
    }

    private fun goLive() {
        if (!hasCameraPermission) {
            showStatus("Libere a permissão da câmera")
            return
        }
        val address = host.text.toString().trim()
        if (address.isEmpty()) {
            showStatus("Informe o IP do PC em Ajustes")
            return
        }
        val link = currentLink() ?: return
        if (link.pluginMode && link.code.length != Pairing.LENGTH) {
            showStatus("Informe o código de pareamento em Ajustes")
            return
        }
        prefs.edit()
            .putString("pairing", pairing.text.toString().trim())
            .putString("camera", cameraNumber.toString())
            .putString("host", address)
            .putString("bitrateMbps", bitrate.text.toString().trim())
            .putString("latency", link.latencyMs.toString())
            .apply()

        // Bitrate mudou desde que a câmera abriu: o codificador precisa ser recriado.
        val open = streamer
        // Gravando, a câmera não é reaberta: o bitrate novo fica para depois.
        if (!recording && open != null && open.bitrate != minOf(wantedBitrate(), profile?.maxBitrate ?: 0)) {
            open.close()
            streamer = null
            standbyLink = null
            standbyStatus = null
            surfaceView.postDelayed(::goLive, 500)
            return
        }
        openCamera()
        val current = streamer ?: return

        cancelScan()
        live = true
        standbyLink = null
        standbyStatus = null
        connect(current, link, transmit = true)
        showStartButton(running = true)
        if (settingsPanel.visibility == View.VISIBLE) togglePanel(settingsPanel) else scheduleHide()
    }

    /** O PC escolhido em Ajustes; nulo sem IP. */
    private fun currentLink(): Link? {
        val address = host.text.toString().trim()
        if (address.isEmpty()) return null
        val buffer = (latency.text.toString().toIntOrNull() ?: 40).coerceIn(10, 2000)
        // Os medidores em tools/ forçam o modo com --ez plugin.
        val plugin = if (testing) intent.getBooleanExtra("plugin", pluginMode) else pluginMode
        // Cada celular usa uma porta: câmera 1 = 9002, câmera 2 = 9003...
        return Link(address, plugin, 9001 + cameraNumber, 9000, buffer, Pairing.normalize(pairing.text.toString()))
    }

    private fun connect(current: Streamer, link: Link, transmit: Boolean) {
        // Avisos de uma ligação já encerrada não podem sobrescrever o estado atual.
        val session = ++sessions
        val remote = Remote(
            onTally = { state -> runOnUiThread { if (session == sessions && live) showTally(state) } },
            controls = { publishedControls },
            onCommand = { command -> runOnUiThread { if (session == sessions) remoteCommand(command) } },
        )
        publishControls()
        current.connect(link, remote, transmit) { message ->
            runOnUiThread {
                if (session != sessions) return@runOnUiThread
                if (!transmit) standbyStatus = message
                if (SystemClock.uptimeMillis() >= noteUntil) showStatus(message)
            }
        }
    }

    /** Com o app aberto e sem transmitir, fica ligado ao plugin para o OBS poder iniciar. */
    private fun updateStandby() {
        val current = streamer ?: return
        if (live) return
        val link = currentLink()?.takeIf { it.pluginMode }
        if (link == standbyLink) return
        standbyLink = link
        standbyStatus = null
        if (link != null) {
            prefs.edit().putString("host", link.host).putString("camera", cameraNumber.toString())
                .putString("pairing", pairing.text.toString().trim()).apply()
            connect(current, link, transmit = false)
        } else {
            sessions++
            current.goOffline()
            showIdle()
        }
    }

    private fun stopLive(standby: Boolean = true) {
        val wasLive = live
        live = false
        sessions++
        noteUntil = 0
        standbyLink = null
        standbyStatus = null
        streamer?.goOffline()
        showTally(DirectSender.TALLY_OFF)
        showStartButton(running = false)
        setControlsHidden(false)
        scheduleHide()
        if (wasLive) showIdle()
        if (standby) updateStandby()
        publishControls()
    }

    /** Atalhos dos medidores só na versão de testes: na distribuída, outro app não muda nada. */
    private val testing get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private val cameraNumber get() = (camera.text.toString().toIntOrNull() ?: 1).coerceIn(1, 8)

    private fun startRecording(askAudio: Boolean) {
        if (recording || !hasCameraPermission) return
        if (askAudio && !hasAudioPermission) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_REQUEST)
            return
        }
        openCamera()
        val current = streamer ?: return
        recording = true
        current.startRecording(host.text.toString().trim(), cameraNumber, hasAudioPermission) { message ->
            runOnUiThread {
                showRecording(false)
                showNote(message)
            }
        }
        showRecording(true)
        recordInfo.post(updateRecordInfo)
    }

    private fun stopRecording() {
        if (!recording) return
        streamer?.stopRecording()
        showRecording(false)
        showNote("Gravação salva em Movies/LanCam")
    }

    private fun showRecording(on: Boolean) {
        recording = on
        recordButton.text = if (on) "Parar grav." else "Gravar"
        recordButton.setCompoundDrawablesWithIntrinsicBounds(
            0, if (on) R.drawable.ic_stop else R.drawable.ic_record, 0, 0)
        if (!on) {
            recordInfo.removeCallbacks(updateRecordInfo)
            recordInfo.visibility = View.GONE
        }
        setControlsHidden(false)
        scheduleHide()
        publishControls()
    }

    /** Tempo gravado e o que ainda cabe; continua na tela mesmo com os botões escondidos. */
    private val updateRecordInfo = object : Runnable {
        override fun run() {
            if (!recording) return
            streamer?.recording?.let { (seconds, minutes) ->
                recordInfo.text = String.format(Locale.US, "● REC %02d:%02d:%02d  ·  cabem mais %d min",
                    seconds / 3600, seconds / 60 % 60, seconds % 60, minutes)
                recordInfo.visibility = View.VISIBLE
            }
            recordInfo.postDelayed(this, 1000)
        }
    }

    private fun showStartButton(running: Boolean) {
        startButton.text = if (running) "Parar" else "Iniciar"
        startButton.setCompoundDrawablesWithIntrinsicBounds(
            0, if (running) R.drawable.ic_stop else R.drawable.ic_play, 0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Tela cheia: as barras do sistema voltam por um instante ao deslizar da borda.
        if (hasFocus) window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    override fun onStop() {
        super.onStop()
        setBlackout(false)
        deviceInfo.removeCallbacks(updateDeviceInfo)
        closeCamera()
        // Voltar ao app é abrir de novo: as travas começam desligadas.
        image.lockExposure = false
        image.lockWhiteBalance = false
        showControls()
    }

    override fun onStart() {
        super.onStart()
        autoStartPending = prefs.getBoolean("autoStart", false)
        updateDeviceInfo.run()
        openCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        AppLog.i("permissões: ${permissions.zip(grantResults.toList())}")
        if (requestCode == RECORD_REQUEST) {
            // Negado o microfone, grava só a imagem.
            startRecording(askAudio = false)
            publishControls()
            return
        }
        if (requestCode == AUDIO_REQUEST) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            setAudio(granted)
            if (!granted) showNote("Sem permissão do microfone")
            return
        }
        openCamera()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        openCamera()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        closeCamera()
    }

    private companion object {
        const val DEFAULT_MBPS = 50
        const val AUDIO_REQUEST = 2
        const val RECORD_REQUEST = 3
    }
}
