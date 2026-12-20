package star.osh3772.musephone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    companion object { const val ACTION_START = "star.osh3772.musephone.START" }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var startStop: Button
    private lateinit var pair: TextView
    private lateinit var voiceText: TextView
    private lateinit var loopback: CheckBox
    private lateinit var fastButton: Button
    private lateinit var judgeText: TextView
    private val idleJudge by lazy { Judge(applicationContext) }
    private var recognizer: SpeechRecognizer? = null
    private val refresher = object : Runnable { override fun run() { render(); main.postDelayed(this, 1000) } }
    private val listener: () -> Unit = { render() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(32)) }
        val scroll = ScrollView(this).apply { addView(col) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        setContentView(scroll)

        fun title(t: String) = TextView(this).apply { text = t; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(18), 0, dp(6)) }
        fun button(t: String, click: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { click() } }

        col.addView(TextView(this).apply { text = getString(R.string.app_name); textSize = 26f; setTypeface(typeface, Typeface.BOLD) })
        col.addView(TextView(this).apply { text = "뮤즈가 이 폰 화면을 보고 누를 수 있게 하는 동반 앱. 세션은 여기서 Start 할 때만 열립니다."; alpha = 0.75f })

        startStop = button("세션 Start") { toggle() }.apply { textSize = 18f }
        col.addView(startStop)
        col.addView(title("상태"))
        status = TextView(this).apply { textSize = 15f; setLineSpacing(0f, 1.25f) }
        col.addView(status)
        col.addView(button("접근성 설정 열기") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        col.addView(button("Tailscale 열기 / 설치") { openTailscale() })

        col.addView(title("빠른 차선 (Gemini Live)"))
        col.addView(TextView(this).apply { text = "말하면 바로 움직입니다. 켜져 있는 동안 마이크 소리와 화면이 Google로 전송됩니다. 토큰은 뮤즈가 보내 줍니다."; alpha = 0.75f; textSize = 13f })
        fastButton = button("빠른 차선 켜기") { toggleFast() }
        col.addView(fastButton)

        col.addView(title("Jev 판단"))
        judgeText = TextView(this).apply { textSize = 14f }
        col.addView(judgeText)
        col.addView(TextView(this).apply { text = "버튼을 누르기 직전에 TypeSafe Jev가 '되돌리기 어려운가', '지시한 일이 맞는가'를 확률로 답하고, 위험하면 확인을 받습니다. 키가 없으면 단어 규칙만 씁니다. 번호와 메일 주소는 가리고 보냅니다."; alpha = 0.7f; textSize = 13f })
        val jevKey = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; hint = "TypeSafe API 키"; textSize = 14f }
        col.addView(jevKey)
        col.addView(button("Jev 키 저장") {
            val k = jevKey.text.toString().trim()
            if (k.isNotEmpty()) { Prefs.setJevKey(this, k); jevKey.setText(""); checkJudge() }
        })
        col.addView(button("Jev 키 삭제") { Prefs.setJevKey(this, null); checkJudge() })
        col.addView(CheckBox(this).apply {
            text = "화면 글자도 함께 보내기 (끄면 버튼 이름만 보내 판단이 덜 정확합니다)"
            isChecked = Prefs.judgeContext(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setJudgeContext(this@MainActivity, on) }
        })

        col.addView(title("뮤즈 페어링"))
        pair = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 13f; setTextIsSelectable(false) }
        col.addView(pair)
        col.addView(TextView(this).apply { text = "복사한 문자열을 뮤즈에게 주면 뮤즈가 'phone setup'으로 VM 설정(권한 600)에 저장합니다. 채팅·깃허브에 남기지 말라고 함께 말해 주세요."; alpha = 0.7f; textSize = 13f })
        col.addView(button("페어링 문자열 복사") { copyPair() })
        col.addView(button("토큰 재발급") {
            AlertDialog.Builder(this).setTitle("토큰 재발급").setMessage("기존 토큰은 즉시 무효가 됩니다. 뮤즈에 새 페어링 문자열을 다시 줘야 합니다.")
                .setPositiveButton("재발급") { _, _ -> Prefs.rotateToken(this); SessionService.current?.client?.close(4001, "unauthorized"); render() }
                .setNegativeButton("취소", null).show()
        })

        col.addView(title("푸시투토크"))
        voiceText = TextView(this).apply { text = "버튼을 누르고 말하면 전사문이 인박스에 쌓이고, 뮤즈가 phone wait-voice 로 받습니다." ; alpha = 0.75f }
        col.addView(voiceText)
        col.addView(button("🎤 누르고 말하기") { listen() }.apply { textSize = 18f })

        col.addView(title("설정"))
        val minutes = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(Prefs.minutes(this@MainActivity).toString()); hint = "자동 종료(분)" }
        col.addView(TextView(this).apply { text = "자동 종료(분, 1–240)" })
        col.addView(minutes)
        col.addView(TextView(this).apply { text = "차단 앱(패키지명, 쉼표/줄바꿈 구분). 뮤즈가 이 앱 화면은 보거나 누를 수 없습니다." })
        val blocked = EditText(this).apply { setText(Prefs.blockListRaw(this@MainActivity)); minLines = 2; hint = "예: com.kbstar.kbbank, viva.republica.toss"; textSize = 14f }
        col.addView(blocked)
        col.addView(button("설정 저장") {
            minutes.text.toString().toIntOrNull()?.let { Prefs.setMinutes(this, it) }
            Prefs.setBlockList(this, blocked.text.toString())
            Toast.makeText(this, "저장했습니다", Toast.LENGTH_SHORT).show(); render()
        })
        loopback = CheckBox(this).apply {
            text = "USB 테스트 모드: 127.0.0.1에도 열기 (adb forward 전용, 세션 끝나면 자동 해제)"
            isChecked = Prefs.loopback(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setLoopback(this@MainActivity, on) }
        }
        col.addView(loopback)
        col.addView(TextView(this).apply {
            text = "MIT 라이선스. Joyride(Thomas Dimson and contributors)와 Open Skydive(Freefall/Open Skydive contributors)를 참고·개조했습니다."
            textSize = 11f; alpha = 0.5f; setPadding(0, dp(24), 0, 0); gravity = Gravity.CENTER
        })

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(i: Intent?) {
        if (i?.action == ACTION_START && SessionService.current == null) start()
    }

    override fun onResume() { super.onResume(); AppState.listen(listener); main.post(refresher) }
    override fun onPause() { super.onPause(); AppState.unlisten(listener); main.removeCallbacks(refresher) }
    override fun onDestroy() { recognizer?.destroy(); super.onDestroy() }

    private fun toggle() { if (SessionService.current != null) stopSession() else start() }

    private fun start() {
        if (ControlService.instance == null) {
            AlertDialog.Builder(this).setTitle("접근성 권한 필요")
                .setMessage("설정 → 접근성 → 설치된 앱 → 뮤즈 폰 조종 을 켜 주세요.\n(삼성: 켜지지 않으면 앱 정보 → ⋮ → 제한된 설정 허용)")
                .setPositiveButton("설정 열기") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .setNegativeButton("닫기", null).show()
            return
        }
        loopback.isChecked.let { Prefs.setLoopback(this, it) }
        startForegroundService(Intent(this, SessionService::class.java).setAction(SessionService.ACTION_START))
        main.postDelayed({ render() }, 300)
    }

    private fun toggleFast() {
        val s = SessionService.current
        val lane = s?.fast
        if (lane != null) { lane.end("앱에서 정지"); return }
        if (s != null && s.fastWanted) { s.cancelFast(); render(); return }
        if (ControlService.instance == null) { start(); return } // shows the accessibility dialog
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3); return
        }
        if (!Prefs.fastConsent(this)) {
            AlertDialog.Builder(this).setTitle("화면과 음성이 Google로 전송됩니다")
                .setMessage("빠른 차선이 켜져 있는 동안 마이크 소리와 화면이 Gemini Live로 실시간 전송됩니다. 무료 등급 키를 쓰면 Google이 제품 개선에 사용할 수 있습니다.\n\n비밀번호 칸이 포커스된 화면과 차단한 앱의 화면은 보내지 않습니다. 화면을 끄면 바로 멈춥니다.")
                .setPositiveButton("동의하고 켜기") { _, _ -> Prefs.setFastConsent(this); toggleFast() }
                .setNegativeButton("취소", null).show()
            return
        }
        startForegroundService(Intent(this, SessionService::class.java).setAction(SessionService.ACTION_FAST))
        main.postDelayed({ render() }, 300)
    }

    private fun checkJudge() {
        (SessionService.current?.judge ?: idleJudge).warmUp()
        main.postDelayed({ render() }, 1500)
    }

    private fun stopSession() {
        startService(Intent(this, SessionService::class.java).setAction(SessionService.ACTION_STOP))
    }

    private fun pairString(): String {
        val host = SessionService.current?.boundAddress ?: Net.tailnetAddress(this)?.hostAddress ?: "TAILSCALE_IP"
        return "musephone://$host:${Prefs.PORT}/${Prefs.token(this)}"
    }

    private fun copyPair() {
        val cm = getSystemService(ClipboardManager::class.java)!!
        val clip = ClipData.newPlainText("뮤즈 페어링", pairString())
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        cm.setPrimaryClip(clip)
        Toast.makeText(this, "복사했습니다(민감 정보로 표시)", Toast.LENGTH_SHORT).show()
    }

    private fun openTailscale() {
        val launch = packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
        startActivity(launch ?: Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.tailscale.ipn")))
    }

    private fun render() {
        val s = SessionService.current
        val tail = Net.tailnetAddress(this)
        val lines = mutableListOf<String>()
        lines += "접근성: " + if (ControlService.instance != null) "켜짐 ✅" else "꺼짐 ❌ (설정에서 켜기)"
        lines += "Tailscale: " + when {
            tail != null -> "${tail.hostAddress} ✅"
            Net.tailscaleInstalled(this) -> "연결 안 됨 ❌ (Tailscale 앱에서 연결)"
            else -> "미설치 ❌"
        }
        if (s == null) {
            lines += "세션: 꺼짐 (서버 닫힘)"
            AppState.lastEnd?.let { lines += "마지막 종료: $it" }
            startStop.text = "세션 Start"
        } else {
            val left = ((s.endsAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            lines += "세션: 진행 중 · 남은 ${left / 60}분 ${left % 60}초"
            lines += when {
                s.waitingForTailnet && !Prefs.loopback(this) -> "서버: Tailscale 연결 필요 (연결되면 자동으로 열림)"
                else -> "서버: ${s.boundAddress ?: "-"}:${Prefs.PORT}" + if (Prefs.loopback(this)) " + 127.0.0.1" else ""
            }
            lines += "뮤즈: " + if (s.client != null) "접속 중 🟢" else "대기"
            startStop.text = "세션 Stop"
        }
        fastButton.text = when (s?.fastState() ?: "off") {
            "off" -> "빠른 차선 켜기"
            "waiting_token" -> "뮤즈의 토큰을 기다리는 중… (눌러서 취소)"
            "live" -> "빠른 차선 끄기 (듣는 중 🔴)"
            else -> "빠른 차선 끄기 (연결 중…)"
        }
        val j = (s?.judge ?: idleJudge).state
        judgeText.text = "상태: " + when {
            Prefs.jevKey(this) == null -> "키 없음 (단어 규칙만)"
            j == "ready" -> "사용 중 ✅"
            j == "error:http_401" -> "키가 거부됨 ❌"
            j.startsWith("error") -> "응답 없음, 단어 규칙으로 동작 중 ($j)"
            else -> "키 저장됨"
        }
        lines += "음성 인박스: ${VoiceInbox.size()}건"
        status.text = lines.joinToString("\n")
        val p = pairString()
        pair.text = p.substringBeforeLast('/') + "/" + p.substringAfterLast('/').take(4) + "…(숨김)"
    }

    // ---------- push-to-talk ----------
    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { voiceText.text = "이 기기에서 음성 인식을 쓸 수 없습니다"; return }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { voiceText.text = "듣는 중… 말씀하세요" }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { voiceText.text = "인식 중…" }
            override fun onError(e: Int) { voiceText.text = "음성 인식 실패(코드 $e). 다시 눌러 주세요" }
            override fun onPartialResults(b: Bundle?) {
                b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { voiceText.text = "… $it" }
            }
            override fun onEvent(t: Int, b: Bundle?) {}
            override fun onResults(b: Bundle?) {
                val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                if (text.isNullOrEmpty()) { voiceText.text = "아무 말도 인식되지 않았습니다"; return }
                VoiceInbox.add(text)
                voiceText.text = "“$text” → 뮤즈 인박스 (대기 ${VoiceInbox.size()}건)"
                render()
            }
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) return
        if (code == 2) listen()
        if (code == 3) toggleFast()
    }
}
