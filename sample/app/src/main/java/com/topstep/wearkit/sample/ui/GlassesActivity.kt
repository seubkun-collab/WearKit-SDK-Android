package com.topstep.wearkit.sample.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.ExifInterface
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.lifecycle.Observer
import com.bluetrum.devicemanager.models.AIPicPackage
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.topstep.wearkit.abmate.apis.AbMateSDK
import com.topstep.aibuds.earphone.ABMateDeviceRepository
import com.topstep.flywear.sdk.model.core.FwAuthMode
import com.topstep.wearkit.apis.model.core.WKConnectorState
import com.topstep.wearkit.apis.model.core.WKDeviceType
import com.topstep.wearkit.apis.model.file.WKFileTransferEvent
import com.topstep.wearkit.sample.MyApplication
import com.topstep.wearkit.sample.data.PreferencesStorage
import com.topstep.wearkit.sample.data.UserManager
import com.topstep.wearkit.sample.ui.base.BaseActivity
import com.topstep.wearkit.sample.ui.discovery.DeviceScanActivity
import com.topstep.wearkit.sample.ui.discovery.ScannerHelper
import com.topstep.wearkit.sample.utils.permission.PermissionHelper
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * Takes a photo with AbMate glasses, receives it over Bluetooth and shows it on the phone.
 */
class GlassesActivity : BaseActivity() {

