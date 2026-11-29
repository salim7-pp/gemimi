package com.voiceover.gemini;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** كل العمل الثقيل: Gemini ← صوت ← دمج مع الفيديو ← حفظ في الهاتف */
class Engine {

    static final String[] MODELS = {
            "gemini-3.1-flash-tts-preview",
            "gemini-2.5-flash-preview-tts",
            "gemini-2.5-pro-preview-tts",
    };
    private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/";
    private static final int RETRIES = 2; // كل محاولة تُحسب من رصيدك اليومي
    private static final String FOLDER = "GeminiVoiceover";

    static class Result {
        Uri audio, video;
        String audioPath, videoPath;
    }

    private static class ApiException extends Exception {
        final int code;
        final String raw;

        ApiException(int code, String msg, String raw) {
            super(msg);
            this.code = code;
            this.raw = raw == null ? "" : raw;
        }
    }

    /** مفتاح واحد وحالته أثناء التشغيل */
    static class KeySlot {
        final String key;
        final int ui;                                   // رقمه في الواجهة
        final Set<String> daily = new HashSet<>();     // نماذج نفد رصيدها اليومي بهذا المفتاح
        final Set<String> temp = new HashSet<>();      // حد الدقيقة (مؤقت)
        boolean bad = false;

        KeySlot(String key, int ui) {
            this.key = key;
            this.ui = ui;
        }

        boolean usable(String model) {
            return !bad && !daily.contains(model) && !temp.contains(model);
        }
    }

    /** ما يُبلَّغ به أثناء العمل (الخدمة تعرضه في الإشعار والواجهة) */
    interface Callbacks {
        void log(String msg);

        void progress(int p);

        /** status: active | success | fail | daily | temp | bad | ok */
        void keyStatus(int ui, String key, String status, String model);
    }

    private final Context ctx;
    private final Callbacks cb;
    private int sampleRate = 24000;
    private final List<KeySlot> keys = new ArrayList<>();
    private int current = 0;

    Engine(Context ctx, Callbacks cb) {
        this.ctx = ctx;
        this.cb = cb;
    }

    /** keysJson: [{"key":"...","ui":0,"daily":["model",...]}, ...] بترتيب الاستعمال */
    Result run(JSONArray keysJson, String model, String voice, String style, int chunk,
               JSONArray scenesJson, String text, boolean fit, Uri videoUri, String videoName,
               Uri audioUri) throws Exception {
        if (audioUri != null) return runWithAudio(scenesJson, text, fit, videoUri, videoName, audioUri);
        for (int i = 0; i < keysJson.length(); i++) {
            JSONObject o = keysJson.getJSONObject(i);
            String k = o.optString("key", "").trim();
            if (k.isEmpty()) continue;
            KeySlot s = new KeySlot(k, o.optInt("ui", i));
            JSONArray d = o.optJSONArray("daily");
            if (d != null) for (int j = 0; j < d.length(); j++) s.daily.add(d.optString(j));
            keys.add(s);
        }
        if (keys.isEmpty()) throw new Exception("أضف مفتاح API واحدًا على الأقل وفعّله في الإعدادات.");
        if (text.trim().isEmpty()) throw new Exception("نص التعليق فارغ.");
        cb.log("المفاتيح المفعّلة: " + keys.size() + " — البداية بالمفتاح " + (keys.get(0).ui + 1));

        // المشاهد (مع مدة كل مشهد إن وُجدت في السكريبت)
        List<Timeline.Scene> scenes = new ArrayList<>();
        if (scenesJson != null) {
            for (int i = 0; i < scenesJson.length(); i++) {
                JSONObject o = scenesJson.getJSONObject(i);
                String t = o.optString("text", "").trim();
                if (!t.isEmpty()) scenes.add(new Timeline.Scene(t, o.optDouble("sec", 0)));
            }
        }
        if (scenes.isEmpty()) scenes.add(new Timeline.Scene(text.trim(), 0));
        List<Timeline.Group> groups = Timeline.group(scenes, chunk);
        cb.log("المشاهد: " + scenes.size() + " — تُرسل على " + groups.size() + " دفعة (= " + groups.size() + " طلب على الأقل).");

        double videoSec = 0;
        if (videoUri != null && fit) {
            videoSec = videoDuration(videoUri);
            if (videoSec <= 0) cb.log("⚠️ تعذّرت قراءة مدة الفيديو — لن تتم المطابقة.");
        }

        // وصف الأسلوب يجب أن يكون قصيرًا، وإلا ظن النموذج أن المطلوب ردّ نصي
        String styleDesc = style.trim().replaceAll("[:：\\s]+$", "");
        if (styleDesc.length() > 220) styleDesc = styleDesc.substring(0, 220);
        cb.log("الأسلوب: " + styleDesc);

        List<short[]> audio = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            cb.log("[" + (i + 1) + "/" + groups.size() + "] توليد الصوت — " + groups.get(i).label() + "…");
            audio.add(toShorts(speak(model, voice, styleDesc, groups.get(i).text())));
            cb.progress(10 + 65 * (i + 1) / groups.size());
        }

