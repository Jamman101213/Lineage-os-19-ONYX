package com.onyx.updater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * At boot: deletes the downloaded update once TWRP has used it (TWRP
 * deletes its script when it runs it) and any half-finished download,
 * then checks for updates once online and every 3 hours after that.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Updates.PARTIAL.delete();
        if (!Updates.SCRIPT.exists()) {
            Updates.PACKAGE.delete();
        }
        Updates.scheduleSoon(context);
        Updates.schedulePeriodic(context);
    }
}
