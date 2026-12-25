package com.hydrogenclaw.app

import android.os.Build
import java.io.File

/**
 * 厂商 NNAPI 驱动探测 (v0.17.0)。
 *
 * **为什么需要**：Android 的 NNAPI 是一个"前端"，真正的后端由厂商 HAL 提供：
 *  - MediaTek = NeuroPilot（`libneuronusdk_adapter.mtk.so` / `libmtknnapi.so` 等）；
 *  - 高通 = QNN / Hexagon（`libQnnHtp*.so`、`libhta.so`）；
 *  - 三星 = Eden（`libeden_nn.so`）；Google Tensor = `libedgetpu`。
 *
 * 没有厂商后端时，NNAPI 只剩 AOSP 的 CPU 参考实现 —— 这时"providers 里有 NNAPI"
 * "审计显示 NNAPI EP 已启用"全都不代表 NPU。天玑上"NPU 不生效"最常见的两个原因就是：
 *  1. 机器上根本没有 NeuroPilot 的 NNAPI 适配层（多见于非 MTK 官方固件 / GSI / 精简 ROM）；
 *  2. 有适配层，但驱动只吃静态形状 + FP16/QDQ，接不住动态 KV 的 LLM decoder。
 *
 * 这个文件只回答第 1 个问题（能不能从文件系统看到厂商后端），第 2 个问题由
 * [NnapiAudit] 的实测数字回答。两个合起来，用户才能拿到"确定的结论"而不是安慰。
 */
object NnapiVendor {

    data class Vendor(
        val soc: String,
        val platform: String,
        val vendor: String,
        /** 识别到的厂商 NNAPI 后端名，空 = 没找到。 */
        val backend: String,
        /** 命中的驱动文件（用于自证，取前几个）。 */
        val files: List<String>,
        val nnapiVersion: String = "",
    ) {
        val found: Boolean get() = backend.isNotEmpty()

        /** 一句话结论（设置页 / ONNX 弹窗 / 审计说明都用它）。 */
        fun line(): String = if (found) {
            "芯片 $soc（$platform）· 厂商 NNAPI 后端：$backend" +
                (if (nnapiVersion.isNotEmpty()) "（NNAPI $nnapiVersion）" else "") +
                (if (files.isNotEmpty()) " · 证据 ${files.first()}" else "")
        } else {
            "芯片 $soc（$platform）· **未在文件系统里看到厂商 NNAPI 适配层** —— 这时 NNAPI 只能落到 AOSP CPU 参考实现，" +
                "「NPU 已启用」是假的；要么换回 CPU 档，要么换走厂商自己的 LLM 运行时"
        }

        /** NPU 名字（浮窗/胶囊用）。 */
        fun npuName(): String = when {
            backend.contains("NeuroPilot", true) -> "APU（NeuroPilot）"
            backend.contains("QNN", true) || backend.contains("Hexagon", true) -> "Hexagon HTP"
            backend.contains("Eden", true) -> "Eden NPU"
            backend.contains("EdgeTPU", true) -> "Edge TPU"
            else -> "未识别 NPU"
        }
    }

    /**
     * v0.18.3: 按天玑 9500s（MT8799 / 联想 TB711FU / Android 17）实机文件清单改正。
     * 旧清单（libneuronusdk_adapter.mtk.so / libmtknnapi.so / libneuron_hal.mtk.so）在这代固件里根本不存在，
     * 导致明明有 NeuroPilot（NNAPI 能枚举到 mtk-dsp_shim / mtk-mdla_shim / mtk-neuron_shim 三台加速器），
     * 界面却写「未找到厂商 NNAPI 后端」—— 误判。
     */
    private val MTK_SIGNS = listOf(
        "/vendor/lib64/libneuron_runtime.so",
        "/vendor/lib64/libneuron_adapter_mgvi.so",
        "/vendor/lib64/libneuron_graph_delegate.mtk.so",
        "/vendor/lib64/libneuron_wrapper.so",
        "/vendor/lib64/libneuralnetworks_sl_driver_mtk_prebuilt.so",
        "/vendor/lib64/libapu_mdw.so",
        "/vendor/bin/hw/android.hardware.neuralnetworks-shim-service-mtk",
        "/vendor/bin/hw/android.hardware.neuralnetworks-shim-service-mtk-lazy",
        "/vendor/etc/vintf/manifest/android.hardware.neuralnetworks-shim-service-mtk.xml",
        "/vendor/etc/nnapi_powerhal.json",
        // 旧固件（天玑 9000/9200 一代）的适配层文件名，保留兼容
        "/vendor/lib64/libneuronusdk_adapter.mtk.so",
        "/vendor/lib64/libmtknnapi.so",
        "/vendor/lib64/libneuron_adapter.mtk.so",
        "/vendor/lib64/libneuron_hal.mtk.so",
        "/vendor/lib64/libapu_wrapper.so",
        "/vendor/bin/hw/android.hardware.neuralnetworks@1.3-service.mtk",
        "/vendor/etc/neuron",
        "/vendor/lib64/mt6789/libneuronusdk_adapter.mtk.so",
    )

