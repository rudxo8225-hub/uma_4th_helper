package com.example.uma_4th_helper

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

class OverlayService : Service() {

    private var windowManager: WindowManager? = null
    private val activeBadgeViews = mutableListOf<TextView>()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val handler = Handler(Looper.getMainLooper())

    private val textRecognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    private val tierDatabase = mutableMapOf<String, String>()

    // 디바이스 전체 화면 너비를 저장할 변수
    private var screenWidth = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d("UMA_OCR_TEST", "🔄 Service onCreate() 호출됨")

        loadTierJsonData()
        createNotificationChannel()

        val notification = NotificationCompat.Builder(this, "uma_helper_channel")
            .setContentTitle("uma_4th_helper 작동 중")
            .setContentText("게임 화면을 실시간으로 분석하고 있습니다.")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .build()

        startForeground(1, notification)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    private fun loadTierJsonData() {
        try {
            val assetManager = resources.assets
            val inputStream = assetManager.open("uma_tiers.json")
            val reader = BufferedReader(InputStreamReader(inputStream))
            val stringBuilder = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                stringBuilder.append(line)
            }
            reader.close()

            val jsonObject = JSONObject(stringBuilder.toString())
            val jsonArray = jsonObject.getJSONArray("tiers")

            for (i in 0 until jsonArray.length()) {
                val item = jsonArray.getJSONObject(i)
                val name = item.getString("name").replace(" ", "")
                val tier = item.getString("tier")
                tierDatabase[name] = tier
            }
            Log.d("UMA_OCR_TEST", "📂 JSON 데이터 로드 완료! 총 ${tierDatabase.size}개 소양 맵핑 완료.")
        } catch (e: Exception) {
            Log.e("UMA_OCR_TEST", "🚨 JSON 데이터 파싱 실패: ${e.message}", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = intent?.getParcelableExtra<Intent>("DATA")

        if (resultCode == Activity.RESULT_OK && data != null) {
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    setupScreenCapture(resultCode, data)
                } catch (e: Exception) {
                    Log.e("UMA_OCR_TEST", "🚨 캡처 실행 중 예외 발생: ${e.message}", e)
                }
            }, 100)
        }
        return START_NOT_STICKY
    }

    private fun setupScreenCapture(resultCode: Int, data: Intent) {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpManager.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { Log.d("UMA_OCR_TEST", "🛑 MediaProjection 종료") }
        }, Handler(Looper.getMainLooper()))

        val metrics = DisplayMetrics()
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels // 📐 화면 전체 가로 픽셀값 확보
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        imageReader = ImageReader.newInstance(screenWidth, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "CapturingStuff", screenWidth, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )

        handler.post(object : Runnable {
            override fun run() {
                startOCRProcessing()
                handler.postDelayed(this, 2000)
            }
        })
    }

    private fun startOCRProcessing() {
        val image = imageReader?.acquireLatestImage() ?: return

        try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val bitmap = Bitmap.createBitmap(image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)

            val inputImage = InputImage.fromBitmap(bitmap, 0)

            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    clearOldBadges()

                    val fullScreenText = visionText.text.replace(" ", "")
                    val isSelectionWindow = fullScreenText.contains("소양습득") || fullScreenText.contains("소양")

                    if (!isSelectionWindow) {
                        return@addOnSuccessListener
                    }

                    val processedLinesY = mutableListOf<Int>()

                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val detectedText = line.text.replace(" ", "")
                            if (detectedText.length < 2 || detectedText.contains("소양") || detectedText == "결정") continue

                            var bestMatchName = ""
                            var bestMatchTier = ""
                            var maxSimilarity = 0.0

                            for ((skillName, tierInfo) in tierDatabase) {
                                val similarity = calculateSimilarity(detectedText, skillName)
                                if (similarity > maxSimilarity) {
                                    maxSimilarity = similarity
                                    bestMatchName = skillName
                                    bestMatchTier = tierInfo
                                }
                            }

                            if (maxSimilarity >= 0.75 && bestMatchName.isNotEmpty()) {
                                val boundingBox = line.boundingBox ?: continue
                                val centerY = boundingBox.centerY()

                                if (processedLinesY.any { Math.abs(it - centerY) < 40 }) continue
                                processedLinesY.add(centerY)

                                val pureTier = bestMatchTier.split(" ")[0]

                                val tierColor = when (pureTier) {
                                    "S" -> Color.parseColor("#FFD700")
                                    "A" -> Color.parseColor("#FF4500")
                                    "B" -> Color.parseColor("#DA70D6")
                                    "C" -> Color.parseColor("#1E90FF")
                                    else -> Color.parseColor("#888888")
                                }

                                // 🎯 오정렬 튜닝: 스킬 카드 우측 흰색 정중앙 영역의 기준 좌표 연산
                                // 우측 끝 마진(약 100px)과 인게임 카드 디자인 여백을 고려하여 화면 전체 폭 대비 78~80% 지점에 위치하도록 유도
                                val optimalX = (screenWidth * 0.79).toInt()

                                // 스킬명 가로 높이 대비 효과 텍스트 박스 높이의 중앙을 겨냥하도록 Y축 보정 (+35px)
                                val optimalY = boundingBox.top - 95

                                createTierBadge(pureTier, tierColor, optimalX, optimalY)
                            }
                        }
                    }
                }
        } catch (e: Exception) {
            Log.e("UMA_OCR_TEST", "🚨 예외 발생: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun createTierBadge(tierText: String, color: Int, xOffset: Int, yOffset: Int) {
        val badgeView = TextView(this).apply {
            text = tierText
            setTextColor(color)
            textSize = 26f // 흰 배경 위에서 눈에 잘 띄도록 폰트 크기 미세 상향
            setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
            setBackgroundColor(Color.TRANSPARENT)
            gravity = Gravity.CENTER // 문자 자체 중앙 정렬
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = xOffset
            y = yOffset
        }

        try {
            windowManager?.addView(badgeView, params)
            activeBadgeViews.add(badgeView)
        } catch (e: Exception) {
            Log.e("UMA_OCR_TEST", "🚨 뱃지 뷰 추가 실패: ${e.message}")
        }
    }

    private fun clearOldBadges() {
        for (view in activeBadgeViews) {
            try {
                windowManager?.removeView(view)
            } catch (e: Exception) {
                // 이미 해제된 뷰 무시
            }
        }
        activeBadgeViews.clear()
    }

    private fun calculateSimilarity(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0

        var cost = IntArray(s2.length + 1) { it }
        var newCost = IntArray(s2.length + 1)

        for (i in 1..s1.length) {
            newCost[0] = i
            for (j in 1..s2.length) {
                val match = if (s1[i - 1] == s2[j - 1]) 0 else 1
                val costReplace = cost[j - 1] + match
                val costInsert = cost[j] + 1
                val costDelete = newCost[j - 1] + 1

                newCost[j] = minOf(costReplace, costInsert, costDelete)
            }
            val swap = cost
            cost = newCost
            newCost = swap
        }

        val maxLength = maxOf(s1.length, s2.length)
        return (maxLength - cost[s2.length]).toDouble() / maxLength
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                "uma_helper_channel",
                "Uma 4th Helper Service Channel",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(serviceChannel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        clearOldBadges()
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
    }
}