package com.onyu.mangalens;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/** 화면 이미지를 AI에 보내 말풍선 위치 + 번역을 받아오는 부분. */
public final class Translator {

    public static final class Item {
        public float y0, x0, y1, x1;   // 0~1000 정규화 좌표
        public String text, tr;
    }

    private Translator() {}

    static String buildPrompt(boolean sfx, String memo) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are an expert manga/comic translator. This is a screenshot of a phone screen showing a comic.\n");
        sb.append("Find every piece of Japanese (or other non-Korean) text inside the comic artwork: speech bubbles, thought bubbles, narration boxes, captions, signs, handwritten notes. Translate it into natural Korean.\n");
        if (sfx) sb.append("Also include sound effects / onomatopoeia drawn in the art, translated as natural Korean onomatopoeia.\n");
        else sb.append("Skip sound effects / onomatopoeia drawn as part of the art.\n");
        sb.append("Ignore the phone's status bar, browser UI, website menus, buttons, ads, page numbers and watermarks.\n");
        if (memo != null && !memo.trim().isEmpty()) {
            sb.append("Reader's notes about this work (character names, tone, terms) — follow them:\n").append(memo.trim()).append("\n");
        }
        sb.append("Rules:\n");
        sb.append("- One entry per bubble or text block. Merge all lines of the same bubble into one entry.\n");
        sb.append("- \"box_2d\" is [ymin, xmin, ymax, xmax] as integers normalized to 0-1000 relative to the whole screenshot. It must cover the area where the text sits (for bubbles, the inside of the bubble).\n");
        sb.append("- Translate naturally, not word-for-word. Keep each character's speech style consistent (반말/존댓말, personality).\n");
        sb.append("- Skip text that is already Korean.\n");
        sb.append("- If a bubble is cut off at the top or bottom edge of the screen so its text is unreadable, skip it.\n");
        sb.append("Output ONLY a JSON array, no markdown, no commentary:\n");
        sb.append("[{\"box_2d\":[ymin,xmin,ymax,xmax],\"text\":\"original text\",\"tr\":\"translation\"}]\n");
        sb.append("If there is no such text, output [].");
        return sb.toString();
    }

    public static List<Item> translate(SharedPreferences p, Bitmap bmp) throws Exception {
        String key = Prefs.key(p);
        if (key == null || key.trim().isEmpty()) throw new Exception("API 키가 없어요. 앱에서 키를 입력해 주세요.");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, bos);
        String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        String prompt = buildPrompt(p.getBoolean(Prefs.SFX, false), p.getString(Prefs.MEMO, ""));
        String text;
        if (Prefs.isClaude(p)) {
            text = callClaude(key.trim(), Prefs.model(p), b64, prompt);
        } else {
            try {
                text = callGemini(key.trim(), Prefs.model(p), b64, prompt);
            } catch (Exception e) {
                // 모델 이름이 없어졌거나 막힌 경우: 내 키로 쓸 수 있는 최신 Flash 모델을 찾아 저장하고 다시 시도
                String m = String.valueOf(e.getMessage()).toLowerCase();
                if (!m.contains("model")) throw e;
                String picked = pickGeminiModel(key.trim(), Prefs.model(p));
                if (picked == null) throw e;
                p.edit().putString(Prefs.GEMINI_MODEL, picked).apply();
                text = callGemini(key.trim(), picked, b64, prompt);
            }
        }
        return parse(text);
    }

    private static String callGemini(String key, String model, String b64, String prompt) throws Exception {
        JSONObject inline = new JSONObject().put("mime_type", "image/jpeg").put("data", b64);
        JSONArray parts = new JSONArray()
                .put(new JSONObject().put("inline_data", inline))
                .put(new JSONObject().put("text", prompt));
        JSONObject body = new JSONObject()
                .put("contents", new JSONArray().put(new JSONObject().put("role", "user").put("parts", parts)))
                .put("generationConfig", new JSONObject().put("responseMimeType", "application/json"));
        Map<String, String> h = new LinkedHashMap<>();
        // 키를 주소 뒤에 붙이는 방식 (새 형식 AQ. 키도 이 방식으로 확인됨)
        String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                + URLEncoder.encode(model, "UTF-8") + ":generateContent?key=" + URLEncoder.encode(key, "UTF-8");
        JSONObject res = new JSONObject(post(url, h, body.toString(), "Gemini"));
        JSONArray cands = res.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) return "[]";
        JSONArray ps = cands.getJSONObject(0).optJSONObject("content") == null ? null
                : cands.getJSONObject(0).getJSONObject("content").optJSONArray("parts");
        StringBuilder sb = new StringBuilder();
        if (ps != null) for (int i = 0; i < ps.length(); i++) sb.append(ps.getJSONObject(i).optString("text", ""));
        return sb.toString();
    }

    /** 키로 쓸 수 있는 모델 목록에서 가장 새로운 일반 Flash 모델을 고름. */
    static String pickGeminiModel(String key, String failed) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(
                "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000&key="
                        + URLEncoder.encode(key, "UTF-8")).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        int code = con.getResponseCode();
        String resp = readAll(code >= 400 ? con.getErrorStream() : con.getInputStream());
        con.disconnect();
        if (code >= 400) return null;
        JSONArray models = new JSONObject(resp).optJSONArray("models");
        if (models == null) return null;
        String best = null;
        String bestKey = "";
        for (int i = 0; i < models.length(); i++) {
            JSONObject mo = models.getJSONObject(i);
            String name = mo.optString("name", "").replace("models/", "");
            String n = name.toLowerCase();
            JSONArray methods = mo.optJSONArray("supportedGenerationMethods");
            if (methods == null || !methods.toString().contains("generateContent")) continue;
            if (!n.startsWith("gemini") || !n.contains("flash")) continue;
            if (n.matches(".*(lite|tts|image|live|audio|embedding|robotics|exp|preview|thinking).*")) continue;
            if (name.equals(failed)) continue;
            String k = versionKey(n);
            if (best == null || k.compareTo(bestKey) > 0) { best = name; bestKey = k; }
        }
        return best;
    }

    // "gemini-3.8-flash" → 비교용 문자열 (버전이 클수록 큼)
    private static String versionKey(String n) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("gemini-(\\d+)(?:\\.(\\d+))?").matcher(n);
        if (!m.find()) return "000000";
        int major = Integer.parseInt(m.group(1));
        int minor = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        // 숫자 접미사(-001 등)가 없는 기본 이름을 약간 우선
        int plain = n.matches(".*-\\d{3}$") ? 0 : 1;
        return String.format(java.util.Locale.ROOT, "%03d%03d%d", major, minor, plain);
    }

    private static String callClaude(String key, String model, String b64, String prompt) throws Exception {
        JSONObject src = new JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", b64);
        JSONArray content = new JSONArray()
                .put(new JSONObject().put("type", "image").put("source", src))
                .put(new JSONObject().put("type", "text").put("text", prompt));
        JSONObject body = new JSONObject()
                .put("model", model)
                .put("max_tokens", 4096)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", content)));
        Map<String, String> h = new LinkedHashMap<>();
        h.put("x-api-key", key);
        h.put("anthropic-version", "2023-06-01");
        JSONObject res = new JSONObject(post("https://api.anthropic.com/v1/messages", h, body.toString(), "Claude"));
        JSONArray arr = res.optJSONArray("content");
        StringBuilder sb = new StringBuilder();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.getJSONObject(i);
            if ("text".equals(c.optString("type"))) sb.append(c.optString("text", ""));
        }
        return sb.toString();
    }

    private static String post(String url, Map<String, String> headers, String body, String who) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(90000);
        con.setRequestMethod("POST");
        con.setDoOutput(true);
        con.setRequestProperty("Content-Type", "application/json");
        for (Map.Entry<String, String> e : headers.entrySet()) con.setRequestProperty(e.getKey(), e.getValue());
        try (OutputStream os = con.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = con.getResponseCode();
        InputStream is = code >= 400 ? con.getErrorStream() : con.getInputStream();
        String resp = readAll(is);
        con.disconnect();
        if (code >= 400) {
            String msg = resp;
            try {
                JSONObject err = new JSONObject(resp).optJSONObject("error");
                if (err != null) msg = err.optString("message", resp);
            } catch (Exception ignored) {}
            if (msg.length() > 200) msg = msg.substring(0, 200);
            throw new Exception(who + " 오류 (" + code + "): " + msg);
        }
        return resp;
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    static List<Item> parse(String text) {
        List<Item> out = new ArrayList<>();
        if (text == null) return out;
        String t = text.replace("```json", "").replace("```", "").trim();
        int a = t.indexOf('['), b = t.lastIndexOf(']');
        if (a < 0 || b <= a) return out;
        JSONArray arr;
        try { arr = new JSONArray(t.substring(a, b + 1)); } catch (Exception e) { return out; }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            JSONArray box = o.optJSONArray("box_2d");
            String tr = o.optString("tr", o.optString("translation", ""));
            if (box == null || box.length() != 4 || tr.isEmpty()) continue;
            float y0 = (float) box.optDouble(0, -1), x0 = (float) box.optDouble(1, -1);
            float y1 = (float) box.optDouble(2, -1), x1 = (float) box.optDouble(3, -1);
            if (y0 < 0 || x0 < 0 || y1 < 0 || x1 < 0) continue;
            Item it = new Item();
            it.y0 = clamp(Math.min(y0, y1)); it.y1 = clamp(Math.max(y0, y1));
            it.x0 = clamp(Math.min(x0, x1)); it.x1 = clamp(Math.max(x0, x1));
            it.text = o.optString("text", "");
            it.tr = tr;
            out.add(it);
        }
        return out;
    }

    private static float clamp(float v) { return Math.max(0, Math.min(1000, v)); }
}
