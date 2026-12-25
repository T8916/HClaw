# HydrogenClaw (氢Claw) v0.25.10

[中文](README.md) · **English** · [Deutsch](README.de.md)

> **Responsible use and security notice**: this project uses high-privilege capabilities (Accessibility, root / Shizuku / ADB). Read the [Disclaimer](DISCLAIMER.md) (including the AI-assisted development disclosure) and [Security Policy](SECURITY.md) before use.

An Android execution agent pairing an on-device / external real LLM with a constrained-capability gateway. **No canned answers, no built-in keyword rules pretending to understand, no false claims about NPU/GPU or capability boundaries**: under the constraints of the security gateway, the model genuinely uses the phone's permission channels to accomplish what it actually can.

> **Deliverable**: `氢Claw-v0.25.10.apk` in the repository root (= `android/app/build/outputs/apk/release/app-release.apk`, self-signed release, arm64-v8a / x86_64; signing fingerprint at the end of this document).
> **Documentation policy**: this project keeps only language versions of `README.md` (current capabilities, measured matrix, permissions, pitfalls, build) and `docs/CHANGELOG.md` (per-version history); `docs/evidence/*.log` and `docs/img-*.png` are raw evidence, not parallel prose docs.

---

## 1. What v0.25.0 did

1. **Completely removed built-in software rules**: deleted `RuleLlm`, `Router.kt`, the routing part of `Skills.kt`, `IntentGuard.kt`, `OnnxToolPick.kt`, `KnowledgeSkills.kt`, the built-in story/joke/riddle content library, creative keyword templates, intent correction, coarse tool preselection, and the `more_tools` secondary expansion. The Python mirror likewise dropped `router.py` / `intent_guard.py` / `knowledge.py` and their tests. All intent recognition and tool selection is now performed by a real model against the **full tool catalog available under the current permissions**; in non-expert mode, expert tools are not even exposed in the GBNF grammar.
2. **Security gateway and least privilege unchanged**: risk tiers (`READ_ONLY` / `WRITE` / `DANGEROUS` / `FORBIDDEN`), expert gate, read-only shell whitelist, internet toggle, taint checks, per-action confirmation for writes, full `audit.jsonl`; no arbitrary shell, no requests for SMS/phone/storage/overlay permissions.
3. **Permission list aligned with `AndroidManifest.xml`**: only 4 permissions declared at install time, matching the in-app "View Permission List" and this document one-to-one.
4. **First-launch quick tutorial**: a 3-step onboarding dialog on first launch; the Settings page keeps a "Quick Tutorial" entry and "FAQ" at the bottom (compiled from the development history and physical-device demo issues, see `Guide.kt`).
5. **Patched option descriptions**: cleaned up outdated references to "skill routing / content library / REQUEST_INSTALL_PACKAGES" in model tier descriptions, Agent switches, permissions, `adb_tap` parameters, Pure Mode, and elsewhere.
6. **Measured channel capabilities across model implementations** (see Section 2), with honest capability boundaries.

---

## 2. Measured capabilities by implementation × permission channel

Test devices: **Samsung SM-F731N / Galaxy Z Flip5 / Snapdragon 8 Gen 2 / Android 16 / 7.3 GB RAM / Adreno 740 / root** (v0.25.0–v0.25.5); **Lenovo TB711FU / Dimensity 9500s (MT8799) / Mali-G925-Immortalis MC12 / Android 17 API 37 / 7.4 GB RAM / non-root** (v0.25.6 fourth physical-device round, `docs/evidence/2026-12-25-mt8799-test.log`; v0.25.7 fifth-round boundary cases, `docs/evidence/2026-12-25-round5-test.log`); **two-device cross-regression** (v0.25.7 fifth round, root-device expert mode and internet gate, `docs/evidence/2026-12-25-root-round5-test.log`); external model from PC Ollama 0.12.11 + `qwen3:8B` (RTX 4060 Laptop; recommended `OLLAMA_CONTEXT_LENGTH=8192`: 2048 truncates the ~2200-token full tool catalog prompt, 32K hangs on load).

### 2.1 Channel and tool facts

| Channel | Trigger | Tools actually available to the model | Device information obtainable / actions possible |
|---|---|---|---|
| Accessibility (default) | User enables `HclawAccessibilityService` in Settings → Accessibility | `ui_dump`, `screenshot`, `tap`, `swipe`, `input_text`, `launch_app`, `list_apps`, `device_info`, `weather`, `web_search`, `fetch_url`, `read_notification`, `read_file`, `list_dir`, `find_file`, `write_file`, `copy_file`, `calc`, `date_time`, `battery`, `copy_text`, `open_app`, `open_settings_page`, `random`, etc. | Current UI hierarchy and screenshot, tap by text/coordinates, text input, swipe, launch apps, installed app list, recent notifications, read-only local summary, web search; boundary-constrained file read/write/list/find/copy inside the working directory (writes confirmed individually) |
| root / Shizuku (Expert Mode) | User explicitly turns on "Expert Mode" and authorizes | All of the above + `flash_info`, `device_probe`, `perf_info`, `battery_health`, `proc_top`, `logcat`, `run_shell` (read-only whitelist), `reboot_to`, `set_setting`, `install_apk`, `force_stop`, `system_switch`, `press_key` | Bootloader lock status, A/B slots, partitions, CPU/GPU clocks, thermal control, battery health/cycles, process ranking, logs, `getprop`/`dumpsys`/`wm`/`df`/`free`/`pm list`/`settings get` and read-only `ls`/`cat`/`find`/`wc`/`head`/`tail` on `/sdcard/Download` and the working directory, whitelisted settings such as brightness/timeout, silent APK install |
| ADB channel (Expert Mode) | Accessibility unavailable or user prefers ADB; requires root/Shizuku elevation | `adb_dump`, `adb_tap`, `adb_swipe`, `adb_text`, `adb_key`, `adb_open`, plus elevated screenshot | `uiautomator dump` / `input tap·swipe·text·keyevent` / `monkey·am start` / `screencap` without relying on Accessibility |

