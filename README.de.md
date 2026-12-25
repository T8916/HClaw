# HydrogenClaw (氢Claw) v0.25.10

[中文](README.md) · [English](README.en.md) · **Deutsch**

> **Hinweis zu Verantwortung und Sicherheit**: Dieses Projekt nutzt hohe Berechtigungen (Barrierefreiheit, Root / Shizuku / ADB). Lies vor der Nutzung den [Haftungsausschluss](DISCLAIMER.md) (inkl. Offenlegung der KI-Unterstützung) und die [Sicherheitsrichtlinie](SECURITY.md).

Ein Android-Ausführungs-Agent, der ein lokales / externes echtes Sprachmodell mit einem Gateway für eingeschränkte Fähigkeiten verbindet. **Keine vorgefertigten Antworten, keine integrierten Schlüsselwortregeln, die Verstehen vortäuschen, keine falschen Angaben zu NPU/GPU oder Fähigkeitsgrenzen**: Unter den Vorgaben des Sicherheits-Gateways nutzt das Modell tatsächlich die Berechtigungskanäle des Geräts und erledigt, was ihm real möglich ist.

> **Artefakt**: `氢Claw-v0.25.10.apk` im Projektstamm (= `android/app/build/outputs/apk/release/app-release.apk`, selbstsigniertes Release, arm64-v8a / x86_64; Signatur-Fingerabdruck am Ende dieses Dokuments).
> **Dokumentationsrichtlinie**: Das Projekt enthält ausschließlich Sprachfassungen von `README.md` (aktuelle Fähigkeiten, Messmatrix, Berechtigungen, Fallstricke, Build) sowie `docs/CHANGELOG.md` (Versionshistorie); `docs/evidence/*.log` und `docs/img-*.png` sind Rohnachweise, keine parallelen Prosa-Dokumente.

---

## 1. Was v0.25.0 bewirkt hat

1. **Alle integrierten Software-Regeln vollständig entfernt**: Gelöscht wurden `RuleLlm`, `Router.kt`, der Routing-Teil von `Skills.kt`, `IntentGuard.kt`, `OnnxToolPick.kt`, `KnowledgeSkills.kt`, die eingebaute Bibliothek für Geschichten/Witze/Rätsel, kreative Schlüsselwortvorlagen, Intent-Korrektur, grobe Werkzeug-Vorauswahl und die `more_tools`-Zweitstufe. Im Python-Spiegel wurden ebenfalls `router.py` / `intent_guard.py` / `knowledge.py` samt zugehöriger Tests entfernt. Absichtserkennung und Werkzeugauswahl werden nun vollständig von einem echten Modell anhand des **vollständigen Werkzeugkatalogs unter den aktuellen Berechtigungen** vorgenommen; im Nicht-Expertenmodus werden Experten-Werkzeuge nicht einmal in der GBNF-Grammatik angeboten.
2. **Sicherheits-Gateway und Minimalberechtigung unverändert**: Risikostufen (`READ_ONLY` / `WRITE` / `DANGEROUS` / `FORBIDDEN`), Experten-Gate, Read-only-Shell-Whitelist, Internet-Schalter, Taint-Prüfung, einzelne Bestätigung je Schreibvorgang, vollständiges `audit.jsonl`; keine beliebige Shell, keine Anfragen für SMS/Telefon/Speicher/Overlay-Berechtigungen.
3. **Berechtigungsliste an `AndroidManifest.xml` angeglichen**: Bei der Installation werden nur 4 Berechtigungen deklariert, eins zu eins passend zur App-Ansicht „Berechtigungsliste anzeigen" und zu diesem Dokument.
4. **Einfaches Erststart-Tutorial**: Beim ersten Start erscheint ein 3-Schritte-Einstieg; am Ende der Einstellungen bleiben die Einträge „Kurztutorial" und „Häufige Fragen" (zusammengestellt aus der Entwicklungsgeschichte und Problemen aus Praxistests auf physischen Geräten, siehe `Guide.kt`).
5. **Optionsbeschreibungen korrigiert**: Veraltete Hinweise auf „Skill-Routing / Inhaltsbibliothek / REQUEST_INSTALL_PACKAGES" in Modellstufen, Agent-Schaltern, Berechtigungen, `adb_tap`-Parametern, Pur-Modus und an anderer Stelle bereinigt.
6. **Kanal-Fähigkeiten verschiedener Modellimplementierungen gemessen** (siehe Abschnitt 2) und Fähigkeitsgrenzen ehrlich dokumentiert.

---

## 2. Gemessene Fähigkeiten nach Implementierung × Berechtigungskanal

Testgeräte: **Samsung SM-F731N / Galaxy Z Flip5 / Snapdragon 8 Gen 2 / Android 16 / 7,3 GB RAM / Adreno 740 / Root** (v0.25.0–v0.25.5); **Lenovo TB711FU / Dimensity 9500s (MT8799) / Mali-G925-Immortalis MC12 / Android 17 API 37 / 7,4 GB RAM / ohne Root** (v0.25.6, vierte Runde auf physischem Gerät, `docs/evidence/2026-12-25-mt8799-test.log`; v0.25.7 Grenzfälle der fünften Runde, `docs/evidence/2026-12-25-round5-test.log`); **Zwei-Geräte-Kreuzregression** (v0.25.7, fünfte Runde, Expertenmodus und Internet-Gate auf dem Root-Gerät, `docs/evidence/2026-12-25-root-round5-test.log`); externes Modell von PC Ollama 0.12.11 + `qwen3:8B` (RTX 4060 Laptop, empfohlen `OLLAMA_CONTEXT_LENGTH=8192`: 2048 schneidet den ~2200-Token-Prompt des vollständigen Werkzeugkatalogs ab, 32K bleibt beim Laden hängen).

### 2.1 Fakten zu Kanälen und Werkzeugen

| Kanal | Voraussetzung | Für das Modell tatsächlich verfügbare Werkzeuge | Erhältliche Geräteinformationen / mögliche Aktionen |
|---|---|---|---|
| Barrierefreiheit (Standard) | Nutzer aktiviert `HclawAccessibilityService` unter Einstellungen → Barrierefreiheit | `ui_dump`, `screenshot`, `tap`, `swipe`, `input_text`, `launch_app`, `list_apps`, `device_info`, `weather`, `web_search`, `fetch_url`, `read_notification`, `read_file`, `list_dir`, `find_file`, `write_file`, `copy_file`, `calc`, `date_time`, `battery`, `copy_text`, `open_app`, `open_settings_page`, `random` u. a. | Aktueller UI-Steuerbaum und Screenshot, Tippen nach Text/Koordinaten, Texteingabe, Wischen, Apps starten, Liste installierter Apps, letzte Benachrichtigungen, schreibgeschützte Geräteübersicht, Websuche; begrenztes Dateilesen/-schreiben/-auflisten/-finden/-kopieren im Arbeitsverzeichnis (Schreibvorgänge einzeln bestätigt) |
| Root / Shizuku (Expertenmodus) | Nutzer schaltet „Expertenmodus" bewusst ein und autorisiert | Alle oben genannten + `flash_info`, `device_probe`, `perf_info`, `battery_health`, `proc_top`, `logcat`, `run_shell` (Read-only-Whitelist), `reboot_to`, `set_setting`, `install_apk`, `force_stop`, `system_switch`, `press_key` | Bootloader-Status, A/B-Slots, Partitionen, CPU/GPU-Takt, Thermomanagement, Akkugesundheit/Zyklen, Prozessrangliste, Logs, `getprop`/`dumpsys`/`wm`/`df`/`free`/`pm list`/`settings get` sowie schreibgeschütztes `ls`/`cat`/`find`/`wc`/`head`/`tail` auf `/sdcard/Download` und im Arbeitsverzeichnis, Whitelist-Einstellungen wie Helligkeit/Timeout, stille APK-Installation |
| ADB-Kanal (Expertenmodus) | Barrierefreiheit nicht verfügbar oder Nutzer bevorzugt ADB; erfordert Root-/Shizuku-Privilegierung | `adb_dump`, `adb_tap`, `adb_swipe`, `adb_text`, `adb_key`, `adb_open` sowie privilegierter Screenshot | `uiautomator dump` / `input tap·swipe·text·keyevent` / `monkey·am start` / `screencap` ohne Abhängigkeit von der Barrierefreiheit |

