package com.topstep.wearkit.sample.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Observer
import com.bluetrum.devicemanager.models.AIPicPackage
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.topstep.wearkit.abmate.apis.AbMateSDK
import com.topstep.wearkit.apis.model.core.WKConnectorState
import com.topstep.wearkit.apis.model.file.WKFileTransferEvent
import com.topstep.wearkit.sample.MyApplication
import com.topstep.wearkit.sample.ui.base.BaseActivity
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
    private lateinit var tvLog: TextView
    private lateinit var ivPhoto: ImageView
    private lateinit var btnPhoto: Button
    private lateinit var btnOriginal: Button

    private val buffer = ByteArrayOutputStream()
    private var capturing = false
    private var startedAt = 0L
    private var packets = 0
    private var picDisposable: Disposable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pullDisposable: Disposable? = null
    private var originalBusy = false
    private val startPull = Runnable { pullOriginals() }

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
            btnOriginal.isEnabled = false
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
            text = "빠른 사진 (저화질)"
            textSize = 16f
            setOnClickListener { takePhoto() }
        }
        btnOriginal = Button(this).apply {
            text = ORIGINAL_LABEL
            textSize = 18f
            setOnClickListener { if (originalBusy) stopOriginal("중지했습니다") else confirmOriginal() }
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
        listOf(tvStatus, btnOriginal, btnPhoto, ivPhoto, btnVoice, btnCopy, tvLog).forEach {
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
        if (capturing || originalBusy) return
        capturing = true
        buffer.reset()
        packets = 0
        startedAt = SystemClock.elapsedRealtime()
        btnPhoto.isEnabled = false
        ivPhoto.setImageDrawable(null)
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

    private fun confirmOriginal() {
        if (sdk == null || wearKit.connector.getConnectorState() != WKConnectorState.CONNECTED) {
            tvStatus.text = "안경 연결이 끊겼습니다. 뒤로 가서 다시 연결하세요."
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
        ivPhoto.setImageDrawable(null)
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
        val dir = File(getExternalFilesDir(null) ?: filesDir, "glasses")
        if (!dir.exists()) dir.mkdirs()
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
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
        ivPhoto.setImageBitmap(upright)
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
        sdk?.abMateManager?.getRepository()?.aiPicPackage?.removeObserver(picObserver)
        picDisposable?.dispose()
        handler.removeCallbacks(startPull)
        pullDisposable?.dispose()
        tts?.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val ORIGINAL_LABEL = "고화질로 찍어 받기"
        private const val BEST_RESOLUTION = 3
        private const val SAVE_WAIT_MS = 5_000L
        private const val TIMEOUT_MS = 20_000L
        private const val STATUS_END = 0
        private const val STATUS_SENDING = 1
        private const val STATUS_NO_SPACE = 0xFE
        private const val STATUS_BT_ERROR = 0xFF
    }
}
