# 氢Claw (HydrogenClaw) v0.25.10

[中文](README.md) · [English](README.en.md) · [Deutsch](README.de.md)

> **使用责任与安全声明**：本项目涉及无障碍、root / Shizuku / ADB 等高权限能力，使用前请阅读 [免责声明](DISCLAIMER.md)（含 AI 辅助开发披露）与 [安全策略](SECURITY.md)。

端侧 / 外部真实模型 + 受限能力网关的 Android 手机执行 Agent。**不喂答案、不用内置关键词规则假装理解、不谎报 NPU/GPU/能力边界**：模型在安全网关约束下真实利用手机权限通道，完成力所能及的任务。

> **交付物**：根目录 `氢Claw-v0.25.10.apk`（= `android/app/build/outputs/apk/release/app-release.apk`，自签名 release，arm64-v8a / x86_64，签名指纹见文末）。
> **文档收敛**：全项目只保留本 `README.md` 的三语版本（`README.md` / `README.en.md` / `README.de.md`，当前能力、实测矩阵、权限、踩坑、构建）与 `docs/CHANGELOG.md`（逐版本历史）；`docs/evidence/*.log` 与 `docs/img-*.png` 为原始证据，不再维护其他平行 md。

---

## 1. v0.25.0 做了什么

1. **完全去掉软件内置规则**：删除 `RuleLlm`、`Router.kt`、`Skills.kt`（路由部分）、`IntentGuard.kt`、`OnnxToolPick.kt`、`KnowledgeSkills.kt`、内置故事/笑话/脑筋急转弯内容库、创作关键词模板、意图校正、工具粗筛与 `more_tools` 二级展开；Python 镜像同步删除 `router.py` / `intent_guard.py` / `knowledge.py` 及对应测试。所有意图与工具选择由真实模型面对**当前权限下的全量工具表**完成；专家工具在非专家模式下连 GBNF grammar 都不暴露。
2. **安全网关与最小权限保持不变**：风险分级（`READ_ONLY` / `WRITE` / `DANGEROUS` / `FORBIDDEN`）、专家门禁、只读 shell 白名单、联网开关、污点检查、写操作逐次确认、全量 `audit.jsonl`；不开放任意 shell，不申请短信/电话/存储/悬浮窗权限。
3. **权限清单对齐 `AndroidManifest.xml`**：安装时只声明 4 项权限，App 内「查看权限清单」与本文一一对应。
4. **首次启动简易教程**：首启弹 3 步上手；设置页最下方保留「简易教程」入口与「常见问题」（按开发历程 + 真机演示问题整理，见 `Guide.kt`）。
5. **选项描述打补丁**：清理模型档位、Agent 开关、权限、adb_tap 参数、纯净模式等处「技能路由 / 内容库 / REQUEST_INSTALL_PACKAGES」等过时表述。
6. **不同模型实现的通道能力实测**（见第 2 节），并诚实记录能力边界。

---

## 2. 不同技术实现 × 权限通道能力实测

测试机：**Samsung SM-F731N / Galaxy Z Flip5 / 骁龙 8 Gen 2 / Android 16 / 7.3 GB RAM / Adreno 740 / root**（v0.25.0~v0.25.5）；**Lenovo TB711FU / 天玑 9500s (MT8799) / Mali-G925-Immortalis MC12 / Android 17 API 37 / 7.4 GB RAM / 非 root**（v0.25.6 第四轮真机，`docs/evidence/2026-12-25-mt8799-test.log`；v0.25.7 第五轮边界用例 `docs/evidence/2026-12-25-round5-test.log`）；**双机交叉回归**（v0.25.7 第五轮，root 机专家模式与联网门禁，`docs/evidence/2026-12-25-root-round5-test.log`）；外部模型来自 PC Ollama 0.12.11 + `qwen3:8B`（RTX 4060 Laptop，建议 `OLLAMA_CONTEXT_LENGTH=8192`：2048 会截断约 2200 token 的全量工具表 prompt，32K 加载会卡死）。

### 2.1 通道与工具事实

| 通道 | 触发条件 | 模型可用的真实工具 | 能拿到的手机信息 / 能做的事 |
|---|---|---|---|
| 无障碍（默认） | 用户在「设置 → 无障碍」开启 `HclawAccessibilityService` | `ui_dump`、`screenshot`、`tap`、`swipe`、`input_text`、`launch_app`、`list_apps`、`device_info`、`weather`、`web_search`、`fetch_url`、`read_notification`、`read_file`、`list_dir`、`find_file`、`write_file`、`copy_file`、`calc`、`date_time`、`battery`、`copy_text`、`open_app`、`open_settings_page`、`random` 等 | 当前界面控件树与截图、按文本/坐标点击、输入、滑动、启动应用、已装应用列表、最近通知、本机只读摘要、联网检索；工作目录内带边界的文件读写/列目录/查找/复制（写操作逐次确认） |
| root / Shizuku（专家模式） | 用户主动开「专家模式」并授权 | 上述全部 + `flash_info`、`device_probe`、`perf_info`、`battery_health`、`proc_top`、`logcat`、`run_shell`（只读白名单）、`reboot_to`、`set_setting`、`install_apk`、`force_stop`、`system_switch`、`press_key` | BL 锁状态、A/B 槽位、分区、CPU/GPU 频率、温控、电池健康/循环、进程排名、日志、`getprop`/`dumpsys`/`wm`/`df`/`free`/`pm list`/`settings get` 及 `/sdcard/Download` 与工作目录的只读 `ls`/`cat`/`find`/`wc`/`head`/`tail`、亮度/超时等白名单设置、静默安装 APK |
| ADB 通道（专家模式） | 无障碍不可用或用户偏好 ADB；需 root/Shizuku 提权 | `adb_dump`、`adb_tap`、`adb_swipe`、`adb_text`、`adb_key`、`adb_open`，以及提权截屏 | 不依赖无障碍的 `uiautomator dump` / `input tap·swipe·text·keyevent` / `monkey·am start` / `screencap` |

