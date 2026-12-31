package dev.wakemesh.adbkeeper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** The system turns wireless debugging off at every boot. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        KeeperJob.schedule(context);
    }
}
