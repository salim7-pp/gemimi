package com.voiceover.gemini;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * يجمع المشاهد في دفعات (طلب واحد لكل دفعة)، ثم بعد توليد الصوت:
 * يقطع صوت الدفعة عند الوقفات بين المشاهد، ويضع كل مشهد في وقته داخل الفيديو.
 */
final class Timeline {

    static final double MAX_SPEED = 1.30;   // أقصى تسريع مقبول للكلام
    static final double MIN_SPEED = 0.92;   // أقصى إبطاء (أكثر منه يبدو غير طبيعي، نترك صمتًا بدلًا منه)
    static final double GAP = 0.3;          // صمت بين الدفعات عند عدم المطابقة

    private Timeline() {
    }

    static final class Scene {
        final String text;
        final double sec;      // مدة المشهد في الفيديو كما في السكريبت (0 = غير معروفة)

        Scene(String text, double sec) {
            this.text = text;
            this.sec = sec;
        }
    }

    static final class Part {
        final String text;
        final double sec;
        final int scene;

        Part(String text, double sec, int scene) {
            this.text = text;
            this.sec = sec;
            this.scene = scene;
        }
    }

    static final class Group {
        final List<Part> parts = new ArrayList<>();

        int chars() {
            int n = 0;
            for (Part p : parts) n += p.text.length() + 2;
            return n;
        }

        double sec() {
            double s = 0;
            for (Part p : parts) s += p.sec;
            return s;
        }

        /** الأجزاء مفصولة بسطر فارغ: النموذج يضع وقفة واضحة بين المشاهد */
        String text() {
            StringBuilder b = new StringBuilder();
            for (Part p : parts) {
                if (b.length() > 0) b.append("\n\n");
                b.append(p.text);
            }
            return b.toString();
        }

        String label() {
            int a = parts.get(0).scene + 1, z = parts.get(parts.size() - 1).scene + 1;
            return a == z ? "المشهد " + a : "المشاهد " + a + "–" + z;
        }
    }

    /** يجمع المشاهد المتتالية في دفعات لا تتجاوز maxChars */
    static List<Group> group(List<Scene> scenes, int maxChars) {
        List<Group> out = new ArrayList<>();
        Group cur = null;
        for (int i = 0; i < scenes.size(); i++) {
            Scene s = scenes.get(i);
            List<String> pieces = s.text.length() > maxChars ? Engine.split(s.text, maxChars) : List.of(s.text);
            int total = Math.max(1, s.text.length());
            for (String p : pieces) {
                if (cur != null && !cur.parts.isEmpty() && cur.chars() + p.length() > maxChars) {
                    out.add(cur);
                    cur = null;
                }
                if (cur == null) cur = new Group();
                cur.parts.add(new Part(p, s.sec * p.length() / total, i));
            }
        }
        if (cur != null && !cur.parts.isEmpty()) out.add(cur);
        return out;
    }

    // ------------------------------------------------------------------ القطع عند الوقفات
    /**
     * يقسم صوت دفعة إلى أجزاء بعدد مشاهدها: عند كل حد متوقَّع (بنسبة عدد الحروف)
     * نبحث في الجوار عن أهدأ نقطة (الوقفة بين مشهدين) ونقطع فيها.
     */
    static List<short[]> splitAtPauses(short[] a, int sr, List<Part> parts) {
        List<short[]> out = new ArrayList<>();
        if (parts.size() == 1) {
            out.add(trimSilence(a, sr));
            return out;
        }
        int[] cuts = findCuts(a, sr, parts);
        int prev = 0;
        for (int c : cuts) {
            out.add(trimSilence(java.util.Arrays.copyOfRange(a, prev, c), sr));
            prev = c;
        }
        out.add(trimSilence(java.util.Arrays.copyOfRange(a, prev, a.length), sr));
        return out;
    }

