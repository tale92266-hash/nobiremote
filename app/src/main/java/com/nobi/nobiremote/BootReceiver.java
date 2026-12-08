package com.nobi.nobiremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restarts the connection service after reboot/update if it was switched on. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String role = Prefs.role(context);
        boolean shouldRun = (Prefs.ROLE_HOST.equals(role) && Prefs.hostEnabled(context))
                || (Prefs.ROLE_ADMIN.equals(role) && Prefs.adminEnabled(context));
        if (shouldRun && !Prefs.pairingCode(context).isEmpty()) {
            RemoteService.start(context);
        }
    }
}
