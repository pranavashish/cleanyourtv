package com.gathin.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextClock;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * bento_home (fork feature, off unless a theme sets "bento_home": true): frosted glass panels between the header and
 * the dock. A large panel with the greeting, the clock, the date and the weather, and on the right a For you panel,
 * Sleep and AirPlay. The panels ride up and fade as the grid scrolls, the way game_day's panel does, and take focus
 * with Up from the dock; everything below them (dock, grid, keys) is untouched.
 */
final class BentoHome {
    private static final String PREFS = "bento";
    private static final long WEATHER_EVERY_MS = 30 * 60 * 1000L;

    private final Activity activity;
    private final float density;
    private final FrameLayout root;
    private final RecyclerView grid;
    private final View header;
    private final View topButtons;
    final FrameLayout layer;
    private final GlassPanel big, forYou;
    private final FrameLayout sleep, airplay;
    private final android.widget.ImageView fyBg;
    private final TextView fyNow, fyEmpty;
    private final android.widget.HorizontalScrollView fyScroll;
    private final LinearLayout fyRow;
    private final ImageCache images;
    private final ForYouFeed feed;
    private Typeface fontMedium;
    private final int fyFirstId = View.generateViewId();
    private final TextView details;
    private MoonIcon moon;
    private final Runnable sleepTick = this::showSleep;
    private final GlassPanel[] panels;
    private boolean hidden;
    private final WelcomeOverlay welcome;
    private final TextView greeting, temp, condition;
    private final String city;
    private final double lat, lon;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private long weatherAt;
    private final Runnable weatherTick = this::refreshWeather;

    /** The theme's switch and settings, or null when bento_home is off. */
    static JSONObject settings(Context ctx) {
        JSONObject json = Config.themeJson(ctx);
        return json != null && json.optBoolean("bento_home", false) ? json : null;
    }