    /** مواقع القطع (بالعينات) بين المشاهد: منتصف أطول صمت قرب الموقع المتوقع */
    static int[] findCuts(short[] a, int sr, List<Part> parts) {
        int n = parts.size();
        int fr = sr / 50;                                     // إطارات 20ms
        int frames = Math.max(1, a.length / fr);
        double[] e = new double[frames];
        for (int f = 0; f < frames; f++) {
            double s = 0;
            for (int i = f * fr; i < Math.min(a.length, (f + 1) * fr); i++) s += (double) a[i] * a[i];
            e[f] = s / fr;
        }
        // عتبة الصمت: نسبة صغيرة من مستوى الكلام المعتاد
        double[] sorted = e.clone();
        java.util.Arrays.sort(sorted);
        double voiced = sorted[(int) (sorted.length * 0.8)];
        double thr = Math.max(voiced * 0.02, 250.0 * 250.0);

        // فترات الصمت (≥100ms): [بداية، نهاية) بالإطارات
        List<int[]> runs = new ArrayList<>();
        int rs = -1;
        for (int f = 0; f <= frames; f++) {
            boolean quiet = f < frames && e[f] < thr;
            if (quiet && rs < 0) rs = f;
            if (!quiet && rs >= 0) {
                if (f - rs >= 5) runs.add(new int[]{rs, f});
                rs = -1;
            }
        }

        double[] chars = new double[n];
        for (int k = 0; k < n; k++) chars[k] = Math.max(1, parts.get(k).text.length());
        int[] cuts = new int[n - 1];
        int prev = 0;                                          // بالإطارات
        for (int k = 0; k < n - 1; k++) {
            // الموقع المتوقع يُحسب من آخر قطع، فلا تتراكم الأخطاء
            double rest = 0;
            for (int j = k; j < n; j++) rest += chars[j];
            double sceneLen = (frames - prev) * chars[k] / rest;
            int expected = prev + (int) Math.round(sceneLen);
            double search = Math.max(75, sceneLen * 0.45);     // ≥1.5 ثانية
            int minF = prev + 15, maxF = frames - 15;

            int best = -1;
            double bestScore = 0;
            for (int[] r : runs) {
                int center = (r[0] + r[1]) / 2;
                if (center < minF || center > maxF) continue;
                double d = (center - expected) / (search * 0.6);
                if (Math.abs(center - expected) > search) continue;
                // الأطول أفضل (وقفة بين مشهدين أطول من وقفة بين جملتين)، والأقرب أفضل
                double score = (r[1] - r[0]) * Math.exp(-d * d);
                if (score > bestScore) {
                    bestScore = score;
                    best = center;
                }
            }
            if (best < 0) {                                    // لا صمت واضح: أهدأ إطار في الجوار
                best = Math.max(minF, Math.min(maxF, expected));
                double low = Double.MAX_VALUE;
                for (int f = Math.max(minF, expected - (int) search); f <= Math.min(maxF, expected + (int) search); f++) {
                    if (e[f] < low) {
                        low = e[f];
                        best = f;
                    }
                }
            }
            cuts[k] = Math.min(a.length, best * fr + fr / 2);
            prev = best;
        }
        return cuts;
    }

    /** يحذف الصمت الزائد في بداية ونهاية المقطع (يبقي 60ms) */
    static short[] trimSilence(short[] a, int sr) {
        int thr = 400, keep = sr * 6 / 100;
        int s = 0, e = a.length;
        while (s < e && Math.abs(a[s]) < thr) s++;
        while (e > s && Math.abs(a[e - 1]) < thr) e--;
        s = Math.max(0, s - keep);
        e = Math.min(a.length, e + keep);
        return s == 0 && e == a.length ? a : java.util.Arrays.copyOfRange(a, s, e);
    }

    // ------------------------------------------------------------------ الوضع على الخط الزمني
    private static final class Unit {
        final short[] pcm;
        final double sec;
        final String label;

        Unit(short[] pcm, double sec, String label) {
            this.pcm = pcm;
            this.sec = sec;
            this.label = label;
        }
    }

    /**
     * يضع الصوت على خط زمني بطول الفيديو.
     * videoSec <= 0: لا مطابقة، تُلصق الدفعات متتالية كما هي.
     */
    static short[] place(List<short[]> audio, List<Group> groups, int sr, double videoSec, Consumer<String> log) {
        return place(audio, groups, sr, videoSec, log, true);
    }

    /** trim=false: لا نحذف الصمت في بداية الملف (ملف المستخدم قد يبدأ بمقدمة صامتة مقصودة) */
    static short[] place(List<short[]> audio, List<Group> groups, int sr, double videoSec, Consumer<String> log,
                         boolean trim) {
        if (videoSec <= 0) {
            int gap = (int) (GAP * sr), len = 0;
            for (short[] a : audio) len += a.length + gap;
            short[] out = new short[len];
            int pos = 0;
            for (short[] a : audio) {
                System.arraycopy(a, 0, out, pos, a.length);
                pos += a.length + gap;
            }
            return out;
        }

        boolean secsKnown = true;
        for (Group g : groups) for (Part p : g.parts) if (p.sec <= 0) secsKnown = false;

        // الوحدات: كل مشهد وحده (إن عُرفت مدده)، وإلا كل دفعة كاملة
        List<Unit> units = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            Group g = groups.get(i);
            if (secsKnown && g.parts.size() > 1) {
                List<short[]> pieces = splitAtPauses(audio.get(i), sr, g.parts);
                for (int k = 0; k < pieces.size(); k++) {
                    Part p = g.parts.get(k);
                    units.add(new Unit(pieces.get(k), p.sec, "المشهد " + (p.scene + 1)));
                }
            } else {
                units.add(new Unit(trim ? trimSilence(audio.get(i), sr) : audio.get(i), g.sec(),
                        groups.size() == 1 && !secsKnown ? "الصوت كاملًا" : g.label()));
            }
        }

