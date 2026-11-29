package com.voiceover.gemini;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.ZoneId;

/** يحفظ حالة كل مفتاح (العدّاد، النفاد، الصلاحية) مباشرة — حتى لو كانت الواجهة مغلقة */
final class KeyPrefs {

    private KeyPrefs() {
    }

    /** رصيد Google اليومي يتجدد عند منتصف الليل بتوقيت كاليفورنيا */
    static String quotaDay() {
        return LocalDate.now(ZoneId.of("America/Los_Angeles")).toString();
    }

    static synchronized void update(Context ctx, String key, String status, String model) {
        if (!status.equals("success") && !status.equals("fail") && !status.equals("daily")
                && !status.equals("temp") && !status.equals("bad")) return;
        SharedPreferences p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        try {
            JSONObject s = new JSONObject(p.getString("json", "{}"));
            JSONArray keys = s.optJSONArray("keys");
            if (keys == null) return;
            String day = quotaDay();
            for (int i = 0; i < keys.length(); i++) {
                JSONObject k = keys.getJSONObject(i);
                if (!key.equals(k.optString("key", "").trim())) continue;

                JSONObject st = k.optJSONObject("stats");
                if (st == null || !day.equals(st.optString("day"))) {
                    st = new JSONObject().put("day", day).put("ok", 0).put("fail", 0).put("rej", 0);
                    k.put("stats", st);
                }
                switch (status) {
                    case "success":
                        st.put("ok", st.optInt("ok") + 1);
                        break;
                    case "fail":
                        st.put("fail", st.optInt("fail") + 1);
                        break;
                    case "daily":
                        JSONObject d = k.optJSONObject("daily");
                        if (d == null) {
                            d = new JSONObject();
                            k.put("daily", d);
                        }
                        d.put(model, day);
                        st.put("rej", st.optInt("rej") + 1);
                        break;
                    case "bad":
                        k.put("bad", true);
                        st.put("rej", st.optInt("rej") + 1);
                        break;
                    default: // temp
                        st.put("rej", st.optInt("rej") + 1);
                }
                break;
            }
            p.edit().putString("json", s.toString()).commit();
        } catch (Exception ignored) {
        }
    }
}
