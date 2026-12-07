package com.rokidmemo.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Memo+ 기능의 두뇌.
 *  - Moments     : 받아쓴 문장을 약 2,500자마다 중간 요약(note)으로 정리
 *  - 하루 요약   : 그날의 note를 모아 할 일·일정·아이디어·사람·일기로 분류
 *  - 기억 질문   : 키워드로 기록을 찾아 근거 기반으로 답변
 *  - 맥락 힌트   : 최근 대화를 보고 도움이 될 한 줄을 HUD에 제안
 */
class Brain(ctx: Context) {
    private val app = ctx.applicationContext
    val prefs = Prefs(app)
    private val db = MemoryDb.get(app)
    val llm = LlmClient(prefs)

    // ------------------------------------------------------------ Moments

    /**
     * 아직 정리되지 않은 문장을 note로 묶는다.
     * force=false 면 2,500자 이상 쌓였거나, 300자 이상이면서 가장 오래된 문장이 30분 지났을 때만 처리한다.
     * 반환: 새로 만든 note 수
     */
    suspend fun flushNotes(force: Boolean): Int {
        if (!llm.configured) return 0
        var made = 0
        while (true) {
            val pending = db.unnotedUtterances(400)
            if (pending.isEmpty()) return made
            val total = pending.sumOf { it.text.length }
            val oldestAge = System.currentTimeMillis() - pending.first().ts
            val ready = total >= CHUNK_CHARS || force ||
                (total >= 300 && oldestAge > 30 * 60_000L)
            if (!ready) return made

            val chunk = ArrayList<Utterance>()
            var len = 0
            for (u in pending) {
                if (len > 0 && len + u.text.length > CHUNK_CHARS) break
                chunk += u; len += u.text.length
            }
            // 같은 날짜끼리만 묶는다
            val day = MemoryDb.dayOf(chunk.first().ts)
            val sameDay = chunk.takeWhile { MemoryDb.dayOf(it.ts) == day }

            val transcript = sameDay.joinToString("\n") { "[${MemoryDb.timeOf(it.ts)}] ${it.text}" }
            val note = llm.chat(NOTE_SYSTEM, "다음은 음성 인식으로 받아쓴 대화 기록입니다.\n\n$transcript", 900)
            db.addNote(sameDay.first().ts, sameDay.last().ts, note)
            db.markNoted(sameDay.last().id)
            made++
        }
    }

    // ------------------------------------------------------------ 하루 요약

    suspend fun summarizeDay(day: String): JSONObject {
        val (from, to) = MemoryDb.dayRange(day) ?: throw LlmException("날짜 형식 오류: $day")
        if (day == MemoryDb.today()) flushNotes(force = true)
        val notes = db.notesBetween(from, to)
        if (notes.isEmpty()) throw LlmException("$day 에는 정리할 기록이 없어요")

        val joined = fitNotes(notes, 5000)
        val raw = llm.chat(DAY_SYSTEM, "날짜: $day\n\n그날의 메모:\n$joined", 2000)
        val json = LlmClient.extractJson(raw) ?: JSONObject().put("headline", raw.take(120))
        db.putSummary(day, json.toString())
        return json
    }

    // ------------------------------------------------------------ 기억 질문

    suspend fun answer(question: String): String {
        // 1) 검색 키워드와 기간 뽑기
        val today = MemoryDb.today()
        val planRaw = llm.chat(PLAN_SYSTEM, "오늘 날짜: $today\n질문: $question", 400)
        val plan = LlmClient.extractJson(planRaw) ?: JSONObject()
        val keywords = plan.optJSONArray("keywords").toStrings()
            .map { it.trim() }.filter { it.length >= 1 }.take(6)
        val fromDay = plan.optString("from", "").takeIf { MemoryDb.parseDay(it) != null } ?: MemoryDb.daysAgo(30)
        val toDay = plan.optString("to", "").takeIf { MemoryDb.parseDay(it) != null } ?: today
        val fromTs = MemoryDb.dayRange(fromDay)!!.first
        val toTs = MemoryDb.dayRange(toDay)!!.second

        // 2) 근거 모으기 (무료 등급 분당 토큰 한도 때문에 약 3,500자로 제한)
        val sb = StringBuilder()
        db.summariesBetween(fromDay, toDay).takeLast(5).forEach {
            sb.append("■ ${it.day} 하루 요약: ").append(compactSummary(it.json)).append('\n')
        }
        db.searchNotes(keywords, fromTs, toTs, 8).forEach {
            sb.append("■ ${MemoryDb.dayOf(it.tsFrom)} ${MemoryDb.timeOf(it.tsFrom)} 메모: ${it.text}\n")
        }
        db.searchUtterances(keywords, fromTs, toTs, 40).forEach {
            sb.append("- ${MemoryDb.dayOf(it.ts)} ${MemoryDb.timeOf(it.ts)} \"${it.text}\"\n")
        }
        if (sb.isEmpty()) {
            // 키워드로 못 찾으면 최근 기록이라도 본다
            db.lastUtterances(30).forEach {
                sb.append("- ${MemoryDb.dayOf(it.ts)} ${MemoryDb.timeOf(it.ts)} \"${it.text}\"\n")
            }
        }
        val evidence = if (sb.length > 3500) sb.substring(sb.length - 3500) else sb.toString()

        // 3) 답변
        val a = llm.chat(ANSWER_SYSTEM, "질문: $question\n\n기록:\n$evidence", 900)
        db.addQa(question, a)
        return a
    }

    // ------------------------------------------------------------ 맥락 힌트

