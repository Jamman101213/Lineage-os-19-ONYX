package com.onyx.updater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * At boot: reports the result of an update the flasher just installed and
 * deletes the update files, then checks for updates once online and every
 * 3 hours after that.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                Updates.finishUpdate(context);
                Updates.scheduleSoon(context);
                Updates.schedulePeriodic(context);
            } finally {
                pending.finish();
            }
        }, "onyx-boot").start();
    }
}