        if (videoSec > 0) cb.log("مطابقة الصوت مع الفيديو…");
        short[] timeline = Timeline.place(audio, groups, sampleRate, videoSec, cb::log);
        cb.progress(80);
        return finish(timeline, videoUri, videoName, "_voice_", "_voiced_");
    }

    // ------------------------------------------------------------------ ملف صوتي جاهز
    /** ضبط ملف صوتي موجود على الفيديو، بدون Gemini وبدون أي طلب */
    private Result runWithAudio(JSONArray scenesJson, String text, boolean fit, Uri videoUri,
                                String videoName, Uri audioUri) throws Exception {
        if (videoUri == null) throw new Exception("اختر الفيديو أولًا لضبط الصوت عليه.");
        double videoSec = videoDuration(videoUri);
        if (videoSec <= 0) throw new Exception("تعذّرت قراءة مدة الفيديو.");

        cb.log("قراءة الملف الصوتي…");
        short[] pcm = decodeAudio(audioUri);
        cb.progress(30);
        cb.log(String.format(Locale.US, "الصوت: %s — الفيديو: %s",
                Timeline.mmss(pcm.length / (double) sampleRate), Timeline.mmss(videoSec)));

        // إن وُجد سكريبت بمدد المشاهد: كل مشهد في وقته. وإلا: ضبط الطول الكلي
        Timeline.Group g = new Timeline.Group();
        if (scenesJson != null) {
            for (int i = 0; i < scenesJson.length(); i++) {
                JSONObject o = scenesJson.getJSONObject(i);
                String t = o.optString("text", "").trim();
                if (!t.isEmpty()) g.parts.add(new Timeline.Part(t, o.optDouble("sec", 0), i));
            }
        }
        boolean perScene = fit && g.parts.size() > 1;
        for (Timeline.Part p : g.parts) if (p.sec <= 0) perScene = false;
        if (!perScene) {
            g.parts.clear();
            g.parts.add(new Timeline.Part("x", 0, 0));
            cb.log(fit && text.trim().isEmpty() ? "لا يوجد سكريبت: سيُضبط طول الصوت كله ليساوي الفيديو."
                    : "ضبط طول الصوت كله ليساوي الفيديو.");
        } else {
            cb.log("السكريبت فيه " + g.parts.size() + " مشهد بمدده: كل مشهد سيوضع في وقته.");
        }

        List<short[]> audio = new ArrayList<>();
        audio.add(pcm);
        List<Timeline.Group> groups = new ArrayList<>();
        groups.add(g);
        cb.log("مطابقة الصوت مع الفيديو…");
        short[] timeline = Timeline.place(audio, groups, sampleRate, videoSec, cb::log, perScene);
        cb.progress(80);
        return finish(timeline, videoUri, videoName, "_audio_", "_synced_");
    }

    /** فك ترميز أي ملف صوتي (mp3, m4a, wav, ogg…) إلى PCM أحادي 24kHz */
    private short[] decodeAudio(Uri uri) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(ctx, uri, null);
        int track = -1;
        MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                track = i;
                fmt = f;
                break;
            }
        }
        if (track < 0) throw new Exception("لم أجد صوتًا في هذا الملف.");
        ex.selectTrack(track);
        MediaCodec dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
        dec.configure(fmt, null, null, 0);
        dec.start();

        int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        boolean isFloat = false;
        ShortBuf mono = new ShortBuf();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inDone = false;
        try {
            while (true) {
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int n = ex.readSampleData(b, 0);
                        if (n < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    isFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT;
                } else if (oi >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    ob.order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    if (isFloat) {
                        java.nio.FloatBuffer fb = ob.asFloatBuffer();
                        while (fb.remaining() >= ch) {
                            float sum = 0;
                            for (int c = 0; c < ch; c++) sum += fb.get();
                            mono.add((short) Math.max(-32768, Math.min(32767, sum / ch * 32767f)));
                        }
                    } else {
                        java.nio.ShortBuffer sb = ob.asShortBuffer();
                        while (sb.remaining() >= ch) {
                            int sum = 0;
                            for (int c = 0; c < ch; c++) sum += sb.get();
                            mono.add((short) (sum / ch));
                        }
                    }
                    dec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } finally {
            dec.stop();
            dec.release();
            ex.release();
        }
        short[] s = resample(mono.toArray(), rate, 24000);
        sampleRate = 24000;
        return s;
    }

    /** تحويل معدل العينات (مع تنعيم بسيط قبل التخفيض) */
    static short[] resample(short[] in, int from, int to) {
        if (from == to || in.length == 0) return in;
        int outLen = (int) ((long) in.length * to / from);
        short[] out = new short[outLen];
        double step = from / (double) to;
        for (int i = 0; i < outLen; i++) {
            double pos = i * step;
            int a = (int) pos;
            double f = pos - a;
            if (step > 1) {                                   // تخفيض: متوسط العينات المجاورة
                int lo = Math.max(0, (int) (pos - step / 2)), hi = Math.min(in.length - 1, (int) (pos + step / 2));
                long sum = 0;
                for (int j = lo; j <= hi; j++) sum += in[j];
                out[i] = (short) (sum / (hi - lo + 1));
            } else {
                int b = Math.min(in.length - 1, a + 1);
                out[i] = (short) Math.round(in[a] * (1 - f) + in[b] * f);
            }
        }
        return out;
    }

    /** مصفوفة قابلة للنمو */
    static final class ShortBuf {
        private short[] a = new short[1 << 16];
        private int n = 0;

        void add(short v) {
            if (n == a.length) a = java.util.Arrays.copyOf(a, a.length * 2);
            a[n++] = v;
        }

        short[] toArray() {
            return java.util.Arrays.copyOf(a, n);
        }
    }

    // ------------------------------------------------------------------ الحفظ والدمج
    private Result finish(short[] timeline, Uri videoUri, String videoName,
                          String audioTag, String videoTag) throws Exception {
        byte[] pcmBytes = toBytes(timeline);

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String base = videoName != null ? videoName.replaceAll("\\.[^.]*$", "") : "voiceover";
        base = base.replaceAll("[\\\\/:*?\"<>|]", "_");

        File cache = ctx.getCacheDir();
        File m4a = new File(cache, "voice.m4a");
        cb.log("تحويل الصوت إلى M4A…");
        encodeAac(pcmBytes, sampleRate, m4a);
        cb.progress(88);

        Result r = new Result();
        String audioName = base + audioTag + stamp + ".m4a";
        r.audio = saveToStore(m4a, audioName, "audio/mp4", false);
        r.audioPath = "Music/" + FOLDER + "/" + audioName;
        cb.log("✓ الصوت: " + r.audioPath);

        if (videoUri != null) {
            cb.log("دمج الصوت مع الفيديو…");
            File out = new File(cache, "voiced.mp4");
            mux(videoUri, m4a, out);
            String videoOut = base + videoTag + stamp + ".mp4";
            r.video = saveToStore(out, videoOut, "video/mp4", true);
            r.videoPath = "Movies/" + FOLDER + "/" + videoOut;
            cb.log("✓ الفيديو: " + r.videoPath);
            //noinspection ResultOfMethodCallIgnored
            out.delete();
        }
        //noinspection ResultOfMethodCallIgnored
        m4a.delete();
        cb.progress(100);
        return r;
    }

    private double videoDuration(Uri uri) {
        android.media.MediaMetadataRetriever mr = new android.media.MediaMetadataRetriever();
        try {
            mr.setDataSource(ctx, uri);
            String d = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : Long.parseLong(d) / 1000.0;
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                mr.release();
            } catch (Exception ignored) {
            }
        }
    }

    static short[] toShorts(byte[] b) {
        short[] s = new short[b.length / 2];
        for (int i = 0; i < s.length; i++) s[i] = (short) ((b[2 * i] & 0xff) | (b[2 * i + 1] << 8));
        return s;
    }

    static byte[] toBytes(short[] s) {
        byte[] b = new byte[s.length * 2];
        for (int i = 0; i < s.length; i++) {
            b[2 * i] = (byte) s[i];
            b[2 * i + 1] = (byte) (s[i] >> 8);
        }
        return b;
    }

    // ------------------------------------------------------------------ النص
    static List<String> split(String text, int max) {
        String[] sentences = text.trim().split("(?<=[.!؟?\\n])\\s+");
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String s : sentences) {
            if (s.isEmpty()) continue;
            if (cur.length() > 0 && cur.length() + s.length() + 1 > max) {
                out.add(cur.toString());
                cur.setLength(0);
            }
            if (cur.length() > 0) cur.append(' ');
            cur.append(s);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    // ------------------------------------------------------------------ Gemini
    /** المفتاح الحالي إن كان صالحًا لهذا النموذج، وإلا التالي في الدور. null إن لم يبقَ أي مفتاح */
    private KeySlot pickKey(String model) {
        for (int n = 0; n < keys.size(); n++) {
            int idx = (current + n) % keys.size();
            KeySlot k = keys.get(idx);
            if (k.usable(model)) {
                if (idx != current) {
                    current = idx;
                    cb.log("   ⇄ الانتقال إلى المفتاح " + (k.ui + 1));
                }
                cb.keyStatus(k.ui, k.key, "active", model);
                return k;
            }
        }
        return null;
    }

    private static boolean isQuota(ApiException e) {
        String all = (e.getMessage() + " " + e.raw);
        return e.code == 429 || all.contains("RESOURCE_EXHAUSTED") || all.toLowerCase(Locale.US).contains("quota");
    }

    private static boolean isDaily(ApiException e) {
        String all = (e.getMessage() + " " + e.raw).toLowerCase(Locale.US);
        return all.contains("per_day") || all.contains("perday") || all.contains("per day");
    }

    private static boolean isBadKey(ApiException e) {
        String m = e.getMessage();
        return e.code == 401 || (e.code == 403 && !m.contains("quota"))
                || m.contains("API key not valid") || m.contains("API_KEY_INVALID");
    }

    private byte[] speak(String model, String voice, String style, String text) throws Exception {
        // النماذج القديمة: صيغة «اقرأ بأسلوب كذا: النص»
        String prompt = "اقرأ النص التالي بصوت عالٍ كما هو حرفيًا، " + style + ":\n" + text;
        List<String> order = new ArrayList<>();
        order.add(model);
        for (String m : MODELS) if (!m.equals(model)) order.add(m);

        Exception last = null;
        boolean waited = false;
        while (true) {
            for (String m : order) {
                // نماذج 3.x: الطريقة الموصى بها (interactions + style) أولًا، ثم العادية
                boolean[] methods = m.startsWith("gemini-3") ? new boolean[]{true, false} : new boolean[]{false};
                methodLoop:
                for (boolean interactions : methods) {
                    String label = m + (interactions ? " (interactions)" : "");
                    int attempt = 1;
                    while (attempt <= RETRIES) {
                        KeySlot k = pickKey(m);
                        if (k == null) {
                            cb.log("   (لا يوجد مفتاح متاح لـ " + m + "، ننتقل لنموذج آخر)");
                            break methodLoop;
                        }
                        try {
                            cb.log("   ← " + label + " — مفتاح " + (k.ui + 1) + " — محاولة " + attempt);
                            byte[] audio = interactions ? callInteractions(k.key, m, voice, style, text)
                                    : callGenerate(k.key, m, voice, prompt);
                            cb.keyStatus(k.ui, k.key, "success", m);
                            return audio;
                        } catch (ApiException e) {
                            last = e;
                            cb.log("   ✗ " + shorten(e.getMessage()));
                            if (!isBadKey(e) && !isQuota(e)) cb.keyStatus(k.ui, k.key, "fail", m);
                            if (isBadKey(e)) {
                                k.bad = true;
                                cb.keyStatus(k.ui, k.key, "bad", m);
                                cb.log("   ✗ المفتاح " + (k.ui + 1) + " غير صالح — نتخطّاه");
                                continue;                       // نفس المحاولة بمفتاح آخر
                            }
                            if (isQuota(e)) {
                                if (isDaily(e)) {
                                    k.daily.add(m);
                                    cb.keyStatus(k.ui, k.key, "daily", m);
                                    cb.log("   ⛔ نفد الرصيد اليومي للمفتاح " + (k.ui + 1) + " مع " + m);
                                } else {
                                    k.temp.add(m);
                                    cb.keyStatus(k.ui, k.key, "temp", m);
                                    cb.log("   ⏳ المفتاح " + (k.ui + 1) + " بلغ حد الدقيقة");
                                }
                                continue;                       // نفس المحاولة بمفتاح آخر
                            }
                            if (e.code == 404) break;            // هذه الطريقة غير متاحة: جرّب الطريقة التالية
                            attempt++;
                            Thread.sleep(3000L * attempt);
                        } catch (Exception e) {
                            last = e;
                            cb.log("   ✗ " + shorten(String.valueOf(e.getMessage())));
                            cb.keyStatus(k.ui, k.key, "fail", m);
                            attempt++;
                            Thread.sleep(3000L * attempt);
                        }
                    }
                }
            }

            boolean allBad = true, anyTemp = false;
            for (KeySlot k : keys) {
                if (!k.bad) allBad = false;
                if (!k.temp.isEmpty()) anyTemp = true;
            }
            if (allBad) throw new Exception("كل المفاتيح غير صالحة. تحقّق منها في الإعدادات.");
            if (anyTemp && !waited) {                            // حد الدقيقة: ننتظر ثم نعيد
                cb.log("⏳ كل المفاتيح بلغت حد الدقيقة — انتظار 65 ثانية…");
                Thread.sleep(65000);
                for (KeySlot k : keys) {
                    k.temp.clear();
                    if (!k.bad) cb.keyStatus(k.ui, k.key, "ok", "");
                }
                waited = true;
                continue;
            }
            boolean allDaily = true;
            for (KeySlot k : keys) if (!k.bad && k.daily.size() < order.size()) allDaily = false;
            if (allDaily) {
                throw new Exception("نفد الرصيد اليومي لكل المفاتيح. يتجدد حوالي الساعة 9 صباحًا بتوقيت الجزائر.");
            }
            throw new Exception("فشلت كل المحاولات: " + (last == null ? "" : shorten(last.getMessage())));
        }
    }

    private static String shorten(String s) {
        if (s == null) return "";
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    private byte[] callGenerate(String key, String model, String voice, String prompt) throws Exception {
        JSONObject body = new JSONObject();
        body.put("contents", new JSONArray().put(new JSONObject()
                .put("parts", new JSONArray().put(new JSONObject().put("text", prompt)))));
        body.put("generationConfig", new JSONObject()
                .put("responseModalities", new JSONArray().put("AUDIO"))
                .put("speechConfig", new JSONObject()
                        .put("voiceConfig", new JSONObject()
                                .put("prebuiltVoiceConfig", new JSONObject().put("voiceName", voice)))));
        return extractAudio(post(key, BASE + "models/" + model + ":generateContent", body));
    }

    /** الطريقة الموصى بها حاليًا: النص وحده + وصف الأسلوب في speech_metadata */
    private byte[] callInteractions(String key, String model, String voice, String style, String text) throws Exception {
        JSONObject item = new JSONObject()
                .put("type", "text")
                .put("text", text)
                .put("annotations", new JSONArray().put(new JSONObject()
                        .put("type", "speech_metadata")
                        .put("style", style)));
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("input", new JSONArray().put(new JSONObject()
                .put("type", "user_input")
                .put("content", new JSONArray().put(item))));
        body.put("response_format", new JSONObject().put("type", "audio"));
        body.put("generation_config", new JSONObject()
                .put("speech_config", new JSONArray().put(new JSONObject().put("voice", voice))));
        return extractAudio(post(key, BASE + "interactions", body));
    }

    private static JSONObject post(String key, String url, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(30000);
        c.setReadTimeout(300000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("x-goog-api-key", key);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String resp = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        c.disconnect();
        if (code >= 400) {
            String msg = resp;
            try {
                msg = new JSONObject(resp).getJSONObject("error").getString("message");
            } catch (Exception ignored) {
            }
            throw new ApiException(code, "Error " + code + ": " + msg, resp);
        }
        return new JSONObject(resp);
    }

    /** يبحث في الرد عن كل أجزاء الصوت (base64) ويجمعها */
    private byte[] extractAudio(JSONObject resp) throws Exception {
        List<String> found = new ArrayList<>();
        findAudio(resp, found);
        if (found.isEmpty()) {
            String why = "";
            JSONObject cand = resp.optJSONArray("candidates") != null
                    ? resp.optJSONArray("candidates").optJSONObject(0) : null;
            if (cand != null) why = " (finishReason: " + cand.optString("finishReason", "?") + ")";
            JSONObject fb = resp.optJSONObject("promptFeedback");
            if (fb != null) why += " (blockReason: " + fb.optString("blockReason", "?") + ")";
            throw new Exception("لم يرجع Gemini أي صوت" + why);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String b64 : found) out.write(Base64.decode(b64, Base64.DEFAULT));
        return out.toByteArray();
    }

    private void findAudio(Object node, List<String> out) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String mime = o.optString("mimeType", o.optString("mime_type", ""));
            String type = o.optString("type", "");
            Object data = o.opt("data");
            if (data instanceof String && (mime.startsWith("audio") || type.equals("audio"))) {
                Matcher m = Pattern.compile("rate=(\\d+)").matcher(mime);
                if (m.find()) sampleRate = Integer.parseInt(m.group(1));
                out.add((String) data);
                return;
            }
            JSONArray names = o.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) findAudio(o.opt(names.optString(i)), out);
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) findAudio(a.opt(i), out);
        }
    }

    // ------------------------------------------------------------------ الوسائط
    /** PCM أحادي 16-bit ← ملف M4A (AAC) */
    private static void encodeAac(byte[] pcm, int rate, File out) throws Exception {
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);

        MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        enc.start();
        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int offset = 0, track = -1;
        boolean inputDone = false, started = false;
        try {
            while (true) {
                if (!inputDone) {
                    int ii = enc.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer b = enc.getInputBuffer(ii);
                        b.clear();
                        int n = Math.min(b.remaining(), pcm.length - offset);
                        n -= n % 2;
                        long pts = (long) (offset / 2) * 1_000_000L / rate;
                        if (n <= 0) {
                            enc.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            b.put(pcm, offset, n);
                            enc.queueInputBuffer(ii, 0, n, pts, 0);
                            offset += n;
                        }
                    }
                }
                int oi = enc.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = mux.addTrack(enc.getOutputFormat());
                    mux.start();
                    started = true;
                } else if (oi >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(oi);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && started) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        mux.writeSampleData(track, ob, info);
                    }
                    enc.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } finally {
            enc.stop();
            enc.release();
            if (started) mux.stop();
            mux.release();
        }
    }

    /** صورة الفيديو الأصلي + الصوت الجديد ← ملف MP4 (بدون إعادة ترميز الصورة) */
    private void mux(Uri video, File audio, File out) throws Exception {
        MediaExtractor vx = new MediaExtractor();
        vx.setDataSource(ctx, video, null);
        int vt = -1;
        MediaFormat vf = null;
        for (int i = 0; i < vx.getTrackCount(); i++) {
            MediaFormat f = vx.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                vt = i;
                vf = f;
                break;
            }
        }
        if (vt < 0) throw new Exception("لم يتم العثور على صورة في ملف الفيديو.");
        vx.selectTrack(vt);

        MediaExtractor ax = new MediaExtractor();
        ax.setDataSource(audio.getAbsolutePath());
        ax.selectTrack(0);
        MediaFormat af = ax.getTrackFormat(0);

        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        if (vf.containsKey(MediaFormat.KEY_ROTATION)) {
            mux.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION));
        }
        int outV = mux.addTrack(vf);
        int outA = mux.addTrack(af);
        mux.start();
        try {
            int size = 8 * 1024 * 1024;
            if (vf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                size = Math.max(size, vf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
            ByteBuffer buf = ByteBuffer.allocate(size);
            copyTrack(vx, mux, outV, buf);
            copyTrack(ax, mux, outA, buf);
        } finally {
            mux.stop();
            mux.release();
            vx.release();
            ax.release();
        }
    }

    private static void copyTrack(MediaExtractor ex, MediaMuxer mux, int track, ByteBuffer buf) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            buf.clear();
            int n = ex.readSampleData(buf, 0);
            if (n < 0) break;
            info.offset = 0;
            info.size = n;
            info.presentationTimeUs = ex.getSampleTime();
            info.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            mux.writeSampleData(track, buf, info);
            ex.advance();
        }
    }

    // ------------------------------------------------------------------ الحفظ
    private Uri saveToStore(File src, String name, String mime, boolean isVideo) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                (isVideo ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_MUSIC) + "/" + FOLDER);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = isVideo
                ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = cr.insert(collection, cv);
        if (uri == null) throw new Exception("تعذّر حفظ الملف في الهاتف.");
        try (InputStream in = new FileInputStream(src); OutputStream os = cr.openOutputStream(uri)) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) os.write(b, 0, n);
        }
        cv.clear();
        cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, cv, null, null);
        return uri;
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        return bo.toByteArray();
    }
}