    /** 도움이 될 한 줄 힌트. 할 말이 없으면 null. */
    suspend fun hint(sinceTs: Long): String? {
        val recent = db.recentUtterances(sinceTs, 80)
        if (recent.size < 3) return null
        var text = recent.joinToString("\n") { it.text }
        if (text.length > 1800) text = text.takeLast(1800)
        val out = llm.chat(HINT_SYSTEM, text, 500).trim()
        if (out.isEmpty() || out.contains("없음") && out.length < 8) return null
        return out.lines().first().take(80)
    }

    // ------------------------------------------------------------ 도우미

    private fun fitNotes(notes: List<Note>, maxChars: Int): String {
        val lines = notes.map { "[${MemoryDb.timeOf(it.tsFrom)}~${MemoryDb.timeOf(it.tsTo)}] ${it.text}" }
        val total = lines.sumOf { it.length }
        if (total <= maxChars) return lines.joinToString("\n")
        // 너무 길면 각 메모를 같은 비율로 자른다
        val ratio = maxChars.toDouble() / total
        return lines.joinToString("\n") { it.take((it.length * ratio).toInt().coerceAtLeast(40)) }
    }

    private fun JSONArray?.toStrings(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optString(it, null) }
    }

    companion object {
        const val CHUNK_CHARS = 2500

        fun compactSummary(json: String): String {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return json.take(300)
            val sb = StringBuilder(o.optString("headline"))
            fun list(key: String, label: String) {
                val a = o.optJSONArray(key) ?: return
                if (a.length() == 0) return
                sb.append(" / ").append(label).append(": ")
                sb.append((0 until a.length()).joinToString(", ") { a.optString(it) })
            }
            list("todos", "할 일"); list("schedule", "일정"); list("ideas", "아이디어"); list("people", "사람")
            return sb.toString()
        }

        /** 앱 화면에 보여줄 하루 요약 */
        fun prettySummary(day: String, json: String): String {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return json
            val sb = StringBuilder("📅 $day\n").append(o.optString("headline")).append("\n")
            fun section(key: String, label: String) {
                val a = o.optJSONArray(key) ?: return
                if (a.length() == 0) return
                sb.append("\n").append(label).append("\n")
                for (i in 0 until a.length()) sb.append("  • ").append(a.optString(i)).append("\n")
            }
            section("todos", "✅ 할 일"); section("schedule", "🗓 일정")
            section("ideas", "💡 아이디어"); section("people", "👥 사람")
            o.optString("diary").takeIf { it.isNotBlank() }?.let { sb.append("\n📝 일기\n").append(it).append("\n") }
            return sb.toString()
        }

        private const val NOTE_SYSTEM =
            "당신은 사용자의 하루를 기록하는 비서입니다. 음성 인식 기록에는 오타와 잘린 문장이 있으니 문맥으로 바로잡아 이해하세요. " +
            "기록을 한국어 글머리표 메모로 요약하세요. 누가 무엇을 말했는지, 약속·할 일·마감·날짜·숫자·이름·장소·결정 사항을 빠짐없이 남기고 " +
            "잡담은 줄이세요. 600자 이내. 메모만 출력하세요."

        private const val DAY_SYSTEM =
            "당신은 사용자의 하루를 정리하는 비서입니다. 메모를 읽고 아래 JSON 하나만 출력하세요. 설명이나 코드블록 표시는 쓰지 마세요.\n" +
            "{\"headline\":\"하루를 한 문장으로\",\"todos\":[\"할 일(마감이 있으면 함께)\"],\"schedule\":[\"날짜·시간과 약속\"]," +
            "\"ideas\":[\"떠오른 생각·아이디어\"],\"people\":[\"만난 사람: 관련 내용\"],\"diary\":\"3~5문장의 일기\"}\n" +
            "해당 내용이 없으면 빈 배열로 두세요. 모든 값은 한국어."

        private const val PLAN_SYSTEM =
            "사용자가 자기 대화 기록에 질문합니다. 기록을 검색할 키워드와 기간을 JSON 하나로만 출력하세요.\n" +
            "{\"keywords\":[\"조사를 뺀 짧은 핵심어 2~6개(동의어 포함)\"],\"from\":\"YYYY-MM-DD 또는 빈 문자열\",\"to\":\"YYYY-MM-DD 또는 빈 문자열\"}\n" +
            "'어제', '지난주' 같은 표현은 오늘 날짜를 기준으로 계산하세요. 기간을 알 수 없으면 빈 문자열."

        private const val ANSWER_SYSTEM =
            "당신은 사용자의 기억을 돕는 비서입니다. 아래 기록만 근거로 질문에 답하세요. 기록은 음성 인식 결과라 오타가 있을 수 있습니다. " +
            "답은 스마트 안경 화면에 표시되므로 한국어 2~3문장, 120자 이내로 핵심만 쓰세요. 언제 한 말인지 알면 날짜·시간을 함께 쓰세요. " +
            "기록에서 찾을 수 없으면 '기록에서 찾지 못했어요'라고만 답하세요."

        private const val HINT_SYSTEM =
            "당신은 대화 중인 사용자의 스마트 안경에 조용히 도움말을 띄우는 비서입니다. 아래는 방금 오간 대화(음성 인식, 오타 있음)입니다. " +
            "지금 사용자에게 실제로 도움이 될 정보가 있으면 한국어 한 줄(50자 이내)로만 쓰세요. 예: 언급된 용어의 짧은 뜻, 잊기 쉬운 약속·숫자 확인, 빠진 질문. " +
            "뻔하거나 확신이 없으면 정확히 '없음'이라고만 쓰세요."
    }
}
