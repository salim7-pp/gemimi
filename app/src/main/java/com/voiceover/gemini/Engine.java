package com.voiceover.gemini;

import android.content.ContentResolver;
import android.content.ContentValues;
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
import java.util.List;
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
    private static final int RETRIES = 3;
    private static final String FOLDER = "GeminiVoiceover";

    static class Result {
        Uri audio, video;
        String audioPath, videoPath;
    }

    private static class ApiException extends Exception {
        final int code;

        ApiException(int code, String msg) {
            super(msg);
            this.code = code;
        }
    }

    private final MainActivity act;
    private int sampleRate = 24000;

    Engine(MainActivity act) {
        this.act = act;
    }

    Result run(String key, String model, String voice, String style, int chunk,
               String text, Uri videoUri, String videoName) throws Exception {
        if (key.isEmpty()) throw new Exception("ضع مفتاح API في الإعدادات أولًا.");
        if (text.trim().isEmpty()) throw new Exception("نص التعليق فارغ.");

        List<String> parts = split(text, chunk);
        act.log("قُسّم النص إلى " + parts.size() + " جزء (= " + parts.size() + " طلب على الأقل).");

        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        byte[] silence = new byte[2 * 7200]; // 0.3 ثانية
        for (int i = 0; i < parts.size(); i++) {
            act.log("[" + (i + 1) + "/" + parts.size() + "] توليد الصوت…");
            byte[] audio = speak(key, model, voice, style + "\n\n" + parts.get(i));
            pcm.write(audio);
            pcm.write(silence);
            act.progress(10 + 70 * (i + 1) / parts.size());
        }

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String base = videoName != null ? videoName.replaceAll("\\.[^.]*$", "") : "voiceover";
        base = base.replaceAll("[\\\\/:*?\"<>|]", "_");

        File cache = act.getCacheDir();
        File m4a = new File(cache, "voice.m4a");
        act.log("تحويل الصوت إلى M4A…");
        encodeAac(pcm.toByteArray(), sampleRate, m4a);
        act.progress(88);

        Result r = new Result();
        String audioName = base + "_voice_" + stamp + ".m4a";
        r.audio = saveToStore(m4a, audioName, "audio/mp4", false);
        r.audioPath = "Music/" + FOLDER + "/" + audioName;
        act.log("✓ الصوت: " + r.audioPath);

        if (videoUri != null) {
            act.log("دمج الصوت مع الفيديو…");
            File out = new File(cache, "voiced.mp4");
            mux(videoUri, m4a, out);
            String videoOut = base + "_voiced_" + stamp + ".mp4";
            r.video = saveToStore(out, videoOut, "video/mp4", true);
            r.videoPath = "Movies/" + FOLDER + "/" + videoOut;
            act.log("✓ الفيديو: " + r.videoPath);
            //noinspection ResultOfMethodCallIgnored
            out.delete();
        }
        //noinspection ResultOfMethodCallIgnored
        m4a.delete();
        act.progress(100);
        return r;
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
    private byte[] speak(String key, String model, String voice, String prompt) throws Exception {
        List<String> order = new ArrayList<>();
        order.add(model);
        for (String m : MODELS) if (!m.equals(model)) order.add(m);

        Exception last = null;
        for (String m : order) {
            boolean[] methods = m.startsWith("gemini-3") ? new boolean[]{true, false} : new boolean[]{false};
            for (boolean interactions : methods) {
                String label = m + (interactions ? " (interactions)" : "");
                for (int attempt = 1; attempt <= RETRIES; attempt++) {
                    try {
                        act.log("   ← " + label + " — محاولة " + attempt);
                        return interactions ? callInteractions(key, m, voice, prompt)
                                : callGenerate(key, m, voice, prompt);
                    } catch (ApiException e) {
                        last = e;
                        act.log("   ✗ " + shorten(e.getMessage()));
                        if (e.code == 401 || e.code == 403 || e.getMessage().contains("API key")) {
                            throw new Exception("مفتاح API غير صحيح. تحقّق منه في الإعدادات.");
                        }
                        if (e.code == 404) break;                 // النموذج غير متاح
                        if (e.code == 429) {                       // انتهى رصيد هذا النموذج
                            act.log("   (انتهى الرصيد لهذا النموذج، ننتقل لغيره)");
                            break;
                        }
                        Thread.sleep(3000L * attempt);
                    } catch (Exception e) {
                        last = e;
                        act.log("   ✗ " + shorten(String.valueOf(e.getMessage())));
                        Thread.sleep(3000L * attempt);
                    }
                }
            }
        }
        throw new Exception("فشلت كل المحاولات: " + (last == null ? "" : shorten(last.getMessage())));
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

    private byte[] callInteractions(String key, String model, String voice, String prompt) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("input", prompt);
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
            throw new ApiException(code, "Error " + code + ": " + msg);
        }
        return new JSONObject(resp);
    }

    /** يبحث في الرد عن كل أجزاء الصوت (base64) ويجمعها */
    private byte[] extractAudio(JSONObject resp) throws Exception {
        List<String> found = new ArrayList<>();
        findAudio(resp, found);
        if (found.isEmpty()) throw new Exception("لم يرجع Gemini أي صوت.");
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
        vx.setDataSource(act, video, null);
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
        ContentResolver cr = act.getContentResolver();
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