    private val wearKit = MyApplication.wearKit
    private val sdk: AbMateSDK?
        get() = wearKit.getRawSDK() as? AbMateSDK

    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable {
        if (capturing) finishCapture("시간 초과: ${buffer.size()}바이트까지 받음")
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvConnection: TextView
    private var stateDisposable: Disposable? = null
    private var attached: ABMateDeviceRepository? = null
    private var listenOnResume = false
    private lateinit var tvLog: TextView
    private lateinit var ivPhoto: ImageView
    private lateinit var btnPhoto: Button
    private lateinit var btnOriginal: Button
    private lateinit var btnRead: Button
    private lateinit var btnClaude: Button
    private lateinit var tvResult: TextView

    private val buffer = ByteArrayOutputStream()
    private var capturing = false
    private var startedAt = 0L
    private var packets = 0
    private var picDisposable: Disposable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pullDisposable: Disposable? = null
    private var originalBusy = false
    private var photo: Bitmap? = null
    private var photoFile: File? = null
    private var translator: Translator? = null
    private var photoAt = 0L
    private var afterPhoto: (() -> Unit)? = null

    private lateinit var btnSpeak: Button
    private lateinit var btnHandsFree: Button
    private var recognizer: SpeechRecognizer? = null
    private var handsFree = false
    private var expectCommand = false
    private var listening = false
    private var speaking = false
    private var visible = false
    private val listenAgain = Runnable { startListening() }
    private val startPull = Runnable { pullOriginals() }

    // The library delivers every piece on the main thread with setValue()
    private val picObserver = Observer<AIPicPackage?> { onPicture("A", it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        window.statusBarColor = BACKGROUND
        window.navigationBarColor = BACKGROUND
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        buildUi()

        stateDisposable = wearKit.connector.observeConnectorState()
            .startWithItem(wearKit.connector.getConnectorState())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ showConnection(it) }, { log("연결 상태 오류: ${it.message}") })
        connectGlasses()

        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.KOREAN
                tts?.setOnUtteranceProgressListener(speechListener)
            } else {
                log("음성 읽기를 시작하지 못함: $status")
            }
        }
        if (savedInstanceState == null) listenOnResume = isVoiceStart(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isVoiceStart(intent)) listenOnResume = true
    }

    override fun onResume() {
        super.onResume()
        if (listenOnResume) {
            listenOnResume = false
            askMicrophone { listenOnce() }
        }
    }

    /** True when the phone's assistant button or a headset button opened the app. */
    private fun isVoiceStart(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_ASSIST || intent?.action == Intent.ACTION_VOICE_COMMAND

    // ---- Connection ----

    private fun connectGlasses() {
        val device = PreferencesStorage.getLastDevice()
        if (device == null) {
            tvStatus.text = "먼저 안경을 찾아 연결하세요"
            return
        }
        if (wearKit.connector.getConnectorState() != WKConnectorState.DISCONNECTED) return
        val user = UserManager.flowAuthedUser.value ?: return
        PermissionHelper.requestBle(this) { granted ->
            if (granted && !isDestroyed) {
                wearKit.connector.connect(
                    type = device.type,
                    address = device.address,
                    authMode = FwAuthMode.AUTO,
                    authCode = null,
                    userId = user.id.toString(),
                    sex = user.sex,
                    age = user.age,
                    height = user.height.toFloat(),
                    weight = user.weight.toFloat(),
                    scanRecord = ScannerHelper.getScanRecordCache(device.address),
                )
            }
        }
    }

    private fun showConnection(state: WKConnectorState) {
        val (text, color) = when (state) {
            WKConnectorState.CONNECTED -> "연결됨" to ACCENT
            WKConnectorState.DISCONNECTED -> "연결 안 됨" to WARNING
            else -> "연결 중" to MUTED
        }
        tvConnection.text = text
        tvConnection.background = rounded(color, 20f)
        if (state == WKConnectorState.CONNECTED) attachGlasses()
    }

    private fun attachGlasses() {
        val repository = sdk?.abMateManager?.getRepository() ?: return
        if (attached === repository) return
        detachGlasses()
        attached = repository
        repository.aiPicPackage.observeForever(picObserver)
        picDisposable = repository.cameraPicPackage
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ onPicture("B", it) }, { log("수신 오류: ${it.message}") })
        // The glasses report their details shortly after they connect
        handler.postDelayed({ showDeviceInfo() }, 3_000L)
    }

    private fun detachGlasses() {
        attached?.aiPicPackage?.removeObserver(picObserver)
        attached = null
        picDisposable?.dispose()
        picDisposable = null
    }

    // ---- Screen ----

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius * resources.displayMetrics.density
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun label(size: Float, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun bigButton(title: String, fill: Int, ink: Int, action: () -> Unit) = Button(this).apply {
        text = title
        textSize = 20f
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        stateListAnimator = null
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(MUTED, ink),
        ))
        background = RippleDrawable(
            ColorStateList.valueOf(0x33000000),
            rounded(fill, 18f, if (fill == CARD) LINE else null),
            null,
        )
        setOnClickListener { action() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEachIndexed { index, view ->
            addView(view, LinearLayout.LayoutParams(0, dp(84), 1f).apply {
                if (index > 0) marginStart = dp(12)
            })
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        fun add(view: View, top: Int, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) {
            root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height).apply {
                topMargin = dp(top)
            })
        }

        // Title and connection state
        tvConnection = label(15f, Color.WHITE, true).apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                if (PreferencesStorage.getLastDevice() == null) findGlasses() else connectGlasses()
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                label(30f, INK, true).apply { text = "내 안경" },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(tvConnection)
        }
        add(header, 0)
        tvStatus = label(18f, MUTED).apply { text = "무엇을 도와드릴까요?" }
        add(tvStatus, 8)

        // Voice
        btnSpeak = bigButton("말로 시키기", ACCENT, Color.WHITE) { askMicrophone { listenOnce() } }
        btnSpeak.textSize = 26f
        add(btnSpeak, 20, dp(112))
        btnHandsFree = bigButton(HANDS_FREE_OFF, CARD, INK) {
            if (handsFree) stopHandsFree() else askMicrophone { startHandsFree() }
        }
        btnHandsFree.textSize = 17f
        add(btnHandsFree, 12, dp(60))

        // What the glasses see
        btnRead = bigButton("글자 번역", CARD, INK) { withFreshPhoto { readText() } }
        btnClaude = bigButton("Claude에게\n보여주기", CARD, INK) { withFreshPhoto { askClaude() } }
        btnPhoto = bigButton("빠른 사진", CARD, INK) { takePhoto() }
        btnOriginal = bigButton(ORIGINAL_LABEL, CARD, INK) {
            if (originalBusy) stopOriginal("중지했습니다") else confirmOriginal()
        }
        add(row(btnRead, btnClaude), 24)
        add(row(btnPhoto, btnOriginal), 12)

        ivPhoto = ImageView(this).apply {
            adjustViewBounds = true
            visibility = View.GONE
        }
        add(ivPhoto, 20)
        tvResult = label(22f).apply {
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.25f)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = rounded(CARD, 18f, LINE)
            visibility = View.GONE
        }
        add(tvResult, 12)

        // Apps the person opens often
        val apps = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        FAVORITES.forEach { (name, packageName) ->
            val icon = runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            if (icon != null && launch != null) {
                val item = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    contentDescription = "$name 열기"
                    addView(
                        ImageView(context).apply { setImageDrawable(icon) },
                        LinearLayout.LayoutParams(dp(56), dp(56)),
                    )
                    addView(label(14f).apply {
                        text = name
                        gravity = Gravity.CENTER
                        setPadding(0, dp(6), 0, 0)
                    })
                    setOnClickListener { startActivity(launch) }
                }
                apps.addView(item, LinearLayout.LayoutParams(dp(88), ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        if (apps.childCount > 0) {
            add(label(18f, INK, true).apply { text = "자주 쓰는 앱" }, 28)
            add(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(apps)
            }, 12)
        }

        // Tools, folded away until needed
        tvLog = label(14f, MUTED).apply { setTextIsSelectable(true) }
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        listOf(
            "안경 찾기" to { findGlasses() },
            "기본 어시스턴트로 지정" to { openAssistantSettings() },
            "안경 소리 시험" to { testVoice() },
            "점검 결과 복사" to { copyLog() },
            "제조사 시험 화면" to { startActivity(Intent(this, MainActivity::class.java)) },
        ).forEach { (title, action) ->
            val button = bigButton(title, CARD, INK, action).apply { textSize = 17f }
            tools.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)).apply {
                topMargin = dp(10)
            })
        }
        tools.addView(tvLog, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })
        val toggle = label(18f, INK, true).apply {
            text = "설정과 점검 열기"
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener {
                val open = tools.visibility != View.VISIBLE
                tools.visibility = if (open) View.VISIBLE else View.GONE
                text = if (open) "설정과 점검 닫기" else "설정과 점검 열기"
            }
        }
        add(toggle, 24)
        add(tools, 0)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            isFillViewport = true
            addView(root)
        })
    }

    private fun findGlasses() = DeviceScanActivity.start(this, WKDeviceType.AB_MATE)

    private fun openAssistantSettings() {
        val screens = listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        for (screen in screens) {
            try {
                startActivity(Intent(screen))
                return
            } catch (e: ActivityNotFoundException) {
                log("설정 화면 없음: $screen")
            }
        }
    }

    private fun takePhoto() {
        val abMate = sdk
        if (abMate == null || wearKit.connector.getConnectorState() != WKConnectorState.CONNECTED) {
            tvStatus.text = "안경 연결이 끊겼습니다. 오른쪽 위를 눌러 다시 연결하세요."
            return
        }
        if (capturing || originalBusy) return
        capturing = true
        buffer.reset()
        packets = 0
        startedAt = SystemClock.elapsedRealtime()
        btnPhoto.isEnabled = false
        clearPhoto()
        tvStatus.text = "안경에 촬영을 요청했습니다…"
        handler.postDelayed(timeout, TIMEOUT_MS)

        val manager = abMate.abMateManager
        val resolution = manager.getRepository().glassResolution.value
        if (resolution != null && resolution != BEST_RESOLUTION) {
            // Ask for the largest Bluetooth photo the glasses offer, then shoot
            manager.setGlassResolution(BEST_RESOLUTION) { ok ->
                runOnUiThread {
                    log("빠른 사진 화질 $resolution → $BEST_RESOLUTION 요청: ${if (ok) "응답함" else "응답 없음"}")
                    if (capturing) shootQuick(abMate)
                }
            }
        } else {
            shootQuick(abMate)
        }
    }

    private fun shootQuick(abMate: AbMateSDK) {
        // 1 = AI mode: a small JPEG is sent to the phone over Bluetooth
        abMate.abMateManager.turnOnCamera(1, onSuccess = { code ->
            runOnUiThread {
                val text = when (code) {
                    0 -> "정상"
                    1 -> "안경이 다른 작업 중"
                    2 -> "안경 오류"
                    3 -> "안경 저장 공간 부족"
                    4 -> "지원하지 않는 촬영 방식"
                    else -> "알 수 없음"
                }
                log("촬영 응답: $code ($text)")
                if (code != 0 && capturing && buffer.size() == 0) {
                    finishCapture("촬영 실패: $text")
                }
            }
        }, onFail = {
            runOnUiThread {
                log("촬영 응답 없음")
                if (capturing && buffer.size() == 0) finishCapture("촬영 실패: 안경이 응답하지 않음")
            }
        })
    }

    private fun onPicture(channel: String, value: AIPicPackage?) {
        // The first value can be a leftover from an earlier photo
        if (value == null || !capturing) return
        val status = value.status and 0xFF
        val data: ByteArray? = value.picFlow
        when (status) {
            STATUS_SENDING, STATUS_END -> {
                if (data != null) {
                    buffer.write(data, 0, data.size)
                    packets++
                }
                tvStatus.text = "사진 받는 중… ${"%,d".format(buffer.size())}바이트"
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout, TIMEOUT_MS)
                if (status == STATUS_END) {
                    log("전송 끝 (통로 $channel, 조각 ${packets}개)")
                    finishCapture(null)
                }
            }
            STATUS_NO_SPACE -> finishCapture("안경 저장 공간이 부족합니다")
            STATUS_BT_ERROR -> finishCapture("블루투스 전송 오류")
            else -> log("알 수 없는 상태: $status")
        }
    }

    private fun finishCapture(error: String?) {
        capturing = false
        handler.removeCallbacks(timeout)
        btnPhoto.isEnabled = true
        val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000f
        val bytes = buffer.toByteArray()
        val bitmap = if (bytes.isEmpty()) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bitmap != null) {
            val file = File(photoDir(), "quick_${System.currentTimeMillis()}.jpg")
            val saved = runCatching { file.writeBytes(bytes) }.isSuccess
            usePhoto(bitmap, if (saved) file else null)
        }
        tvStatus.text = when {
            error != null -> error
            bitmap != null -> "성공! ${bitmap.width}×${bitmap.height}, ${"%.1f".format(seconds)}초"
            bytes.isEmpty() -> "사진 내용이 비어 있습니다"
            else -> "받았지만 사진으로 열 수 없습니다"
        }
        val head = bytes.take(8).joinToString(" ") { "%02X".format(it) }
        log("${tvStatus.text} / ${"%,d".format(bytes.size)}바이트 / 시작값 $head")
        sdk?.abMateManager?.turnOffCamera(onSuccess = {}, onFail = {})
        val next = afterPhoto
        afterPhoto = null
        if (next != null) {
            if (bitmap != null) next() else say("사진을 받지 못했습니다")
        }
    }

    private fun confirmOriginal() {
        if (sdk == null || wearKit.connector.getConnectorState() != WKConnectorState.CONNECTED) {
            tvStatus.text = "안경 연결이 끊겼습니다. 오른쪽 위를 눌러 다시 연결하세요."
            return
        }
        if (capturing) return
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi?.isWifiEnabled != true) {
            tvStatus.text = "폰의 와이파이를 켜고 다시 누르세요."
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("원본 사진 받기")
            .setMessage(
                "사진을 찍은 뒤, 안경에 들어 있는 사진·영상·녹음을 모두 폰으로 옮깁니다.\n\n" +
                    "옮긴 파일은 안경에서 자동으로 지워지고, 폰 갤러리의 Glasses 앨범에 저장됩니다."
            )
            .setNegativeButton("취소", null)
            .setPositiveButton("찍고 옮기기") { _, _ ->
                PermissionHelper.requestFileWifi(this) { granted ->
                    if (granted) takeOriginal() else tvStatus.text = "와이파이 권한을 허용해야 합니다."
                }
            }
            .show()
    }

    private fun takeOriginal() {
        val manager = sdk?.abMateManager ?: return
        if (originalBusy) return
        originalBusy = true
        startedAt = SystemClock.elapsedRealtime()
        btnPhoto.isEnabled = false
        btnOriginal.text = "중지"
        clearPhoto()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvStatus.text = "원본 사진 촬영 중… 움직이지 마세요"
        // 0 = camera mode: the full photo is stored on the glasses
        manager.turnOnCamera(0, onSuccess = { code ->
            runOnUiThread {
                if (originalBusy) {
                    log("원본 촬영 응답: $code")
                    if (code == 0) {
                        handler.postDelayed(startPull, SAVE_WAIT_MS)
                    } else {
                        stopOriginal("원본 촬영 실패 (응답 $code)")
                    }
                }
            }
        }, onFail = {
            runOnUiThread { if (originalBusy) stopOriginal("원본 촬영 실패: 안경이 응답하지 않음") }
        })
    }

    private fun pullOriginals() {
        if (!originalBusy) return
        val dir = photoDir()
        tvStatus.text = "안경 와이파이에 연결 중… (연결 요청이 뜨면 허용)"
        var newest: File? = null
        var count = 0
        pullDisposable = wearKit.fileAbility.pullFiles(dir)
            .observeOn(Schedulers.io())
            .map { event ->
                var note: String? = null
                if (event is WKFileTransferEvent.OnFileCompleted) {
                    val file = File(event.savePath)
                    val saved = runCatching { saveToGallery(file) }
                    note = "${file.name} ${"%,d".format(file.length() / 1024)}KB " +
                        (if (saved.getOrDefault(false)) "갤러리 저장" else "앱 폴더에만 저장")
                }
                Pair(event, note)
            }
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ (event, note) ->
                when (event) {
                    is WKFileTransferEvent.OnFileProgress ->
                        tvStatus.text = "원본 받는 중… ${event.index + 1}/${event.count}번째, ${event.progress}%"
                    is WKFileTransferEvent.OnFileCompleted -> {
                        count++
                        if (note != null) log(note)
                        val file = File(event.savePath)
                        // Device file names carry the capture time, so the largest name is the newest
                        if (isPhoto(file) && file.name >= (newest?.name ?: "")) newest = file
                    }
                    else -> Unit
                }
            }, { error ->
                stopOriginal("원본 받기 실패: ${error.javaClass.simpleName} ${error.message ?: ""}")
            }, {
                val file = newest
                val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000f
                val size = file?.let { showPhoto(it) }
                stopOriginal(
                    if (size != null) "성공! 원본 $size, ${"%.0f".format(seconds)}초 (파일 ${count}개)"
                    else "받은 사진이 없습니다 (파일 ${count}개)"
                )
            })
    }

    private fun stopOriginal(message: String) {
        originalBusy = false
        handler.removeCallbacks(startPull)
        pullDisposable?.dispose()
        pullDisposable = null
        btnPhoto.isEnabled = true
        btnOriginal.text = ORIGINAL_LABEL
        if (!handsFree) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvStatus.text = message
        log(message)
    }

    private fun isPhoto(file: File) = file.extension.lowercase(Locale.US) in setOf("jpg", "jpeg", "png")

    /** Shows the photo upright and returns its full size, or null if it cannot be opened. */
    private fun showPhoto(file: File): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        val bitmap = BitmapFactory.decodeFile(
            file.path,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val orientation = runCatching {
            ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
        }.getOrDefault(1)
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val upright = if (degrees == 0f) bitmap else Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true,
        )
        usePhoto(upright, file)
        return "${bounds.outWidth}×${bounds.outHeight}"
    }

    /** Copies a received file to the phone gallery. The app folder keeps its own copy. */
    private fun saveToGallery(file: File): Boolean {
        if (Build.VERSION.SDK_INT < 29 || !file.exists()) return false
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase(Locale.US)) ?: return false
        val (collection, folder) = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/Glasses"
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/Glasses"
            mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "Music/Glasses"
            else -> return false
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        }
        val uri = contentResolver.insert(collection, values) ?: return false
        return try {
            contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            true
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    private fun clearPhoto() {
        photo = null
        photoFile = null
        ivPhoto.setImageDrawable(null)
        ivPhoto.visibility = View.GONE
        setResult(null)
    }

    private fun setResult(text: String?) {
        tvResult.text = text.orEmpty()
        tvResult.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun photoDir() = File(getExternalFilesDir(null) ?: filesDir, "glasses").apply { mkdirs() }

    private fun usePhoto(bitmap: Bitmap, file: File?) {
        photo = bitmap
        photoFile = file
        photoAt = SystemClock.elapsedRealtime()
        ivPhoto.setImageBitmap(bitmap)
        ivPhoto.visibility = View.VISIBLE
        setResult(null)
    }

    /** Reads the text in the photo on the phone itself. No server and no key are involved. */
    private fun readText() {
        val source = photo ?: return
        btnRead.isEnabled = false
        setResult("글자를 읽는 중…")
        val longSide = maxOf(source.width, source.height)
        val scale = if (longSide < MIN_OCR_SIDE) MIN_OCR_SIDE.toFloat() / longSide else 1f
        val enlarged = if (scale == 1f) source else Bitmap.createScaledBitmap(
            source, (source.width * scale).toInt(), (source.height * scale).toInt(), true,
        )
        val image = InputImage.fromBitmap(enlarged, 0)
        val readers: List<Pair<String, TextRecognizer>> = listOf(
            TranslateLanguage.ENGLISH to TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS),
            TranslateLanguage.CHINESE to TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()),
            TranslateLanguage.JAPANESE to TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()),
            TranslateLanguage.KOREAN to TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()),
        )
        val tasks = readers.map { it.second.process(image) }
        Tasks.whenAllComplete(tasks).addOnCompleteListener(this) {
            var bestLanguage = TranslateLanguage.ENGLISH
            var best: Text? = null
            var bestScore = 0f
            tasks.forEachIndexed { index, task ->
                if (task.isSuccessful) {
                    val score = score(task.result)
                    log("글자 인식 ${readers[index].first}: ${"%.1f".format(score)}")
                    if (score > bestScore) {
                        bestScore = score
                        best = task.result
                        bestLanguage = readers[index].first
                    }
                } else {
                    log("글자 인식 ${readers[index].first} 실패: ${task.exception?.message}")
                }
            }
            readers.forEach { it.second.close() }
            val blocks = best?.textBlocks.orEmpty()
                .map { it.text.replace("\n", " ").trim() }
                .filter { it.isNotEmpty() }
            if (blocks.isEmpty()) {
                showResult("사진에서 글자를 찾지 못했습니다. 더 가까이서 다시 찍어보세요.")
            } else {
                findLanguage(blocks, bestLanguage)
            }
        }
    }

    /** Longer text that the reader is sure about scores higher. */
    private fun score(text: Text): Float =
        text.textBlocks.flatMap { it.lines }.map { it.text.length * it.confidence }.sum()

    private fun findLanguage(blocks: List<String>, guess: String) {
        val identifier = LanguageIdentification.getClient()
        identifier.identifyLanguage(blocks.joinToString(" ")).addOnCompleteListener(this) { task ->
            identifier.close()
            val tag = if (task.isSuccessful) task.result else null
            val language = tag?.takeIf { it != "und" }?.let { TranslateLanguage.fromLanguageTag(it) } ?: guess
            log("언어: $language (판별 $tag)")
            if (language == TranslateLanguage.KOREAN) {
                showResult(blocks.joinToString("\n"))
            } else {
                translate(blocks, language)
            }
        }
    }

    private fun translate(blocks: List<String>, language: String) {
        setResult("번역 중… (이 언어를 처음 쓰면 언어 파일을 받느라 조금 걸립니다)")
        translator?.close()
        val client = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(language)
                .setTargetLanguage(TranslateLanguage.KOREAN)
                .build()
        )
        translator = client
        client.downloadModelIfNeeded().addOnCompleteListener(this) { download ->
            if (!download.isSuccessful) {
                showResult("언어 파일을 받지 못했습니다. 인터넷을 확인하세요.\n\n[원문]\n${blocks.joinToString("\n")}", false)
                log("언어 파일 오류: ${download.exception?.message}")
            } else {
                val tasks = blocks.map { client.translate(it) }
                Tasks.whenAllComplete(tasks).addOnCompleteListener(this) {
                    val lines = tasks.mapIndexed { index, task ->
                        if (task.isSuccessful) task.result else blocks[index]
                    }
                    val korean = lines.joinToString("\n")
                    showResult(korean)
                    tvResult.append("\n\n[원문]\n${blocks.joinToString("\n")}")
                }
            }
        }
    }

    private fun showResult(text: String, speak: Boolean = true) {
        btnRead.isEnabled = true
        setResult(text)
        if (speak && ttsReady) {
            say(text)
        }
    }

    /** Hands the photo to the Claude app, which uses the person's own sign-in. */
    private fun askClaude() {
        val file = photoFile ?: return
        val uri = FileProvider.getUriForFile(this, FILE_AUTHORITY, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("photo", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent(send).setPackage(CLAUDE_PACKAGE))
        } catch (e: ActivityNotFoundException) {
            log("Claude 앱을 바로 열지 못해 공유 창을 엽니다")
            startActivity(Intent.createChooser(send, "사진 보낼 앱"))
        }
    }

    // ---- Voice commands ----

    private val speechListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) = speechEnded()
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = speechEnded()
        override fun onStop(utteranceId: String?, interrupted: Boolean) = speechEnded()
    }

    private fun speechEnded() {
        handler.post {
            speaking = tts?.isSpeaking == true
            if (!speaking && (handsFree || expectCommand)) scheduleListening()
        }
    }

    /** Speaks through the current audio output and pauses listening meanwhile. */
    private fun say(text: String) {
        if (!ttsReady) return
        speaking = true
        handler.removeCallbacks(listenAgain)
        if (listening) recognizer?.cancel()
        listening = false
        val result = tts?.speak(text.take(MAX_SPEECH), TextToSpeech.QUEUE_FLUSH, null, "say")
        if (result != TextToSpeech.SUCCESS) speechEnded()
    }

    private fun askMicrophone(then: () -> Unit) {
        PermissionHelper.requestRecordAudio(this) { granted ->
            when {
                !granted -> tvStatus.text = "마이크 권한을 허용해야 합니다."
                !SpeechRecognizer.isRecognitionAvailable(this) ->
                    tvStatus.text = "폰에 음성 인식이 없습니다. Google 앱을 확인하세요."
                else -> then()
            }
        }
    }

    private fun listenOnce() {
        expectCommand = true
        tvStatus.text = "말씀하세요. 예: 강남역 가는 길 알려줘"
        startListening()
    }

    private fun startHandsFree() {
        handsFree = true
        btnHandsFree.text = HANDS_FREE_ON
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvStatus.text = "\"헤이 클로드\"라고 불러보세요"
        startListening()
    }

    private fun stopHandsFree() {
        handsFree = false
        expectCommand = false
        btnHandsFree.text = HANDS_FREE_OFF
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacks(listenAgain)
        recognizer?.cancel()
        listening = false
        tvStatus.text = "듣기를 멈췄습니다"
    }

    private fun scheduleListening() {
        handler.removeCallbacks(listenAgain)
        handler.postDelayed(listenAgain, 400L)
    }

    private fun startListening() {
        if (listening || speaking || !visible || !(handsFree || expectCommand)) return
        val current = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(recognitionListener)
            recognizer = it
        }
        listening = true
        current.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
        )
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            listening = false
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    if (expectCommand && !handsFree) tvStatus.text = "못 들었습니다. 다시 눌러 주세요."
                    expectCommand = false
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    stopHandsFree()
                    tvStatus.text = "마이크 권한을 허용해야 합니다."
                    return
                }
                SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    // Start over with a fresh recognizer
                    recognizer?.destroy()
                    recognizer = null
                }
                else -> {
                    log("음성 인식 오류: $error")
                    expectCommand = false
                }
            }
            if (handsFree) handler.postDelayed(listenAgain, 1_000L)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            onHeard(heard)
            if (handsFree) scheduleListening()
        }
    }

    private fun onHeard(heard: List<String>) {
        val first = heard.firstOrNull() ?: return
        val called = heard.firstNotNullOfOrNull { VoiceCommand.afterWakeWord(it) }
        val command = when {
            called != null -> called
            expectCommand -> first
            else -> return
        }
        log("들은 말: $first")
        if (command.isBlank()) {
            expectCommand = true
            tvStatus.text = "네, 말씀하세요"
            say("네")
            return
        }
        expectCommand = false
        VoiceCommand.parse(command)?.let { run(it) }
    }

    private fun run(command: VoiceCommand) {
        when (command) {
            is VoiceCommand.Route -> openRoute(command)
            is VoiceCommand.OpenApp -> openApp(command.name)
            is VoiceCommand.AskClaude -> {
                tvStatus.text = "Claude에게: ${command.question}"
                sendTextToClaude(command.question)
            }
            VoiceCommand.QuickPhoto -> takePhoto()
            VoiceCommand.OriginalPhoto -> confirmOriginal()
            VoiceCommand.ReadText -> withFreshPhoto { readText() }
            VoiceCommand.ShowPhotoToClaude -> withFreshPhoto { askClaude() }
            VoiceCommand.Home -> startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            VoiceCommand.StopListening -> stopHandsFree()
        }
    }

    /** Uses a photo from the last minute, or takes a new one first. */
    private fun withFreshPhoto(action: () -> Unit) {
        if (photo != null && SystemClock.elapsedRealtime() - photoAt < 60_000L) {
            action()
            return
        }
        if (capturing || originalBusy) return
        takePhoto()
        if (capturing) afterPhoto = action else say("안경이 연결되지 않았습니다")
    }

    private fun openRoute(route: VoiceCommand.Route) {
        val place = Uri.encode(route.destination)
        val (link, packageName) = when (route.service) {
            VoiceCommand.MapService.GOOGLE ->
                "https://www.google.com/maps/dir/?api=1&destination=$place" to "com.google.android.apps.maps"
            VoiceCommand.MapService.NAVER ->
                "nmap://search?query=$place&appname=${this.packageName}" to "com.nhn.android.nmap"
            VoiceCommand.MapService.KAKAO ->
                "kakaomap://search?q=$place" to "net.daum.android.map"
        }
        tvStatus.text = "${route.destination} 가는 길을 엽니다"
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(link))
        try {
            startActivity(Intent(view).setPackage(packageName))
        } catch (e: ActivityNotFoundException) {
            say("지도 앱이 설치되어 있지 않습니다")
            log("지도 앱 없음: $packageName")
        }
    }

    private fun openApp(name: String) {
        val wanted = plain(name)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcher, 0)
            .map { plain(it.loadLabel(packageManager).toString()) to it.activityInfo.packageName }
        val target = VoiceCommand.APP_ALIASES[wanted]?.takeIf { alias -> apps.any { it.second == alias } }
            ?: apps.firstOrNull { it.first == wanted }?.second
            ?: apps.filter { it.first.length >= 2 && (it.first.contains(wanted) || wanted.contains(it.first)) }
                .minByOrNull { kotlin.math.abs(it.first.length - wanted.length) }?.second
        val intent = target?.let { packageManager.getLaunchIntentForPackage(it) }
        if (intent == null) {
            tvStatus.text = "\"$name\" 앱을 찾지 못했습니다"
            say("$name 앱을 찾지 못했습니다")
        } else {
            tvStatus.text = "$name 여는 중"
            startActivity(intent)
        }
    }

    private fun plain(text: String) = text.lowercase(Locale.ROOT).filterNot { it.isWhitespace() }

    private fun sendTextToClaude(question: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, question)
        }
        try {
            startActivity(Intent(send).setPackage(CLAUDE_PACKAGE))
        } catch (e: ActivityNotFoundException) {
            say("클로드 앱을 열지 못했습니다")
            log("Claude 앱을 열지 못함")
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (handsFree) scheduleListening()
    }

    override fun onStop() {
        // Android does not let a hidden screen keep using the microphone
        visible = false
        expectCommand = false
        handler.removeCallbacks(listenAgain)
        recognizer?.cancel()
        listening = false
        super.onStop()
    }

    private fun testVoice() {
        if (!ttsReady) {
            log("음성 읽기가 준비되지 않았습니다")
            return
        }
        say("안녕하세요. 안경에서 소리가 들리나요?")
        log("음성 재생 요청함")
    }

    private fun showDeviceInfo() {
        val abMate = sdk ?: return
        val repository = abMate.abMateManager.getRepository()
        log("모델: ${repository.glassDeviceModel.value}")
        log("펌웨어: ${repository.deviceFirmwareVersion.value}")
        log("빠른 사진 화질 설정: ${repository.glassResolution.value}")
        log("실시간 영상 지원: ${wearKit.cameraAbility.compat.isSupportLive()}")
        log("와이파이 영상 지원: ${wearKit.fileAbility.compat.isSupportRtsp()}")
        log("파일 받기 지원: ${wearKit.fileAbility.compat.isSupport()}")
        log("기능 코드: ${hex(repository.glassAbility.value)} / ${hex(repository.hardwareAbility.value)}")
    }

    private fun hex(data: ByteArray?): String =
        data?.joinToString("") { "%02X".format(it) } ?: "없음"

    private fun copyLog() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("glasses", tvLog.text))
        toast("복사했습니다")
    }

    private fun log(text: String) {
        tvLog.append(text + "\n")
    }

    override fun onDestroy() {
        handler.removeCallbacks(timeout)
        detachGlasses()
        stateDisposable?.dispose()
        handler.removeCallbacks(startPull)
        pullDisposable?.dispose()
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        tts?.shutdown()
        translator?.close()
        super.onDestroy()
    }

    companion object {
        private val BACKGROUND = Color.parseColor("#F3F5F4")
        private val CARD = Color.WHITE
        private val LINE = Color.parseColor("#D3DAD7")
        private val INK = Color.parseColor("#14201C")
        private val MUTED = Color.parseColor("#54635D")
        private val ACCENT = Color.parseColor("#0F5C4C")
        private val WARNING = Color.parseColor("#A33B20")
        private val FAVORITES = listOf(
            "구글 지도" to "com.google.android.apps.maps",
            "네이버 지도" to "com.nhn.android.nmap",
            "구글 번역" to "com.google.android.apps.translate",
            "Claude" to "com.anthropic.claude",
            "카카오톡" to "com.kakao.talk",
            "유튜브" to "com.google.android.youtube",
        )
        private const val HANDS_FREE_OFF = "\"헤이 클로드\" 대기 켜기"
        private const val HANDS_FREE_ON = "\"헤이 클로드\" 대기 끄기"
        private const val CLAUDE_PACKAGE = "com.anthropic.claude"
        private const val FILE_AUTHORITY = "com.topstep.wearkit.sample.fileprovider"
        private const val MIN_OCR_SIDE = 1280
        private const val MAX_SPEECH = 3500
        private const val ORIGINAL_LABEL = "고화질 사진"
        private const val BEST_RESOLUTION = 3
        private const val SAVE_WAIT_MS = 5_000L
        private const val TIMEOUT_MS = 20_000L
        private const val STATUS_END = 0
        private const val STATUS_SENDING = 1
        private const val STATUS_NO_SPACE = 0xFE
        private const val STATUS_BT_ERROR = 0xFF
    }
}
