package com.voiceover.gemini;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

/** حالة العمل الجاري — تبقى في الذاكرة حتى لو أُغلقت الواجهة، وتُعرض عند فتحها من جديد */
final class Job {

    interface Listener {
        void onLog(String msg);

        void onProgress(int p);

        void onKey(int ui, String status, String model);

        void onDone(Engine.Result r);

        void onError(String msg);
    }

    static volatile boolean running = false;
    static volatile boolean started = false;   // بدأ عمل واحد على الأقل منذ فتح التطبيق
    static final List<String> logs = new ArrayList<>();
    static volatile int progress = 0;
    static volatile Engine.Result result;
    static volatile String error;
    private static Listener listener;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private Job() {
    }

    static synchronized void attach(Listener l) {
        listener = l;
    }

    static synchronized void detach(Listener l) {
        if (listener == l) listener = null;
    }

    private static void post(java.util.function.Consumer<Listener> f) {
        main.post(() -> {
            Listener l;
            synchronized (Job.class) {
                l = listener;
            }
            if (l != null) f.accept(l);
        });
    }

    static void begin() {
        synchronized (logs) {
            logs.clear();
        }
        progress = 0;
        result = null;
        error = null;
        started = true;
        running = true;
    }

    static void log(String m) {
        synchronized (logs) {
            logs.add(m);
            if (logs.size() > 400) logs.remove(0);
        }
        post(l -> l.onLog(m));
    }

    static void progress(int p) {
        progress = p;
        post(l -> l.onProgress(p));
    }

    static void key(int ui, String status, String model) {
        post(l -> l.onKey(ui, status, model));
    }

    static void done(Engine.Result r) {
        result = r;
        running = false;
        post(l -> l.onDone(r));
    }

    static void fail(String m) {
        error = m;
        running = false;
        post(l -> l.onError(m));
    }

    static String logText() {
        synchronized (logs) {
            return String.join("\n", logs);
        }
    }
}
