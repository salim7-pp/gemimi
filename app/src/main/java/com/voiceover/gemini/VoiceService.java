package com.voiceover.gemini;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONObject;

/** يعمل في الخلفية مع إشعار ظاهر، فلا يوقفه النظام عند الخروج من التطبيق أو إطفاء الشاشة */
public class VoiceService extends Service {

    static final String EXTRA_JSON = "json";
    static final String EXTRA_VIDEO_NAME = "videoName";
    static final String EXTRA_AUDIO = "audio";
    private static final String CHANNEL_RUN = "run";
    private static final String CHANNEL_DONE = "done";
    private static final int ID_RUN = 1;
    private static final int ID_DONE = 2;

    private PowerManager.WakeLock wake;
    private NotificationManager nm;
    private int lastShown = -1;
    private String stage = "جارٍ التحضير…";

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_RUN, "أثناء العمل",
                NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_DONE, "عند الانتهاء",
                NotificationManager.IMPORTANCE_DEFAULT));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || Job.running) return START_NOT_STICKY;
        final String json = intent.getStringExtra(EXTRA_JSON);
        final Uri video = intent.getData();
        final String videoName = intent.getStringExtra(EXTRA_VIDEO_NAME);
        final String audioStr = intent.getStringExtra(EXTRA_AUDIO);
        final Uri audio = audioStr == null ? null : Uri.parse(audioStr);

        startForeground(ID_RUN, runNotification(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        nm.cancel(ID_DONE);
        PowerManager pm = getSystemService(PowerManager.class);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GeminiVoiceover:run");
        wake.acquire(3 * 60 * 60 * 1000L);   // حد أقصى 3 ساعات

        Job.begin();
        new Thread(() -> {
            try {
                JSONObject o = new JSONObject(json);
                Engine engine = new Engine(this, new Engine.Callbacks() {
                    @Override
                    public void log(String msg) {
                        Job.log(msg);
                        if (msg.startsWith("[")) {          // «[2/4] توليد الصوت…»
                            stage = msg.trim();
                            showProgress(Job.progress, true);
                        } else if (msg.startsWith("دمج") || msg.startsWith("تحويل")) {
                            stage = msg.trim();
                            showProgress(Job.progress, true);
                        }
                    }

                    @Override
                    public void progress(int p) {
                        Job.progress(p);
                        showProgress(p, false);
                    }

                    @Override
                    public void keyStatus(int ui, String key, String status, String model) {
                        KeyPrefs.update(VoiceService.this, key, status, model);
                        Job.key(ui, status, model);
                    }
                });
                Engine.Result r = engine.run(
                        o.getJSONArray("keys"),
                        o.getString("model"),
                        o.getString("voice"),
                        o.getString("style"),
                        o.getInt("chunk"),
                        o.optJSONArray("scenes"),
                        o.getString("text"),
                        o.optBoolean("fit", true),
                        video,
                        videoName,
                        audio);
                Job.done(r);
                finish(audio != null ? "✓ تم ضبط الصوت مع الفيديو" : "✓ تم التعليق الصوتي",
                        r.videoPath != null ? "الفيديو جاهز: " + r.videoPath : "الصوت جاهز: " + r.audioPath);
            } catch (Throwable e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                Job.log("✗ " + m);
                Job.fail(m);
                finish("✗ لم يكتمل التعليق الصوتي", m);
            }
        }).start();
        return START_NOT_STICKY;
    }

    private PendingIntent openApp() {
        Intent i = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification runNotification(int p) {
        return new Notification.Builder(this, CHANNEL_RUN)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("🎙️ جارٍ التعليق الصوتي — " + p + "%")
                .setContentText(stage)
                .setProgress(100, p, p == 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp())
                .build();
    }

    private synchronized void showProgress(int p, boolean force) {
        if (!force && p == lastShown) return;
        lastShown = p;
        nm.notify(ID_RUN, runNotification(p));
    }

    private void finish(String title, String text) {
        Notification n = new Notification.Builder(this, CHANNEL_DONE)
                .setSmallIcon(title.startsWith("✓") ? android.R.drawable.stat_sys_download_done
                        : android.R.drawable.stat_notify_error)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build();
        stopForeground(STOP_FOREGROUND_REMOVE);
        nm.notify(ID_DONE, n);
        if (wake != null && wake.isHeld()) wake.release();
        stopSelf();
    }
}
