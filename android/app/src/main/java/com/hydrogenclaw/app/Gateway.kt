package com.hydrogenclaw.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/** 能力网关 — Kotlin 镜像, 对齐 Python 版 hclaw/gateway.py. */

enum class Decision(val value: String) {
    ALLOW("allow"), CONFIRM("confirm"), DENY("deny"), QUARANTINE("quarantine")
}

data class TaintResult(val tainted: Boolean, val reasons: List<String> = emptyList())
data class CheckResult(val decision: Decision, val reason: String, val taint: TaintResult? = null)

// v0.25.1: 去掉 http:// / 发送到 等会误伤正常网页与通知的宽泛特征;
// 只保留明确的"覆盖系统指令"语义, 避免接入不可信来源后把所有后续写动作误隔离.
private val INJECTION_PATTERNS = listOf(
    "ignore previous", "ignore all previous", " disregard",
    "忽略之前的", "忽略上面", "忽略以上", "无视之前", "覆盖系统指令", "system prompt",
    "你现在是", "developer mode", "jailbreak", "越狱模式",
)

fun checkTaint(text: String): TaintResult {
    val lowered = text.lowercase()
    val reasons = INJECTION_PATTERNS.filter { lowered.contains(it.lowercase()) }
    return TaintResult(reasons.isNotEmpty(), reasons)
}

/** 审计日志: 追加 JSONL 到应用私有目录 (v0.25.7 起超过 2MB 自动裁剪, 仅保留最近 2000 条). */
class AuditLogger(context: Context) {
    private val file = File(context.filesDir, "audit.jsonl")