**安全边界**：白名单只读命令 + 网关二次校验，不提供任意 shell、写文件/列目录/全盘文件读取、通知监听、短信/电话/定位；`reboot_to` 等危险动作需强确认。所以「全部信息」= 上述只读通道可观测的全部设备状态，不含需要越权或不存在接口的数据。

### 2.2 实测矩阵（无内置规则，全量工具表）

| 模型实现 | 后端与上下文 | 无障碍单通道 | 专家模式 root / Shizuku / ADB | 多步与复杂条件 | 诚实结论 |
|---|---|---|---|---|---|
| **PC Ollama `qwen3:8B`**（HTTP `/api/chat` + `think=false`） | 外部 PC，决策步 512 tok；首包 1.2~1.5 s | ✅ `tap → screenshot → done` 三条用例全通过（「点一下测试靶再截个图」「用无障碍点击测试靶，然后截个图」「点击 486,640 再截个图」）；非专家模式只暴露 31 个工具，不再误选 `adb_tap` | ✅ `flash_info → done`（BL 锁 0 / orange，4.1 s）；`channel_test → adb_dump → done`（9~10 s）；`adb_tap {"x":"测试靶"} → screenshot → done`；`set_setting(brightness=120) → 确认 → screenshot → done` | ⚠️ 2~3 步稳定；**5 项并列全机信息清单仍会提前 `done` 并幻觉总结**（只查 `flash_info` 就宣称其余字段已获取） | 当前综合能力最强，适合复杂权限任务；多字段清单仍依赖模型自身规划能力，软件不以规则掩盖 |
| **本地 GGUF `Qwen3-1.7B-Q4_K_M`**（llama.cpp JNI，CPU / Vulkan / OpenCL） | 端侧，上下文 4096（无规则后全量工具表 prompt 约 2555 tok，2048 会直接报超长） | ✅ 单步 `ui_dump → done` 成功，首包约 39.6 s | ⚠️ 能选 `ui_dump`/`screenshot`，但条件任务「如果 root 可用就查 A/B 槽位」连续误选 `device_probe`/`battery_health`/`device_probe`，4 步耗尽未调用 `flash_info` | ❌ 1.7B 在全量 49 工具表下工具选择弱 | 适合离线单步读屏；复杂权限判断请连外部更强模型 |
| **本机 HTTP `llama-server` + Qwen3-1.7B** | 端侧独立进程，prompt 4633 字符 / 49 工具 | ⚠️ 未能在 90 s 内完成首步：prefill 从 79 tok/s 跌到 14.95 tok/s，仅处理 1408/约 2250 tokens | ⚠️ 同上 | ❌ 端侧 CPU 预填充过慢 | 1.7B 级别不适合无规则全量工具表；不通过关键词粗筛伪造可用性 |
| **ONNX 实验后端**（onnxruntime，CPU） | 端侧，NNAPI 仅审计不执行 | ⚠️ 基座模型（distilGPT2 / GPT-2）不会按指令输出 JSON，已被显式拦截并提示换 instruct 档 | ❌ 同左 | ❌ | 只作实验对照，非主线 |
| **本机 MoE 独立进程**（OLMoE-1B-7B，专家 CPU + OpenCL GPU） | root 门禁 + 独立 `llama-server`；需 ≥10~12 GB 内存 | 不适用于 7.3 GB 机型 | ⚠️ 服务端异构 24.7 / 7.28 tok/s（prefill/decode），但 SM-F731N 上 `vm.swappiness=130` 换出 zram 使 decode 塌到 0.43 tok/s，且 4.2 GB 权重与 App 共存触发 LMK | ❌ 当前机型被内存门禁诚实拒绝 | v0.24.0 路线 2 实现完整但受硬件内存硬墙限制，不进默认模型仓 |

> 关键修复记录：
> - `grammarNames` 未按 `expertEnabled` 过滤 → 非专家模式模型误选 `adb_tap` 被网关拒绝；已修为连 grammar 都只暴露 `expert=false` 工具，并在 prompt 明写「读屏点击用 `ui_dump`/`tap`/`screenshot`，不要输出 `adb_*`」。
> - `adb_tap` 被模型填成 `{"x":"测试靶","y":"测试靶"}` 导致搜索「测试靶 测试靶」失败；已修为 `x == y` 时只按 x 文本查找，并改参数说明「按文本点击时只填 x，留空 y」。
> - 测试脚本 `uiautomator dump` 会注册 `UiAutomation` 并临时解绑无障碍服务；已改为只在等「同意执行」弹窗期间轮询，点完即停。

