# Margin — Project Reference

Updated: 2026-12-05

## Source of truth
- GitHub repository: https://github.com/faisolkabir-sys/margin.gork
- Active review/development branch: https://github.com/faisolkabir-sys/margin.gork/tree/fix/gradle-build-configuration
- Do not treat the older uploaded ZIP as the current source tree. The GitHub repository and active branch are the source of truth for ongoing code changes.
- `main` has not been changed by this review work.

## Original project materials
The following original materials are attached to the ChatGPT project and should be retained as project references:
- **Conversation handoff:** `Readout-from-claude-chat.txt` — Margin v1.0 handoff summary, architecture, file map, decisions, known issues and next steps.
- **Previous source archive:** `margin-native_4_.zip` — earlier uploaded source snapshot. It predates the current GitHub branch; use it as historical/reference material, not as the latest code.

## Current build
- **Latest successful GitHub Actions run:** https://github.com/faisolkabir-sys/margin.gork/actions/runs/47460960683
- Branch: `fix/gradle-build-configuration`
- Commit: `d636db569b1c70b49d9ce839df8e02499720dfc1`
- Workflow: **Build Margin APK**
- Result: **Success** — release APK assembly and artifact upload completed.
- Open the Actions run above and download the `Margin.apk` artifact from its Artifacts section. The workflow did not publish a GitHub Release because this is a feature branch.

## Current review notes
- Gradle/Android build configuration was corrected on the review branch.
- The Store settings scope and DOCX underline marker interpolation errors were corrected.
- The latest successful run confirms that the current branch compiles and packages a release APK.
- A successful build does **not** mean all planned v1.1 features are complete or device-tested. Continue reviewing the outstanding v1.1 work and test on the Amazon Fire HD 10 (2019).
- Do not merge or push this branch to `main` without explicit user approval.

## Target and stack
- App: Margin, package `com.margin.reader`
- Kotlin, classic Android Views (no Compose)
- MuPDF fitz Java 1.28.5 (AGPL)
- Target device: Amazon Fire HD 10 (2019), Fire OS 7 / Android 9 (API 28)
- minSdk 22
- v1.1 build configuration: versionCode 12, versionName `1.1`