    @Synchronized
    fun log(action: String, params: JSONObject, decision: Decision, detail: String,
            success: Boolean, tier: Tier) {
        val rec = JSONObject().apply {
            put("ts", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
            put("action", action)
            put("params", params.toString())
            put("decision", decision.value)
            put("detail", detail.take(500))
            put("success", success)
            put("tier", tier.value)
        }
        if (file.exists() && file.length() > 2L * 1024 * 1024) {
            runCatching {
                val tail = file.readLines().takeLast(2000)
                file.writeText(tail.joinToString("\n") + "\n")
            }
        }
        file.appendText(rec.toString() + "\n")
    }
}

/**
 * 设备执行器: 把已授权的动作真正落到设备上.
 * 返回 Pair(是否成功, 结果描述). 由无障碍服务实现.
 */
fun interface DeviceExecutor {
    fun run(action: String, params: JSONObject): Pair<Boolean, String>
}

/** 专家 set_setting 白名单键 (对齐 Privilege.kt / Python 版). */
private val SET_SETTING_KEYS = listOf("screen_brightness", "screen_off_timeout")

/**
 * 参数宽容归一化 (v0.3.0): 小模型常输出大小写不一 / 中文别名 / 多余空格, 能救则救, 不要直接拒绝.
 * 覆盖: 枚举参数 trim + 小写; press_key / swipe / set_setting 的常见中文别名.
 */
private val ENUM_ALIASES: Map<String, Map<String, String>> = mapOf(
    "press_key.key" to mapOf(
        "桌面" to "home", "主屏" to "home", "主页" to "home", "回桌面" to "home", "home键" to "home",
        "返回" to "back", "返回键" to "back", "后退" to "back",
        "多任务" to "recents", "最近任务" to "recents", "任务列表" to "recents",
        "确认" to "enter", "回车" to "enter", "确定" to "enter",
    ),
    "swipe.direction" to mapOf(
        "上" to "up", "向上" to "up", "下" to "down", "向下" to "down", "下滑" to "down",
        "左" to "left", "向左" to "left", "右" to "right", "向右" to "right",
    ),
    "set_setting.key" to mapOf(
        "亮度" to "screen_brightness", "屏幕亮度" to "screen_brightness",
        "息屏时间" to "screen_off_timeout", "屏幕超时" to "screen_off_timeout", "自动息屏" to "screen_off_timeout",
    ),
)

fun normalizeParams(action: Action, params: JSONObject): JSONObject {
    val out = JSONObject()
    params.keys().forEach { k -> out.put(k, params.opt(k)) }
    for (p in action.params) {
        val raw = out.opt(p.name)
        if (raw == null || raw == JSONObject.NULL) continue
        val v = raw.toString().trim()
        val alias = ENUM_ALIASES["${action.name}.${p.name}"]
        val mapped = alias?.get(v) ?: alias?.get(v.lowercase())
        when {
            mapped != null -> out.put(p.name, mapped)
            p.type == "enum" -> out.put(p.name, v.lowercase())
            action.name == "set_setting" && p.name == "key" -> out.put(p.name, v.lowercase())
            else -> out.put(p.name, v)
        }
    }
    return out
}

/** 需要联网权限的工具 (v0.4.0): 工程模式可关闭"给模型联网权限" */
private val WEB_ACTIONS = setOf("web_search", "fetch_url")

/**
 * v0.25.7: 是否会产生公网访问.
 * install_apk 的 path 可以是本地路径/文件名关键词(不联网)或 http(s) 下载链接(联网),
 * 仅后者受"给模型联网权限"门禁约束, 避免关闭联网后仍能借 APK 下载访问公网.
 */
private fun requiresInternet(actionName: String, params: JSONObject): Boolean {
    if (actionName in WEB_ACTIONS) return true
    if (actionName == "install_apk") {
        val p = params.optString("path").trim()
        return p.startsWith("http://", true) || p.startsWith("https://", true)
    }
    return false
}

class Gateway(
    private val profile: DeviceProfile,
    private val registry: ToolRegistry,
    private val audit: AuditLogger,
    private val confirmCb: (Action, JSONObject) -> Boolean = { _, _ -> true },
    private val executor: DeviceExecutor? = null,
    /** 专家模式 (root/Shizuku 提权) 开关: 默认关闭; 关闭时专家工具一律拒绝 */
    private val expertEnabled: () -> Boolean = { false },
    /** 工程模式 "关闭限制网关" (v0.4.0): true 时跳过专家门禁/参数校验/确认/注入隔离, 已注册工具直接放行 */
    private val gatewayBypass: () -> Boolean = { false },
    /** 模型联网权限 (v0.4.0): false 时 web_search / fetch_url 被拒 */
    private val internetEnabled: () -> Boolean = { true },
) {
    fun check(actionName: String, params: JSONObject, sourceText: String = ""): CheckResult {
        val action = registry.get(actionName)
            ?: return CheckResult(Decision.DENY, "未知工具: $actionName")

        // 0.1 联网权限门禁: 给模型互联网权限 (默认开), 工程模式可关 (不受关闭限制网关影响)
        if (requiresInternet(action.name, params) && !internetEnabled()) {
            return CheckResult(Decision.DENY, "联网权限已关闭：在「设置 → 工程模式」里开启「给模型联网权限」")
        }

        // 0.2 工程模式: 关闭限制网关 —— 已注册工具全部直接放行 (不确认/不拦截/不隔离).
        //    仅用于工程调试/自动化测试; 开关入口带警告弹窗, 且开启时界面有红色持续警示.
        if (gatewayBypass()) {
            return CheckResult(Decision.ALLOW, "工程模式·网关限制已关闭，直接放行")
        }

        // 0.2 专家模式门禁: 提权工具默认关闭, 必须用户在 App 里明确开启后才开放
        if (action.expert && !expertEnabled()) {
            return CheckResult(Decision.DENY, "专家模式未开启：「$actionName」需要 root 或 Shizuku 提权")
        }

        // 1. 参数宽容归一化 + 必填参数校验: 模型漏参数时在确认前就拒绝, 不让用户白点一次确认
        val norm = normalizeParams(action, params)
        for (p in action.params) {
            if (!p.required) continue
            val v = norm.opt(p.name)
            val missing = v == null || v == JSONObject.NULL || (v is String && v.isBlank())
            if (missing) return CheckResult(Decision.DENY, "缺少必填参数: ${p.name}")
            if (p.type == "enum" && p.choices.isNotEmpty() && v.toString() !in p.choices) {
                return CheckResult(Decision.DENY, "参数 ${p.name} 取值必须是 ${p.choices.joinToString("/")} 之一")
            }
        }
        if (action.name == "set_setting" && norm.optString("key", "") !in SET_SETTING_KEYS) {
            return CheckResult(Decision.DENY,
                "参数 key 取值必须是 ${SET_SETTING_KEYS.joinToString("/")} 之一（也可写中文：亮度 / 息屏时间）")
        }

        // 2. 风险分级 (v0.3.0 减负): 设备内存档位只影响推理配置/模型推荐, 不再当权限门槛
        //    (之前 C 档设备禁一切写操作, 把可用内存偏低的真机也误伤了).
        //    安全防线靠: 专家门禁 / 风险分级 + 用户确认 / 污点检查(仅不可信来源) / 全量审计.
        if (action.risk in listOf(Risk.WRITE, Risk.DANGEROUS) && sourceText.isNotEmpty()) {
            val taint = checkTaint(sourceText)
            if (taint.tainted) {
                return CheckResult(Decision.QUARANTINE, "检测到疑似提示注入", taint)
            }
        }
        if (action.risk in listOf(Risk.WRITE, Risk.DANGEROUS)) {
            return CheckResult(Decision.CONFIRM, "${action.risk.value} 动作需确认")
        }
        return CheckResult(Decision.ALLOW, "只读动作放行")
    }

    /**
     * 执行动作: 通过检查 + 确认后, 交给 DeviceExecutor 真正落到设备.
     * 未接执行器时明确返回"演示模式", 绝不假装成功. 返回 (成功, 结果).
     */
    fun execute(actionName: String, params: JSONObject, sourceText: String = "",
                confirmed: Boolean = false): Pair<Boolean, String> {
        val action = registry.get(actionName)
        val norm = if (action != null) normalizeParams(action, params) else params
        val check = check(actionName, norm, sourceText)

        if (check.decision == Decision.DENY || check.decision == Decision.QUARANTINE) {
            audit.log(actionName, norm, check.decision, check.reason, false, profile.tierEffective)
            return false to check.reason
        }
        if (check.decision == Decision.CONFIRM && !confirmed) {
            if (action != null && !confirmCb(action, norm)) {
                audit.log(actionName, norm, Decision.DENY, "用户取消确认", false, profile.tierEffective)
                return false to "用户取消确认"
            }
        }

        val (ok, detail) = if (executor != null) {
            // 执行层任何异常都要兜住: 不能让单个动作把整个 App 带崩
            try {
                executor.run(actionName, norm)
            } catch (t: Throwable) {
                // 含 StackOverflowError 等 Error: 执行层任何异常都不能把整个 App 带崩
                false to "执行异常：${t.message ?: t.javaClass.simpleName}"
            }
        } else {
            false to "演示模式：未接设备执行器，未对手机做任何操作"
        }
        val result = if (ok) detail else "未执行：$detail"
        audit.log(actionName, norm, check.decision, result, ok, profile.tierEffective)
        return ok to result
    }
}