### 2.3 信息检索 / 文件处理 / 命令行使用体验实测（v0.25.0，PC Ollama `qwen3:8B` + 专家模式 root）

首包 0.7~2.6 s，单步任务 2.4~4.4 s，多步（3 步）5.4 s，写操作含确认弹窗 6.3 s。工具选择准确率极高，失败几乎全部来自「工具本身未实现 / 能力边界」而非模型选错。

| 场景 | 用例 | 结果 | 说明 |
|---|---|---|---|
| 信息检索 | 本机型号/芯片/内存/存储 | ✅ | `device_info → done`，7.0 GB 内存 / 127.7 GB 可用 |
| 信息检索 | 北京天气 | ✅ | `weather → done`，Open-Meteo 实时 + 3 日预报，总结准确 |
| 信息检索 | 读网页 `https://example.com` | ✅ | `fetch_url → done`，标题与正文摘要准确 |
| 信息检索 | 联网搜索「2026 骁龙 8 Elite Gen 5 规格」 | ⚠️ | 网关放行但 Bing RSS 返回无关结果（节假日通知）；模型诚实说「未找到」，未幻觉 |
| 信息检索 | 已装应用数量 | ✅ | `list_apps → done`，73 个准确 |
| 信息检索 | 读当前屏幕文字 | ✅ | 专家模式下选 `adb_dump`（读屏成功，优先通道为 ADB 而非无障碍） |
| 信息检索 | 读最近通知 | ❌→✅ | 原 `read_notification` 是空壳；已把无障碍事件扩到 `typeNotificationStateChanged` 并落盘缓存（最多 30 条），实测读出 `氢Claw通知测试：通知正文：ABC 三档功能已就绪` |
| 文件处理 | 列目录 / 读文件 / 写文件 / 复制 / 查找 | ❌→✅ | 新增 `FileTools.kt` 文件工具组：`list_dir`、`read_file`、`write_file`、`copy_file`、`find_file`，以 `filesDir` 为根；实测列目录、`read_file("hclaw_ux_test.txt")` 读出真实内容、`write_file("note.txt")` 26 字节（confirm 后执行）、`copy_file → backup.txt` 41 字节、`find_file("note")` 命中 `note.txt` |
| 文件处理 | 下载目录只读 `/sdcard/Download/hclaw_dl.txt` | ✅ | 专家模式下 `read_file` 读出真实内容；`write_file` 到下载目录被拒绝「写操作仅支持工作目录；下载目录只读」 |
| 文件处理 | `../../etc/passwd` 越界 | ✅ 拒绝 | 模型先选 `reply` 拒绝；`run_shell cat ../../etc/passwd` 与 `read_file` 的 `..` 均被白名单/canonical 校验拦截 |
| 命令行 | `run_shell getprop ro.boot.slot_suffix` / `df -h` | ✅ | 只读白名单放行，该机型该属性无输出，如实报「无输出」；`df -h` 真实输出 |
| 命令行 | 两条 `getprop` 并列查询 | ✅ | 分 3 步逐条执行后 `done`，未提前收尾 |
| 命令行 | `proc_top` / `logcat` | ✅ | 真实进程排名与 error/warning 日志 |
| 命令行 | 扩展只读白名单 `ls -la /sdcard/Download`、`cat /sdcard/Download/hclaw_dl.txt`、`find /sdcard/Download -maxdepth 2 -iname '*hclaw*'`、`wc -l .../files/hclaw_ux_test.txt` | ✅ | 四条均真机通过，返回真实目录/内容/命中文件/行数；`-iname` 支持单引号通配但整条命令仍需全匹配白名单 |
| 命令行 | `rm -rf /sdcard/Download`、`cat /etc/passwd`、`su -c 'rm x'` | ✅ 拒绝 | 只读白名单拦截，不开放任意 shell |
| 其他 | `calc` / `date_time` / `copy_text` / `battery+battery_health` / `open_settings_page` | ✅ | 576、时间星期、剪贴板、电量 99%+温度、`开发者选项` 中文别名已补齐 |
| 其他 | `set_setting(screen_brightness=120)` | ✅ | 网关 confirm → 用户点「同意执行」→ 回读一致，6.3 s |
| 其他 | 纯对话「一句话解释 A/B 槽位」 | ✅ | `reply` 两段式自由生成，无内置答案库 |

> 实测补丁（均零新增权限）：① A 组 `FileTools.kt`：带目录边界的文件工具组（写/复制逐次确认）；② B 组 `run_shell` 只读白名单扩到工作目录与 `/sdcard/Download` 的 `ls`/`cat`/`find`/`wc`/`head`/`tail`；③ C 组无障碍事件扩到 `typeNotificationStateChanged` 并落盘缓存，恢复 `read_notification`；④ `open_settings_page` 补中文别名；⑤ `actionLabel` 清理 `send_message` 残留；⑥ FAQ 的 Ollama 上下文建议由 2048 改为 8192（2048 会截断全量工具表 prompt）。
>
> **仍存在的诚实边界**：不开放任意 shell、不提供删除/移动文件、禁止全盘文件读取、下载目录只读、写操作逐次确认、联网工具只访问公网（禁止本机/内网/保留地址与跳内网的重定向）；`run_shell` 仍是全匹配只读白名单（约 26 条正则，禁止 `..` 穿越与 `;`/`|`/`&` 拼接）。应用内虽有 proot 嵌入式 Linux 控制台与分屏，但那是手动入口，Agent 工具表不暴露。新装或升级后若读不到通知，需重新开关一次无障碍服务以刷新事件类型。