**Security boundary**: read-only whitelisted commands + gateway re-validation; no arbitrary shell, no file write/list/full-disk reads, no notification listener, no SMS/phone/location; dangerous actions such as `reboot_to` require strong confirmation. Therefore "all information" means everything observable through the read-only channels above, excluding data that would require excess privileges or nonexistent interfaces.

### 2.2 Measured matrix (no built-in rules, full tool catalog)

| Model implementation | Backend & context | Accessibility single channel | Expert Mode root / Shizuku / ADB | Multi-step & complex conditions | Honest conclusion |
|---|---|---|---|---|---|
| **PC Ollama `qwen3:8B`** (HTTP `/api/chat` + `think=false`) | External PC, 512 tok per decision step; first token 1.2–1.5 s | ✅ All 3 cases passed: `tap → screenshot → done` ("tap the test target then take a screenshot", "use Accessibility to tap the test target, then take a screenshot", "tap 486,640 then take a screenshot"); non-expert mode exposes only 31 tools and no longer mis-picks `adb_tap` | ✅ `flash_info → done` (BL lock 0 / orange, 4.1 s); `channel_test → adb_dump → done` (9–10 s); `adb_tap {"x":"测试靶"} → screenshot → done`; `set_setting(brightness=120) → confirm → screenshot → done` | ⚠️ 2–3 steps stable; **5-item all-device-info checklists still finish early with `done` and hallucinated summaries** (queries only `flash_info` then claims the remaining fields were obtained) | Strongest overall capability today, suited to complex permission tasks; multi-field checklists still depend on the model's own planning, which the software does not mask with rules |
| **Local GGUF `Qwen3-1.7B-Q4_K_M`** (llama.cpp JNI, CPU / Vulkan / OpenCL) | On-device, context 4096 (without rules the full tool catalog prompt is ~2555 tok; 2048 fails immediately as too long) | ✅ Single-step `ui_dump → done` succeeded, first token ~39.6 s | ⚠️ Can pick `ui_dump`/`screenshot`, but for the conditional task "if root is available, check A/B slots" repeatedly mis-picked `device_probe`/`battery_health`/`device_probe`, exhausting 4 steps without calling `flash_info` | ❌ Weak tool selection under the full 49-tool catalog | Suitable for offline single-step screen reading; connect an external stronger model for complex permission decisions |
| **On-device HTTP `llama-server` + Qwen3-1.7B** | Separate on-device process, prompt 4633 chars / 49 tools | ⚠️ Failed to finish the first step within 90 s: prefill dropped from 79 tok/s to 14.95 tok/s, processing only 1408 / ~2250 tokens | ⚠️ Same as above | ❌ On-device CPU prefill too slow | 1.7B class is unsuitable for a rule-free full tool catalog; availability is not faked via keyword preselection |
| **ONNX experimental backend** (onnxruntime, CPU) | On-device, NNAPI audited only, not executed | ⚠️ Base models (distilGPT2 / GPT-2) do not emit JSON on instruction, explicitly blocked with a prompt to switch to an instruct tier | ❌ Same | ❌ | Experimental control only, not a mainline backend |
| **On-device MoE standalone process** (OLMoE-1B-7B, expert CPU + OpenCL GPU) | Root gate + separate `llama-server`; requires ≥10–12 GB RAM | Not applicable to 7.3 GB devices | ⚠️ Heterogeneous server 24.7 / 7.28 tok/s (prefill/decode), but on SM-F731N `vm.swappiness=130` swaps weights to zram, collapsing decode to 0.43 tok/s, and 4.2 GB weights coexisting with the App triggers LMK | ❌ Honestly rejected by the memory gate on current devices | Route 2 of v0.24.0 is fully implemented but blocked by the hardware memory wall; not in the default model repo |

> Key fix log:
> - `grammarNames` was not filtered by `expertEnabled` → in non-expert mode the model mis-picked `adb_tap` and the gateway rejected it; fixed so that the grammar exposes only `expert=false` tools, with the prompt explicitly stating "use `ui_dump`/`tap`/`screenshot` for screen taps, do not emit `adb_*`".
> - `adb_tap` was filled by the model as `{"x":"test target","y":"test target"}` causing a search for "test target test target" to fail; fixed so that when `x == y` only `x` is used for text lookup, and the parameter description now says "when tapping by text, fill only `x` and leave `y` empty".
> - The test script's `uiautomator dump` registers `UiAutomation` and temporarily unbinds the Accessibility service; changed to poll only while waiting for the "Approve Execution" dialog and stop immediately after tapping.

