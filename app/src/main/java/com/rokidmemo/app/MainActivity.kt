package com.rokidmemo.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var brain: Brain
    private lateinit var glasses: GlassesBridge
    private lateinit var models: ModelManager
    private lateinit var db: MemoryDb

    private lateinit var statusText: TextView
    private lateinit var connectBtn: Button
    private lateinit var recordBtn: Button
    private lateinit var modelBtn: Button
    private lateinit var liveText: TextView
    private lateinit var answerText: TextView
    private lateinit var summaryText: TextView
    private lateinit var logText: TextView
    private lateinit var questionInput: EditText

    private var downloading = false
    private var lastSummary: Pair<String, String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        brain = Brain(this)
        glasses = GlassesBridge.get(this)
        models = ModelManager(this)
        db = MemoryDb.get(this)

        setContentView(buildUi())

        glasses.onLog = { MemoHub.log(it) }
        glasses.onStateChanged = { refreshStatus() }

        askPermissions()
        observe()
        refreshStatus()
        if (!brain.llm.configured) MemoHub.log("설정에서 Groq API 키를 입력하면 요약·질문·힌트가 켜져요")
    }

    @Deprecated("Hi Rokid 권한 결과는 onActivityResult로 온다")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == GlassesBridge.AUTH_REQUEST_CODE) glasses.handleAuthResult(resultCode, data)
    }

    // ------------------------------------------------------------ 동작

    private fun onConnectClicked() {
        if (glasses.linkConnected) glasses.disconnect() else glasses.requestAuth(this)
    }

    private fun onRecordClicked() {
        if (MemoHub.recording.value) { MemoService.stop(this); return }
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) { askPermissions(); return }
        if (!models.ready) { MemoHub.log("먼저 '음성인식 모델 받기'를 눌러 주세요"); return }
        MemoService.start(this)
    }

    private fun onDownloadClicked() {
        if (downloading || models.ready) return
        downloading = true
        refreshStatus()
        lifecycleScope.launch {
            try {
                models.download { name, got, total ->
                    val pct = if (total > 0) " ${got * 100 / total}%" else ""
                    runOnUiThread { modelBtn.text = "받는 중: ${name.take(12)}…$pct (${got / 1_000_000}MB)" }
                }
                MemoHub.log("음성인식 모델 준비 완료")
            } catch (e: Exception) {
                MemoHub.log("모델 다운로드 실패: ${e.message}")
            } finally {
                downloading = false
                refreshStatus()
            }
        }
    }

    private fun onAskClicked() {
        val q = questionInput.text.toString().trim()
        if (q.isEmpty()) return
        questionInput.setText("")
        answerText.text = "Q. $q\nA. 찾는 중…"
        lifecycleScope.launch {
            glasses.show("🔎 $q", "기억을 찾는 중…", 0)
            val a = try { brain.answer(q) } catch (e: Exception) { "오류: ${e.message}" }
            MemoHub.setAnswer("Q. $q\nA. $a")
            glasses.show("💬 답", a, 25_000)
        }
    }

    private fun onSummaryClicked(daysAgo: Int) {
        val day = MemoryDb.daysAgo(daysAgo)
        summaryText.text = "$day 요약 만드는 중… (기록이 많으면 1~2분 걸려요)"
        lifecycleScope.launch {
            try {
                val json = brain.summarizeDay(day)
                lastSummary = day to json.toString()
                summaryText.text = Brain.prettySummary(day, json.toString())
            } catch (e: Exception) {
                val saved = withContext(Dispatchers.IO) { db.getSummary(day) }
                summaryText.text = if (saved != null) {
                    lastSummary = day to saved.json
                    "(저장된 요약)\n" + Brain.prettySummary(day, saved.json) + "\n\n새로 만들기 실패: ${e.message}"
                } else "요약 실패: ${e.message}"
            }
        }
    }

    private fun onSummaryToHud() {
        val saved = lastSummary
            ?: db.getSummary(MemoryDb.today())?.let { it.day to it.json }
            ?: db.getSummary(MemoryDb.daysAgo(1))?.let { it.day to it.json }
        if (saved == null) {
            MemoHub.log("저장된 요약이 없어요 — '오늘' 버튼으로 먼저 요약을 만들어 주세요")
            glasses.show("📅 요약 없음", "앱에서 '오늘' 버튼으로 요약을 먼저 만들어 주세요", 8_000)
            return
        }
        val (day, json) = saved
        val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        val todos = o.optJSONArray("todos")
        val body = StringBuilder()
        if (todos != null) for (i in 0 until minOf(4, todos.length())) body.append("• ").append(todos.optString(i)).append('\n')
        glasses.show("📅 $day  ${o.optString("headline").take(30)}", body.toString().ifBlank { "할 일 없음" }, 30_000)
    }

    private fun onDeleteAllClicked() {
        AlertDialog.Builder(this)
            .setTitle("모든 기록 삭제")
            .setMessage("받아쓴 문장, 메모, 요약, 질문 기록이 모두 지워지고 되돌릴 수 없어요. 삭제할까요?")
            .setPositiveButton("삭제") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) { db.deleteAll(); MemoHub.log("모든 기록을 삭제했어요") }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ------------------------------------------------------------ 상태 표시

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { MemoHub.recording.collect { refreshStatus() } }
                launch {
                    MemoHub.partial.collect { p ->
                        val recent = MemoHub.recent.value.takeLast(8).joinToString("\n")
                        liveText.text = if (p.isBlank()) recent.ifBlank { "(아직 받아쓴 문장이 없어요)" } else "$recent\n… $p"
                    }
                }
                launch {
                    MemoHub.recent.collect { r ->
                        liveText.text = r.takeLast(8).joinToString("\n").ifBlank { "(아직 받아쓴 문장이 없어요)" }
                    }
                }
                launch { MemoHub.answer.collect { if (it.isNotBlank()) answerText.text = it } }
                launch { MemoHub.log.collect { logText.text = it.takeLast(15).reversed().joinToString("\n") } }
            }
        }
    }

    private fun refreshStatus() = runOnUiThread {
        val g = when {
            glasses.sessionRunning && glasses.linkConnected -> "HUD 표시 중" + if (glasses.battery >= 0) " (배터리 ${glasses.battery}%)" else ""
            glasses.linkConnected -> "연결됨" + if (glasses.battery >= 0) " (배터리 ${glasses.battery}%)" else ""
            else -> "연결 안 됨"
        }
        val rec = if (MemoHub.recording.value) "● 기록 중" else "꺼짐"
        val m = when { models.ready -> "준비됨"; downloading -> "받는 중"; else -> "없음" }
        val ai = if (brain.llm.configured) "${brain.prefs.model}" else "API 키 없음"
        statusText.text = "👓 안경: $g\n🎙 상시 기록: $rec\n🧠 음성인식 모델: $m\n🤖 AI: $ai"
        connectBtn.text = if (glasses.linkConnected) "안경 연결 끊기" else "안경 연결"
        recordBtn.text = if (MemoHub.recording.value) "기록 중지" else "기록 시작"
        modelBtn.visibility = if (models.ready) View.GONE else View.VISIBLE
        if (!downloading) modelBtn.text = "음성인식 모델 받기 (약 160MB, Wi-Fi 권장)"
    }

    // ------------------------------------------------------------ 권한

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) {
            need += Manifest.permission.BLUETOOTH_SCAN
            need += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filterNot { hasPerm(it) }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
    }

    // ------------------------------------------------------------ 화면 구성

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }

        root.addView(TextView(this).apply {
            text = "Rokid Memo"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "대화를 받아써 기억하고, 안경에 요약·답·힌트를 띄워요"
            alpha = 0.7f
        })

        statusText = TextView(this).apply { setPadding(0, dp(12), 0, dp(8)); textSize = 15f }
        root.addView(statusText)

        modelBtn = button("음성인식 모델 받기") { onDownloadClicked() }
        root.addView(modelBtn)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        connectBtn = button("안경 연결") { onConnectClicked() }
        root.addView(button("안경 표시 테스트") { glasses.test() })
        recordBtn = button("기록 시작") { onRecordClicked() }
        row.addView(connectBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(recordBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        root.addView(header("실시간 받아쓰기"))
        liveText = TextView(this).apply { textSize = 14f }
        root.addView(liveText)

        root.addView(header("기억에 질문하기"))
        root.addView(TextView(this).apply {
            text = "기록 중에 \"${brain.prefs.wakeWord}, 어제 김부장이 뭐라고 했지?\"처럼 말해도 돼요"
            alpha = 0.7f; textSize = 13f
        })
        questionInput = EditText(this).apply { hint = "예: 지난주에 약속한 거 뭐 있었지?" }
        root.addView(questionInput)
        root.addView(button("묻기") { onAskClicked() })
        answerText = TextView(this).apply { textSize = 15f; setPadding(0, dp(6), 0, 0) }
        root.addView(answerText)

        root.addView(header("하루 요약·자동 분류"))
        val srow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        srow.addView(button("오늘") { onSummaryClicked(0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        srow.addView(button("어제") { onSummaryClicked(1) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        srow.addView(button("안경에 보기") { onSummaryToHud() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(srow)
        summaryText = TextView(this).apply { textSize = 14f; setTextIsSelectable(true) }
        root.addView(summaryText)

        root.addView(header("설정"))
        root.addView(buildSettings())

        root.addView(header("로그"))
        logText = TextView(this).apply { textSize = 12f; typeface = Typeface.MONOSPACE; alpha = 0.8f }
        root.addView(logText)

        root.addView(button("모든 기록 삭제") { onDeleteAllClicked() }.apply { alpha = 0.7f })

        return ScrollView(this).apply { addView(root) }
    }

    private fun buildSettings(): View {
        val p = brain.prefs
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun field(label: String, value: String, secret: Boolean = false, number: Boolean = false): EditText {
            box.addView(TextView(this).apply { text = label; textSize = 13f; alpha = 0.8f; setPadding(0, dp(8), 0, 0) })
            return EditText(this).apply {
                setText(value); isSingleLine = true
                inputType = when {
                    secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    number -> InputType.TYPE_CLASS_NUMBER
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
            }.also { box.addView(it) }
        }
        val key = field("API 키 (Groq 무료 키)", p.apiKey, secret = true)
        box.addView(TextView(this).apply {
            text = "→ console.groq.com/keys 에서 무료로 발급 (카드 불필요)"
            setTextColor(0xFF2E7D32.toInt()); textSize = 13f
            setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://console.groq.com/keys"))) }
        })
        val url = field("API 주소 (OpenAI 호환)", p.baseUrl)
        val model = field("모델", p.model)
        val wake = field("호출어", p.wakeWord)
        val interval = field("대화 힌트 간격(초)", p.hintIntervalSec.toString(), number = true)
        val hints = SwitchCompat(this).apply { text = "대화 중 맥락 힌트 띄우기"; isChecked = p.hintsEnabled }
        box.addView(hints)
        box.addView(button("설정 저장") {
            p.apiKey = key.text.toString()
            p.baseUrl = url.text.toString().ifBlank { Prefs.DEFAULT_BASE_URL }
            p.model = model.text.toString().ifBlank { Prefs.DEFAULT_MODEL }
            p.wakeWord = wake.text.toString().ifBlank { "메모야" }
            p.hintIntervalSec = interval.text.toString().toIntOrNull() ?: 180
            p.hintsEnabled = hints.isChecked
            MemoHub.log("설정을 저장했어요")
            refreshStatus()
        })
        return box
    }

    private fun header(t: String) = TextView(this).apply {
        text = t
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(20), 0, dp(6))
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