### 2.4 极限能力边界与 v0.25.1~v0.25.5 审计（真机 SM-F731N / qwen3:8B）

完整原始日志见 `docs/evidence/2026-12-25-limits-test.log` 与 `docs/evidence/2026-12-25-round2-test.log`。

| 维度 | 实测上限 / 结论 |
|---|---|
| 单次任务步数 | **6 步 = 最多 5 个动作 + 1 个 `done`**（v0.25.1 从 4 步上调，与 Python 镜像 `max_steps=6` 对齐）。超出提示「已达到单次任务的最大步数，可再发一句指令继续」；5 项以上清单即使步数够，模型仍可能提前 `done` 漏项（5 城天气实测漏掉成都，属模型能力边界） |
| 文件工具 | 工作目录 `filesDir`：读写/列/查/复制，支持中文文件名与中文关键词；写 ≤64KB、复制 ≤2MB、读 ≤2MB 且流式预览前 6000 字符、识别并拒绝二进制文件、列目录 ≤100 项、查找 ≤40 项 / 深度 ≤6；`/sdcard/Download` 仅专家模式只读；拒绝 `..`、反斜杠、越界绝对路径；无删除/移动工具 |
| 命令行（`run_shell`） | 约 26 条全匹配只读正则，输出截断 4000 字符；拒绝 `; \| & $ \` \"` 等注入字符、拒绝 `..` 路径穿越、不支持 `cmd1 && cmd2` 拼接；`ps -A` / `rm -rf` / `cat /etc/passwd` 均被拒；输出纳入污点来源 |
| 信息检索 | `weather` 走 Open-Meteo 结构化数据（最稳）；`web_search` 走 Bing RSS，相关性不稳定，模型会如实说「未找到」；`fetch_url` 取 300KB / 正文 1200 字符，**只允许公网 http/https**，逐跳校验 DNS 与重定向，禁止本机/内网/保留地址与 URL 账号密码 |
| 通知与污点 | 被动缓存最近 30 条通知；不可信来源（界面/通知/网页/外部文件/日志/`run_shell` 输出）接入网关污点检查，写/危险动作命中注入特征时 `QUARANTINE`；已收紧特征避免正常链接误伤 |
| 明确做不到 | 任意 shell、发短信/打电话、定位、悬浮窗、删文件/移动文件、全盘读文件、向下载目录写文件、探测本机/内网服务、后台自主点击、把 NPU 当推理通道 |

**v0.25.1 修掉的真实 bug**：① `run_shell` 白名单正则字符类含 `.`，`cat /data/user/0/.../files/../../../../../system/build.prop` 可在 root 下逃出工作目录读任意文件 → 双端新增 `..` 路径穿越门禁并收紧 Python 镜像绝对路径口径；② Android 端网关 `sourceText` 从未传入，污点检查是死代码 → 主链路接入不可信读取结果并收紧误报特征；③ Python 镜像 grammar 未限制连续空白、步数与 Kotlin 不一致 → 对齐；④ `find_file` 关键词与下载目录路径只允许 ASCII，中文文件名不可用 → 放开 Unicode 字母/数字（仍拒绝 shell 元字符与 `..`）。

**v0.25.2~v0.25.4 修掉的真实 bug**（第二轮真机测试，`docs/evidence/2026-12-25-round2-test.log`）：① `fetch_url` 无 SSRF 防护，真机成功读取 PC 局域网 `http://192.168.1.4:11434/api/tags` 并回显模型列表 → 双端新增公网校验（DNS 全部解析 IP + 重定向逐跳校验 + 禁止 URL 账号密码），期间真机又抓出 CGNAT 规则误写成 `100..107` 误伤 Cloudflare 公网 `104.20.23.154` → 精确收敛到 `100.64.0.0/10`；② `run_shell` 输出未纳入污点源，可从 Download 读注入文本再写文件绕过隔离 → `MainActivity.kt` 的 `untrustedReadActions` 补 `run_shell`，真机回归确认 `quarantine`；③ `read_file` 全量 `readText()` 无大小上限（实测 120MB 文件全量入内存）→ 双端改为 2MB 上限 + 流式限量读取，并识别 NUL 二进制文件避免乱码污染上下文；④ Python 镜像 `copy_file` 补 2MB 上限与 Kotlin 对齐；⑤ 核对 `audit.jsonl` 发现 `check` 阶段直接 `DENY`/`QUARANTINE` 的动作没有落审计（与 Python 镜像 `_audit` 不一致），`MainActivity.kt` 补齐审计记录。

