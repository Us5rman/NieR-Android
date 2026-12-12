package io.github.nierrecomp;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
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

/**
 * Prepares the game once (its own process, ":import": the shader translator's runtime never shares the game's): writes
 * the base game the player picked with update 1.0.3 into Internal storage/NieR Automata (extract/romfs, exefs), then
 * extracts and translates its shaders into spirv (Importer, games/nier/import). Started by Launcher with the two
 * files' URIs and names.
 */
public class ImportActivity extends Activity {
    static final String EXTRA_BASE = "base", EXTRA_BASE_NAME = "base_name", EXTRA_UPDATE = "update",
            EXTRA_UPDATE_NAME = "update_name", EXTRA_TEST = "test", EXTRA_REBUILD = "rebuild",
            EXTRA_SPIN_SCAN = "spin_scan";

    TextView status;
    ProgressBar bar;
    Button back;
    final Handler ui = new Handler(Looper.getMainLooper());
    volatile boolean running;
    boolean test;
    boolean rebuild;
    boolean spinScan;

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
        spinScan = getIntent().getBooleanExtra(EXTRA_SPIN_SCAN, false);
        title.setText(spinScan
                ? t("Analizando bucles CPU", "Analyzing CPU spin loops")
                : rebuild ? t("Reconstruyendo los shaders", "Rebuilding the shaders")
                : t("Preparando el juego", "Preparing the game"));
        title.setTextColor(Yorha.INK_DEEP);
        title.setTextSize(22);
        title.setTypeface(Yorha.FONT_BOLD);
        root.addView(title);
        TextView note = new TextView(this);
        if (spinScan) note.setText(t(
                "Primera fase: inspecciona main y sdk buscando posibles bucles de espera. No modifica los archivos "
                        + "originales. Los resultados se guardan en cpu-spin-scan.txt.",
                "First phase: inspects main and sdk for possible spin-wait loops. It does not modify the original "
                        + "files. Results are saved in cpu-spin-scan.txt."));
        else if (rebuild) note.setText(t("Vuelve a traducir los shaders con los datos ya preparados y borra las cachés de "
                        + "pipelines. Deja la app abierta hasta que termine, unos minutos.",
                "This translates the shaders again from the data already prepared and clears the pipeline caches. Keep "
                        + "the app open until it ends, a few minutes."));
        else note.setText(t("Solo hace falta una vez. Deja la app abierta hasta que termine: copia el juego con su "
                        + "actualización (unos 12 GB) y traduce sus shaders, unos minutos.",
                "This is needed only once. Keep the app open until it ends: it writes the game with its update (about "
                        + "12 GB) and translates its shaders, a few minutes."));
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
        else if (spinScan) startSpinScan();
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
        final Uri base = Uri.parse(getIntent().getStringExtra(EXTRA_BASE)), update = Uri.parse(getIntent().getStringExtra(EXTRA_UPDATE));
        final String baseName = getIntent().getStringExtra(EXTRA_BASE_NAME), updateName = getIntent().getStringExtra(EXTRA_UPDATE_NAME);
        final File keys = Launcher.keysFile(this, "prod.keys"), titleKeys = Launcher.keysFile(this, "title.keys");
        final File data = Launcher.dataDir(), work = new File(getCacheDir(), "import");
        running = true;
        status.setText(t("Abriendo el juego…", "Opening the game…"));
        new Thread(new Runnable() {
            @Override
            public void run() {
                int rc;
                String error = "";
                try (ParcelFileDescriptor b = getContentResolver().openFileDescriptor(base, "r");
                     ParcelFileDescriptor u = getContentResolver().openFileDescriptor(update, "r")) {
                    int jobs = Math.max(2, Runtime.getRuntime().availableProcessors());
                    data.mkdirs();
                    rc = Importer.run(b.getFd(), baseName, u.getFd(), updateName, keys.getPath(),
                            titleKeys.exists() ? titleKeys.getPath() : "", data.getPath(), work.getPath(), jobs);
                    if (rc != 0) error = Importer.error();
                } catch (Exception e) {
                    rc = 1;
                    error = String.valueOf(e.getMessage());
                }
                final int result = rc;
                final String message = error;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        running = false;
                        back.setVisibility(View.VISIBLE);
                        if (result == 0) {
                            bar.setProgress(1000);
                            status.setText(t("Listo. Ya puedes jugar.", "Done. You can play now."));
                            setResult(RESULT_OK);
                        } else {
                            status.setText(t("No se pudo preparar el juego: ", "The game could not be prepared: ") + message);
                        }
                    }
                });
            }
        }).start();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                int[] p = Importer.progress();
                show(p[0], p[1], p[2]);
                ui.postDelayed(this, 500);
            }
        }, 500);
    }

    void startSpinScan() {
        final File data = Launcher.dataDir();
        running = true;
        bar.setIndeterminate(true);
        status.setText(t("Inspeccionando main y sdk…", "Inspecting main and sdk…"));

        new Thread(new Runnable() {
            @Override
            public void run() {
                String report;
                try {
                    report = Importer.scanSpinLoops(data.getPath());
                } catch (Throwable e) {
                    report = "ERROR: " + String.valueOf(e.getMessage());
                }

                final String result = report;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        running = false;
                        bar.setIndeterminate(false);
                        bar.setProgress(1000);
                        back.setVisibility(View.VISIBLE);
                        status.setText(result);
                        if (!result.startsWith("ERROR:")) setResult(RESULT_OK);
                    }
                });
            }
        }).start();
    }

    void startRebuild() {
        final File data = Launcher.dataDir(), work = new File(getCacheDir(), "import");
        running = true;
        status.setText(t("Preparando…", "Getting ready…"));
        new Thread(new Runnable() {
            @Override
            public void run() {
                int rc;
                String error = "";
                try {
                    int jobs = Math.max(2, Runtime.getRuntime().availableProcessors());
                    rc = Importer.retranslate(data.getPath(), work.getPath(), jobs);
                    if (rc != 0) error = Importer.error();
                } catch (Throwable e) {
                    rc = 1;
                    error = String.valueOf(e.getMessage());
                }
                final int result = rc;
                final String message = error;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        running = false;
                        back.setVisibility(View.VISIBLE);
                        if (result == 0) {
                            bar.setProgress(1000);
                            status.setText(t("Listo. Los shaders se reconstruyeron.", "Done. The shaders were rebuilt."));
                            setResult(RESULT_OK);
                        } else {
                            status.setText(t("No se pudieron reconstruir los shaders: ", "The shaders could not be rebuilt: ") + message);
                        }
                    }
                });
            }
        }).start();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                int[] p = Importer.progress();
                show(p[0], p[1], p[2]);
                ui.postDelayed(this, 500);
            }
        }, 500);
    }

    void show(int phase, int done, int rawTotal) {
        int total = Math.max(1, rawTotal);
        // the bar: writing the game 0-60 %, extracting 60-62 %, translating 62-99 %, finishing to 100 %
        double share = (double) Math.min(done, total) / total;
        int value = rebuild ? (phase <= 2 ? (int) (40 * share) : phase == 3 ? 40 + (int) (950 * share) : 990)
                : phase <= 1 ? (int) (600 * share) : phase == 2 ? 600 + (int) (20 * share)
                : phase == 3 ? 620 + (int) (370 * share) : 990;
        bar.setProgress(value);
        if (phase == 1 && rawTotal > 0)
            status.setText(Lang.f("Copiando el juego con su actualización (%d de %d MB)…",
                    "Writing the game with its update (%d of %d MB)…", done, total));
        else if (phase == 2)
            status.setText(Lang.f("Extrayendo los shaders del juego (%d de %d)…", "Extracting the game's shaders (%d of %d)…",
                    done, total));
        else if (phase == 3)
            status.setText(Lang.f("Traduciendo los shaders (%d de %d)…", "Translating the shaders (%d of %d)…", done,
                    total));
        else if (phase == 4)
            status.setText(t("Terminando…", "Finishing…"));
    }

    void startTest() {
        test = true;
        running = true;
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
                if (f < 0.04) show(0, 0, 0);
                else if (f < 0.60) show(1, (int) (12288 * (f - 0.04) / 0.56), 12288);
                else if (f < 0.64) show(2, (int) (400 * (f - 0.60) / 0.04), 400);
                else if (f < 0.94) show(3, (int) (2400 * (f - 0.64) / 0.30), 2400);
                else show(4, 0, 0);
                ui.postDelayed(this, 100);
            }
        }, 100);
    }
}
