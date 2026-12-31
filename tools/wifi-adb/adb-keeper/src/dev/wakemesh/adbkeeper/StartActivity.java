package dev.wakemesh.adbkeeper;

import android.app.Activity;
import android.os.Bundle;

/** Shows nothing. One start from adb is needed after the installation: before it Android sends no boot events. */
public final class StartActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        KeeperJob.schedule(this);
        finish();
    }
}
