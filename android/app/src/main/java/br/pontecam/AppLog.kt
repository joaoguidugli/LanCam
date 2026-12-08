package br.pontecam

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Registro para descobrir problemas em outros aparelhos. Tudo vai para o logcat; para o arquivo, só
 * com o registro ligado. Nada sai do celular sem a pessoa compartilhar.
 *
 * A exceção é a falha que fecha o app: ela é guardada mesmo com o registro desligado e, na abertura
 * seguinte, copiada para Downloads, para haver o que enviar mesmo que o app nem consiga abrir.
 */
object AppLog {
    private const val TAG = "PonteCam"
    private const val FOLDER = "PonteCam"
    private const val MAX_BYTES = 1_000_000L   // guarda este arquivo e o anterior

    @Volatile var enabled = false
        private set

    private val writer = Executors.newSingleThreadExecutor()
    private var directory: File? = null
    private var lastLine = ""
    private var repeats = 0

    private val current get() = File(directory, "registro.txt")
    private val previous get() = File(directory, "registro-anterior.txt")
    private val crash get() = File(directory, "falha.txt")

    /** Devolve o nome do arquivo salvo em Downloads se o app tinha fechado sozinho. */
    fun init(context: Context, on: Boolean): String? {
        val first = directory == null
        directory = context.filesDir
        if (first) catchCrashes()
        val saved = if (crash.exists()) {
            runCatching {
                val name = fileName("falha")
                save(context.applicationContext, name, header(context) + crash.readText() + history())
                crash.delete()
                name
            }.onFailure { Log.e(TAG, "salvar a falha", it) }.getOrNull()
        } else null
        setEnabled(context, on)
        return saved
    }

    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        // Só um marco; o diagnóstico completo vai no começo do arquivo compartilhado.
        if (on) writer.execute { append("\n--- ${now("dd/MM HH:mm:ss")} ---\n") }
    }

    /** [toFile] falso serve às linhas repetitivas, que só interessam de vez em quando no arquivo. */
    fun i(message: String, toFile: Boolean = true) {
        Log.i(TAG, message)
        if (toFile) write("I", message)
    }

    fun w(message: String) {
        Log.w(TAG, message)
        write("A", message)
    }

    fun e(message: String, cause: Throwable? = null) {
        Log.e(TAG, message, cause)
        write("ERRO", if (cause == null) message else "$message\n${cause.stackTraceToString()}")
    }

    /** Cópia em Downloads, com o diagnóstico do aparelho, pronta para compartilhar. */
    fun export(context: Context): Pair<String, Uri> {
        val name = fileName("registro")
        // Espera o que ainda está na fila de escrita.
        runCatching { writer.submit {}.get() }
        return name to save(context, name, header(context) + history())
    }

    private fun write(level: String, message: String) {
        if (!enabled) return
        val time = now("HH:mm:ss.SSS")
        writer.execute {
            // Tentativas de reconexão repetem a mesma linha a cada segundo.
            if (message == lastLine) {
                repeats++
                return@execute
            }
            if (repeats > 0) append("          (a linha acima repetiu mais $repeats vezes)\n")
            repeats = 0
            lastLine = message
            append("$time $level $message\n")
        }
    }

    @Synchronized
    private fun append(text: String) {
        runCatching {
            if (current.length() > MAX_BYTES) {
                previous.delete()
                current.renameTo(previous)
            }
            current.appendText(text)
        }.onFailure { Log.e(TAG, "gravar o registro", it) }
    }

    private fun history() = listOf(previous, current).filter { it.exists() }.joinToString("") { it.readText() }

    private fun catchCrashes() {
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                crash.writeText("FALHA em ${now("dd/MM HH:mm:ss")} na thread ${thread.name}\n" +
                    error.stackTraceToString() + "\n")
            }
            system?.uncaughtException(thread, error)
        }
    }

    private fun header(context: Context) = buildString {
        appendLine("===== PonteCam ${now("dd/MM/yyyy HH:mm:ss")} =====")
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            appendLine("app ${info.versionName}, instalado em ${format("dd/MM HH:mm", info.lastUpdateTime)}")
        }
        // Em um aparelho estranho, o próprio diagnóstico pode falhar; isso também interessa.
        appendLine(runCatching { DeviceCaps.report(context) }.getOrElse { "diagnóstico falhou: ${it.stackTraceToString()}" })
        runCatching {
            val reasons = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null, 0, 5)
                .filter { it.reason in BAD_EXITS }
            reasons.forEach {
                appendLine("saída anterior: ${format("dd/MM HH:mm:ss", it.timestamp)} motivo=${it.reason} ${it.description}")
            }
        }
    }

    private fun save(context: Context, name: String, text: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
        }
        val uri = checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(text.toByteArray()) }
        return uri
    }

    private fun fileName(kind: String) = "pontecam-$kind-${now("yyyyMMdd-HHmmss")}.txt"
    private fun now(pattern: String) = format(pattern, System.currentTimeMillis())
    private fun format(pattern: String, time: Long) = SimpleDateFormat(pattern, Locale.ROOT).format(Date(time))

    // Falha, falha nativa, travamento, falta de memória, excesso de recursos.
    private val BAD_EXITS = setOf(
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
    )
}
