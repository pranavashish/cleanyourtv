package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * bento_home's poster loader (fork): downloads an image once into the app's cache folder, decodes it as RGB_565 at the
 * size asked for, and keeps a few MB of decoded pictures in memory. Two download threads; the UI thread never waits.
 */
final class ImageCache {
    private final File dir;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> memory = new LruCache<String, Bitmap>(5 * 1024 * 1024) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
            return b.getByteCount();
        }
    };

    ImageCache(Context ctx) {
        dir = new File(ctx.getCacheDir(), "tmdb");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
    }

    /** Shows {@code url} in {@code view}, decoded about {@code width} px wide; a view reused for another url keeps that. */
    void into(ImageView view, String url, int width, Runnable done) {
        String key = url + "@" + width;
        view.setTag(R.id.root, key);
        Bitmap hit = memory.get(key);
        if (hit != null) {
            view.setImageBitmap(hit);
            if (done != null) done.run();
            return;
        }
        pool.execute(() -> {
            Bitmap b = load(url, width);
            if (b == null) return;
            memory.put(key, b);
            main.post(() -> {
                if (!key.equals(view.getTag(R.id.root))) return;
                view.setImageBitmap(b);
                if (done != null) done.run();
            });
        });
    }

    void evictAll() {
        memory.evictAll();
    }

    void close() {
        pool.shutdownNow();
    }

    private Bitmap load(String url, int width) {
        File f = new File(dir, Integer.toHexString(url.hashCode()) + ".jpg");
        try {
            if (!f.exists() || f.length() == 0) {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(15000);
                File tmp = new File(dir, f.getName() + ".part");
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                } finally {
                    c.disconnect();
                }
                if (!tmp.renameTo(f)) return null;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), o);
            int sample = 1;
            while (o.outWidth / (sample * 2) >= width) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(f.getPath(), o);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }
}