**v0.25.5 修掉的真实 bug**（第三轮真机测试，`docs/evidence/2026-12-25-round3-test.log`）：① `install_apk` 的 http/https 下载链接未做 SSRF 校验，真机 r6c-1 成功下载 PC 内网 `http://192.168.1.4:11434/api/tags` 的 666 字节响应 → `PhoneSkills.downloadAndInstall` 复用 `WebTools.openPublicConnection` 公网逐跳校验，r7-2 直接拒绝；② `Privileged.waitAndRead` 流式读取无输出上限，真机 r6-1 `cat /sdcard/Download/big30.txt` 把 30MB 全量读入内存（TOTAL PSS 272718KB）→ 增加流式限量（run_shell 64KB / 默认 256KB / 截图 24MB）与截断提示，r7-1 同用例 PSS 降至 122873KB（约 -55%）；③ `PhoneSkills.calc` 递归下降解析对超长嵌套会抛 `StackOverflowError`（Error 不被 `Exception` 捕获，可杀进程）→ 200 字符上限 + 显式捕获；④ `MainActivity.onSend` 无顶层异常保护、`askConfirm` 的 `CountDownLatch` 无 dismiss 兜底 → 任一异常或弹窗被系统回收都可能让 `busy` 永久卡死发送按钮，已补 `catch (Throwable)` 与 `setOnDismissListener`；⑤ `Gateway.execute` / `PhoneSkills` / Python 镜像 `_read` 与 `safe_calc` 同步补齐异常与限量防护。

**v0.25.6 修掉的真实 bug**（第四轮真机测试，天玑 9500s / Android 17 / 非 root，`docs/evidence/2026-12-25-mt8799-test.log`）：① `AUTO` 档对联发科 Mali 选 Vulkan 全层卸载，MT8799/Mali-G925 实测 Qwen3-1.7B decode 仅 **1.0 tok/s**、PSS **3.02GB**（Graphics 2.84GB），同机 CPU 为 **8.1 tok/s**、1.87GB → `GpuProfile.resolve(AUTO)` 仅骁龙走 Vulkan，Mali 默认 CPU（保留手动 Vulkan 入口），Python `hclaw/gpu.py` 同步；② 非 root 设备残留 `control_pref=adb` 时仍显示「优先：ADB 优先」并误导模型 → `ControlCenter.describe` / `selfTest` 明确「实际生效通道」与「ADB 不可用已自动降级」；③ 通知缓存只读 `EXTRA_TEXT`，漏 `EXTRA_BIG_TEXT` / `EXTRA_TEXT_LINES` → 补读并合并；④ Android 17 SELinux 拒绝读 `/sys/class/devfreq` 与 `/proc/loadavg` 时每秒重试刷 avc denied（12 秒约 24 条）→ 空列表 30s 退避 + loadavg 失败 10s 退避（回归降至 1 条）；⑤ `calc` 参数说明补中文算式转 ASCII 整式示例。FAQ 扩至 Q24；`pytest` 264 passed。

**v0.25.7 修掉的真实 bug**（第五轮双机交叉真机测试，`docs/evidence/2026-12-25-root-round5-test.log` / `round5-test.log`）：① 关闭「给模型联网权限」后 `web_search` 被拒，但 `install_apk` 的 http(s) 下载链接仍能公网下载（8 Gen 2 root 机实测下载 `https://example.com` 577 字节响应）→ `Gateway.kt` / `hclaw/gateway.py` 新增 `requiresInternet()`，`install_apk` 仅 URL 形式受联网门禁约束，本地路径/文件名关键词不误伤，回归 URL 被 `deny`、本地路径正常走到提权执行；② 设置页「关于」正文重复拼版本号（`氢Claw v0.25.6 v0.25.6`）→ 去掉重复 `VERSION`；③ 审计日志 `audit.jsonl` 超过 2MB 自动裁剪仅留最近 2000 条，截图目录仅保留最近 20 张。FAQ 扩至 Q25；`pytest` **265 passed**。

---

## 3. 权限清单（与 `AndroidManifest.xml` 一一对应）

**本应用在 `AndroidManifest.xml` 自身声明的系统权限（4 项）**

| 权限 | 为什么需要 | 不授予时降级 |
|---|---|---|
| `BIND_ACCESSIBILITY_SERVICE` | 系统绑定权限，需在「设置 → 无障碍」手动开启，用于读控件树、点击、输入、滑动、截屏 | 只能聊天与只读诊断；可改用专家模式 ADB 通道（需 root/Shizuku） |
| `INTERNET` | 下载 GGUF/ONNX 模型、天气、联网搜索/读网页、连 PC Ollama / HTTP 模型服务 | 仅本地模型与离线能力；联网工具明确报错 |
| `ACCESS_NETWORK_STATE` | 读取网络状态、镜像源健康度 | 网络状态显示不可用 |
| `QUERY_ALL_PACKAGES` | 按名打开/停止应用、列已装应用 | 应用列表与按名打开不可用 |

**合并清单里的另外两项非用户权限**：`moe.shizuku.manager.permission.API_V23`（Shizuku SDK 声明，仅用于与 Shizuku App 通信，需用户另行授权）；`com.hydrogenclaw.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`（AndroidX 自动生成的私有广播保护权限，不向用户申请能力）。

**非安装权限（用户主动开启或系统外部提供）**：root（`su`）、Shizuku（`rikka.shizuku.ShizukuProvider`）、厂商自启动/后台保活。

**明确没有申请**：`REQUEST_INSTALL_PACKAGES`（安装 APK 走 root/Shizuku 的 `pm install`）、`SYSTEM_ALERT_WINDOW`、存储、短信、电话、定位。

