package io.github.nierrecomp;

import android.app.ActivityManager;
import android.content.Context;
import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Prepares native code and Vulkan shader artifacts from NieR's imported ExeFS/RomFS. It uses the
 * upstream packer assets shipped with the APK and the app's JNI bridge to embedded CPython.
 */
public final class ShaderPack {
    private static final Pattern VERSION_TOKEN = Pattern.compile("[0-9a-f]{16}");
    private static final String READY_FILE = ".runtime-ready";
    private static final int LOG_TAIL_BYTES = 8192;

    private static boolean nativeLibraryLoaded;
    private static String initializedPythonHome;

    private ShaderPack() {}

    /** Renames the folders of earlier builds so existing packs and caches are kept. */
    public static void migrate(File data) {
        String[][] names = {{"peanuts-pack", "runtime-pack"}, {"peanuts-work", "runtime-work"}};
        for (String[] n : names) {
            File from = new File(data, n[0]), to = new File(data, n[1]);
            if (from.isDirectory() && !to.exists()) from.renameTo(to);
        }
    }

    /** Removes everything generated from the extracted game. exefs/, extract/ and saves are never touched. */
    public static synchronized void clean(Context context, File data) throws IOException {
        migrate(data);
        File work = new File(data, "runtime-work"), learned = new File(context.getFilesDir(), "learned");
        learned(work, learned, "split-resume");
        learned(work, learned, "results");
        deleteTree(new File(data, "runtime-pack"));
        deleteTree(new File(data, "runtime-work"));
        deleteTree(new File(context.getFilesDir(), "dump"));
    }

    /** Receives stable phase names: runtime, code, split, vulkan, and pack. */
    public interface StageListener {
        void onStageChanged(String stage, String message);
    }

    /** Successful output locations. */
    public static final class Result {
        public final File packDir;
        public final File metadataFile;
        public final File workDir;

        private Result(File packDir, File workDir) {
            this.packDir = packDir;
            this.metadataFile = new File(packDir, "pack.tsv");
            this.workDir = workDir;
        }
    }

    /** Failure at a named stage; tool-stage errors identify their persistent log file. */
    public static final class PreparationException extends IOException {
        public final String stage;
        public final File logFile;

        private PreparationException(String stage, String message, File logFile, Throwable cause) {
            super(message + (logFile == null ? "" : " (log: " + logFile.getAbsolutePath() + ")"), cause);
            this.stage = stage;
            this.logFile = logFile;
        }
    }

