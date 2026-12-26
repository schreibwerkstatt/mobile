---
description: Version bumpen, builden, committen, taggen, pushen + signiertes GitHub-Release mit APK anlegen
---

Führe den kompletten Release-Workflow für schreibwerkstatt-mobile aus. Dieser Command ist die **gezielte Freigabe** des Users — wenn er aufgerufen wird, den ganzen Ablauf ohne weitere Rückfrage durchziehen. Ausnahmen: grössere Befunde aus dem Review (Schritt 2) und ein Build, der sich nicht fixen lässt.

Optionales Argument `$ARGUMENTS` = gewünschte Bump-Höhe (`patch` | `minor` | `major`). Wenn leer: Höhe aus den uncommitteten/seit dem letzten Tag liegenden Änderungen ableiten — neue nutzersichtbare Features → `minor`, sonst `patch`, im Zweifel `patch`.

Schritte:

1. **Stand prüfen:** `git status` + `git diff --stat` ansehen, damit der Commit-Message-Text die Änderungen korrekt beschreibt. Aktuelle Version aus [version.properties](version.properties) lesen.
2. **Kritisches Review durch einen Prüf-Agenten:** Vor dem Bump einen frischen Agenten starten (`Agent`, `subagent_type: general-purpose`, kein `fork`, ohne `isolation: "worktree"`, sonst sieht er die uncommitteten Änderungen nicht) und sein Ergebnis abwarten. **Why:** Er soll den Stand unvoreingenommen lesen, nicht mit den Annahmen der Session, die ihn geschrieben hat.
   - **Auftrag an den Agenten:** alles prüfen, was mit diesem Release rausgeht: `git diff $(git describe --tags --abbrev=0)` (Commits seit dem letzten Tag plus Worktree) **und** die ungetrackten Dateien aus `git status --short`. Nur lesen, nichts ändern, kein Gradle. Suchen nach: Fehlern und Datenverlust-Risiken, Verstössen gegen die Harten Regeln in [CLAUDE.md](CLAUDE.md), fehlenden Room-Migrationen, fehlenden Tests zu Änderungen unter `data/`, hartcodierten Strings, Doku, die nicht mehr zum Code passt, sowie Geheimnissen oder Dateien, die nicht ins öffentliche Repo gehören (Schritt 5 macht `git add -A`). Je Befund: Datei:Zeile, konkretes Fehlerszenario, Vorschlag, Einstufung klein/gross. Keine Geschmacksfragen; «keine Befunde» ist ein gültiges Ergebnis.
   - **Befunde selbst nachprüfen:** Jeden am Code verifizieren, bevor etwas geändert wird. Was nicht stimmt, verwerfen und in der Zusammenfassung kurz nennen. Die Einstufung des Agenten ist nur ein Vorschlag.
   - **Kleine Befunde sofort umsetzen**, ohne Rückfrage: eindeutige Lösung, lokal begrenzt, keine Änderung an gewolltem Verhalten, Datenmodell oder Server-Vertrag.
   - **Grössere Befunde: anhalten und fragen** per `AskUserQuestion`: mehrere vertretbare Lösungen, geändertes Verhalten, Schema/Migration, Sync-, Save- oder Auth-Logik, Server-Vertrag oder grösserer Umbau. Je Befund eine Frage, die für sich allein verständlich ist (Problem, Folge für den Nutzer), mit 2–4 konkreten Optionen samt Konsequenz, die empfohlene zuerst, und wo vertretbar «So releasen, später beheben». Höchstens 4 Fragen pro Aufruf, bei mehr Befunden weitere Aufrufe. Erst nach den Antworten umsetzen und weitermachen. Lässt sich nicht fragen (nicht-interaktive Session), hier stoppen und die Befunde melden, nicht releasen.
   - **Server-Änderungen** nie selbst vornehmen, sondern als Prompt-Vorschlag liefern (siehe CLAUDE.md „Server-API gehört dem Mutterprojekt").
   - Wurde ein grösserer Befund umgesetzt, prüft derselbe Agent (`SendMessage`) einmal nur diese Korrekturen nach. Danach geht es weiter; Build und Tests laufen in Schritt 4 über den korrigierten Stand.
3. **Bumpen:** In [version.properties](version.properties) `versionName` nach SemVer anheben (Höhe s.o.) **und** `versionCode` um genau 1 erhöhen. Beide Felder gemeinsam. Nie in `build.gradle.kts` hartcodieren.
4. **Build + Tests verifizieren:** `./gradlew assembleDebug testGithubDebugUnitTest lint` muss BUILD SUCCESSFUL liefern — dieselben Checks wie der CI-Job `build`. Bei Fehler: stoppen und fixen, nicht weitermachen. **Why:** Nach Schritt 8 ist das APK auf GitHub und der `UpdateChecker` der Clients zieht es sofort; die CI meldet erst danach. Der Stop-Hook greift hier nicht (läuft erst am Turn-Ende und nur bei geänderten `.kt`-Dateien).
5. **Committen:** Alle Änderungen `git add -A`, Commit mit aussagekräftiger Message (Features in Stichpunkten + `Release <versionName> (versionCode <n>)`). Co-Authored-By-Trailer wie üblich.
6. **Taggen + pushen:** `git tag v<versionName>`, dann `git push origin main` **und** `git push origin v<versionName>`.
7. **Signierten Release-APK bauen:** `./gradlew assembleGithubRelease` (nutzt `keystore.properties`, ~2.5 MB minifiziert). Ergebnis: `app/build/outputs/apk/github/release/app-github-release.apk`. **Zwingend der `github`-Flavor** — nur der hat das In-App-Update; der `play`-Flavor geht nie auf GitHub (siehe CLAUDE.md „Vertriebskanäle").
8. **GitHub-Release anlegen:** APK in den Scratchpad als `schreibwerkstatt-mobile-v<versionName>.apk` kopieren, dann
   `gh release create v<versionName> --title "v<versionName>" --notes "<Release-Notes aus den Änderungen>" <pfad-zur-umbenannten-apk>`.

**Warum der signierte Release-APK (nicht Debug):** Der `UpdateChecker` liest `releases/latest`, nimmt das erste `.apk`-Asset und vergleicht den Tag (`v` gestrippt) per SemVer gegen die laufende App. Das Update lässt sich nur über eine APK installieren, die mit demselben Keystore wie die installierte App signiert ist.

Am Ende: knappe Zusammenfassung mit der neuen Version, Commit-Hash und Release-URL, dazu das Review-Ergebnis: was behoben, was verworfen und was bewusst offen gelassen wurde.