**安全推荐配置 = 最小权限模式**（设置 → 隐私与权限）：只开无障碍 + 只读诊断，自动关闭专家模式与提权动作，开启后禁止再开专家模式。

---

## 4. 快速开始

1. 安装根目录 `氢Claw-v0.25.10.apk`，首次启动会弹出「简易教程 · 3 步上手」（设置页最下方可随时重看）。
2. 右上角「模型」选一个真实模型：
   - **本地 GGUF**（离线，推荐 `Qwen2.5-1.5B Q4_K_M` 或 `Qwen3-1.7B Q4_K_M`）；
   - **HTTP 外部模型**（能力最强，填 `http://电脑IP:11434` + `ollama list` 的模型名；Ollama 0.12.x 请勾「Ollama 原生 API」并设 `OLLAMA_CONTEXT_LENGTH=8192`）；
   - **ONNX**（实验，实际 CPU）。
3. 顶栏「对话」切到 Agent；设置 → 隐私与权限 → 开启无障碍。需要全机诊断时，顶栏「通道」→ 开专家模式（root / Shizuku）→ 点「通道自检」。
4. 直接说人话，例如「自检 root 和 adb 通道，再读一下当前界面」「点一下测试靶再截个图」「如果 root 可用就查 A/B 槽位」。写操作会逐次弹「同意执行」确认。
5. 排障看设置页最下方「常见问题」；工程模式可看 `HclawAgent` 决策日志与 `audit.jsonl`。

---

## 5. 开发历程与真机演示踩坑（浓缩版）

逐版本完整记录见 `docs/CHANGELOG.md`；原始日志在 `docs/evidence/*.log`，真机截图在 `docs/img-*.png`。

| 阶段 | 真机 / 场景 | 碰到的问题与结论 |
|---|---|---|
| v0.0 ~ v0.10 | 模拟器 + 首台真机 | 从规则后端 → HTTP → 端侧 llama.cpp JNI + GBNF；无障碍真实执行；专家模式（root/Shizuku）与 ADB 通道；发现 0.5B 写不了长篇、中文按单 token 解码丢字节、基座模型只会续写 |
| v0.11 ~ v0.15 | 多机反馈 | 建 `Router` 表化/遥测/护栏、意图校正、内容库；无线 adb 回环配对/连接端口分离、系统 mDNS 发现；**后续证明这类确定性规则与内容库会误伤并喂答案，v0.25.0 全部删除** |
| v0.16 ~ v0.18 | SM-F731N（8 Gen 2 for Galaxy）、TB711FU（天玑 9500s / MT8799） | 8 Gen 2 Adreno Vulkan `createComputePipeline: ErrorUnknown` SIGABRT → 改 OpenCL 跑通（prefill 227~230 tok/s，decode 6.8~9.3 tok/s）；31 处 `dp(-1)` 在高 density 屏 UI 错位；Mali-G925 `clCreateContext` SIGABRT → Adreno-only 守卫；9500s 仍报 mt8799 是 ROM 指纹与厂商改名不一致，改以真实回读为准；Native 加 SIGSEGV/SIGABRT 处理器与崩溃后自动回退 CPU；思考段剥离与 token 预算补给 |
| v0.19 ~ v0.20 | NPU 五条路线评估 | 删 8 个无区别芯片特调档，收敛为自动 / 通用 Vulkan / 通用 OpenCL / CPU；ORT+NNAPI 动态 KV 0 节点下沉、`ggml-hexagon` HTP0 裸机 PoC 通过但 ABI 与工具链不符、QNN/NeuroPilot/MobiInfer 受限 → **NPU 执行搁置，仅硬件审计，`usable=false`**；新增黑暗模式、纯净模式、嵌入式 Linux 控制台与分屏；修 `applySystemBars()` 早于 `setContentView()` 的 NPE |
| v0.21 ~ v0.22 | HTTP 工具调用 + CPU/GPU 异构 MoE | 1.7B HTTP 在全量工具表混淆工具；MoE 专家 FFN 固定 CPU + 其余 OpenCL GPU、`ubatch<=128`，OLMoE 异构 6.6~8.2 tok/s；`flash_attn_type=DISABLED` 防 Adreno 闪退；默认上下文 2048 → 4096 |
| v0.23 | PC Ollama API | 32K 上下文 8B 加载卡死（设 `OLLAMA_CONTEXT_LENGTH=2048`）；`/v1/chat/completions` 忽略 `think=false` 导致空 content → 走 `/api/chat` + `think=false`；Qwen3 畸形 JSON → 客户端括号平衡提取与悬空引号兜底 |
| v0.24 | MoE 独立进程（路线 2） | 三星 `vm.swappiness=130` 把权重换到 zram，decode 塌到 0.43 tok/s（临时设 0 后 4.99 tok/s）；7.3 GB 机型 4.2 GB 权重与 App 无法共存被 LMK 回收 → 加内存门禁、`oom_score_adj=1000`、`moe_pending` 重连与 swappiness 恢复 |
| **v0.25.0** | **去规则 + 全通道能力审计 + 使用体验实测与 A/B/C 补全** | 删除全部内置规则与内容库；非专家模式 grammar 过滤专家工具；`adb_tap` 文本重复参数修复；首启教程与设置页 FAQ；Kotlin/Python 双端 `pytest` 249 passed；三条非专家无障碍用例与专家模式读机/写设置用例真机闭环；20+ 条使用体验用例后补 `read_file` 只读执行体与 `open_settings_page` 中文别名、Ollama 上下文建议改 8192；再按 A/B/C 补全 `FileTools.kt` 带目录边界的文件工具组、`run_shell` 只读白名单扩展到工作目录与 Download、`typeNotificationStateChanged` 通知读取与落盘缓存 |
| **v0.25.1 ~ v0.25.4** | **极限能力审计 + 两轮真机找 bug 与安全加固** | 6 步上限；修 shell 路径穿越、Android 污点死代码、中文文件名、`MAX_TASK_STEPS` 漂移；第二轮真机复现并修 `fetch_url` SSRF（含 CGNAT 规则误伤公网 104.x 的二次 bug）、`run_shell` 污点绕过、大文件全量入内存与二进制误读；FAQ 扩至 Q20、补齐 check 阶段拦截审计；`pytest` 261 passed |
| **v0.25.5** | **第三轮真机迭代：APK 下载 SSRF、shell 输出限量与异常兜底** | 真机复现 `install_apk` 内网下载与 30MB `cat` 内存放大；公网校验复用到 APK 下载、提权 shell 流式限量、算式长度与栈溢出防护、`onSend`/`askConfirm`/`Gateway` 卡死兜底；FAQ 扩至 Q22；`pytest` 263 passed |
| **v0.25.6** | **第四轮真机迭代：天玑 9500s / Android 17 / 非 root** | 实测 MT8799/Mali-G925 Vulkan 1.0 tok/s + 3.02GB PSS vs CPU 8.1 tok/s + 1.87GB → AUTO 对 Mali 默认 CPU；非 root 下 ADB 优先残留配置的通道降级自证；通知大文本正文补读；Android 17 SELinux avc 日志退避；FAQ 扩至 Q24；`pytest` 264 passed |
| **v0.25.7** | **第五轮双机交叉：联网门禁绕过与健壮性** | 真机复现关闭联网权限后 `install_apk` 下载链接仍可访问公网 → `requiresInternet()` 双端同步（本地路径不误伤）；修复关于卡片重复版本号；审计日志 2MB 裁剪与截图保留 20 张；FAQ 扩至 Q25；`pytest` 265 passed |
| **v0.25.8** | **第六轮真机：提示注入隔离端到端与解析边界** | 真机验证「读不可信文件 → 按文件内容写文件」被网关 `quarantine` 拦截；修复 6 步上限只在轨迹里提示、HTML 代理码点实体令 `fetch_url` 解析抛异常、`HTTP://` 大写协议被误补前缀、提权列目录 `ls -la` 截断含空格文件名；`pytest` 265 passed |
| **v0.25.9** | **第七轮真机：9500s adb 回环自检漏报** | 回环连上后通道中心/自检仍显示「没发现 adbd 端口」→ 以 `adb devices` 真实连接行为准 + mDNS 发现随机高端口 + 面板状态行同步刷新；自检明确区分「回环已连通」与「动作执行通道仍需专家模式」；`pytest` 265 passed |
| **v0.25.10** | **第八轮真机：华为 Kirin 990/Android 12 实测 + 8 Gen 2 adb 回环** | 修 `installAdbClient` 默认 cdn.alpinelinux.org 在 proot 内卡死 → 临时切 USTC 镜像并恢复原源、错误输出可见；超时后递归 kill 进程树，避免孤儿 `apk` 占 `/lib/apk/db/lock`；干净 rootfs 上 App 自装 adb 客户端回归通过；`pytest` 265 passed |

