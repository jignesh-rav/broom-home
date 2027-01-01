package com.broom.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;

/**
 * Backup for opening Broom Home after a restart, for when the button helper (KeyRemapService) isn't running.
 * Android announces "boot completed" a minute or more after the home screen is up on a slow TV, so this must
 * never act once Broom has been on screen or an app has been opened: it would throw the user out of that app.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(final Context c, Intent intent) {
        if (!needed(c)) { android.util.Log.i("Broom", "boot completed: nothing to do"); return; }
        final PendingResult pr = goAsync();
        new Handler().postDelayed(new Runnable() {
            @Override public void run() {
                if (needed(c)) {
                    Intent i = new Intent(c, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    try { c.startActivity(i); } catch (Exception ignored) { }
                }
                pr.finish();
            }
        }, 2500);
    }

    private static boolean needed(Context c) {
        return KeyRemapService.powerOnHome(c) && !KeyRemapService.connected && !KeyRemapService.seenThisBoot(c);
    }
}
