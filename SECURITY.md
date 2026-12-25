# 安全策略 / Security Policy / Sicherheitsrichtlinie

[中文](#中文) · [English](#english) · [Deutsch](#deutsch)

---

## 中文

### 支持版本

| 版本 | 状态 |
|---|---|
| v0.25.x（最新） | ✅ 接受安全报告与修复 |
| v0.24 及更早 | ❌ 不再维护 |

### 安全模型

- **最小权限**：`AndroidManifest.xml` 只声明 `BIND_ACCESSIBILITY_SERVICE`、`INTERNET`、`ACCESS_NETWORK_STATE`、`QUERY_ALL_PACKAGES`；不申请短信、电话、存储、悬浮窗与 `REQUEST_INSTALL_PACKAGES`。
- **能力网关 (`Gateway.kt`)**：风险分级 `READ_ONLY` / `WRITE` / `DANGEROUS` / `FORBIDDEN`；专家门禁控制 root / Shizuku / ADB 工具；所有写操作与危险动作逐次弹出「同意执行」确认；全量动作记入 `audit.jsonl`。
- **输入隔离**：界面、通知、网页、外部文件、`run_shell` 输出均视为不可信来源，命中注入特征时对后续写/危险动作执行 `QUARANTINE`。
- **命令与网络边界**：`run_shell` 为约 26 条全匹配只读正则，禁止 `..` 穿越与 `;`/`|`/`&` 拼接；`fetch_url` 与 `install_apk` 的 URL 下载仅访问公网，逐跳校验 DNS 与重定向，禁止本机/内网/保留地址；联网开关可统一关闭所有联网工具。
- **资源上限**：文件读写、shell 输出、日志与截图均有上限与裁剪，避免内存放大导致拒绝服务。

### 已知边界（非保证）

1. 本应用**不是沙箱级安全边界**。启用无障碍或 root/专家模式后，应用本身具备较强的设备控制能力；安全网关是应用层约束，不能替代操作系统权限模型。
2. 模型输出不可预测，可能误选工具、跳过步骤或受提示注入影响；逐次确认是最后一道人工防线，请勿盲点「同意执行」。
3. Release APK 使用**公开测试签名证书**，私钥不在仓库内但证书本身是公开的，因此不能用于身份校验；请自行核对下载哈希。
4. 使用外部模型服务（PC Ollama / HTTP）时，prompt、工具表与屏幕/文件内容会发送到该服务所在主机，请确保链路可信。
5. `docs/evidence/*.log` 与 `audit.jsonl` 可能包含设备型号、路径、通知或网页内容，公开分享前请先检查脱敏。

### 报告漏洞

请通过 GitHub 仓库的 **Security → Report a vulnerability（私有漏洞报告）** 提交，不要开公开 Issue 披露未修复漏洞。报告建议包含：

- 受影响版本与 commit、设备型号 / Android 版本 / 是否 root 或 Shizuku；
- 最小复现步骤与触发的 action JSON（如有）；
- 影响范围与建议修复方向；
- 是否已在公开渠道披露。

维护者会尽力复核并告知处理进展，但不承诺固定响应时限（SLA）。

---

## English

### Supported versions

| Version | Status |
|---|---|
| v0.25.x (latest) | ✅ Security reports and fixes accepted |
| v0.24 and earlier | ❌ No longer maintained |

### Security model

- **Least privilege**: `AndroidManifest.xml` declares only `BIND_ACCESSIBILITY_SERVICE`, `INTERNET`, `ACCESS_NETWORK_STATE`, and `QUERY_ALL_PACKAGES`; no SMS, phone, storage, overlay, or `REQUEST_INSTALL_PACKAGES` permissions.
- **Capability gateway (`Gateway.kt`)**: risk tiers `READ_ONLY` / `WRITE` / `DANGEROUS` / `FORBIDDEN`; expert gate for root / Shizuku / ADB tools; per-action "Approve Execution" confirmation for all writes and dangerous actions; all actions recorded in `audit.jsonl`.
- **Input isolation**: UI hierarchy, notifications, web pages, external files, and `run_shell` output are treated as untrusted; when injection signatures match, subsequent write/dangerous actions are `QUARANTINE`d.
- **Command and network boundaries**: `run_shell` is a ~26-entry full-match read-only regex whitelist rejecting `..` traversal and `;`/`|`/`&` chaining; `fetch_url` and `install_apk` URL downloads reach the public internet only, validating DNS and every redirect hop and rejecting localhost/private/reserved addresses; the internet toggle disables all network tools at once.
- **Resource limits**: file reads/writes, shell output, logs, and screenshots are capped and trimmed to prevent memory-amplification denial of service.

### Known boundaries (not guarantees)

1. This app is **not a sandbox-level security boundary**. With Accessibility or root/Expert Mode enabled, the app itself holds substantial device control; the gateway is an application-layer constraint and does not replace the OS permission model.
2. Model behavior is unpredictable: it may mis-select tools, skip steps, or be influenced by prompt injection. Per-action confirmation is the last human line of defense — do not tap "Approve Execution" blindly.
3. Release APKs are signed with a **public test signing certificate**; the private key is not in the repository, but the certificate itself is public and therefore cannot serve as an identity proof. Verify the download hash yourself.
4. When using external model services (PC Ollama / HTTP), prompts, the tool catalog, and screen/file contents are sent to that host; ensure the link is trusted.
5. `docs/evidence/*.log` and `audit.jsonl` may contain device models, paths, notifications, or web content; review and redact before sharing publicly.

### Reporting a vulnerability

Use the repository's **Security → Report a vulnerability** (private vulnerability reporting); do not disclose unpatched issues in public Issues. Please include:

- Affected version and commit, device model / Android version / root or Shizuku status;
- Minimal reproduction steps and the triggering action JSON (if available);
- Impact and suggested fix;
- Whether the issue has already been disclosed publicly.

Maintainers will review on a best-effort basis and provide updates when possible, without a fixed response SLA.

---

## Deutsch

### Unterstützte Versionen

| Version | Status |
|---|---|
| v0.25.x (aktuell) | ✅ Sicherheitsmeldungen und Fixes werden angenommen |
| v0.24 und älter | ❌ Nicht mehr gepflegt |

### Sicherheitsmodell

- **Minimalberechtigung**: `AndroidManifest.xml` deklariert nur `BIND_ACCESSIBILITY_SERVICE`, `INTERNET`, `ACCESS_NETWORK_STATE` und `QUERY_ALL_PACKAGES`; keine SMS-, Telefon-, Speicher-, Overlay- oder `REQUEST_INSTALL_PACKAGES`-Berechtigung.
- **Fähigkeiten-Gateway (`Gateway.kt`)**: Risikostufen `READ_ONLY` / `WRITE` / `DANGEROUS` / `FORBIDDEN`; Experten-Gate für Root-/Shizuku-/ADB-Werkzeuge; einzelne „Ausführung genehmigen"-Bestätigung für alle Schreib- und Gefahrenaktionen; sämtliche Aktionen in `audit.jsonl` protokolliert.
- **Eingabeisolation**: UI-Hierarchie, Benachrichtigungen, Webseiten, externe Dateien und `run_shell`-Ausgabe gelten als nicht vertrauenswürdig; bei erkannten Injektionsmerkmalen werden nachfolgende Schreib-/Gefahrenaktionen unter `QUARANTINE` gestellt.
- **Befehls- und Netzwerkgrenzen**: `run_shell` ist eine Whitelist aus ~26 vollständig abgleichenden Read-only-Regex, die `..`-Ausbruch und `;`/`|`/`&-`Verkettung ablehnt; `fetch_url` und `install_apk`-URL-Downloads erreichen nur das öffentliche Internet, prüfen DNS und jeden Weiterleitungshop und blockieren Localhost/Private/Reserviert-Adressen; der Internet-Schalter deaktiviert alle Netzwerk-Werkzeuge gleichzeitig.
- **Ressourcengrenzen**: Dateilesen/-schreiben, Shell-Ausgabe, Logs und Screenshots sind begrenzt und gekürzt, um Speicherverstärkung und Denial of Service zu vermeiden.

### Bekannte Grenzen (keine Garantien)

1. Diese App ist **keine Sandbox-Sicherheitsgrenze**. Mit aktivierter Barrierefreiheit oder Root-/Expertenmodus besitzt die App selbst erhebliche Gerätegewalt; das Gateway ist eine Anwendungsebene-Beschränkung und ersetzt nicht das Berechtigungsmodell des Betriebssystems.
2. Das Modellverhalten ist unvorhersehbar: Es kann falsche Werkzeuge wählen, Schritte überspringen oder durch Prompt-Injection beeinflusst werden. Die einzelne Bestätigung ist die letzte menschliche Schutzlinie — „Ausführung genehmigen" nicht blind antippen.
3. Release-APKs sind mit einem **öffentlichen Test-Signaturzertifikat** signiert; der Private Key liegt nicht im Repository, das Zertifikat selbst ist aber öffentlich und somit kein Identitätsnachweis. Prüfe den Hash der heruntergeladenen Datei selbst.
4. Bei externen Modelldiensten (PC Ollama / HTTP) werden Prompts, Werkzeugkatalog sowie Bildschirm-/Dateiinhalte an diesen Host übertragen; stelle sicher, dass die Verbindung vertrauenswürdig ist.
5. `docs/evidence/*.log` und `audit.jsonl` können Gerätemodelle, Pfade, Benachrichtigungen oder Webinhalte enthalten; vor öffentlichem Teilen bitte prüfen und anonymisieren.

### Schwachstellen melden

Nutze **Security → Report a vulnerability** des Repositories (private Meldung); veröffentliche ungepatchte Probleme nicht in öffentlichen Issues. Bitte gib an:

- Betroffene Version und Commit, Gerätemodell / Android-Version / Root- oder Shizuku-Status;
- Minimale Reproduktionsschritte und ggf. den auslösenden Action-JSON;
- Auswirkung und möglichen Fix-Vorschlag;
- Ob das Problem bereits öffentlich bekannt ist.

Die Betreuenden prüfen nach bestem Aufwand und geben nach Möglichkeit Rückmeldung, ohne feste Reaktionsfrist (SLA).
