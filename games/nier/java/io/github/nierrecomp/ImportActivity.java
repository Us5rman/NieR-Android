package io.github.nierrecomp;

import android.graphics.Color;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.widget.ScrollView;
import android.view.Gravity;
import android.content.res.ColorStateList;
import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.ParcelFileDescriptor;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;

/** Prepares imported NieR game data and builds its runtime pack in the import process. */
public class ImportActivity extends Activity {
    static final String EXTRA_BASE = "base", EXTRA_BASE_NAME = "base_name", EXTRA_UPDATE = "update",
            EXTRA_UPDATE_NAME = "update_name", EXTRA_TEST = "test", EXTRA_REBUILD = "rebuild", EXTRA_FORCE = "force";

    TextView status;
    ProgressBar bar;
    Button back;
    final Handler ui = new Handler(Looper.getMainLooper());
    volatile boolean running;
    volatile boolean packing;
    boolean test;
    boolean rebuild, failed;
    private TextView percent;
    private final TextView[] rows = new TextView[5];
    private final boolean[] open = new boolean[5];
    private final int[] done = new int[5], total = new int[5];
    private final long[] began = new long[5], took = new long[5], firstAt = new long[5];
    private final int[] firstDone = new int[5];
    private int current = -1, beat;
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            beat++;
            renderSteps();
            ui.postDelayed(this, 500);
        }
    };
    private Button copy;
    private String details = "";

    String t(String spanish, String english) { return Lang.t(spanish, english); }

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(32), dp(20), dp(32), dp(20));

        rebuild = getIntent().getBooleanExtra(EXTRA_REBUILD, false);
        TextView title = label(24, Yorha.INK_DEEP);
        title.setText(rebuild ? t("Reconstruyendo el juego", "Rebuilding the game")
                : t("Preparando el juego", "Preparing the game"));
        title.setTypeface(Yorha.FONT_BOLD);
        root.addView(title);
        TextView note = label(14, Yorha.INK_SOFT);
        note.setText(rebuild ? t("Usa los archivos ya extraídos. Las partidas y los ajustes no cambian.",
                        "Uses your extracted files. Saves and settings stay as they are.")
                : t("Solo hace falta una vez. Deja la app abierta hasta que termine.",
                        "Needed only once. Keep the app open until it finishes."));
        note.setPadding(0, dp(4), 0, dp(16));
        root.addView(note);
        root.addView(new DotBorder(this));

        percent = label(40, Yorha.INK_DEEP);
        percent.setTypeface(Yorha.FONT_BOLD);
        percent.setPadding(0, dp(12), 0, dp(4));
        percent.setText("0%");
        root.addView(percent);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal) {
            @Override
            public synchronized void setProgress(int value) {
                super.setProgress(value);
                if (percent != null) percent.setText(value / 10 + "%");
            }
        };
        bar.setMax(1000);
        bar.setProgressTintList(ColorStateList.valueOf(Yorha.INK_DEEP));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(Yorha.INK_SOFT));
        bar.setScaleY(2f);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(16)));
        for (int i = 0; i < rows.length; i++) {
            final int step = i;
            rows[i] = label(15, Yorha.INK_SOFT);
            rows[i].setPadding(0, dp(10), 0, 0);
            rows[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    open[step] = !open[step];
                    renderSteps();
                }
            });
            root.addView(rows[i]);
        }
        renderSteps();
        status = label(15, Yorha.INK_DEEP);
        status.setPadding(0, dp(12), 0, dp(16));
        root.addView(status);

        back = new Button(this);
        back.setAllCaps(true);
        back.setTextColor(Yorha.PAPER);
        back.setBackgroundColor(Yorha.INK_DEEP);
        back.setText(t("Volver", "Back"));
        back.setVisibility(View.GONE);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (failed) recreate();
                else finish();
            }
        });
        root.addView(back, new LinearLayout.LayoutParams(dp(220), dp(48)));

        copy = new Button(this);
        copy.setText(t("Copiar detalles", "Copy error details"));
        copy.setTextColor(Yorha.INK_DEEP);
        copy.setBackgroundColor(Color.TRANSPARENT);
        copy.setVisibility(View.GONE);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                        .setPrimaryClip(ClipData.newPlainText("NieR", details));
            }
        });
        root.addView(copy, new LinearLayout.LayoutParams(dp(220), dp(48)));

        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        page.setBackground(new PaperDrawable());
        page.addView(root);
        setContentView(page);
        if (getIntent().getBooleanExtra(EXTRA_TEST, false)) startTest();
        else if (rebuild) startRebuild();
        else start();
    }

    @Override
    public void onBackPressed() {
        if (!running || test) super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (test) {
            running = false;
            ui.removeCallbacksAndMessages(null);
        }
    }

    private void showStep(int step) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (step == current) return;
        if (current >= 0 && current < rows.length) {
            took[current] = now - began[current];
            open[current] = false;
        }
        current = step;
        if (step >= 0 && step < rows.length) {
            began[step] = now;
            open[step] = true;
            ui.removeCallbacks(ticker);
            ui.post(ticker);
        } else {
            ui.removeCallbacks(ticker);
        }
        renderSteps();
    }

    private void renderSteps() {
        String[] names = {t("Comprobar archivos", "Check files"), t("Código del juego", "Game code"),
                t("Analizar shaders", "Analyze shaders"), t("Compilar shaders", "Compile shaders"),
                t("Empaquetar", "Package")};
        String[] about = {t("Prepara las herramientas", "Unpacks the tools"),
                t("Reescribe el código del juego", "Rewrites the game code"),
                t("Busca shaders en los archivos", "Finds shaders in the game files"),
                t("Traduce los shaders a Vulkan", "Translates shaders to Vulkan"),
                t("Escribe el paquete", "Writes the runtime pack")};
        long now = android.os.SystemClock.elapsedRealtime();
        for (int i = 0; i < rows.length; i++) {
            if (rows[i] == null) continue;
            boolean finished = i < current, active = i == current;
            int share = finished ? 100 : total[i] > 0 ? (int) (100L * done[i] / total[i]) : 0;
            String mark = finished ? "■" : active ? new String[]{"◐", "◓", "◑", "◒"}[beat % 4] : "□";
            StringBuilder text = new StringBuilder(mark).append("  ").append(names[i])
                    .append("   ").append(share).append('%').append(open[i] ? "  ▴" : "  ▾");
            if (open[i]) {
                text.append("\n      ").append(about[i]);
                if (active && total[i] > 0) text.append("\n      ").append(done[i]).append(" / ").append(total[i]);
                if (active) text.append("\n      ").append(t("Tiempo: ", "Elapsed: ")).append(clock(now - began[i]));
                if (finished) text.append("\n      ").append(t("Duró ", "Took ")).append(clock(took[i]));
                int gained = done[i] - firstDone[i];
                if (active && gained > 3 && total[i] > done[i]) {
                    text.append(t("  ·  quedan aprox. ", "  ·  about "))
                            .append(clock((now - firstAt[i]) * (total[i] - done[i]) / gained))
                            .append(t("", " left"));
                }
            }
            rows[i].setTextColor(active ? Yorha.INK_DEEP : Yorha.INK_SOFT);
            rows[i].setText(text);
        }
    }

    private static String clock(long millis) {
        long seconds = millis / 1000;
        return String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private TextView label(int size, int color) {
        TextView view = new TextView(this);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    void start() {
        final Uri base = Uri.parse(getIntent().getStringExtra(EXTRA_BASE));
        final Uri update = Uri.parse(getIntent().getStringExtra(EXTRA_UPDATE));
        final String baseName = getIntent().getStringExtra(EXTRA_BASE_NAME);
        final String updateName = getIntent().getStringExtra(EXTRA_UPDATE_NAME);
        final File keys = Launcher.keysFile(this, "prod.keys"), titleKeys = Launcher.keysFile(this, "title.keys");
        final File data = Launcher.dataDir();
        final android.content.Context appContext = getApplicationContext();
        running = true;
        packing = false;
        status.setText(t("Abriendo el juego…", "Opening the game…"));
        new Thread(new Runnable() {
            @Override
            public void run() {
                int rc = 1;
                String error = "";
                try (ParcelFileDescriptor b = getContentResolver().openFileDescriptor(base, "r");
                     ParcelFileDescriptor u = getContentResolver().openFileDescriptor(update, "r")) {
                    if (b == null || u == null) throw new IllegalStateException("Could not open the selected game files");
                    int jobs = Math.max(2, Runtime.getRuntime().availableProcessors());
                    data.mkdirs();
                    rc = Importer.run(b.getFd(), baseName, u.getFd(), updateName, keys.getPath(),
                            titleKeys.exists() ? titleKeys.getPath() : "", data.getPath(),
                            new File(getCacheDir(), "import").getPath(), jobs);
                    if (rc != 0) error = importerError();
                    if (rc == 0) {
                        packing = true;
                        final int packResult = 0;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (running) {
                                    bar.setProgress(600);
                                    status.setText(t("Preparando el paquete…", "Preparing the pack…"));
                                }
                            }
                        });
                        ShaderPack.prepare(appContext, data, packListener());
                        rc = packResult;
                    }
                } catch (Throwable e) {
                    rc = 1;
                    error = errorMessage(e);
                }
                finishResult(rc == 0, error, t("Listo. Ya puedes jugar.", "Done. You can play now."),
                        t("No se pudo preparar el juego: ", "The game could not be prepared: "));
            }
        }, "nier-import-pack").start();
        pollImporterProgress();
    }

    void startRebuild() {
        final File data = Launcher.dataDir();
        final android.content.Context appContext = getApplicationContext();
        running = true;
        packing = true;
        status.setText(t("Preparando el paquete…", "Preparing the pack…"));
        new Thread(new Runnable() {
            @Override
            public void run() {
                String error = "";
                try {
                    if (getIntent().getBooleanExtra(EXTRA_FORCE, false)) ShaderPack.clean(appContext, data);
                    // Reuse data/exefs and data/extract/romfs in place. Do not re-import or clear user data.
                    ShaderPack.prepare(appContext, data, packListener());
                } catch (Throwable e) {
                    error = errorMessage(e);
                }
                finishResult(error.isEmpty(), error,
                        t("Listo. El paquete se reconstruyó.", "Done. The pack was rebuilt."),
                        t("No se pudo reconstruir el paquete: ", "The pack could not be rebuilt: "));
            }
        }, "nier-pack-rebuild").start();
    }

    ShaderPack.StageListener packListener() {
        return new ShaderPack.StageListener() {
            @Override
            public void onStageChanged(final String stage, final String message) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!running) return;
                        int[] range = packRange(stage);
                        int step = java.util.Arrays.asList("runtime", "code", "split", "vulkan", "pack").indexOf(stage);
                        if (message != null && message.startsWith("progress ") && step >= 0) {
                            String[] part = message.split(" ");
                            showStep(step);
                            done[step] = Integer.parseInt(part[1]);
                            total[step] = Math.max(1, Integer.parseInt(part[2]));
                            // The compiler restarts its count between phases; restart the estimate with it.
                            if (firstAt[step] == 0 || done[step] < firstDone[step]) {
                                firstAt[step] = android.os.SystemClock.elapsedRealtime();
                                firstDone[step] = done[step];
                            }
                            bar.setProgress(range[0] + (int) ((long) (range[1] - range[0])
                                    * Math.min(done[step], total[step]) / total[step]));
                            renderSteps();
                            return;
                        }
                        boolean completed = message != null && message.startsWith("Completed ");
                        bar.setProgress(completed ? range[1] : range[0]);
                        showStep(step);
                        status.setText(stageLabel(stage));
                    }
                });
            }
        };
    }

    int[] packRange(String stage) {
        if ("runtime".equals(stage)) return new int[]{610, 650};
        if ("code".equals(stage)) return new int[]{650, 710};
        if ("split".equals(stage)) return new int[]{710, 800};
        if ("vulkan".equals(stage)) return new int[]{800, 900};
        if ("pack".equals(stage)) return new int[]{900, 990};
        return new int[]{600, 990};
    }

    String stageLabel(String stage) {
        if ("runtime".equals(stage)) return t("runtime", "runtime");
        if ("code".equals(stage)) return t("código", "code");
        if ("split".equals(stage)) return t("análisis de shaders", "shader analysis");
        if ("vulkan".equals(stage)) return t("compilación Vulkan", "Vulkan build");
        if ("pack".equals(stage)) return t("empaquetado", "packaging");
        return stage;
    }

    String importerError() {
        String error = Importer.error();
        return error == null || error.trim().isEmpty() ? t("error de importación sin detalles", "import failed without details") : error;
    }

    String errorMessage(Throwable error) {
        if (error instanceof ShaderPack.PreparationException) {
            ShaderPack.PreparationException preparation = (ShaderPack.PreparationException) error;
            return t("Fase ", "Stage ") + preparation.stage + ": " + preparation.getMessage();
        }
        String message = error.getMessage();
        return message == null || message.trim().isEmpty() ? error.getClass().getSimpleName() : message;
    }

    void finishResult(final boolean success, final String error, final String successMessage, final String errorPrefix) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                running = false;
                packing = false;
                ui.removeCallbacks(ticker);
                back.setVisibility(View.VISIBLE);
                failed = !success;
                if (failed) back.setText(t("Reintentar", "Try again"));
                if (success) {
                    bar.setProgress(1000);
                    showStep(5);
                    status.setText(successMessage);
                    setResult(RESULT_OK);
                } else {
                    details = errorPrefix + error;
                    // The log tail and path are for bug reports, not for the screen.
                    int cut = error.indexOf("; log tail:");
                    String reason = cut < 0 ? error : error.substring(0, cut);
                    int red = error.indexOf("[RED] ");
                    if (red >= 0) reason = error.substring(red + 6).split("\\(log:|\n")[0];
                    status.setText(errorPrefix + reason);
                    copy.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    void pollImporterProgress() {
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                if (!packing) {
                    int[] p = Importer.progress();
                    show(p[0], p[1], p[2]);
                }
                ui.postDelayed(this, 500);
            }
        }, 500);
    }

    void show(int phase, int done, int rawTotal) {
        int total = Math.max(1, rawTotal);
        if (phase == 1 && rawTotal > 0) {
            double share = (double) Math.min(done, total) / total;
            bar.setProgress((int) (580 * share));
            status.setText(Lang.f("Importando el juego (%d de %d MB)…", "Importing the game (%d of %d MB)…", done, total));
        } else if (phase == 1) {
            status.setText(t("Importando el juego…", "Importing the game…"));
        } else if (phase == 2) {
            bar.setProgress(590);
            status.setText(t("Verificando exefs/main y main.npdm…", "Verifying exefs/main and main.npdm…"));
        } else if (phase == 3) {
            bar.setProgress(600);
            status.setText(t("Importación lista; iniciando el paquete…", "Import complete; starting the pack…"));
        }
    }

    void startTest() {
        test = true;
        running = true;
        packing = false;
        status.setText(t("Abriendo el juego…", "Opening the game…"));
        final long begin = SystemClock.uptimeMillis();
        final long length = 30000;
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                double f = (double) (SystemClock.uptimeMillis() - begin) / length;
                if (f >= 1) {
                    running = false;
                    back.setVisibility(View.VISIBLE);
                    bar.setProgress(1000);
                    status.setText(t("Listo. Ya puedes jugar.", "Done. You can play now."));
                    return;
                }
                if (f < 0.60) show(1, (int) (12288 * f / 0.60), 12288);
                else if (f < 0.63) show(2, 0, 0);
                else {
                    packing = true;
                    double q = (f - 0.63) / 0.37;
                    if (q < 0.10) showTestPack("runtime", "Validating staged runtime assets");
                    else if (q < 0.25) showTestPack("code", "Preparing game code");
                    else if (q < 0.50) showTestPack("split", "Analyzing and splitting shaders");
                    else if (q < 0.78) showTestPack("vulkan", "Building Vulkan shader data");
                    else showTestPack("pack", "Writing pack/pack.tsv and runtime files");
                }
                ui.postDelayed(this, 100);
            }
        }, 100);
    }

    void showTestPack(String stage, String message) {
        int[] range = packRange(stage);
        bar.setProgress(range[0]);
        status.setText(t("Preparando paquete · ", "Packing · ") + stageLabel(stage) + ": " + message);
    }
}
