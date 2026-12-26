package io.github.nierrecomp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FileReader
import java.io.FileWriter
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.util.Locale
import java.util.regex.Pattern
import java.util.zip.ZipInputStream

/**
 * The home screen in front of the game (a NativeActivity, libnier.so), in the look of NieR:Automata's own menus.
 * Two panes in landscape: pages on the left (GAME, DISPLAY, CONTROLS, DATA, SYSTEM), the page's rows on the
 * right (the play button is on the GAME page). It does what the old Java launcher did: checks the player's data in
 * Internal storage/NieR Automata (asking for all-files access), prepares the game from the player's own base game, update
 * 1.0.3 and keys (ImportActivity), writes the options to that folder's config.txt (whose NX_* lines the runtime turns
 * into its switches), imports and exports saves, installs mods, swaps the GPU driver and exports the logs.
 * No game data, keys or dump content is ever part of the app.
 */
class Launcher : Activity() {
    private class Option(
        val key: String, val es: String, val en: String,
        val values: List<String>, val labelsEs: List<String>, val labelsEn: List<String>, var pick: Int,
    ) {
        fun label(): String = Lang.t(labelsEs[pick], labelsEn[pick])
        fun title(): String = Lang.t(es, en)
        fun labels(): List<String> = labelsEs.indices.map { Lang.t(labelsEs[it], labelsEn[it]) }
        fun numeric(): Boolean = values.size >= 3 && values.all { it.toDoubleOrNull() != null }
    }

    private val options = ArrayList<Option>()
    private val config = LinkedHashMap<String, String>()

