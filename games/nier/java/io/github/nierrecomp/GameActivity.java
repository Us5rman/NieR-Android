package io.github.nierrecomp;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.Intent;
import android.os.Process;

public class GameActivity extends NativeActivity {
    static {
        try {
            System.loadLibrary("nier");
        } catch (UnsatisfiedLinkError e) {
        }
    }

    static native void nativeSetting(String key, String value);

    static void apply(String key, String value) {
        try {
            nativeSetting(key, value);
        } catch (UnsatisfiedLinkError e) {
        }
    }

    // Quit game: back to the launcher, not to Android's home screen. The game cannot start twice in one process, so
    // a helper process (RestartActivity) ends this one first.
    static void quitToLauncher(Activity from) {
        Intent launcher = new Intent(from, Launcher.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        from.startActivity(new Intent(from, RestartActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("next", launcher).putExtra("pid", Process.myPid()));
    }

    static native void nativeNote(String text);

    static void note(String what) {
        try {
            nativeNote(what);
        } catch (UnsatisfiedLinkError e) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        apply("NX_MENU_OPEN", "0");
        note("GameActivity onResume, display " + getWindowManager().getDefaultDisplay().getRefreshRate() + " Hz");
    }

    @Override
    protected void onPause() {
        super.onPause();
        note("GameActivity onPause");
    }

    @Override
    protected void onStop() {
        super.onStop();
        note("GameActivity onStop");
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        note("GameActivity window focus " + focus);
    }

    @Override
    public void onBackPressed() {
        apply("NX_MENU_OPEN", "1");
        startActivity(new Intent(this, GameMenu.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }
}