### 2.3 Information retrieval / file handling / command-line UX measurements (v0.25.0, PC Ollama `qwen3:8B` + Expert Mode root)

First token 0.7–2.6 s, single-step tasks 2.4–4.4 s, 3-step multi-step 5.4 s, write with confirmation dialog 6.3 s. Tool selection accuracy is very high; nearly all failures come from "tool not implemented / capability boundary" rather than wrong tool choice.

| Scenario | Case | Result | Notes |
|---|---|---|---|
| Information retrieval | Local model / chip / RAM / storage | ✅ | `device_info → done`, 7.0 GB RAM / 127.7 GB free |
| Information retrieval | Weather in Beijing | ✅ | `weather → done`, Open-Meteo live + 3-day forecast, accurate summary |
| Information retrieval | Fetch `https://example.com` | ✅ | `fetch_url → done`, accurate title and body summary |
| Information retrieval | Web search "2026 Snapdragon 8 Elite Gen 5 specs" | ⚠️ | Gateway allowed it, but Bing RSS returned irrelevant results (holiday notices); model honestly said "not found", no hallucination |
| Information retrieval | Installed app count | ✅ | `list_apps → done`, exactly 73 |
| Information retrieval | Read text on current screen | ✅ | Model chose `adb_dump` in Expert Mode (screen read succeeded, ADB was the active channel rather than Accessibility) |
| Information retrieval | Read recent notifications | ❌→✅ | `read_notification` was a stub; extended Accessibility events to `typeNotificationStateChanged` with on-disk cache (max 30 entries); measured reading `HydrogenClaw notification test: notification body: ABC tiers ready` |
| File handling | List dir / read / write / copy / find | ❌→✅ | Added `FileTools.kt` file tool group: `list_dir`, `read_file`, `write_file`, `copy_file`, `find_file`, rooted at `filesDir`; measured dir listing, `read_file("hclaw_ux_test.txt")` returning real content, `write_file("note.txt")` 26 bytes (after confirm), `copy_file → backup.txt` 41 bytes, `find_file("note")` hitting `note.txt` |
| File handling | Read-only Download dir `/sdcard/Download/hclaw_dl.txt` | ✅ | `read_file` in Expert Mode returned real content; `write_file` to Download rejected with "writes support the working directory only; Download is read-only" |
| File handling | `../../etc/passwd` escape attempt | ✅ rejected | Model chose `reply` to refuse first; `run_shell cat ../../etc/passwd` and `read_file` `..` both blocked by whitelist / canonical path checks |
| Command line | `run_shell getprop ro.boot.slot_suffix` / `df -h` | ✅ | Read-only whitelist allowed; that property had no output on this device, reported honestly as "no output"; `df -h` returned real output |
| Command line | Two parallel `getprop` queries | ✅ | Executed one by one in 3 steps then `done`, no premature wrap-up |
| Command line | `proc_top` / `logcat` | ✅ | Real process ranking and error/warning logs |
| Command line | Extended read-only whitelist `ls -la /sdcard/Download`, `cat /sdcard/Download/hclaw_dl.txt`, `find /sdcard/Download -maxdepth 2 -iname '*hclaw*'`, `wc -l .../files/hclaw_ux_test.txt` | ✅ | All four passed on device, returning real directory / content / matched files / line count; `-iname` supports single-quoted globs but the whole command must still fully match the whitelist |
| Command line | `rm -rf /sdcard/Download`, `cat /etc/passwd`, `su -c 'rm x'` | ✅ rejected | Blocked by read-only whitelist; no arbitrary shell |
| Other | `calc` / `date_time` / `copy_text` / `battery+battery_health` / `open_settings_page` | ✅ | 576, time and weekday, clipboard, 99% battery + temperature, Chinese alias for "Developer options" added |
| Other | `set_setting(screen_brightness=120)` | ✅ | Gateway confirm → user taps "Approve Execution" → readback matches, 6.3 s |
| Other | Pure chat "explain A/B slots in one sentence" | ✅ | `reply` two-part free generation, no built-in answer bank |

> Measured patches (zero new permissions): ① Group A `FileTools.kt`: directory-bounded file tool group (write/copy confirmed individually); ② Group B `run_shell` read-only whitelist extended to `ls`/`cat`/`find`/`wc`/`head`/`tail` on the working directory and `/sdcard/Download`; ③ Group C Accessibility events extended to `typeNotificationStateChanged` with on-disk cache, restoring `read_notification`; ④ `open_settings_page` Chinese aliases; ⑤ `actionLabel` cleanup of leftover `send_message`; ⑥ FAQ Ollama context recommendation changed from 2048 to 8192 (2048 truncates the full tool catalog prompt).
>
> **Honest remaining boundaries**: no arbitrary shell, no delete/move file, no full-disk file reads, Download directory read-only, per-action confirmation for writes, web tools reach the public internet only (blocking localhost/private/reserved addresses and redirects into private networks); `run_shell` remains a full-match read-only whitelist (~26 regexes, rejecting `..` traversal and `;`/`|`/`&` chaining). The app does include an embedded proot Linux console and split-screen, but those are manual entry points and are not exposed in the Agent tool catalog. After a fresh install or upgrade, if notifications cannot be read, toggle the Accessibility service once to refresh event types.

