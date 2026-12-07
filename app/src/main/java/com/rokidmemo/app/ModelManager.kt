package com.rokidmemo.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * 한국어 음성인식 모델(sherpa-onnx, Zipformer 스트리밍, int8)을 처음 한 번 내려받는다.
 * 모델: kangkyu/icefall-asr-ko-streaming-zipformer-174m (Apache-2.0, KsponSpeech+AIHub 6,500시간)
 * 크기가 커서 APK에 넣지 않고 Wi-Fi에서 내려받게 했다.
 */
class ModelManager(ctx: Context) {
    val dir = File(ctx.filesDir, "asr-ko")

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    val encoder get() = File(dir, ENCODER)
    val decoder get() = File(dir, DECODER)
    val joiner get() = File(dir, JOINER)
    val tokens get() = File(dir, TOKENS)

    val ready: Boolean
        get() = FILES.all { File(dir, it).let { f -> f.exists() && f.length() > 0 } }

    /** progress(파일 이름, 받은 바이트, 전체 바이트) */
    suspend fun download(progress: (String, Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        dir.mkdirs()
        for (name in FILES) {
            val target = File(dir, name)
            if (target.exists() && target.length() > 0) continue
            val part = File(dir, "$name.part")
            val req = Request.Builder().url(BASE + name).build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("모델 다운로드 실패: $name (HTTP ${r.code})")
                val body = r.body ?: throw IllegalStateException("빈 응답: $name")
                val total = body.contentLength()
                var got = 0L
                body.byteStream().use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(1 shl 16)
                        var lastReport = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            if (got - lastReport > 1_000_000) { progress(name, got, total); lastReport = got }
                        }
                    }
                }
                if (total > 0 && got != total) throw IllegalStateException("다운로드가 중간에 끊겼어요: $name")
            }
            if (!part.renameTo(target)) throw IllegalStateException("파일 저장 실패: $name")
            progress(name, target.length(), target.length())
        }
    }

    companion object {
        private const val BASE =
            "https://huggingface.co/kangkyu/icefall-asr-ko-streaming-zipformer-174m/resolve/main/"
        private const val ENCODER = "encoder-epoch-99-avg-1-chunk-32-left-128.int8.onnx"
        private const val DECODER = "decoder-epoch-99-avg-1-chunk-32-left-128.int8.onnx"
        private const val JOINER = "joiner-epoch-99-avg-1-chunk-32-left-128.int8.onnx"
        private const val TOKENS = "tokens.txt"
        val FILES = listOf(TOKENS, DECODER, JOINER, ENCODER)
    }
}
