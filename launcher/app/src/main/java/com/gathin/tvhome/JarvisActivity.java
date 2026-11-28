package com.gathin.tvhome;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Jarvis (fork, bento_home): a voice assistant over whatever is on screen. It listens on the TV's built-in microphone
 * through Android's speech recognizer, handles "open <app>" and "sleep in N minutes" on the TV, and sends everything
 * else to Google's Gemini API, then shows and speaks the short answer. The orb's rings react to the voice level while
 * listening and pulse while thinking and speaking. OK asks again, Back closes. What is said goes to Google's speech
 * service and, as text, to Gemini; nothing is stored.
 */
public final class JarvisActivity extends Activity {
    private static final String[] MODELS = {"gemini-3.5-flash", "gemini-3.5-flash-lite"};
    private static final int IDLE = 0, LISTENING = 1, THINKING = 2, SPEAKING = 3;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final JSONArray history = new JSONArray();
    private SpeechRecognizer recognizer;
    private GeminiVoice voice;
    private String voiceName;
    private Orb orb;
    private TextView status, heard, answer;
    private String name;
    private int state = IDLE;
    private int silences;
    private String partial;
    private android.media.AudioManager audio;
    private android.media.AudioFocusRequest focus;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        float d = getResources().getDisplayMetrics().density;
        org.json.JSONObject theme = Config.themeJson(this);
        name = theme != null ? theme.optString("greeting_name", "").trim() : "";
        voiceName = theme != null ? theme.optString("jarvis_voice", "Charon").trim() : "Charon";

        FrameLayout root = new FrameLayout(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        orb = new Orb(this);
        col.addView(orb, new LinearLayout.LayoutParams(Math.round(190 * d), Math.round(190 * d)));
        status = line(R.string.font_medium, 14, 0xB37FD8FF);
        status.setLetterSpacing(0.3f);
        col.addView(status, new LinearLayout.LayoutParams(-2, -2) {{ topMargin = Math.round(14 * d); }});
        heard = line(R.string.font_light, 26, Color.WHITE);
        col.addView(heard, new LinearLayout.LayoutParams(-2, -2) {{ topMargin = Math.round(12 * d); }});
        answer = line(R.string.font_light, 21, 0xE6CFE3FF);
        answer.setMaxLines(4);
        answer.setLineSpacing(4 * d, 1f);
        col.addView(answer, new LinearLayout.LayoutParams(Math.round(760 * d), -2) {{ topMargin = Math.round(12 * d); }});
        root.addView(col, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        TextView hint = line(R.string.font_regular, 13, 0x80FFFFFF);
        hint.setText("OK  ask again      BACK  close");
        root.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL) {{
            bottomMargin = Math.round(6 * d);
        }});
        setContentView(root);
        // A window the size of the orb and its text, with Home dimmed behind by the system's dim layer: this TV's
        // compositor could not keep up with blending a full-screen animated window (about 40 ms a frame).
        android.view.Window win = getWindow();
        win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        win.setLayout(Math.round(800 * d), Math.round(470 * d));
        win.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        android.view.WindowManager.LayoutParams lp = win.getAttributes();
        lp.dimAmount = 0.82f;
        lp.gravity = Gravity.CENTER;
        win.setAttributes(lp);