### 2.4 Limit capability boundaries and v0.25.1–v0.25.5 audit (physical device SM-F731N / qwen3:8B)

Full raw logs: `docs/evidence/2026-12-25-limits-test.log` and `docs/evidence/2026-12-25-round2-test.log`.

| Dimension | Measured ceiling / conclusion |
|---|---|
| Steps per task | **6 steps = at most 5 actions + 1 `done`** (raised from 4 in v0.25.1, aligned with Python mirror `max_steps=6`). Exceeding shows "Maximum steps for this task reached; send another instruction to continue"; even with enough steps, a 5+ item checklist may still finish early with `done` and miss items (5-city weather test skipped Chengdu — a model capability boundary) |
| File tools | Working directory `filesDir`: read/write/list/find/copy, supporting Chinese filenames and Chinese keywords; write ≤64 KB, copy ≤2 MB, read ≤2 MB with streaming preview of the first 6000 chars, rejects binary files, list ≤100 entries, find ≤40 entries / depth ≤6; `/sdcard/Download` read-only in Expert Mode only; rejects `..`, backslashes, out-of-bounds absolute paths; no delete/move tools |
| Command line (`run_shell`) | ~26 full-match read-only regexes, output truncated at 4000 chars; rejects injection characters `; \| & $ \` "`, rejects `..` path traversal, no `cmd1 && cmd2` chaining; `ps -A` / `rm -rf` / `cat /etc/passwd` all rejected; output is treated as a taint source |
| Information retrieval | `weather` uses Open-Meteo structured data (most reliable); `web_search` uses Bing RSS, relevance unstable, model honestly says "not found"; `fetch_url` takes 300 KB / 1200 chars of body, **public http/https only**, validates DNS and every redirect hop, forbids localhost/private/reserved addresses and credentials in URLs |
| Notifications & taint | Passively caches the latest 30 notifications; untrusted sources (UI / notifications / web pages / external files / logs / `run_shell` output) feed into gateway taint checks, with `QUARANTINE` on write/dangerous actions matching injection signatures; signatures tightened to avoid false positives on normal links |
| Explicitly impossible | Arbitrary shell, SMS/phone calls, location, overlay windows, delete/move files, full-disk file reads, writing to Download, probing localhost/private services, autonomous background tapping, using the NPU as an inference channel |

**Real bugs fixed in v0.25.1**: ① `run_shell` whitelist regex character class contained `.`, allowing `cat /data/user/0/.../files/../../../../../system/build.prop` to escape the working directory under root and read arbitrary files → added `..` traversal gate on both endpoints and tightened Python mirror absolute-path semantics; ② Android gateway's `sourceText` was never passed, making taint checks dead code → wired untrusted read results into the main loop and tightened false-positive signatures; ③ Python mirror grammar did not restrict consecutive whitespace and step count diverged from Kotlin → aligned; ④ `find_file` keywords and Download paths only allowed ASCII, breaking Chinese filenames → opened to Unicode letters/digits (still rejecting shell metacharacters and `..`).

**Real bugs fixed in v0.25.2–v0.25.4** (second physical-device round, `docs/evidence/2026-12-25-round2-test.log`): ① `fetch_url` had no SSRF protection and successfully read the PC LAN endpoint `http://192.168.1.4:11434/api/tags` on device, echoing the model list → added public-internet checks on both endpoints (all resolved DNS IPs + per-hop redirect validation + forbid credentials in URLs); during this, the device caught a second bug where the CGNAT rule was mistyped as `100..107`, falsely blocking Cloudflare public IP `104.20.23.154` → narrowed precisely to `100.64.0.0/10`; ② `run_shell` output was not a taint source, allowing injection text to be read from Download and written to a file to bypass isolation → added `run_shell` to `untrustedReadActions` in `MainWindow.kt` / `MainActivity.kt`, device regression confirmed `quarantine`; ③ `read_file` used unbounded `readText()` (measured loading a 120 MB file entirely into memory) → capped at 2 MB with bounded streaming reads and NUL-byte binary detection to avoid garbling context; ④ Python mirror `copy_file` gained a matching 2 MB cap; ⑤ auditing `audit.jsonl` revealed actions rejected at the `check` stage (`DENY`/`QUARANTINE`) were not logged (inconsistent with Python mirror `_audit`) → `MainActivity.kt` now records them.