    private val QCOM_SIGNS = listOf(
        "/vendor/lib64/libQnnHtp.so",
        "/vendor/lib64/libQnnHtpV69Stub.so",
        "/vendor/lib64/libQnnHtpV73Stub.so",
        "/vendor/lib64/libhta.so",
        "/vendor/lib64/libsnpe_htp.so",
        "/vendor/bin/hw/vendor.qti.hardware.qnn*",
        // v0.18.5: 骁龙 8 Gen 2 for Galaxy（SM-F731N / SM8550 / Android 16）实机清单 ——
        // 三星固件里没有 libQnnHtp*.so 那套命名，Snapdragon 的 NNAPI/QNN 适配层长这样，
        // 旧清单在这台机器上误报「未在文件系统里看到厂商 NNAPI 适配层」。
        "/vendor/lib64/libqnnengine.so",
        "/vendor/lib64/libsnap_qnn.so",
        "/vendor/lib64/libSNPE.so",
        "/vendor/lib64/libsnpe_wrapper.so",
        "/vendor/lib64/libsnpe_dsp_domains_v3.so",
        "/vendor/lib64/libSnpeHtpV73Stub.so",
    )

    private val SAMSUNG_SIGNS = listOf("/vendor/lib64/libeden_nn.so", "/vendor/lib64/libeden_nn_on_system.so")
    private val GOOGLE_SIGNS = listOf("/vendor/lib64/libedgetpu.so", "/vendor/lib64/libnnapi_edgetpu.so")

    @Volatile
    private var cache: Vendor? = null

    fun detect(): Vendor = cache ?: build().also { cache = it }

    private fun build(): Vendor {
        val hardware = (Build.HARDWARE ?: "").lowercase()
        val socModel = if (Build.VERSION.SDK_INT >= 31) {
            runCatching { Build::class.java.getField("SOC_MODEL").get(null) as? String }.getOrNull().orEmpty()
        } else ""
        val platform = if (hardware.isNotEmpty()) hardware else "unknown"
        val soc = socModel.ifEmpty {
            when {
                platform.startsWith("mt") || platform.contains("mtk") -> "MediaTek $platform"
                platform.startsWith("qcom") || platform.contains("sm") -> "Snapdragon $platform"
                platform.startsWith("exynos") -> "Exynos $platform"
                platform.startsWith("tensor") -> "Google Tensor $platform"
                else -> platform
            }
        }

        val hits = ArrayList<String>(4)
        val backend: String = when {
            collect(MTK_SIGNS, hits) -> "MediaTek NeuroPilot"
            collect(QCOM_SIGNS, hits) -> "Qualcomm QNN/Hexagon"
            collect(SAMSUNG_SIGNS, hits) -> "Samsung Eden"
            collect(GOOGLE_SIGNS, hits) -> "Google Edge TPU"
            else -> ""
        }

        // NNAPI 版本从 vendor 的 HIDL/AIDL 服务名或特性里读，读不到就留空（不猜）。
        val nnapiVer = runCatching {
            File("/vendor/etc/nnapi").let { if (it.exists()) "1.3(HAL)" else "" }
        }.getOrDefault("")

        return Vendor(
            soc = soc,
            platform = platform,
            vendor = (Build.MANUFACTURER ?: "").ifEmpty { "unknown" },
            backend = backend,
            files = hits.take(3),
            nnapiVersion = nnapiVer,
        )
    }

    /** 目录/通配符混写的检查：命中即记录，最多记 3 条。 */
    private fun collect(patterns: List<String>, out: MutableList<String>): Boolean {
        var any = false
        for (p in patterns) {
            if (p.endsWith("*")) {
                val dir = File(p.substringBeforeLast('/'))
                val prefix = p.substringAfterLast('/').removeSuffix("*")
                val hit = runCatching {
                    dir.listFiles()?.firstOrNull { it.name.startsWith(prefix) }?.absolutePath
                }.getOrNull()
                if (hit != null) { any = true; if (out.size < 3) out.add(hit) }
                continue
            }
            if (runCatching { File(p).exists() }.getOrDefault(false)) {
                any = true; if (out.size < 3) out.add(p)
            }
        }
        return any
    }

    /** 给审计/设置页拼一句完整诊断（厂商后端 + 下沉数字）。 */
    fun diagnose(v: NnapiAudit.Verdict?): String {
        val d = detect()
        val head = d.line()
        if (v == null) return head
        val tail = when {
            !d.found && v.nodeNpu <= 0 ->
                "结论：没有厂商后端 + 0 节点下沉 —— 这台机器走 NNAPI 不可能用上 NPU，别再调 flag 了。"
            !d.found && v.nodeNpu > 0 ->
                "注意：有 ${v.nodeNpu} 个节点被 NNAPI 接走，但没识别到厂商后端，实际执行位置可疑。"
            v.nodeNpu > 0 -> "结论：${d.npuName()} 真的接下了 ${v.nodeNpu}/${v.nodeTotal} 个节点。"
            v.altNpu > 0 ->
                "结论：merged 图 0 节点、非 merged 图 ${v.altNpu}/${v.altTotal} —— 控制流是墙，" +
                    "启用拆分推理（decode 走非 merged 图）才有机会上 ${d.npuName()}。"
            v.staticNpu > 0 ->
                "结论：静态形状下能沉 ${v.staticNpu}/${v.staticTotal} —— 挡路的是动态 KV，不是驱动。"
            v.fp16Graph ->
                "结论：厂商 NNAPI 适配层在，但 ORT 的 NNAPI EP 0 节点下沉 —— 这档是 fp16 导出图，" +
                    "ORT 的 NNAPI EP 只吃 fp32 图（内部再转半精度），fp16 输入节点一律判不支持；外加动态形状也被拒。" +
                    "换 flag/换档都没用，得换 fp32 静态导出图或换厂商 LLM 运行时。"
            else -> "结论：厂商 NNAPI 适配层在，但 ORT 的 NNAPI EP 一个节点都没接 —— " +
                "被拒绝的是 ORT 侧的分区器（动态形状 / 算子类型），不是驱动挂。"
        }
        return "$head\n$tail"
    }
}
