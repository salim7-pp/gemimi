package com.voiceover.gemini;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {

    private static final int PICK_VIDEO = 1;
    private static final int PICK_TEXT = 2;

    private WebView web;
    private Uri videoUri;
    private String videoName;
    private Uri resultVideo, resultAudio;
    private volatile boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0F172A"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        handleShare(getIntent());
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

    void log(String msg) {
        js("onLog(" + JSONObject.quote(msg) + ")");
    }

    void progress(int p) {
        js("onProgress(" + p + ")");
    }

    /** status: active | daily | temp | bad | ok */
    void keyStatus(int ui, String status, String model) {
        js("onKeyStatus(" + ui + "," + JSONObject.quote(status) + "," + JSONObject.quote(model) + ")");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        if (requestCode == PICK_VIDEO) {
            setVideo(u);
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
            log("لا يوجد تطبيق لفتح الملف");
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
            open(resultVideo, "video/mp4", false);
        }

        @JavascriptInterface
        public void openAudio() {
            open(resultAudio, "audio/mp4", false);
        }

        @JavascriptInterface
        public void shareVideo() {
            open(resultVideo, "video/mp4", true);
        }

        @JavascriptInterface
        public void shareAudio() {
            open(resultAudio, "audio/mp4", true);
        }

        @JavascriptInterface
        public void start(String json) {
            if (busy) return;
            busy = true;
            runOnUiThread(() -> getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            new Thread(() -> {
                try {
                    JSONObject o = new JSONObject(json);
                    Engine.Result r = new Engine(MainActivity.this).run(
                            o.getJSONArray("keys"),
                            o.getString("model"),
                            o.getString("voice"),
                            o.getString("style"),
                            o.getInt("chunk"),
                            o.getString("text"),
                            videoUri,
                            videoName);
                    resultAudio = r.audio;
                    resultVideo = r.video;
                    JSONObject done = new JSONObject();
                    done.put("audio", r.audioPath);
                    done.put("video", r.videoPath == null ? JSONObject.NULL : r.videoPath);
                    js("onDone(" + done + ")");
                } catch (Exception e) {
                    String m = e.getMessage() == null ? e.toString() : e.getMessage();
                    log("✗ " + m);
                    js("onError(" + JSONObject.quote(m) + ")");
                } finally {
                    busy = false;
                    runOnUiThread(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
                }
            }).start();
        }
    }
}
