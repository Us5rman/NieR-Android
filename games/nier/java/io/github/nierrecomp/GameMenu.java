package io.github.nierrecomp;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class GameMenu extends Activity {
    interface Value {
        String get();
    }

    interface Step {
        void next();
    }

    static final String[] LIVE_KEYS = {"NX_TOUCH_SHOW", "NX_TOUCH_HIDE", "NX_TOUCH_SIZE", "NX_TOUCH_OPACITY",
            "NX_STICK_SENSITIVITY", "NX_CAMERA_SENSITIVITY", "NX_TOUCH_LAYOUT", "NX_TOUCH_MIRROR", "NX_SHADOWS",
            "NX_DISABLE_BLOOM", "NX_MIN_RENDERER", "NX_SHOW_FPS", "NX_STAT_ALL", "NX_STAT_RENDERED", "NX_STAT_SHOWN", "NX_STAT_FRAMETIME", "NX_STAT_GPU", "NX_STAT_CPU",
            "NX_PEANUTS_MODE", "NX_STAT_RAM", "NX_STAT_APP", "NX_STAT_VRAM", "NX_STAT_SIZE"};

    Map<String, String> config;
    LinearLayout list;
    final List<Runnable> refreshers = new ArrayList<>();

    String t(String spanish, String english) { return Lang.t(spanish, english); }

    File configFile() { return new File(Launcher.dataDir(), "config.txt"); }

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Sfx.INSTANCE.init();
        GameActivity.apply("NX_MENU_OPEN", "1");
        GameActivity.note("GameMenu onCreate");
        config = Launcher.readConfig(configFile());
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.argb(150, 0, 0, 0));
        root.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { finish(); }
        });
        int width = Math.min(dp(380), getResources().getDisplayMetrics().widthPixels * 55 / 100);
        FrameLayout panel = new FrameLayout(this);
        panel.setBackgroundColor(Yorha.PAPER);
        panel.setClickable(true);
        root.addView(panel, new FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        panel.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(18), dp(14), dp(18), dp(18));
        scroll.addView(list);
        build();
        setContentView(root);
    }

    void build() {
        list.removeAllViews();
        refreshers.clear();
        title(t("MENÚ", "MENU"));
        button(t("Reanudar", "Resume"), new Runnable() {
            @Override
            public void run() { finish(); }
        });

        section(t("Controles táctiles", "Touch controls"));
        choice(t("Controles en pantalla", "On-screen controls"), new Value() {
            @Override
            public String get() {
                if ("0".equals(config.get("NX_TOUCH_SHOW"))) return t("Desactivados", "Off");
                return "1".equals(config.get("NX_TOUCH_HIDE")) ? t("Ocultos", "Hidden") : t("Visibles", "Visible");
            }
        }, new Step() {
            @Override
            public void next() {
                if ("0".equals(config.get("NX_TOUCH_SHOW"))) {
                    set("NX_TOUCH_SHOW", "1");
                    set("NX_TOUCH_HIDE", "0");
                } else if ("1".equals(config.get("NX_TOUCH_HIDE"))) {
                    set("NX_TOUCH_SHOW", "0");
                    set("NX_TOUCH_HIDE", "0");
                } else {
                    set("NX_TOUCH_SHOW", "1");
                    set("NX_TOUCH_HIDE", "1");
                }
            }
        });
        cycle(t("Tamaño de los botones", "Button size"), "NX_TOUCH_SIZE", "100", new String[] {"80", "100", "125"},
                new String[] {t("Pequeño", "Small"), t("Normal", "Normal"), t("Grande", "Large")});
        cycle(t("Opacidad de los botones", "Button opacity"), "NX_TOUCH_OPACITY", "85", new String[] {"50", "85", "100"},
                new String[] {t("Baja", "Low"), t("Normal", "Normal"), t("Alta", "High")});
        cycle(t("Sensibilidad de la palanca", "Stick sensitivity"), "NX_STICK_SENSITIVITY", "100",
                new String[] {"50", "75", "100", "125", "150", "200"},
                new String[] {"50%", "75%", "100%", "125%", "150%", "200%"});
        cycle(t("Sensibilidad de la cámara", "Camera sensitivity"), "NX_CAMERA_SENSITIVITY", "100",
                new String[] {"50", "75", "100", "125", "150", "200", "250"},
                new String[] {"50%", "75%", "100%", "125%", "150%", "200%", "250%"});
        button(t("Editar controles", "Edit controls"), new Runnable() {
            @Override
            public void run() { startActivity(new Intent(GameMenu.this, ControlsEditor.class)); }
        });

        section(t("CPU", "CPU"));
        cycle(t("Modo Peanuts (experimental)", "Peanuts Mode (experimental)"),
                "NX_PEANUTS_MODE", "0",
                new String[] {"0", "1"},
                new String[] {t("Desactivado", "Off"), t("Activado", "On")});
        note(t("Activa la reducción de espera repetitiva de CPU. Desactívalo si el juego va más lento.",
                "Enables experimental CPU wait backoff. Turn it off if gameplay gets slower."));

        section(t("Gráficos", "Graphics"));
        cycle(t("Sombras", "Shadows"), "NX_SHADOWS", "1", new String[] {"0", "1"},
                new String[] {t("Desactivadas", "Off"), t("Activadas", "On")});
        cycle(t("Bloom", "Bloom"), "NX_DISABLE_BLOOM", "0", new String[] {"1", "0"},
                new String[] {t("Desactivado", "Off"), t("Activado", "On")});
        cycle(t("Minimizar renderizador", "Minimize Renderer"), "NX_MIN_RENDERER", "0", new String[] {"0", "2", "4", "1"},
                new String[] {t("Desactivado", "Off"), t("1 de cada 2", "Every 2nd frame"), t("1 de cada 4", "Every 4th frame"),
                        t("Como el menú", "Like the menu")});
        cycle(t("Contador de FPS", "FPS counter"), "NX_SHOW_FPS", "0", new String[] {"0", "1"},
                new String[] {t("Desactivado", "Off"), t("Activado", "On")});
        if ("1".equals(config.get("NX_SHOW_FPS"))) {
            String[] flags = {"0", "1"};
            String[] flagLabels = {t("Desactivado", "Off"), t("Activado", "On")};
            cycle(t("› Mostrar todo", "› Show everything"), "NX_STAT_ALL", "0", flags, flagLabels);
            cycle(t("› FPS renderizados (R)", "› Rendered FPS (R)"), "NX_STAT_RENDERED", "0", flags, flagLabels);
            cycle(t("› FPS mostrados (S)", "› Shown FPS (S)"), "NX_STAT_SHOWN", "0", flags, flagLabels);
            cycle(t("› Tiempo de fotograma", "› Frame time"), "NX_STAT_FRAMETIME", "0", flags, flagLabels);
            cycle(t("› Uso de GPU", "› GPU usage"), "NX_STAT_GPU", "0", flags, flagLabels);
            cycle(t("› Uso de CPU", "› CPU usage"), "NX_STAT_CPU", "off",
                    new String[] {"off", "avg", "sep", "little", "big", "prime"},
                    new String[] {t("Desactivado", "Off"), t("Promedio", "Average"), t("Todos los núcleos", "All cores"),
                            t("Núcleos pequeños", "Little cores"), t("Núcleos medios", "Mid cores"),
                            t("Núcleo principal", "Prime core")});
            cycle(t("› RAM total usada", "› Total RAM used"), "NX_STAT_RAM", "0", flags, flagLabels);
            cycle(t("› RAM del juego", "› Game RAM"), "NX_STAT_APP", "0", flags, flagLabels);
            cycle(t("› VRAM usada", "› VRAM used"), "NX_STAT_VRAM", "0", flags, flagLabels);
            cycle(t("› Tamaño del texto", "› Text size"), "NX_STAT_SIZE", "m", new String[] {"s", "m", "l"},
                    new String[] {t("Pequeño", "Small"), t("Mediano", "Medium"), t("Grande", "Large")});
        }
        note(t("La resolución y los fotogramas por segundo se cambian en el menú de inicio.",
                "Resolution and frame rate are changed in the launcher."));

        section(t("Juego", "Game"));
        button(t("Salir del juego", "Quit game"), new Runnable() {
            @Override
            public void run() { GameActivity.quitToLauncher(GameMenu.this); }
        });
    }

    void set(String key, String value) {
        config.put(key, value);
        GameActivity.apply(key, value);
        Launcher.writeConfig(configFile(), config);
        if (key.equals("NX_SHOW_FPS")) build();
        for (Runnable r : refreshers) r.run();
    }

    TextView label(String s, float sp, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        v.setTypeface(bold ? Yorha.FONT_BOLD : Yorha.FONT);
        return v;
    }

    void title(String s) {
        TextView v = label(s, 22, Yorha.INK_DEEP, true);
        v.setLetterSpacing(0.12f);
        v.setPadding(0, 0, 0, dp(10));
        list.addView(v);
    }

    void section(String s) {
        TextView v = label(s.toUpperCase(), 12, Yorha.INK_SOFT, true);
        v.setLetterSpacing(0.1f);
        v.setPadding(0, dp(16), 0, dp(4));
        list.addView(v);
        View line = new View(this);
        line.setBackgroundColor(Yorha.LINE);
        list.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
    }

    void note(String s) {
        TextView v = label(s, 11.5f, Yorha.INK_SOFT, false);
        v.setPadding(0, dp(8), 0, 0);
        list.addView(v);
    }

    LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(8), dp(11), dp(8), dp(11));
        r.setBackground(Yorha.INSTANCE.pressBackground());
        r.setClickable(true);
        list.addView(r, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return r;
    }

    void button(String s, final Runnable run) {
        LinearLayout r = row();
        final TextView v = label(s, 15, Yorha.INK_DEEP, true);
        v.setDuplicateParentStateEnabled(true);
        v.setTextColor(Yorha.INSTANCE.flipOnPress(Yorha.INK_DEEP));
        r.addView(v);
        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View x) {
                Sfx.INSTANCE.ok();
                run.run();
            }
        });
    }

    void choice(String name, final Value value, final Step step) {
        LinearLayout r = row();
        TextView a = label(name, 14.5f, Yorha.INK_DEEP, false);
        a.setDuplicateParentStateEnabled(true);
        a.setTextColor(Yorha.INSTANCE.flipOnPress(Yorha.INK_DEEP));
        r.addView(a, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        final TextView b = label("", 14, Yorha.INK, true);
        b.setDuplicateParentStateEnabled(true);
        b.setTextColor(Yorha.INSTANCE.flipOnPress(Yorha.INK));
        r.addView(b);
        final Runnable refresh = new Runnable() {
            @Override
            public void run() { b.setText("‹ " + value.get() + " ›"); }
        };
        refresh.run();
        refreshers.add(refresh);
        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View x) {
                Sfx.INSTANCE.select();
                step.next();
            }
        });
    }

    void cycle(String name, final String key, final String fallback, final String[] values, final String[] labels) {
        choice(name, new Value() {
            @Override
            public String get() {
                String cur = config.containsKey(key) ? config.get(key) : fallback;
                for (int k = 0; k < values.length; k++) if (values[k].equals(cur)) return labels[k];
                return labels[0];
            }
        }, new Step() {
            @Override
            public void next() {
                String cur = config.containsKey(key) ? config.get(key) : fallback;
                int at = 0;
                for (int k = 0; k < values.length; k++) if (values[k].equals(cur)) at = k;
                set(key, values[(at + 1) % values.length]);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        GameActivity.note("GameMenu onResume, display " + getWindowManager().getDefaultDisplay().getRefreshRate() + " Hz");
        config = Launcher.readConfig(configFile());
        for (String k : LIVE_KEYS) {
            String v = config.get(k);
            if (v != null) GameActivity.apply(k, v);
        }
        for (Runnable r : refreshers) r.run();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        GameActivity.note("GameMenu window focus " + focus);
        if (focus)
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override
    protected void onPause() {
        super.onPause();
        GameActivity.note("GameMenu onPause");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        GameActivity.note("GameMenu onDestroy");
        GameActivity.apply("NX_MENU_OPEN", "0");
    }
}
