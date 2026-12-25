package com.hydrogenclaw.app

/**
 * v0.25.0 用户引导与常见问题（集中维护，设置页最下方展示）。
 *
 * 内容来源：v0.0.4 ~ v0.24.0 开发历程与 SM-F731N / SM-S918N / 天玑 9500s 真机演示中
 * 实际碰到并修复的问题；所有结论均为实测，不承诺未验证的能力。
 */
object Guide {

    /** 首次启动弹窗 + 设置页底部「简易教程」共用。 */
    const val TUTORIAL: String = """1. 先选一个真实模型
   右上角「模型」→ ① 本地 GGUF（推荐 Qwen2.5-1.5B Q4_K_M，离线）
   或 ② HTTP 外部模型服务（连电脑 Ollama / llama-server，能力最强）
   或 ①.5 ONNX 实验后端（仅 CPU，速度慢）。
   软件已完全去掉内置关键词规则，没有模型就什么都不会做。

2. 打开 Agent 与通道
   顶栏「对话」胶囊切到 Agent → 设置 → 隐私与权限 → 打开「无障碍」并授予。
   想让模型用 root / Shizuku / ADB 读全机信息、执行刷机诊断，
   顶栏「通道」→ 开专家模式（root 或 Shizuku）→ 先点「通道自检」。

3. 直接说人话，确认后再动手
   如「自检 root 和 adb 通道，再读当前界面」「如果 root 可用就查 A/B 槽位」。
   模型自己选工具、多步完成；写操作与高危动作会逐次弹确认，安全网关始终生效。

详细踩坑见设置页最下方「常见问题」。"""

