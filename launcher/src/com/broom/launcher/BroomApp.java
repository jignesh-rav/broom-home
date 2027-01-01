package com.broom.launcher;

import android.app.Application;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;

/** Saves crash logs (files/crash.txt) and counts recent crashes so Home can fall back to safe mode. */
public class BroomApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler def = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    Theme.prefs(BroomApp.this).edit().putLong("crash_at", System.currentTimeMillis())
                            .putInt("crash_n", Theme.prefs(BroomApp.this).getInt("crash_n", 0) + 1).commit();
                    File dir = getExternalFilesDir(null);
                    if (dir != null) try (PrintWriter w = new PrintWriter(new FileWriter(new File(dir, "crash.txt"), true))) {
                        w.println("---- " + new java.util.Date());
                        e.printStackTrace(w);
                    }
                } catch (Throwable ignored) { }
                if (def != null) def.uncaughtException(t, e);
            }
        });
        // Not during the start-up rush: with a low limit Android kills and restarts the same apps over and over.
        long wait = settleLeft();
        if (wait == 0) applyBgLimit(this);
        else new android.os.Handler().postDelayed(new Runnable() { @Override public void run() { applyBgLimit(BroomApp.this); } }, wait);
    }

    /** Applies the "bg_limit" setting: how many apps Android keeps cached in the background (-1 = Android decides).
     *  Android forgets the limit at every restart, so Broom sets it again whenever it starts. Needs SET_PROCESS_LIMIT,
     *  granted by the installer (adb shell pm grant com.broom.launcher android.permission.SET_PROCESS_LIMIT). */
    static void applyBgLimit(android.content.Context c) {
        android.content.SharedPreferences p = Theme.prefs(c);
        if (!p.contains("bg_limit")) return;
        try {
            Object am = android.app.ActivityManager.class.getMethod("getService").invoke(null);
            // Looked up through Class.getDeclaredMethod itself, so Android 9's hidden-API check sees a system caller.
            java.lang.reflect.Method find = Class.class.getDeclaredMethod("getDeclaredMethod", String.class, Class[].class);
            java.lang.reflect.Method set = (java.lang.reflect.Method) find.invoke(am.getClass(), "setProcessLimit", new Class<?>[]{int.class});
            set.invoke(am, p.getInt("bg_limit", -1));
        } catch (Throwable ignored) { }
    }

    /** Without a clock battery, a TV starts years in the past (2019 on the Mi TV) and jumps to the real date once it is online. */
    static final long CLOCK_MIN = 1700000000000L;   // Nov 2023: any earlier "now" means the clock isn't set yet
    static boolean clockOk() { return System.currentTimeMillis() > CLOCK_MIN; }

    /** The first minutes after a restart belong to the apps the user opens: every app on the TV starts up then,
     *  and a 1 GB TV is already swapping. Broom's own background downloads wait until this is over. */
    static final long SETTLE_MS = 4 * 60000L;
    static long settleLeft() { return Math.max(0, SETTLE_MS - android.os.SystemClock.elapsedRealtime()); }

    /** True if Broom crashed twice within the last 3 minutes. */
    static boolean unstable(android.content.Context c) {
        android.content.SharedPreferences p = Theme.prefs(c);
        boolean recent = System.currentTimeMillis() - p.getLong("crash_at", 0) < 3 * 60000L;
        if (!recent && p.getInt("crash_n", 0) != 0) p.edit().putInt("crash_n", 0).apply();
        return recent && p.getInt("crash_n", 0) >= 2;
    }
}
