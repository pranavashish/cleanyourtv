package com.gathin.tvhome;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/**
 * bento_home's frosted glass: one small, blurred copy of the wallpaper on screen, made once each time the wallpaper
 * changes, which every glass panel draws its own slice of. Nothing is blurred while Home draws, so a panel costs one
 * scaled bitmap draw per frame, the same as the wallpaper itself. Android 11 has no RenderEffect, and a live blur of
 * the window behind a panel would cost a full-screen pass per frame on a 1-2 GB TV.
 */
final class FrostSource {
    interface Listener {
        void onFrostChanged();
    }

    /** The blurred copy is this many times smaller than the wallpaper on each side; drawn scaled up, it stays soft. */
    private static final int SHRINK = 8;
    private static final int RADIUS = 10;

    /** Set by bento_home before the wallpaper is decoded; off, the wallpaper code makes no frost at all. */
    static volatile boolean enabled;

    private static Bitmap frost;
    private static final List<Listener> LISTENERS = new ArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private FrostSource() {}

    static Bitmap get() {
        return frost;
    }

    static void listen(Listener l) {
        if (!LISTENERS.contains(l)) LISTENERS.add(l);
    }

    static void unlisten(Listener l) {
        LISTENERS.remove(l);
    }

    /** Publishes the frost for the wallpaper now on screen (null: no wallpaper, panels fall back to a plain tint). */
    static void set(Bitmap next) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> set(next));
            return;
        }
        Bitmap old = frost;
        frost = next;
        for (Listener l : new ArrayList<>(LISTENERS)) l.onFrostChanged();
        if (old != null && old != next) MAIN.postDelayed(old::recycle, 500);
    }

    /**
     * A blurred, shrunken copy of a software bitmap, or null when it cannot be made. Called from the wallpaper decoder,
     * before the picture moves to GPU memory where its pixels can no longer be read.
     */
    static Bitmap make(Bitmap source) {
        try {
            if (source == null || source.getConfig() == Bitmap.Config.HARDWARE) return null;
            int w = Math.max(1, source.getWidth() / SHRINK), h = Math.max(1, source.getHeight() / SHRINK);
            Bitmap small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            new Canvas(small).drawBitmap(source, null, new Rect(0, 0, w, h), paint);
            int[] px = new int[w * h];
            small.getPixels(px, 0, w, 0, 0, w, h);
            // Three box passes approximate a gaussian; each pass is horizontal then vertical.
            for (int pass = 0; pass < 3; pass++) {
                boxBlur(px, w, h, RADIUS / 2 + 1, true);
                boxBlur(px, w, h, RADIUS / 2 + 1, false);
            }
            small.setPixels(px, 0, w, 0, 0, w, h);
            return small;
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    /** One running-sum box blur along rows (horizontal) or columns, clamping at the edges. */
    static void boxBlur(int[] px, int w, int h, int r, boolean horizontal) {
        int len = horizontal ? w : h, lines = horizontal ? h : w;
        int[] line = new int[len];
        int span = r * 2 + 1;
        for (int l = 0; l < lines; l++) {
            for (int i = 0; i < len; i++) line[i] = px[horizontal ? l * w + i : i * w + l];
            int sa = 0, sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = line[Math.min(len - 1, Math.max(0, i))];
                sa += c >>> 24; sr += (c >> 16) & 0xff; sg += (c >> 8) & 0xff; sb += c & 0xff;
            }
            for (int i = 0; i < len; i++) {
                int out = ((sa / span) << 24) | ((sr / span) << 16) | ((sg / span) << 8) | (sb / span);
                px[horizontal ? l * w + i : i * w + l] = out;
                int add = line[Math.min(len - 1, i + r + 1)], drop = line[Math.max(0, i - r)];
                sa += (add >>> 24) - (drop >>> 24);
                sr += ((add >> 16) & 0xff) - ((drop >> 16) & 0xff);
                sg += ((add >> 8) & 0xff) - ((drop >> 8) & 0xff);
                sb += (add & 0xff) - (drop & 0xff);
            }
        }
    }
}