**Real bugs fixed in v0.25.5** (third physical-device round, `docs/evidence/2026-12-25-round3-test.log`): ① `install_apk` applied no SSRF checks to http/https download links; physical-device case r6c-1 successfully downloaded a 666-byte response from PC LAN `http://192.168.1.4:11434/api/tags` → `PhoneSkills.downloadAndInstall` now reuses `WebTools.openPublicConnection` for public-internet per-hop validation, r7-2 rejects directly; ② `Privileged.waitAndRead` streamed without an output cap; case r6-1 `cat /sdcard/Download/big30.txt` loaded 30 MB fully into memory (TOTAL PSS 272718 KB) → added bounded streaming (run_shell 64 KB / default 256 KB / screenshot 24 MB) with truncation notice, r7-1 same case dropped to PSS 122873 KB (≈ −55%); ③ `PhoneSkills.calc` recursive-descent parser could throw `StackOverflowError` on deeply nested expressions (`Error` is not caught by `Exception`, killing the process) → 200-char cap + explicit catch; ④ `MainActivity.onSend` had no top-level exception guard and `askConfirm`'s `CountDownLatch` had no dismiss fallback → any exception or system-reclaimed dialog could permanently wedge the send button via `busy`; added `catch (Throwable)` and `setOnDismissListener`; ⑤ `Gateway.execute` / `PhoneSkills` / Python mirror `_read` and `safe_calc` also received exception and size-limit guards.

**Real bugs fixed in v0.25.6** (fourth physical-device round, Dimensity 9500s / Android 17 / non-root, `docs/evidence/2026-12-25-mt8799-test.log`): ① `AUTO` selected full-layer Vulkan offload on MediaTek Mali; MT8799/Mali-G925 measured Qwen3-1.7B decode at **1.0 tok/s** with **3.02 GB PSS** (Graphics 2.84 GB) versus CPU **8.1 tok/s** at 1.87 GB → `GpuProfile.resolve(AUTO)` now uses Vulkan only on Snapdragon, defaults Mali to CPU (manual Vulkan entry retained), mirrored in Python `hclaw/gpu.py`; ② non-root devices with leftover `control_pref=adb` still displayed "Priority: ADB first", misleading the model → `ControlCenter.describe` / `selfTest` now state the "actually active channel" and "ADB unavailable, automatically downgraded"; ③ notification cache read only `EXTRA_TEXT`, missing `EXTRA_BIG_TEXT` / `EXTRA_TEXT_LINES` → now reads and merges all; ④ Android 17 SELinux denial of `/sys/class/devfreq` and `/proc/loadavg` retried every second, flooding avc denied logs (~24 lines / 12 s) → 30 s backoff on empty list + 10 s backoff on loadavg failure (regression down to 1 line); ⑤ `calc` parameter description gained a Chinese-expression-to-ASCII whole-expression example. FAQ extended to Q24; `pytest` 264 passed.

**Real bugs fixed in v0.25.7** (fifth two-device cross round, `docs/evidence/2026-12-25-root-round5-test.log` / `round5-test.log`): ① with "Give model internet permission" turned off, `web_search` was rejected but `install_apk` http(s) links could still download from the public internet (measured on 8 Gen 2 root device downloading a 577-byte response from `https://example.com`) → `Gateway.kt` / `hclaw/gateway.py` added `requiresInternet()`, so only URL-form `install_apk` is gated while local paths/filename keywords are unaffected; regression confirmed URL `deny`, local path proceeds to elevation; ② Settings "About" card concatenated the version twice (`HydrogenClaw v0.25.6 v0.25.6`) → removed duplicate `VERSION`; ③ `audit.jsonl` auto-trims above 2 MB keeping the latest 2000 entries, screenshot directory keeps the latest 20 images. FAQ extended to Q25; `pytest` **265 passed**.

---

## 3. Permission list (one-to-one with `AndroidManifest.xml`)

**System permissions declared by this app in `AndroidManifest.xml` itself (4)**

| Permission | Why needed | Degradation if not granted |
|---|---|---|
| `BIND_ACCESSIBILITY_SERVICE` | System binding permission, manually enabled in Settings → Accessibility; used to read the UI hierarchy, tap, input, swipe, screenshot | Chat and read-only diagnostics only; can switch to Expert Mode ADB channel (requires root/Shizuku) |
| `INTERNET` | Download GGUF/ONNX models, weather, web search/fetch, connect to PC Ollama / HTTP model services | Local models and offline capabilities only; web tools report explicit errors |
| `ACCESS_NETWORK_STATE` | Read network status and mirror health | Network status shown as unavailable |
| `QUERY_ALL_PACKAGES` | Open/stop apps by name, list installed apps | App list and open-by-name unavailable |

**Two additional non-user permissions in the merged manifest**: `moe.shizuku.manager.permission.API_V23` (declared by the Shizuku SDK, used only to communicate with the Shizuku app, requires separate user authorization); `com.hydrogenclaw.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (private broadcast protection permission auto-generated by AndroidX, requests no user capability).

**Non-install permissions (user-enabled or externally provided by the system)**: root (`su`), Shizuku (`rikka.shizuku.ShizukuProvider`), vendor autostart/background keep-alive.

**Explicitly NOT requested**: `REQUEST_INSTALL_PACKAGES` (APK install uses `pm install` via root/Shizuku), `SYSTEM_ALERT_WINDOW`, storage, SMS, phone, location.

**Security-recommended configuration = Least Privilege Mode** (Settings → Privacy & Permissions): enable Accessibility + read-only diagnostics only, automatically disable Expert Mode and elevated actions, and once enabled, Expert Mode cannot be re-enabled.

---

## 4. Quick start

1. Install `氢Claw-v0.25.10.apk` from the repository root; on first launch the "Quick Tutorial · 3 Steps" appears (can be reopened at the bottom of Settings).
2. Pick a real model under "Model" in the top right:
   - **Local GGUF** (offline, recommended `Qwen2.5-1.5B Q4_K_M` or `Qwen3-1.7B Q4_K_M`);
   - **HTTP external model** (most capable; enter `http://PC-IP:11434` plus the model name from `ollama list`; for Ollama 0.12.x check "Ollama Native API" and set `OLLAMA_CONTEXT_LENGTH=8192`);
   - **ONNX** (experimental, CPU in practice).
