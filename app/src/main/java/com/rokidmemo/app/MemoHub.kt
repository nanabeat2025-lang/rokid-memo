package com.rokidmemo.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 서비스와 화면이 함께 보는 실시간 상태. */
object MemoHub {
    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val _recent = MutableStateFlow<List<String>>(emptyList())
    val recent: StateFlow<List<String>> = _recent.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _answer = MutableStateFlow("")
    val answer: StateFlow<String> = _answer.asStateFlow()

    fun setRecording(on: Boolean) { _recording.value = on }
    fun setPartial(s: String) { _partial.value = s }
    fun addFinal(s: String) = _recent.update { (it + s).takeLast(30) }
    fun setAnswer(s: String) { _answer.value = s }

    fun log(s: String) = _log.update {
        (it + "${MemoryDb.timeOf(System.currentTimeMillis())}  $s").takeLast(60)
    }
}