        // While Jarvis is open, whatever was playing pauses (audio focus), so the TV's own sound does not drown the
        // voice in the microphone. It resumes when Jarvis closes.
        audio = getSystemService(android.media.AudioManager.class);
        focus = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT).build())
                .setOnAudioFocusChangeListener(c -> { })
                .build();
        audio.requestAudioFocus(focus);
        greetAndListen();
    }

    private TextView line(int font, float sp, int color) {
        TextView t = new TextView(this);
        t.setTypeface(UiFont.get(this, font));
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private void greetAndListen() {
        heard.setText(TextUtils.isEmpty(name) ? "Yes?" : "Yes, " + name + "?");
        answer.setText("");
        listen();
    }

    // ---- listening

    private void listen() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || !SpeechRecognizer.isRecognitionAvailable(this)) {
            setState(IDLE);
            answer.setText("I can't use the microphone yet. Grant it once over ADB: pm grant com.gathin.tvhome android.permission.RECORD_AUDIO");
            return;
        }
        stopVoice();
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle b) { setState(LISTENING); }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rms) { orb.level(rms); }
                @Override public void onBufferReceived(byte[] b) { }
                @Override public void onEndOfSpeech() { setState(THINKING); }
                @Override public void onError(int error) {
                    // The recognizer sometimes shows the words and then reports "no speech": use what it heard.
                    if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                            && partial != null && !partial.trim().isEmpty()) {
                        String said = partial;
                        partial = null;
                        silences = 0;
                        handle(said);
                        return;
                    }
                    setState(IDLE);
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        // Silence ends the conversation quietly: one more try, then it waits for OK. The last answer
                        // stays on screen; only the status line changes.
                        if (++silences == 1) {
                            main.postDelayed(JarvisActivity.this::listen, 200);
                            return;
                        }
                        if (answer.getText().length() == 0) answer.setText("Press OK when you need me.");
                    } else {
                        answer.setText("The microphone is busy (" + error + "). Press OK to try again.");
                    }
                }
                @Override public void onResults(Bundle b) {
                    silences = 0;
                    partial = null;
                    ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (r == null || r.isEmpty()) { onError(SpeechRecognizer.ERROR_NO_MATCH); return; }
                    handle(r.get(0));
                }
                @Override public void onPartialResults(Bundle b) {
                    ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (r != null && !r.isEmpty() && !r.get(0).isEmpty()) {
                        partial = r.get(0);
                        heard.setText("“" + r.get(0) + "”");
                    }
                }
                @Override public void onEvent(int t, Bundle b) { }
            });
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                // Across a room people pause mid-sentence: wait longer before deciding they have finished.
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2500)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        partial = null;
        setState(LISTENING);
        recognizer.startListening(i);
    }

    // ---- what was said

    private static final Pattern OPEN = Pattern.compile("^(?:please )?(?:open|launch|start|play)\\s+(.+?)(?: app)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SLEEP = Pattern.compile("sleep (?:timer )?(?:in |for )?(\\d+) ?(?:min|minute)", Pattern.CASE_INSENSITIVE);

    private void handle(String said) {
        heard.setText("“" + said + "”");
        Matcher sleep = SLEEP.matcher(said);
        if (sleep.find()) {
            int mins = Math.min(240, Integer.parseInt(sleep.group(1)));
            SleepTimer.set(this, mins);
            reply("Done. The TV will sleep in " + mins + " minutes.");
            return;
        }
        Matcher open = OPEN.matcher(said.trim());
        if (open.matches() && openApp(open.group(1), true)) return;
        ask(said);
    }

    /** Opens the installed TV app whose name best matches; true when one was found (and opened, if asked to). */
    private boolean openApp(String spoken, boolean go) {
        String want = spoken.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (want.isEmpty()) return false;
        PackageManager pm = getPackageManager();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        ResolveInfo best = null;
        int bestScore = 0;
        for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
            String label = String.valueOf(ri.loadLabel(pm)).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
            if (label.isEmpty()) continue;
            int score = label.equals(want) ? 3 : label.startsWith(want) || want.startsWith(label) ? 2
                    : label.contains(want) || want.contains(label) ? 1 : 0;
            if (score > bestScore) { bestScore = score; best = ri; }
        }
        if (best == null) return false;
        if (go) {
            String pkg = best.activityInfo.packageName;
            // Shown, not spoken: the app opens before a voice would get going.
            answer.setText("Opening " + best.loadLabel(pm) + ".");
            setState(IDLE);
            LastOpened.record(this, pkg);
            Intent launch = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (launch != null) {
                main.postDelayed(() -> {
                    try { startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) { }
                    finish();
                }, 900);
            }
        }
        return true;
    }

    /**
     * PLAY commands. YouTube (and with it every song) opens straight to the search results; Netflix gets its search
     * link; Prime Video and JioHotstar take no search from other apps on this TV, so they open and Jarvis names the
     * title to look for.
     */
    private boolean play(String cmd, String said) {
        int bar = cmd.indexOf('|');
        if (bar < 0) return false;
        String app = cmd.substring(0, bar).trim().toLowerCase(Locale.ROOT), q = cmd.substring(bar + 1).trim();
        if (q.isEmpty()) return false;
        Intent i;
        String line;
        switch (app) {
            case "youtube":
                i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/results?search_query="
                        + android.net.Uri.encode(q))).setPackage("com.google.android.youtube.tv");
                line = "Here's " + q + " on YouTube.";
                break;
            case "netflix":
                i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("nflx://www.netflix.com/search?q=" + android.net.Uri.encode(q)))
                        .setPackage("com.netflix.ninja");
                line = "Finding " + q + " on Netflix.";
                break;
            case "prime":
                i = getPackageManager().getLeanbackLaunchIntentForPackage("com.amazon.amazonvideo.livingroom");
                line = "Opening Prime Video. Search for " + q + ".";
                break;
            case "jiohotstar":
            case "hotstar":
                i = getPackageManager().getLeanbackLaunchIntentForPackage("in.startv.hotstar");
                line = "Opening JioHotstar. Search for " + q + ".";
                break;
            default:
                return false;
        }
        if (i == null) return false;
        Intent go = i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        answer.setText(line);
        setState(IDLE);
        main.postDelayed(() -> {
            try {
                startActivity(go);
            } catch (Exception e) {
                answer.setText("That app didn't open.");
                return;
            }
            finish();
        }, app.startsWith("prime") || app.contains("hotstar") ? 1800 : 700);
        return true;
    }

    private void ask(String said) {
        String key = BuildConfig.GEMINI_API_KEY;
        if (key.isEmpty()) {
            reply("Add a Gemini key to make me smarter.");
            return;
        }
        setState(THINKING);
        answer.setText("");
        try {
            history.put(new JSONObject().put("role", "user").put("parts", new JSONArray().put(new JSONObject().put("text", said))));
        } catch (Exception ignored) {
        }
        String system = systemPrompt();
        net.execute(() -> {
            String text = null;
            for (String model : MODELS) {
                text = gemini(model, key, system);
                if (text != null) break;
            }
            String out = text;
            main.post(() -> {
                if (isFinishing()) return;
                if (out == null) {
                    reply("I couldn't reach Gemini just now. Check the internet and try again.");
                    return;
                }
                try {
                    history.put(new JSONObject().put("role", "model").put("parts", new JSONArray().put(new JSONObject().put("text", out))));
                } catch (Exception ignored) {
                }
                // The model may ask the TV to act: "PLAY: youtube | ..." or "OPEN: Netflix" on its first line.
                String shown = out.trim();
                if (shown.startsWith("PLAY:")) {
                    int nl = shown.indexOf('\n');
                    String cmd = (nl > 0 ? shown.substring(5, nl) : shown.substring(5)).trim();
                    String rest = nl > 0 ? shown.substring(nl + 1).trim() : "";
                    if (play(cmd, rest)) return;
                    shown = rest.isEmpty() ? "I couldn't do that on this TV." : rest;
                }
                if (shown.startsWith("OPEN:")) {
                    int nl = shown.indexOf('\n');
                    String app = (nl > 0 ? shown.substring(5, nl) : shown.substring(5)).trim();
                    String rest = nl > 0 ? shown.substring(nl + 1).trim() : "";
                    if (openApp(app, true)) return;
                    shown = rest.isEmpty() ? "I couldn't find " + app + " on this TV." : rest;
                }
                reply(shown);
            });
        });
    }

    private String systemPrompt() {
        String now = new SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", Locale.ENGLISH).format(new Date());
        SharedPreferences w = getSharedPreferences("bento", Context.MODE_PRIVATE);
        String weather = w.contains("temp") ? w.getInt("temp", 0) + "°C, " + BentoHome.sky(w.getInt("code", 0)) : "unknown";
        String who = TextUtils.isEmpty(name) ? "the viewer" : name;
        return "You are Jarvis, the voice assistant on " + who + "'s Android TV in New Delhi, India. Speak like a calm, "
                + "witty butler: one to three short sentences that sound natural read aloud. No markdown, lists or emoji. "
                + "Use " + who + "'s name now and then, not every time. It is " + now + "; the weather is " + weather + ". "
                + who + " streams on Netflix, Prime Video and JioHotstar and likes thrillers, action, sci-fi, comedy, "
                + "superhero films and crime mysteries, not horror or anime; when recommending, name the title and the "
                + "service. Answer questions and recommendations by just talking; never act unless asked. Only when "
                + who + " explicitly asks you to play, put on, search or open something, put one command alone on the "
                + "first line, then one short spoken sentence: 'PLAY: youtube | <search words>' for a song, music video "
                + "or video (songs always go to YouTube); 'PLAY: netflix | <title>', 'PLAY: prime | <title>' or "
                + "'PLAY: jiohotstar | <title>' for a film or show on that service; 'OPEN: <app name>' to open an app.";
    }

    private String gemini(String model, String key, String system) {
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject()
                    .put("systemInstruction", new JSONObject().put("parts", new JSONArray().put(new JSONObject().put("text", system))))
                    .put("contents", history)
                    .put("generationConfig", new JSONObject().put("maxOutputTokens", 400).put("temperature", 0.7)
                            .put("thinkingConfig", new JSONObject().put("thinkingLevel", "minimal")));
            c = (HttpURLConnection) new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(8000);
            c.setReadTimeout(25000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("x-goog-api-key", key);
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code == 400 && body.getJSONObject("generationConfig").has("thinkingConfig")) {
                // A model that does not take the fast-thinking setting: ask again without it.
                c.disconnect();
                return geminiPlain(model, key, body);
            }
            if (code != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                JSONObject r = new JSONObject(out.toString("UTF-8"));
                JSONArray parts = r.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject p = parts.getJSONObject(i);
                    if (!p.optBoolean("thought", false)) sb.append(p.optString("text"));
                }
                String s = sb.toString().replaceAll("[*_#`]", "").trim();
                return s.isEmpty() ? null : s;
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Shows and speaks an answer: the text appears with the first sound of the voice, so the two arrive together.
     *  If Gemini's voice cannot be reached in time, the text is shown alone. */
    private String geminiPlain(String model, String key, JSONObject body) {
        HttpURLConnection c = null;
        try {
            body.getJSONObject("generationConfig").remove("thinkingConfig");
            c = (HttpURLConnection) new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(8000);
            c.setReadTimeout(25000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("x-goog-api-key", key);
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                JSONArray parts = new JSONObject(out.toString("UTF-8")).getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject p = parts.getJSONObject(i);
                    if (!p.optBoolean("thought", false)) sb.append(p.optString("text"));
                }
                String s = sb.toString().replaceAll("[*_#`]", "").trim();
                return s.isEmpty() ? null : s;
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void reply(String text) {
        stopVoice();
        String key = BuildConfig.GEMINI_API_KEY;
        if (key.isEmpty()) {
            answer.setText(text);
            setState(IDLE);
            return;
        }
        setState(THINKING);
        GeminiVoice v = new GeminiVoice(key, voiceName);
        voice = v;
        Runnable showAnyway = () -> { if (voice == v && answer.getText().length() == 0) answer.setText(text); };
        main.postDelayed(showAnyway, 6000);
        net.execute(() -> v.speak(text, new GeminiVoice.Callback() {
            @Override public void onStart() {
                main.post(() -> {
                    if (voice != v) return;
                    main.removeCallbacks(showAnyway);
                    answer.setText(text);
                    setState(SPEAKING);
                });
            }

            @Override public void onDone(boolean spoke) {
                main.post(() -> {
                    if (voice != v) return;
                    main.removeCallbacks(showAnyway);
                    if (answer.getText().length() == 0) answer.setText(text);
                    voice = null;
                    // A conversation: once Jarvis has finished speaking, it listens for the reply by itself. Waiting
                    // until the voice is done keeps it from hearing itself.
                    if (!isFinishing()) main.postDelayed(JarvisActivity.this::listen, 350);
                });
            }
        }));
    }

    private void stopVoice() {
        GeminiVoice v = voice;
        voice = null;
        if (v != null) v.stop();
    }

    private void setState(int s) {
        state = s;
        status.setText(s == LISTENING ? "LISTENING" : s == THINKING ? "THINKING" : s == SPEAKING ? "JARVIS" : "PRESS OK TO ASK");
        orb.state(s);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            if (state == LISTENING) {
                recognizer.stopListening();
            } else {
                silences = 0;
                heard.setText("");
                answer.setText("");
                listen();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Leaving Jarvis ends it: the microphone and the voice are released at once.
        if (recognizer != null) recognizer.cancel();
        stopVoice();
        if (!isFinishing()) finish();
    }

    @Override
    protected void onDestroy() {
        if (audio != null && focus != null) audio.abandonAudioFocusRequest(focus);
        if (recognizer != null) recognizer.destroy();
        stopVoice();
        net.shutdownNow();
        orb.stop();
        super.onDestroy();
    }

    /**
     * The arc reactor HUD. Each layer is drawn once into a bitmap when the view gets its size: the glow, a ring of tick
     * marks, a segmented data ring, and the reactor's coils. Every frame then only rotates and fades those bitmaps and
     * draws the core, a few cheap GPU draws. The coils swell with the voice while listening; the data ring spins up
     * while thinking; the core pulses while Jarvis speaks.
     */
    static final class Orb extends View {
        private static final int CYAN = 0xFF5FD4FF, ICE = 0xFFBFF0FF;
        private final ValueAnimator clock = ValueAnimator.ofFloat(0f, 1f);
        private final Paint draw = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Paint core = new Paint(Paint.ANTI_ALIAS_FLAG), tri = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path triangle = new android.graphics.Path();
        private android.graphics.Bitmap glow, ticks, data, coils;
        private float level, shown, t, aTicks, aData, aCoils;
        private long last;
        private int state;
        private int tick;

        Orb(Context c) {
            super(c);
            tri.setStyle(Paint.Style.STROKE);
            tri.setStrokeJoin(Paint.Join.ROUND);
            clock.setDuration(1000);
            clock.setRepeatCount(ValueAnimator.INFINITE);
            clock.setInterpolator(new LinearInterpolator());
            // 30 frames a second while listening, thinking or speaking (every other vsync), 15 while it only waits
            // for OK: the slow spin looks the same at a fraction of the work.
            clock.addUpdateListener(a -> { if ((tick++ & (state == IDLE ? 3 : 1)) == 0) invalidate(); });
            clock.start();
        }

        void level(float rms) {
            level = Math.max(0f, Math.min(1f, (rms + 2f) / 12f));
        }

        void state(int s) {
            state = s;
            if (s != LISTENING) level = 0f;
        }

        void stop() {
            clock.cancel();
            for (android.graphics.Bitmap b : new android.graphics.Bitmap[]{glow, ticks, data, coils}) if (b != null) b.recycle();
            glow = ticks = data = coils = null;
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            if (w <= 0 || h <= 0) return;
            int s = Math.min(w, h);
            float c = s / 2f, r = s / 2f;
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            glow = android.graphics.Bitmap.createBitmap(s, s, android.graphics.Bitmap.Config.ARGB_8888);
            p.setShader(new RadialGradient(c, c, r, new int[]{0x8030B8FF, 0x2A1E6BFF, 0x00000000}, new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP));
            new Canvas(glow).drawCircle(c, c, r, p);
            p.setShader(null);

            // Ticks: 72 marks, every sixth one long, inside a hairline circle.
            ticks = android.graphics.Bitmap.createBitmap(s, s, android.graphics.Bitmap.Config.ARGB_8888);
            Canvas k = new Canvas(ticks);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(0x997FD8FF);
            p.setStrokeWidth(Math.max(1f, r * 0.006f));
            k.drawCircle(c, c, r * 0.93f, p);
            p.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < 72; i++) {
                boolean major = i % 6 == 0;
                p.setStrokeWidth(r * (major ? 0.016f : 0.008f));
                p.setColor(major ? 0xE6BFF0FF : 0x807FD8FF);
                k.save();
                k.rotate(i * 5f, c, c);
                k.drawLine(c, c - r * 0.90f, c, c - r * (major ? 0.80f : 0.85f), p);
                k.restore();
            }

            // Data ring: three long arcs and short blocks between them, like a HUD readout.
            data = android.graphics.Bitmap.createBitmap(s, s, android.graphics.Bitmap.Config.ARGB_8888);
            Canvas d = new Canvas(data);
            RectF box = new RectF(c - r * 0.70f, c - r * 0.70f, c + r * 0.70f, c + r * 0.70f);
            p.setStrokeCap(Paint.Cap.BUTT);
            p.setStrokeWidth(r * 0.05f);
            p.setColor(0xB35FD4FF);
            for (int i = 0; i < 3; i++) d.drawArc(box, i * 120f, 78f, false, p);
            p.setStrokeWidth(r * 0.05f);
            p.setColor(0xFFBFF0FF);
            for (int i = 0; i < 3; i++) for (int j = 0; j < 4; j++) d.drawArc(box, i * 120f + 84f + j * 8.5f, 5f, false, p);
            p.setStrokeWidth(Math.max(1f, r * 0.008f));
            p.setColor(0x665FD4FF);
            box.inset(-r * 0.06f, -r * 0.06f);
            d.drawArc(box, 0, 360, false, p);

            // Coils: ten trapezoid segments around the core, the arc reactor's ring.
            coils = android.graphics.Bitmap.createBitmap(s, s, android.graphics.Bitmap.Config.ARGB_8888);
            Canvas co = new Canvas(coils);
            p.setStyle(Paint.Style.FILL);
            android.graphics.Path seg = new android.graphics.Path();
            float in = r * 0.40f, out = r * 0.54f;
            for (int i = 0; i < 10; i++) {
                double a0 = Math.toRadians(i * 36 + 4), a1 = Math.toRadians(i * 36 + 32);
                seg.reset();
                seg.moveTo(c + (float) Math.cos(a0) * in, c + (float) Math.sin(a0) * in);
                seg.lineTo(c + (float) Math.cos(a0 - 0.03) * out, c + (float) Math.sin(a0 - 0.03) * out);
                seg.lineTo(c + (float) Math.cos(a1 + 0.03) * out, c + (float) Math.sin(a1 + 0.03) * out);
                seg.lineTo(c + (float) Math.cos(a1) * in, c + (float) Math.sin(a1) * in);
                seg.close();
                p.setShader(new RadialGradient(c, c, out, new int[]{0xFFE8FBFF, 0xFF5FD4FF}, new float[]{0.6f, 1f}, Shader.TileMode.CLAMP));
                co.drawPath(seg, p);
            }
            p.setShader(null);

            core.setShader(new RadialGradient(c, c, r * 0.36f, new int[]{0xFFFFFFFF, 0xFFCFF6FF, 0xFF4FC3FF, 0x004FC3FF},
                    new float[]{0f, 0.35f, 0.75f, 1f}, Shader.TileMode.CLAMP));
            tri.setStrokeWidth(r * 0.03f);
            tri.setColor(0xF2FFFFFF);
            float tr = r * 0.22f;
            triangle.reset();
            for (int i = 0; i < 3; i++) {
                double a = Math.toRadians(-90 + i * 120);
                float x = c + (float) Math.cos(a) * tr, y = c + (float) Math.sin(a) * tr;
                if (i == 0) triangle.moveTo(x, y); else triangle.lineTo(x, y);
            }
            triangle.close();
            last = 0;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (glow == null) return;
            long now = android.os.SystemClock.uptimeMillis();
            float dt = last == 0 ? 0.016f : Math.min(0.05f, (now - last) / 1000f);
            last = now;
            t += dt;
            float pulse = state == SPEAKING ? 0.5f + 0.5f * (float) Math.sin(t * 10)
                    : state == THINKING ? 0.5f + 0.5f * (float) Math.sin(t * 5) : 0f;
            shown += ((state == LISTENING ? level : pulse * 0.5f) - shown) * 0.25f;
            float spin = state == THINKING ? 3f : 1f;
            aTicks += dt * 6f;
            aData -= dt * 22f * spin;
            aCoils += dt * (14f + 60f * shown);

            float s = Math.min(getWidth(), getHeight()), ox = (getWidth() - s) / 2f, oy = (getHeight() - s) / 2f;
            float c = s / 2f;
            canvas.save();
            canvas.translate(ox, oy);
            draw.setAlpha(Math.round(255 * (0.75f + 0.25f * shown)));
            canvas.drawBitmap(glow, 0, 0, draw);
            draw.setAlpha(255);
            rotated(canvas, ticks, aTicks, c, 1f);
            rotated(canvas, data, aData, c, 1f + 0.03f * shown);
            draw.setAlpha(Math.round(255 * (0.8f + 0.2f * shown)));
            rotated(canvas, coils, aCoils, c, 1f + 0.10f * shown);
            draw.setAlpha(255);
            float cs = 1f + 0.12f * shown;
            canvas.save();
            canvas.scale(cs, cs, c, c);
            canvas.drawCircle(c, c, s * 0.18f, core);
            canvas.drawPath(triangle, tri);
            canvas.restore();
            canvas.restore();
        }

        private void rotated(Canvas canvas, android.graphics.Bitmap b, float angle, float c, float scale) {
            canvas.save();
            canvas.rotate(angle, c, c);
            if (scale != 1f) canvas.scale(scale, scale, c, c);
            canvas.drawBitmap(b, 0, 0, draw);
            canvas.restore();
        }
    }
}