    private lateinit var rows: YorhaRows
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var play: TextView
    private lateinit var headerStatus: TextView
    private lateinit var paper: PaperDrawable
    private var glitchTargets: List<android.view.View> = emptyList()
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private var nextGlitch = 0L
    private val tick = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.uptimeMillis()
            if (now >= nextGlitch) { glitch(); nextGlitch = now + 3500 + kotlin.random.Random.nextLong(4500) }
            ui.postDelayed(this, 500)
        }
    }

    // Very subtle: a few views slip sideways by a pixel or two for a blink, now and then.
    private fun glitch() {
        val d = dp(2).toFloat()
        for ((i, v) in glitchTargets.withIndex()) { v.translationX = if ((i + kotlin.random.Random.nextInt(2)) % 2 == 0) d else -d; v.alpha = 0.92f }
        ui.postDelayed({ for (v in glitchTargets) v.translationX = -v.translationX * 0.5f }, 60)
        ui.postDelayed({ for (v in glitchTargets) { v.translationX = 0f; v.alpha = 1f } }, 130)
    }

    override fun onPause() { super.onPause(); ui.removeCallbacks(tick) }
    override fun onDestroy() { super.onDestroy(); ui.removeCallbacks(tick); Sfx.release() }
    private val tabs = ArrayList<TextView>()
    private var page = 0
    private var driverName: TextView? = null

    private fun t(es: String, en: String): String = Lang.t(es, en)

    // ---- access, data and the game's files -----------------------------------------------------------------------

    // Android 10 (API 29, the minimum) has no Environment.isExternalStorageManager: the call sits in an object of its
    // own that is only touched on 11 and later.
    private object Api30 {
        fun isExternalStorageManager(): Boolean = Environment.isExternalStorageManager()
    }

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT < 30)
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        else Api30.isExternalStorageManager()

    private fun askAccess() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 100)
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    /** Runs [block] with all-files access, asking for it first when it is missing. */
    private fun withAccess(block: () -> Unit) {
        if (!hasAccess()) askAccess() else block()
    }

    private fun displayName(uri: Uri): String {
        try {
            val c: Cursor? = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            c?.use { if (it.moveToFirst()) return it.getString(0) }
        } catch (e: Exception) {
        }
        val last = uri.lastPathSegment ?: return ""
        return last.substring(last.lastIndexOf('/') + 1)
    }

    private fun prefs(): SharedPreferences = getSharedPreferences("game", MODE_PRIVATE)
    private fun gameUri(update: Boolean): String? = prefs().getString(if (update) "update_uri" else "base_uri", null)
    private fun gameName(update: Boolean): String = prefs().getString(if (update) "update_name" else "base_name", "") ?: ""
    private fun hasKeys(): Boolean = keysFile(this, "prod.keys").length() > 0

    private fun readable(uri: String?): Boolean {
        if (uri == null) return false
        return try {
            contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { true } ?: false
        } catch (e: Exception) {
            false
        }
    }

    // The base game (.xci / .nsp) or the update (.nsp); the update is small (about 24 MB), the base game is not.
    private fun onGamePicked(uri: Uri, update: Boolean) {
        val name = displayName(uri)
        val lower = name.lowercase(Locale.ROOT)
        var size = -1L
        try {
            contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
        } catch (e: Exception) {
        }
        val game = lower.endsWith(".nsp") || lower.endsWith(".xci")
        val looksUpdate = lower.endsWith(".nsp") && size >= 0 && size < (1L shl 30)
        if (!game || (update && !lower.endsWith(".nsp")) || (update != looksUpdate && size >= 0)) {
            tell(t("Archivo no válido", "Not the right file"), if (update)
                t("Elige el .nsp de la actualización 1.0.3 (v131072, unos 24 MB).",
                        "Choose update 1.0.3's .nsp (v131072, about 24 MB).")
            else
                t("Elige el .xci o .nsp del juego base (el grande, no la actualización).",
                        "Choose the base game's .xci or .nsp (the big one, not the update)."))
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {  // a provider without persistable grants: works while the app runs
        }
        prefs().edit().putString(if (update) "update_uri" else "base_uri", uri.toString())
                .putString(if (update) "update_name" else "base_name", name).apply()
    }

    // prod.keys (and title.keys, when the dump needs it): copied into the app's own storage, never shared or logged.
    private fun onKeysPicked(data: Intent) {
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (k in 0 until clip.itemCount) uris.add(clip.getItemAt(k).uri)
        } else {
            data.data?.let { uris.add(it) }
        }
        var prod = false
        for (uri in uris) {
            val name = displayName(uri).lowercase(Locale.ROOT)
            val target = if (name.contains("title")) "title.keys" else "prod.keys"
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    val buf = ByteArray(1 shl 20)
                    var n = 0
                    while (n < buf.size) {
                        val r = input.read(buf, n, buf.size - n)
                        if (r <= 0) break
                        n += r
                    }
                    val text = String(buf, 0, n, Charsets.UTF_8)
                    if (target == "prod.keys" && !text.contains("header_key") && !text.contains("master_key_00"))
                        return@use
                    val f = keysFile(this, target)
                    f.parentFile?.mkdirs()
                    FileOutputStream(f).use { it.write(buf, 0, n) }
                    if (target == "prod.keys") prod = true
                }
            } catch (e: Exception) {
            }
        }
        if (!prod && !hasKeys())
            tell(t("Claves no válidas", "Not a keys file"),
                    t("Ese archivo no tiene las claves (header_key). Elige el prod.keys de tu consola.",
                            "That file has no keys (header_key). Choose your console's prod.keys."))
    }

    private fun prepare() {
        val i = Intent(this, ImportActivity::class.java)
        i.putExtra(ImportActivity.EXTRA_BASE, gameUri(false))
        i.putExtra(ImportActivity.EXTRA_BASE_NAME, gameName(false))
        i.putExtra(ImportActivity.EXTRA_UPDATE, gameUri(true))
        i.putExtra(ImportActivity.EXTRA_UPDATE_NAME, gameName(true))
        startActivityForResult(i, PREPARE)
    }

    private fun confirmRebuild(force: Boolean) {
        withAccess {
            if (!hasImport()) {
                val missing = listOf("exefs/main", "exefs/main.npdm", "extract/romfs/data000.cpk")
                        .filterNot { File(dataDir(), it).isFile }.joinToString("\n").ifEmpty { "exefs/main" }
                AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                    .setTitle(t("No se encontraron los datos extraídos", "Extracted game data not found"))
                    .setMessage(Lang.f("Faltan o no son válidos en %s:\n%s", "Missing or invalid in %s:\n%s",
                            dataDir().path, missing))
                    .setNegativeButton(t("Cancelar", "Cancel"), null)
                    .setPositiveButton(t("Elegir archivos", "Choose game files")) { _, _ -> nextStep() }
                    .show()
                return@withAccess
            }
            val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle(if (force) t("Forzar reconstrucción", "Force rebuild")
                          else t("Preparar datos extraídos", "Prepare extracted data"))
                .setMessage(if (force) t(
                        "Genera el paquete de nuevo, reutilizando el trabajo ya hecho. No toca el juego, las partidas ni los ajustes.",
                        "Builds the runtime pack again, reusing work already done. Game files, saves and settings are not touched.")
                    else t("Usa los archivos ya extraídos. No hace falta el NSP.",
                        "Uses the files already extracted. No NSP is needed."))
                .setNegativeButton(t("Cancelar", "Cancel"), null)
                .setPositiveButton(t("Reconstruir", "Rebuild")) { _, _ ->
                    startActivityForResult(Intent(this, ImportActivity::class.java)
                            .putExtra(ImportActivity.EXTRA_REBUILD, true)
                            .putExtra(ImportActivity.EXTRA_FORCE, force), PREPARE)
                }
            // Escape hatch for a half-finished import.
            if (readable(gameUri(false)) && readable(gameUri(true)) && hasKeys())
                dialog.setNeutralButton(t("Reimportar", "Re-import")) { _, _ -> prepare() }
            dialog.show()
        }
    }

    // The original import remains in place; packing adds rewritten modules and its Vulkan shader library in runtime-pack/.
    private fun missingData(): List<String> {
        val d = dataDir()
        val missing = ArrayList<String>()
        for (p in listOf("extract/romfs/data000.cpk", "exefs/main", "exefs/main.npdm", "runtime-pack/pack.tsv"))
        if (!File(d, p).canRead()) missing.add(p)
        for (module in listOf("main", "subsdk0", "sdk")) {
            for (suffix in listOf("patched.bin", "fixups.tsv", "gates.tsv", "android.key")) {
                val p = "runtime-pack/$module.$suffix"
                if (!File(d, p).canRead()) missing.add(p)
            }
        }
        val shaderDirs = File(d, "runtime-pack/shaders").listFiles()
        if (shaderDirs == null || shaderDirs.none { it.name.matches(Regex("v-[0-9a-f]+")) && File(it, "dmsh_vk.lib").isFile })
            missing.add("runtime-pack/shaders/v-*/dmsh_vk.lib")
        return missing
    }

    // Null when exefs/main is missing or a valid NSO image (US/EU/JP/Asia builds are all accepted).
    private fun wrongBuild(): String? {
        val main = File(dataDir(), "exefs/main")
        if (!main.canRead()) return null
        val magic = ByteArray(4)
        try {
            RandomAccessFile(main, "r").use { it.readFully(magic) }
        } catch (e: IOException) {
            return "?"
        }
        return if (magic[0] == 'N'.code.toByte() && magic[1] == 'S'.code.toByte() &&
                magic[2] == 'O'.code.toByte() && magic[3] == '0'.code.toByte()) null else "?"
    }

    private fun dataReady(): Boolean = missingData().isEmpty() && wrongBuild() == null

    private fun hasImport(): Boolean {
        val d = dataDir()
        return File(d, "exefs/main").isFile && File(d, "exefs/main.npdm").isFile &&
                File(d, "extract/romfs/data000.cpk").isFile && wrongBuild() == null
    }

    private fun pick(request: Int, type: String, multiple: Boolean) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = type
        if (multiple) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(i, request)
    }

    // What the play button does first when the data is not ready: pick what is missing, then prepare.
    private fun nextStep() {
        when {
            !readable(gameUri(false)) -> pick(PICK_BASE, "*/*", false)
            !readable(gameUri(true)) -> pick(PICK_UPDATE, "*/*", false)
            !hasKeys() -> pick(PICK_KEYS, "*/*", true)
            else -> prepare()
        }
    }

    private fun onPlay() {
        if (!hasAccess()) { askAccess(); return }
        if (!dataReady()) {
            // An extracted game only needs its runtime pack: never ask for the NSP again.
            if (hasImport()) confirmRebuild(false) else nextStep()
            return
        }
        SaveFiles.convertExistingSaves()
        save()
        startActivity(Intent(this, GameActivity::class.java))
    }

    // ---- options ------------------------------------------------------------------------------------------------

    private fun opt(key: String, es: String, en: String, values: List<String>, labelsEs: List<String>,
                    labelsEn: List<String> = labelsEs, pick: Int = 0) {
        options.add(Option(key, es, en, values, labelsEs, labelsEn, pick))
    }

    private fun buildOptions() {
        val onOff = listOf("0", "1")
        val pct = listOf("50%", "75%", "100%", "125%", "150%", "200%", "250%")
        // The game's texts (runtime language.h): its own language names, as a console lists them.
        opt("language", "Idioma de textos y subtítulos", "Text and subtitle language",
                listOf("auto", "en-US", "es", "fr", "de", "it", "ja", "ko", "zh-Hans", "zh-Hant"),
                listOf("Automático", "English", "Español", "Français", "Deutsch", "Italiano",
                        "日本語", "한국어", "简体中文", "繁體中文"),
                listOf("Automatic", "English", "Español", "Français", "Deutsch", "Italiano",
                        "日本語", "한국어", "简体中文", "繁體中文"))
        opt("RESOLUTION", "Resolución", "Resolution", listOf("360p", "480p", "720p", "1080p"),
                listOf("360p", "480p", "720p", "1080p"), pick = 2)
        opt("NX_STRETCH", "Pantalla completa", "Fullscreen", onOff,
                listOf("Desactivada", "Activada"), listOf("Off", "On"))
        opt("GRAPHICS", "Gráficos", "Graphics", listOf("low", "medium", "high"),
                listOf("Bajos", "Medios", "Altos"), listOf("Low", "Medium", "High"))
        opt("NX_FPS_CAP", "Fotogramas por segundo", "Frame rate", listOf("30", "60"),
                listOf("30 fps", "60 fps"))
        opt("NX_SHADOWS", "Sombras", "Shadows", onOff, listOf("Desactivadas", "Activadas"), listOf("Off", "On"), 1)
        opt("NX_NIER_MIN_SCALE", "Resolución dinámica mínima", "Minimum dynamic resolution",
                listOf("0.5", "0.6", "0.7", "0.8333"),
                listOf("50 %", "60 %", "70 %", "83 %"),
                listOf("50%", "60%", "70%", "83%"), 1)
        // Experimental: the runtime's heuristic (draws into mip levels above 0) was made on another game, so it may
        // take other effects with the bloom. Bloom stays on unless the player turns it off.
        opt("NX_DISABLE_BLOOM", "Bloom", "Bloom", onOff,
                listOf("Activado", "Desactivado"), listOf("On", "Off"))
        opt("NX_MIN_RENDERER", "Minimizar renderizador", "Minimize Renderer", listOf("0", "2", "4", "1"),
                listOf("Desactivado", "1 de cada 2 fotogramas", "1 de cada 4 fotogramas", "Como el menú (1 imagen por segundo)"),
                listOf("Off", "Every 2nd frame", "Every 4th frame", "Like the menu (1 picture per second)"))
        opt("NX_DRAW_CAP", "Límite de draws por fotograma (experimento)", "Draw limit per frame (experiment)",
                listOf("0", "2000", "1000", "500", "250"),
                listOf("Sin límite", "2000", "1000", "500", "250"), listOf("No limit", "2000", "1000", "500", "250"))
        opt("NX_DEBUG", "Modo depuración", "Debug mode", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_SHOW_FPS", "Contador de FPS", "FPS counter", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_ALL", "› Mostrar todo", "› Show everything", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_RENDERED", "› FPS renderizados (R)", "› Rendered FPS (R)", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_SHOWN", "› FPS mostrados (S)", "› Shown FPS (S)", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_FRAMETIME", "› Tiempo de fotograma", "› Frame time", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_GPU", "› Uso de GPU", "› GPU usage", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_CPU", "› Uso de CPU", "› CPU usage", listOf("off", "avg", "sep", "little", "big", "prime"),
                listOf("Desactivado", "Promedio", "Todos los núcleos", "Núcleos pequeños", "Núcleos medios", "Núcleo principal"),
                listOf("Off", "Average", "All cores", "Little cores", "Mid cores", "Prime core"))
        opt("NX_STAT_RAM", "› RAM total usada", "› Total RAM used", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_APP", "› RAM del juego", "› Game RAM", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_VRAM", "› VRAM usada", "› VRAM used", onOff, listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_STAT_SIZE", "› Tamaño del texto", "› Text size", listOf("s", "m", "l"),
                listOf("Pequeño", "Mediano", "Grande"), listOf("Small", "Medium", "Large"), 1)
        opt("NX_UPLOAD_RING_MB", "Buffer de carga GPU", "GPU upload buffer",
                listOf("auto", "96", "128", "192", "256", "384"),
                listOf("Automático", "96 MB", "128 MB", "192 MB", "256 MB", "384 MB"),
                listOf("Auto", "96 MB", "128 MB", "192 MB", "256 MB", "384 MB"), 0)
        opt("NX_BCN_LAYER", "BCn Layer", "BCn Layer", onOff,
                listOf("Desactivado", "Activado"), listOf("Off", "On"))
        opt("NX_TOUCH_SHOW", "Controles táctiles", "On-screen controls", listOf("1", "0"),
                listOf("Activados", "Desactivados"), listOf("On", "Off"))
        opt("NX_TOUCH_HIDE", "Ocultar controles en pantalla", "Hide on-screen controls", onOff,
                listOf("Visibles", "Ocultos"),
                listOf("Visible", "Hidden"))
        opt("NX_TOUCH_SIZE", "Tamaño de los botones", "Button size", listOf("80", "100", "125"),
                listOf("Pequeño", "Normal", "Grande"), listOf("Small", "Normal", "Large"), 1)
        opt("NX_TOUCH_OPACITY", "Opacidad de los botones", "Button opacity", listOf("50", "85", "100"),
                listOf("Baja", "Normal", "Alta"), listOf("Low", "Normal", "High"), 1)
        opt("NX_STICK_SENSITIVITY", "Sensibilidad de la palanca táctil", "Touch stick sensitivity",
                listOf("50", "75", "100", "125", "150", "200"), pct.take(6), pick = 2)
        opt("NX_CAMERA_SENSITIVITY", "Sensibilidad de la cámara táctil", "Touch camera sensitivity",
                listOf("50", "75", "100", "125", "150", "200", "250"), pct, pick = 2)
        opt("NX_GAMEPAD_LAYOUT", "Botones del mando físico", "Physical gamepad buttons", onOff,
                listOf("Nintendo", "Xbox / PC"),
                listOf("Nintendo", "Xbox / PC"))
    }

    private fun option(key: String): Option = options.first { it.key == key }

    private val statKeys = listOf("NX_STAT_ALL", "NX_STAT_RENDERED", "NX_STAT_SHOWN", "NX_STAT_FRAMETIME", "NX_STAT_GPU", "NX_STAT_CPU", "NX_STAT_RAM", "NX_STAT_APP", "NX_STAT_VRAM",
            "NX_STAT_SIZE")

    private fun optionRow(parent: LinearLayout, key: String) {
        val o = option(key)
        if (o.numeric()) {
            rows.slider(parent, o.title(), o.values.size, { o.pick }, { o.label() }) { i ->
                o.pick = i
                save()
            }
        } else {
            rows.dropdown(parent, o.title(), o.labels(), { o.pick }) { i ->
                o.pick = i
                save()
                if (key == "NX_SHOW_FPS") showPage(page)
            }
        }
    }

    private fun load() {
        config.clear()
        config.putAll(readConfig(File(dataDir(), "config.txt")))
    }

    private fun save() {
        if (!hasAccess()) return
        dataDir().mkdirs()
        if (!dataDir().isDirectory) return
        load()
        for (o in options) config[o.key] = o.values[o.pick]
        val res = when (config["RESOLUTION"]) { "360p" -> "360p"; "480p" -> "480p"; "1080p" -> "1080p"; else -> "720p" }
        config["NX_HANDHELD"] = if (res == "1080p") "0" else "1"
        for (k in listOf("resolution", "NX_RENDER_RES", "NX_RES")) config[k] = res
        for (k in listOf("RENDER_SCALE", "NX_ANISO_MAX", "NX_LOD_BIAS", "NX_INPUT_SCRIPT", "NX_INPUT", "NX_INPUT_RECORD"))
            config.remove(k)
        when (config["GRAPHICS"]) {
            "low" -> config["NX_LOD_BIAS"] = "1"
            "medium" -> config["NX_LOD_BIAS"] = "0.5"
            else -> {}
        }
        writeConfig(File(dataDir(), "config.txt"), config)
    }

    // ---- screen --------------------------------------------------------------------------------------------------

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        buildOptions()
        Yorha.loadFont(dataDir())
        Sfx.init()
        rows = YorhaRows(this)
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        findFiles()
        ui.removeCallbacks(tick); ui.post(tick)
    }

    private val pageNames: List<Pair<String, String>>
        get() = listOf(
                t("Juego", "Game") to "game", t("Pantalla", "Display") to "display",
                t("Controles", "Controls") to "controls", t("Datos", "Data") to "data",
                t("Sistema", "System") to "system")

    private fun buildScreen() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.addView(DotBorder(this))

        // Header: the title on the left, the version on the right.
        val header = LinearLayout(this)
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(14), dp(7), dp(14), dp(7))
        header.addView(Yorha.text(this, "NieR:Automata", 16f, Yorha.INK_DEEP, true, 0.06f))
        header.addView(android.widget.ImageView(this).apply {
            setImageResource(resources.getIdentifier("logo_ink", "drawable", packageName))
            adjustViewBounds = true }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)).apply { marginStart = dp(12) })
        root.addView(header)

        val body = LinearLayout(this)
        body.orientation = LinearLayout.HORIZONTAL
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Left pane: the pages.
        val left = LinearLayout(this)
        left.orientation = LinearLayout.VERTICAL
        body.addView(left, LinearLayout.LayoutParams(dp(160), ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(android.view.View(this).apply { setBackgroundColor(Yorha.INK_SOFT)
            layoutParams = LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(0, dp(6), 0, dp(6)) } })

        val tabBox = LinearLayout(this)
        tabBox.orientation = LinearLayout.VERTICAL
        tabBox.setPadding(0, dp(6), 0, 0)
        left.addView(tabBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        for ((index, p) in pageNames.withIndex()) {
            val tab = Yorha.text(this, p.first, 14f, Yorha.INK, false, 0.04f)
            tab.gravity = Gravity.CENTER_VERTICAL
            tab.setPadding(dp(10), 0, dp(8), 0)
            tab.setOnClickListener { Sfx.move(); showPage(index) }
            tabs.add(tab)
            tabBox.addView(tab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply { setMargins(dp(10), dp(3), dp(8), dp(3)) })
        }

        play = Yorha.text(this, "", 15f, Yorha.PAPER, true, 0.18f)
        play.gravity = Gravity.CENTER
        play.setBackgroundColor(Yorha.INK_DEEP)
        play.setOnClickListener { Sfx.ok(); onPlay() }

        headerStatus = Yorha.text(this, "", 11f, Yorha.INK_SOFT, true, 0.1f)
        root.addView(DotBorder(this))

        // Right pane: the page.
        scroll = ScrollView(this)
        scroll.isVerticalScrollBarEnabled = false
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(10), dp(8), dp(14), dp(14))
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        paper = PaperDrawable()
        val bg = android.view.View(this)
        bg.background = paper
        val frame = android.widget.FrameLayout(this)
        frame.addView(bg, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        glitchTargets = listOf(header, left, scroll)
        setContentView(frame)
        // Draw under the camera cutout's sides, but keep the controls clear of it.
        root.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(insets.systemWindowInsetLeft, 0, insets.systemWindowInsetRight, 0)
            insets
        }
        showPage(if (hasAccess() && dataReady()) 0 else 3)
    }

    private fun showPage(index: Int) {
        page = index
        for ((k, tab) in tabs.withIndex()) {
            val on = k == index
            tab.text = "■  " + pageNames[k].first
            tab.setTextColor(if (on) Yorha.PAPER else Yorha.INK)
            tab.setBackgroundColor(if (on) Yorha.INK else Yorha.PAPER_DARK)
        }
        content.removeAllViews()
        driverName = null
        rows.title(content, pageNames[index].first)
        when (pageNames[index].second) {
            "game" -> pageGame()
            "display" -> {
                for (k in listOf("RESOLUTION", "NX_STRETCH", "GRAPHICS", "NX_FPS_CAP", "NX_SHADOWS",
                        "NX_NIER_MIN_SCALE", "NX_DISABLE_BLOOM", "NX_MIN_RENDERER", "NX_SHOW_FPS")) optionRow(content, k)
                if (option("NX_SHOW_FPS").pick == 1) for (k in statKeys) optionRow(content, k)
                for (k in listOf("NX_UPLOAD_RING_MB", "NX_BCN_LAYER")) optionRow(content, k)
            }
            "controls" -> pageControls()
            "data" -> pageData()
            else -> pageSystem()
        }
        scroll.scrollTo(0, 0)
        content.alpha = 0f
        content.translationX = dp(14).toFloat()
        content.animate().alpha(1f).translationX(0f).setDuration(220).start()
    }

    private fun pageGame() {
        (play.parent as? ViewGroup)?.removeView(play)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        lp.setMargins(0, dp(14), 0, 0)
        content.addView(play, lp)
        rows.actions(content, t("Paquete del juego", "Game pack"),
                t("Forzar reconstrucción", "Force rebuild") to { confirmRebuild(true) })
        rows.note(content, t("Úsalo tras actualizar la app. Reutiliza los archivos extraídos.",
                "Use this after updating the app. It reuses your extracted files."))
    }

    private fun showFolderLayout() {
        val view = TextView(this).apply {
            text = "NieR Automata/\n" +
                    "├── extract/romfs/data000.cpk\n" +
                    "├── exefs/\n" +
                    "│   ├── main\n" +
                    "│   ├── main.npdm\n" +
                    "│   ├── subsdk0\n" +
                    "│   └── sdk\n" +
                    "└── runtime-pack/\n" +
                    "    ├── pack.tsv\n" +
                    "    ├── main.patched.bin\n" +
                    "    └── shaders/v-…/dmsh_vk.lib\n\n" +
                    t("El paquete de módulos nativos y la biblioteca Vulkan se generan al preparar los datos.",
                      "The native module pack and Vulkan shader library are generated during preparation.")
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 14f
            setTextColor(Yorha.INK_DEEP)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle(t("Estructura de carpetas", "Folder layout"))
            .setView(view)
            .setPositiveButton(t("Cerrar", "Close"), null)
            .show()
    }

    private fun pageGameFiles() {
        rows.actions(content, t("Datos del juego", "Game data"),
                t("Actualizar", "Refresh") to { refresh() },
                t("Ver carpetas", "Folder layout") to { showFolderLayout() })
        val access = hasAccess()
        val ready = access && dataReady()
        if (!ready) rows.note(content, statusText(), Yorha.WARN)
        rows.section(content, t("Archivos del juego", "Game files"))
        val base = gameName(false)
        val upd = gameName(true)
        rows.slot(content, t("Juego base", "Base game"),
                if (readable(gameUri(false))) base else t("Falta", "Missing"), readable(gameUri(false)),
                t("Elegir", "Choose")) { pick(PICK_BASE, "*/*", false) }
        rows.slot(content, t("Actualización 1.0.3", "Update 1.0.3"),
                if (readable(gameUri(true))) upd else t("Falta", "Missing"), readable(gameUri(true)),
                t("Elegir", "Choose")) { pick(PICK_UPDATE, "*/*", false) }
        rows.slot(content, t("Claves", "Keys"),
                if (hasKeys()) "prod.keys" else t("Faltan", "Missing"), hasKeys(),
                t("Elegir", "Choose")) { pick(PICK_KEYS, "*/*", true) }
        rows.slot(content, t("Datos preparados", "Prepared data"),
                if (ready) dataDir().path else t("Sin preparar", "Not prepared"), ready,
                if (ready) t("Rehacer", "Redo") else t("Preparar", "Prepare")) {
            withAccess {
                if (hasImport()) confirmRebuild(ready)
                else if (readable(gameUri(false)) && readable(gameUri(true)) && hasKeys()) prepare() else nextStep()
            }
        }
    }

    private fun pageControls() {
        for (k in listOf("NX_TOUCH_SHOW", "NX_TOUCH_HIDE", "NX_TOUCH_SIZE", "NX_TOUCH_OPACITY",
                "NX_STICK_SENSITIVITY", "NX_CAMERA_SENSITIVITY", "NX_GAMEPAD_LAYOUT")) optionRow(content, k)
        rows.actions(content, t("Posición de los controles", "Controls position"), t("Mover", "Move") to {
            withAccess {
                save()
                startActivity(Intent(this, ControlsEditor::class.java))
            }
        })
    }

    private fun pageData() {
        rows.actions(content, t("Paquete del juego", "Game pack"),
                t("Forzar reconstrucción", "Force rebuild") to { confirmRebuild(true) })
        rows.actions(content, t("Partidas guardadas", "Saves"),
                t("Importar", "Import") to { withAccess { askImport() } },
                t("Exportar", "Export") to { withAccess { exportSaves() } })
        rows.actions(content, "Mods",
                t("Instalar", "Install") to { withAccess { pick(PICK_MOD, "*/*", false) } },
                t("Gestionar", "Manage") to { withAccess { manageMods() } })
        pageGameFiles()
    }

    private fun pageSystem() {
        optionRow(content, "language")
        rows.section(content, t("Driver de GPU", "GPU driver"))
        val name = Yorha.text(this, "", 13f, Yorha.INK_DEEP, true)
        driverName = name
        rows.info(content, t("Driver activo", "Active driver"), name)
        showDriver()
        rows.actions(content, t("Driver personalizado", "Custom driver"),
                t("Importar", "Import") to { pick(PICK_DRIVER, "*/*", false) },
                t("Quitar", "Remove") to { removeDriver() })
        rows.section(content, t("Otros", "Other"))
        optionRow(content, "NX_DEBUG")
        rows.actions(content, t("Animación de compilación", "Compiling animation"),
                t("Probar animación de compilación", "Test Compiling animation") to {
                    startActivity(Intent(this, ImportActivity::class.java).putExtra(ImportActivity.EXTRA_TEST, true))
                })
        rows.actions(content, t("Registros de depuración", "Debug logs"),
                t("Exportar registros", "Export logs") to { withAccess { if (config["NX_DEBUG"] == "1") exportDebugLog() else exportLogs() } })
    }

    private fun statusText(): String {
        if (!hasAccess()) return t("Hace falta el permiso de acceso a todos los archivos para leer los datos del juego.",
                "All-files access is needed to read the game data.")
        return when {
            dataReady() -> Lang.f("Datos listos: %s", "Data ready: %s", dataDir().path)
            hasImport() -> t("Juego ya extraído. Toca Preparar; no hace falta el NSP.",
                    "Game already extracted. Tap Prepare; no NSP is needed.")
            !readable(gameUri(false)) -> t("Elige tu juego base de NieR:Automata The End of YoRHa Edition (.xci o .nsp, " +
                    "juego base de EE. UU.), luego la actualización 1.0.3 y tus claves. La app prepara el juego una sola " +
                    "vez (unos 12 GB en el almacenamiento).",
                    "Choose your NieR:Automata The End of YoRHa Edition base game (.xci or .nsp, the US base game), then " +
                            "update 1.0.3 and your keys. The app prepares the game once (about 12 GB of storage).")
            !readable(gameUri(true)) -> Lang.f("Juego base: %s. Falta la actualización 1.0.3 (.nsp, v131072).",
                    "Base game: %s. Update 1.0.3 (.nsp, v131072) is missing.", gameName(false))
            !hasKeys() -> t("Falta tu prod.keys (y title.keys si tu volcado lo necesita).",
                    "Your prod.keys (and title.keys, if your dump needs it) is missing.")
            else -> Lang.f("Listo para preparar: %s + %s. Copia el juego con su actualización a Almacenamiento " +
                    "interno/%s y crea el paquete de código y shaders Vulkan.",
                    "Ready to prepare: %s + %s. It writes the game with its update to Internal storage/%s and creates " +
                            "the native-code and Vulkan shader pack.", gameName(false), gameName(true), DATA)
        }
    }

    private var searching = false

    private fun findFiles() {
        if (searching || !hasAccess() || (hasImport() && dataReady())) return
        searching = true
        val context = applicationContext
        Thread {
            val changed = try { DataFinder.run(context, dataDir()) } catch (e: Exception) { false }
            runOnUiThread {
                searching = false
                if (changed && !isDestroyed) {
                    android.widget.Toast.makeText(this, t("Archivos encontrados y ordenados",
                            "Game files found and put in place"), android.widget.Toast.LENGTH_SHORT).show()
                    refresh()
                }
            }
        }.start()
    }

    private fun refresh() {
        if (!::play.isInitialized) return
        if (hasAccess()) ShaderPack.migrate(dataDir())
        load()
        if (hasAccess() && dataReady()) SaveFiles.convertExistingSaves()
        for (o in options) {
            var v = config[o.key]
            if (o.key == "RESOLUTION" && v == null) {
                val r = config["resolution"]
                v = when {
                    config["NX_HANDHELD"] == "0" -> "1080p"
                    r != null && r.contains("360") -> "360p"
                    r != null && r.contains("480") -> "480p"
                    else -> "720p"
                }
            }
            val at = o.values.indexOf(v)
            if (at >= 0) o.pick = at
        }
        val access = hasAccess()
        val ready = access && dataReady()
        play.text = when {
            !access -> t("Dar permiso", "Grant access")
            ready -> t("Jugar", "Play")
            hasImport() -> t("Preparar", "Prepare")
            !readable(gameUri(false)) -> t("Elegir juego", "Choose game")
            !readable(gameUri(true)) -> t("Elegir actualización", "Choose update")
            !hasKeys() -> t("Elegir claves", "Choose keys")
            else -> t("Preparar", "Prepare")
        }.uppercase(Locale.ROOT)
        headerStatus.text = (if (ready) "■ " + t("LISTO", "READY") else "□ " + t("SIN PREPARAR", "NOT READY"))
        headerStatus.setTextColor(if (ready) Yorha.INK_DEEP else Yorha.WARN)
        showPage(page)
    }

    private fun dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)

    private fun tell(title: String, message: String) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert).setTitle(title)
                .setMessage(message).setPositiveButton("OK", null).show()
    }

    // ---- saves ---------------------------------------------------------------------------------------------------

    private fun askImport() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle(t("Importar partidas", "Import saves"))
                .setMessage(t("Elige un archivo ZIP o una carpeta con partidas de NieR Automata (los archivos GameData y " +
                        "SlotData_0, SlotData_1..., de Switch o de PC .dat: se convierten automáticamente). Antes se " +
                        "guarda una copia de tus partidas actuales.",
                        "Pick a ZIP file or a folder with NieR Automata saves (the GameData and SlotData_0, " +
                                "SlotData_1... files, from Switch or PC .dat: converted automatically). Your current " +
                                "saves are copied aside first."))
                .setPositiveButton(t("Archivo ZIP", "ZIP file")) { _: DialogInterface, _: Int ->
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    i.addCategory(Intent.CATEGORY_OPENABLE)
                    i.type = "*/*"
                    i.putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed",
                            "application/octet-stream"))
                    startActivityForResult(i, PICK_ZIP)
                }
                .setNeutralButton(t("Carpeta", "Folder")) { _: DialogInterface, _: Int ->
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER)
                }
                .setNegativeButton(t("Cancelar", "Cancel"), null)
                .show()
    }

    private fun importSaves(request: Int, uri: Uri) {
        try {
            val r = if (request == PICK_ZIP) SaveFiles.importZip(contentResolver, uri)
            else SaveFiles.importTree(contentResolver, uri)
            if (r == null) {
                tell(t("No hay partidas", "No saves found"),
                        t("Ahí no encontré partidas de NieR Automata: busca los archivos GameData o SlotData_0, " +
                                "SlotData_1... (en formato Switch o de PC .dat)",
                                "No NieR Automata saves there: look for the GameData or SlotData_0, SlotData_1... " +
                                        "files (Switch or PC .dat format)."))
                return
            }
            val kept = if (r.backup == null) "" else Lang.f("\n\nTus partidas anteriores quedaron en user/%s.",
                    "\n\nYour previous saves are in user/%s.", r.backup)
            val pcNote = if (r.converted > 0) t("\n\nSe convirtieron partidas de PC al formato de Switch automáticamente.",
                    "\n\nPC saves were automatically converted to Switch format.") else ""
            tell(t("Partidas importadas", "Saves imported"),
                    Lang.f("%d archivos (%s). El juego los carga en su próximo inicio.",
                            "%d files (%s). The game loads them at its next start.", r.files,
                            TextUtils.join(", ", r.saves)) + pcNote + kept)
        } catch (e: Exception) {
            tell(t("No se pudo importar", "Import failed"), e.message.toString())
        }
    }

    private fun exportSaves() {
        try {
            val out = SaveFiles.export()
            if (out == null) {
                tell(t("No hay partidas", "No saves"), t("Todavía no hay partidas guardadas.", "There are no saves yet."))
                return
            }
            // Listed at once by the file pickers and the Files app (written straight to disk, it would wait for a scan).
            android.media.MediaScannerConnection.scanFile(this, arrayOf(out.path), null, null)
            tell(t("Partidas exportadas", "Saves exported"),
                    Lang.f("Guardadas en Descargas/%s. Se importan tal cual con el botón Importar.",
                            "Saved to Download/%s. The Import button takes it back as is.", out.name))
        } catch (e: Exception) {
            tell(t("No se pudo exportar", "Export failed"), e.message.toString())
        }
    }

    // ---- mods ----------------------------------------------------------------------------------------------------

    // A ZIP or a .cpk, copied in on a thread of its own (a mod can be large) behind a dialog that waits for it.
    private fun installMod(uri: Uri) {
        val name = displayName(uri)
        val lower = name.lowercase(Locale.ROOT)
        if (!lower.endsWith(".zip") && !lower.endsWith(".cpk")) {
            tell(t("No es un mod", "Not a mod"), t("Elige el archivo ZIP de un mod (con una carpeta romfs dentro) o un " +
                    "archivo .cpk que reemplace uno del juego.",
                    "Choose a mod's ZIP file (with a romfs folder inside) or a .cpk file that replaces one of the game's."))
            return
        }
        val wait = AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert).setTitle("Mods")
                .setMessage(t("Instalando el mod…", "Installing the mod…")).setCancelable(false).show()
        Thread {
            var result: Mods.Result? = null
            var error: String? = null
            try {
                result = if (lower.endsWith(".zip")) Mods.installZip(contentResolver, uri, name)
                else Mods.installCpk(contentResolver, uri, name)
            } catch (e: Exception) {
                error = e.message.toString()
            }
            val done = result
            val failed = error
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread  // the home screen closed while the mod was copied
                wait.dismiss()
                when {
                    failed != null -> tell(t("No se pudo instalar", "Install failed"), failed)
                    done == null -> tell(t("No es un mod", "Not a mod"),
                            t("Ese ZIP no tiene una carpeta romfs. Un mod lleva los archivos que reemplaza en romfs/, " +
                                    "con las mismas rutas que los del juego.",
                                    "That ZIP has no romfs folder. A mod holds the files it replaces under romfs/, " +
                                            "with the same paths as the game's."))
                    else -> tell(t("Mod instalado", "Mod installed"),
                            Lang.f("%d archivos en mods/%s. El juego lo carga en su próximo inicio.",
                                    "%d files in mods/%s. The game loads it at its next start.", done.files, done.folder))
                }
            }
        }.start()
    }

    // The mods in mods/, each with a check box: on (Name) or off (_Name, which the runtime skips).
    private fun manageMods() {
        val mods = Mods.list()
        if (mods.isEmpty()) {
            tell(t("No hay mods", "No mods"), Lang.f("Todavía no hay mods. Instala un ZIP o un .cpk, o copia cada mod a " +
                    "Almacenamiento interno/%s/mods/<nombre>/romfs/ (con las mismas rutas que los archivos del juego).",
                    "No mods yet. Install a ZIP or a .cpk, or copy each mod to Internal storage/%s/mods/<n>/romfs/ " +
                            "(the same paths as the game's files).", DATA))
            return
        }
        val names = Array(mods.size) { mods[it].name }
        val on = BooleanArray(mods.size) { mods[it].on }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle(t("Mods activos", "Active mods"))
                .setMultiChoiceItems(names, on) { _: DialogInterface, which: Int, checked: Boolean -> on[which] = checked }
                .setPositiveButton(t("Aplicar", "Apply")) { _: DialogInterface, _: Int ->
                    val failed = ArrayList<String>()
                    for (k in mods.indices) if (!Mods.setOn(mods[k], on[k])) failed.add(mods[k].name)
                    if (failed.isNotEmpty())
                        tell("Mods", Lang.f("No se pudo renombrar la carpeta de un mod: %s",
                                "A mod folder could not be renamed: %s", TextUtils.join(", ", failed)))
                }
                .setNegativeButton(t("Cancelar", "Cancel"), null)
                .show()
    }

    // ---- GPU driver (libadrenotools / Turnip) --------------------------------------------------------------------

    private fun driverDir(): File = File(filesDir, "gpu_driver").also { it.mkdirs() }

    private fun activeDriver(): String {
        val active = File(driverDir(), "active.txt")
        if (!active.exists()) return ""
        return try {
            BufferedReader(FileReader(active)).use { it.readLine()?.trim() ?: "" }
        } catch (e: Exception) {
            ""
        }
    }

    private fun showDriver() {
        val a = activeDriver()
        driverName?.text = if (a.isEmpty()) t("del sistema", "system") else a
    }

    private fun removeDriver() {
        driverDir().listFiles()?.forEach { it.delete() }
        showDriver()
        Toast.makeText(this, t("Driver del sistema activado", "System driver restored"), Toast.LENGTH_LONG).show()
    }

    private fun copyStream(input: InputStream, dest: File) {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(65536)
            var n = input.read(buf)
            while (n > 0) {
                out.write(buf, 0, n)
                n = input.read(buf)
            }
        }
    }

    private fun importDriver(uri: Uri) {
        try {
            val picked = displayName(uri)
            val dir = driverDir()
            dir.listFiles()?.forEach { it.delete() }
            val libName: String?
            if (picked.lowercase(Locale.ROOT).endsWith(".zip")) {
                var soEntry: String? = null
                var wanted: String? = null
                ZipInputStream(contentResolver.openInputStream(uri)).use { zin ->
                    var e = zin.nextEntry
                    while (e != null) {
                        val base = File(e.name).name
                        if (!e.isDirectory) {
                            if (base == "meta.json") {
                                val bo = ByteArrayOutputStream()
                                val buf = ByteArray(8192)
                                var n = zin.read(buf)
                                while (n > 0) {
                                    bo.write(buf, 0, n)
                                    n = zin.read(buf)
                                }
                                val m = Pattern.compile("\"libraryName\"\\s*:\\s*\"([^\"]+)\"").matcher(bo.toString("UTF-8"))
                                if (m.find()) wanted = m.group(1)
                            } else if (base.endsWith(".so")) {
                                copyStream(zin, File(dir, base))
                                if (soEntry == null) soEntry = base
                            }
                        }
                        e = zin.nextEntry
                    }
                }
                libName = if (wanted != null && File(dir, wanted!!).exists()) wanted else soEntry
            } else {
                val soName: String = if (picked.endsWith(".so")) picked else "$picked.so"
                libName = soName
                contentResolver.openInputStream(uri).use { input ->
                    if (input == null) throw IOException("Cannot open selected file")
                    copyStream(input, File(dir, soName))
                }
            }
            if (libName == null) throw IOException(t("No hay ningun .so dentro", "No .so file inside"))
            FileWriter(File(dir, "active.txt")).use { it.write(libName + "\n") }
            showDriver()
            tell(t("Driver importado", "Driver imported"),
                    String.format(Locale.ROOT, t("%s\n\nCierra el juego por completo y abrelo otra vez. Para volver al driver " +
                            "del sistema pulsa Quitar.", "%s\n\nClose the game completely and start it again. To go back " +
                            "to the system driver press Remove."), libName))
        } catch (e: Exception) {
            tell(t("No se pudo importar el driver", "Driver import failed"), e.message.toString())
        }
    }

    // ---- logs ----------------------------------------------------------------------------------------------------

    private fun appendLogcat(sb: StringBuilder, cap: Int) {
        try {
            val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime", "-t", "200000"))
            val keep = ArrayDeque<String>()
            val key = Regex(" nier: | [EF] |vulkan|adreno|mali|mtk|libc|DEBUG|AndroidRuntime|tombstone|gpu", RegexOption.IGNORE_CASE)
            BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                var line = br.readLine()
                while (line != null) {
                    if (key.containsMatchIn(line) && !line.contains("ImeTracker") && !line.contains("BLASTBufferQueue")) {
                        keep.addLast(line)
                        if (keep.size > cap) keep.removeFirst()
                    }
                    line = br.readLine()
                }
            }
            for (l in keep) sb.append(l).append('\n')
        } catch (e: Exception) {
            sb.append("logcat capture error: ").append(e.message).append('\n')
        }
    }

    // Debug mode: everything (the game's whole nx.log and the one before, the device, the filtered system log) in one
    // zip, deflate level 9: opens anywhere, and text shrinks about 10x.
    private fun exportDebugLog() {
        try {
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dl.isDirectory && !dl.mkdirs()) throw IOException("cannot make $dl")
            val out = File(dl, "nier-debug-log.zip")
            val info = StringBuilder("=== NieR Automata debug log ===\n")
            info.append("App: ").append(packageManager.getPackageInfo(packageName, 0).versionName).append('\n')
            info.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" / ").append(Build.HARDWARE)
                    .append(" / ").append(Build.SOC_MODEL).append('\n')
            info.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            info.append("Date: ").append(java.util.Date()).append("\nConfig:\n")
            for ((k, v) in config) info.append("  ").append(k).append('=').append(v).append('\n')
            info.append("\n=== logcat ===\n")
            appendLogcat(info, 40000)
            java.util.zip.ZipOutputStream(FileOutputStream(out)).use { z ->
                z.setLevel(java.util.zip.Deflater.BEST_COMPRESSION)
                z.putNextEntry(java.util.zip.ZipEntry("info.txt")); z.write(info.toString().toByteArray()); z.closeEntry()
                for (name in listOf("nx.log", "nx.log.prev", "bcn_layer.log", "bcn_layer.log.prev")) {
                    val f = File(dataDir(), name)
                    if (f.canRead()) {
                        z.putNextEntry(java.util.zip.ZipEntry(name))
                        f.inputStream().use { it.copyTo(z) }
                        z.closeEntry()
                    }
                }
                // NX_SNAP_PASSES screenshots (frames/00000_d*.ppm), at most 64
                File(dataDir(), "frames").listFiles { x -> x.name.startsWith("00000_d") && x.name.endsWith(".ppm") }
                        ?.sortedBy { it.name }?.take(64)?.forEach { f ->
                            z.putNextEntry(java.util.zip.ZipEntry("frames/" + f.name))
                            f.inputStream().use { it.copyTo(z) }
                            z.closeEntry()
                        }
            }
            android.media.MediaScannerConnection.scanFile(this, arrayOf(out.path), null, null)
            Toast.makeText(this, Lang.f("Registros exportados a Descargas/%s", "Logs exported to Download/%s", out.name),
                    Toast.LENGTH_SHORT).show()
            val uri = Uri.parse("content://$packageName.logprovider${out.absolutePath}")
            val share = Intent(Intent.ACTION_SEND)
            share.type = "application/zip"
            share.putExtra(Intent.EXTRA_STREAM, uri)
            share.clipData = android.content.ClipData.newRawUri("Log", uri)
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(share, t("Compartir archivo de registros", "Share log file")))
        } catch (e: Exception) {
            tell(t("Registros de depuración", "Debug logs"), Lang.f("No se pudieron exportar los registros: %s",
                    "Could not export the logs: %s", e.message.toString()))
        }
    }

    // Download/nier-log.txt: the device, the runtime's logcat lines (its tag is the game id, "nier"), and the end of
    // nx.log (written next to the data by non-release builds); then the share sheet.
    private fun exportLogs() {
        try {
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dl.isDirectory && !dl.mkdirs()) throw IOException("cannot make $dl")
            val out = File(dl, "nier-log.txt")
            val sb = StringBuilder("=== NieR Automata Recomp Log Export ===\n")
            try {
                sb.append("App: ").append(packageManager.getPackageInfo(packageName, 0).versionName).append('\n')
            } catch (e: Exception) {
            }
            sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            sb.append("Date: ").append(java.util.Date()).append("\n\n=== logcat ===\n")
            appendLogcat(sb, 6000)
            for (name in listOf("nx.log", "nx.log.prev")) {
                val f = File(dataDir(), name)
                if (f.canRead()) {
                    sb.append("\n=== ").append(name).append(if (f.length() > LOG_TAIL) " (its last MB)" else "").append(" ===\n")
                    sb.append(tail(f, LOG_TAIL))
                }
            }
            FileWriter(out).use { it.write(sb.toString()) }
            android.media.MediaScannerConnection.scanFile(this, arrayOf(out.path), null, null)
            Toast.makeText(this, Lang.f("Registros exportados a Descargas/%s", "Logs exported to Download/%s", out.name),
                    Toast.LENGTH_SHORT).show()
            val logUri = Uri.parse("content://$packageName.logprovider${out.absolutePath}")
            val share = Intent(Intent.ACTION_SEND)
            share.type = "text/plain"
            share.putExtra(Intent.EXTRA_STREAM, logUri)
            share.putExtra(Intent.EXTRA_SUBJECT, "NieR Automata debug log")
            share.clipData = android.content.ClipData.newRawUri("Log", logUri)
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(share, t("Compartir archivo de registros", "Share log file")))
        } catch (e: Exception) {
            tell(t("Registros de depuración", "Debug logs"), Lang.f("No se pudieron exportar los registros: %s",
                    "Could not export the logs: %s", e.message.toString()))
        }
    }

    // ---- results -------------------------------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == PREPARE) {
            refresh()
            return
        }
        if (result != RESULT_OK || data == null) return
        if (request == PICK_KEYS) {
            onKeysPicked(data)
            refresh()
            return
        }
        val uri = data.data ?: return
        when (request) {
            PICK_BASE, PICK_UPDATE -> {
                onGamePicked(uri, request == PICK_UPDATE)
                refresh()
            }
            PICK_DRIVER -> importDriver(uri)
            PICK_MOD -> installMod(uri)
            PICK_ZIP, PICK_FOLDER -> importSaves(request, uri)
        }
    }

    // What the other activities of the app (ImportActivity, ControlsEditor, Mods, SaveFiles) take from the launcher.
    companion object {
        const val DATA = "NieR Automata"

        private const val PICK_ZIP = 1
        private const val PICK_FOLDER = 2
        private const val PICK_MOD = 4
        private const val PICK_DRIVER = 5
        private const val PICK_BASE = 6
        private const val PICK_UPDATE = 7
        private const val PICK_KEYS = 8
        private const val PREPARE = 9
        private const val LOG_TAIL = 1 shl 20  // the end of nx.log that goes in (the file grows with every run)

        @JvmStatic fun dataDir(): File = File(Environment.getExternalStorageDirectory(), DATA)

        @JvmStatic fun keysFile(c: Context, name: String): File = File(File(c.filesDir, "keys"), name)

        // config.txt: KEY=value lines, in order.
        @JvmStatic fun readConfig(f: File): MutableMap<String, String> {
            val out = LinkedHashMap<String, String>()
            if (!f.canRead()) return out
            try {
                BufferedReader(FileReader(f)).use { r ->
                    var line = r.readLine()
                    while (line != null) {
                        val s = line.trim()
                        val eq = s.indexOf('=')
                        if (eq > 0) out[s.substring(0, eq)] = s.substring(eq + 1)
                        line = r.readLine()
                    }
                }
            } catch (e: Exception) {
            }
            return out
        }

        @JvmStatic fun writeConfig(f: File, config: Map<String, String>): Boolean = try {
            FileWriter(f).use { w -> for ((k, v) in config) w.write("$k=$v\n") }
            true
        } catch (e: Exception) {
            false
        }

        // The end of a text file, at most `max` bytes, from the start of a line.
        private fun tail(f: File, max: Int): String {
            RandomAccessFile(f, "r").use { r ->
                val start = maxOf(0L, r.length() - max)
                val buf = ByteArray((r.length() - start).toInt())
                r.seek(start)
                r.readFully(buf)
                val s = String(buf, Charsets.UTF_8)
                val nl = if (start > 0) s.indexOf('\n') else -1
                return if (nl >= 0) s.substring(nl + 1) else s
            }
        }
    }
}
