package io.github.nierrecomp;

import android.app.NativeActivity;
import android.content.Intent;

public class GameActivity extends NativeActivity {
    static native void nativeSetting(String key, String value);

    static void apply(String key, String value) {
        try {
            nativeSetting(key, value);
        } catch (UnsatisfiedLinkError e) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        apply("NX_MENU_OPEN", "0");
    }

    @Override
    public void onBackPressed() {
        apply("NX_MENU_OPEN", "1");
        startActivity(new Intent(this, GameMenu.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }
}
