package com.broom.launcher;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * Makes the remote's extra home buttons (PatchWall / Mi button) open Broom Home, and bounces
 * any PatchWall home screen that Xiaomi's services still try to start. Input-source popup,
 * parental-lock password and other PatchWall screens are left alone.
 */
public class KeyRemapService extends AccessibilityService {
    private static final Set<String> PATCHWALL_HOME = new HashSet<>();
    static {
        for (String s : new String[]{"PatchWallActivity", "BannerLogoA", "BannerLogoB", "BannerLogoC", "BannerLogoD",
                "TvPlusTrampolineActivity", "HomeIntentActivity", "MainActivity"})
            PATCHWALL_HOME.add(s);
    }

    static Set<Integer> keys(android.content.Context c) {
        Set<Integer> out = new HashSet<>();
        String s = Theme.prefs(c).getString("remap_keys", "");
        for (String k : s.split(",")) try { if (!k.isEmpty()) out.add(Integer.parseInt(k.trim())); } catch (Exception ignored) { }
        return out;
    }

    private final Handler h = new Handler();
    private String lastPkg;
    private ScorePopup popup;
    private MarketAlerts alerts;
    private NetMonitor net;
    private Pulse pulse;
    private boolean sleepWarned;
    private final Runnable sleepCheck = new Runnable() {
        @Override public void run() {
            long at = Theme.prefs(KeyRemapService.this).getLong("sleep_at", 0);
            if (at > 0) {
                long left = at - System.currentTimeMillis();
                if (left < -90000L) {
                    // stale timer (e.g. after a restart or standby): never act on it, just clear it
                    Theme.prefs(KeyRemapService.this).edit().remove("sleep_at").commit();
                    sleepWarned = false;
                } else if (left <= 0) {
                    Theme.prefs(KeyRemapService.this).edit().remove("sleep_at").commit();   // written before the TV goes off
                    sleepWarned = false;
                    android.util.Log.i("Broom", "sleep timer: turning TV off");
                    if (!performGlobalAction(8 /* GLOBAL_ACTION_LOCK_SCREEN: puts the TV to sleep */))
                        performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
                } else if (left <= 65000 && !sleepWarned) {
                    sleepWarned = true;
                    if (popup != null) popup.card("💤  SLEEP TIMER", "TV turns off in 1 minute — press any key to cancel", 0xFFFFD166);
                }
            }
            h.postDelayed(this, 15000);
        }
    };
    private final BroadcastReceiver demo = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if ("com.broom.launcher.MARKET_DEMO".equals(i.getAction())) { if (alerts != null) alerts.demo(); }
            else if ("com.broom.launcher.PULSE_TEST".equals(i.getAction())) Pulse.testAll();
            else if ("com.broom.launcher.SLEEP_TEST".equals(i.getAction()))
                Theme.prefs(c).edit().putLong("sleep_at", System.currentTimeMillis() + 70000L).apply();
            else if (popup != null) popup.demo();
        }
    };
    // ------------------------------------------------------------------ what the user already did since power-on
    /** True while the service runs: it then handles power-on itself and BootReceiver stays out of the way. */
    static volatile boolean connected;
    private static volatile long openedAt;         // elapsedRealtime of the last app opened from Broom
    private long powerOnAt, lastKeyAt;             // elapsedRealtime
    private String lastApp;                        // last app in front, PatchWall not counted

    private static int bootCount(Context c) { return android.provider.Settings.Global.getInt(c.getContentResolver(), "boot_count", 0); }

    /** Broom's home was on screen since this restart (kept in prefs: Android may have restarted Broom's process since). */
    static boolean seenThisBoot(Context c) { int n = bootCount(c); return n > 0 && Theme.prefs(c).getInt("seen_boot", -1) == n; }
    static void markSeen(Context c) { if (!seenThisBoot(c)) Theme.prefs(c).edit().putInt("seen_boot", bootCount(c)).apply(); }

    private static boolean openedThisBoot(Context c) { int n = bootCount(c); return n > 0 && Theme.prefs(c).getInt("opened_boot", -1) == n; }
    /** The user opened something from Broom: from now on power-on must not pull them back. */
    static void markOpened(Context c) {
        openedAt = android.os.SystemClock.elapsedRealtime();
        if (!openedThisBoot(c)) Theme.prefs(c).edit().putInt("opened_boot", bootCount(c)).apply();
    }
    private boolean userBusy() { return openedAt > powerOnAt; }

    private final Runnable forceHome = new Runnable() {
        @Override public void run() {
            if (!powerOnHome(KeyRemapService.this) || onHdmi || userBusy()) return;
            if (openWokenDevice()) return;
            android.util.Log.i("Broom", "power-on: opening Broom Home (last=" + lastPkg + ")");
            if (morningBriefing()) return;
            goHome();
        }
    };
    /** Live TV sometimes starts a few seconds late; bounce it once more if it took over. */
    private final Runnable recheck = new Runnable() {
        @Override public void run() {
            if (!powerOnHome(KeyRemapService.this) || onHdmi || userBusy()) return;
            if (openWokenDevice()) return;
            if ("com.android.tv".equals(lastPkg)) {
                android.util.Log.i("Broom", "power-on: Live TV took over, reopening Broom");
                goHome();
            }
        }
    };
    /** Set once this power-on switched to an HDMI device, so nothing bounces it back to Broom. */
    private boolean onHdmi;
    private void powerOn() {
        onHdmi = false;
        powerOnAt = android.os.SystemClock.elapsedRealtime();
        h.removeCallbacks(forceHome); h.removeCallbacks(recheck);
        h.postDelayed(forceHome, 2500);
        h.postDelayed(recheck, 7000);
        h.postDelayed(recheck, 12000);
        h.postDelayed(recheck, 20000);   // after a cold boot the HDMI-CEC device list takes a while to fill in
    }

    static boolean powerOnDevice(Context c) { return Theme.prefs(c).getBoolean("power_on_device", true); }

    /**
     * Power-on helper: if an HDMI-CEC device (Fire TV, set-top box…) is switched on, it is almost
     * always what turned the TV on, so open its HDMI input instead of Broom. Its own "switch to me"
     * message is often lost while the TV is still starting up.
     */
    private boolean openWokenDevice() {
        if (!powerOnDevice(this)) return false;
        try {
            android.media.tv.TvInputManager tim = (android.media.tv.TvInputManager) getSystemService(Context.TV_INPUT_SERVICE);
            if (tim == null) return false;
            for (android.media.tv.TvInputInfo in : tim.getTvInputList()) {
                String parent = in.getParentId();
                if (parent == null) continue;   // CEC devices are child inputs of their HDMI port
                int st = tim.getInputState(in.getId());
                if (st != android.media.tv.TvInputManager.INPUT_STATE_CONNECTED) continue;
                android.util.Log.i("Broom", "power-on: " + in.loadLabel(this) + " is on, opening " + parent);
                Intent i = new Intent(Intent.ACTION_VIEW, android.media.tv.TvContract.buildChannelUriForPassthroughInput(parent));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                onHdmi = true;
                return true;
            }
        } catch (Exception e) { android.util.Log.w("Broom", "power-on: HDMI check failed", e); }
        return false;
    }
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { powerOn(); }
    };

    /** First switch-on between 6 and 10 AM each day opens the Briefing screen (if enabled). */
    private boolean morningBriefing() {
        android.content.SharedPreferences p = Theme.prefs(this);
        if (!p.getBoolean("morning_brief", true)) return false;
        java.util.Calendar now = java.util.Calendar.getInstance();
        int hr = now.get(java.util.Calendar.HOUR_OF_DAY);
        String today = now.get(java.util.Calendar.YEAR) + "-" + now.get(java.util.Calendar.DAY_OF_YEAR);
        if (hr < 6 || hr >= 10 || today.equals(p.getString("brief_day", ""))) return false;
        p.edit().putString("brief_day", today).apply();
        Intent i = new Intent(this, BriefingActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        return true;
    }

    static boolean powerOnHome(Context c) { return Theme.prefs(c).getBoolean("power_on_home", true); }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        registerReceiver(screenOn, new IntentFilter(Intent.ACTION_SCREEN_ON));
        android.util.Log.i("Broom", "button helper connected");
        popup = new ScorePopup(this);
        popup.start();
        alerts = new MarketAlerts(this, popup);
        alerts.start();
        pulse = new Pulse(this, popup);
        pulse.start();
        net = new NetMonitor(this);
        net.start();
        StillWatching.start(this);   // "Still watching?" standby
        // a timer left over from before this start (crash, update, standby, restart) is discarded
        long at = Theme.prefs(this).getLong("sleep_at", 0);
        if (at > 0 && (!BroomApp.clockOk() || at < System.currentTimeMillis() + 60000L)) Theme.prefs(this).edit().remove("sleep_at").commit();
        h.postDelayed(sleepCheck, 15000);
        IntentFilter df = new IntentFilter("com.broom.launcher.SCORE_DEMO");
        df.addAction("com.broom.launcher.MARKET_DEMO");
        df.addAction("com.broom.launcher.SLEEP_TEST");
        df.addAction("com.broom.launcher.PULSE_TEST");
        registerReceiver(demo, df, android.Manifest.permission.DUMP, null);
        connected = true;
        watchRemote();
        // fresh boot; not when Android only restarted this service while the user is already in an app
        if (android.os.SystemClock.elapsedRealtime() < 5 * 60 * 1000 && !openedThisBoot(this)) powerOn();
    }

    @Override public void onDestroy() {
        connected = false;
        if (remoteListener != null) try { ((android.hardware.input.InputManager) getSystemService(Context.INPUT_SERVICE)).unregisterInputDeviceListener(remoteListener); } catch (Exception ignored) { }
        try { unregisterReceiver(screenOn); } catch (Exception ignored) { }
        try { unregisterReceiver(demo); } catch (Exception ignored) { }
        if (popup != null) popup.stop();
        if (alerts != null) alerts.stop();
        if (pulse != null) pulse.stop();
        if (net != null) net.stop();
        StillWatching.stop();
        h.removeCallbacks(sleepCheck);
        super.onDestroy();
    }

    @Override protected boolean onKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (lastKeyAt == 0) remoteLog("first key, reached Broom after " + (android.os.SystemClock.uptimeMillis() - e.getEventTime()) + " ms");
            lastKeyAt = android.os.SystemClock.elapsedRealtime();
        }
        if (sleepWarned && e.getAction() == KeyEvent.ACTION_DOWN) {        // any key cancels a pending sleep
            Theme.prefs(this).edit().remove("sleep_at").commit();
            sleepWarned = false;
            if (popup != null) popup.card("💤  SLEEP TIMER", "Cancelled", 0xFF4CD964);
        }
        if (StillWatching.onKey(e)) return true;   // restarts its idle clock; swallows the key that dismisses its card
        if (!keys(this).contains(e.getKeyCode())) return false;
        if (e.getAction() == KeyEvent.ACTION_UP) goHome();
        return true;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        String pkg = String.valueOf(e.getPackageName());
        if (!pkg.equals("android") && !pkg.equals("com.android.systemui")) { lastPkg = pkg; if (popup != null) popup.foreground = pkg; if (pulse != null) pulse.foreground = pkg; if (net != null) net.foreground = pkg; }
        StillWatching.window(pkg);
        if (!"com.mitv.tvhome.atv".equals(pkg)) {
            if (!pkg.equals("android") && !pkg.equals("com.android.systemui")) lastApp = pkg;
            return;
        }
        String cls = String.valueOf(e.getClassName());
        String simple = cls.substring(cls.lastIndexOf('.') + 1);
        if (PATCHWALL_HOME.contains(simple) && !backToApp()) goHome();
    }

    // ------------------------------------------------------------------ how long the remote takes after a restart
    /* A Bluetooth remote only works once it has reconnected. files/remote-boot.txt keeps, for the first minutes after
       each restart, when it connected and when its first key arrived, to tell a slow remote from a slow TV. */
    private android.hardware.input.InputManager.InputDeviceListener remoteListener;
    private void watchRemote() {
        final android.hardware.input.InputManager im = (android.hardware.input.InputManager) getSystemService(Context.INPUT_SERVICE);
        if (im == null) return;
        StringBuilder b = new StringBuilder();
        for (int id : im.getInputDeviceIds()) { android.view.InputDevice d = im.getInputDevice(id); if (d != null && !d.isVirtual()) b.append(d.getName()).append("; "); }
        remoteLog("Broom started, inputs: " + b);
        remoteListener = new android.hardware.input.InputManager.InputDeviceListener() {
            @Override public void onInputDeviceAdded(int id) { android.view.InputDevice d = im.getInputDevice(id); if (d != null) remoteLog("connected: " + d.getName()); }
            @Override public void onInputDeviceRemoved(int id) { }
            @Override public void onInputDeviceChanged(int id) { }
        };
        im.registerInputDeviceListener(remoteListener, h);
    }

    private void remoteLog(String what) {
        long up = android.os.SystemClock.elapsedRealtime();
        if (up > 15 * 60000L) return;
        java.io.File dir = getExternalFilesDir(null);
        if (dir == null) return;
        java.io.File f = new java.io.File(dir, "remote-boot.txt");
        if (f.length() > 20000) f.delete();
        try (java.io.FileWriter w = new java.io.FileWriter(f, true)) { w.write("boot " + bootCount(this) + "  +" + up / 1000 + " s  " + what + "\n"); } catch (Exception ignored) { }
    }

    /** PatchWall sometimes starts by itself in the first minutes after a restart. If that covers an app the user
     *  opened, and no key was just pressed, bring the app back instead of going home. */
    private boolean backToApp() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now > 10 * 60000L || now - lastKeyAt < 4000 || openedAt == 0) return false;
        if (lastApp == null || lastApp.equals(getPackageName()) || StillWatching.isHdmi(lastApp)) return false;
        android.content.pm.PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(lastApp);
        if (i == null) i = pm.getLaunchIntentForPackage(lastApp);
        if (i == null) return false;
        android.util.Log.i("Broom", "PatchWall started by itself, back to " + lastApp);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); return true; } catch (Exception e) { return false; }
    }

    private void goHome() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
    }

    @Override public void onInterrupt() { }
}
