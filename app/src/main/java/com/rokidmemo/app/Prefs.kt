package com.rokidmemo.app

import android.content.Context

/** 앱 설정. API 키는 이 휴대폰 안에만 저장된다. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("rokid_memo", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    /** OpenAI 호환 엔드포인트. 기본값은 Groq 무료 등급. */
    var baseUrl: String
        get() = sp.getString("base_url", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(v) = sp.edit().putString("base_url", v.trim().trimEnd('/')).apply()

    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) = sp.edit().putString("model", v.trim()).apply()

    /** 이 말로 시작하면 질문으로 처리한다. */
    var wakeWord: String
        get() = sp.getString("wake_word", "메모야") ?: "메모야"
        set(v) = sp.edit().putString("wake_word", v.trim()).apply()

    var hintsEnabled: Boolean
        get() = sp.getBoolean("hints", true)
        set(v) = sp.edit().putBoolean("hints", v).apply()

    /** 대화 힌트 최소 간격(초). Groq 무료 한도를 아끼려고 기본 3분. */
    var hintIntervalSec: Int
        get() = sp.getInt("hint_interval", 180)
        set(v) = sp.edit().putInt("hint_interval", v.coerceIn(30, 3600)).apply()

    companion object {
        const val DEFAULT_BASE_URL = "https://api.groq.com/openai/v1"
        const val DEFAULT_MODEL = "openai/gpt-oss-120b"
    }
}