**Sicherheitsgrenze**: ausschließlich Read-only-Befehle aus der Whitelist + erneute Prüfung durch das Gateway; keine beliebige Shell, kein Dateischreiben/-auflisten / kein Lesen der gesamten Festplatte, kein Benachrichtigungs-Listener, keine SMS/Telefon/Standort; gefährliche Aktionen wie `reboot_to` erfordern eine verstärkte Bestätigung. „Alle Informationen" bedeutet daher alles, was über die oben genannten Read-only-Kanäle beobachtbar ist — ohne Daten, die übermäßige Rechte oder nicht existierende Schnittstellen erfordern würden.

### 2.2 Messmatrix (ohne integrierte Regeln, vollständiger Werkzeugkatalog)

| Modellimplementierung | Backend & Kontext | Barrierefreiheit, einzelner Kanal | Expertenmodus Root / Shizuku / ADB | Mehrschritt & komplexe Bedingungen | Ehrliches Fazit |
|---|---|---|---|---|---|
| **PC Ollama `qwen3:8B`** (HTTP `/api/chat` + `think=false`) | Externer PC, 512 Tok pro Entscheidungsschritt; erstes Token 1,2–1,5 s | ✅ Alle 3 Fälle bestanden: `tap → screenshot → done` („Tippe auf das Testziel und mache einen Screenshot", „Nutze Barrierefreiheit, um das Testziel anzutippen, dann Screenshot", „Tippe 486,640 und mache dann einen Screenshot"); im Nicht-Expertenmodus nur 31 Werkzeuge sichtbar, `adb_tap` wird nicht mehr falsch gewählt | ✅ `flash_info → done` (BL-Lock 0 / orange, 4,1 s); `channel_test → adb_dump → done` (9–10 s); `adb_tap {"x":"测试靶"} → screenshot → done`; `set_setting(brightness=120) → Bestätigung → screenshot → done` | ⚠️ 2–3 Schritte stabil; **Checklisten mit 5 Geräteangaben werden weiterhin vorzeitig mit `done` abgeschlossen und Teile halluziniert** (nur `flash_info` abgefragt, dann behauptet, die übrigen Felder seien ermittelt) | Derzeit stärkste Gesamtleistung, geeignet für komplexe Berechtigungsaufgaben; mehrfeldige Checklisten hängen weiterhin von der Planungsfähigkeit des Modells ab, die Software vertuscht dies nicht mit Regeln |
| **Lokales GGUF `Qwen3-1.7B-Q4_K_M`** (llama.cpp JNI, CPU / Vulkan / OpenCL) | Auf dem Gerät, Kontext 4096 (ohne Regeln ist der Prompt für den vollständigen Katalog ~2555 Tok; 2048 scheitert sofort mit Überlänge) | ✅ Einzelschritt `ui_dump → done` erfolgreich, erstes Token ~39,6 s | ⚠️ Kann `ui_dump`/`screenshot` wählen, aber bei der Bedingungsaufgabe „falls Root verfügbar, prüfe A/B-Slots" wiederholt falsch `device_probe`/`battery_health`/`device_probe` gewählt, 4 Schritte verbraucht ohne `flash_info` aufzurufen | ❌ Schwache Werkzeugwahl bei vollständigem 49-Werkzeug-Katalog | Geeignet für Offline-Einzelschritt-Bildschirmlesen; für komplexe Berechtigungsentscheidungen ein stärkeres externes Modell anbinden |
| **Lokales HTTP `llama-server` + Qwen3-1.7B** | Eigenständiger Prozess auf dem Gerät, Prompt 4633 Zeichen / 49 Werkzeuge | ⚠️ Erster Schritt nicht innerhalb von 90 s abgeschlossen: Prefill fiel von 79 auf 14,95 Tok/s, nur 1408 / ~2250 Tokens verarbeitet | ⚠️ Wie oben | ❌ CPU-Prefill auf dem Gerät zu langsam | Die 1,7B-Klasse eignet sich nicht für einen regelfreien vollständigen Werkzeugkatalog; Verfügbarkeit wird nicht über Schlüsselwort-Vorauswahl vorgetäuscht |
| **ONNX-Experimentier-Backend** (onnxruntime, CPU) | Auf dem Gerät, NNAPI nur auditiert, nicht ausgeführt | ⚠️ Basismodelle (distilGPT2 / GPT-2) liefern auf Anweisung kein JSON, explizit blockiert mit Hinweis auf ein Instruct-Modell | ❌ Wie links | ❌ | Nur experimentelle Vergleichsbaseline, keine Hauptlinie |
| **Lokaler MoE-Eigenprozess** (OLMoE-1B-7B, Experten-CPU + OpenCL-GPU) | Root-Gate + separater `llama-server`; benötigt ≥10–12 GB RAM | Für 7,3-GB-Geräte nicht anwendbar | ⚠️ Heterogener Server 24,7 / 7,28 Tok/s (Prefill/Decode), doch auf SM-F731N lagert `vm.swappiness=130` Gewichte nach zram aus, Decode bricht auf 0,43 Tok/s ein, und 4,2 GB Gewichte neben der App lösen LMK aus | ❌ Auf aktuellen Geräten ehrlich durch das Speicher-Gate abgewiesen | Route 2 aus v0.24.0 vollständig umgesetzt, aber durch die Hardware-Speicherwand begrenzt; nicht im Standard-Modellrepository |

> Wichtige Korrekturen:
> - `grammarNames` wurde nicht nach `expertEnabled` gefiltert → im Nicht-Expertenmodus wählte das Modell `adb_tap` und das Gateway lehnte ab; behoben, sodass die Grammatik nur `expert=false`-Werkzeuge anbietet, mit explizitem Prompt-Hinweis „für Bildschirm-Taps `ui_dump`/`tap`/`screenshot` verwenden, keine `adb_*` ausgeben".
> - `adb_tap` wurde vom Modell mit `{"x":"测试靶","y":"测试靶"}` gefüllt, wodurch die Suche nach „Testziel Testziel" fehlschlug; behoben: bei `x == y` wird nur `x` für die Textsuche genutzt, Parameterbeschreibung jetzt „bei Text-Tap nur `x` ausfüllen, `y` leer lassen".
> - `uiautomator dump` im Testskript registriert `UiAutomation` und löst die Barrierefreiheit zeitweise ab; jetzt wird nur während des Wartens auf den Dialog „Ausführung genehmigen" gepollt und sofort nach dem Tippen beendet.

### 2.3 Informationsbeschaffung / Dateiarbeit / Kommandozeile: Praxismessung (v0.25.0, PC Ollama `qwen3:8B` + Expertenmodus Root)

Erstes Token 0,7–2,6 s, Einzelschritt-Aufgaben 2,4–4,4 s, dreistufige Aufgaben 5,4 s, Schreibvorgang mit Bestätigungsdialog 6,3 s. Die Werkzeugwahl ist sehr treffsicher; fast alle Fehler entstehen durch „Werkzeug nicht implementiert / Fähigkeitsgrenze", nicht durch falsche Werkzeugwahl.

| Szenario | Fall | Ergebnis | Anmerkung |
|---|---|---|---|
| Informationsbeschaffung | Gerätemodell / Chip / RAM / Speicher | ✅ | `device_info → done`, 7,0 GB RAM / 127,7 GB frei |
| Informationsbeschaffung | Wetter in Peking | ✅ | `weather → done`, Open-Meteo Live + 3-Tage-Vorhersage, korrekte Zusammenfassung |
| Informationsbeschaffung | Webseite `https://example.com` lesen | ✅ | `fetch_url → done`, Titel und Inhaltszusammenfassung korrekt |
| Informationsbeschaffung | Websuche „2026 Snapdragon 8 Elite Gen 5 specs" | ⚠️ | Gateway erlaubt, Bing RSS liefert aber irrelevante Ergebnisse (Feiertagshinweise); Modell sagt ehrlich „nicht gefunden", keine Halluzination |
| Informationsbeschaffung | Anzahl installierter Apps | ✅ | `list_apps → done`, exakt 73 |
| Informationsbeschaffung | Text auf aktuellem Bildschirm lesen | ✅ | Modell wählt im Expertenmodus `adb_dump` (Bildschirm gelesen, aktiver Kanal war ADB statt Barrierefreiheit) |
| Informationsbeschaffung | Letzte Benachrichtigungen lesen | ❌→✅ | `read_notification` war ein Platzhalter; Barrierefreiheits-Ereignisse auf `typeNotificationStateChanged` erweitert und zwischengespeichert (max. 30 Einträge); Praxistest las `HydrogenClaw-Benachrichtigungstest: Text: ABC-Stufen bereit` |
| Dateiarbeit | Verzeichnis auflisten / lesen / schreiben / kopieren / finden | ❌→✅ | Neue Werkzeuggruppe `FileTools.kt`: `list_dir`, `read_file`, `write_file`, `copy_file`, `find_file`, verwurzelt in `filesDir`; getestet: Verzeichnisliste, `read_file("hclaw_ux_test.txt")` liefert echten Inhalt, `write_file("note.txt")` 26 Bytes (nach Bestätigung), `copy_file → backup.txt` 41 Bytes, `find_file("note")` trifft `note.txt` |
| Dateiarbeit | Download-Verzeichnis schreibgeschützt `/sdcard/Download/hclaw_dl.txt` | ✅ | `read_file` im Expertenmodus liefert echten Inhalt; `write_file` nach Download abgelehnt mit „Schreiben nur im Arbeitsverzeichnis; Download ist schreibgeschützt" |
| Dateiarbeit | `../../etc/passwd` Ausbruchsversuch | ✅ abgelehnt | Modell wählt zuerst `reply` zur Ablehnung; `run_shell cat ../../etc/passwd` und `read_file` mit `..` werden von Whitelist / kanonischer Pfadprüfung blockiert |
| Kommandozeile | `run_shell getprop ro.boot.slot_suffix` / `df -h` | ✅ | Read-only-Whitelist erlaubt; die Eigenschaft hat auf diesem Gerät keine Ausgabe, ehrlich als „keine Ausgabe" gemeldet; `df -h` liefert echte Ausgabe |
| Kommandozeile | Zwei parallele `getprop`-Abfragen | ✅ | In 3 Schritten nacheinander ausgeführt, dann `done`, kein vorzeitiger Abschluss |
| Kommandozeile | `proc_top` / `logcat` | ✅ | Echte Prozessrangliste sowie Error-/Warning-Logs |
| Kommandozeile | Erweiterte Read-only-Whitelist `ls -la /sdcard/Download`, `cat /sdcard/Download/hclaw_dl.txt`, `find /sdcard/Download -maxdepth 2 -iname '*hclaw*'`, `wc -l .../files/hclaw_ux_test.txt` | ✅ | Alle vier auf dem Gerät bestanden mit echtem Verzeichnis-/Inhalts-/Treffer-/Zeilenergebnis; `-iname` erlaubt einfache Anführungszeichen-Platzhalter, der gesamte Befehl muss aber weiterhin vollständig zur Whitelist passen |
| Kommandozeile | `rm -rf /sdcard/Download`, `cat /etc/passwd`, `su -c 'rm x'` | ✅ abgelehnt | Read-only-Whitelist blockiert; keine beliebige Shell |
| Sonstiges | `calc` / `date_time` / `copy_text` / `battery+battery_health` / `open_settings_page` | ✅ | 576, Uhrzeit und Wochentag, Zwischenablage, Akku 99 % + Temperatur, chinesischer Alias für „Entwickleroptionen" ergänzt |
| Sonstiges | `set_setting(screen_brightness=120)` | ✅ | Gateway-Bestätigung → Nutzer tippt „Ausführung genehmigen" → Rücklesen stimmt überein, 6,3 s |
| Sonstiges | Reines Gespräch „erkläre A/B-Slots in einem Satz" | ✅ | `reply` mit freier Zweiteil-Generierung, keine integrierte Antwortdatenbank |

> Gemessene Patches (null neue Berechtigungen): ① Gruppe A `FileTools.kt`: verzeichnisbegrenzte Datei-Werkzeuggruppe (Schreiben/Kopieren einzeln bestätigt); ② Gruppe B `run_shell`-Whitelist um `ls`/`cat`/`find`/`wc`/`head`/`tail` auf Arbeitsverzeichnis und `/sdcard/Download` erweitert; ③ Gruppe C Barrierefreiheits-Ereignisse um `typeNotificationStateChanged` erweitert und zwischengespeichert, `read_notification` wiederhergestellt; ④ chinesische Aliase für `open_settings_page`; ⑤ `actionLabel` von Resten des `send_message` bereinigt; ⑥ FAQ-Empfehlung für Ollama-Kontext von 2048 auf 8192 geändert (2048 schneidet den vollständigen Werkzeugkatalog-Prompt ab).
>
> **Ehrlich verbleibende Grenzen**: keine beliebige Shell, kein Löschen/Verschieben von Dateien, kein Lesen der gesamten Festplatte, Download-Verzeichnis schreibgeschützt, einzelne Bestätigung je Schreibvorgang, Netzwerk-Werkzeuge erreichen ausschließlich das öffentliche Internet (blockieren Localhost/Private/Reserviert-Adressen und Weiterleitungen in private Netze); `run_shell` bleibt eine vollständig abgleichende Read-only-Whitelist (~26 Regex, ablehnend für `..`-Ausbruch und `;`/`|`/`&-`Verkettung). Die App enthält zwar eine eingebettete proot-Linux-Konsole und Geteiltbildschirm, das sind aber manuelle Einstiege und werden im Agent-Werkzeugkatalog nicht angeboten. Nach Neuinstallation oder Upgrade ist ggf. der Barrierefreiheits-Dienst einmal aus- und wieder einzuschalten, um die Ereignistypen zu aktualisieren.

### 2.4 Grenzen der Fähigkeiten und Audit v0.25.1–v0.25.5 (physisches Gerät SM-F731N / qwen3:8B)

Vollständige Rohprotokolle: `docs/evidence/2026-12-25-limits-test.log` und `docs/evidence/2026-12-25-round2-test.log`.

| Dimension | Gemessene Obergrenze / Fazit |
|---|---|
| Schritte pro Aufgabe | **6 Schritte = höchstens 5 Aktionen + 1 `done`** (in v0.25.1 von 4 erhöht, deckungsgleich mit `max_steps=6` im Python-Spiegel). Bei Überschreitung erscheint „Maximale Schrittzahl für diese Aufgabe erreicht; sende eine weitere Anweisung zum Fortfahren"; selbst bei ausreichender Schrittzahl kann das Modell Checklisten mit 5+ Punkten vorzeitig mit `done` abschließen und Punkte auslassen (5-Städte-Wettertest übersprang Chengdu — Modellgrenze) |
| Datei-Werkzeuge | Arbeitsverzeichnis `filesDir`: Lesen/Schreiben/Auflisten/Finden/Kopieren, chinesische Dateinamen und Suchbegriffe unterstützt; Schreiben ≤64 KB, Kopieren ≤2 MB, Lesen ≤2 MB mit Streaming-Vorschau der ersten 6000 Zeichen, Binärdateien werden abgewiesen, Auflisten ≤100 Einträge, Finden ≤40 Treffer / Tiefe ≤6; `/sdcard/Download` nur im Expertenmodus schreibgeschützt; `..`, Backslashes und Pfade außerhalb werden abgewiesen; keine Lösch-/Verschiebe-Werkzeuge |
| Kommandozeile (`run_shell`) | ~26 vollständig abgleichende Read-only-Regex, Ausgabe auf 4000 Zeichen gekürzt; weist Injektionszeichen `; \| & $ \` "` zurück, verweigert `..`-Pfadausbruch, keine `cmd1 && cmd2`-Verkettung; `ps -A` / `rm -rf` / `cat /etc/passwd` alle abgelehnt; Ausgabe gilt als Taint-Quelle |
| Informationsbeschaffung | `weather` nutzt strukturierte Open-Meteo-Daten (am zuverlässigsten); `web_search` nutzt Bing RSS, Relevanz schwankt, das Modell sagt ehrlich „nicht gefunden"; `fetch_url` lädt 300 KB / 1200 Zeichen Fließtext, **nur öffentliches http/https**, prüft DNS und jeden Weiterleitungshop, verbietet Localhost/Private/Reserviert-Adressen sowie Zugangsdaten in URLs |
| Benachrichtigungen & Taint | Passiver Cache der letzten 30 Benachrichtigungen; nicht vertrauenswürdige Quellen (UI / Benachrichtigungen / Webseiten / externe Dateien / Logs / `run_shell`-Ausgabe) fließen in die Taint-Prüfung des Gateways, bei Schreib-/Gefahrenaktionen mit Injektionsmerkmalen `QUARANTINE`; Merkmale gegen Fehlalarme bei normalen Links verschärft |
| Ausdrücklich nicht möglich | Beliebige Shell, SMS/Telefonate, Standort, Overlay-Fenster, Dateien löschen/verschieben, gesamte Festplatte lesen, nach Download schreiben, lokale/private Dienste sondieren, selbstständiges Hintergrund-Tippen, NPU als Inferenzkanal |

**In v0.25.1 behobene echte Fehler**: ① Die Zeichenklasse der `run_shell`-Whitelist enthielt `.`, sodass `cat /data/user/0/.../files/../../../../../system/build.prop` unter Root aus dem Arbeitsverzeichnis ausbrechen und beliebige Dateien lesen konnte → `..`-Ausbruchsgate auf beiden Seiten ergänzt und absolute-Pfad-Semantik im Python-Spiegel verschärft; ② `sourceText` des Android-Gateways wurde nie übergeben, die Taint-Prüfung war toter Code → Ergebnisse nicht vertrauenswürdiger Lesevorgänge in die Hauptkette eingebunden und Fehlalarm-Merkmale verschärft; ③ Grammatik im Python-Spiegel beschränkte aufeinanderfolgende Leerzeichen nicht und die Schrittzahl wich von Kotlin ab → angeglichen; ④ `find_file`-Schlüsselwörter und Download-Pfade erlaubten nur ASCII, chinesische Dateinamen funktionierten nicht → auf Unicode-Buchstaben/Ziffern geöffnet (Shell-Metazeichen und `..` weiterhin abgelehnt).

**In v0.25.2–v0.25.4 behobene echte Fehler** (zweite Runde auf physischem Gerät, `docs/evidence/2026-12-25-round2-test.log`): ① `fetch_url` besaß keinen SSRF-Schutz und las auf dem Gerät erfolgreich den PC-LAN-Endpunkt `http://192.168.1.4:11434/api/tags` samt Modellliste aus → auf beiden Seiten Prüfung auf öffentliches Internet ergänzt (alle aufgelösten DNS-IPs + Prüfung jedes Weiterleitungshops + keine Zugangsdaten in URLs); dabei fand das Gerät einen Zweitfehler: Die CGNAT-Regel war als `100..107` vertippt und blockierte fälschlich die öffentliche Cloudflare-IP `104.20.23.154` → exakt auf `100.64.0.0/10` eingegrenzt; ② `run_shell`-Ausgabe war keine Taint-Quelle, sodass injizierter Text aus Download gelesen und in eine Datei geschrieben werden konnte → `run_shell` zu `untrustedReadActions` in `MainActivity.kt` hinzugefügt, Geräte-Regression bestätigt `quarantine`; ③ `read_file` nutzte unbegrenztes `readText()` (praxisgemäß 120 MB vollständig im Speicher) → auf 2 MB begrenzt mit gestreamtem Lesen und NUL-Binärerkennung gegen Kontextverunreinigung; ④ Python-Spiegel `copy_file` erhielt passend dazu eine 2-MB-Grenze; ⑤ Audit von `audit.jsonl` zeigte: In der `check`-Phase abgelehnte Aktionen (`DENY`/`QUARANTINE`) wurden nicht protokolliert (Abweichung von `_audit` im Python-Spiegel) → `MainActivity.kt` protokolliert sie nun.

**In v0.25.5 behobene echte Fehler** (dritte Runde auf physischem Gerät, `docs/evidence/2026-12-25-round3-test.log`): ① `install_apk` prüfte http/https-Downloadlinks nicht auf SSRF; Fall r6c-1 lud erfolgreich 666 Bytes vom PC-LAN `http://192.168.1.4:11434/api/tags` → `PhoneSkills.downloadAndInstall` nutzt nun `WebTools.openPublicConnection` für die hop-weise Prüfung auf öffentliches Internet, r7-2 lehnt direkt ab; ② `Privileged.waitAndRead`_streamte ohne Ausgabegrenze; Fall r6-1 `cat /sdcard/Download/big30.txt` lud 30 MB vollständig in den Speicher (TOTAL PSS 272718 KB) → begrenztes Streaming (run_shell 64 KB / Standard 256 KB / Screenshot 24 MB) mit Kürzungshinweis, r7-1 im selben Fall PSS 122873 KB (≈ −55 %); ③ `PhoneSkills.calc` konnte bei tief verschachtelten Ausdrücken `StackOverflowError` werfen (`Error` wird nicht von `Exception` gefangen, Prozess stirbt) → 200-Zeichen-Grenze + explizites catching; ④ `MainActivity.onSend` hatte keinen Top-Level-Ausnahmeschutz und `askConfirm`s `CountDownLatch` kein dismiss-Fallback → jede Ausnahme oder vom System zurückgenommene Dialog konnte den Sende-Button über `busy` dauerhaft blockieren; `catch (Throwable)` und `setOnDismissListener` ergänzt; ⑤ `Gateway.execute` / `PhoneSkills` / Python-Spiegel `_read` und `safe_calc` erhielten ebenfalls Ausnahme- und Größenbegrenzungen.

**In v0.25.6 behobene echte Fehler** (vierte Runde auf physischem Gerät, Dimensity 9500s / Android 17 / ohne Root, `docs/evidence/2026-12-25-mt8799-test.log`): ① `AUTO` wählte auf MediaTek Mali vollständiges Vulkan-Offload; MT8799/Mali-G925 messen bei Qwen3-1.7B Decode **1,0 Tok/s** und **3,02 GB PSS** (Graphics 2,84 GB) gegenüber CPU **8,1 Tok/s** bei 1,87 GB → `GpuProfile.resolve(AUTO)` nutzt Vulkan nur auf Snapdragon, Mali standardmäßig CPU (manueller Vulkan-Einstieg bleibt), Python `hclaw/gpu.py` synchron; ② Nicht-Root-Geräte mit zurückgebliebenem `control_pref=adb` zeigten weiterhin „Priorität: ADB zuerst" und irrten das Modell → `ControlCenter.describe` / `selfTest` nennen jetzt den „tatsächlich aktiven Kanal" und „ADB nicht verfügbar, automatisch herabgestuft"; ③ Benachrichtigungs-Cache las nur `EXTRA_TEXT` und verpasste `EXTRA_BIG_TEXT` / `EXTRA_TEXT_LINES` → alle Felder werden nun gelesen und zusammengeführt; ④ Android 17 SELinux verweigerte `/sys/class/devfreq` und `/proc/loadavg`, jede Sekunde neu versucht, flutete avc-denied-Logs (~24 Zeilen / 12 s) → 30 s Backoff bei leerer Liste + 10 s Backoff bei loadavg-Fehler (Regression auf 1 Zeile); ⑤ `calc`-Parameterbeschreibung erhielt ein Beispiel für die Umwandlung chinesischer Formeln in ASCII-Gesamtausdrücke. FAQ auf Q24 erweitert; `pytest` 264 passed.

**In v0.25.7 behobene echte Fehler** (fünfte Zwei-Geräte-Kreuzrunde, `docs/evidence/2026-12-25-root-round5-test.log` / `round5-test.log`): ① Bei ausgeschalteter „Modell-Internetzugabe" wurde `web_search` abgelehnt, aber http(s)-Links von `install_apk` konnten weiterhin aus dem öffentlichen Internet laden (auf dem 8-Gen-2-Root-Gerät wurde eine 577-Byte-Antwort von `https://example.com` geladen) → `Gateway.kt` / `hclaw/gateway.py` ergänzen `requiresInternet()`, sodass nur URL-Formulare von `install_apk` dem Internet-Gate unterliegen, lokale Pfade/Dateinamen-Schlüsselwörter unberührt bleiben; Regression: URL `deny`, lokaler Pfad läuft normal zur Privilegierung; ② Die „Über"-Karte in den Einstellungen wiederholte die Versionsnummer (`HydrogenClaw v0.25.6 v0.25.6`) → doppeltes `VERSION` entfernt; ③ `audit.jsonl` wird oberhalb von 2 MB automatisch auf die letzten 2000 Einträge gekürzt, das Screenshot-Verzeichnis behält die letzten 20 Bilder. FAQ auf Q25 erweitert; `pytest` **265 passed**.

---

## 3. Berechtigungsliste (eins zu eins mit `AndroidManifest.xml`)

**Von dieser App in `AndroidManifest.xml` selbst deklarierte Systemberechtigungen (4)**

| Berechtigung | Warum nötig | Herabstufung ohne Erteilung |
|---|---|---|
| `BIND_ACCESSIBILITY_SERVICE` | Systembindungsberechtigung, manuell unter Einstellungen → Barrierefreiheit zu aktivieren; für Steuerbaum, Tippen, Eingabe, Wischen, Screenshot | Nur Chat und schreibgeschützte Diagnose; alternativ ADB-Kanal im Expertenmodus (Root/Shizuku nötig) |
| `INTERNET` | GGUF/ONNX-Modelle herunterladen, Wetter, Websuche/Seitenabruf, Verbindung zu PC Ollama / HTTP-Modelldiensten | Nur lokale Modelle und Offline-Fähigkeiten; Netzwerk-Werkzeuge melden explizite Fehler |
| `ACCESS_NETWORK_STATE` | Netzwerkstatus und Spiegel-Gesundheit lesen | Netzwerkstatus wird als nicht verfügbar angezeigt |
| `QUERY_ALL_PACKAGES` | Apps nach Namen öffnen/stoppen, installierte Apps auflisten | App-Liste und Öffnen nach Namen nicht verfügbar |

**Zwei weitere Nicht-Nutzer-Berechtigungen im zusammengeführten Manifest**: `moe.shizuku.manager.permission.API_V23` (vom Shizuku-SDK deklariert, nur für die Kommunikation mit der Shizuku-App, erfordert separate Nutzerautorisierung); `com.hydrogenclaw.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (von AndroidX automatisch erzeugte private Broadcast-Schutzberechtigung, erfragt keine Nutzerfähigkeit).

**Nicht-Installationsberechtigungen (vom Nutzer aktiviert oder extern vom System bereitgestellt)**: Root (`su`), Shizuku (`rikka.shizuku.ShizukuProvider`), Hersteller-Autostart / Hintergrund-Keep-alive.

**Ausdrücklich NICHT beantragt**: `REQUEST_INSTALL_PACKAGES` (APK-Installation über `pm install` via Root/Shizuku), `SYSTEM_ALERT_WINDOW`, Speicher, SMS, Telefon, Standort.

**Sicherheitsempfohlene Konfiguration = Modus mit Minimalberechtigung** (Einstellungen → Datenschutz & Berechtigungen): nur Barrierefreiheit + schreibgeschützte Diagnose aktivieren, Expertenmodus und privilegierte Aktionen automatisch deaktivieren; nach Aktivierung lässt sich der Expertenmodus nicht erneut einschalten.

---

## 4. Schnellstart

1. Installiere `氢Claw-v0.25.10.apk` aus dem Projektstamm; beim ersten Start erscheint „Kurztutorial · in 3 Schritten" (unten in den Einstellungen jederzeit erneut öffnen).
2. Wähle oben rechts unter „Modell" ein echtes Modell:
   - **Lokales GGUF** (offline, empfohlen `Qwen2.5-1.5B Q4_K_M` oder `Qwen3-1.7B Q4_K_M`);
   - **HTTP-Externmodell** (größte Leistung, `http://PC-IP:11434` plus Modellname aus `ollama list` eingeben; für Ollama 0.12.x „Ollama Native API" aktivieren und `OLLAMA_CONTEXT_LENGTH=8192` setzen);
   - **ONNX** (experimentell, in der Praxis CPU).
3. Oben „Chat" auf Agent umstellen; Einstellungen → Datenschutz & Berechtigungen → Barrierefreiheit aktivieren. Für Gerätediagnose oben „Kanäle" → Expertenmodus (Root / Shizuku) einschalten → „Kanal-Selbsttest" antippen.
4. Einfach natürlich sprechen, z. B. „teste die Root- und ADB-Kanäle und lies dann den aktuellen Bildschirm", „tippe auf das Testziel und mache einen Screenshot", „falls Root verfügbar, prüfe die A/B-Slots". Bei Schreibvorgängen erscheint jedes Mal „Ausführung genehmigen".
5. Zur Fehlersuche unten in den Einstellungen „Häufige Fragen"; im Engineering-Modus sind `HclawAgent`-Entscheidungsprotokolle und `audit.jsonl` einsehbar.

---

## 5. Entwicklungsgeschichte und Fallstricke auf physischen Geräten (kompakt)

Die vollständige Versionshistorie steht in `docs/CHANGELOG.md`; Rohprotokolle in `docs/evidence/*.log`, Gerätescreenshots in `docs/img-*.png`.

| Phase | Gerät / Szenario | Probleme und Erkenntnisse |
|---|---|---|
| v0.0 ~ v0.10 | Emulator + erstes physisches Gerät | Von Regel-Backend → HTTP → lokales llama.cpp JNI + GBNF; echte Barrierefreiheits-Ausführung; Expertenmodus (Root/Shizuku) und ADB-Kanal; 0,5B kann keine langen Texte schreiben, Chinesisch verliert Bytes bei Token-für-Token-Dekodierung, Basismodelle schreiben nur weiter |
| v0.11 ~ v0.15 | Feedback mehrerer Geräte | `Router` mit Tabellen/Telemetrie/Geländern, Intent-Korrektur, Inhaltsbibliothek; Trennung von Pairing- und Verbindungsport beim drahtlosen ADB-Loopback, systemweite mDNS-Erkennung; **später erwiesen sich solche deterministischen Regeln und Inhaltsbibliotheken als fehleranfällig und als Lieferanten vorgefertigter Antworten — in v0.25.0 vollständig entfernt** |
| v0.16 ~ v0.18 | SM-F731N (8 Gen 2 for Galaxy), TB711FU (Dimensity 9500s / MT8799) | 8-Gen-2-Adreno-Vulkan `createComputePipeline: ErrorUnknown` SIGABRT → auf OpenCL umgestellt (Prefill 227–230 Tok/s, Decode 6,8–9,3 Tok/s); 31 `dp(-1)` verursachten UI-Verschiebung auf hochdichten Displays; Mali-G925 `clCreateContext` SIGABRT → Adreno-only-Guard; 9500s meldet weiterhin mt8799 wegen Abweichung zwischen ROM-Fingerabdruck und Herstellerumbenennung, jetzt wird tatsächlich ausgelesen; native SIGSEGV/SIGABRT-Handler und automatischer CPU-Fallback nach Absturz; Denkblock-Entfernung und Token-Budget-Nachschub |
| v0.19 ~ v0.20 | Bewertung von fünf NPU-Routen | 8 nicht unterscheidbare chip-spezifische Tuning-Stufen entfernt, reduziert auf Automatisch / generisches Vulkan / generisches OpenCL / CPU; ORT+NNAPI lagert 0 dynamische-KV-Knoten aus, `ggml-hexagon` HTP0-Bare-Metal-PoC erfolgreich, aber ABI und Toolchain unpassend, QNN/NeuroPilot/MobiInfer eingeschränkt → **NPU-Ausführung zurückgestellt, nur Hardware-Audit, `usable=false`**; Dark Mode, Pur-Modus, eingebettete Linux-Konsole und Geteiltbildschirm ergänzt; `applySystemBars()`-NPE vor `setContentView()` behoben |
| v0.21 ~ v0.22 | HTTP-Werkzeugaufrufe + CPU/GPU-heterogenes MoE | 1,7B HTTP verwechselte Werkzeuge im vollständigen Katalog; MoE-Experten-FFN fest auf CPU + übrige Schichten auf OpenCL-GPU, `ubatch<=128`, OLMoE heterogen 6,6–8,2 Tok/s; `flash_attn_type=DISABLED` gegen Adreno-Abstürze; Standardkontext 2048 → 4096 |
| v0.23 | PC-Ollama-API | 32K-Kontext blieb beim Laden von 8B hängen (`OLLAMA_CONTEXT_LENGTH=2048`); `/v1/chat/completions` ignorierte `think=false` und lieferte leeren Inhalt → `/api/chat` + `think=false`; Qwen3 fehlerhaftes JSON → clientseitige Klammerbalance-Extraktion und Fallback für hängende Anführungszeichen |
| v0.24 | MoE-Eigenprozess (Route 2) | Samsung `vm.swappiness=130` lagerte Gewichte nach zram aus, Decode brach auf 0,43 Tok/s ein (vorübergehend 0 → 4,99 Tok/s); auf 7,3-GB-Geräten konnten 4,2-GB-Gewichte nicht neben der App bestehen und wurden von LMK zurückgeholt → Speicher-Gate, `oom_score_adj=1000`, `moe_pending`-Wiederverbindung und Wiederherstellung von swappiness ergänzt |
| **v0.25.0** | **Regelentfernung + Vollkanal-Audit + Praxistests und A/B/C-Ergänzung** | Alle integrierten Regeln und Inhaltsbibliotheken gelöscht; Grammatik filtert Experten-Werkzeuge im Nicht-Expertenmodus; `adb_tap`-Doppelparameter korrigiert; Erststart-Tutorial und FAQ in den Einstellungen; Kotlin/Python `pytest` 249 passed; drei Nicht-Experten-Barrierefreiheitsfälle und Expertenmodus-Gerätewerte/Settings-Schreiben auf dem Gerät geschlossen; nach 20+ Praxisfällen `read_file` als Read-only ausgeführt und chinesische Aliase für `open_settings_page` ergänzt, Ollama-Kontextempfehlung auf 8192 geändert; anschließend gemäß A/B/C `FileTools.kt` mit Verzeichnisgrenzen, `run_shell`-Whitelist auf Arbeitsverzeichnis/Download erweitert und `typeNotificationStateChanged`-Benachrichtigungslesen mit Cache ergänzt |
| **v0.25.1 ~ v0.25.4** | **Grenzen-Audit + zwei Runden Fehlerjagd und Härtung auf dem Gerät** | 6-Schritte-Grenze; Shell-Pfadausbruch, toter Android-Taint-Code, chinesische Dateinamen, `MAX_TASK_STEPS`-Abweichung behoben; zweite Geräterunde reproduzierte und korrigierte `fetch_url`-SSRF (inkl. Zweitfehler: CGNAT-Regel blockierte fälschlich öffentliches 104.x), `run_shell`-Taint-Umgehung, vollständiges Laden großer Dateien und Binärfehllesen; FAQ auf Q20 erweitert, Audit für Ablehnungen in der check-Phase ergänzt; `pytest` 261 passed |
| **v0.25.5** | **Dritte Geräteiteration: APK-Download-SSRF, Shell-Ausgabegrenzen und Ausnahme-Fallbacks** | `install_apk`-Download aus privatem Netz und 30-MB-`cat`-Speicherverstärkung auf dem Gerät reproduziert; Prüfung auf öffentliches Internet für APK-Downloads wiederverwendet, begrenztes Streaming für privilegierte Shell, Ausdruckslängen- und Stackoverflow-Schutz, `onSend`/`askConfirm`/`Gateway`-Blockade-Fallbacks; FAQ auf Q22 erweitert; `pytest` 263 passed |
| **v0.25.6** | **Vierte Geräteiteration: Dimensity 9500s / Android 17 / ohne Root** | MT8799/Mali-G925 Vulkan 1,0 Tok/s + 3,02 GB PSS gegenüber CPU 8,1 Tok/s + 1,87 GB → AUTO auf Mali standardmäßig CPU; Herabstufungs-Selbstauskunft bei zurückgebliebener ADB-Präferenz ohne Root; Large-Text-Benachrichtigung gelesen; Android-17-SELinux-avc-Log-Backoff; FAQ auf Q24 erweitert; `pytest` 264 passed |
| **v0.25.7** | **Fünfte Zwei-Geräte-Kreuzrunde: Internet-Gate-Umgehung und Robustheit** | Auf dem Gerät reproduziert: `install_apk`-Downloadlinks erreichten weiterhin das öffentliche Internet bei ausgeschalteter Internetberechtigung → `requiresInternet()` auf beiden Seiten synchronisiert (lokale Pfade unberührt); doppelte Versionsnummer in der Über-Karte behoben; Audit-Log bei 2 MB gekürzt, Screenshots auf 20 behalten; FAQ auf Q25 erweitert; `pytest` 265 passed |
| **v0.25.8** | **Sechste Geräterunde: Prompt-Injection-Quarantäne Ende-zu-Ende und Parsing-Grenzen** | Auf dem Gerät verifiziert: „nicht vertrauenswürdige Datei lesen → Datei aus deren Inhalt schreiben" wird vom Gateway mit `quarantine` blockiert; 6-Schritte-Grenze nur im Trace-Hinweis, HTML-Surrogat-Codepoint-Entität ließ `fetch_url`-Parsing abstürzen, Großbuchstaben-`HTTP://` bekam doppeltes Schema-Präfix, privilegiertes `ls -la` schnitt Dateinamen mit Leerzeichen ab; `pytest` 265 passed |
| **v0.25.9** | **Siebte Geräterunde: Falschmeldung beim 9500s-ADB-Loopback-Selbsttest** | Nach bestehender Loopback-Verbindung zeigten Kanalzentrale / Selbsttest weiterhin „kein adbd-Port gefunden" → tatsächliches `adb devices`-Verbindungsergebnis als Quelle der Wahrheit + mDNS-Erkennung zufälliger hoher Ports + synchrone Aktualisierung der Statuszeile; Selbsttest unterscheidet ausdrücklich zwischen „Loopback verbunden" und „Ausführungskanal erfordert weiterhin Expertenmodus"; `pytest` 265 passed |
| **v0.25.10** | **Achte Geräterunde: Huawei Kirin 990 / Android 12 + 8-Gen-2-ADB-Loopback** | `installAdbClient` hing auf dem Standard `cdn.alpinelinux.org` innerhalb von proot → vorübergehend USTC-Spiegel und Wiederherstellung der Originalquelle, `apk update`-Fehler sichtbar gemacht; bei Timeout Prozessbaum rekursiv beenden, damit kein verwaistes `apk` `/lib/apk/db/lock` hält; App-Selbstinstallation des adb-Clients auf sauberem rootfs bestanden; `pytest` 265 passed |

---

## 6. Häufige Fragen (identische Quelle wie die App-Einstellungen)

Unten in den Einstellungen stehen die vollständigen Q1–Q25 (`Guide.kt`), hier die häufigsten Antworten:

- **Warum integrierte Regeln entfernen**: Früher wurde „算了吧" („vergiss es") für eine Rechnung gehalten und „wie ist die Batterietechnologie?" für eine Akkuabfrage, mit integrierten Geschichtenbibliotheken als Antwortquelle; jetzt liefert die Software nur Werkzeugkatalog, JSON/GBNF-Vertrag und Sicherheits-Gateway — Stärke oder Schwäche liegt vollständig beim Modell.
- **Modell ruft falsche Werkzeuge auf / beendet vorzeitig / halluziniert**: eine Modellgrenze, die keine Regel beheben kann; für Einzelschritt-Bildschirmlesen das lokale 1,7B, für komplexe Berechtigungen und mehrfeldige Checklisten das PC-`qwen3:8B`; Schreibvorgänge werden weiterhin einzeln bestätigt.
- **Ollama hängt / leere Antworten / fehlerhaftes JSON**: `OLLAMA_CONTEXT_LENGTH=8192` setzen (32K hängt, 2048 schneidet den vollständigen Werkzeugkatalog-Prompt ab); „Ollama Native API" aktivieren; keine `/v1`-Endung in der Adresse.
- **Warum geht die NPU nicht**: ORT+NNAPI lagert 0 dynamische-KV-Knoten aus, Hexagon-HTP0-ABI passt nicht, Nutzen gering → zurückgestellt; Hauptlinie ist nur GPU/CPU.
- **Barrierefreiheit wird ständig beendet**: Die ROM-Keep-alive-Schritte im Kanal-Panel befolgen (Akku uneingeschränkt + Autostart + in „Zuletzt verwendete Apps" sperren); nach Überschreiben/Upgrade ist erneut zu autorisieren, und `uiautomator dump` löst die Barrierefreiheit zeitweise ab.
- **Unterschied Root / Shizuku / ADB**: Barrierefreiheit ist Standard und root-frei; Shizuku bietet ADB-Niveau-Autorisierung ohne Root; Root hat die meisten Fähigkeiten und das höchste Risiko; der Expertenmodus greift nur nach ausdrücklicher Aktivierung.
- **Grenzen der Datei-Werkzeuge**: `list_dir`/`read_file`/`find_file`/`write_file`/`copy_file` sind in `filesDir` verwurzelt, Schreiben/Kopieren einzeln bestätigt; `/sdcard/Download/...` nur im Expertenmodus schreibgeschützt, `..` und absolute Pfade abgelehnt; chinesische Dateinamen und Suchbegriffe werden unterstützt.
- **Schrittgrenze und Befehlsverkettung**: höchstens 6 Schritte pro Anweisung (5 Aktionen + 1 done), lange Checklisten aufteilen; `run_shell` verbietet `..`-Ausbruch und `&&`/`;`-Verkettung, Befehle einzeln aufrufen.
- **Netzwerkgrenzen (SSRF-Schutz + Internetberechtigung)**: `fetch_url` und http/https-Downloads von `install_apk` erreichen nur das öffentliche Internet, lehnen Localhost/Private/Reserviert-Adressen sowie Weiterleitungen in private Netze ab und verbieten Zugangsdaten in URLs; `web_search` und `weather` nutzen ebenfalls feste öffentliche Domains. Bei ausgeschalteter „Modell-Internetzugabe" lehnt das Gateway `web_search` / `fetch_url` / `weather` und `install_apk`-Downloadlinks ab (lokale APK-Pfade bleiben unberührt).
- **Dateilesen und Taint-Isolierung**: `read_file` auf 2 MB begrenzt mit Streaming-Vorschau der ersten 6000 Zeichen und Binärablehnung; `run_shell`-Ausgabe gestreamt und begrenzt (erste 64 KB / 4000 Zeichen); überschreibende Anweisungen in UI / Benachrichtigungen / Webseiten / Dateien / `run_shell`-Ausgabe isolieren nachfolgende Schreib- oder Gefahrenaktionen, Nutzerinput selbst wird nicht fälschlich markiert.
- **Keine Benachrichtigungen lesbar**: nach einem Upgrade den Barrierefreiheits-Dienst einmal aus- und einschalten, um `typeNotificationStateChanged` zu aktualisieren; die letzten 30 Benachrichtigungen liegen im privaten App-Verzeichnis im Cache (inkl. Large-Text-Inhalt).
- **Warum Dimensity 9500s / Mali standardmäßig CPU**: Auf MT8799/Mali-G925 maß vollständiges Vulkan-Offload 1,0 Tok/s bei 3,02 GB PSS, CPU 8,1 Tok/s bei 1,87 GB; Automatisch wählt CPU, manuell lässt sich Vulkan ausprobieren oder ein externes PC-Modell anbinden.
- **„ADB zuerst" angezeigt, aber kein Root**: Der Kanal-Selbsttest nennt den „tatsächlich aktiven Kanal"; ist ADB nicht verfügbar, wird automatisch auf Barrierefreiheit herabgestuft, nie ADB vorgetäuscht.
- **Darstellung und Zurücksetzen**: Dark Mode / Pur-Modus / Geteiltbildschirm / Linux-Konsole unter „Anzeige & Aussehen"; „Gesprächsverlauf löschen" und „Audit-Log anzeigen" im Engineering-Modus.

---

## 7. Build und Tests

```bash
# Self-signed Release-APK mit einem Befehl (AGP 8.5.2 + Gradle 8.7 + JDK 21 + SDK 35; JDK 25 inkompatibel)
bash android/build-release.sh
# Native Bibliotheken neu bauen (Standard GGML_VULKAN=ON; OpenCL-Alternative: HCLAW_OPENCL=ON bash android/build-native.sh arm64-v8a)
bash android/build-native.sh
# Tests des Python-Spiegels
python -m pytest -q
# PC-CLI ausprobieren
python -m hclaw.cli version && python -m hclaw.cli probe && python -m hclaw.cli demo
```

- Einzige Quelle der Versionsnummer: `AppMeta.VERSION`, `android/app/build.gradle.kts`, `pyproject.toml`, `hclaw/__init__.py` (alle `0.25.10`, `versionCode=54`).
- Test-Signaturzertifikat `.tools/hclaw-test.jks` (RSA 2048, **nur für Tests**):
  SHA256 `AA:9D:E2:55:76:65:56:D4:84:D1:BE:05:6E:C1:77:BD:DC:11:D6:2B:53:0A:9C:08:47:41:2C:63:A9:C4:CF:BE`
- Unter chinesischen Pfaden meldet clang beim Linken `unspecified system_category error`: das Build-Skript kompiliert über ein ASCII-Junction unter `C:/hclaw-build`.
- **Das öffentliche Repository enthält `.tools/` nicht** (lokale Toolchain und Test-Signaturzertifikat sind per `.gitignore` ausgeschlossen): Externe Builds benötigen JDK 21, Gradle 8.7, Android SDK 35 / NDK und ein eigenes Signaturzertifikat, alternativ das APK von der Releases-Seite.
- `.tools/` enthält nur das für Build und Geräte-Regression nötige Toolchain (`gradle-8.7`, `jdk-21.0.2`, `sdk` platform-tools/build-tools 35.0.0/platforms/android-35, `ndk`, `cmake`, `gradle-home`, `llama-src2`, `hclaw-test.jks`, `signing.properties`, Regressionsskripte); historische Downloads, Testmodelle, Debug-Screenshots/XML/Logs, SDK-Emulator und System-Images wurden bereinigt — für erneute Emulatorläufe ist ein Neudownload nötig.
- Nach einem Überschreiben der Installation kann die Barrierefreiheits-Autorisierung zurückgesetzt werden; erneut ausführen:
  ```bash
  adb shell settings put secure enabled_accessibility_services com.hydrogenclaw.app/.HclawAccessibilityService
  adb shell settings put secure accessibility_enabled 1
  ```

---

## 8. Dokumentindex

| Datei | Zweck |
|---|---|
| `README.md` / `README.en.md` / `README.de.md` | Chinesisch / Englisch / Deutsch: aktuelle Fähigkeiten, gemessene Kanalmatrix je Implementierung, Berechtigungsliste, kompakte Fallstricke, Schnellstart, Build |
| `LICENSE` | Apache-2.0 Open-Source-Lizenz (mit ausdrücklicher Patentgewährung) |
| `DISCLAIMER.md` | Chinesisch / Englisch / Deutsch: Haftungsausschluss, Nutzungsrisiken, rechtmäßiger Rahmen, keine Gewährleistung |
| `SECURITY.md` | Chinesisch / Englisch / Deutsch: Sicherheitsrichtlinie, unterstützte Versionen, Sicherheitsmodell, bekannte Grenzen, Meldung von Schwachstellen |
| `docs/CHANGELOG.md` | Vollständige Versionshistorie v0.0.1 → v0.25.10 |
| `docs/evidence/*.log`, `docs/img-*.png` | Rohe Protokolle von physischen Geräten und UI-Screenshots (keine parallelen Prosa-Dokumente) |
| „Häufige Fragen" unten in den App-Einstellungen | Q1–Q25 für Gerätenutzer, identische Quelle wie `Guide.kt` |
