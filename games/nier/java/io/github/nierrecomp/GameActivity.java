package io.github.nierrecomp;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.os.Bundle;
import android.os.Process;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** NieR's retained game Activity, now hosting the ARM64/Vulkan runtime. */
public class GameActivity extends Activity implements SurfaceHolder.Callback {
    private static native int nativeStart(String[] args, String[] env, String logPath, String cwd);
    private static native void nativeSetSurface(Surface surface);
    private static native void nativeLifecycle(int event);
    private static native boolean nativeInputKey(int device, int keyCode, boolean down);
    private static native boolean nativeInputAxes(int device, int[] axes, float[] values);
    private static native void nativeInputTouch(int action, int id, float x, float y);
    private static native float[] nativeTouchControls();
    private static native float[] nativeTouchState();
    private static native void nativeSetTouchControls(float[] controls);
    private static native void nativeTouchControlsEnable(boolean enabled);
    private static native void nativeSetting(String key, String value);
    private static native void nativeNote(String text);

    private SurfaceView surfaceView;
    private TouchOverlay touchOverlay;
    private boolean hostStarted;

    static void apply(String key, String value) {
        try {
            nativeSetting(key, value);
            if (key.startsWith("NX_TOUCH_")) {
                Map<String, String> config = Launcher.readConfig(new File(Launcher.dataDir(), "config.txt"));
                config.put(key, value);
                applyTouchConfig(config);
            }
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    static void note(String what) {
        try { nativeNote(what); } catch (UnsatisfiedLinkError ignored) { }
    }

    // The NieR controls editor's existing NAME:x,y,r format is kept. Each named touch control is
    // translated into the host's native touch-control structure before the game starts.
    private static void applyTouchConfig(Map<String, String> config) {
        float[][] points = new float[ControlsEditor.NAMES.length][];
        for (int i = 0; i < points.length; i++) points[i] = ControlsEditor.DEFAULTS[i].clone();
        String serialized = config.get("NX_TOUCH_LAYOUT");
        if (serialized != null) {
            for (String item : serialized.split(";")) {
                int colon = item.indexOf(':');
                if (colon < 0) continue;
                String[] xyz = item.substring(colon + 1).split(",");
                if (xyz.length != 3) continue;
                for (int i = 0; i < ControlsEditor.NAMES.length; i++) {
                    if (!ControlsEditor.NAMES[i].equals(item.substring(0, colon))) continue;
                    try { points[i] = new float[] {Float.parseFloat(xyz[0]), Float.parseFloat(xyz[1]), Float.parseFloat(xyz[2])}; }
                    catch (NumberFormatException ignored) { }
                    break;
                }
            }
        }
        if ("1".equals(config.get("NX_TOUCH_MIRROR"))) points[ControlsEditor.STICK][0] = 1f - points[ControlsEditor.STICK][0];
        float scale = 1f;
        try { scale = Math.max(50, Math.min(160, Integer.parseInt(config.get("NX_TOUCH_SIZE")))) / 100f; }
        catch (Exception ignored) { }
        // Host input_map.h / dm_input.h: NXT_BUTTON=0, NXT_STICK=1; Switch button bits.
        final int[] buttonBits = {1, 2, 4, 8, 128, 512, 64, 256, 2048, 1024, 8192, 32768, 4096, 16384, 0, 16, 32};
        final int[] kinds = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0};
        float[] nativeControls = new float[ControlsEditor.NAMES.length * 6];
        for (int i = 0; i < points.length; i++) {
            int o = i * 6;
            nativeControls[o] = kinds[i];
            nativeControls[o + 1] = buttonBits[i];
            nativeControls[o + 2] = 0; // left stick
            nativeControls[o + 3] = points[i][0];
            nativeControls[o + 4] = points[i][1];
            nativeControls[o + 5] = points[i][2] * (i == ControlsEditor.STICK ? 1f : scale);
        }
        try {
            nativeSetTouchControls(nativeControls);
            nativeTouchControlsEnable(!"0".equals(config.get("NX_TOUCH_SHOW")));
        } catch (UnsatisfiedLinkError ignored) { }
    }

    private static String[] runtimeEnvironment(File data, File pack, Map<String, String> config, File files) {
        ArrayList<String> env = new ArrayList<>();
        File romfs = new File(data, "extract/romfs");
        File save = SaveFiles.saveDir();
        File temp = new File(data, "user/temp");
        File shaders = new File(pack, "shaders");
        File[] versions = shaders.listFiles();
        File library = null;
        if (versions != null) {
            for (File version : versions) {
                File candidate = new File(version, "dmsh_vk.lib");
                if (version.isDirectory() && version.getName().startsWith("v-") && candidate.isFile()) {
                    if (library != null) throw new IllegalStateException("More than one Vulkan shader library was found");
                    library = candidate;
                }
            }
        }
        if (library == null) throw new IllegalStateException("The Vulkan shader library is missing");
        romfs.mkdirs(); save.mkdirs(); temp.mkdirs();
        env.add("DM_ROMFS=" + romfs.getAbsolutePath());
        env.add("DM_SAVE=" + save.getAbsolutePath());
        env.add("DM_TEMP=" + temp.getAbsolutePath());
        env.add("DM_VK_SHLIB=" + library.getAbsolutePath());
        env.add("NX_STAT_FILE=" + new File(getFilesDir(), "fps_stats.txt").getAbsolutePath());
        // The driver picked in the launcher (Mali needs one, such as PanVK: the stock driver cannot map guest memory).
        File drivers = new File(files, "gpu_driver");
        if (!"1".equals(config.get("NX_SYSTEM_DRIVER"))) {
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.FileReader(new File(drivers, "active.txt")))) {
                String name = reader.readLine();
                File driver = name == null ? null : new File(drivers, name.trim());
                if (driver != null && driver.isFile()) env.add("DM_VK_DRIVER=" + driver.getAbsolutePath());
            } catch (java.io.IOException ignored) {
                // No driver picked: the system's is used.
            }
        }
        env.add("DM_FPS_TARGET=" + config.getOrDefault("NX_FPS_CAP", "60"));
        String res = config.getOrDefault("RESOLUTION", "720p");
        String renderScale = "1080p".equals(res) ? "1.0" : ("720p".equals(res) ? "0.67" : "0.5");
        env.add("DM_RENDER_SCALE=" + renderScale);
        env.add("DM_VK_CHUNK_PASS=0");
        env.add("DM_VK_GPUPROF=100");
        env.add("DM_VK_OCCLUSION=0");
        float drsFloor = 0.6f;
        try { drsFloor = Float.parseFloat(config.getOrDefault("NX_NIER_MIN_SCALE", "0.6")); } catch (Exception ignored) { }
        drsFloor = Math.max(0.5f, Math.min(0.8333f, drsFloor));
        String floorBits = String.format(Locale.US, "0x%08x", Float.floatToRawIntBits(drsFloor));
        env.add("DM_DYNAMIC_RESOLUTION=1");
        env.add("DM_DRS_FLOOR_ROWS=" +
                "3c10ec35c5ef4c3686b4053afb0e58e7,@0x128e068," + floorBits +
                ",@0x9bf568=0x1e254c80/@0x9bf578=0x54000489/@0x9bf528=0x72a7f00c5280000c/@0x9bf534=0x72a7f00c5280000c,NieR dynamic resolution;" +
                "e43525f22282a47785aaed2dfff6e2e9,@0x1290068," + floorBits +
                ",@0x9bf518=0x1e254c80/@0x9bf528=0x54000489/@0x9bf4d8=0x72a7f00c5280000c/@0x9bf4e4=0x72a7f00c5280000c,NieR dynamic resolution");
        env.add("DM_OPMODE=" + ("0".equals(config.get("NX_HANDHELD")) ? "1" : "0"));
        String language = config.get("language");
        if (language != null && !language.isEmpty() && !"auto".equals(language)) env.add("DM_LANG=" + language);
        for (java.util.Map.Entry<String, String> e : config.entrySet()) if (e.getKey().startsWith("DM_")) env.add(e.getKey() + "=" + e.getValue());
        return env.toArray(new String[0]);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(immersiveFlags());