        int n = units.size();
        double naturalSum = 0, secSum = 0;
        for (Unit u : units) {
            naturalSum += u.pcm.length / (double) sr;
            secSum += u.sec;
        }
        double[] window = new double[n];
        for (int i = 0; i < n; i++) {
            Unit u = units.get(i);
            window[i] = secsKnown ? u.sec * videoSec / secSum : (u.pcm.length / (double) sr) * videoSec / naturalSum;
        }
        log.accept(String.format(Locale.US, "⏱️ الفيديو %s — الصوت %s — %s",
                mmss(videoSec), mmss(naturalSum),
                secsKnown ? "كل مشهد يوضع في وقته" : "مطابقة الطول الكلي (لا توجد مدد مشاهد في السكريبت)"));

        List<short[]> placed = new ArrayList<>();
        int[] starts = new int[n];
        double windowStart = 0;
        int prevEnd = 0, late = 0;
        for (int i = 0; i < n; i++) {
            Unit u = units.get(i);
            double natural = u.pcm.length / (double) sr;
            double breath = Math.min(0.35, window[i] * 0.06);   // نَفَس قصير قبل المشهد التالي
            double target = Math.max(0.4, window[i] - breath);
            double speed = natural / target;
            double used = Math.max(MIN_SPEED, Math.min(MAX_SPEED, speed));
            short[] a = stretchLong(u.pcm, sr, used);
            int want = (int) Math.round(windowStart * sr);
            int start = Math.max(want, prevEnd);
            double delay = (start - want) / (double) sr;
            if (delay > 0.5) late++;
            starts[i] = start;
            placed.add(a);
            prevEnd = start + a.length;
            log.accept(String.format(Locale.US, "   %s @%s: %.1fث → %.1fث (×%.2f)%s", u.label, mmss(windowStart),
                    natural, a.length / (double) sr, used,
                    delay > 0.5 ? String.format(Locale.US, " ⚠️ متأخر %.1fث", delay) : ""));
            windowStart += window[i];
        }

        int len = Math.max((int) Math.round(videoSec * sr), prevEnd);
        double over = (prevEnd - videoSec * sr) / sr;
        if (over > 0.2) {
            log.accept(String.format(Locale.US,
                    "⚠️ التعليق أطول من الفيديو بـ %.1f ثانية حتى بعد التسريع — ستبقى آخر صورة حتى ينتهي الكلام. اختصر النص قليلًا لتطابق تام.", over));
        } else if (late > 0) {
            log.accept("✓ الصوت بطول الفيديو (" + late + " مشهد تأخر قليلًا لأن نصه أطول من مدته)");
        } else {
            log.accept(secsKnown ? "✓ الصوت مطابق للفيديو، كل مشهد في وقته" : "✓ طول الصوت يساوي مدة الفيديو");
        }
        short[] out = new short[len];
        for (int i = 0; i < n; i++) {
            short[] a = placed.get(i);
            System.arraycopy(a, 0, out, starts[i], Math.min(a.length, len - starts[i]));
        }
        return out;
    }

    /** المقاطع الطويلة تُعالج على قطع ~30 ثانية (مقطوعة عند الوقفات) حتى لا تنفد ذاكرة الهاتف */
    static short[] stretchLong(short[] a, int sr, double speed) {
        if (Math.abs(speed - 1.0) < 0.005) return a;
        if (a.length <= 40 * sr) return Stretch.apply(a, sr, speed);
        int n = (int) Math.ceil(a.length / (30.0 * sr));
        List<Part> equal = new ArrayList<>();
        for (int i = 0; i < n; i++) equal.add(new Part("x".repeat(100), 0, i));
        int[] cuts = findCuts(a, sr, equal);
        List<short[]> outs = new ArrayList<>();
        int prev = 0, total = 0;
        for (int k = 0; k <= cuts.length; k++) {
            int end = k < cuts.length ? cuts[k] : a.length;
            if (end <= prev) continue;
            short[] o = Stretch.apply(java.util.Arrays.copyOfRange(a, prev, end), sr, speed);
            outs.add(o);
            total += o.length;
            prev = end;
        }
        short[] res = new short[total];
        int pos = 0;
        for (short[] o : outs) {
            System.arraycopy(o, 0, res, pos, o.length);
            pos += o.length;
        }
        return res;
    }

    static String mmss(double s) {
        int t = (int) Math.round(s);
        return String.format(Locale.US, "%d:%02d", t / 60, t % 60);
    }
}
