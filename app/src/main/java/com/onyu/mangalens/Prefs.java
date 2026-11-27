package com.onyu.mangalens;

import android.content.Context;
import android.content.SharedPreferences;

/** 설정 저장소. */
public final class Prefs {
    public static final String PROVIDER = "provider";        // "gemini" | "claude"
    public static final String GEMINI_KEY = "geminiKey";
    public static final String GEMINI_MODEL = "geminiModel";
    public static final String CLAUDE_KEY = "claudeKey";
    public static final String CLAUDE_MODEL = "claudeModel";
    public static final String MEMO = "memo";
    public static final String SFX = "sfx";
    public static final String MODE = "mode";            // "panel" | "overlay"

    public static final String DEF_GEMINI_MODEL = "gemini-flash-latest";
    public static final String DEF_CLAUDE_MODEL = "claude-sonnet-5-5";

    private Prefs() {}

    public static SharedPreferences get(Context c) {
        return c.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    public static boolean isClaude(SharedPreferences p) {
        return "claude".equals(p.getString(PROVIDER, "gemini"));
    }

    public static String key(SharedPreferences p) {
        return isClaude(p) ? p.getString(CLAUDE_KEY, "") : p.getString(GEMINI_KEY, "");
    }

    public static String model(SharedPreferences p) {
        String m = isClaude(p) ? p.getString(CLAUDE_MODEL, "") : p.getString(GEMINI_MODEL, "");
        if (m == null || m.trim().isEmpty()) return isClaude(p) ? DEF_CLAUDE_MODEL : DEF_GEMINI_MODEL;
        return m.trim();
    }
}
