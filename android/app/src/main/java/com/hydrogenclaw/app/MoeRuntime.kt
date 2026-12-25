package com.hydrogenclaw.app

import android.content.SharedPreferences
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * v0.24.0 路线 2：本机独立进程 MoE 异构运行时。
 *
 * 为什么独立进程：v0.22.0 真机矩阵已证明 MoE 异构调度（专家 FFN 固定 CPU + 注意力/其余层留在
 * Adreno OpenCL GPU + ubatch<=128）能把 OLMoE-1B-7B Q4_K_M 从 0.07/0.42 tok/s 提到
 * 7.28~8.2 tok/s；但同一模型塞进 App 进程会被 lmkd 回收杀掉（Q4_K_M）或 swap thrashing
 * 数分钟不出回答（Q3_K_M）。放到独立 llama-server 进程后 RSS 3.91 GB 稳定生成。
 *
 * 权限边界（不改动安全网关与专家模式语义）：
 *  - 只能在「模型设置」里由用户显式点击启动/停止，绝不自动拉起、绝不随 App 启动自启；
 *  - 需要 root（`su`），不向 Agent 暴露此能力，也不开放任意 shell；
 *  - 仅监听 127.0.0.1，不对外网开放；
 *  - 停止时校验 /proc/<pid>/cmdline 属于本运行时后才 kill，不执行 killall；
 *  - 二进制与 MoE GGUF 由用户自备并配置路径（不内置 4 GB 权重，不打包 ~160 MB 工具链）。
 */
object MoeRuntime {

    const val DEFAULT_BIN_DIR = "/data/local/tmp/hclaw-snap/llama-b11558"
    const val DEFAULT_MODEL_PATH = "/data/local/tmp/olmoe-q4km.gguf"
    const val DEFAULT_PORT = 8081
    private const val LOG_PATH = "/data/local/tmp/hclaw_moe_server.log"

    private const val K_BIN_DIR = "moe_bin_dir"
    private const val K_MODEL_PATH = "moe_model_path"
    private const val K_PORT = "moe_port"
    private const val K_PID = "moe_pid"
    private const val K_PENDING = "moe_pending"
    private const val K_SWAPPINESS_ORIG = "moe_swappiness_orig"

    /** 路径安全校验：拒绝 shell 元字符与变量展开，允许空格（单引号包裹）。 */
    private val PATH_SAFE = Regex("^[^'\"`;|&$\\n\\r]+$")

    data class Settings(
        val binDir: String = DEFAULT_BIN_DIR,
        val modelPath: String = DEFAULT_MODEL_PATH,
        val port: Int = DEFAULT_PORT,
        val pid: Int = 0,
    )

    data class Probe(
        val rootOk: Boolean = false,
        val binOk: Boolean = false,
        val libOk: Boolean = false,
        val modelOk: Boolean = false,
        val modelMb: Long = 0,
        val memAvailMb: Long = 0,
        val pidAlive: Boolean = false,
        val portUp: Boolean = false,
        val modelId: String = "",
        val logTail: String = "",
        val swappiness: Int = -1,
    ) {
        val ready: Boolean get() = portUp && modelId.isNotEmpty()
        val envOk: Boolean get() = rootOk && binOk && libOk && modelOk
    }

    data class StartResult(
        val ok: Boolean,
        val message: String,
        val modelId: String = "",
        val logTail: String = "",
    )

    fun load(prefs: SharedPreferences): Settings = Settings(
        binDir = prefs.getString(K_BIN_DIR, DEFAULT_BIN_DIR) ?: DEFAULT_BIN_DIR,
        modelPath = prefs.getString(K_MODEL_PATH, DEFAULT_MODEL_PATH) ?: DEFAULT_MODEL_PATH,
        port = prefs.getInt(K_PORT, DEFAULT_PORT).coerceIn(1024, 65535),
        pid = prefs.getInt(K_PID, 0),
    )

    fun save(prefs: SharedPreferences, s: Settings) {
        prefs.edit()
            .putString(K_BIN_DIR, s.binDir)
            .putString(K_MODEL_PATH, s.modelPath)
            .putInt(K_PORT, s.port)
            .putInt(K_PID, s.pid)
            .apply()
    }

    fun savePid(prefs: SharedPreferences, pid: Int) = save(prefs, load(prefs).copy(pid = pid))

    /** 启动前先落盘「等待就绪」标记：大模型加载 30~120 s 期间 App 可能被 LMK 回收，重启后可无感重连已就绪的服务。 */
    fun markPending(prefs: SharedPreferences, pending: Boolean) {
        prefs.edit().putBoolean(K_PENDING, pending).apply()
    }