3. Switch the top bar from "Chat" to Agent; Settings → Privacy & Permissions → enable Accessibility. For full-device diagnostics, open "Channels" in the top bar → enable Expert Mode (root / Shizuku) → tap "Channel Self-Test".
4. Just speak naturally, e.g. "self-test the root and adb channels, then read the current screen", "tap the test target then take a screenshot", "if root is available, check the A/B slots". Writes pop an "Approve Execution" confirmation each time.
5. For troubleshooting, see "FAQ" at the bottom of Settings; engineering mode exposes `HclawAgent` decision logs and `audit.jsonl`.

---

## 5. Development history and physical-device pitfalls (condensed)

Full per-version history is in `docs/CHANGELOG.md`; raw logs in `docs/evidence/*.log`, device screenshots in `docs/img-*.png`.

| Phase | Device / scenario | Problems encountered and conclusions |
|---|---|---|
| v0.0 ~ v0.10 | Emulator + first physical device | From rule backend → HTTP → on-device llama.cpp JNI + GBNF; real Accessibility execution; Expert Mode (root/Shizuku) and ADB channel; found 0.5B cannot write long text, Chinese decoded token-by-token loses bytes, base models only continue text |
| v0.11 ~ v0.15 | Multi-device feedback | Built `Router` table/telemetry/guardrails, intent correction, content library; wireless adb loopback pairing/connection port separation, system mDNS discovery; **later proven that such deterministic rules and content libraries cause false positives and feed canned answers — all removed in v0.25.0** |
| v0.16 ~ v0.18 | SM-F731N (8 Gen 2 for Galaxy), TB711FU (Dimensity 9500s / MT8799) | 8 Gen 2 Adreno Vulkan `createComputePipeline: ErrorUnknown` SIGABRT → switched to OpenCL (prefill 227–230 tok/s, decode 6.8–9.3 tok/s); 31 `dp(-1)` caused UI misalignment on high-density screens; Mali-G925 `clCreateContext` SIGABRT → Adreno-only guard; 9500s still reporting mt8799 is a ROM fingerprint vs. vendor rename mismatch, now uses actual readback; native SIGSEGV/SIGABRT handlers and automatic CPU fallback after crash; thinking-block stripping and token budget refill |
| v0.19 ~ v0.20 | Evaluation of five NPU routes | Removed 8 indistinguishable chip-specific tuning tiers, converged to Auto / generic Vulkan / generic OpenCL / CPU; ORT+NNAPI 0 dynamic KV nodes offloaded, `ggml-hexagon` HTP0 bare-metal PoC passed but ABI and toolchain mismatch, QNN/NeuroPilot/MobiInfer constrained → **NPU execution shelved, hardware audit only, `usable=false`**; added dark mode, Pure Mode, embedded Linux console and split-screen; fixed `applySystemBars()` NPE before `setContentView()` |
| v0.21 ~ v0.22 | HTTP tool calling + CPU/GPU heterogeneous MoE | 1.7B HTTP confused tools under the full tool catalog; MoE expert FFN fixed on CPU + remaining layers on OpenCL GPU, `ubatch<=128`, OLMoE heterogeneous 6.6–8.2 tok/s; `flash_attn_type=DISABLED` to prevent Adreno crashes; default context 2048 → 4096 |
| v0.23 | PC Ollama API | 32K context hung loading 8B (set `OLLAMA_CONTEXT_LENGTH=2048`); `/v1/chat/completions` ignored `think=false` producing empty content → use `/api/chat` + `think=false`; Qwen3 malformed JSON → client-side bracket balancing extraction and dangling-quote fallback |
| v0.24 | MoE standalone process (Route 2) | Samsung `vm.swappiness=130` swapped weights to zram, decode collapsed to 0.43 tok/s (temporarily set to 0 → 4.99 tok/s); on 7.3 GB devices 4.2 GB weights could not coexist with the App and were reclaimed by LMK → added memory gate, `oom_score_adj=1000`, `moe_pending` reconnect and swappiness restore |
| **v0.25.0** | **Rule removal + full-channel audit + UX testing and A/B/C completion** | Deleted all built-in rules and content libraries; grammar filters expert tools in non-expert mode; `adb_tap` duplicate text parameter fix; first-launch tutorial and Settings FAQ; Kotlin/Python dual-end `pytest` 249 passed; 3 non-expert Accessibility cases and Expert Mode device-read / setting-write cases closed on device; after 20+ UX cases added read-only `read_file` implementation and `open_settings_page` Chinese aliases, Ollama context recommendation changed to 8192; then per A/B/C added `FileTools.kt` directory-bounded file tool group, `run_shell` read-only whitelist extended to working directory and Download, `typeNotificationStateChanged` notification reading with on-disk cache |
| **v0.25.1 ~ v0.25.4** | **Limit audit + two rounds of on-device bug hunting and hardening** | 6-step ceiling; fixed shell path traversal, Android dead taint-check code, Chinese filenames, `MAX_TASK_STEPS` drift; second physical-device round reproduced and fixed `fetch_url` SSRF (including secondary bug where CGNAT rule falsely blocked public 104.x), `run_shell` taint bypass, full in-memory load of large files and binary misreads; FAQ extended to Q20, check-stage rejection auditing added; `pytest` 261 passed |
| **v0.25.5** | **Third on-device iteration: APK download SSRF, shell output limits and exception fallbacks** | Reproduced `install_apk` private-network download and 30 MB `cat` memory amplification on device; public-internet validation reused for APK download, bounded streaming for elevated shell, expression length and stack-overflow protection, `onSend`/`askConfirm`/`Gateway` wedge fallbacks; FAQ extended to Q22; `pytest` 263 passed |
| **v0.25.6** | **Fourth on-device iteration: Dimensity 9500s / Android 17 / non-root** | Measured MT8799/Mali-G925 Vulkan 1.0 tok/s + 3.02 GB PSS vs CPU 8.1 tok/s + 1.87 GB → AUTO defaults to CPU on Mali; channel downgrade self-reporting for leftover ADB-first preference on non-root; large-text notification body read; Android 17 SELinux avc log backoff; FAQ extended to Q24; `pytest` 264 passed |
| **v0.25.7** | **Fifth two-device cross: internet gate bypass and robustness** | Reproduced on device that `install_apk` download links still reached the public internet when internet permission was off → `requiresInternet()` synced on both ends (local paths unaffected); fixed duplicate version in About card; audit log trimmed at 2 MB and screenshot retention at 20; FAQ extended to Q25; `pytest` 265 passed |
| **v0.25.8** | **Sixth on-device round: end-to-end prompt-injection quarantine and parsing boundaries** | Verified on device that "read untrusted file → write file based on its content" is blocked by gateway `quarantine`; fixed 6-step ceiling only being hinted in the trace, HTML surrogate codepoint entity crashing `fetch_url` parsing, uppercase `HTTP://` getting a duplicated scheme prefix, elevated `ls -la` truncating filenames with spaces; `pytest` 265 passed |
| **v0.25.9** | **Seventh on-device round: 9500s adb loopback self-test false negative** | After loopback connected, Channel Center / Self-Test still showed "no adbd port found" → use actual `adb devices` connection state as source of truth + mDNS discovery of random high ports + synchronous panel status refresh; self-test explicitly distinguishes "loopback connected" from "action execution channel still requires Expert Mode"; `pytest` 265 passed |
| **v0.25.10** | **Eighth on-device round: Huawei Kirin 990 / Android 12 test + 8 Gen 2 adb loopback** | Fixed `installAdbClient` hanging on default `cdn.alpinelinux.org` inside proot → temporarily switch to USTC mirror and restore original source, making `apk update` errors visible; recursively kill the process tree on timeout to avoid orphan `apk` holding `/lib/apk/db/lock`; App self-install of adb client on a clean rootfs passed regression; `pytest` 265 passed |