        // One host per release: its profile is compiled in.
        String title = Titles.of(Launcher.dataDir());
        System.loadLibrary("nier_" + (Titles.supported(title) ? title : Titles.US));

        FrameLayout root = new FrameLayout(this);
        surfaceView = new SurfaceView(this);
        surfaceView.setFocusable(true);
        surfaceView.setFocusableInTouchMode(true);
        surfaceView.getHolder().setFormat(PixelFormat.OPAQUE);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1));
        touchOverlay = new TouchOverlay(this);
        root.addView(touchOverlay, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        surfaceView.requestFocus();

        try {
            File data = Launcher.dataDir();
            File pack = new File(data, "runtime-pack");
            Map<String, String> config = Launcher.readConfig(new File(data, "config.txt"));
            applyTouchConfig(config);
            String[] env = runtimeEnvironment(data, pack, config, getFilesDir());
            int rc = nativeStart(new String[] {"nier", pack.getAbsolutePath()}, env,
                    new File(data, "nx.log").getAbsolutePath(), data.getAbsolutePath());
            if (rc != 0) throw new IllegalStateException("host could not start (" + rc + ")");
            hostStarted = true;
        } catch (Throwable error) {
            showStartupError(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        }
    }

    private void showStartupError(String message) {
        new AlertDialog.Builder(this).setTitle("NieR:Automata")
                .setMessage("Could not start the runtime.\n\n" + message)
                .setPositiveButton("Back", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        finish();
                    }
                }).setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(DialogInterface dialog) {
                        finish();
                    }
                }).show();
    }

    private int immersiveFlags() {
        return View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { nativeSetSurface(holder.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { nativeSetSurface(holder.getSurface()); }
    @Override public void surfaceDestroyed(SurfaceHolder holder) { nativeSetSurface(null); }

    @Override protected void onStart() { super.onStart(); try { nativeLifecycle(2); } catch (UnsatisfiedLinkError ignored) { } }
    @Override protected void onResume() {
        super.onResume();
        getWindow().getDecorView().setSystemUiVisibility(immersiveFlags());
        if (touchOverlay != null) {
            touchOverlay.setVisibility(View.VISIBLE);
            touchOverlay.invalidate();
        }
        try { nativeLifecycle(3); } catch (UnsatisfiedLinkError ignored) { }
        note("GameActivity onResume, display " + getWindowManager().getDefaultDisplay().getRefreshRate() + " Hz");
    }
    @Override protected void onPause() {
        if (touchOverlay != null) touchOverlay.setVisibility(View.GONE);
        try { nativeLifecycle(0); } catch (UnsatisfiedLinkError ignored) { }
        note("GameActivity onPause");
        super.onPause();
    }
    @Override protected void onStop() {
        try { nativeLifecycle(1); } catch (UnsatisfiedLinkError ignored) { }
        note("GameActivity onStop");
        super.onStop();
    }
    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        try { nativeLifecycle(focus ? 5 : 4); } catch (UnsatisfiedLinkError ignored) { }
        if (focus) getWindow().getDecorView().setSystemUiVisibility(immersiveFlags());
        note("GameActivity window focus " + focus);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (nativeInputKey(event.getDeviceId(), event.getKeyCode(), event.getAction() == KeyEvent.ACTION_DOWN)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_CLASS_JOYSTICK) == InputDevice.SOURCE_CLASS_JOYSTICK
                || (event.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) {
            int[] candidates = {MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RX,
                    MotionEvent.AXIS_RY, MotionEvent.AXIS_RZ, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y,
                    MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS, MotionEvent.AXIS_BRAKE};
            InputDevice device = event.getDevice();
            if (device != null) {
                int count = 0;
                for (int axis : candidates) if (device.getMotionRange(axis) != null) count++;
                int[] axes = new int[count];
                float[] values = new float[count];
                for (int i = 0, j = 0; i < candidates.length; i++) {
                    if (device.getMotionRange(candidates[i]) != null) {
                        axes[j] = candidates[i];
                        values[j++] = event.getAxisValue(candidates[i]);
                    }
                }
                if (count > 0 && nativeInputAxes(event.getDeviceId(), axes, values)) return true;
            }
        }
        return super.dispatchGenericMotionEvent(event);
    }

    private void forwardTouch(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int first = (action == MotionEvent.ACTION_MOVE) ? 0 : index;
        int last = (action == MotionEvent.ACTION_MOVE) ? event.getPointerCount() - 1 : index;
        float width = Math.max(1f, touchOverlay.getWidth());
        float height = Math.max(1f, touchOverlay.getHeight());
        for (int i = first; i <= last; i++) {
            nativeInputTouch(action, event.getPointerId(i), event.getX(i) / width, event.getY(i) / height);
        }
        touchOverlay.invalidate();
    }

    @Override public void onBackPressed() {
        apply("NX_MENU_OPEN", "1");
        startActivity(new Intent(this, GameMenu.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    // The existing NieR controls editor remains authoritative for positions; this view only draws
    // the controls from the host API and forwards the same touch stream to that API.
    private final class TouchOverlay extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private long lastRefresh;

        TouchOverlay(Context context) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            setWillNotDraw(false);
            setClickable(true);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Map<String, String> config = Launcher.readConfig(new File(Launcher.dataDir(), "config.txt"));
            boolean stats = "1".equals(config.get("NX_SHOW_FPS")) || "1".equals(config.get("NX_STAT_ALL"));
            if (stats) drawStats(canvas);
            if ("0".equals(config.get("NX_TOUCH_SHOW")) || "1".equals(config.get("NX_TOUCH_HIDE"))) {
                if (stats) postInvalidateDelayed(400);
                return;
            }
            int opacity = 85;
            try { opacity = Integer.parseInt(config.getOrDefault("NX_TOUCH_OPACITY", "85")); } catch (Exception ignored) { }
            opacity = Math.max(30, Math.min(100, opacity));
            float[] controls;
            float[] state;
            try { controls = nativeTouchControls(); state = nativeTouchState(); }
            catch (UnsatisfiedLinkError e) { return; }
            if (controls == null || controls.length < 6) return;
            float w = getWidth(), h = getHeight();
            for (int i = 0, n = controls.length / 6; i < n; i++) {
                int o = i * 6;
                int kind = Math.round(controls[o]);
                int buttons = Math.round(controls[o + 1]);
                float cx = controls[o + 3] * w, cy = controls[o + 4] * h, r = controls[o + 5] * h;
                if (!(r > 0) || cx < 0 || cy < 0) continue;
                boolean held = state != null && state.length >= i * 3 + 1 && state[i * 3] != 0;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.argb((held ? 125 : 65) * opacity / 100, 235, 230, 210));
                canvas.drawCircle(cx, cy, r, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1.5f * density, r * 0.045f));
                paint.setColor(Color.argb((held ? 230 : 150) * opacity / 100, 248, 244, 224));
                canvas.drawCircle(cx, cy, r, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(Math.max(10f * density, r * (kind == 1 ? 0.27f : 0.54f)));
                paint.setColor(Color.argb(235 * opacity / 100, 255, 255, 255));
                String label = touchLabel(kind, buttons, Math.round(controls[o + 2]));
                if (kind == 1 && state != null && state.length >= i * 3 + 3) {
                    float sx = state[i * 3 + 1], sy = state[i * 3 + 2];
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f * density);
                    canvas.drawCircle(cx + sx * r * 0.58f, cy - sy * r * 0.58f, r * 0.23f, paint);
                    paint.setStyle(Paint.Style.FILL);
                }
                canvas.drawText(label, cx, cy - (paint.ascent() + paint.descent()) / 2f, paint);
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastRefresh > 90) { lastRefresh = now; postInvalidateDelayed(90); }
        }

        private void drawStats(Canvas canvas) {
            File file = new File(getContext().getFilesDir(), "fps_stats.txt");
            if (System.currentTimeMillis() - file.lastModified() > 5000) return;
            List<String[]> rows = new ArrayList<>();
            try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.FileReader(file))) {
                for (String line; (line = in.readLine()) != null; ) {
                    String[] part = line.split("\t");
                    if (part.length == 3) rows.add(part);
                }
            } catch (java.io.IOException e) { return; }
            if (rows.isEmpty()) return;
            float row = 16f * density, pad = 8f * density, width = 170f * density;
            float left = getWidth() * 0.17f, top = 6f * density;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(170, 20, 20, 26));
            canvas.drawRoundRect(left, top, left + width, top + pad * 2 + row * rows.size(), 12f * density, 12f * density, paint);
            paint.setTextSize(12f * density);
            for (int i = 0; i < rows.size(); i++) {
                String[] part = rows.get(i);
                float y = top + pad + row * i + 12f * density;
                paint.setTextAlign(Paint.Align.LEFT);
                paint.setColor(labelColor(part[0]));
                canvas.drawText(part[0], left + pad, y, paint);
                paint.setTextAlign(Paint.Align.RIGHT);
                paint.setColor(valueColor(part[2]));
                canvas.drawText(part[1], left + width - pad, y, paint);
            }
        }

        private int labelColor(String label) {
            if (label.startsWith("FPS")) return Color.rgb(225, 130, 175);
            if (label.equals("GPU")) return Color.rgb(170, 140, 240);
            if (label.equals("CPU")) return Color.rgb(120, 160, 240);
            if (label.equals("RAM") || label.equals("VRAM")) return Color.rgb(100, 200, 170);
            return Color.rgb(230, 110, 110);
        }

        private int valueColor(String tint) {
            if ("1".equals(tint)) return Color.rgb(120, 230, 130);
            if ("2".equals(tint)) return Color.rgb(250, 210, 90);
            if ("3".equals(tint)) return Color.rgb(250, 105, 90);
            return Color.WHITE;
        }

        private String touchLabel(int kind, int buttons, int stick) {
            if (kind == 1) return stick == 0 ? "LS" : "RS";
            switch (buttons) {
                case 1: return "A"; case 2: return "B"; case 4: return "X"; case 8: return "Y";
                case 16: return "L3"; case 32: return "R3"; case 64: return "L"; case 128: return "R";
                case 256: return "ZL"; case 512: return "ZR"; case 1024: return "+"; case 2048: return "−";
                case 4096: return "◀"; case 8192: return "▲"; case 16384: return "▶"; case 32768: return "▼";
                default: return kind == 2 ? "D" : "•";
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            forwardTouch(event);
            return true;
        }
    }

    // Quit game: return to the launcher in a fresh process; the host is one-shot per process.
    static void quitToLauncher(Activity from) {
        Intent launcher = new Intent(from, Launcher.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        from.startActivity(new Intent(from, RestartActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("next", launcher).putExtra("pid", Process.myPid()));
    }
}
