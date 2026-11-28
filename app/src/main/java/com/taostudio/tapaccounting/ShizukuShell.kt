package com.taostudio.tapaccounting

import android.os.Build
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object ShizukuShell {

    private const val TAG = "ShizukuShell"

    /** 默认超时：dumpsys / cmd 偶发挂起时不能永久占住调用线程。 */
    private const val DEFAULT_TIMEOUT_MS = 10_000L

    /** 子进程退出后，给输出读取线程收尾的宽限时间。 */
    private const val STREAM_GRACE_MS = 1_000L

    fun exec(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String {
        return runProcess(cmd, timeoutMs, "Shell执行异常") { input ->
            BufferedReader(InputStreamReader(input)).use { it.readText() }
        } ?: ""
    }

    fun execBytes(cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ByteArray? {
        return runProcess(cmd, timeoutMs, "Shell二进制执行异常") { input ->
            input.use { it.readBytes() }
        }
    }

    /**
     * 统一子进程执行助手。
     *
     * - stdout / stderr 并发读取：只读 stdout 时，stderr 写满管道缓冲会把子进程卡死；
     * - 退出等待带超时，超时后 destroy 子进程并返回 null；
     * - 任何异常路径都在 finally 里回收子进程与流。
     *
     * 注意：不调用 `Process.waitFor(timeout, TimeUnit)` 与 `Process.isAlive()`，
     * 它们都是 Java 8 / Android API 26 新增，minSdk 24 上会 NoSuchMethodError。
     */
    private fun <T> runProcess(
        cmd: String,
        timeoutMs: Long,
        errorTag: String,
        readStdout: (InputStream) -> T,
    ): T? {
        if (!ShizukuSafe.isBinderAlive()) return null

        val effectiveTimeout = timeoutMs.coerceAtLeast(1L)
        var process: Process? = null
        try {
            val created = ShizukuHelper.createProcess(arrayOf("sh", "-c", cmd), null, null)
                ?: return null
            process = created

            val stdoutTask = FutureTask(Callable { readStdout(created.inputStream) })
            Thread(stdoutTask, "shizuku-stdout").apply { isDaemon = true }.start()
            Thread({ drainQuietly(created.errorStream) }, "shizuku-stderr")
                .apply { isDaemon = true }
                .start()

            if (!awaitExit(created, effectiveTimeout)) {
                android.util.Log.w(TAG, "命令超时 ${effectiveTimeout}ms，强制结束子进程: $cmd")
                return null
            }
            return try {
                stdoutTask.get(STREAM_GRACE_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                android.util.Log.w(TAG, "读取输出超时，强制结束子进程: $cmd")
                null
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "$errorTag: ${e.message}")
            return null
        } finally {
            process?.let { p ->
                // 正常退出时 isRunning=false，这里的 destroy 只是超时/异常路径的兜底回收。
                if (isRunning(p)) destroyQuietly(p)
                closeQuietly(p.inputStream)
                closeQuietly(p.errorStream)
                closeQuietly(p.outputStream)
            }
        }
    }

    /**
     * 等待子进程退出，最多 [timeoutMs] 毫秒。
     *
     * 统一用守护线程 + [CountDownLatch]，避免依赖 API 26+ 的
     * `Process.waitFor(long, TimeUnit)`（ShizukuRemoteProcess 只覆写了无参 waitFor）。
     */
    private fun awaitExit(process: Process, timeoutMs: Long): Boolean {
        val latch = CountDownLatch(1)
        Thread({
            try {
                process.waitFor()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                // Shizuku binder 断连等异常按“已结束”处理，避免守护线程静默崩溃。
            } finally {
                latch.countDown()
            }
        }, "shizuku-wait").apply { isDaemon = true }.start()

        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** API 24-25 没有 Process.isAlive()，用 exitValue() 的异常判断是否仍在运行。 */
    private fun isRunning(process: Process): Boolean {
        return try {
            process.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun destroyQuietly(process: Process) {
        runCatching { process.destroy() }
        if (!isRunning(process)) return
        // destroyForcibly 同样是 API 26 新增，低版本只用 destroy。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { process.destroyForcibly() }
        }
    }

    /** 只排空 stderr，不参与返回值；避免管道写满阻塞子进程。 */
    private fun drainQuietly(input: InputStream) {
        val buffer = ByteArray(4 * 1024)
        runCatching {
            while (input.read(buffer) != -1) {
                // drain only
            }
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        runCatching { closeable?.close() }
    }

    /**
     * 获取当前最顶层（Resumed）的应用包名
     */
    fun getForegroundApp(): String? {
        val output = exec("dumpsys activity activities | grep -E 'topResumedActivity|ResumedActivity'")
        val regex = Regex("""([a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+)/""", RegexOption.IGNORE_CASE)
        return output.lineSequence()
            .mapNotNull { line -> regex.find(line)?.groupValues?.get(1) }
            .firstOrNull { it.contains('.') && it != "android" }
    }

    /**
     * 通过 Shizuku 执行深度保活：解除系统对本应用的所有后台限制
     */
    fun applyAggressivePersistence(pkg: String) {
        if (!ShizukuSafe.isBinderAlive()) return
        Thread {
            try {
                exec("dumpsys deviceidle whitelist +$pkg")
                exec("am set-standby-bucket $pkg active")
                exec("cmd appops set $pkg RUN_IN_BACKGROUND allow")
                exec("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
                exec("cmd appops set $pkg HIGH_SAMPLING_RATE_SENSORS allow")
                exec("cmd appops set $pkg android:access_background_sensor allow")
                exec("cmd appops set $pkg WAKE_LOCK allow")
                exec("cmd appops set $pkg SYSTEM_ALERT_WINDOW allow")
                // 关闭 Android 12+ 幽灵进程杀手（如果系统支持）
                // P2-22: 勿改全局 max_phantom_processes，影响整机
            } catch (e: Exception) {
                android.util.Log.e(TAG, "保活执行异常: ${e.message}")
            }
        }.start()
    }
}