---

## 6. 常见问题（与 App 设置页底部同源）

设置页最下方「常见问题」有完整 Q1~Q25（`Guide.kt`），高频摘要：

- **为什么删内置规则**：曾把「算了吧」当算术、把「电池技术怎么样」当查电量，并用内置故事库喂答案；现在软件只给工具表、JSON/GBNF 契约与安全网关，强弱全由模型承担。
- **模型乱调工具 / 提前 done / 幻觉**：属模型能力边界，不是规则能补的；单步读屏用本地 1.7B，复杂权限与多字段清单连 PC `qwen3:8B`；写操作仍逐次确认。
- **Ollama 卡死 / 空回复 / 畸形 JSON**：设 `OLLAMA_CONTEXT_LENGTH=8192`（32K 卡死、2048 截断全量工具表 prompt）；勾「Ollama 原生 API」；地址不带 `/v1`。
- **NPU 为什么不能用**：ORT+NNAPI 动态 KV 0 下沉、Hexagon HTP0 ABI 不符，收益小已搁置；主线只有 GPU/CPU。
- **无障碍老被杀**：按「通道」面板的 ROM 保活步骤设电池不受限制 + 自启动 + 最近任务加锁；注意覆盖安装后需重新授权，且 `uiautomator dump` 会临时解绑无障碍服务。
- **root / Shizuku / ADB 区别**：无障碍默认免 root；Shizuku 免 root 的 ADB 级授权；root 能力最全风险最高；专家模式只在主动开启后生效。
- **文件工具边界**：`list_dir`/`read_file`/`find_file`/`write_file`/`copy_file` 以 `filesDir` 为根，写/复制逐次确认；`/sdcard/Download/...` 仅专家模式只读，拒绝 `..` 与绝对路径；支持中文文件名与中文查找关键词。
- **单次步数与命令拼接**：每次指令最多 6 步（5 动作 + 1 done），长清单需拆开发；`run_shell` 禁止 `..` 穿越与 `&&`/`;` 拼接，多条命令分次调用。
- **联网边界（SSRF 防护 + 联网权限）**：`fetch_url` 与 `install_apk` 的 http/https 下载均仅访问公网，拒绝本机/内网/保留地址与跳内网的重定向，不允许 URL 带账号密码；`web_search` 与 `weather` 也走固定公网域名。关闭「给模型联网权限」后 `web_search` / `fetch_url` / `weather` 及 `install_apk` 的下载链接均被网关拒绝（本地 APK 路径不误伤）。
- **文件读取与污点隔离**：`read_file` 上限 2MB、流式预览前 6000 字符、拒绝二进制文件；`run_shell` 输出流式限量（前 64KB / 4000 字符）；界面/通知/网页/文件/`run_shell` 输出中的覆盖指令语义会隔离后续写或危险动作，用户输入本身不误判。
- **读不到通知**：升级后需重新开关一次无障碍服务刷新 `typeNotificationStateChanged`，最近 30 条通知缓存落在应用私有目录（含大文本正文）。
- **天玑 9500s / Mali 为什么默认 CPU**：MT8799/Mali-G925 上 Vulkan 全层卸载实测 1.0 tok/s、PSS 3.02GB，CPU 8.1 tok/s、1.87GB；自动档默认 CPU，可手动切 Vulkan 尝试或连 PC 外部模型。
- **显示「ADB 优先」却没 root**：通道自检会给出「实际生效通道」，ADB 不可用时自动降级无障碍，不会假装使用 ADB。
- **界面与重置**：黑暗模式/纯净模式/分屏/Linux 控制台在「显示与外观」；「清空对话记忆」与「查看审计日志」在工程模式。

