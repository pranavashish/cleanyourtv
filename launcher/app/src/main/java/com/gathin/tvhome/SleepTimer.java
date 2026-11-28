package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.Toast;

/**
 * bento_home's sleep timer: an alarm at the chosen time, which asks HomeKeyService (the launcher's accessibility
 * helper, already bound on this TV for its remote buttons) for the lock-screen global action, the standby key of an
 * Android TV. The repo's Sleep Timer add-on uses the same action. One minute before, a toast warns, so a film can be
 * saved by setting the timer again from Home. Without the helper bound the TV cannot be put to sleep from an app;
 * the warning says so instead of failing quietly.
 */
public final class SleepTimer extends BroadcastReceiver {
    static final String PREFS = "bento_sleep";
    private static final String ACTION_SLEEP = "com.gathin.tvhome.SLEEP_NOW";
    private static final String ACTION_WARN = "com.gathin.tvhome.SLEEP_WARN";
    static final int[] STEPS = {0, 30, 60, 90};

    /** The time the TV sleeps, in ms since the epoch, or 0 when no timer is set. */
    static long endsAt(Context ctx) {
        long at = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("ends_at", 0);
        return at > System.currentTimeMillis() ? at : 0;
    }

    /** Off, 30, 60, 90 minutes, then off again: the next step after the one now running. */
    static int next(Context ctx) {
        long left = endsAt(ctx) - System.currentTimeMillis();
        int mins = left > 0 ? (int) Math.ceil(left / 60000.0) : 0;
        for (int step : STEPS) if (step > mins) return step;
        return 0;
    }

    static void set(Context ctx, int minutes) {
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        PendingIntent sleep = pending(ctx, ACTION_SLEEP), warn = pending(ctx, ACTION_WARN);
        am.cancel(sleep);
        am.cancel(warn);
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        if (minutes <= 0) {
            e.remove("ends_at").apply();
            return;
        }
        long at = System.currentTimeMillis() + minutes * 60_000L;
        e.putLong("ends_at", at).apply();
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, sleep);
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at - 60_000L, warn);
    }

    private static PendingIntent pending(Context ctx, String action) {
        Intent i = new Intent(ctx, SleepTimer.class).setAction(action);
        return PendingIntent.getBroadcast(ctx, action.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        HomeKeyService helper = HomeKeyService.running;
        if (ACTION_WARN.equals(intent.getAction())) {
            Toast.makeText(ctx, helper != null ? "The TV sleeps in 1 minute. Set the timer again on Home to stay up."
                    : "Sleep timer: the Home button helper is off, so the TV cannot switch itself off.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!ACTION_SLEEP.equals(intent.getAction())) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("ends_at").apply();
        if (helper != null) helper.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
    }
}
