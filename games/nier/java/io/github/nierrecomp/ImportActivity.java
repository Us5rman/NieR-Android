package io.github.nierrecomp;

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

/** Prepares imported NieR game data and builds its Peanuts runtime pack in the import process. */
public class ImportActivity extends Activity {
    static final String EXTRA_BASE = "base", EXTRA_BASE_NAME = "base_name", EXTRA_UPDATE = "update",
            EXTRA_UPDATE_NAME = "update_name", EXTRA_TEST = "test", EXTRA_REBUILD = "rebuild";

    TextView status;
    ProgressBar bar;
    Button back;
    final Handler ui = new Handler(Looper.getMainLooper());
    volatile boolean running;
    volatile boolean packing;
    boolean test;
    boolean rebuild;

    String t(String spanish, String english) { return Lang.t(spanish, english); }

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Yorha.PAPER);
        int pad = dp(32);
        root.setPadding(pad, pad, pad, pad);
        TextView title = new TextView(this);
        rebuild = getIntent().getBooleanExtra(EXTRA_REBUILD, false);
        title.setText(rebuild
                ? t("Preparando de nuevo el paquete", "Rebuilding the Peanuts pack")
                : t("Preparando el juego", "Preparing the game"));
        title.setTextColor(Yorha.INK_DEEP);
        title.setTextSize(22);
        title.setTypeface(Yorha.FONT_BOLD);
        root.addView(title);
        TextView note = new TextView(this);
        if (rebuild) note.setText(t("Vuelve a preparar el paquete a partir de los datos del juego ya importados. "
                        + "No se vuelven a pedir los archivos ni se modifican las partidas o la configuración.",
                "Rebuilds the runtime pack from the game data already imported. No game files are requested again, "
                        + "and save/config data is preserved."));
        else note.setText(t("Solo hace falta una vez. Deja la app abierta hasta que termine: importa el juego con su "
                        + "actualización y prepara el paquete de ejecución.",
                "This is needed only once. Keep the app open until it ends: the game and its update are imported, "
                        + "then the runtime pack is prepared."));
        note.setTextColor(Yorha.INK_SOFT);
        note.setTextSize(15);
        note.setPadding(0, dp(8), 0, dp(20));
        root.addView(note);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(24)));
        status = new TextView(this);
        status.setTextColor(Yorha.INK_DEEP);
        status.setTextSize(17);
        status.setPadding(0, dp(12), 0, dp(12));
        root.addView(status);
        back = new Button(this);
        back.setAllCaps(false);
        back.setTextSize(18);
        back.setText(t("Volver", "Back"));
        back.setVisibility(View.GONE);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        root.addView(back);
        setContentView(root);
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
                                    status.setText(t("Preparando el paquete Peanuts…", "Preparing the Peanuts pack…"));
                                }
                            }
                        });
                        PeanutsPack.prepare(appContext, data, packListener());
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
                    // Reuse data/exefs and data/extract/romfs in place. Do not re-import or clear user data.
                    PeanutsPack.prepare(appContext, data, packListener());
                } catch (Throwable e) {
                    error = errorMessage(e);
                }
                finishResult(error.isEmpty(), error,
                        t("Listo. El paquete se reconstruyó.", "Done. The pack was rebuilt."),
                        t("No se pudo reconstruir el paquete: ", "The pack could not be rebuilt: "));
            }
        }, "nier-pack-rebuild").start();
    }

    PeanutsPack.StageListener packListener() {
        return new PeanutsPack.StageListener() {
            @Override
            public void onStageChanged(final String stage, final String message) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!running) return;
                        int[] range = packRange(stage);
                        boolean completed = message != null && message.startsWith("Completed ");
                        bar.setProgress(completed ? range[1] : range[0]);
                        status.setText(t("Preparando paquete · ", "Packing · ") + stageLabel(stage) + ": "
                                + (message == null ? "" : message));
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
        if (error instanceof PeanutsPack.PreparationException) {
            PeanutsPack.PreparationException preparation = (PeanutsPack.PreparationException) error;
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
                back.setVisibility(View.VISIBLE);
                if (success) {
                    bar.setProgress(1000);
                    status.setText(successMessage);
                    setResult(RESULT_OK);
                } else {
                    status.setText(errorPrefix + error);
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