    BentoHome(Activity activity, FrameLayout root, RecyclerView grid, View leftBlock, View topButtons, JSONObject s) {
        this.activity = activity;
        this.root = root;
        this.grid = grid;
        this.header = leftBlock;
        this.topButtons = topButtons;
        density = activity.getResources().getDisplayMetrics().density;
        city = s.optString("weather_city", "");
        lat = s.optDouble("weather_lat", Double.NaN);
        lon = s.optDouble("weather_lon", Double.NaN);
        String name = s.optString("greeting_name", "").trim();

        // The header's own clock moves into the big panel; the header keeps its place so the top buttons stay put.
        // Alpha, not visibility: MainActivity shows the block again once the clock is valid.
        leftBlock.setAlpha(0f);

        layer = new FrameLayout(activity);
        layer.setClipChildren(false);
        layer.setClipToPadding(false);


        Typeface light = UiFont.get(activity, R.string.font_light);
        Typeface extraLight = UiFont.get(activity, R.string.font_extralight);
        Typeface regular = UiFont.get(activity, R.string.font_regular);
        Typeface medium = UiFont.get(activity, R.string.font_medium);
        fontMedium = medium;

        // ---- big panel: greeting, clock, date, divider, weather
        big = panel();
        LinearLayout col = column(30, 22);
        greeting = text(regular, 19, 0xE6FFFFFF);
        greeting.setTag(name);
        col.addView(greeting);
        LinearLayout clockRow = new LinearLayout(activity);
        clockRow.setGravity(Gravity.BOTTOM);
        TextClock clock = new TextClock(activity);
        clock.setFormat12Hour("h:mm");
        clock.setFormat24Hour("H:mm");
        clock.setTypeface(light);
        clock.setTextColor(Color.WHITE);
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 72);
        clock.setIncludeFontPadding(false);
        clock.setLetterSpacing(-0.02f);
        clockRow.addView(clock);
        TextClock ampm = new TextClock(activity);
        ampm.setFormat12Hour(" a");
        ampm.setFormat24Hour("");
        ampm.setTypeface(regular);
        ampm.setTextColor(0xCCFFFFFF);
        ampm.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        ampm.setPadding(0, 0, 0, dp(10));
        clockRow.addView(ampm);
        col.addView(clockRow, new LinearLayout.LayoutParams(-2, -2) {{ topMargin = dp(2); }});
        TextClock date = new TextClock(activity);
        date.setFormat12Hour("EEEE, d MMMM");
        date.setFormat24Hour("EEEE, d MMMM");
        date.setTypeface(regular);
        date.setTextColor(0xF2FFFFFF);
        date.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        col.addView(date);
        View divider = new View(activity);
        divider.setBackgroundColor(0x40FFFFFF);
        col.addView(divider, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))) {{ topMargin = dp(10); bottomMargin = dp(6); }});
        // Temperature and sky side by side, as one line under the divider.
        LinearLayout weatherRow = new LinearLayout(activity);
        weatherRow.setGravity(Gravity.CENTER_VERTICAL);
        temp = text(extraLight, 46, Color.WHITE);
        temp.setIncludeFontPadding(false);
        weatherRow.addView(temp);
        condition = text(regular, 18, 0xE6FFFFFF);
        condition.setSingleLine(false);
        condition.setMaxLines(2);
        condition.setLineSpacing(2 * density, 1f);
        weatherRow.addView(condition, new LinearLayout.LayoutParams(0, -2, 1f) {{ leftMargin = dp(16); }});
        col.addView(weatherRow);
        // Feels-like and the day's high and low: the second line of the weather, under the sky.
        details = condition;
        big.addView(col, new FrameLayout.LayoutParams(-1, -1));
        big.setFocusable(false);
        big.setClickable(false);

        // ---- right column
        // For you: a carousel of TMDB picks; the focused title's backdrop fills the panel behind the cards.
        forYou = panel();
        forYou.setFocusable(false);
        forYou.setClickable(false);
        fyBg = new android.widget.ImageView(activity);
        fyBg.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        fyBg.setAlpha(0.55f);
        fyBg.setClipToOutline(true);
        fyBg.setOutlineProvider(round(28));
        forYou.addView(fyBg, new FrameLayout.LayoutParams(-1, -1));
        View scrim = new View(activity);
        scrim.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xB3070B16, 0x26070B16}));
        scrim.setClipToOutline(true);
        scrim.setOutlineProvider(round(28));
        forYou.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout fy = column(22, 16);
        LinearLayout fyHead = new LinearLayout(activity);
        fyHead.setGravity(Gravity.CENTER_VERTICAL);
        fyHead.addView(kicker(medium, "FOR YOU"));
        fyNow = text(regular, 13, 0xCCFFFFFF);
        fyNow.setGravity(Gravity.END);
        fyHead.addView(fyNow, new LinearLayout.LayoutParams(0, -2, 1f) {{ leftMargin = dp(16); }});
        fy.addView(fyHead, new LinearLayout.LayoutParams(-1, -2));
        fyScroll = new android.widget.HorizontalScrollView(activity);
        fyScroll.setHorizontalScrollBarEnabled(false);
        fyScroll.setSmoothScrollingEnabled(false);   // one jump per card: a glide would re-render the panel per frame
        fyScroll.setClipToPadding(false);
        fyScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        fyScroll.setHorizontalFadingEdgeEnabled(false);   // no fade margin: scrolling moves exactly one card
        fyRow = new LinearLayout(activity);
        fyRow.setPadding(0, dp(4), 0, dp(2));
        fyScroll.addView(fyRow);
        fy.addView(fyScroll, new LinearLayout.LayoutParams(-1, -2) {{ topMargin = dp(12); }});
        fyEmpty = text(light, 18, 0xE6FFFFFF);
        fy.addView(fyEmpty, new LinearLayout.LayoutParams(-2, -2) {{ topMargin = dp(10); }});
        forYou.addView(fy, new FrameLayout.LayoutParams(-1, -1));
        images = new ImageCache(activity);
        feed = new ForYouFeed(activity, BuildConfig.TMDB_API_KEY);
        fyEmpty.setText(feed.configured() ? "Finding picks for you…" : "Add a TMDB key to see picks");

        // Sleep and AirPlay: two small glass tiles along the bottom of the clock panel.
        LinearLayout tiles = new LinearLayout(activity);
        tiles.setClipChildren(false);
        // Sleep timer: OK steps through off, 30, 60 and 90 minutes.
        // A moon: a half moon while off; set, a full moon with the minutes left on it.
        sleep = tile(medium, light, null, null);
        moon = new MoonIcon(activity);
        sleep.addView(moon, new FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER));
        sleep.setOnClickListener(v -> {
            SleepTimer.set(activity, SleepTimer.next(activity));
            showSleep();
        });

        // AirPlay: opens the TV's AirPlay screen (its name and code), for an iPhone or Mac to find it.
        // Just the AirPlay mark, centred, in a soft white-to-ice gradient.
        airplay = tile(medium, light, null, null);
        airplay.addView(new AirPlayIcon(activity), new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));
        airplay.setOnClickListener(v -> {
            try {
                activity.startActivity(new Intent("com.vt.airplay.action.showSettings")
                        .setClassName("com.mediatek.partner.airplay", "com.mediatek.partner.airplay.AirPlaySettingActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                android.widget.Toast.makeText(activity, "AirPlay settings are not on this TV", android.widget.Toast.LENGTH_SHORT).show();
            }
        });
        for (FrameLayout t : new FrameLayout[]{sleep, airplay}) {
            tiles.addView(t, new LinearLayout.LayoutParams(0, dp(72), 1f) {{ leftMargin = dp(5); rightMargin = dp(5); }});
        }
        big.addView(tiles, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM) {{
            leftMargin = dp(22); rightMargin = dp(22); bottomMargin = dp(18);
        }});

        panels = new GlassPanel[]{big, forYou};
        for (GlassPanel p : panels) layer.addView(p);

        root.addView(layer, Math.max(0, root.indexOfChild(findMain(root))), new FrameLayout.LayoutParams(-1, -1));

        // Down from the top buttons lands on the panels instead of jumping over them to the dock.
        if (topButtons instanceof ViewGroup) {
            ViewGroup bar = (ViewGroup) topButtons;
            for (int i = 0; i < bar.getChildCount(); i++) bar.getChildAt(i).setNextFocusDownId(fyFirstId);
        }

        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> place());
        grid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> place());
        // At start the grid can scroll to a restored tile and settle back on the dock by layout alone, with no scroll
        // state change: check after every layout pass too.
        // Placement too: after an install the dock row may not be laid out when the root and grid first lay out,
        // and nothing would place the panels later (they stayed 1x1). set() skips unchanged sizes, so this is cheap.
        grid.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            place();
            showIfAtRest();
        });
        grid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            // Measured on a Hisense songshan (Android 11): blending the glass texture over the scrolling grid and the
            // wallpaper is more than its GPU does in a frame, so the panels are not drawn at all while the grid is
            // away from the dock. Leaving the dock they go at once; back at rest on the dock they fade in
            // after the scroll has settled, so the fade never shares a frame with the scroll.
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                int shift = rv.canScrollVertically(-1) ? rv.computeVerticalScrollOffset() : 0;
                // A jump back to the top (Home, a restored focus) has no scroll state change: show the panels here too.
                if (shift == 0 && rv.getScrollState() == RecyclerView.SCROLL_STATE_IDLE) showIfAtRest();
                if (shift > 0 && !hidden) {
                    hidden = true;
                    // At once: a fade here would blend the glass at part opacity over the first scroll frames, the
                    // very frames that were late. The grid's own motion covers the change.
                    // Alpha, not visibility: a view at alpha 0 is skipped when the frame draws but keeps its texture,
                    // so coming back costs nothing; an INVISIBLE layer is thrown away and re-rendered on its return.
                    layer.animate().cancel();
                    layer.setAlpha(0f);
                }
            }

            @Override
            public void onScrollStateChanged(@NonNull RecyclerView rv, int state) {
                if (state == RecyclerView.SCROLL_STATE_IDLE) showIfAtRest();
            }
        });
        String welcomeText = s.optString("welcome_text", "").trim();
        welcome = welcomeText.isEmpty() ? null : new WelcomeOverlay(activity, root, welcomeText);
        // A new wallpaper's frost: the dock band redraws too (the panels listen on their own).
        FrostSource.listen(gridFrost);
        updateGreeting();
        showCachedWeather();
    }

    private final FrostSource.Listener gridFrost = new FrostSource.Listener() {
        @Override
        public void onFrostChanged() {
            grid.invalidate();
        }
    };

    /** Brings the panels back once the grid sits on the dock again. */
    private void showIfAtRest() {
        // At start the grid can still be scrolled through every layout pass and glide back to the dock afterwards,
        // which lays nothing out: place the panels here as well (cheap when nothing changed).
        place();
        if (!hidden || grid.canScrollVertically(-1)) return;
        hidden = false;
        // The panels never moved while hidden, so their frost still lines up and their textures are reused. The
        // container itself is re-recorded: a view at alpha 0 records nothing, and Home can hide the panels before
        // they ever drew (a restored focus scrolls the grid at start), so alpha alone would bring back an empty card.
        layer.animate().cancel();
        layer.setAlpha(1f);
        layer.invalidate();
        // A card that never drew has no texture to reuse yet: have it render once.
        for (GlassPanel p : panels) if (!p.hasDrawn()) p.invalidate();
    }

    /** The LinearLayout that holds the header and the grid: the panels go just under it, so the header stays on top. */
    private static View findMain(FrameLayout root) {
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c instanceof LinearLayout && ((LinearLayout) c).findViewById(R.id.grid) != null) return c;
        }
        return root.getChildAt(root.getChildCount() - 1);
    }

    /** Lays the panels out between the header and the dock, from where they actually are on screen. */
    private void place() {
        // Only at rest: while the grid scrolls, the dock's first tile can be recycled off screen, and placing the panels
        // from a fallback would move them mid-scroll and force a relayout on that frame.
        if (root.getWidth() == 0 || grid.canScrollVertically(-1)) return;
        int W = root.getWidth();
        int side = dp(56), gap = dp(18);
        int top = dp(34);
        int dockTop = dockTop();
        int bottom = dockTop > 0 ? dockTop - dp(16) : Math.round(root.getHeight() * 0.66f);
        if (bottom - top < dp(200)) return;
        int bigW = Math.round((W - side * 2) * 0.38f);
        set(big, side, top, bigW, bottom - top);
        int rx = side + bigW + gap, rw = W - side - rx;
        int[] tb = new int[2];
        topButtons.getLocationInWindow(tb);
        int rTop = Math.max(top, tb[1] + topButtons.getHeight() + dp(16));
        int rH = bottom - rTop;
        set(forYou, rx, rTop, rw, rH);
        // The cards are sized to the panel: when the panel's size settles or changes, size them again.
        forYou.post(() -> {
            if (lastFeed != null && (fyScroll.getWidth() != sizedW || forYou.getHeight() != sizedH)) {
                shownFeed = null;
                showFeed(lastFeed);
            }
        });
        // The layer's texture covers only the panels (and room for a focused card's grow), not the whole screen:
        // a third less to blend on every scroll frame.
        ViewGroup.LayoutParams lp = layer.getLayoutParams();
        int h = bottom + dp(24);
        if (lp != null && Math.abs(lp.height - h) > 2) {
            lp.height = h;
            layer.setLayoutParams(lp);
        }
    }

    private int dockTop() {
        RecyclerView.LayoutManager lm = grid.getLayoutManager();
        View first = lm != null ? lm.findViewByPosition(0) : null;
        if (first == null) return -1;
        // The tile's layout position, not where it is drawn: a focused tile grows on a spring, and reading its drawn
        // place moved the panels (and redrew all the glass) on every frame of that animation.
        int[] at = new int[2];
        grid.getLocationInWindow(at);
        // The band reaches a little above the tiles.
        return at[1] + first.getTop() - dp(14);
    }

    private static void set(View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
        // A pixel or two is not worth a relayout and a redraw of the glass.
        if (Math.abs(lp.leftMargin - x) <= 2 && Math.abs(lp.topMargin - y) <= 2
                && Math.abs(lp.width - w) <= 2 && Math.abs(lp.height - h) <= 2) return;
        lp.leftMargin = x;
        lp.topMargin = y;
        lp.width = w;
        lp.height = h;
        lp.gravity = Gravity.TOP | Gravity.START;
        v.setLayoutParams(lp);
    }

    void onResume() {
        // The newer weather line (feels-like, humidity, high and low) is fetched at once if the cache predates it.
        if (activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("details3", "").isEmpty()) weatherAt = 0;
        feed.load(this::showFeed);
        grid.post(this::place);
        updateGreeting();
        showSleep();
        showInputName();
        if (welcome != null) welcome.maybeShow();
        grid.post(this::showIfAtRest);
        if (System.currentTimeMillis() - weatherAt > WEATHER_EVERY_MS) refreshWeather();
        else scheduleWeather();
    }

    /**
     * Home is hidden behind an app: give back what the panels hold, the decoded posters and backdrop and the glass
     * textures. The launcher's own trim needs Android's "background" signal, which never comes while the remote-key
     * helper keeps this process important, so it is done here. Back on Home the posters come from the disk cache.
     */
    void onStop() {
        fyRow.removeAllViews();
        fyBg.setImageDrawable(null);
        shownFeed = null;
        images.evictAll();
        badges.clear();
        for (GlassPanel p : panels) p.setLayerType(View.LAYER_TYPE_NONE, null);
    }

    void onStart() {
        for (GlassPanel p : panels) p.setLayerType(View.LAYER_TYPE_HARDWARE, null);
    }

    void onPause() {
        main.removeCallbacks(weatherTick);
        main.removeCallbacks(sleepTick);
    }

    /** Keys go to the welcome first while it is on screen. */
    boolean onKey(KeyEvent event) {
        return welcome != null && welcome.onKey(event);
    }

    void close() {
        feed.close();
        images.close();
        if (welcome != null) welcome.close();
        FrostSource.unlisten(gridFrost);
        main.removeCallbacks(weatherTick);
        net.shutdownNow();
    }

    private void updateGreeting() {
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        String part = h < 5 ? "Good night" : h < 12 ? "Good morning" : h < 17 ? "Good afternoon" : h < 21 ? "Good evening" : "Good night";
        String name = String.valueOf(greeting.getTag());
        greeting.setText(TextUtils.isEmpty(name) ? part : part + ", " + name);
    }

    // ---- for you

    private List<ForYouFeed.Item> shownFeed;

    private int cardW, posterH, cardGap;

    /**
     * Card size so a whole number of posters fills the panel exactly, with equal gaps: the row then starts and ends
     * flush with the panel, and moving past the last card scrolls by exactly one card, so it stays even.
     */
    private boolean sizeCards() {
        int innerW = fyScroll.getWidth(), panelH = forYou.getHeight();
        if (innerW <= 0 || panelH <= 0) return false;
        cardGap = dp(16);
        int textH = dp(76);                                   // the three-line title and its icon under the poster
        int availH = panelH - dp(16) * 2 - dp(30) - textH;    // padding, the FOR YOU line and its gap
        int n = 3;   // three big posters across
        cardW = (innerW - cardGap * (n - 1)) / n;
        posterH = Math.min(availH, cardW * 3 / 2);
        sizedW = innerW;
        sizedH = panelH;
        return true;
    }

    private List<ForYouFeed.Item> lastFeed;
    private int sizedW, sizedH;

    private void showFeed(List<ForYouFeed.Item> items) {
        if (!items.isEmpty()) lastFeed = items;
        if (items.isEmpty() || items == shownFeed) return;
        if (!sizeCards()) {
            fyScroll.post(() -> showFeed(items));
            return;
        }
        shownFeed = items;
        boolean hadFocus = fyRow.hasFocus();
        fyRow.removeAllViews();
        fyEmpty.setVisibility(View.GONE);
        for (int i = 0; i < Math.min(items.size(), 18); i++) {
            ForYouFeed.Item item = items.get(i);
            View card = card(item, i == 0, i == Math.min(items.size(), 18) - 1);
            if (i == 0) card.setId(fyFirstId);
            boolean lastCard = i == Math.min(items.size(), 18) - 1;
            fyRow.addView(card, new LinearLayout.LayoutParams(cardW, -2) {{ rightMargin = lastCard ? 0 : cardGap; }});
        }
        showFocused(items.get(0));
        if (hadFocus && fyRow.getChildCount() > 0) fyRow.getChildAt(0).requestFocus();
    }

    /** A pick: its backdrop, the title, and the service under it in that service's colour. Focus is instant. */
    private View card(ForYouFeed.Item item, boolean first, boolean last) {
        LinearLayout c = new LinearLayout(activity);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setFocusable(true);
        c.setClickable(true);
        android.widget.ImageView art = new android.widget.ImageView(activity);
        art.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        art.setBackgroundColor(0x26FFFFFF);
        art.setClipToOutline(true);
        art.setOutlineProvider(round(12));
        art.setAlpha(0.9f);
        c.addView(art, new LinearLayout.LayoutParams(-1, posterH));
        images.into(art, ForYouFeed.IMAGE_BASE + "w342" + item.poster, 342, null);
        // Under the poster: the title on up to two lines, the service's small app icon right after its last word.
        TextView title = text(fontMedium, 15, 0xE6FFFFFF);
        title.setSingleLine(false);
        title.setMaxLines(3);
        title.setEllipsize(null);
        c.addView(title, new LinearLayout.LayoutParams(-1, dp(66)) {{ topMargin = dp(8); }});
        title.post(() -> title.setText(titleWithLogo(title, item.title, appIcon(item.pkg))));
        android.graphics.drawable.GradientDrawable ring = new android.graphics.drawable.GradientDrawable();
        ring.setCornerRadius(12 * density);
        ring.setStroke(dp(2.5f), 0xF2FFFFFF);
        c.setOnFocusChangeListener((v, has) -> {
            art.setForeground(has ? ring : null);
            art.setAlpha(has ? 1f : 0.9f);
            title.setTextColor(has ? Color.WHITE : 0xE6FFFFFF);
            if (has) showFocused(item);
        });
        c.setOnKeyListener((v, keyCode, e) -> e.getAction() == KeyEvent.ACTION_DOWN
                && (first && keyCode == KeyEvent.KEYCODE_DPAD_LEFT || last && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT));
        c.setOnClickListener(v -> {
            LastOpened.record(activity, item.pkg);
            open(item.pkg);
        });
        return c;
    }

    private void showFocused(ForYouFeed.Item item) {
        StringBuilder meta = new StringBuilder(item.title);
        if (!item.year.isEmpty()) meta.append("  ·  ").append(item.year);
        if (item.rating > 0) meta.append("  ·  ★ ").append(String.format(Locale.US, "%.1f", item.rating));
        fyNow.setText(meta);
        images.into(fyBg, ForYouFeed.IMAGE_BASE + "w780" + item.backdrop, 780, null);
    }

    /** "Black Mirror | [N]": the title, shortened with an ellipsis if needed so it and the icon fit in three lines. */
    private CharSequence titleWithLogo(TextView tv, String title, android.graphics.drawable.Drawable icon) {
        int w = tv.getWidth();
        if (icon == null || w <= 0) return title;
        int size = Math.round(tv.getTextSize() * 1.6f);
        android.graphics.drawable.Drawable d = badge(icon, size);
        String t = title;
        while (true) {
            android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(t).append("  |  \uFFFC");
            sb.setSpan(new android.text.style.ForegroundColorSpan(0x80FFFFFF), sb.length() - 4, sb.length() - 3,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.ImageSpan(d, android.text.style.DynamicDrawableSpan.ALIGN_CENTER),
                    sb.length() - 1, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            android.text.StaticLayout l = android.text.StaticLayout.Builder.obtain(sb, 0, sb.length(), tv.getPaint(), w).build();
            if (l.getLineCount() <= 3 || t.length() <= 3) return sb;
            t = t.substring(0, t.endsWith("…") ? t.length() - 2 : t.length() - 1).trim() + "…";
        }
    }

    private final java.util.Map<String, android.graphics.drawable.Drawable> badges = new java.util.HashMap<>();

    /** The app icon as a small badge: rounded corners and a hairline light rim, so it sits on the glass like a chip. */
    private android.graphics.drawable.Drawable badge(android.graphics.drawable.Drawable icon, int size) {
        String key = System.identityHashCode(icon) + "@" + size;
        android.graphics.drawable.Drawable cached = badges.get(key);
        if (cached != null) return cached;
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        float r = size * 0.24f;
        android.graphics.Path clip = new android.graphics.Path();
        clip.addRoundRect(0, 0, size, size, r, r, android.graphics.Path.Direction.CW);
        c.save();
        c.clipPath(clip);
        icon.setBounds(0, 0, size, size);
        icon.draw(c);
        c.restore();
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(1f, density));
        rim.setColor(0x59FFFFFF);
        float h = rim.getStrokeWidth() / 2f;
        c.drawRoundRect(h, h, size - h, size - h, r, r, rim);
        android.graphics.drawable.BitmapDrawable d = new android.graphics.drawable.BitmapDrawable(activity.getResources(), b);
        d.setBounds(0, 0, size, size);
        badges.put(key, d);
        return d;
    }

    private final java.util.Map<String, android.graphics.drawable.Drawable> icons = new java.util.HashMap<>();

    /** The installed app's square icon, once per app. */
    private android.graphics.drawable.Drawable appIcon(String pkg) {
        if (icons.containsKey(pkg)) return icons.get(pkg);
        android.graphics.drawable.Drawable d = null;
        try {
            d = activity.getPackageManager().getApplicationIcon(pkg);
        } catch (Exception ignored) {
        }
        icons.put(pkg, d);
        return d;
    }

    private static int providerColor(String provider) {
        switch (provider) {
            case "Netflix": return 0xFFFF4B55;
            case "Prime Video": return 0xFF4FC3F7;
            default: return 0xFF7FA8FF;
        }
    }

    private android.view.ViewOutlineProvider round(float radiusDp) {
        float r = radiusDp * density;
        return new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline o) {
                o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        };
    }

    // ---- sleep, inputs

    private void showSleep() {
        main.removeCallbacks(sleepTick);
        long left = SleepTimer.endsAt(activity) - System.currentTimeMillis();
        if (left <= 0) {
            moon.setMinutes(0);
            return;
        }
        int mins = (int) Math.ceil(left / 60000.0);
        moon.setMinutes(mins);
        main.postDelayed(sleepTick, Math.max(1000L, left - (mins - 1) * 60000L));
    }


    /** The Inputs pill names the device on a connected HDMI-CEC input ("PlayStation 5"), as the Inputs menu does. */
    private void showInputName() {
        TextView pill = activity.findViewById(R.id.btnInputs);
        android.media.tv.TvInputManager tim = (android.media.tv.TvInputManager) activity.getSystemService(Context.TV_INPUT_SERVICE);
        if (pill == null || tim == null) return;
        String name = null;
        try {
            for (android.media.tv.TvInputInfo info : tim.getTvInputList()) {
                // A CEC device is an HDMI passthrough input with a parent (the port it is on), as the Inputs menu reads it.
                if (!info.isPassthroughInput() || info.getType() != android.media.tv.TvInputInfo.TYPE_HDMI
                        || info.getParentId() == null || info.isHidden(activity)) continue;
                // On or in standby: a PlayStation asleep on HDMI 1 is still what that input is.
                if (tim.getInputState(info.getId()) == android.media.tv.TvInputManager.INPUT_STATE_DISCONNECTED) continue;
                CharSequence label = info.loadLabel(activity);
                if (label != null && label.length() > 0) {
                    name = label.toString();
                    break;
                }
            }
        } catch (Exception ignored) {
        }
        pill.setText(name != null ? name : activity.getString(R.string.inputs));
    }

    // ---- weather (Open-Meteo: no key, no account; only the configured coordinates are sent)

    private void scheduleWeather() {
        main.removeCallbacks(weatherTick);
        main.postDelayed(weatherTick, Math.max(60_000L, WEATHER_EVERY_MS - (System.currentTimeMillis() - weatherAt)));
    }

    private void showCachedWeather() {
        SharedPreferences p = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        weatherAt = p.getLong("at", 0);
        if (p.contains("temp")) showWeather(p.getInt("temp", 0), p.getInt("code", 0));
        else {
            temp.setText("--°");
            condition.setText(city);
        }
    }

    private void refreshWeather() {
        if (Double.isNaN(lat) || Double.isNaN(lon)) {
            temp.setText("");
            condition.setText(city);
            return;
        }
        String url = String.format(Locale.US, "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                + "&current=temperature_2m,weather_code,apparent_temperature,relative_humidity_2m"
                + "&daily=temperature_2m_max,temperature_2m_min&forecast_days=1&timezone=auto", lat, lon);
        net.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    JSONObject all = new JSONObject(out.toString("UTF-8"));
                    JSONObject cur = all.getJSONObject("current");
                    int t = (int) Math.round(cur.getDouble("temperature_2m"));
                    int code = cur.getInt("weather_code");
                    int feels = (int) Math.round(cur.optDouble("apparent_temperature", t));
                    int hum = cur.optInt("relative_humidity_2m", -1);
                    JSONObject daily = all.optJSONObject("daily");
                    int hi = daily != null ? (int) Math.round(daily.getJSONArray("temperature_2m_max").optDouble(0, t)) : t;
                    int lo = daily != null ? (int) Math.round(daily.getJSONArray("temperature_2m_min").optDouble(0, t)) : t;
                    String line = "Feels " + feels + "°  ·  " + hi + "° / " + lo + "°";
                    main.post(() -> {
                        weatherAt = System.currentTimeMillis();
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                                .putInt("temp", t).putInt("code", code).putString("details3", line).putLong("at", weatherAt).apply();
                        showWeather(t, code);
                        scheduleWeather();
                    });
                } finally {
                    c.disconnect();
                }
            } catch (Exception e) {
                main.post(() -> {
                    main.removeCallbacks(weatherTick);
                    main.postDelayed(weatherTick, 5 * 60_000L);
                });
            }
        });
    }

    private void showWeather(int t, int code) {
        temp.setText(t + "°");
        // The sky on its own line next to the temperature; the city goes under it, so neither is cut short.
        String extra = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("details3", "");
        condition.setText(extra.isEmpty() ? (TextUtils.isEmpty(city) ? sky(code) : sky(code) + "\n" + city) : sky(code) + "\n" + extra);
    }

    /** WMO weather interpretation codes, as Open-Meteo returns them. */
    static String sky(int code) {
        if (code == 0) return "Clear";
        if (code == 1) return "Mostly clear";
        if (code == 2) return "Partly cloudy";
        if (code == 3) return "Overcast";
        if (code == 45 || code == 48) return "Fog";
        if (code >= 51 && code <= 57) return "Drizzle";
        if (code >= 61 && code <= 67) return "Rain";
        if (code >= 71 && code <= 77) return "Snow";
        if (code >= 80 && code <= 82) return "Showers";
        if (code >= 95) return "Thunderstorm";
        return "—";
    }

    // ---- building blocks

    private GlassPanel panel() {
        GlassPanel p = new GlassPanel(activity);
        p.setId(View.generateViewId());
        p.setFocusable(true);
        p.setClickable(true);
        p.setLayoutParams(new FrameLayout.LayoutParams(1, 1));
        p.setOnFocusChangeListener((v, has) -> p.setLit(has));
        // Each card is its own GPU texture. A focused card's spring then only scales a finished picture; inside one
        // shared texture, every frame of that spring re-rendered all four cards (measured: 15-18 ms of GPU per frame).
        p.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        return p;
    }

    /** A small glass tile inside the clock panel: a kicker and a value; it lights up when focused. The value view is
     *  kept as the tile's tag. */
    private FrameLayout tile(Typeface medium, Typeface light, String kicker, String value) {
        FrameLayout t = new FrameLayout(activity);
        t.setFocusable(true);
        t.setClickable(true);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setCornerRadius(18 * density);
        bg.setColor(0x1FFFFFFF);
        bg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        t.setBackground(bg);
        if (kicker != null) {
            LinearLayout c = column(16, 12);
            c.addView(kicker(medium, kicker));
            TextView v = text(light, 19, Color.WHITE);
            v.setText(value);
            c.addView(v, new LinearLayout.LayoutParams(-2, -2) {{ topMargin = dp(4); }});
            t.addView(c, new FrameLayout.LayoutParams(-1, -1));
            t.setTag(v);
        }
        t.setOnFocusChangeListener((view, has) -> {
            bg.setColor(has ? 0x4DFFFFFF : 0x1FFFFFFF);
            bg.setStroke(has ? dp(2.5f) : Math.max(1, dp(1)), has ? 0xF2FFFFFF : 0x33FFFFFF);
        });
        return t;
    }

    private LinearLayout column(int padH, int padV) {
        LinearLayout c = new LinearLayout(activity);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(padH), dp(padV), dp(padH), dp(padV));
        return c;
    }

    private TextView text(Typeface face, float sp, int color) {
        TextView t = new TextView(activity);
        t.setTypeface(face);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private TextView kicker(Typeface face, String s) {
        TextView t = text(face, 13, 0xB3FFFFFF);
        t.setLetterSpacing(0.18f);
        t.setText(s);
        return t;
    }

    private void open(String pkg) {
        Intent i = activity.getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = activity.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) return;
        try {
            activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {
        }
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    /** The sleep mark: a half moon (crescent) while off; with a timer, a full moon with the minutes left on it. */
    static final class MoonIcon extends View {
        private final Paint body = new Paint(Paint.ANTI_ALIAS_FLAG), cut = new Paint(Paint.ANTI_ALIAS_FLAG),
                num = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int minutes;

        MoonIcon(Context c) {
            super(c);
            cut.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
            num.setColor(0xFF0B1630);
            num.setTextAlign(Paint.Align.CENTER);
            num.setTypeface(UiFont.get(c, R.string.font_medium));
            setLayerType(LAYER_TYPE_HARDWARE, null);   // the crescent's cut needs its own layer
        }

        void setMinutes(int m) {
            if (m != minutes) {
                minutes = m;
                invalidate();
            }
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            body.setShader(new android.graphics.LinearGradient(0, 0, 0, h, 0xFFFFFFFF, 0xFFA9DCFF, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight(), cx = w / 2f, cy = h / 2f, r = Math.min(w, h) * 0.44f;
            canvas.drawCircle(cx, cy, r, body);
            if (minutes <= 0) {
                canvas.drawCircle(cx + r * 0.55f, cy - r * 0.35f, r * 0.9f, cut);
                return;
            }
            String t = String.valueOf(minutes);
            num.setTextSize(r * (t.length() > 2 ? 0.75f : 0.95f));
            canvas.drawText(t, cx, cy - (num.descent() + num.ascent()) / 2f, num);
        }
    }

    /** The AirPlay glyph: a screen outline open at the bottom, with a solid triangle rising into it. */
    static final class AirPlayIcon extends View {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path tri = new android.graphics.Path();

        AirPlayIcon(Context c) {
            super(c);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeJoin(Paint.Join.ROUND);
            line.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            android.graphics.LinearGradient g = new android.graphics.LinearGradient(0, 0, 0, h, 0xFFFFFFFF, 0xFFA9DCFF,
                    Shader.TileMode.CLAMP);
            line.setShader(g);
            fill.setShader(new android.graphics.LinearGradient(0, h * 0.5f, 0, h, 0xFFFFFFFF, 0xFF7FC8FF, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight(), sw = w * 0.08f;
            line.setStrokeWidth(sw);
            float l = sw, r = w - sw, t = h * 0.12f, b = h * 0.66f, rad = w * 0.10f;
            android.graphics.Path screen = new android.graphics.Path();
            screen.moveTo(w * 0.30f, b);
            screen.lineTo(l + rad, b);
            screen.quadTo(l, b, l, b - rad);
            screen.lineTo(l, t + rad);
            screen.quadTo(l, t, l + rad, t);
            screen.lineTo(r - rad, t);
            screen.quadTo(r, t, r, t + rad);
            screen.lineTo(r, b - rad);
            screen.quadTo(r, b, r - rad, b);
            screen.lineTo(w * 0.70f, b);
            canvas.drawPath(screen, line);
            tri.reset();
            tri.moveTo(w * 0.5f, h * 0.52f);
            tri.lineTo(w * 0.76f, h * 0.92f);
            tri.lineTo(w * 0.24f, h * 0.92f);
            tri.close();
            canvas.drawPath(tri, fill);
        }
    }
}
