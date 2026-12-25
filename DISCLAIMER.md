# 免责声明 / Disclaimer / Haftungsausschluss

[中文](#中文) · [English](#english) · [Deutsch](#deutsch)

---

## 中文

### 1. 项目性质

氢Claw (HydrogenClaw) 是一个**技术研究与功能验证原型**，用于探索端侧 / 外部真实大模型在 Android 设备上通过受限能力网关调用系统权限的可行性。它不是商业级成品，不提供稳定性、正确性或可用性承诺。

### 2. 使用风险由使用者自行承担

本项目可启用无障碍服务、root (`su`)、Shizuku、ADB 桥接与嵌入式 proot Linux 环境，此类能力可能带来以下风险：

- 误操作导致应用数据丢失、系统设置被修改、设备无法正常启动或需要恢复出厂设置；
- 在 root / 专家模式下安装 APK、修改系统设置、执行 shell 命令可能触发厂商保修条款限制、安全策略拦截或账号风控；
- 无障碍服务可读当前屏幕与通知内容，须仅在你本人合法拥有并授权的设备上启用；
- 与外部模型服务（如 PC Ollama）或公网工具（天气、搜索、网页抓取）通信时，请求内容会离开本机，可能包含设备信息、屏幕内容或文件片段；
- 模型可能产生错误判断、幻觉输出或被不可信内容提示注入诱导；安全网关与逐次确认是**降低风险的防护机制，不是绝对保证**。

**请在每次「同意执行」弹窗前自行核对动作与参数；不要在生产环境、关键设备或存有重要数据的设备上启用专家模式；操作前自行备份。**

### 3. 合法使用边界

仅允许在**你本人合法拥有或已获明确书面授权**的设备上测试与使用。禁止用于：

- 未经授权访问、控制、监控他人设备或账户；
- 绕过厂商锁、激活锁、合法监听机制或任何安全保护机制用于非法目的；
- 自动化执行违反适用法律、服务条款或第三方权益的操作。

使用者须自行确认所在司法辖区对 root、ADB、无障碍自动化与模型推理相关工具的合规要求。

### 4. 无担保与责任限制

本软件按「**原样**」提供，不附带任何明示或默示担保，包括但不限于适销性、特定用途适用性、不侵权与不中断担保。在适用法律允许的最大范围内，作者与贡献者**不对任何直接、间接、附带、惩罚性或后果性损失承担责任**，包括但不限于数据丢失、设备损坏、业务中断、隐私泄露或第三方索赔，即使已被告知此类风险可能存在。

### 5. 签名与分发说明

仓库与 Release 提供的 APK 使用**公开测试签名证书**签署，指纹见 `README.md` 第 7 节。该证书仅用于测试，不能作为身份认证或防篡改的正式发布凭据；请自行校验下载文件的哈希值。本项目不包含 `.tools/` 中的签名私钥与本地工具链。

### 6. AI 辅助开发披露

本项目的**部分源代码、测试用例、文档及三语翻译**在 AI 编程与写作工具辅助下完成；架构设计、权限与安全网关决策、真机复现与逐项验证、缺陷修复由维护者主导并审核，原始实测记录见 `docs/evidence/*.log`。项目按「原样」开源，**披露 AI 参与不构成对代码无缺陷、无侵权或适用于特定用途的保证，也不转移上述责任**；维护者对提交到本仓库的全部内容承担责任。使用或再分发前，请自行进行许可证兼容性与安全审查。

仓库中的 `docs/img-*.png` 为真机界面截图，非 AI 生成的图片或音视频素材；本项目未使用 AI 生成配图、宣传视频或语音。

---

## English

### 1. Nature of the project

HydrogenClaw (氢Claw) is a **technical research and feasibility prototype** exploring whether an on-device or external real LLM can invoke Android system capabilities through a constrained-capability gateway. It is not a production-grade product and carries no promise of stability, correctness, or availability.

### 2. Risks are borne by the user

This project may enable the Accessibility service, root (`su`), Shizuku, ADB bridging, and an embedded proot Linux environment. These capabilities can involve the following risks:

- Accidental actions may delete app data, alter system settings, prevent the device from booting, or require a factory reset;
- In root / Expert Mode, installing APKs, changing system settings, or running shell commands may trigger warranty restrictions, vendor security enforcement, or account risk controls;
- The Accessibility service can read the current screen and notification contents; enable it only on devices you lawfully own and have authorized;
- Communication with external model services (e.g. PC Ollama) or public-web tools (weather, search, page fetch) leaves the device and may include device information, screen contents, or file snippets;
- The model may make incorrect decisions, hallucinate, or be induced by prompt injection from untrusted content; the security gateway and per-action confirmation are **risk-reducing safeguards, not absolute guarantees**.

**Review every action and its parameters before tapping "Approve Execution"; do not enable Expert Mode on production devices, critical devices, or devices holding important data; back up before experimenting.**

### 3. Lawful use boundary

Use only on **devices you lawfully own or are explicitly authorized in writing to test**. Prohibited uses include:

- Unauthorized access to, control of, or surveillance of another person's device or account;
- Bypassing device locks, activation locks, or any security protection for unlawful purposes;
- Automating actions that violate applicable law, service terms, or third-party rights.

You are responsible for verifying local legal requirements regarding rooting, ADB, Accessibility automation, and model inference in your jurisdiction.

### 4. No warranty and limitation of liability

This software is provided "**AS IS**", without warranties of any kind, express or implied, including but not limited to merchantability, fitness for a particular purpose, non-infringement, and uninterrupted operation. To the maximum extent permitted by applicable law, the authors and contributors **shall not be liable for any direct, indirect, incidental, punitive, or consequential damages**, including but not limited to data loss, device damage, business interruption, privacy exposure, or third-party claims, even if advised of the possibility of such damages.

### 5. Signing and distribution note

The APK in the repository and Releases is signed with a **public test signing certificate** (fingerprint in Section 7 of `README.md`). It is intended for testing only and is not a formal identity or tamper-proof release credential; verify the download hash yourself. Signing private keys and the local toolchain under `.tools/` are not included.

### 6. AI-assisted development disclosure

**Parts of the source code, test cases, documentation, and the three-language translations** in this project were produced with the assistance of AI coding and writing tools. Architecture design, permission and security-gateway decisions, physical-device reproduction and verification, and bug fixes were led and reviewed by the maintainer; raw test records are in `docs/evidence/*.log`. This project is open-sourced "AS IS": **disclosing AI involvement is not a warranty of defect-free, non-infringing, or fit-for-purpose code, and does not transfer the liability described above**. The maintainer takes responsibility for all content committed to this repository. Perform your own license-compatibility and security review before use or redistribution.

The `docs/img-*.png` files are physical-device screenshots, not AI-generated images or audiovisual material; this project contains no AI-generated illustrations, promotional videos, or voice assets.

---

## Deutsch

### 1. Art des Projekts

HydrogenClaw (氢Claw) ist ein **technischer Forschungs- und Machbarkeitsprototyp**, der untersucht, ob ein lokales oder externes echtes Sprachmodell über ein Gateway mit eingeschränkten Fähigkeiten Android-Systemfunktionen nutzen kann. Es ist kein Produkt für den Einsatz in Produktion und bietet keine Zusage von Stabilität, Korrektheit oder Verfügbarkeit.

### 2. Risiken trägt die Nutzende Person

Dieses Projekt kann den Barrierefreiheits-Dienst, Root (`su`), Shizuku, ADB-Brücken und eine eingebettete proot-Linux-Umgebung aktivieren. Damit verbinden sich folgende Risiken:

- Fehlaktionen können App-Daten löschen, Systemeinstellungen ändern, den Start des Geräts verhindern oder eine Werkseinstellung erforderlich machen;
- Im Root-/Expertenmodus können APK-Installationen, Systemeinstellungen oder Shell-Befehle Garantieeinschränkungen, Herstellersicherheitsmechanismen oder Kontosperren auslösen;
- Der Barrierefreiheits-Dienst kann den aktuellen Bildschirm und Benachrichtigungen lesen; aktiviere ihn ausschließlich auf Geräten, die du rechtmäßig besitzt und freigegeben hast;
- Die Kommunikation mit externen Modelldiensten (z. B. PC Ollama) oder öffentlichen Web-Werkzeugen (Wetter, Suche, Seitenabruf) verlässt das Gerät und kann Geräteinformationen, Bildschirminhalte oder Dateiauszüge enthalten;
- Das Modell kann falsche Entscheidungen treffen, halluzinieren oder durch Prompt-Injection aus nicht vertrauenswürdigen Inhalten beeinflusst werden; das Sicherheits-Gateway und die einzelne Bestätigung sind **risikomindernde Schutzmaßnahmen, keine absolute Garantie**.

**Prüfe vor jedem Tippen auf „Ausführung genehmigen" die Aktion und ihre Parameter; aktiviere den Expertenmodus nicht auf Produktions-, kritischen oder datenwichtigen Geräten; sichere vorher deine Daten.**

### 3. Rechtmäßiger Nutzungsrahmen

Nur auf **Geräten, die du rechtmäßig besitzt oder für die eine ausdrückliche schriftliche Testberechtigung vorliegt**, verwenden. Unzulässig sind insbesondere:

- Unbefugter Zugriff auf, Kontrolle über oder Überwachung fremder Geräte oder Konten;
- Umgehung von Gerätesperren, Aktivierungssperren oder sonstigen Schutzmechanismen zu illegalen Zwecken;
- Automatisierung von Handlungen, die gegen geltendes Recht, Nutzungsbedingungen oder Rechte Dritter verstoßen.

Die Einhaltung der in deinem Rechtsraum geltenden Vorschriften zu Rooting, ADB, Barrierefreiheits-Automatisierung und Modellinferenz liegt bei dir.

### 4. Keine Gewährleistung und Haftungsausschluss

Diese Software wird „**wie sie ist**" bereitgestellt, ohne jegliche ausdrückliche oder stillschweigende Gewährleistung, insbesondere nicht für Marktreife, Eignung für einen bestimmten Zweck, Nichtverletzung von Rechten Dritter oder ununterbrochenen Betrieb. Soweit gesetzlich zulässig, haften die Autorinnen und Autoren sowie Beitragende **nicht für direkte, indirekte, zufällige, strafende oder Folgeschäden**, einschließlich Datenverlust, Geräteschaden, Betriebsausfall, Datenschutzvorfällen oder Ansprüchen Dritter — auch dann nicht, wenn auf die Möglichkeit solcher Schäden hingewiesen wurde.

### 5. Signatur und Verteilung

Das APK im Repository und in den Releases ist mit einem **öffentlichen Test-Signaturzertifikat** signiert (Fingerabdruck in Abschnitt 7 von `README.md`). Es dient ausschließlich Testzwecken und ist keine formale Identitäts- oder Integritätsbestätigung für eine Produktivveröffentlichung; prüfe den Hash der heruntergeladenen Datei selbst. Signaturschlüssel und lokale Toolchain unter `.tools/` sind nicht enthalten.

### 6. Offenlegung der KI-Unterstützung

**Teile des Quellcodes, der Tests, der Dokumentation sowie der dreisprachigen Übersetzungen** wurden mit Unterstützung von KI-Programmier- und Schreibwerkzeugen erstellt. Architekturentscheidungen, Berechtigungs- und Gateway-Design, Reproduktion und Verifikation auf physischen Geräten sowie Fehlerbehebungen wurden von der betreuenden Person geleitet und geprüft; Rohnachweise liegen in `docs/evidence/*.log`. Dieses Projekt wird „wie es ist" veröffentlicht: **Die Offenlegung einer KI-Beteiligung ist keine Gewähr für fehlerfreien, rechtsverletzungsfreien oder zweckgeeigneten Code und überträgt die oben beschriebene Haftung nicht**. Die betreuende Person trägt die Verantwortung für sämtliche Inhalte dieses Repositories. Prüfe vor Nutzung oder Weiterverteilung selbst die Lizenzkompatibilität und Sicherheit.

Die Dateien `docs/img-*.png` sind Screenshots physischer Geräte, keine KI-generierten Bilder oder Audiovisualien; dieses Repository enthält keine KI-erzeugten Illustrationen, Werbevideos oder Sprachaufnahmen.
