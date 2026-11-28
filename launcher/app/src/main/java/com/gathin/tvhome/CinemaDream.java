package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.service.dreams.DreamService;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Cinema screensaver (fork, bento_home): film backdrops from TMDB in three looks that take turns, superhero (Marvel
 * and DC), neo-noir and cinematic landscapes, each slowly zooming and drifting (Ken Burns) for 20 s, then crossfading.
 * A thin clock and the weather sit in a corner, with the film's name and TMDB's credit. Offline, or before the first
 * feed, it shows the theme's own wallpapers instead. Images stream from TMDB; nothing copyrighted is bundled.
 */
public final class CinemaDream extends DreamService {
    private static final String PREFS = "bento_cinema";
    private static final long REFRESH_MS = 24 * 60 * 60 * 1000L, SLIDE_MS = 20_000, FADE_MS = 1600;
    private static final String[] HOSTS = {"api.tmdb.org", "api.themoviedb.org"};
    /** Each look: the discover filters for it. */
    private static final String[] LOOKS = {
            "with_keywords=180547|229266|9715&vote_count.gte=1500",       // superhero: MCU, DCEU, superhero
            "with_keywords=207268&vote_count.gte=1500",                    // neo-noir
            "with_genres=878|12&vote_average.gte=7.6&vote_count.gte=5000", // cinematic landscapes: sci-fi and adventure epics
    };

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private ImageView[] views;
    private TextView caption;
    private int front;
    private List<String[]> slides = new ArrayList<>();   // {backdrop path or file path, title}
    private int next;
    private boolean running;

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false);
        setFullscreen(true);
        float d = getResources().getDisplayMetrics().density;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        views = new ImageView[]{image(), image()};
        for (ImageView v : views) root.addView(v, new FrameLayout.LayoutParams(-1, -1));
        // A soft shade at the corners keeps the clock and the caption readable on any picture.
        View shade = new View(this);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x8C000000, 0x00000000, 0x00000000, 0x99000000}));
        root.addView(shade, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout corner = new LinearLayout(this);
        corner.setOrientation(LinearLayout.VERTICAL);
        corner.setGravity(Gravity.END);
        TextClock clock = new TextClock(this);
        clock.setFormat12Hour("h:mm");
        clock.setFormat24Hour("H:mm");
        clock.setTypeface(UiFont.get(this, R.string.font_extralight));
        clock.setTextColor(0xF2FFFFFF);
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 56);
        clock.setShadowLayer(12 * d, 0, 0, 0x80000000);
        corner.addView(clock);
        TextView weather = new TextView(this);
        weather.setTypeface(UiFont.get(this, R.string.font_regular));
        weather.setTextColor(0xCCFFFFFF);
        weather.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        weather.setText(weatherLine());
        corner.addView(weather);
        root.addView(corner, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END) {{
            topMargin = Math.round(36 * d);
            rightMargin = Math.round(48 * d);
        }});

        caption = new TextView(this);
        caption.setTypeface(UiFont.get(this, R.string.font_regular));
        caption.setTextColor(0xB3FFFFFF);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        caption.setLetterSpacing(0.06f);
        root.addView(caption, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START) {{
            bottomMargin = Math.round(30 * d);
            leftMargin = Math.round(48 * d);
        }});
        setContentView(root);
    }

    private ImageView image() {
        ImageView v = new ImageView(this);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        v.setAlpha(0f);
        return v;
    }

    @Override
    public void onDreamingStarted() {
        super.onDreamingStarted();
        running = true;
        slides = fallback();
        loadFeed();
        show();
    }

    @Override
    public void onDreamingStopped() {
        running = false;
        main.removeCallbacksAndMessages(null);
        super.onDreamingStopped();
    }

    @Override
    public void onDetachedFromWindow() {
        running = false;
        main.removeCallbacksAndMessages(null);
        net.shutdownNow();
        super.onDetachedFromWindow();
    }

    /** Puts the next picture up: decoded off the main thread, then crossfaded in while it starts its slow drift. */
    private void show() {
        if (!running || slides.isEmpty()) return;
        String[] slide = slides.get(next % slides.size());
        next++;
        net.execute(() -> {
            Bitmap b = decode(slide[0]);
            main.post(() -> {
                if (!running) return;
                if (b == null) {
                    main.postDelayed(this::show, 500);
                    return;
                }
                ImageView in = views[1 - front], out = views[front];
                front = 1 - front;
                in.setImageBitmap(b);
                // Ken Burns: start a little zoomed, drift and zoom slowly for the whole slide.
                boolean left = next % 2 == 0;
                in.setScaleX(1.04f);
                in.setScaleY(1.04f);
                in.setTranslationX(left ? 24 : -24);
                in.animate().cancel();
                in.setAlpha(0f);
                in.animate().alpha(1f).setDuration(FADE_MS).start();
                in.animate().scaleX(1.13f).scaleY(1.13f).translationX(left ? -24 : 24)
                        .setDuration(SLIDE_MS + FADE_MS).setInterpolator(new LinearInterpolator()).start();
                out.animate().cancel();
                out.animate().alpha(0f).setDuration(FADE_MS).withEndAction(() -> out.setImageDrawable(null)).start();
                caption.setText(slide[1].isEmpty() ? "" : slide[1] + "   ·   Images: TMDB");
                main.postDelayed(this::show, SLIDE_MS);
            });
        });
    }

    private Bitmap decode(String src) {
        try {
            File f = new File(src);
            if (f.isFile()) return sample(f, 1280);
            File cached = new File(new File(getCacheDir(), "tmdb"), Integer.toHexString(src.hashCode()) + "-cin.jpg");
            if (!cached.exists()) {
                HttpURLConnection c = (HttpURLConnection) new URL(ForYouFeed.IMAGE_BASE + "w1280" + src).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(20000);
                //noinspection ResultOfMethodCallIgnored
                cached.getParentFile().mkdirs();
                File tmp = new File(cached.getPath() + ".part");
                try (InputStream in = c.getInputStream(); java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                } finally {
                    c.disconnect();
                }
                if (!tmp.renameTo(cached)) return null;
            }
            return sample(cached, 1280);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    private static Bitmap sample(File f, int width) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        int s = 1;
        while (o.outWidth / (s * 2) >= width) s *= 2;
        o.inJustDecodeBounds = false;
        o.inSampleSize = s;
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    /** The theme's wallpapers, shuffled: what the screensaver shows offline or before TMDB answers. */
    private List<String[]> fallback() {
        List<String[]> out = new ArrayList<>();
        File dir = Config.dir(this);
        File[] files = dir != null ? new File(dir, ThemeFiles.WALLPAPERS).listFiles() : null;
        if (files != null) {
            Arrays.sort(files);
            for (File f : files) if (ThemeFiles.collectionImage(f.getName())) out.add(new String[]{f.getPath(), ""});
        }
        Collections.shuffle(out);
        List<String[]> cached = parse(getSharedPreferences(PREFS, MODE_PRIVATE).getString("slides", "[]"));
        return cached.isEmpty() ? out : cached;
    }

    private void loadFeed() {
        String key = BuildConfig.TMDB_API_KEY;
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (key.isEmpty() || System.currentTimeMillis() - p.getLong("at", 0) < REFRESH_MS) return;
        net.execute(() -> {
            List<List<String[]>> looks = new ArrayList<>();
            for (String filter : LOOKS) {
                List<String[]> look = new ArrayList<>();
                for (int page = 1; page <= 2; page++) {
                    JSONObject r = get("discover/movie?sort_by=popularity.desc&without_genres=27|16&page=" + page + "&" + filter, key);
                    JSONArray a = r != null ? r.optJSONArray("results") : null;
                    if (a == null) continue;
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.optJSONObject(i);
                        String b = o != null ? o.optString("backdrop_path", "") : "";
                        if (b.isEmpty()) continue;
                        String date = o.optString("release_date", "");
                        look.add(new String[]{b, o.optString("title") + (date.length() >= 4 ? "  (" + date.substring(0, 4) + ")" : "")});
                    }
                }
                Collections.shuffle(look);
                looks.add(look);
            }
            // The looks take turns: superhero, neo-noir, landscape, superhero...
            JSONArray out = new JSONArray();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < 40; i++) {
                for (List<String[]> look : looks) {
                    if (i < look.size() && seen.add(look.get(i)[0])) out.put(new JSONArray().put(look.get(i)[0]).put(look.get(i)[1]));
                }
            }
            if (out.length() == 0) return;
            p.edit().putString("slides", out.toString()).putLong("at", System.currentTimeMillis()).apply();
            List<String[]> fresh = parse(out.toString());
            main.post(() -> {
                slides = fresh;
                next = 0;
            });
        });
    }

    private static List<String[]> parse(String json) {
        List<String[]> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) out.add(new String[]{a.getJSONArray(i).getString(0), a.getJSONArray(i).getString(1)});
        } catch (Exception ignored) {
        }
        return out;
    }

    private static JSONObject get(String path, String key) {
        for (String host : HOSTS) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL("https://" + host + "/3/" + path + "&api_key=" + key).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(10000);
                if (c.getResponseCode() != 200) continue;
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    return new JSONObject(out.toString("UTF-8"));
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

    /** The Home panel's last weather ("14° Clear"), from the cache BentoHome keeps. */
    private String weatherLine() {
        SharedPreferences p = getSharedPreferences("bento", Context.MODE_PRIVATE);
        if (!p.contains("temp")) return "";
        return p.getInt("temp", 0) + "°  " + BentoHome.sky(p.getInt("code", 0));
    }
}