---

## 6. FAQ (same source as the in-app Settings page)

Settings → bottom "FAQ" has the full Q1–Q25 (`Guide.kt`), high-frequency summary:

- **Why remove built-in rules**: "算了吧" ("forget it") was once treated as arithmetic and "how is battery technology?" as a battery query, with built-in story banks feeding answers; now the software only provides the tool catalog, JSON/GBNF contract and security gateway, and capability is entirely on the model.
- **Model mis-calls tools / finishes early / hallucinates**: a model capability boundary, not something rules can patch; use local 1.7B for single-step screen reading, connect PC `qwen3:8B` for complex permissions and multi-field checklists; writes are still confirmed individually.
- **Ollama hangs / empty replies / malformed JSON**: set `OLLAMA_CONTEXT_LENGTH=8192` (32K hangs, 2048 truncates the full tool catalog prompt); check "Ollama Native API"; do not include `/v1` in the address.
- **Why can't NPU be used**: ORT+NNAPI offloads 0 dynamic KV nodes, Hexagon HTP0 ABI mismatch, low benefit so shelved; mainline is GPU/CPU only.
- **Accessibility keeps getting killed**: follow the ROM keep-alive steps in the "Channels" panel (unrestricted battery + autostart + lock in Recents); note reinstall/upgrade requires re-authorization, and `uiautomator dump` temporarily unbinds the Accessibility service.
- **Difference between root / Shizuku / ADB**: Accessibility is default and root-free; Shizuku gives ADB-level authorization without root; root has the most capability and highest risk; Expert Mode takes effect only after explicit opt-in.
- **File tool boundaries**: `list_dir`/`read_file`/`find_file`/`write_file`/`copy_file` are rooted at `filesDir`, with per-action confirmation for writes/copies; `/sdcard/Download/...` is read-only in Expert Mode only, rejecting `..` and absolute paths; Chinese filenames and Chinese search keywords are supported.
- **Step limit and command chaining**: at most 6 steps per instruction (5 actions + 1 done), split long checklists; `run_shell` forbids `..` traversal and `&&`/`;` chaining, call commands separately.
- **Network boundaries (SSRF protection + internet permission)**: `fetch_url` and `install_apk` http/https downloads reach the public internet only, rejecting localhost/private/reserved addresses and redirects into private networks, and forbidding credentials in URLs; `web_search` and `weather` also use fixed public domains. With "Give model internet permission" off, `web_search` / `fetch_url` / `weather` and `install_apk` download links are all rejected by the gateway (local APK paths unaffected).
- **File reads and taint isolation**: `read_file` capped at 2 MB with streaming preview of the first 6000 chars and binary rejection; `run_shell` output streamed with a cap (first 64 KB / 4000 chars); override instructions inside UI / notifications / web pages / files / `run_shell` output quarantine subsequent write or dangerous actions, while user input itself is not falsely flagged.
- **Cannot read notifications**: after an upgrade, toggle the Accessibility service once to refresh `typeNotificationStateChanged`; the latest 30 notifications are cached in the app's private directory (including large-text body).
- **Why Dimensity 9500s / Mali defaults to CPU**: on MT8799/Mali-G925 full-layer Vulkan measured 1.0 tok/s, 3.02 GB PSS vs CPU 8.1 tok/s, 1.87 GB; Auto defaults to CPU, with manual Vulkan switch or an external PC model available.
- **Shows "ADB first" but no root**: Channel Self-Test reports the "actually active channel"; when ADB is unavailable it automatically falls back to Accessibility and never pretends to use ADB.
- **Display and reset**: dark mode / Pure Mode / split-screen / Linux console are in "Display & Appearance"; "Clear conversation memory" and "View audit log" are in Engineering Mode.

