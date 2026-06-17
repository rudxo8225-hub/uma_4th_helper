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
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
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

    // 플로팅 아이콘 및 현황판 뷰 객체
    private var floatingIconView: ImageView? = null
    private var statusPopupView: LinearLayout? = null
    private var isPopupOpen = false

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val handler = Handler(Looper.getMainLooper())

    private val textRecognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())

    // 소양 데이터 구조체 정의
    data class SkillInfo(val name: String, val tier: String, val legend: String)
    private val tierDatabase = mutableMapOf<String, SkillInfo>()

    // 유저가 육성 중 확정 획득한 소양 명단 (중복 방지 Set)
    private val selectedSkills = mutableSetOf<String>()

    private var screenWidth = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d("UMA_OCR_TEST", "🔄 Service onCreate() 호출됨")

        loadTierJsonData()
        createNotificationChannel()

        val notification = NotificationCompat.Builder(this, "uma_helper_channel")
            .setContentTitle("uma_4th_helper 작동 중")
            .setContentText("게임 화면 실시간 분석 및 플로팅 메뉴 활성화")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .build()

        startForeground(1, notification)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        // 서비스 시작 시 화면에 움직이는 플로팅 버튼 생성
        initFloatingIcon()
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
                if (jsonArray.isNull(i)) continue

                val item = jsonArray.getJSONObject(i)
                val name = item.getString("name").replace(" ", "")
                val tier = item.getString("tier")
                val legend = item.getString("legend")
                tierDatabase[name] = SkillInfo(name, tier, legend)
            }
            Log.d("UMA_OCR_TEST", "📂 JSON 데이터 로드 완료! 총 ${tierDatabase.size}개 소양 빌드 완료.")
        } catch (e: Exception) {
            Log.e("UMA_OCR_TEST", "🚨 JSON 데이터 파싱 실패: ${e.message}", e)
        }
    }

    /**
     * 1. 화면 어디든 드래그해서 이동 가능한 플로팅 아이콘 초기화
     */
    private fun initFloatingIcon() {
        floatingIconView = ImageView(this).apply {
            // 안드로이드 기본 기본 톱니바퀴 아이콘 활용 (원하는 이미지 리소스로 변경 가능)
            setImageResource(android.R.drawable.ic_menu_manage)
            setBackgroundColor(Color.parseColor("#CC1E90FF")) // 반투명 푸른색 원형 배경느낌
            setPadding(20, 20, 20, 20)
        }

        val params = WindowManager.LayoutParams(
            120, 120, // 아이콘 크기 (픽셀)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 50
            y = 300
        }

        // 터치 드래그 이동 로직 주입
        floatingIconView?.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        windowManager?.updateViewLayout(floatingIconView, params)
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        // 움직임 차이가 미미하면 '클릭'으로 간주하여 팝업 띄움
                        val diffX = Math.abs(event.rawX - initialTouchX)
                        val diffY = Math.abs(event.rawY - initialTouchY)
                        if (diffX < 10 && diffY < 10) {
                            toggleStatusPopup()
                        }
                        return true
                    }
                }
                return false
            }
        })

        windowManager?.addView(floatingIconView, params)
    }

    /**
     * 2. 플로팅 아이콘 클릭 시 고티어(S, A) 획득 현황판을 토글(켬/끔)하는 메서드
     */
    private fun toggleStatusPopup() {
        if (isPopupOpen) {
            removeStatusPopup()
        } else {
            showStatusPopup()
        }
    }

    private fun showStatusPopup() {
        // 1. 전체 팝업을 감싸는 최상위 레이아웃 (어두운 반투명 배경)
        statusPopupView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F51A1A1A")) // 깊은 다크그레이
            setPadding(40, 40, 40, 40)
        }

        // 2. 타이틀 텍스트
        val titleView = TextView(this).apply {
            text = "📋 시나리오 소양 전체 현황 리스트"
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 20)
        }
        statusPopupView?.addView(titleView)

        // 3. 소양 리스트용 스크롤뷰 배치
        val scrollView = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1200 // 현황판 최대 높이 (픽셀)
            )
        }

        // 스크롤뷰 내부에 들어갈 컨텐츠 컨테이너
        val scrollContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 레전드 그룹 및 그룹별 고유 색상 설정
        val legends = listOf("세인트 라이트", "스피드 심볼리", "하이세이코")
        val colors = listOf("#4DA6FF", "#5CD65C", "#FF80AA") // 파랑, 초록, 분홍

        // 랭크의 내림차순(S->A->B->C->D) 비교를 위한 가중치 매핑 맵
        val rankWeight = mapOf('S' to 5, 'A' to 4, 'B' to 3, 'C' to 2, 'D' to 1)

        for (i in legends.indices) {
            val legendName = legends[i]

            // 4. 레전드 대분류 헤더 생성
            val legendHeader = TextView(this).apply {
                text = "\n🌟 $legendName"
                setTextColor(Color.parseColor(colors[i]))
                textSize = 18f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 15, 0, 15)
            }
            scrollContainer.addView(legendHeader)

            // 5. 전체 DB에서 해당 레전드에 속하는 소양들을 필터링하고 다중 정렬 적용
            val targetSkills = tierDatabase.values.filter { it.legend == legendName }
                .sortedWith(
                    // [정렬 1순위] 별 개수 추출 후 내림차순 (★3 -> ★2 -> ★1)
                    compareByDescending<SkillInfo> { skill ->
                        val match = Regex("★(\\d+)").find(skill.tier)
                        match?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    }.thenByDescending { skill ->
                        // [정렬 2순위] 랭크 알파벳 가중치 기준으로 내림차순 (S -> A -> B -> C -> D)
                        val firstChar = skill.tier.firstOrNull() ?: 'D'
                        rankWeight[firstChar] ?: 0
                    }
                )

            // 이전 아이템의 별 개수를 저장할 변수 (공백 한 줄 추가용)
            var lastStarCount = -1

            for (skill in targetSkills) {
                // 현재 스킬의 별 개수 파악
                val currentStarMatch = Regex("★(\\d+)").find(skill.tier)
                val currentStarCount = currentStarMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

                // 🎯 이전 스킬의 별 개수와 다르고, 첫 시작이 아니라면(즉, 3개짜리가 끝나고 2개짜리가 시작될 때 등) 한 줄 여유를 둡니다.
                if (lastStarCount != -1 && lastStarCount != currentStarCount) {
                    val spacerView = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            25 // 한 줄 여유 공간의 높이 (픽셀 단위, 필요에 따라 조절 가능)
                        )
                    }
                    scrollContainer.addView(spacerView)
                }
                lastStarCount = currentStarCount

                // 현재 유저가 이 소양을 획득했는지 확인
                val isAcquired = selectedSkills.contains(skill.name)

                // 획득 여부에 따른 이모지 및 색상 분기
                val statusEmoji = if (isAcquired) "✅ [획득]" else "❌ [미획득]"
                val statusColor = if (isAcquired) "#FFD700" else "#AAAAAA" // 골드색 또는 흐린 회색

                // 🎯 "★별갯수 (X Rank) 스킬이름 획득여부" 형식으로 문자열 조립 (★3, ★2 형태로 변경)
                val pureRank = skill.tier.split(" ")[0]
                val starString = "★$currentStarCount" // ◀ 기존 ★.repeat() 대신 ★3, ★2 형태로 직관적으로 결합

                // 소양 상세 정보 텍스트 한 줄 생성
                val skillRow = TextView(this).apply {
                    // 출력 형태 예시: "  • ★3 (S Rank) 모여드는이상  ✅ [획득]"
                    text = "  • $starString ($pureRank) ${skill.name}  $statusEmoji"
                    setTextColor(Color.parseColor(statusColor))
                    textSize = 14f
                    setPadding(20, 8, 10, 8)
                }
                scrollContainer.addView(skillRow)
            }
        }

        // 컨테이너를 스크롤뷰에 장착하고, 스크롤뷰를 메인 팝업에 추가
        scrollView.addView(scrollContainer)
        statusPopupView?.addView(scrollView)

        // 6. 하단 닫기 버튼 배치
        val closeButton = Button(this).apply {
            text = "현황판 닫기"
            setOnClickListener { removeStatusPopup() }
        }
        statusPopupView?.addView(closeButton)

        // WindowManager에 팝업 뷰 최종 등록
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        windowManager?.addView(statusPopupView, params)
        isPopupOpen = true
    }

    private fun removeStatusPopup() {
        if (statusPopupView != null) {
            windowManager?.removeView(statusPopupView)
            statusPopupView = null
        }
        isPopupOpen = false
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

        val metrics = DisplayMetrics()
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        imageReader = ImageReader.newInstance(screenWidth, height, PixelFormat.RGBA_8888, 2)

        // 🎯 [안드로이드 14 대응 핵심 수정 포인트]
        // createVirtualDisplay를 호출하기 전에 반드시 비어있는 콜백이라도 먼저 등록해야 앱이 안 뻗습니다.
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                // 필요한 경우 미디어 프로젝션이 중지되었을 때의 리소스 정리 로직을 여기에 작성합니다.
            }
        }, Handler(Looper.getMainLooper())) // 메인 스레드 루퍼 전달

        // 🚨 필수 콜백 등록이 끝난 후, 안전하게 가상 디스플레이를 생성합니다.
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "CapturingStuff", screenWidth, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )

        // 기존 OCR 반복 실행 핸들러 로직 유지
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
                    // 모든 화이트스페이스(공백, 줄바꿈)를 제거하여 가독성 통일
                    val fullScreenText = visionText.text.replace("\\s".toRegex(), "")

                    // ------------------------------------------------------------------------
                    // 1. [목록 화면] '습득한 소양 목록' 창 감지 시 전체 데이터 동기화
                    // ------------------------------------------------------------------------
                    val isAlreadyAcquiredWindow = fullScreenText.contains("습득한소양목록") ||
                            (fullScreenText.contains("소양상세") && fullScreenText.contains("합계효과량"))

                    if (isAlreadyAcquiredWindow) {
                        clearOldBadges() // 목록창에서는 뱃지를 그리지 않음

                        for (block in visionText.textBlocks) {
                            for (line in block.lines) {
                                val detectedText = line.text.replace("\\s".toRegex(), "")
                                if (detectedText.length < 2 || detectedText.contains("소양") || detectedText.contains("효과량") || detectedText == "닫기") continue

                                var bestMatchName = ""
                                var maxSimilarity = 0.0

                                for ((skillName, _) in tierDatabase) {
                                    val similarity = calculateSimilarity(detectedText, skillName)
                                    if (similarity > maxSimilarity) {
                                        maxSimilarity = similarity
                                        bestMatchName = skillName
                                    }
                                }

                                if (maxSimilarity >= 0.75 && bestMatchName.isNotEmpty()) {
                                    if (!selectedSkills.contains(bestMatchName)) {
                                        selectedSkills.add(bestMatchName)
                                        Log.d("UMA_FLOATING_SYNC", "✅ [목록 동기화 성공] 획득 확인: $bestMatchName")
                                    }
                                }
                            }
                        }
                        return@addOnSuccessListener
                    }

                    // ------------------------------------------------------------------------
                    // 2. [선택 화면] '소양 습득' 창 감지 시 우측에 실시간 등급 표시
                    // ------------------------------------------------------------------------
                    val isSelectionWindow = fullScreenText.contains("소양습득") ||
                            fullScreenText.contains("습득할소양을선택")

                    if (!isSelectionWindow) {
                        clearOldBadges()
                        return@addOnSuccessListener
                    }

                    clearOldBadges()
                    val processedLinesY = mutableListOf<Int>()

                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val detectedText = line.text.replace("\\s".toRegex(), "")

                            if (detectedText.length < 2 ||
                                detectedText.contains("소양습득") ||
                                detectedText.contains("선택해주세요") ||
                                detectedText == "결정" ||
                                detectedText.contains("SKIP")) continue

                            var bestMatchName = ""
                            var maxSimilarity = 0.0

                            // 🎯 [교정] 데이터베이스 전수조사를 통해 온전한 최적 매칭명 확정
                            for ((skillName, _) in tierDatabase) {
                                val similarity = calculateSimilarity(detectedText, skillName)
                                if (similarity > maxSimilarity) {
                                    maxSimilarity = similarity
                                    bestMatchName = skillName
                                }
                            }

                            // 🎯 [교정] 루프가 완벽히 끝난 시점에서 확정된 이름으로만 연산 진행
                            if (maxSimilarity >= 0.75 && bestMatchName.isNotEmpty()) {
                                val boundingBox = line.boundingBox ?: continue
                                val centerY = boundingBox.centerY()

                                // Y축 중복 방지 (오차범위 80px)
                                if (processedLinesY.any { Math.abs(it - centerY) < 80 }) continue
                                processedLinesY.add(centerY)

                                val skillInfo = tierDatabase[bestMatchName] ?: continue
                                val pureTier = skillInfo.tier.split(" ")[0] // "S Rank" -> "S"

                                val tierColor = when (pureTier) {
                                    "S" -> Color.parseColor("#FFD700")
                                    "A" -> Color.parseColor("#FF4500")
                                    "B" -> Color.parseColor("#DA70D6")
                                    "C" -> Color.parseColor("#1E90FF")
                                    else -> Color.parseColor("#888888")
                                }

                                val optimalX = (screenWidth * 0.84).toInt()
                                val optimalY = boundingBox.top - 100

                                // 등급 뱃지 생성
                                createTierBadge(pureTier, tierColor, optimalX, optimalY)

                                // 실시간 선택창 상단 슬롯 추적 보조 로직
                                if (fullScreenText.contains("현재습득한소양") &&
                                    fullScreenText.indexOf(detectedText) < fullScreenText.indexOf("습득할소양")) {
                                    if (!selectedSkills.contains(bestMatchName)) {
                                        selectedSkills.add(bestMatchName)
                                    }
                                }
                            }
                        }
                    }
                }
                .addOnFailureListener { e ->
                    Log.e("UMA_OCR_TEST", "🚨 MLKit OCR 내부 분석 에러: ${e.message}")
                }
        } catch (e: Exception) {
            Log.e("UMA_OCR_TEST", "🚨 이미지 프로세싱 스레드 치명적 예외: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun createTierBadge(tierText: String, color: Int, xOffset: Int, yOffset: Int) {
        val badgeView = TextView(this).apply {
            text = tierText
            setTextColor(color)
            textSize = 26f
            setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
            setBackgroundColor(Color.TRANSPARENT)
            gravity = Gravity.CENTER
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
            // 구조적 무시
        }
    }

    private fun clearOldBadges() {
        for (view in activeBadgeViews) {
            try { windowManager?.removeView(view) } catch (e: Exception) {}
        }
        activeBadgeViews.clear()
    }

    private fun calculateSimilarity(s1: String, s2: String): Double {
        if (s1 == s2) return 1.0
        if (s1.isEmpty() || s2.isEmpty()) return 0.0

        val cost = IntArray(s2.length + 1) { it }
        val newCost = IntArray(s2.length + 1)

        for (i in 1..s1.length) {
            newCost[0] = i
            for (j in 1..s2.length) {
                val match = if (s1[i - 1] == s2[j - 1]) 0 else 1
                val costReplace = cost[j - 1] + match
                val costInsert = cost[j] + 1
                val costDelete = newCost[j - 1] + 1

                newCost[j] = minOf(costReplace, costInsert, costDelete)
            }
            System.arraycopy(newCost, 0, cost, 0, cost.size)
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
        removeStatusPopup()
        if (floatingIconView != null) {
            windowManager?.removeView(floatingIconView)
        }
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
    }
}