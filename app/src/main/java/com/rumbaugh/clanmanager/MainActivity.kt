package com.rumbaugh.clanmanager

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.app.AlertDialog
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.Html
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.floatingactionbutton.FloatingActionButton
import java.util.Locale
import org.json.JSONObject
import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.app.Dialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.core.app.ActivityCompat

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var tts: TextToSpeech
    private val notifyChannelId = "boss_tts_channel"
    private val notifyPermissionRequestCode = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)

        val ws = web.settings
        // Allow media playback without user gesture (for beeps etc.)
        ws.mediaPlaybackRequiresUserGesture = false
        // ── PC 레이아웃 유도 ──
        ws.userAgentString = WebSettings.getDefaultUserAgent(this) + " CMApp/1 Mobile"
        ws.useWideViewPort = true
        ws.loadWithOverviewMode = true
        ws.builtInZoomControls = true
        ws.displayZoomControls = false

        // ── 일반 WebView 권장 설정 ──
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Polyfill: map speechSynthesis.speak to native TTS
                val js = """
                    (function(){
                      try{
                        if (!window.speechSynthesis) {
                          window.speechSynthesis = {};
                        }
                        // Override/define speak to call Android native TTS bridge
                        window.speechSynthesis.speak = function(utt){
                          try{
                            var text = (utt && typeof utt === 'object' && 'text' in utt) ? String(utt.text) : String(utt||'');
                            if (window.AndroidTTS && text) { AndroidTTS.speak(text); }
                          }catch(e){}
                        };
                      }catch(e){}
                    })();
                """.trimIndent()
                view?.evaluateJavascript(js, null)
            }
        }
        web.webChromeClient = WebChromeClient()

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                // Try Korean; fall back to default if not available
                val langResult = tts.setLanguage(Locale.KOREAN)
                if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = Locale.getDefault()
                }
                // Slightly slower for clarity
                tts.setSpeechRate(1.0f)
                tts.setPitch(1.0f)
            }
        }
        createNotificationChannel()
        requestNotificationPermissionIfNeeded()
        ensureTtsServiceRunning()
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun speak(text: String?) {
                val msg = (text ?: "").trim()
                if (msg.isNotEmpty()) {
                    speakViaService(msg)
                    showNotification("보스 알림", msg)
                }
            }
        }, "AndroidTTS")

        // JSON bridge: window.AppBridge.postMessage(JSON.stringify({type:"TTS_SPEAK", text:"..."}))
        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun postMessage(payload: String?) {
                val raw = (payload ?: "").trim()
                if (raw.isEmpty()) return
                try {
                    val obj = JSONObject(raw)
                    when (obj.optString("type")) {
                        "TTS_SPEAK" -> {
                            val text = obj.optString("text", "").trim()
                            if (text.isNotEmpty()) {
                                speakViaService(text)
                                showNotification("보스 알림", text)
                                sendToWeb("""{"type":"TTS_RESULT","ok":true}""")
                            } else {
                                sendToWeb("""{"type":"TTS_RESULT","ok":false,"error":"empty_text"}""")
                            }
                        }
                        else -> sendToWeb("""{"type":"TTS_RESULT","ok":false,"error":"unknown_type"}""")
                    }
                } catch (_: Exception) {
                    sendToWeb("""{"type":"TTS_RESULT","ok":false,"error":"invalid_json"}""")
                }
            }
        }, "AppBridge")

        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(isDebuggable)

        // 운영 서버 (APK 빌드용)
        web.loadUrl("https://rumbaugh.co.kr/clanManager/")

    }

    private fun showGalaxyPopupGuide() {
        val isSamsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true) ||
                Build.BRAND.equals("samsung", ignoreCase = true)

        // 안전하게 문자열 로드 (리소스 없을 때 기본 문구로 대체)
        val title = safeString(R.string.popup_title, "작은 창으로 열기 (갤럭시)")
        val rawMsg = if (isSamsung)
            safeString(
                R.string.popup_message,
                """
                <b>방법 A — 최근앱 화면에서</b><br/>
                1) 하단 제스처/버튼으로 <b>최근 앱</b>을 엽니다.<br/>
                2) 우리 앱 카드의 <b>앱 아이콘</b>을 탭합니다.<br/>
                3) <b>작은 창으로 열기</b>를 선택합니다. (Open in pop-up view)<br/><br/>
                <b>방법 B — 모서리 제스처(설정 필요)</b><br/>
                1) 설정 → <b>유용한 기능</b> → <b>실험실(Labs)</b><br/>
                2) <b>팝업 보기로 전환 제스처</b>를 켭니다.<br/>
                3) 화면 상단 모서리에서 <b>대각선 아래로 스와이프</b>하면 작은 창으로 전환됩니다.<br/><br/>
                <b>방법 C — 엣지 패널(앱스)</b><br/>
                1) 화면 가장자리에서 <b>엣지 패널</b>을 엽니다.<br/>
                2) 앱 아이콘을 <b>끌어서 화면 중앙</b>에 놓으면 <b>팝업 보기</b>로 열립니다。
                """.trimIndent()
            )
        else
            safeString(
                R.string.popup_message_generic,
                """
                장치에서 ‘작은 창(자유창)’을 지원하는 경우 보통 아래 경로로 진입합니다:<br/><br/>
                1) <b>최근 앱</b>을 연 뒤, 앱 카드의 <b>앱 아이콘</b> → <b>팝업/작은 창</b> 선택<br/>
                2) 또는 제조사 설정의 <b>멀티 윈도우 제스처</b>를 켠 뒤, <b>모서리 스와이프</b>로 팝업 전환
                """.trimIndent()
            )

        val spanned = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Html.fromHtml(rawMsg, Html.FROM_HTML_MODE_LEGACY)
        } else {
            @Suppress("DEPRECATION")
            Html.fromHtml(rawMsg)
        }

        val okText = safeString(R.string.popup_ok, "확인")

        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(spanned)
            .setPositiveButton(okText, null)
            .create()

        dialog.setOnShowListener {
            val msgView = dialog.findViewById<TextView>(android.R.id.message)
            msgView?.setLineSpacing(0f, 1.2f)
        }
        dialog.show()
    }

    private fun safeString(id: Int, fallback: String): String {
        return try {
            getString(id)
        } catch (_: Resources.NotFoundException) {
            fallback
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        // no-op
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && this::web.isInitialized && web.canGoBack()) {
            web.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        try {
            if (this::tts.isInitialized) tts.shutdown()
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != notifyPermissionRequestCode) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            ensureTtsServiceRunning()
        } else {
            AlertDialog.Builder(this)
                .setTitle("알림 권한 필요")
                .setMessage("보스 알림을 받으려면 알림 권한을 허용해 주세요. 설정에서 알림을 켤 수 있습니다.")
                .setPositiveButton("확인", null)
                .show()
        }
    }

    private fun sendToWeb(json: String) {
        if (!this::web.isInitialized) return
        runOnUiThread {
            val escaped = json.replace("\\", "\\\\").replace("\"", "\\\"")
            val js = """
                (function(){
                  try{
                    var msg = JSON.parse("$escaped");
                    if (window.onAppMessage) { window.onAppMessage(msg); return; }
                    window.dispatchEvent(new CustomEvent("AppMessage", { detail: msg }));
                  }catch(e){}
                })();
            """.trimIndent()
            web.evaluateJavascript(js, null)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                notifyChannelId,
                "보스 알림",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "웹 앱 보스 음성 알림"
            }
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.createNotificationChannel(channel)
        }
    }

    private fun showNotification(title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val builder = NotificationCompat.Builder(this, notifyChannelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)

        NotificationManagerCompat.from(this).notify((System.currentTimeMillis() % 100000).toInt(), builder.build())
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                notifyPermissionRequestCode
            )
        } else {
            ensureTtsServiceRunning()
        }
    }

    private fun ensureTtsServiceRunning() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val intent = Intent(this, TtsForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun speakViaService(text: String) {
        val intent = Intent(this, TtsForegroundService::class.java).apply {
            action = TtsForegroundService.ACTION_SPEAK
            putExtra(TtsForegroundService.EXTRA_TEXT, text)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }


    @SuppressLint("SetJavaScriptEnabled")
    private fun showYoutubePopup(youtubeUrl: String) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_youtube, null, false)
        val yt = view.findViewById<WebView>(R.id.dialogYoutubeWeb)
        val btnClose = view.findViewById<View>(R.id.btnCloseYoutube)

        yt.settings.javaScriptEnabled = true
        yt.settings.domStorageEnabled = true
        yt.settings.mediaPlaybackRequiresUserGesture = false
        yt.settings.useWideViewPort = true
        yt.settings.loadWithOverviewMode = true
        yt.webViewClient = WebViewClient()
        yt.webChromeClient = WebChromeClient()

        // ▶ URL 변환 (embed용)
        val id = Regex("(?<=youtu\\.be/|v=)[A-Za-z0-9_-]+").find(youtubeUrl)?.value ?: "z8cj9zMvpj4"
        val embed = "https://www.youtube.com/embed/$id?autoplay=1&rel=0&playsinline=1"

        val html = """
        <html><body style="margin:0;background:black;">
        <iframe width="100%" height="100%" 
            src="$embed" 
            frameborder="0" allow="autoplay; fullscreen"></iframe>
        </body></html>
    """.trimIndent()

        yt.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)

        btnClose.setOnClickListener { dialog.dismiss() }

        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()

        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        dialog.setOnDismissListener {
            yt.loadUrl("about:blank")
            yt.destroy()
        }
    }

    // youtu.be / watch 두 형태 모두 지원
    private fun extractYoutubeId(url: String): String? {
        val short = Regex("https?://(?:www\\.)?youtu\\.be/([A-Za-z0-9_-]{6,})").find(url)?.groupValues?.getOrNull(1)
        if (short != null) return short
        val long = Regex("[?&]v=([A-Za-z0-9_-]{6,})").find(url)?.groupValues?.getOrNull(1)
        return long
    }
}
