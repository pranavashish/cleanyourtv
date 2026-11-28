package com.gathin.tvhome;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * bento_home's welcome (theme "welcome_text", e.g. "Welcome Pranav"): the first time Home comes up after the TV
 * starts, and again whenever the screen has been off since the last welcome, the text types itself out over the
 * frosted wallpaper with a glowing caret, holds until 3 s, and fades into Home. Any key skips it.
 *
 * "The screen was off" is remembered in preferences, not taken from a live broadcast: Hisense standby kills Home, so
 * the launcher that comes back after a wake is a new process that saw no SCREEN_ON.
 */
final class WelcomeOverlay {
    private static final String PREFS = "bento_welcome";
    private static final long TOTAL_MS = 3000, TYPE_MS = 1300, FADE_MS = 450;

    private final Activity activity;
    private final FrameLayout root;
    private final String text;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private View shown;

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                prefs.edit().putLong("off_at", System.currentTimeMillis()).apply();
            }
        }
    };

    WelcomeOverlay(Activity activity, FrameLayout root, String text) {
        this.activity = activity;
        this.root = root;
        this.text = text;
        prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        activity.registerReceiver(screen, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    }

    void close() {
        try {
            activity.unregisterReceiver(screen);
        } catch (IllegalArgumentException ignored) {
        }
        main.removeCallbacksAndMessages(null);
    }

    /** Called when Home comes to the front: shows the welcome if the TV started or the screen was off since the last. */
    void maybeShow() {
        if (shown != null) return;
        int boot = Settings.Global.getInt(activity.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        long offAt = prefs.getLong("off_at", 0), shownAt = prefs.getLong("shown_at", 0);
        boolean newBoot = boot != prefs.getInt("boot", -2);
        if (!newBoot && offAt <= shownAt) return;
        prefs.edit().putInt("boot", boot).putLong("shown_at", System.currentTimeMillis()).apply();
        show();
    }

    /** A key while the welcome is up skips it; true when the key was taken. */
    boolean onKey(KeyEvent event) {
        if (shown == null) return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN) dismiss(true);
        return true;
    }

    private void show() {
        float density = activity.getResources().getDisplayMetrics().density;
        FrameLayout layer = new FrameLayout(activity) {
            private final Paint frostPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
            private final Matrix m = new Matrix();

            @Override
            protected void dispatchDraw(Canvas canvas) {
                Bitmap frost = FrostSource.get();
                if (frost != null && getWidth() > 0) {
                    float s = Math.max(getWidth() / (float) frost.getWidth(), getHeight() / (float) frost.getHeight());
                    m.setScale(s, s);
                    m.postTranslate((getWidth() - frost.getWidth() * s) / 2f, (getHeight() - frost.getHeight() * s) / 2f);
                    BitmapShader sh = new BitmapShader(frost, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    sh.setLocalMatrix(m);
                    frostPaint.setShader(sh);
                    canvas.drawRect(0, 0, getWidth(), getHeight(), frostPaint);
                }
                canvas.drawColor(0x8C04060E);
                super.dispatchDraw(canvas);
            }
        };
        layer.setWillNotDraw(false);
        layer.setBackgroundColor(Color.TRANSPARENT);
        layer.setClickable(true);

        TextView line = new TextView(activity);
        line.setTypeface(UiFont.get(activity, R.string.font_light));
        line.setTextColor(Color.WHITE);
        line.setTextSize(TypedValue.COMPLEX_UNIT_SP, 64);
        line.setLetterSpacing(0.02f);
        line.setShadowLayer(28 * density, 0, 0, 0xCC7FA8FF);
        line.setGravity(Gravity.CENTER);
        layer.addView(line, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

        root.addView(layer, new FrameLayout.LayoutParams(-1, -1));
        shown = layer;
        layer.setAlpha(0f);
        layer.animate().alpha(1f).setDuration(220).start();

        // Type the text out, the caret blinking after it.
        int n = text.length();
        long step = Math.max(40, TYPE_MS / Math.max(1, n));
        for (int i = 0; i <= n; i++) {
            final int k = i;
            main.postDelayed(() -> line.setText(text.substring(0, k) + "▏"), 250 + step * i);
        }
        for (int b = 0; b < 4; b++) {
            final boolean on = b % 2 == 1;
            main.postDelayed(() -> line.setText(text + (on ? "▏" : " ")), 250 + step * n + 300L * (b + 1));
        }
        main.postDelayed(() -> dismiss(false), TOTAL_MS);
    }

    private void dismiss(boolean quick) {
        View v = shown;
        if (v == null) return;
        shown = null;
        main.removeCallbacksAndMessages(null);
        v.animate().cancel();
        v.animate().alpha(0f).setDuration(quick ? 150 : FADE_MS).withEndAction(() -> root.removeView(v)).start();
    }
}
