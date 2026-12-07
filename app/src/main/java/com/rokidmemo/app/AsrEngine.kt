package com.rokidmemo.app

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * 휴대폰에서 오프라인으로 도는 한국어 스트리밍 음성인식 (sherpa-onnx).
 * 16kHz 모노 float 샘플을 넣으면, 말이 끝날 때마다 onFinal 로 한 문장을 돌려준다.
 */
class AsrEngine(
    models: ModelManager,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
) {
    private val recognizer: OnlineRecognizer
    private var stream: OnlineStream

    init {
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = models.encoder.absolutePath,
                    decoder = models.decoder.absolutePath,
                    joiner = models.joiner.absolutePath,
                ),
                tokens = models.tokens.absolutePath,
                numThreads = 2,
                provider = "cpu",
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0.0f),
                rule2 = EndpointRule(true, 1.0f, 0.0f),   // 말 끝나고 1초 쉬면 문장 확정
                rule3 = EndpointRule(false, 0.0f, 20.0f), // 20초가 넘으면 끊는다
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        recognizer = OnlineRecognizer(assetManager = null, config = config)
        stream = recognizer.createStream()
    }

    private var lastPartial = ""

    fun accept(samples: FloatArray) {
        stream.acceptWaveform(samples, SAMPLE_RATE)
        while (recognizer.isReady(stream)) recognizer.decode(stream)
        val text = recognizer.getResult(stream).text.trim()
        if (recognizer.isEndpoint(stream)) {
            if (text.isNotEmpty()) onFinal(text)
            recognizer.reset(stream)
            lastPartial = ""
            onPartial("")
        } else if (text != lastPartial) {
            lastPartial = text
            onPartial(text)
        }
    }

    /** 남은 소리를 마저 처리하고 마지막 문장을 내보낸다. */
    fun flush() {
        runCatching {
            stream.inputFinished()
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            val text = recognizer.getResult(stream).text.trim()
            if (text.isNotEmpty()) onFinal(text)
        }
    }

    fun release() {
        runCatching { stream.release() }
        runCatching { recognizer.release() }
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
