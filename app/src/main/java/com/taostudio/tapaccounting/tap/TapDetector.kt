package com.taostudio.tapaccounting.tap

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.taostudio.tapaccounting.Prefs

class TapDetector(
    private val context: Context,
    private val sensorManager: SensorManager,
    private val onStateChanged: ((TapDetectionState) -> Unit)? = null,
    private val onTapAction: (tapCount: Int) -> Unit
) : SensorEventListener {

    companion object {
        private const val TAG = "TapDetector"
        private const val SAMPLING_INTERVAL_NS = 2500000L
        // Columbus/TapTap 原始实现：0 = 最快可用率，Resample3C 插值到 2.5ms 固定间隔
        private const val SENSOR_SAMPLING_PERIOD_US = 0
        // 20ms 批处理：样本仍是 400Hz（数据不变，ML 输入不受影响），
        // 但把 AP 唤醒从 ~800 次/秒降到 ~50 次/秒，避免被 ColorOS 的
        // power-check（5 分钟一次、25% CPU 阈值）判成高耗电后强停。
        // 代价：最大 20ms 额外延迟。
        private const val SENSOR_BATCHING_PERIOD_US = 20_000
        private const val TAP_THROTTLE_MS = 500L

        val TAP_SENSITIVITY_VALUES = floatArrayOf(
            0.75f, 0.53f, 0.40f, 0.25f, 0.1f, 0.05f, 0.04f, 0.03f, 0.02f, 0.01f, 0.0f
        )
    }

    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private var tap: BaseTapRT? = null

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    /**
     * 整个检测器会话共用的 TFLite 分类器。
     *
     * 原生解释器只在首次推理时创建（= 传感器回调线程），会话期间绝不重建、绝不从别的线程关闭，
     * 这是避免 `libtensorflowlite_jni.so` SIGSEGV 的关键。
     */
    private var activeClassifier: TapTfClassifier? = null

    /**
     * 运行时世代号。
     *
     * 每次重建检测器运行时递增；传感器事件携带自己的世代号，世代号对不上就直接不做推理。
     * 这样废弃运行时不会被继续使用，同时也保证 `tap` 永远不会被置空导致空指针。
     */
    @Volatile
    private var generation = 0

    @Volatile
    private var isRunning = false

    @Volatile
    var lastSensorEventTimeMillis: Long = 0L
        private set

    private var lastTapActionUptimeMs = 0L

    @Volatile
    private var tripleEnabled = false

    /** 供前台服务通知查询"现在是什么状态"。 */
    fun currentDetectionState(): TapDetectionState =
        if (isRunning) TapDetectionState.AlwaysMl else TapDetectionState.Off

    private fun emitState() {
        val callback = onStateChanged ?: return
        val state = currentDetectionState()
        try {
            callback(state)
        } catch (e: Exception) {
            Log.w(TAG, "state callback failed: ${e.message}")
        }
    }

    fun start(): Boolean {
        if (isRunning) return true

        if (accelerometer == null) {
            Log.e(TAG, "Missing accelerometer")
            return false
        }
        if (gyroscope == null) {
            Log.e(TAG, "Missing gyroscope (required for ML tap detection)")
            return false
        }

        try {
            val nnapiLowPower = Prefs.isTapNnapiLowPower(context)
            tripleEnabled = Prefs.isTapTripleEnabled(context)

            // 会话内复用同一个分类器：模型和 NNAPI 开关在一次会话里不会变，
            // 重建解释器只会凭空增加"关闭与推理并发"的窗口。
            val classifier = activeClassifier ?: TapTfClassifier(
                context.assets,
                TapModel.resolve(context).path,
                nnapiLowPower
            ).also { activeClassifier = it }

            val sensitivity = sensitivityFor()

            generation++
            tap = createTapRuntime(
                tripleEnabled = tripleEnabled,
                sensitivity = sensitivity,
                classifier = classifier
            )

            sensorThread = HandlerThread("TapSensorThread", Process.THREAD_PRIORITY_DEFAULT).apply {
                start()
                sensorHandler = Handler(looper)
            }

            registerSensors()

            isRunning = true
            lastSensorEventTimeMillis = System.currentTimeMillis()
            emitState()

            val tapModelName = TapModel.resolve(context).displayName
            Log.d(TAG, "TapDetector started: model=$tapModelName, " +
                    "sensitivity=$sensitivity, nnapi=$nnapiLowPower, " +
                    "tripleEnabled=$tripleEnabled, " +
                    "samplingPeriodUs=$SENSOR_SAMPLING_PERIOD_US, " +
                    "samplingIntervalNs=$SAMPLING_INTERVAL_NS, " +
                    "batchingUs=$SENSOR_BATCHING_PERIOD_US")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start TapDetector", e)
            stop()
            return false
        }
    }

    fun stop() {
        // ① 先关掉"入口"，让后续传感器回调立刻返回，不再启动新的推理
        isRunning = false
        generation++

        // ② 注销监听。注意 unregisterListener 只保证"不再派发新事件"，
        //    已经排在 Handler 队列里的回调仍会执行，所以不能就地关闭解释器。
        try {
            sensorManager.unregisterListener(this)
        } catch (_: Exception) {
        }

        val runtime = tap
        tap = null

        // ③ 把原生释放排到传感器线程队尾：所有已排队的回调先跑完，最后才关解释器。
        //    先 post 再 quitSafely —— quitSafely 会等队列里已排队的消息执行完才结束 Looper，
        //    所以释放动作一定能在解释器的创建线程上完成。
        val cleanerHandler = sensorHandler
        if (cleanerHandler != null) {
            runtime?.releaseClassifier(cleanerHandler, cleanerHandler)
        } else {
            // 传感器线程从未建立，直接从当前线程收取（此时不可能有并发推理）
            runtime?.releaseClassifier(null, null)
        }
        activeClassifier = null

        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        emitState()
        Log.d(TAG, "TapDetector stopped (classifier cleanup queued on sensor thread)")
    }

    fun restart() {
        stop()
        start()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !isRunning) return
        if (event.values.size < 3) return

        val currentTap = tap ?: return
        lastSensorEventTimeMillis = System.currentTimeMillis()

        try {
            val isTripleEnabled = tripleEnabled
            currentTap.updateData(
                event.sensor.type,
                event.values[0],
                event.values[1],
                event.values[2],
                event.timestamp,
                SAMPLING_INTERVAL_NS,
                false
            )

            val result = currentTap.checkDoubleTapTiming(event.timestamp)

            if (result >= 2) {
                val now = SystemClock.uptimeMillis()
                if (now - lastTapActionUptimeMs < TAP_THROTTLE_MS) return
                lastTapActionUptimeMs = now
            }
            when {
                result == 2 -> onTapAction(2)
                result == 3 && isTripleEnabled -> onTapAction(3)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Tap sensor event failed; resetting detector state", e)
            currentTap.reset(false)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
    }

    private fun registerSensors() {
        val handler = sensorHandler ?: return
        sensorManager.registerListener(
            this,
            accelerometer,
            SENSOR_SAMPLING_PERIOD_US,
            SENSOR_BATCHING_PERIOD_US,
            handler
        )
        sensorManager.registerListener(
            this,
            gyroscope,
            SENSOR_SAMPLING_PERIOD_US,
            SENSOR_BATCHING_PERIOD_US,
            handler
        )
    }

    /** 取当前会话该用的峰值判定阈值（供 ML 内核使用）。 */
    private fun sensitivityFor(): Float {
        val level = Prefs.getTapSensitivityLevel(context)
        return TAP_SENSITIVITY_VALUES.getOrElse(level) { 0.05f }
    }

    private fun createTapRuntime(
        tripleEnabled: Boolean,
        sensitivity: Float,
        classifier: TapTfClassifier
    ): BaseTapRT {
        return if (tripleEnabled) {
            TapTapTapRT(160000000L, true, sensitivity, classifier).apply {
                configureCommonFilters(sensitivity)
                reset(false)
            }
        } else {
            TapRT(160000000L).apply {
                setClassifier(classifier)
                configureCommonFilters(sensitivity)
                reset(false)
            }
        }
    }

    private fun TapRT.configureCommonFilters(sensitivity: Float) {
        getLowpassKey().setPara(0.2f)
        getHighpassKey().setPara(0.2f)
        getPositivePeakDetector().setMinNoiseTolerate(sensitivity)
        getPositivePeakDetector().setWindowSize(64)
    }
}
