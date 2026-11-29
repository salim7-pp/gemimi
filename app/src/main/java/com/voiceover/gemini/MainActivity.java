package com.voiceover.gemini;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.content.ContentValues;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity implements Job.Listener {

    private static final int PICK_VIDEO = 1;
    private static final int PICK_TEXT = 2;
    private static final int PICK_BACKUP = 3;
    private static final int PICK_AUDIO = 4;
    private Uri audioUri;
    private String audioName;

    private WebView web;
    private Uri videoUri;
    private String videoName;
    private boolean pageReady = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0F172A"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                pageReady = true;
                replay();
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        handleShare(getIntent());
        Job.attach(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Job.attach(this);
        if (pageReady) replay();
    }

    @Override
    protected void onDestroy() {
        Job.detach(this);
        super.onDestroy();
    }

    /** عند فتح التطبيق أثناء العمل أو بعده: نعرض السجل والتقدم والنتيجة */
    private void replay() {
        if (!Job.started) return;
        try {
            JSONObject st = new JSONObject();
            st.put("log", Job.logText());
            st.put("progress", Job.progress);
            st.put("running", Job.running);
            if (Job.result != null) st.put("result", resultJson(Job.result));
            if (Job.error != null) st.put("error", Job.error);
            js("onState(" + st + ")");
        } catch (Exception ignored) {
        }
    }

    private static JSONObject resultJson(Engine.Result r) throws Exception {
        JSONObject done = new JSONObject();
        done.put("audio", r.audioPath);
        done.put("video", r.videoPath == null ? JSONObject.NULL : r.videoPath);
        return done;
    }

    // ---- أحداث العمل الجاري في الخلفية
    @Override
    public void onLog(String msg) {
        js("onLog(" + JSONObject.quote(msg) + ")");
    }

    @Override
    public void onProgress(int p) {
        js("onProgress(" + p + ")");
    }

    @Override
    public void onKey(int ui, String status, String model) {
        js("onKeyStatus(" + ui + "," + JSONObject.quote(status) + "," + JSONObject.quote(model) + ")");
    }

    @Override
    public void onDone(Engine.Result r) {
        try {
            js("onDone(" + resultJson(r) + ")");
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onError(String m) {
        js("onError(" + JSONObject.quote(m) + ")");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleShare(intent);
    }

    /** فيديو تمت مشاركته من المعرض إلى التطبيق */
    private void handleShare(Intent intent) {
        if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) {
                setVideo(u);
            }
        }
    }

    private void setVideo(Uri u) {
        videoUri = u;
        videoName = displayName(u);
        // ننتظر قليلًا حتى تجهز الصفحة
        web.postDelayed(() -> js("onVideoPicked(" + JSONObject.quote(videoName) + ")"), 400);
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) return n;
            }
        } catch (Exception ignored) {
        }
        return "video.mp4";
    }

    void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        if (requestCode == PICK_VIDEO) {
            setVideo(u);
        } else if (requestCode == PICK_AUDIO) {
            audioUri = u;
            audioName = displayName(u);
            js("onAudioPicked(" + JSONObject.quote(audioName) + ")");
        } else if (requestCode == PICK_BACKUP) {
            try (InputStream in = getContentResolver().openInputStream(u)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                js("onBackupLoaded(" + JSONObject.quote(decode(bo.toByteArray())) + ")");
            } catch (Exception e) {
                js("alert(" + JSONObject.quote("تعذّر قراءة النسخة الاحتياطية: " + e.getMessage()) + ")");
            }
        } else if (requestCode == PICK_TEXT) {
            try (InputStream in = getContentResolver().openInputStream(u)) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                js("onTextLoaded(" + JSONObject.quote(decode(bo.toByteArray())) + ")");
            } catch (Exception e) {
                js("onError(" + JSONObject.quote("تعذّر قراءة الملف: " + e.getMessage()) + ")");
            }
        }
    }

    /** يقرأ النص سواء كان UTF-8 أو ترميز ويندوز العربي */
    private static String decode(byte[] raw) {
        String t = new String(raw, StandardCharsets.UTF_8);
        if (t.indexOf('�') >= 0) {
            try {
                t = new String(raw, Charset.forName("windows-1256"));
            } catch (Exception ignored) {
            }
        }
        if (t.startsWith("﻿")) t = t.substring(1);
        return t;
    }

    private void open(Uri u, String mime, boolean share) {
        if (u == null) return;
        Intent i;
        if (share) {
            i = new Intent(Intent.ACTION_SEND);
            i.setType(mime);
            i.putExtra(Intent.EXTRA_STREAM, u);
            i = Intent.createChooser(i, "مشاركة");
        } else {
            i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, mime);
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (Exception e) {
            onLog("لا يوجد تطبيق لفتح الملف");
        }
    }

    // ------------------------------------------------------------------ الجسر مع الواجهة
    public class Bridge {

        @JavascriptInterface
        public void pickVideo() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("video/*");
            startActivityForResult(i, PICK_VIDEO);
        }

        @JavascriptInterface
        public void clearVideo() {
            videoUri = null;
            videoName = null;
        }

        /** نسخة احتياطية من المفاتيح في مجلد التنزيلات (تبقى حتى لو حُذف التطبيق) */
        @JavascriptInterface
        public String backupKeys(String json) {
            String name = "Gemini_keys_backup.json";
            String folder = Environment.DIRECTORY_DOWNLOADS + "/GeminiVoiceover";
            SharedPreferences sp = getSharedPreferences("settings", Context.MODE_PRIVATE);
            byte[] data = json.getBytes(StandardCharsets.UTF_8);
            String saved = sp.getString("backupUri", null);
            if (saved != null) {                       // نكتب فوق نفس الملف
                try (java.io.OutputStream os = getContentResolver().openOutputStream(Uri.parse(saved), "wt")) {
                    os.write(data);
                    return "Download/GeminiVoiceover/" + name;
                } catch (Exception ignored) {
                }
            }
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return "";
                try (java.io.OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                    os.write(data);
                }
                sp.edit().putString("backupUri", uri.toString()).apply();
                return "Download/GeminiVoiceover/" + name;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void pickAudio() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("audio/*");
            startActivityForResult(i, PICK_AUDIO);
        }

        @JavascriptInterface
        public void clearAudio() {
            audioUri = null;
            audioName = null;
        }

        @JavascriptInterface
        public void pickBackup() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, PICK_BACKUP);
        }

        @JavascriptInterface
        public void pickText() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("text/*");
            startActivityForResult(i, PICK_TEXT);
        }

        @JavascriptInterface
        public String loadSettings() {
            return getSharedPreferences("settings", Context.MODE_PRIVATE).getString("json", "{}");
        }

        @JavascriptInterface
        public void saveSettings(String json) {
            SharedPreferences.Editor e = getSharedPreferences("settings", Context.MODE_PRIVATE).edit();
            e.putString("json", json).apply();
        }

        @JavascriptInterface
        public void openVideo() {
            open(Job.result == null ? null : Job.result.video, "video/mp4", false);
        }

        @JavascriptInterface
        public void openAudio() {
            open(Job.result == null ? null : Job.result.audio, "audio/mp4", false);
        }

        @JavascriptInterface
        public void shareVideo() {
            open(Job.result == null ? null : Job.result.video, "video/mp4", true);
        }

        @JavascriptInterface
        public void shareAudio() {
            open(Job.result == null ? null : Job.result.audio, "audio/mp4", true);
        }

        @JavascriptInterface
        public void start(String json) {
            if (Job.running) return;
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
            }
            Intent i = new Intent(MainActivity.this, VoiceService.class);
            i.putExtra(VoiceService.EXTRA_JSON, json);
            ClipData clip = null;
            if (videoUri != null) {
                i.setData(videoUri);
                i.putExtra(VoiceService.EXTRA_VIDEO_NAME, videoName);
                clip = ClipData.newRawUri("video", videoUri);
            }
            if (audioUri != null) {                    // وضع الملف الصوتي الجاهز
                i.putExtra(VoiceService.EXTRA_AUDIO, audioUri.toString());
                if (clip == null) clip = ClipData.newRawUri("audio", audioUri);
                else clip.addItem(new ClipData.Item(audioUri));
            }
            if (clip != null) {
                i.setClipData(clip);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            startForegroundService(i);
        }

        @JavascriptInterface
        public boolean isRunning() {
            return Job.running;
        }

        /** هل النظام يقيّد التطبيق لتوفير البطارية؟ */
        @JavascriptInterface
        public boolean batteryRestricted() {
            PowerManager pm = getSystemService(PowerManager.class);
            return !pm.isIgnoringBatteryOptimizations(getPackageName());
        }

        @JavascriptInterface
        public void openBatterySettings() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }
}
