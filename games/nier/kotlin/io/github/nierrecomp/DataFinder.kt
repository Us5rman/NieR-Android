package io.github.nierrecomp

import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File

/**
 * Finds NieR files left elsewhere on the phone. Extracted folders are moved (renamed, never copied or
 * overwritten) into the data folder; dumps and keys are only remembered.
 */
object DataFinder {
    private val skip = setOf("Android", "runtime-pack", "runtime-work", "user")

    /** True when anything changed. Call off the UI thread. */
    fun run(context: Context, data: File): Boolean {
        val shared = Environment.getExternalStorageDirectory()
        val downloads = File(shared, Environment.DIRECTORY_DOWNLOADS)
        val folders = listOf(data, downloads, shared).asSequence()
                .flatMap { root -> root.walkTopDown().maxDepth(4)
                        .onEnter { it.name !in skip && !it.name.startsWith(".") }
                        .filter { it.isDirectory } }
        var changed = false

        val exefs = File(data, "exefs")
        if (!File(exefs, "main").isFile || !File(exefs, "main.npdm").isFile) {
            folders.firstOrNull { File(it, "main").isFile && Titles.supported(Titles.read(File(it, "main.npdm"))) }
                    ?.let { from ->
                        val modules = from.listFiles().orEmpty().filter {
                            it.name in setOf("main", "main.npdm", "rtld", "sdk") || it.name.startsWith("subsdk")
                        }
                        changed = move(modules, exefs) || changed
                    }
        }

        val romfs = File(data, "extract/romfs")
        if (!File(romfs, "data000.cpk").isFile) {
            // Only a folder called romfs is moved whole, so unrelated files never travel with it.
            folders.firstOrNull { it.name.equals("romfs", true) && File(it, "data000.cpk").isFile &&
                    File(it, "data014.cpk").isFile }
                    ?.let { changed = move(it.listFiles().orEmpty().toList(), romfs) || changed }
        }

        val prefs = context.getSharedPreferences("game", Context.MODE_PRIVATE)
        val files = downloads.listFiles().orEmpty().filter { it.isFile }
        val dumps = files.filter {
            val name = it.name.lowercase()
            (name.endsWith(".nsp") || name.endsWith(".xci")) && (name.contains("nier") ||
                    name.contains(Titles.US.take(12).lowercase()) || name.contains(Titles.ASIA.take(12).lowercase()))
        }
        fun remember(key: String, file: File?) {
            if (file == null || prefs.contains("${key}_uri")) return
            prefs.edit().putString("${key}_uri", Uri.fromFile(file).toString())
                    .putString("${key}_name", file.name).apply()
            changed = true
        }
        remember("update", dumps.firstOrNull { it.length() < (1L shl 30) })
        remember("base", dumps.firstOrNull { it.length() >= (1L shl 30) })

        for (name in listOf("prod.keys", "title.keys")) {
            val target = Launcher.keysFile(context, name)
            val found = files.firstOrNull { it.name.equals(name, true) && it.length() < (1 shl 20) } ?: continue
            if (target.length() == 0L) {
                found.copyTo(target, overwrite = true)
                changed = true
            }
        }
        return changed
    }

    private fun move(files: List<File>, into: File): Boolean {
        if (files.isEmpty() || !(into.isDirectory || into.mkdirs())) return false
        var moved = false
        for (file in files) {
            val target = File(into, file.name)
            if (!target.exists() && file.renameTo(target)) moved = true
        }
        return moved
    }
}
