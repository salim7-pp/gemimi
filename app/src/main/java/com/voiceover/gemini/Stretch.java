package com.voiceover.gemini;

/**
 * تغيير سرعة الكلام دون تغيير طبقة الصوت (خوارزمية WSOLA).
 * speed > 1 يجعل الكلام أسرع وأقصر، speed < 1 أبطأ وأطول.
 */
final class Stretch {

    private Stretch() {
    }

    static short[] apply(short[] in, int sampleRate, double speed) {
        if (in.length == 0 || Math.abs(speed - 1.0) < 0.005) return in;

        final int n = Math.max(256, (int) (sampleRate * 0.032)) & ~1;   // إطار ~32ms
        final int hs = n / 2;                                            // خطوة الإخراج
        final int delta = (int) (sampleRate * 0.009);                    // مجال البحث ~9ms
        final double ha = hs * speed;                                    // خطوة الإدخال

        float[] x = new float[in.length + n + 2 * delta];
        for (int i = 0; i < in.length; i++) x[delta + i] = in[i];        // حشو بصمت على الطرفين

        float[] win = new float[n];
        for (int i = 0; i < n; i++) win[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));

        int outLen = (int) Math.round(in.length / speed);
        float[] out = new float[outLen + n];
        float[] norm = new float[outLen + n];

        int prev = delta;                                                // بداية الإطار السابق في x
        int frames = (int) Math.ceil((double) outLen / hs) + 1;
        for (int k = 0; k < frames; k++) {
            int ideal = delta + (int) Math.round(k * ha);
            int best = ideal;
            if (k > 0) {
                // نبحث عن الإزاحة التي تكمل الإطار السابق بأكثر سلاسة
                int natural = prev + hs;
                double bestScore = -Double.MAX_VALUE;
                for (int off = -delta; off <= delta; off += 2) {
                    int c = ideal + off;
                    if (c < 0 || c + hs >= x.length || natural + hs >= x.length) continue;
                    double score = 0;
                    for (int i = 0; i < hs; i += 2) score += x[natural + i] * x[c + i];
                    if (score > bestScore) {
                        bestScore = score;
                        best = c;
                    }
                }
            }
            if (best + n > x.length) break;
            int o = k * hs;
            if (o >= out.length) break;
            for (int i = 0; i < n && o + i < out.length; i++) {
                out[o + i] += x[best + i] * win[i];
                norm[o + i] += win[i];
            }
            prev = best;
        }

        short[] res = new short[outLen];
        for (int i = 0; i < outLen; i++) {
            float v = norm[i] > 1e-3f ? out[i] / norm[i] : 0f;
            res[i] = (short) Math.max(-32768, Math.min(32767, Math.round(v)));
        }
        return res;
    }
}
