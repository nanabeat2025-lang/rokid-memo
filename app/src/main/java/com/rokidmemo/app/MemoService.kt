package com.rokidmemo.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 상시 기록 서비스 (Memo+의 "Moments").
 * 휴대폰 마이크 → 오프라인 한국어 음성인식 → 기억 저장소.
 * 받아쓴 문장에 호출어(기본 "메모야")가 있으면 질문으로 처리하고, 주기적으로 대화 힌트와 중간 요약을 만든다.
 */
class MemoService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var brain: Brain
    private lateinit var db: MemoryDb
    private lateinit var glasses: GlassesBridge

    @Volatile private var running = false
    private var audioThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** 호출어만 말했을 때, 다음 문장을 질문으로 받기 위한 마감 시각 */
    @Volatile private var awaitQuestionUntil = 0L
    private var lastHintTs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        brain = Brain(this)
        db = MemoryDb.get(this)
        glasses = GlassesBridge.get(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopRecording(); stopSelf(); return START_NOT_STICKY }
            else -> startRecording()
        }
        return START_STICKY
    }

    @SuppressLint("WakelockTimeout")
    private fun startRecording() {
        if (running) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            MemoHub.log("마이크 권한이 없어요"); stopSelf(); return
        }
        val models = ModelManager(this)
        if (!models.ready) { MemoHub.log("음성인식 모델을 먼저 내려받아 주세요"); stopSelf(); return }

        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification(), type)

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RokidMemo:rec").apply { acquire() }

        running = true
        MemoHub.setRecording(true)
        MemoHub.log("기록 시작")
        audioThread = Thread({ audioLoop(models) }, "memo-audio").also { it.start() }
        startBackgroundJobs()
    }

    private fun stopRecording() {
        if (!running) return
        running = false
        audioThread?.join(3000)
        audioThread = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        MemoHub.setRecording(false)
        MemoHub.setPartial("")
        glasses.setStatus("")
        MemoHub.log("기록 중지")
    }

    override fun onDestroy() {
        stopRecording()
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 오디오 → 음성인식

    @SuppressLint("MissingPermission")
    private fun audioLoop(models: ModelManager) {
        val engine = try {
            AsrEngine(models, onPartial = { MemoHub.setPartial(it) }, onFinal = { onSentence(it) })
        } catch (t: Throwable) {
            MemoHub.log("음성인식 초기화 실패: ${t.message}")
            running = false; MemoHub.setRecording(false)
            return
        }
        val rate = AsrEngine.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate * 2))
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            MemoHub.log("마이크를 열 수 없어요 (다른 앱이 사용 중일 수 있어요)")
            engine.release(); running = false; MemoHub.setRecording(false)
            return
        }
        val buf = ShortArray(rate / 10) // 100ms
        val f = FloatArray(buf.size)
        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                for (i in 0 until n) f[i] = buf[i] / 32768f
                engine.accept(if (n == f.size) f else f.copyOf(n))
            }
            engine.flush()
        } catch (t: Throwable) {
            MemoHub.log("녹음 오류: ${t.message}")
        } finally {
            runCatching { rec.stop() }
            rec.release()
            engine.release()
        }
    }

    // ------------------------------------------------------------ 문장 처리

    private fun onSentence(text: String) {
        val now = System.currentTimeMillis()
        db.addUtterance(now, text)
        MemoHub.addFinal("${MemoryDb.timeOf(now)}  $text")

        val wake = wakeRegex()
        val m = wake?.find(text)
        when {
            m != null -> {
                MemoHub.log("호출어 감지: $text")
                val q = text.substring(m.range.last + 1).trim().trimStart(',', '.', '?', '!').trim()
                if (q.length >= 2) ask(q)
                else {
                    awaitQuestionUntil = now + 10_000
                    glasses.show("듣고 있어요…", "질문을 말해 주세요", 10_000)
                }
            }
            now < awaitQuestionUntil -> { awaitQuestionUntil = 0; ask(text) }
        }
    }

    /** "메모야" → 글자 사이 띄어쓰기를 허용하는 정규식 */
    private fun wakeRegex(): Regex? {
        val w = brain.prefs.wakeWord.replace(" ", "")
        if (w.isEmpty()) return null
        // 음성인식이 자주 헷갈리는 글자(메/매, 야/아)는 둘 다 받아준다
        val alt = mapOf('메' to "[메매]", '매' to "[메매]", '야' to "[야아]", '아' to "[아야]")
        return Regex(w.map { alt[it] ?: Regex.escape(it.toString()) }.joinToString("\\s*"))
    }

    private fun ask(q: String) {
        scope.launch {
            glasses.show("🔎 $q", "기억을 찾는 중…", 0)
            MemoHub.log("질문: $q")
            val a = try { brain.answer(q) } catch (e: Exception) { "오류: ${e.message}" }
            MemoHub.log("답: ${a.take(60)}")
            MemoHub.setAnswer("Q. $q\nA. $a")
            glasses.show("💬 답", a, 25_000)
        }
    }

    // ------------------------------------------------------------ 주기 작업

    private fun startBackgroundJobs() {
        // HUD 상태줄: 녹음 중임을 항상 표시
        scope.launch {
            while (isActive && running) {
                glasses.setStatus("● REC  ${MemoryDb.timeOf(System.currentTimeMillis())}")
                delay(30_000)
            }
        }
        // 대화 힌트
        scope.launch {
            lastHintTs = System.currentTimeMillis()
            while (isActive && running) {
                delay(15_000)
                val p = brain.prefs
                if (!p.hintsEnabled || !brain.llm.configured) continue
                val now = System.currentTimeMillis()
                if (now - lastHintTs < p.hintIntervalSec * 1000L) continue
                if (db.countUtterances(lastHintTs, now) < 3) continue
                val since = maxOf(lastHintTs, now - 4 * 60_000L)
                lastHintTs = now
                try {
                    brain.hint(since)?.let {
                        MemoHub.log("힌트: $it")
                        glasses.show("💡", it, 12_000)
                    }
                } catch (e: Exception) { MemoHub.log("힌트 실패: ${e.message}") }
            }
        }
        // 중간 요약(Moments)
        scope.launch {
            while (isActive && running) {
                delay(60_000)
                try {
                    val n = brain.flushNotes(force = false)
                    if (n > 0) MemoHub.log("메모 $n 개 정리")
                } catch (e: Exception) { MemoHub.log("메모 정리 실패: ${e.message}") }
            }
        }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, MemoService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, App.CHANNEL_REC)
            .setSmallIcon(R.drawable.ic_memo)
            .setContentTitle("Rokid Memo 기록 중")
            .setContentText("대화를 받아쓰고 있어요. 호출어: ${brain.prefs.wakeWord}")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "중지", stop)
            .build()
    }

    companion object {
        const val ACTION_START = "com.rokidmemo.START"
        const val ACTION_STOP = "com.rokidmemo.STOP"
        private const val NOTIF_ID = 42

        fun start(ctx: Context) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, MemoService::class.java).setAction(ACTION_START))

        fun stop(ctx: Context) = ctx.startService(
            Intent(ctx, MemoService::class.java).setAction(ACTION_STOP))
    }
}
