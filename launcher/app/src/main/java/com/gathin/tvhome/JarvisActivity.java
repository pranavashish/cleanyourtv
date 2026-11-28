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
import android.graphics.drawable.GradientDrawable;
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

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        float d = getResources().getDisplayMetrics().density;
        org.json.JSONObject theme = Config.themeJson(this);
        name = theme != null ? theme.optString("greeting_name", "").trim() : "";
        voiceName = theme != null ? theme.optString("jarvis_voice", "Charon").trim() : "Charon";

        FrameLayout root = new FrameLayout(this);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xF2050812, 0xEB0A1530, 0xF2050812}));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        orb = new Orb(this);
        col.addView(orb, new LinearLayout.LayoutParams(Math.round(230 * d), Math.round(230 * d)));
        status = line(R.string.font_medium, 14, 0xB37FD8FF);
        status.setLetterSpacing(0.3f);
        col.addView(status, new LinearLayout.LayoutParams(-2, -2) {{ topMargin = Math.round(14 * d); }});
        heard = line(R.string.font_light, 26, Color.WHITE);
        col.addView(heard, new LinearLayout.LayoutParams(-2, -2) {{ topMargin = Math.round(12 * d); }});
        answer = line(R.string.font_light, 21, 0xE6CFE3FF);
        answer.setMaxLines(5);
        answer.setLineSpacing(4 * d, 1f);
        col.addView(answer, new LinearLayout.LayoutParams(Math.round(720 * d), -2) {{ topMargin = Math.round(14 * d); }});
        root.addView(col, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        TextView hint = line(R.string.font_regular, 13, 0x80FFFFFF);
        hint.setText("OK  ask again      BACK  close");
        root.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL) {{
            bottomMargin = Math.round(28 * d);
        }});
        setContentView(root);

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
                    setState(IDLE);
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        answer.setText("I didn't catch that. Press OK and try again.");
                    } else {
                        answer.setText("The microphone is busy (" + error + "). Press OK to try again.");
                    }
                }
                @Override public void onResults(Bundle b) {
                    ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (r == null || r.isEmpty()) { onError(SpeechRecognizer.ERROR_NO_MATCH); return; }
                    handle(r.get(0));
                }
                @Override public void onPartialResults(Bundle b) {
                    ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (r != null && !r.isEmpty() && !r.get(0).isEmpty()) heard.setText("“" + r.get(0) + "”");
                }
                @Override public void onEvent(int t, Bundle b) { }
            });
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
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
                // The model may ask the TV to open an app: "OPEN: Netflix" on its first line.
                String shown = out.trim();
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
                + "service. If asked to open or play an app, reply with 'OPEN: <app name>' on the first line, then one "
                + "short sentence.";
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
                    setState(IDLE);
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
        if (recognizer != null) recognizer.destroy();
        stopVoice();
        net.shutdownNow();
        orb.stop();
        super.onDestroy();
    }

    /** The orb: a glowing core and three HUD rings turning at their own speeds, swelling with the voice. */
    static final class Orb extends View {
        private final Paint core = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG),
                glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final ValueAnimator clock = ValueAnimator.ofFloat(0f, 1f);
        private float level, shown, t;
        private int state;

        Orb(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeCap(Paint.Cap.ROUND);
            clock.setDuration(1000);
            clock.setRepeatCount(ValueAnimator.INFINITE);
            clock.setInterpolator(new LinearInterpolator());
            clock.addUpdateListener(a -> {
                t += 1f / 60f;
                invalidate();
            });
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
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            float r = Math.min(w, h) / 2f;
            glow.setShader(new RadialGradient(w / 2f, h / 2f, r, new int[]{0x6649C6FF, 0x1A2A6CFF, 0x00000000},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight(), cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f;
            float pulse = state == THINKING ? 0.5f + 0.5f * (float) Math.sin(t * 6)
                    : state == SPEAKING ? 0.5f + 0.5f * (float) Math.sin(t * 9) : 0f;
            shown += ((state == LISTENING ? level : pulse * 0.6f) - shown) * 0.25f;
            canvas.drawCircle(cx, cy, r, glow);
            float coreR = r * (0.26f + 0.08f * shown);
            core.setShader(new RadialGradient(cx - coreR * 0.3f, cy - coreR * 0.3f, coreR * 1.4f,
                    new int[]{0xFFFFFFFF, 0xFF8FE3FF, 0xFF2B7FFF}, new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, coreR, core);
            float[] radii = {0.48f, 0.66f, 0.84f}, speeds = {70f, -45f, 28f}, sweeps = {250f, 110f, 300f};
            for (int i = 0; i < 3; i++) {
                float rr = r * (radii[i] + 0.04f * shown);
                ring.setStrokeWidth(r * (0.018f + 0.01f * (2 - i)));
                ring.setColor(i == 1 ? 0xCCFFFFFF : 0xB37FD8FF);
                box.set(cx - rr, cy - rr, cx + rr, cy + rr);
                float start = t * speeds[i] * (1f + shown);
                canvas.drawArc(box, start, sweeps[i], false, ring);
                canvas.drawArc(box, start + sweeps[i] + 20, 360 - sweeps[i] - 40, false, ring);
            }
        }
    }
}
