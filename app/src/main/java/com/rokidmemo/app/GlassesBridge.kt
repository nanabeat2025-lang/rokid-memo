package com.rokidmemo.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.rokid.cxr.link.CXRLink
import com.rokid.cxr.link.callbacks.ICXRLinkCbk
import com.rokid.cxr.link.callbacks.ICXRSessionCbk
import com.rokid.cxr.link.callbacks.ICustomViewCbk
import com.rokid.cxr.link.utils.CxrDefs
import com.rokid.cxr.link.utils.GlassInfo
import com.rokid.sprite.aiapp.externalapp.auth.AuthResult
import com.rokid.sprite.aiapp.externalapp.auth.AuthorizationHelper
import com.rokid.sprite.aiapp.externalapp.auth.GlassPermission
import org.json.JSONArray
import org.json.JSONObject

/**
 * 휴대폰 → Rokid Glasses HUD 표시 (CXR-L, Hi Rokid 앱 경유).
 * 안경에 따로 앱을 설치할 필요가 없다. Hi Rokid 앱에서 안경이 연결돼 있으면 된다.
 *
 * HUD는 단색 녹색(한쪽 480x400)이라, 위에서부터 [상태줄] [제목] [본문] 세 줄만 쓴다.
 */
class GlassesBridge private constructor(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private var link: CXRLink? = null

    @Volatile var linkConnected = false; private set
    @Volatile var sessionRunning = false; private set
    @Volatile var battery: Int = -1; private set

    var onLog: ((String) -> Unit)? = null
    var onStateChanged: (() -> Unit)? = null

    private var status = ""
    private var title = ""
    private var body = ""

    private fun log(s: String) = main.post { onLog?.invoke(s) }
    private fun changed() = main.post { onStateChanged?.invoke() }

    // ------------------------------------------------------------ 인증·연결

    fun requestAuth(activity: Activity): Boolean {
        if (!AuthorizationHelper.isRequiredRokidAppInstalled(activity) &&
            !AuthorizationHelper.isRequiredHiRokidInstalled(activity)
        ) {
            log("Hi Rokid 앱이 설치·로그인되어 있지 않아요")
            return false
        }
        log("Hi Rokid에 권한을 요청합니다")
        val immediate = runCatching {
            AuthorizationHelper.requestAuthorization(
                activity,
                arrayOf(GlassPermission.CAMERA, GlassPermission.MICROPHONE),
                AUTH_REQUEST_CODE
            )
        }.getOrElse { log("권한 요청 오류: ${it.message}"); null }
        immediate?.let { handleAuthResult(it.first, it.second) }
        return true
    }

    fun handleAuthResult(resultCode: Int, data: Intent?) {
        when (val r = runCatching { AuthorizationHelper.parseAuthorizationResult(resultCode, data) }
            .getOrElse { log("권한 결과 오류: ${it.message}"); null }) {
            is AuthResult.AuthSuccess -> { log("권한 승인됨"); connect(r.token) }
            is AuthResult.AuthFail -> log("권한이 거부됐어요")
            is AuthResult.AuthCancel -> log("권한 요청이 취소됐어요")
            else -> log("권한 결과를 알 수 없어요 (resultCode=$resultCode)")
        }
    }

    private fun connect(token: String) {
        disconnect()
        val l = CXRLink(ctx)

        l.setCXRLinkCbk(object : ICXRLinkCbk {
            override fun onCXRLConnected(isConnected: Boolean) {
                linkConnected = isConnected
                log(if (isConnected) "안경 연결됨" else "안경 연결 끊김")
                changed()
                if (isConnected) main.postDelayed({ render() }, 500)
            }
            override fun onGlassBtConnected(isConnected: Boolean) {
                log("안경 블루투스 ${if (isConnected) "연결" else "해제"}")
            }
            override fun onGlassDeviceInfo(deviceInfo: GlassInfo) {
                battery = deviceInfo.batteryLevel
                changed()
            }
            override fun onGlassWearingStatus(wearing: Boolean) = Unit
            override fun onGlassAiAssistStart() = Unit
            override fun onGlassAiAssistStop() = Unit
            override fun onGlassAiInterrupt(interruptWake: Boolean) = Unit
        })

        val ok = runCatching {
            l.configCXRSession(
                CxrDefs.CXRSession(CxrDefs.CXRSessionType.CUSTOMVIEW),
                object : ICXRSessionCbk {
                    override fun onSessionAvailable(reason: CxrDefs.CXRSessionReason) {
                        log("HUD 세션 사용 가능 ($reason)")
                    }
                    override fun onSessionStart(reason: CxrDefs.CXRSessionReason) {
                        sessionRunning = true
                        log("HUD 표시 준비 완료")
                        changed()
                        main.post { render() }
                    }
                    override fun onSessionPause(reason: CxrDefs.CXRSessionReason) {
                        sessionRunning = false; log("HUD 일시중지 ($reason)"); changed()
                    }
                    override fun onSessionUnavailable(reason: CxrDefs.CXRSessionReason) {
                        sessionRunning = false; log("HUD 사용 불가 ($reason)"); changed()
                    }
                }
            )
        }.getOrElse { log("세션 설정 오류: ${it.message}"); false }
        if (!ok) { runCatching { l.disconnect() }; return }

        l.setCXRCustomViewCbk(object : ICustomViewCbk {
            override fun onCustomViewOpened() { log("안경 화면 열림") }
            override fun onCustomViewUpdated() = Unit
            override fun onCustomViewClosed() { log("안경 화면 닫힘") }
            override fun onCustomViewIconsSent() = Unit
            override fun onCustomViewError(code: Int, msg: String?) { log("HUD 오류 $code: $msg") }
        })

        link = l
        val sent = runCatching { l.connect(token) }.getOrElse { log("연결 오류: ${it.message}"); false }
        log(if (sent) "연결 요청 보냄 — 응답 대기" else "연결 요청 실패 — Hi Rokid 로그인과 안경 연결을 확인하세요")
    }

    fun disconnect() {
        runCatching { link?.customViewClose() }
        runCatching { link?.disconnect() }
        link = null
        linkConnected = false
        sessionRunning = false
        changed()
    }

    // ------------------------------------------------------------ 표시

    /** 상태줄 (예: "● REC  14:02") — 계속 남는다 */
    fun setStatus(text: String) = main.post {
        if (text == status) return@post
        status = text
        render()
    }

    /** 제목·본문을 holdMs 동안 띄운다. */
    fun show(t: String, b: String, holdMs: Long = 12_000L) = main.post {
        title = t; body = b
        render()
        main.removeCallbacks(clearMessage)
        if (holdMs > 0) main.postDelayed(clearMessage, holdMs)
    }

    fun clear() = main.post { clearMessage.run() }

    private val clearMessage = Runnable {
        title = ""; body = ""
        render()
    }

    /**
     * 세션 시작 신호를 기다리지 않는다. 화면을 여는 것이 세션을 시작시키므로,
     * 연결만 돼 있으면 일단 열고 갱신한다. 실패는 모두 로그로 남긴다.
     */
    private fun render() {
        val l = link
        if (l == null) {
            if (title.isNotEmpty()) log("안경이 연결돼 있지 않아 표시하지 못했어요 — '안경 연결'을 눌러 주세요")
            return
        }
        val open = runCatching { l.customViewIsOpen() }.getOrDefault(false)
        if (!open) {
            val ok = runCatching { l.customViewOpen(layoutJson()) }
                .getOrElse { log("HUD 열기 예외: ${it.message}"); false }
            if (!ok) log("HUD 열기 실패 (연결=${linkConnected}, 세션=${sessionRunning})")
            return // 레이아웃에 현재 내용이 들어 있으므로 따로 갱신하지 않는다
        }
        val ok = runCatching { l.customViewUpdate(updateJson()) }
            .getOrElse { log("HUD 갱신 예외: ${it.message}"); false }
        if (!ok) log("HUD 갱신 실패")
    }

    /** 진단용: 안경에 시험 문구를 띄운다. */
    fun test() {
        log("표시 테스트: 연결=${linkConnected}, 세션=${sessionRunning}, link=${link != null}")
        show("✅ Rokid Memo", "이 글이 보이면 안경 표시가 정상이에요", 10_000)
    }

    private fun layoutJson(): String {
        val children = JSONArray()
            .put(textNode(ID_STATUS, status, "12sp", "#FF88FF88", gravity = "end"))
            .put(textNode(ID_TITLE, title, "18sp", "#FFFFFFFF", bold = true, padTop = "8dp"))
            .put(textNode(ID_BODY, body, "15sp", "#FFFFFFFF", padTop = "6dp"))
        return JSONObject()
            .put("type", "LinearLayout")
            .put("props", JSONObject()
                .put("id", "memoRoot")
                .put("layout_width", "match_parent")
                .put("layout_height", "match_parent")
                .put("paddingStart", "20dp").put("paddingEnd", "20dp")
                .put("paddingTop", "16dp").put("paddingBottom", "16dp")
                .put("backgroundColor", "#FF000000")
                .put("orientation", "vertical")
                .put("gravity", "top"))
            .put("children", children)
            .toString()
    }

    private fun updateJson(): String = JSONArray()
        .put(update(ID_STATUS, status))
        .put(update(ID_TITLE, title))
        .put(update(ID_BODY, body))
        .toString()

    private fun update(id: String, t: String) = JSONObject()
        .put("action", "update").put("id", id).put("props", JSONObject().put("text", t))

    private fun textNode(
        id: String, t: String, size: String, color: String,
        bold: Boolean = false, padTop: String? = null, gravity: String = "start",
    ): JSONObject {
        val p = JSONObject()
            .put("id", id)
            .put("layout_width", "match_parent")
            .put("layout_height", "wrap_content")
            .put("text", t)
            .put("textColor", color)
            .put("textSize", size)
            .put("gravity", gravity)
        if (bold) p.put("textStyle", "bold")
        padTop?.let { p.put("paddingTop", it) }
        return JSONObject().put("type", "TextView").put("props", p)
    }

    companion object {
        const val AUTH_REQUEST_CODE = 8301
        private const val ID_STATUS = "memoStatus"
        private const val ID_TITLE = "memoTitle"
        private const val ID_BODY = "memoBody"

        @Volatile private var instance: GlassesBridge? = null
        fun get(ctx: Context): GlassesBridge =
            instance ?: synchronized(this) {
                instance ?: GlassesBridge(ctx.applicationContext).also { instance = it }
            }
    }
}