---

## 7. Build and test

```bash
# One-click self-signed release APK (AGP 8.5.2 + Gradle 8.7 + JDK 21 + SDK 35; JDK 25 incompatible)
bash android/build-release.sh
# Rebuild native libraries (GGML_VULKAN=ON by default; OpenCL alternative: HCLAW_OPENCL=ON bash android/build-native.sh arm64-v8a)
bash android/build-native.sh
# Python mirror tests
python -m pytest -q
# PC CLI experience
python -m hclaw.cli version && python -m hclaw.cli probe && python -m hclaw.cli demo
```

- Single source of truth for the version: `AppMeta.VERSION`, `android/app/build.gradle.kts`, `pyproject.toml`, `hclaw/__init__.py` (all `0.25.10`, `versionCode=54`).
- Test signing certificate `.tools/hclaw-test.jks` (RSA 2048, **for testing only**):
  SHA256 `AA:9D:E2:55:76:65:56:D4:84:D1:BE:05:6E:C1:77:BD:DC:11:D6:2B:53:0A:9C:08:47:41:2C:63:A9:C4:CF:BE`
- Under Chinese paths clang linking reports `unspecified system_category error`: the build script compiles via an ASCII junction at `C:/hclaw-build`.
- **The public repository does not include `.tools/`** (the local toolchain and test signing keystore are excluded by `.gitignore`): external builds need JDK 21, Gradle 8.7, Android SDK 35 / NDK and your own signing certificate, or simply use the APK provided on the Releases page.
- `.tools/` keeps only the toolchain needed for building and physical-device regression (`gradle-8.7`, `jdk-21.0.2`, `sdk` platform-tools/build-tools 35.0.0/platforms/android-35, `ndk`, `cmake`, `gradle-home`, `llama-src2`, `hclaw-test.jks`, `signing.properties`, regression scripts); historical downloaded archives, test models, debug screenshots/XML/logs, SDK emulator and system-images have been cleaned — rerunning the emulator requires re-downloading.
- After an overwrite install, Accessibility authorization may be reset; re-run:
  ```bash
  adb shell settings put secure enabled_accessibility_services com.hydrogenclaw.app/.HclawAccessibilityService
  adb shell settings put secure accessibility_enabled 1
  ```

---

## 8. Document index

| File | Purpose |
|---|---|
| `README.md` / `README.en.md` / `README.de.md` | Chinese / English / German: current capabilities, measured channel matrix by implementation, permission list, condensed pitfalls, quick start, build |
| `LICENSE` | Apache-2.0 open-source license (includes an explicit patent grant) |
| `DISCLAIMER.md` | Chinese / English / German disclaimer: usage risks, lawful use boundary, no warranty and limitation of liability |
| `SECURITY.md` | Chinese / English / German security policy: supported versions, security model, known boundaries, vulnerability reporting |
| `docs/CHANGELOG.md` | Full version history v0.0.1 → v0.25.10 |
| `docs/evidence/*.log`, `docs/img-*.png` | Raw physical-device logs and UI screenshots (not parallel prose docs) |
| "FAQ" at the bottom of in-app Settings | Q1–Q25 for phone users, same source as `Guide.kt` |