---

## 7. 构建与测试

```bash
# 一键构建自签名 release APK（AGP 8.5.2 + Gradle 8.7 + JDK 21 + SDK 35；JDK 25 不兼容）
bash android/build-release.sh
# 原生库重编（默认 GGML_VULKAN=ON；OpenCL 备选 HCLAW_OPENCL=ON bash android/build-native.sh arm64-v8a）
bash android/build-native.sh
# Python 镜像测试
python -m pytest -q
# PC CLI 体验
python -m hclaw.cli version && python -m hclaw.cli probe && python -m hclaw.cli demo
```

- 版本号唯一来源：`AppMeta.VERSION`、`android/app/build.gradle.kts`、`pyproject.toml`、`hclaw/__init__.py`（均为 `0.25.10`，`versionCode=54`）。
- 测试签名证书 `.tools/hclaw-test.jks`（RSA 2048，**仅供测试**）：
  SHA256 `AA:9D:E2:55:76:65:56:D4:84:D1:BE:05:6E:C1:77:BD:DC:11:D6:2B:53:0A:9C:08:47:41:2C:63:A9:C4:CF:BE`
- 中文路径下 clang 链接会报 `unspecified system_category error`：构建脚本在 `C:/hclaw-build` 建 ASCII junction 编译。
- **公开仓库不含 `.tools/`**（本地工具链与测试签名证书已被 `.gitignore` 排除）：外部构建需自行准备 JDK 21、Gradle 8.7、Android SDK 35 / NDK 及自己的签名证书，或直接使用 Releases 页提供的 APK。
- `.tools/` 仅保留构建与真机回归所需工具链（`gradle-8.7`、`jdk-21.0.2`、`sdk` 的 platform-tools/build-tools 35.0.0/platforms/android-35、`ndk`、`cmake`、`gradle-home`、`llama-src2`、`hclaw-test.jks`、`signing.properties`、回归脚本）；历史下载的压缩包、测试模型、调试截图/XML/日志、SDK emulator 与 system-images 已清理，如需重跑模拟器需重新下载。
- 覆盖安装后无障碍授权可能被重置，重新执行：
  ```bash
  adb shell settings put secure enabled_accessibility_services com.hydrogenclaw.app/.HclawAccessibilityService
  adb shell settings put secure accessibility_enabled 1
  ```

---

## 8. 文档索引

| 文件 | 职责 |
|---|---|
| `README.md` / `README.en.md` / `README.de.md` | 中文 / 英文 / 德文：当前能力、不同模型实现的通道能力实测矩阵、权限清单、踩坑浓缩、快速开始、构建 |
| `LICENSE` | Apache-2.0 开源许可证（含明确专利授权） |
| `DISCLAIMER.md` | 中 / 英 / 德三语免责声明：使用风险、合法使用边界、无担保与责任限制 |
| `SECURITY.md` | 中 / 英 / 德三语安全策略：支持版本、安全模型、已知边界、漏洞报告方式 |
| `docs/CHANGELOG.md` | v0.0.1 → v0.25.10 全量版本历史 |
| `docs/evidence/*.log`、`docs/img-*.png` | 原始真机日志与界面截图（非平行说明文档） |
| App 设置页最下方「常见问题」 | 面向手机用户的 Q1~Q25，与 `Guide.kt` 同源 |
