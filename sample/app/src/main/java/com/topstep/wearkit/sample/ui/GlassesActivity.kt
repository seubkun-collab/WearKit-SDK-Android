package com.topstep.wearkit.sample.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Observer
import com.bluetrum.devicemanager.models.AIPicPackage
import com.topstep.wearkit.abmate.apis.AbMateSDK
import com.topstep.wearkit.apis.model.core.WKConnectorState
import com.topstep.wearkit.sample.MyApplication
import com.topstep.wearkit.sample.ui.base.BaseActivity
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.Disposable
import java.io.ByteArrayOutputStream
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
    private lateinit var tvLog: TextView
    private lateinit var ivPhoto: ImageView
    private lateinit var btnPhoto: Button

    private val buffer = ByteArrayOutputStream()
    private var capturing = false
    private var startedAt = 0L
    private var packets = 0
    private var picDisposable: Disposable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // The library delivers every piece on the main thread with setValue()
    private val picObserver = Observer<AIPicPackage?> { onPicture("A", it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.title = "내 안경"
        buildUi()

        val abMate = sdk
        if (abMate == null) {
            tvStatus.text = "안경이 연결되지 않았습니다. 뒤로 가서 다시 연결하세요."
            btnPhoto.isEnabled = false
        } else {
            val repository = abMate.abMateManager.getRepository()
            repository.aiPicPackage.observeForever(picObserver)
            picDisposable = repository.cameraPicPackage
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe({ onPicture("B", it) }, { log("수신 오류: ${it.message}") })
            showDeviceInfo()
        }

        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.KOREAN
            } else {
                log("음성 읽기를 시작하지 못함: $status")
            }
        }
    }

    private fun buildUi() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        tvStatus = TextView(this).apply {
            textSize = 18f
            text = "준비됨"
        }
        btnPhoto = Button(this).apply {
            text = "사진 찍어 폰으로 받기"
            textSize = 18f
            setOnClickListener { takePhoto() }
        }
        ivPhoto = ImageView(this).apply {
            adjustViewBounds = true
            setBackgroundColor(Color.LTGRAY)
            minimumHeight = pad * 12
        }
        val btnVoice = Button(this).apply {
            text = "안경 소리 시험"
            setOnClickListener { testVoice() }
        }
        val btnCopy = Button(this).apply {
            text = "결과 글자 복사"
            setOnClickListener { copyLog() }
        }
        tvLog = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
        }
        val wide = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        listOf(tvStatus, btnPhoto, ivPhoto, btnVoice, btnCopy, tvLog).forEach {
            root.addView(it, LinearLayout.LayoutParams(wide))
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun takePhoto() {
        val abMate = sdk
        if (abMate == null || wearKit.connector.getConnectorState() != WKConnectorState.CONNECTED) {
            tvStatus.text = "안경 연결이 끊겼습니다. 뒤로 가서 다시 연결하세요."
            return
        }
        if (capturing) return
        capturing = true
        buffer.reset()
        packets = 0
        startedAt = SystemClock.elapsedRealtime()
        btnPhoto.isEnabled = false
        ivPhoto.setImageDrawable(null)
        tvStatus.text = "안경에 촬영을 요청했습니다…"
        handler.postDelayed(timeout, TIMEOUT_MS)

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
        if (bitmap != null) ivPhoto.setImageBitmap(bitmap)
        tvStatus.text = when {
            error != null -> error
            bitmap != null -> "성공! ${bitmap.width}×${bitmap.height}, ${"%.1f".format(seconds)}초"
            bytes.isEmpty() -> "사진 내용이 비어 있습니다"
            else -> "받았지만 사진으로 열 수 없습니다"
        }
        val head = bytes.take(8).joinToString(" ") { "%02X".format(it) }
        log("${tvStatus.text} / ${"%,d".format(bytes.size)}바이트 / 시작값 $head")
        sdk?.abMateManager?.turnOffCamera(onSuccess = {}, onFail = {})
    }

    private fun testVoice() {
        if (!ttsReady) {
            log("음성 읽기가 준비되지 않았습니다")
            return
        }
        tts?.speak("안녕하세요. 안경에서 소리가 들리나요?", TextToSpeech.QUEUE_FLUSH, null, "test")
        log("음성 재생 요청함")
    }

    private fun showDeviceInfo() {
        val abMate = sdk ?: return
        val repository = abMate.abMateManager.getRepository()
        log("모델: ${repository.glassDeviceModel.value}")
        log("펌웨어: ${repository.deviceFirmwareVersion.value}")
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
        sdk?.abMateManager?.getRepository()?.aiPicPackage?.removeObserver(picObserver)
        picDisposable?.dispose()
        tts?.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TIMEOUT_MS = 20_000L
        private const val STATUS_END = 0
        private const val STATUS_SENDING = 1
        private const val STATUS_NO_SPACE = 0xFE
        private const val STATUS_BT_ERROR = 0xFF
    }
}
