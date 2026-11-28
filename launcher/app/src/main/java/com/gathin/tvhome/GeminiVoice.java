package com.gathin.tvhome;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Jarvis's voice (fork): Gemini's text-to-speech models, streamed. The audio arrives as 24 kHz 16-bit mono PCM in
 * small chunks and goes straight to an AudioTrack, so speech starts about a second after the request instead of after
 * the whole clip is made. {@link Callback#onStart} fires with the first sound, so the text can appear with it.
 * Runs on the caller's (background) thread until the speech has played out or {@link #stop} is called.
 */
final class GeminiVoice {
    interface Callback {
        void onStart();

        void onDone(boolean spoke);
    }

    private static final String[] MODELS = {"gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts"};
    private static final int RATE = 24000;

    private final String key, voice;
    private volatile boolean stopped;
    private volatile AudioTrack track;
    private volatile HttpURLConnection conn;

    GeminiVoice(String key, String voice) {
        this.key = key;
        this.voice = voice;
    }

    void stop() {
        stopped = true;
        HttpURLConnection c = conn;
        if (c != null) c.disconnect();
        AudioTrack t = track;
        if (t != null) {
            try {
                t.pause();
                t.flush();
            } catch (Exception ignored) {
            }
        }
    }

    /** Speaks {@code text}; blocking. onStart with the first sound, onDone at the end (spoke=false if nothing played). */
    void speak(String text, Callback cb) {
        boolean spoke = false;
        for (String model : MODELS) {
            if (stopped) break;
            int r = stream(model, text, cb);
            if (r > 0) { spoke = true; break; }
            if (r == 0) break;   // it started speaking and then failed: do not start over with another model
        }
        cb.onDone(spoke);
    }

    /** 1: spoke to the end; 0: started but broke off; -1: never produced audio (try the next model). */
    private int stream(String model, String text, Callback cb) {
        long frames = 0;
        AudioTrack t = null;
        try {
            JSONObject body = new JSONObject()
                    .put("contents", new JSONArray().put(new JSONObject().put("parts", new JSONArray().put(new JSONObject()
                            .put("text", "Say this naturally, in a calm, warm and slightly witty voice, like a friendly butler: " + text)))))
                    .put("generationConfig", new JSONObject()
                            .put("responseModalities", new JSONArray().put("AUDIO"))
                            .put("speechConfig", new JSONObject().put("voiceConfig", new JSONObject()
                                    .put("prebuiltVoiceConfig", new JSONObject().put("voiceName", voice)))));
            HttpURLConnection c = (HttpURLConnection) new URL("https://generativelanguage.googleapis.com/v1beta/models/"
                    + model + ":streamGenerateContent?alt=sse").openConnection();
            conn = c;
            c.setRequestMethod("POST");
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("x-goog-api-key", key);
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() != 200) return -1;
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(Math.max(min * 4, RATE))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track = t;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; !stopped && (line = in.readLine()) != null; ) {
                    if (!line.startsWith("data:")) continue;
                    JSONObject chunk = new JSONObject(line.substring(5));
                    JSONArray cands = chunk.optJSONArray("candidates");
                    JSONObject content = cands != null && cands.length() > 0 ? cands.getJSONObject(0).optJSONObject("content") : null;
                    JSONArray parts = content != null ? content.optJSONArray("parts") : null;
                    if (parts == null) continue;
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject data = parts.getJSONObject(i).optJSONObject("inlineData");
                        if (data == null) continue;
                        byte[] pcm = Base64.decode(data.getString("data"), Base64.DEFAULT);
                        if (frames == 0) {
                            t.play();
                            cb.onStart();
                        }
                        t.write(pcm, 0, pcm.length);
                        frames += pcm.length / 2;
                    }
                }
            }
            if (frames == 0) return -1;
            // Let what was written play out before saying we are done.
            while (!stopped && t.getPlaybackHeadPosition() < frames) Thread.sleep(50);
            return stopped ? 0 : 1;
        } catch (Exception e) {
            return frames > 0 ? 0 : -1;
        } finally {
            conn = null;
            if (t != null) {
                try {
                    t.stop();
                } catch (Exception ignored) {
                }
                t.release();
                track = null;
            }
        }
    }
}
