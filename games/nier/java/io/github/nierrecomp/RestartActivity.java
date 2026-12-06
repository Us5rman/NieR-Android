package io.github.nierrecomp;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Process;

// Runs in its own process (":restart"): ends the game's process, then starts the launcher, which comes up in a fresh
// one. Started by GameActivity.quitToLauncher.
public class RestartActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent i = getIntent();
        int pid = i.getIntExtra("pid", -1);
        Intent next = i.getParcelableExtra("next");
        if (pid > 0) Process.killProcess(pid);
        if (next != null) startActivity(next);
        finish();
        Runtime.getRuntime().exit(0);
    }
}
