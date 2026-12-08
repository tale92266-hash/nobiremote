package com.nobi.nobiremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restarts the connection service after reboot/update if it was switched on. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        // BootReceiver only ships in the Plugin app.
        boolean shouldRun = Prefs.hostEnabled(context);
        if (shouldRun && !Prefs.pairingCode(context).isEmpty()) {
            RemoteService.start(context);
        }
    }
}
