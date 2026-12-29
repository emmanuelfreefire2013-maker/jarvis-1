package com.jarvis.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.*
import com.google.ai.edge.litertlm.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.sin

object Brain {
    val worker = Executors.newSingleThreadExecutor()
    var engine: Engine? = null
    var chat: Conversation? = null
    fun close() {
        chat?.close(); chat = null
        engine?.close(); engine = null
    }
}

class Core(context: Context) : View(context) {
    var power = 15
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val t = System.currentTimeMillis() / 500.0
        val x = width / 2f
        val y = height / 2f
        val r = minOf(x, y) * 0.8f
        paint.color = Color.rgb(0, 220, 255)
        paint.style = Paint.Style.FILL
        paint.alpha = 40 + power * 2
        c.drawCircle(x, y, r * (0.2f + power / 300f) + (sin(t) * r * 0.04).toFloat(), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = r * 0.035f
        for (i in 1..3) {
            val s = r * (0.4f + i * 0.2f)
            val start = ((t * 40 * i) % 360).toFloat()
            paint.alpha = 255 - i * 50
            c.drawArc(x - s, y - s, x + s, y + s, start, 60f + power, false, paint)
            c.drawArc(x - s, y - s, x + s, y + s, start + 180, 40f + power / 2, false, paint)
        }
        postInvalidateDelayed(32)
    }
}

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("jarvis", MODE_PRIVATE) }
    private val model by lazy { File(filesDir, "model.litertlm") }
    private lateinit var root: LinearLayout
    private lateinit var core: Core
    private lateinit var title: TextView
    private var typing: Runnable? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setGravity(Gravity.CENTER_HORIZONTAL)
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.rgb(5, 10, 20))
        }
        setContentView(root)
        when {
            prefs.getString("name", null) == null -> welcome()
            !model.exists() -> askModel()
            prefs.getBoolean("loading", false) -> askModel("La última carga se interrumpió. Pruebe un modelo más ligero.")
            else -> load()
        }
    }

    private fun screen(message: String, coreSize: Int = 600) {
        root.removeAllViews()
        core = Core(this)
        root.addView(core, LinearLayout.LayoutParams(-1, coreSize))
        title = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        root.addView(title)
        type(message)
    }

    private fun type(text: String) {
        typing?.let { ui.removeCallbacks(it) }
        var n = 0
        typing = object : Runnable {
            override fun run() {
                title.text = text.take(++n)
                if (n < text.length) ui.postDelayed(this, 30)
            }
        }.also { ui.post(it) }
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
        root.addView(this)
    }

    private fun welcome() {
        screen("Bienvenido. Soy Jarvis. ¿Cómo debo llamarle?")
        val name = EditText(this).apply { hint = "Su nombre"; setSingleLine() }
        root.addView(name, LinearLayout.LayoutParams(-1, -2))
        button("Continuar") {
            val n = name.text.toString().trim()
            if (n.isNotEmpty()) {
                prefs.edit().putString("name", n).apply()
                askModel()
            }
        }
    }

    private fun askModel(problem: String? = null) {
        screen(problem ?: "Importe un modelo .litertlm para activar el núcleo.")
        button("Importar modelo") {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            startActivityForResult(i, 1)
        }
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (request != 1 || result != RESULT_OK) return
        var name = ""
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) {
                name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                size = it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE))
            }
        }
        if (!name.endsWith(".litertlm")) askModel("Ese archivo no es .litertlm.")
        else copy(uri, size)
    }

    private fun progress(p: Int, label: String) {
        ui.post {
            typing?.let { ui.removeCallbacks(it) }
            core.power = p
            title.text = "$label $p%"
        }
    }

    private fun copy(uri: Uri, size: Long) {
        screen("Transfiriendo el núcleo…")
        Brain.worker.execute {
            try {
                Brain.close()
                val part = File(filesDir, "model.part")
                contentResolver.openInputStream(uri)!!.use { input ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(1 shl 20)
                        var done = 0L
                        var last = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            done += read
                            val p = if (size > 0) (done * 100 / size).toInt() else 0
                            if (p != last) { last = p; progress(p, "Copiando modelo") }
                        }
                    }
                }
                model.delete()
                check(part.renameTo(model)) { "No se pudo guardar el modelo" }
                ui.post { load() }
            } catch (e: Exception) {
                ui.post { askModel("Error al copiar: ${e.message}") }
            }
        }
    }

    private fun load() {
        screen("Encendiendo el núcleo…")
        var p = 1
        val tick = object : Runnable {
            override fun run() {
                progress(p, "Potencia estimada")
                if (p < 95) p += 1
                ui.postDelayed(this, 250)
            }
        }
        ui.post(tick)
        prefs.edit().putBoolean("loading", true).commit()
        Brain.worker.execute {
            try {
                if (Brain.engine == null) {
                    val e = Engine(EngineConfig(modelPath = model.absolutePath,
                        backend = Backend.CPU(), cacheDir = cacheDir.path))
                    e.initialize()
                    Brain.engine = e
                }
                if (Brain.chat == null) {
                    val who = prefs.getString("name", "señor")
                    Brain.chat = Brain.engine!!.createConversation(ConversationConfig(
                        systemInstruction = Contents.of("Eres Jarvis, asistente de $who. Responde en español, breve y cortés. No tienes internet ni control del teléfono.")))
                }
                prefs.edit().putBoolean("loading", false).commit()
                ui.post { ui.removeCallbacks(tick); chatScreen() }
            } catch (e: Exception) {
                Brain.close()
                prefs.edit().putBoolean("loading", false).commit()
                ui.post { ui.removeCallbacks(tick); askModel("No pude cargarlo: ${e.message}") }
            }
        }
    }

    private fun chatScreen() {
        screen("A su servicio, ${prefs.getString("name", "")}.", 300)
        core.power = 100
        val log = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.rgb(200, 235, 255))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(log) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val input = EditText(this).apply { hint = "Escriba su orden" }
        root.addView(input, LinearLayout.LayoutParams(-1, -2))
        lateinit var send: Button
        lateinit var change: Button
        send = button("Enviar") {
            val q = input.text.toString().trim()
            if (q.isNotEmpty()) {
                input.text.clear()
                send.isEnabled = false
                change.isEnabled = false
                log.append("\nUsted: $q\nJarvis: ")
                Brain.worker.execute {
                    try {
                        runBlocking {
                            Brain.chat!!.sendMessageAsync(q).collect { m ->
                                val piece = m.toString()
                                ui.post { log.append(piece); scroll.fullScroll(View.FOCUS_DOWN) }
                            }
                        }
                    } catch (e: Exception) {
                        ui.post { log.append("Error: ${e.message}") }
                    }
                    ui.post { log.append("\n"); send.isEnabled = true; change.isEnabled = true }
                }
            }
        }
        change = button("Cambiar modelo") { askModel() }
    }
}