    fun isPending(prefs: SharedPreferences): Boolean = prefs.getBoolean(K_PENDING, false)

    /**
     * App 重启后如果发现上次启动的 MoE 进程已经就绪，自动恢复 HTTP 指向（不自动拉起进程）。
     * 若仍未就绪则清理 pending 标记，避免留下悬空状态。
     */
    fun adoptIfReady(prefs: SharedPreferences, kind: PrivKind = PrivKind.ROOT): String? {
        if (!isPending(prefs)) return null
        val p = probe(prefs, kind)
        val s = load(prefs)
        if (p.ready) {
            LlmConfig.save(prefs, LlmConfig.load(prefs).copy(
                mode = LlmConfig.MODE_HTTP,
                baseUrl = "http://127.0.0.1:${s.port}/v1",
                model = p.modelId,
                supportsGrammar = true,
                httpOllamaNative = false,
                moeRuntime = true,
            ))
            markPending(prefs, false)
            Log.i("HclawMoe", "adopted ready server model=${p.modelId}")
            return p.modelId
        }
        markPending(prefs, false)
        return null
    }

    /** 完整环境探测（可安全地在主线程之外的任意线程调用）。 */
    fun probe(prefs: SharedPreferences, kind: PrivKind = PrivKind.ROOT): Probe {
        val s = load(prefs)
        val rootOk = if (kind == PrivKind.ROOT) Privileged.detectRoot() else false
        if (!rootOk) return Probe(rootOk = false, logTail = "未检测到 root（su），无法启动独立推理进程")

        val bin = "${s.binDir.trimEnd('/')}/bin/llama-server"
        val libDir = "${s.binDir.trimEnd('/')}/lib"
        val binOk = safe(s.binDir) && safe(s.modelPath) &&
            Privileged.exec("[ -x '$bin' ] && echo 1", kind, 6000).out.trim() == "1"
        val libOk = safe(s.binDir) &&
            Privileged.exec("[ -f '$libDir/libggml-opencl.so' ] && echo 1", kind, 6000).out.trim() == "1"
        val modelSize = Privileged.exec("[ -f '${s.modelPath}' ] && stat -c %s '${s.modelPath}'", kind, 6000)
            .out.trim().toLongOrNull() ?: 0L
        val modelOk = modelSize > 100L * 1024 * 1024
        val memLine = Privileged.exec("grep '^MemAvailable:' /proc/meminfo", kind, 6000).out
        val memAvailMb = Regex("(\\d+)").find(memLine)?.groupValues?.get(1)?.toLongOrNull()
            ?.let { it / 1024 } ?: 0L
        val swap = currentSwappiness(kind)
        val pidAlive = pidAlive(s.pid, s.modelPath, kind)
        val http = fetchModels(s.port)
        return Probe(
            rootOk = true, binOk = binOk, libOk = libOk, modelOk = modelOk,
            modelMb = modelSize / 1024 / 1024, memAvailMb = memAvailMb, swappiness = swap,
            pidAlive = pidAlive, portUp = http != null, modelId = http.orEmpty(),
            logTail = logTail(kind),
        )
    }

    /** 校验记录 PID 确实是我们的 llama-server（且模型路径匹配），避免误杀。 */
    private fun pidAlive(pid: Int, modelPath: String, kind: PrivKind): Boolean {
        if (pid <= 0) return false
        val r = Privileged.exec(
            "[ -r /proc/$pid/cmdline ] && tr '\\0' ' ' < /proc/$pid/cmdline", kind, 5000
        )
        val cmd = r.out
        return r.ok && cmd.contains("llama-server") && cmd.contains(modelPath)
    }

