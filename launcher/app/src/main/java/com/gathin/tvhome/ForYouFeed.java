package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * bento_home's For you feed (fork): popular titles in India on Netflix, Prime Video and JioHotstar, in the owner's
 * genres (thriller, action, sci-fi, comedy, superhero, crime and mystery; no horror or animation), top rated first, from TMDB's discover
 * API. One call per service and kind, plus superhero films, merged so the services take turns; cached for six hours
 * so Home opens with the last feed even offline. Only the API key and these filters are sent.
 */
final class ForYouFeed {
    interface Listener {
        void onFeed(List<Item> items);
    }

    static final class Item {
        final String title, kind, year, backdrop, poster, provider, pkg;
        final double rating;

        Item(String title, String kind, String year, double rating, String backdrop, String poster, String provider, String pkg) {
            this.title = title;
            this.kind = kind;
            this.year = year;
            this.rating = rating;
            this.backdrop = backdrop;
            this.poster = poster;
            this.provider = provider;
            this.pkg = pkg;
        }
    }

    private static final String PREFS = "bento_foryou_chart";
    private static final long REFRESH_MS = 6 * 60 * 60 * 1000L;
    /** Some Indian ISPs reset connections to api.themoviedb.org; TMDB's own second host answers the same API. */
    private static final String[] HOSTS = {"api.tmdb.org", "api.themoviedb.org"};
    private static final String MOVIE_GENRES = "28|53|878|35|80|9648", TV_GENRES = "10759|35|80|9648|10765";
    private static final int[] PROVIDERS = {8, 119, 2336};
    private static final String[] PROVIDER_NAMES = {"Netflix", "Prime Video", "JioHotstar"};
    private static final String[] PROVIDER_PKGS = {"com.netflix.ninja", "com.amazon.amazonvideo.livingroom", "in.startv.hotstar"};
    static final String IMAGE_BASE = "https://image.tmdb.org/t/p/";

    private final Context ctx;
    private final String key;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private boolean loading;

    ForYouFeed(Context ctx, String key) {
        this.ctx = ctx.getApplicationContext();
        this.key = key;
    }

    boolean configured() {
        return key != null && !key.isEmpty();
    }

    /** The cached feed now (possibly empty), then a fresh one if the cache is older than six hours. */
    void load(Listener l) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        List<Item> cached = parse(p.getString("items", "[]"));
        l.onFeed(cached);
        if (!configured() || loading) return;
        if (!cached.isEmpty() && System.currentTimeMillis() - p.getLong("at", 0) < REFRESH_MS) return;
        loading = true;
        net.execute(() -> {
            JSONArray out = fetch();
            main.post(() -> {
                loading = false;
                if (out == null || out.length() == 0) return;
                p.edit().putString("items", out.toString()).putLong("at", System.currentTimeMillis()).apply();
                l.onFeed(parse(out.toString()));
            });
        });
    }

    void close() {
        net.shutdownNow();
    }

    private JSONArray fetch() {
        // lists[i] holds one call's results in TMDB's popularity order; the merge takes the top of each in turn.
        List<List<JSONObject>> lists = new ArrayList<>();
        for (int i = 0; i < PROVIDERS.length; i++) {
            // A chart: what is most watched right now (TMDB popularity, updated daily), among well-rated titles with
            // enough votes, so the list moves with the week the way the IMDb charts do. Refreshed every six hours.
            String common = "watch_region=IN&with_watch_monetization_types=flatrate&with_watch_providers=" + PROVIDERS[i]
                    + "&sort_by=popularity.desc&vote_average.gte=7.0&without_genres=27|16";
            lists.add(tag(get("discover/movie?" + common + "&vote_count.gte=300&with_genres=" + MOVIE_GENRES), "movie", i));
            lists.add(tag(get("discover/tv?" + common + "&vote_count.gte=150&with_genres=" + TV_GENRES), "tv", i));
            // Superhero films (TMDB keyword 9715) on this service, so Marvel and DC come up even when they are not the
            // most popular action titles this week.
            lists.add(tag(get("discover/movie?" + common + "&vote_count.gte=300&with_keywords=9715"), "movie", i));
        }
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int round = 0; round < 8 && out.length() < 24; round++) {
            for (List<JSONObject> list : lists) {
                if (round < list.size()) {
                    JSONObject o = list.get(round);
                    String id = o.optString("_kind") + o.optInt("id");
                    if (o.optString("poster_path", "").isEmpty() || !seen.add(id)) continue;
                    out.put(o);
                }
            }
        }
        return out;
    }

    private List<JSONObject> tag(JSONObject page, String kind, int provider) {
        List<JSONObject> list = new ArrayList<>();
        JSONArray results = page != null ? page.optJSONArray("results") : null;
        if (results == null) return list;
        for (int i = 0; i < results.length(); i++) {
            JSONObject o = results.optJSONObject(i);
            if (o == null) continue;
            try {
                JSONObject t = new JSONObject();
                t.put("id", o.optInt("id"));
                t.put("_kind", kind);
                t.put("title", o.optString(kind.equals("tv") ? "name" : "title"));
                String date = o.optString(kind.equals("tv") ? "first_air_date" : "release_date", "");
                t.put("year", date.length() >= 4 ? date.substring(0, 4) : "");
                t.put("rating", o.optDouble("vote_average", 0));
                t.put("backdrop_path", o.optString("backdrop_path", ""));
                t.put("poster_path", o.optString("poster_path", ""));
                t.put("provider", provider);
                list.add(t);
            } catch (Exception ignored) {
            }
        }
        return list;
    }

    private JSONObject get(String path) {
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
                // next host
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

    private static List<Item> parse(String json) {
        List<Item> items = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                int p = Math.max(0, Math.min(PROVIDERS.length - 1, o.optInt("provider")));
                items.add(new Item(o.optString("title"), o.optString("_kind"), o.optString("year"), o.optDouble("rating"),
                        o.optString("backdrop_path"), o.optString("poster_path"), PROVIDER_NAMES[p], PROVIDER_PKGS[p]));
            }
        } catch (Exception ignored) {
        }
        return items;
    }
}