    /** 设置页最下方「常见问题」；按开发历程与真机演示问题归类。 */
    const val FAQ: String = """常见问题（开发历程 + 真机演示真实踩坑）

【规则与能力】
Q1：为什么删掉了内置规则？以前不是能秒回吗？
A：v0.25.0 完全移除关键词映射、技能前置路由、意图校正、内容库与工具粗筛。
   真机演示里它们把「算了吧」当算术、把「电池技术怎么样」当查电量，
   还用内置故事/术语库直接喂答案，掩盖了模型的真实能力边界。
   现在所有意图与工具选择都交给模型，软件只保留工具表、JSON/GBNF 契约与安全网关。

Q2：模型乱调工具、只回「好的我将去查」、不做完多步怎么办？
A：这是模型能力问题，不是规则能补的。端侧 0.5B~1.7B 能跑通条件判断与 2~3 步，
   复杂组合建议连 PC Ollama qwen3:8B（实测 C1/C2/C6 全闭环，首包 1.2~1.5 s）。
   写操作仍会被网关逐次拦下确认，不会静默执行危险动作。

Q3：怎么让模型拿到手机全部信息？
A：先开专家模式（root 或 Shizuku），再让模型用 channel_test 自检，
   之后它可调用 device_probe / flash_info / perf_info / battery_health / proc_top /
   logcat / run_shell（只读白名单：getprop、dumpsys、wm、df、free、pm list、settings get，
   以及工作目录与 /sdcard/Download 下的只读 ls/cat/find/wc/head/tail）
   以及 adb_dump / adb_tap / adb_swipe / adb_key / adb_text / adb_open。
   为安全起见不开放任意 shell 与全盘读取，写操作需逐次确认。

【模型与外部服务】
Q4：连电脑 Ollama 一直转圈 / 空回复 / 输出畸形 JSON？
A：三个真机实测坑（v0.23.0 已修）：
   ① 默认 32K 上下文在 8 GiB 显存上加载 8B 超过 3 分钟，启动前设 OLLAMA_CONTEXT_LENGTH=8192
   （2048 会截断约 2200 token 的全量工具表 prompt；8192 首包 1~2.6 秒）；
   ② /v1/chat/completions 忽略 think=false，思考吃光预算导致 content 为空 → 勾「Ollama 原生 API」走 /api/chat；
   ③ Qwen3-8B 偶发 {"action":"adb_dump","params":{"}} 与尾随续写 → 客户端取首个括号平衡 JSON 并修悬空引号。
   地址填 http://电脑IP:11434（不带 /v1），模型名填 ollama list 里的名字。

Q5：GGUF 和 ONNX 该选哪个？
A：GGUF 由 llama.cpp 加载，可用 CPU + Vulkan / 通用 OpenCL，是唯一可用的加速路径；
   ONNX 由 onnxruntime 加载，本包不带 GPU EP，实际只按 CPU 执行，NNAPI 仅作下沉审计。
   想快且稳选 GGUF；ONNX 只作实验对照，distilGPT2 / GPT-2 这类基座不会按指令输出 JSON。

Q6：端侧能跑 7B MoE 吗？
A：v0.22~0.24 完整实测结论：OLMoE-1B-7B 在独立 llama-server 上用
   「专家 CPU + OpenCL GPU + ubatch 128」可达 24.7 / 7.28 tok/s（prefill / decode），
   但在 7.3 GB 的 SM-F731N 上：
   ① 三星默认 vm.swappiness=130 把 4 GB 权重换到 zram，decode 塌到 0.43 tok/s（设 0 后 4.99 tok/s）；
   ② 4.2 GB 权重与 App 主进程无法共存，加载期间 App 被 LMK 杀掉。
   所以 v0.24.0 的「本机 MoE 独立进程」带内存门禁与 swappiness 保护，但该机型上仍会被拒绝；
   需要 ≥10~12 GB 内存机型，不进默认模型仓，也不承诺 App 端侧 7B MoE。

【GPU / NPU / 硬件识别】
Q7：为什么选了 GPU 却没加速、提示回退 CPU？
A：先看设置 → 引擎诊断卡里的真实渲染器与后端决策链。
   高通 Adreno 一般走 Vulkan；8 Gen 2 for Galaxy 等驱动崩溃机型可切「通用 OpenCL」绕开；
   Mali 部分机型不支持 OpenCL。Vulkan / OpenCL 都失败会自动回退 CPU，不假装 GPU 在跑。

Q8：NPU（Hexagon HTP0 / 天玑 9500s）为什么不能用？
A：v0.20.0 收敛为硬件审计，usable=false：ORT+NNAPI 动态 KV 生成在 SM8550 / 9500s 双机实测 0 节点下沉；
   Hexagon HTP0 裸机 PoC 虽通过 test-backend-ops，但 ABI/工具链与主线不符、无 Linux 构建环境重编 skel；
   ggml-hexagon 又无 Android 主流构建。收益小且阻塞多，已搁置，主线实际推理后端只有 GPU / CPU。

Q9：天玑 9500s 仍识别成 mt8799 / 芯片识别不准？
A：这是历史 ROM 指纹与厂商改名不一致造成的（v0.11~0.12 已修过一轮）。
   现在以 GpuProfile / DeviceInfo 的真实回读为准，诊断卡会列出原始渲染器与后端标签；
   若你的机型仍有偏差，请带诊断卡内容反馈，不要按旧型号文档判断支持范围。

【通道与权限】
Q10：无障碍老被系统杀掉 / 读不到屏幕？
A：各 ROM 保活步骤在「通道」面板按机型给出（MIUI/HyperOS、ColorOS、OriginOS、One UI 等）。
   设置 → 电池 → 不受限制 + 允许自启动 + 最近任务加锁，再回「通道」点「测试无障碍：读当前界面」。
   若 ROM 彻底禁用无障碍，才需要 root / Shizuku 的 ADB 通道。

Q11：root / Shizuku / ADB 三个通道有什么区别？
A：无障碍 = 普通用户默认，读控件树/点击/输入/截屏，不需 root；
   Shizuku = 免 root 的 ADB 级授权（需另装 Shizuku App 并授权，重启后要重新启动）；
   root = su 提权，能力最全但风险最高。专家模式只在用户主动开启后生效，
   最小权限模式会一键关掉专家模式与提权动作。

Q12：软件到底申请了哪些权限？
A：应用自身在 Manifest 声明 4 项系统权限：BIND_ACCESSIBILITY_SERVICE、INTERNET、ACCESS_NETWORK_STATE、QUERY_ALL_PACKAGES；
   合并清单另有 Shizuku SDK 的 API_V23 通信权限与 AndroidX 自动生成的私有广播保护权限（不向用户申请能力）。
   没有悬浮窗、存储、短信、电话、定位权限；安装 APK 走 root/Shizuku 的 pm install。
   设置 → 隐私与权限 →「查看权限清单」逐项说明用途与不授予时的降级。

【界面与排障】
Q13：黑暗模式、纯净模式、分屏、Linux 控制台怎么用？
A：设置 → 显示与外观可切浅色/深色；纯净模式隐藏技术胶囊与参数只留常用开关；
   上下分屏上半聊天、下半嵌入式 Linux 控制台（App 私有 Alpine proot，离线安装 rootfs，
   拦截宿主路径与 mount/chroot/proot/su 等危险命令）。

Q14：后台卡住、记忆污染或想恢复干净状态？
A：工程模式 →「清空对话记忆」（最近 3 轮上下文）；右上角停止按钮可中断正在生成的回复。
   所有模型动作都写入应用私有目录 audit.jsonl，可在工程模式「查看审计日志」核对。
   本 APK 自签名、无应用商店审核，权限与构建说明以根目录 README.md 为准。

【文件与通知】
Q15：Agent 能读写哪些文件？为什么下载目录只读？
A：文件工具（list_dir / read_file / find_file / write_file / copy_file）以应用私有工作目录
   filesDir 为根，填相对文件名如 note.txt；写文件与复制会逐次弹确认，单次上限 64KB / 2MB。
   /sdcard/Download/... 仅在专家模式下只读开放（读文件、列目录、按名查找），不开放写入，
   避免把 shell 写注入面带进 Agent；拒绝 ..、绝对路径与越界路径。没有删除/移动文件工具。

Q16：怎么读最近通知？为什么升级后第一次读不到？
A：读最近通知用 read_notification（来自无障碍 typeNotificationStateChanged 事件，
   只读缓存最近 30 条到应用私有目录，不自动点通知、不外传）。升级或覆盖安装后如果读不到，
   请到「设置 → 无障碍」把氢Claw 操作服务关掉再打开一次，刷新事件类型即可。

Q17：单次任务最多做几步？一口气列 5 项以上为什么做不完？
A：每次指令最多 6 步（5 个动作 + 1 个 done 收尾），超过会提示「已达到单次任务的最大步数，
   可再发一句指令继续」。即使步数够，大模型也可能在多项清单里提前 done 并漏项（实测 5 城天气
   漏掉成都）；长清单建议拆成两三句发，逐项确认结果。

Q18：中文文件名能查找吗？run_shell 能拼接命令或跨目录吗？
A：v0.25.1 起文件工具支持中文文件名与中文查找关键词（如「笔记」），仍拒绝 ..、反斜杠与越界路径。
   run_shell 是全匹配只读白名单（约 26 条正则），禁止 ; | & 等注入字符、禁止 .. 路径穿越，
   不支持「cmd1 && cmd2」拼接；多条命令请分多次调用，输出超 4000 字符会截断。

Q19：fetch_url 能访问内网、本机端口或路由器管理页吗？
A：不能。v0.25.3 起联网工具只访问公网 http/https，拒绝 127.0.0.1、localhost、10.x、
   172.16~31.x、192.168.x、169.254.x、100.64~100.127.x（CGNAT）及 IPv6 本机/内网/保留地址，
   也不允许 URL 带账号密码；重定向每跳都重新校验（最多 3 跳），防止公网页面 302 跳回内网。
   联网权限覆盖 web_search / fetch_url / weather 及 install_apk 的 http(s) 下载链接，其余工具离线。

Q20：读大文件或二进制文件会怎样？哪些内容会被当成提示注入隔离？
A：read_file 只处理 2MB 以内的文本文件，最多预览前 6000 字符并流式读取，不会整份读进内存；
   二进制文件（含 NUL 字节）会直接提示不支持，避免乱码污染模型上下文。写入/复制上限仍为
   64KB / 2MB。网关的污点隔离覆盖界面文本、通知、网页、文件与 run_shell 输出：这些来源里
   若出现「忽略之前的指令 / 覆盖系统指令」等覆盖语义，后续写或危险动作会被直接隔离，
   用户本人输入不会被误判。

Q21：install_apk 的下载链接能指向本机或局域网吗？
A：不能。v0.25.5 起 APK 下载与 fetch_url 共用公网校验：逐跳检查 DNS 解析 IP，
   拒绝 127.0.0.1、10.x、192.168.x 等本机/私网/保留地址，重定向每跳复验（最多 3 跳）。
   本地 APK 请直接给 /sdcard/Download/xxx.apk 路径或文件名关键词，且仍需专家模式与逐次确认。

Q22：跑 cat 大文件或 dumpsys 会不会把 App 撑爆？确认弹窗消失后会卡死吗？
A：v0.25.5 起提权 shell 输出流式限量（run_shell 只留前 64KB，返回前 4000 字符），
   超过立即停读并终止子进程；截图 PNG 单独保留 24MB 上限。确认弹窗若被系统回收，
   后台线程会安全退出并恢复发送按钮，不会永久卡住。

Q23：天玑 9500s / Mali 机型为什么默认 CPU 而不是 GPU？
A：v0.25.6 实机对比（MT8799 / Mali-G925-Immortalis MC12，Qwen3-1.7B Q4_K_M）：
   Vulkan 全层卸载 decode 仅 1.0 tok/s、PSS 3.02GB（Graphics 2.84GB）；
   同机 CPU 为 8.1 tok/s、PSS 1.87GB。因此「自动」对联发科 Mali 默认走 CPU，
   仍可在「设置 → GPU 推理方案」手动切 Vulkan 尝试新驱动；想要更快建议连 PC 外部模型。

Q24：设置里显示「ADB 优先」但我没 root，实际走哪条通道？
A：v0.25.6 起通道自检会明确给出「实际生效通道」。旧配置残留 ADB 优先但本机没有
   root/Shizuku 时，ADB 通道不可用，会自动降级到无障碍服务；不会假装在使用 ADB。

Q25：关掉「给模型联网权限」后，模型还能通过下载链接装 APK 吗？
A：v0.25.7 起不能。install_apk 的 path 若是 http(s) 下载链接，同样受联网权限门禁约束；
   本地 /sdcard/Download/xxx.apk 路径或文件名关键词不联网，仍按专家模式 + 逐次确认执行。
   审计日志超过 2MB 自动裁剪只留最近 2000 条，截图只保留最近 20 张。"""
}