    /**
     * Prepare dataDir/runtime-pack from the imported NieR data. Call on a worker thread; each
     * native tool call blocks until that stage finishes.
     */
    public static synchronized Result prepare(Context context, File dataDir, StageListener listener)
            throws PreparationException {
        if (context == null) throw failure("runtime", "Context is required", null, null);
        if (dataDir == null) throw failure("input", "Data directory is required", null, null);

        final File data;
        try {
            data = dataDir.getCanonicalFile();
        } catch (IOException e) {
            throw failure("input", "Cannot resolve the imported data directory", null, e);
        }

        migrate(data);
        File work = new File(data, "runtime-work");
        File logs = new File(work, "logs");
        File tmp = new File(work, "tmp");
        File pack = new File(data, "runtime-pack");
        File pkg = new File(work, "pkg");
        File cache = new File(work, "cache");
        // What earlier runs worked out, per game file and per shader. It lives in app storage (much faster
        // than shared storage for small files) and outlives Force rebuild; the tools check each entry.
        File learned = new File(context.getFilesDir(), "learned");
        File splitResume = learned(work, learned, "split-resume");
        File shaderResults = learned(work, learned, "results");
        if (!mkdirs(logs) || !mkdirs(tmp) || !mkdirs(pkg) || !mkdirs(cache)) {
            throw failure("workspace", "Cannot create workspace under " + work, null, null);
        }

        File exefs = new File(data, "exefs");
        File romfs = new File(new File(data, "extract"), "romfs");
        File main = new File(exefs, "main");
        if (!exefs.isDirectory() || !main.isFile() || !new File(exefs, "main.npdm").isFile()
                || !romfs.isDirectory()) {
            throw failure("input", "Expected imported data/exefs/{main,main.npdm} and data/extract/romfs; found exefs="
                    + exefs + ", romfs=" + romfs, new File(logs, "input.log"), null);
        }

        // App-private storage supports symlinks, shared storage does not: this avoids copying the whole RomFS.
        try {
            deleteTree(new File(work, "dump"));   // the copy made by earlier builds
        } catch (IOException ignored) {
            // Only reclaims space.
        }
        String gameId = Titles.of(data);
        if (!Titles.supported(gameId)) {
            throw failure("input", "This release is not supported (title " + (gameId.isEmpty() ? "unreadable" : gameId)
                    + "). Supported: US and Asia.", null, null);
        }

        File dump = new File(context.getFilesDir(), "dump");
        File base = new File(dump, "base");
        if (!mkdirs(base)) throw failure("dump", "Cannot create synthetic dump folder " + base, null, null);
        try {
            linkOrCopy(exefs, new File(base, "exefs"));
            linkOrCopy(romfs, new File(base, "romfs"));
            if (!new File(base, "exefs/main").isFile() || !new File(base, "romfs").isDirectory()) {
                throw new IOException("synthetic base/exefs or base/romfs is not resolvable");
            }
        } catch (IOException e) {
            throw failure("dump", "Cannot prepare synthetic dump " + dump + ": " + e.getMessage(),
                    new File(logs, "dump.log"), e);
        }

        File repo;
        try {
            notify(listener, "runtime", "Validating and extracting staged assets");
            repo = installRuntime(context.getApplicationContext(), logs);
            initializeNative(new File(repo.getParentFile(), "python"), logs);
        } catch (IOException | RuntimeException | UnsatisfiedLinkError e) {
            if (e instanceof PreparationException) throw (PreparationException) e;
            throw failure("runtime", "runtime is unavailable: " + e.getMessage(),
                    new File(logs, "native-init.log"), e);
        }

        File splitMap = new File(pkg, "shader_map.tsv");
        File splitFacts = new File(pkg, "shader_facts.tsv");
        File splitPairs = new File(pkg, "shader_pairs.tsv");
        File psoPairs = new File(pkg, "pso_pairs.tsv");

        runTool("code", "scripts/pack_android.py", strings(dump.getAbsolutePath(), "--version", "0", "--out",
                        pack.getAbsolutePath(), "--code-only", "-j", "1", "--in-process"),
                new LinkedHashMap<String, String>(), repo, logs, listener);

        Map<String, String> splitEnv = new LinkedHashMap<>();
        splitEnv.put("DM_GAME", gameId);
        splitEnv.put("DM_SPLIT_TARGETED", "1");
        // shader_split.py reads J (not DM_SPLIT_J) for its worker count.
        // Parallel workers: separate processes, run through the system linker (app files are not executable).
        int workers = workerCount(context);
        File workerProgram = new File(repo.getParentFile(), "python/bin/nxpack_worker");
        String worker = workerProgram.isFile()
                ? "/system/bin/linker64 '" + workerProgram.getAbsolutePath() + "'" : "";
        String libraries = context.getApplicationInfo().nativeLibraryDir;
        splitEnv.put("J", Integer.toString(worker.isEmpty() ? 1 : workers));
        splitEnv.put("DM_SPLIT_WORKER", worker);
        splitEnv.put("LD_LIBRARY_PATH", libraries);
        splitEnv.put("DM_SPLIT_RESUME", splitResume.getAbsolutePath());
        // NieR keeps every NVN shader in data000.cpk (import/nier_shaders.cpp, the old importer, read nothing
        // else), so the splitter gets a RomFS holding only that file instead of all of the game's.
        File fullRomfs = new File(base, "romfs");
        File shaderRomfs = new File(dump, "shader-romfs");
        boolean narrowed = false;
        try {
            deleteTree(shaderRomfs);
            File data000 = new File(romfs, "data000.cpk");
            if (data000.isFile() && mkdirs(shaderRomfs)) {
                Files.createSymbolicLink(new File(shaderRomfs, "data000.cpk").toPath(),
                        data000.getCanonicalFile().toPath());
                narrowed = true;
            }
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // No link: scan everything.
        }
        List<String> splitArgs = strings((narrowed ? shaderRomfs : fullRomfs).getAbsolutePath(),
                new File(new File(base, "exefs"), "main").getAbsolutePath(), pkg.getAbsolutePath(),
                splitMap.getAbsolutePath(), splitFacts.getAbsolutePath(), splitPairs.getAbsolutePath(),
                psoPairs.getAbsolutePath());
        try {
            runTool("split", "packer/shader_split.py", splitArgs, splitEnv, repo, logs, listener);
        } catch (PreparationException e) {
            if (!narrowed) throw e;
            splitArgs.set(0, fullRomfs.getAbsolutePath());
            runTool("split", "packer/shader_split.py", splitArgs, splitEnv, repo, logs, listener);
        }

        // The split writes its tables beside the package; the compiler reads them from the game's profile.
        // A release without committed tables (Asia) only has them after this copy.
        try {
            if (splitMap.length() == 0) throw new IOException("the split listed no shaders");
            File profile = new File(repo, "games/" + gameId);
            for (File table : new File[] {splitMap, splitFacts, splitPairs, psoPairs}) {
                if (table.isFile()) {
                    Files.copy(table.toPath(), new File(profile, table.getName()).toPath(),
                            StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            throw failure("split", "Cannot hand the shader tables to the compiler: " + e.getMessage(),
                    new File(logs, "split.log"), e);
        }

        Map<String, String> vkEnv = new LinkedHashMap<>();
        vkEnv.put("DM_GAME", gameId);
        vkEnv.put("XLATE", "libdmsh_xlate.so");
        vkEnv.put("SPIRV_VAL", "libSPIRV-Tools-shared.so");
        vkEnv.put("DMSH_VK_RESULTS", shaderResults.getAbsolutePath());
        vkEnv.put("DMSH_VK_ZSTD_LEVEL", "3");
        vkEnv.put("DMSH_VK_PROCS", "1");
        vkEnv.put("DMSH_VK_XLATE_J", "1");
        vkEnv.put("J", Integer.toString(workers));
        vkEnv.put("DMSH_VK_WORKER", worker);
        vkEnv.put("DMSH_VK_WORKERS", Integer.toString(worker.isEmpty() ? 1 : workers));
        vkEnv.put("LD_LIBRARY_PATH", libraries);
        vkEnv.put("WORK", tmp.getAbsolutePath());
        runTool("vulkan", "packer/vk_android_build.py", strings("--target", "vulkan", pkg.getAbsolutePath(),
                        cache.getAbsolutePath()), vkEnv, repo, logs, listener);

        Map<String, String> packEnv = new LinkedHashMap<>();
        packEnv.put("J", "1");
        runTool("pack", "scripts/pack_android.py", strings(dump.getAbsolutePath(), "--version", "0", "--out",
                        pack.getAbsolutePath(), "--shader-cache", cache.getAbsolutePath(), "--shader-pkg",
                        pkg.getAbsolutePath(), "--keep-code", "-j", "1", "--in-process", "--made-by",
                        "app nier-android"), packEnv, repo, logs, listener);

        if (!new File(pack, "pack.tsv").isFile()) {
            File log = new File(logs, "pack.log");
            throw failure("pack", "pack command succeeded but did not create " + new File(pack, "pack.tsv"), log, null);
        }
        notify(listener, "pack", "Runtime pack ready at " + pack.getAbsolutePath());
        return new Result(pack, work);
    }

    private static File installRuntime(Context context, File logs) throws IOException {
        String version;
        AssetManager assets = context.getAssets();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                assets.open("pack/version.txt"), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            version = line == null ? "" : line.trim();
        }
        if (!VERSION_TOKEN.matcher(version).matches()) {
            throw new IOException("assets/pack/version.txt must contain a 16-character lowercase hexadecimal version token");
        }

        File root = new File(context.getFilesDir(), "pack").getCanonicalFile();
        if (!mkdirs(root)) throw new IOException("cannot create runtime asset directory " + root);
        File destination = new File(root, version);
        File[] old = root.listFiles();
        if (old != null) for (File dir : old) if (!dir.getName().equals(version)) deleteTree(dir);
        if (runtimeReady(destination, version)) return new File(destination, "repo");

        File staging = new File(root, version + ".tmp");
        deleteTree(staging);
        deleteTree(destination);
        if (!staging.mkdir()) throw new IOException("cannot create runtime staging directory " + staging);
        try {
            unzipAsset(assets, "pack/python.zip", new File(staging, "python"));
            unzipAsset(assets, "pack/tools.zip", new File(staging, "repo"));
            if (!new File(staging, "python").isDirectory() || !new File(staging, "repo").isDirectory()) {
                throw new IOException("runtime archives did not create python/ and repo/");
            }
            try (FileOutputStream marker = new FileOutputStream(new File(staging, READY_FILE))) {
                marker.write(version.getBytes(StandardCharsets.US_ASCII));
                marker.write('\n');
                marker.flush();
                marker.getFD().sync();
            }
            if (!staging.renameTo(destination)) throw new IOException("cannot atomically install " + staging + " as " + destination);
            } catch (IOException | RuntimeException e) {
                deleteTree(staging);
                throw e;
        }
        if (!runtimeReady(destination, version)) throw new IOException("installed runtime is incomplete at " + destination);
        return new File(destination, "repo");
    }

    private static boolean runtimeReady(File dir, String version) {
        if (!dir.isDirectory() || !new File(dir, "python").isDirectory() || !new File(dir, "repo").isDirectory()) return false;
        File marker = new File(dir, READY_FILE);
        if (!marker.isFile()) return false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(marker), StandardCharsets.US_ASCII))) {
            return version.equals(reader.readLine());
        } catch (IOException ignored) {
            return false;
        }
    }

    private static void unzipAsset(AssetManager assets, String asset, File target) throws IOException {
        if (!mkdirs(target)) throw new IOException(asset + ": cannot create " + target);
        String root = target.getCanonicalPath() + File.separator;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = assets.open(asset); ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.indexOf('\0') >= 0 || name.indexOf('\\') >= 0) {
                    throw new IOException(asset + ": invalid archive entry name");
                }
                File output = new File(target, name);
                String canonical = output.getCanonicalPath();
                if (!canonical.startsWith(root)) {
                    throw new IOException(asset + ": entry escapes its extraction directory: " + name);
                }
                if (entry.isDirectory()) {
                    if (!mkdirs(output) || !output.getCanonicalPath().startsWith(root)) {
                        throw new IOException(asset + ": cannot safely create directory entry " + name);
                    }
                } else {
                    File parent = output.getParentFile();
                    if (parent == null || !mkdirs(parent) || !parent.getCanonicalPath().startsWith(root)
                            || !output.getCanonicalPath().startsWith(root)) {
                        throw new IOException(asset + ": cannot safely create file entry " + name);
                    }
                    try (OutputStream out = new FileOutputStream(output)) {
                        int n;
                        while ((n = zip.read(buffer)) != -1) out.write(buffer, 0, n);
                    }
                }
                zip.closeEntry();
            }
        }
    }

    private static void initializeNative(File pythonHome, File logs) throws IOException {
        String home = pythonHome.getCanonicalPath();
        if (initializedPythonHome != null) {
            if (!initializedPythonHome.equals(home)) throw new IOException("native CPython is already initialized with another home");
            return;
        }
        File log = new File(logs, "native-init.log");
        try {
            if (!nativeLibraryLoaded) {
                System.loadLibrary("nxpack");
                nativeLibraryLoaded = true;
            }
            int rc = init0(home);
            if (rc != 0) {
                writeText(log, "native init0 returned " + rc + " for Python home " + home + "\n");
                throw new IOException("embedded CPython initialization failed (return " + rc + ")");
            }
            initializedPythonHome = home;
        } catch (UnsatisfiedLinkError e) {
            writeText(log, "Could not load/call the JNI bridge: " + e + "\n");
            throw e;
        }
    }

    private static void runTool(String stage, String relativeTool, List<String> args, Map<String, String> env,
                                File repo, File logs, StageListener listener) throws PreparationException {
        File tool = new File(repo, relativeTool.replace('/', File.separatorChar));
        File log = new File(logs, stage + ".log");
        try {
            String repoPath = repo.getCanonicalPath() + File.separator;
            if (!tool.getCanonicalPath().startsWith(repoPath) || !tool.isFile()) {
                throw new IOException("required packer tool is absent or outside the tools root: " + tool);
            }
            notify(listener, stage, "Running " + relativeTool);
            try (FileOutputStream truncate = new FileOutputStream(log, false)) {
                truncate.getFD().sync();
            }
            String[] envPairs = new String[env.size()];
            int i = 0;
            for (Map.Entry<String, String> entry : env.entrySet()) {
                envPairs[i++] = entry.getKey() + "=" + entry.getValue();
            }
            Thread follower = follow(log, stage, listener);
            int rc;
            try {
                rc = run0(tool.getAbsolutePath(), args.toArray(new String[0]), envPairs, log.getAbsolutePath());
            } finally {
                follower.interrupt();
                try {
                    follower.join();   // no late progress after the stage is reported complete
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (rc != 0) {
                throw failure(stage, "stage failed with exit code " + rc + logTail(log), log, null);
            }
            notify(listener, stage, "Completed " + relativeTool);
        } catch (PreparationException e) {
            throw e;
        } catch (IOException | RuntimeException | UnsatisfiedLinkError e) {
            throw failure(stage, "Cannot run " + relativeTool + ": " + e.getMessage() + logTail(log), log, e);
        }
    }

    /** The cache folder of that name, taking over the one an earlier build left in the work folder. */
    private static File learned(File work, File learned, String name) {
        File now = new File(learned, name), before = new File(work, name);
        if (!before.isDirectory()) return now;
        try {
            if (!now.exists()) {
                File staging = new File(learned, name + ".moving");
                deleteTree(staging);
                if (!mkdirs(staging)) return now;
                copyTree(before, staging, before);
                if (!staging.renameTo(now)) return now;
            }
            deleteTree(before);
        } catch (IOException ignored) {
            // Only saved work: whatever did not move is computed again.
        }
        return now;
    }

    /** Up to six workers, leaving cores for the system and about 2 GB of RAM for each. */
    private static int workerCount(Context context) {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ((ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(memory);
        int byMemory = (int) (memory.totalMem >> 31);
        int byCores = Runtime.getRuntime().availableProcessors() - 2;
        return Math.max(1, Math.min(6, Math.min(byMemory, byCores)));
    }

    /** Reports the tool's newest "progress" line while it runs. */
    private static Thread follow(final File log, final String stage, final StageListener listener) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                java.util.regex.Pattern line = Pattern.compile("progress:? (\\d+)[/ ](\\d+)");
                String last = "";
                while (!Thread.currentThread().isInterrupted()) {
                    try (RandomAccessFile file = new RandomAccessFile(log, "r")) {
                        byte[] tail = new byte[(int) Math.min(file.length(), 4096)];
                        file.seek(file.length() - tail.length);
                        file.readFully(tail);
                        java.util.regex.Matcher m = line.matcher(new String(tail, StandardCharsets.UTF_8));
                        String found = "";
                        while (m.find()) found = "progress " + m.group(1) + " " + m.group(2);
                        if (!found.isEmpty() && !found.equals(last)) ShaderPack.notify(listener, stage, last = found);
                    } catch (IOException ignored) {
                        // The log is being written; read it again next time.
                    }
                    try {
                        Thread.sleep(700);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        });
        thread.start();
        return thread;
    }

    private static void linkOrCopy(File source, File destination) throws IOException {
        File src = source.getCanonicalFile();
        if (!src.isDirectory()) throw new IOException("source is not a directory: " + src);
        File parent = destination.getParentFile();
        if (parent == null || !mkdirs(parent)) throw new IOException("cannot create " + parent);
        if (destinationExists(destination)) {
            boolean validLink = false;
            if (Files.isSymbolicLink(destination.toPath())) {
                try {
                    validLink = destination.getCanonicalFile().equals(src);
                } catch (IOException ignored) {
                    validLink = false;
                }
            }
            if (validLink) return;
            deleteTree(destination);
        }

        try {
            Files.createSymbolicLink(destination.toPath(), src.toPath());
            if (destination.isDirectory() && destination.getCanonicalFile().equals(src)) return;
            deleteTree(destination);
        } catch (IOException | UnsupportedOperationException | SecurityException linkFailure) {
            deleteTree(destination);
        }

        File staging = new File(parent, destination.getName() + ".copying");
        deleteTree(staging);
        if (!staging.mkdir()) throw new IOException("cannot create copy staging directory " + staging);
        try {
            copyTree(src, staging, src);
            if (!staging.renameTo(destination)) throw new IOException("cannot install copied directory " + destination);
        } catch (IOException e) {
            deleteTree(staging);
            throw e;
        }
    }

    private static void copyTree(File source, File destination, File sourceRoot) throws IOException {
        if (Files.isSymbolicLink(source.toPath())) throw new IOException("refusing a symbolic link while copying imported data: " + source);
        String root = sourceRoot.getCanonicalPath() + File.separator;
        if (!source.getCanonicalPath().equals(sourceRoot.getCanonicalPath())
                && !source.getCanonicalPath().startsWith(root)) {
            throw new IOException("source entry escapes imported data: " + source);
        }
        if (source.isDirectory()) {
            if (!destination.isDirectory() && !destination.mkdir()) throw new IOException("cannot create " + destination);
            File[] children = source.listFiles();
            if (children == null) throw new IOException("cannot list " + source);
            for (File child : children) copyTree(child, new File(destination, child.getName()), sourceRoot);
        } else if (source.isFile()) {
            Files.copy(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.COPY_ATTRIBUTES);
        } else {
            throw new IOException("unsupported imported file: " + source);
        }
    }

    private static boolean destinationExists(File file) {
        return Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    /** Delete only the named tree and never recurse through a symlink. */
    private static void deleteTree(File file) throws IOException {
        if (!destinationExists(file)) return;
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory()) {
            Files.deleteIfExists(file.toPath());
            return;
        }
        File[] children = file.listFiles();
        if (children == null) throw new IOException("cannot list for cleanup: " + file);
        for (File child : children) deleteTree(child);
        Files.deleteIfExists(file.toPath());
    }

    private static boolean mkdirs(File directory) {
        return directory.isDirectory() || directory.mkdirs() || directory.isDirectory();
    }

    private static List<String> strings(String... values) {
        List<String> out = new ArrayList<>(values.length);
        for (String value : values) out.add(value);
        return out;
    }

    private static void notify(StageListener listener, String stage, String message) {
        if (listener != null) listener.onStageChanged(stage, message);
    }

    private static void writeText(File file, String text) {
        try (OutputStream out = new FileOutputStream(file, false)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // The exception still identifies the intended diagnostic log path.
        }
    }

    private static String logTail(File log) {
        if (log == null || !log.isFile()) return "";
        try (RandomAccessFile file = new RandomAccessFile(log, "r")) {
            long length = file.length();
            long start = Math.max(0, length - LOG_TAIL_BYTES);
            byte[] bytes = new byte[(int) (length - start)];
            file.seek(start);
            file.readFully(bytes);
            String text = new String(bytes, StandardCharsets.UTF_8).trim();
            return text.isEmpty() ? "" : "; log tail: " + text;
        } catch (IOException ignored) {
            return "";
        }
    }

    private static PreparationException failure(String stage, String message, File log, Throwable cause) {
        return new PreparationException(stage, message, log, cause);
    }

    // JNI exports must be provided by the app's native build for this package/class name.
    private static native int init0(String pythonHome);
    private static native int run0(String toolAbsPath, String[] args, String[] envPairs, String logPath);
    @SuppressWarnings("unused")
    private static native int interrupt0();
}