    private fun fetchModels(port: Int): String? = try {
        val conn = (URL("http://127.0.0.1:$port/v1/models").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 1500
            readTimeout = 2500
        }
        val id = conn.inputStream.use { stream ->
            val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            val data = JSONObject(text).optJSONArray("data")
            if (data != null && data.length() > 0) data.getJSONObject(0).optString("id", "") else ""
        }
        conn.disconnect()
        id.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    fun logTail(kind: PrivKind = PrivKind.ROOT, lines: Int = 12): String {
        val r = Privileged.exec("tail -n $lines '$LOG_PATH' 2>/dev/null", kind, 5000)
        return r.out.trim().take(900)
    }

    /** 读取内核 vm.swappiness（真机默认 130；三星 zram 策略会把 4 GB 模型整体换出导致 0.4 tok/s）。 */
    fun currentSwappiness(kind: PrivKind = PrivKind.ROOT): Int =
        Privileged.exec("cat /proc/sys/vm/swappiness", kind, 4000).out.trim().toIntOrNull() ?: -1

    private fun setSwappiness(value: Int, kind: PrivKind): Boolean {
        if (value !in 0..200) return false
        val r = Privileged.exec("echo $value > /proc/sys/vm/swappiness", kind, 4000)
        return r.ok && currentSwappiness(kind) == value
    }

    /** 恢复启动前记录的内核 swappiness；无记录时不动系统参数。 */
    fun restoreSwappiness(prefs: SharedPreferences, kind: PrivKind = PrivKind.ROOT): String? {
        val orig = prefs.getInt(K_SWAPPINESS_ORIG, -1)
        if (orig !in 0..200) return null
        val ok = setSwappiness(orig, kind)
        if (ok) prefs.edit().remove(K_SWAPPINESS_ORIG).apply()
        return if (ok) "已恢复 vm.swappiness=$orig" else "恢复 vm.swappiness=$orig 失败，可手动执行 su -c 'echo $orig > /proc/sys/vm/swappiness'"
    }

    /**
     * 启动独立进程并等待 /v1/models 就绪。应在后台线程调用（最长阻塞约 120 s）。
     * 参数完全对齐 v0.22.0 真机矩阵：GPUOpenCL + -ngl 99 + -ncmoe 64 + -b/-ub 128。
     */
    fun start(prefs: SharedPreferences, kind: PrivKind = PrivKind.ROOT, freezeSwap: Boolean = true): StartResult {
        val s = load(prefs)
        if (!safe(s.binDir) || !safe(s.modelPath)) {
            return StartResult(false, "路径含非法字符，已拒绝执行")
        }
        val p = probe(prefs, kind)
        if (!p.rootOk) return StartResult(false, "需要 root（su）才能启动独立进程；当前未检测到 root")
        if (p.ready) return StartResult(true, "独立 MoE 服务已在运行（${p.modelId}）", p.modelId, p.logTail)
        if (p.pidAlive) return StartResult(false, "记录中的进程仍在启动/加载中，请先「刷新状态」或「停止进程」", logTail = p.logTail)
        if (!p.binOk || !p.libOk) return StartResult(
            false,
            "找不到 llama-server 或 OpenCL 运行库（检查 bin 目录：${s.binDir}）",
            logTail = p.logTail,
        )
        if (!p.modelOk) return StartResult(
            false,
            "找不到 MoE GGUF 模型或文件过小（${s.modelPath}）；请先把模型放到 shell 可读路径",
            logTail = p.logTail,
        )
        val needMb = p.modelMb + 1200
        if (p.memAvailMb in 1 until needMb) return StartResult(
            false,
            "可用内存 ${p.memAvailMb} MB；MoE 权重 ${p.modelMb} MB，独立进程还需约 1.2 GB 系统余量（合计 $needMb MB）。" +
                "当前机型无法让 4 GB 级 MoE 服务与 App 共存（真机实测会触发 LMK 回收 App），需更大内存机型或更小的 MoE 权重",
            logTail = p.logTail,
        )

        // 三星默认 swappiness=130 会把 4 GB 模型权重整体换出到 zram（实测 decode 0.43 tok/s →
        // 设为 0 后 VmSwap=0、decode 4.99 tok/s）。这是全局内核参数，仅在用户显式启动 MoE 时临时改，
        // 停止时恢复；失败不阻断启动但如实告知。
        var swapNote = ""
        if (freezeSwap) {
            val orig = currentSwappiness(kind)
            if (orig in 0..200) {
                if (setSwappiness(0, kind)) {
                    prefs.edit().putInt(K_SWAPPINESS_ORIG, orig).apply()
                    swapNote = "；已临时将 vm.swappiness $orig→0 防止权重换出（停止时恢复）"
                    Log.i("HclawMoe", "swappiness $orig -> 0")
                } else swapNote = "；设置 vm.swappiness=0 失败，模型可能被换出到 zram 导致明显变慢"
            }
        }

        val bin = "${s.binDir.trimEnd('/')}/bin/llama-server"
        val libDir = "${s.binDir.trimEnd('/')}/lib"
        val threads = (Privileged.exec("nproc", kind, 4000).out.trim().toIntOrNull() ?: 8).coerceIn(1, 8)
        val cmd = buildString {
            append("nohup env LD_LIBRARY_PATH='$libDir' '$bin' ")
            append("-m '${s.modelPath}' --host 127.0.0.1 --port ${s.port} ")
            append("-c 2048 -np 1 -t $threads -dev GPUOpenCL -ngl 99 -ncmoe 64 -b 128 -ub 128 ")
            append("--no-webui </dev/null >'$LOG_PATH' 2>&1 & echo $!")
        }
        val launch = Privileged.exec(cmd, kind, 12_000)
        val pid = launch.out.trim().lines().mapNotNull { it.toIntOrNull() }.lastOrNull()
        if (!launch.ok || pid == null || pid <= 0) {
            restoreSwappiness(prefs, kind)
            return StartResult(false, "拉起独立进程失败：${launch.err.trim().ifEmpty { launch.out.trim() }.take(140)}", logTail = logTail(kind))
        }
        // 让推理进程优先于 App 被 LMK 回收：内存吃紧时宁可服务退出，也不能把 App 主进程杀到打不开
        Privileged.exec("echo 1000 > /proc/$pid/oom_score_adj", kind, 4000)
        savePid(prefs, pid)
        Log.i("HclawMoe", "started pid=$pid bin=$bin model=${s.modelPath} port=${s.port} oom_score_adj=1000")

        // 等待模型加载与 HTTP 就绪；期间若进程消失立即给出日志尾，不空等 120s
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        var lastModelId: String? = null
        while (System.nanoTime() < deadline) {
            lastModelId = fetchModels(s.port)
            if (lastModelId != null) {
                return StartResult(
                    true,
                    "独立 MoE 进程已就绪（PID $pid，模型 $lastModelId，仅监听 127.0.0.1:${s.port}）$swapNote",
                    lastModelId,
                    logTail(kind),
                )
            }
            if (!pidAlive(pid, s.modelPath, kind)) {
                savePid(prefs, 0)
                restoreSwappiness(prefs, kind)
                return StartResult(
                    false,
                    "独立进程提前退出（PID $pid）；常见原因：显存/内存不足、模型不是 MoE 或本机 OpenCL 不可用",
                    logTail = logTail(kind),
                )
            }
            Thread.sleep(1500)
        }
        return StartResult(
            false,
            "等待 120 s 仍未就绪（PID $pid 仍在运行，可能仍在加载大模型）",
            logTail = logTail(kind),
        )
    }

    /** 停止本运行时启动的独立进程；PID 身份不匹配时拒绝盲杀。 */
    fun stop(prefs: SharedPreferences, kind: PrivKind = PrivKind.ROOT): Pair<Boolean, String> {
        val s = load(prefs)
        if (!Privileged.detectRoot()) return false to "需要 root（su）才能停止独立进程"
        if (!pidAlive(s.pid, s.modelPath, kind)) {
            savePid(prefs, 0)
            return true to "未发现本运行时管理的存活进程（已清理记录；不会盲目 killall 影响其它服务）"
        }
        val cmd = "[ -r /proc/${s.pid}/cmdline ] && tr '\\0' ' ' < /proc/${s.pid}/cmdline | grep -q llama-server && kill ${s.pid}"
        val r = Privileged.exec(cmd, kind, 6000)
        if (!r.ok) return false to "停止失败：${r.err.trim().ifEmpty { r.out.trim() }.take(140)}"
        Thread.sleep(1200)
        val alive = pidAlive(s.pid, s.modelPath, kind)
        savePid(prefs, 0)
        val swapMsg = restoreSwappiness(prefs, kind)
        Log.i("HclawMoe", "stopped pid=${s.pid} stillAlive=$alive $swapMsg")
        val body = if (alive) "已发送停止信号（PID ${s.pid}），进程尚未完全退出" else "已停止独立 MoE 进程（PID ${s.pid}），内存已释放"
        return true to body + (swapMsg?.let { "；$it" } ?: "")
    }

    /** 供设置页展示的一行摘要。 */
    fun statusLine(p: Probe, s: Settings): String = buildString {
        append("root ${if (p.rootOk) "✓" else "✗"} · ")
        append("运行库 ${if (p.binOk && p.libOk) "✓" else "✗"} · ")
        append("MoE 权重 ${if (p.modelOk) "✓ ${p.modelMb} MB" else "✗"} · ")
        append("可用内存 ${p.memAvailMb} MB\n")
        append("进程 ${if (p.pidAlive) "存活" else "未运行"} · ")
        append("HTTP ${if (p.ready) "已就绪（${p.modelId}）" else "未就绪"} · ")
        append("127.0.0.1:${s.port} · swappiness ${p.swappiness}")
    }

    private fun safe(path: String): Boolean = path.isNotEmpty() && PATH_SAFE.matches(path)
}
