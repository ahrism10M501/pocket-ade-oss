# Pocket ADE

Personal Android companion for a Linux development machine, connected over SSH on Tailscale.

- Keep the PC daemon independent of phone connections. A dropped SSH connection must not cancel an agent or terminal.
- Reuse installed ACP agents and their saved sessions. Do not claim a live Zed process is attached when only saved history is loaded.
- Never write secrets, pairing bundles, SSH keys, transcripts, or local machine settings into the repository.
- File operations must resolve symlinks, stay within configured roots, and reject overwriting a changed file.
- Agent permission requests must reach the user; never silently approve them.
- Harness changes write agents' own settings (`skillOverrides`, `[[skills.config]]`) and links. Only remove links Pocket made; never delete a folder someone put in a skills directory, and never send MCP env, headers or args to the phone.
- Verify backend changes with `python3 -m unittest discover -s server/tests -v`; build Android with `./gradlew :app:assembleDebug` and the desktop app with `./gradlew :app:compileKotlinDesktop` (run it with `:app:run`).
- The app is one Kotlin Multiplatform module: screens, model and SSH in `app/src/commonMain`, Android-only code in `androidMain`, desktop-only code in `desktopMain`. Keep `android.*` and AndroidX activity/core imports out of `commonMain`; add an `expect` in `Expect.kt` instead.
- A release is `VERSION` in `server/common.py` plus `artifacts/pocket-ade-<version>.apk` (versionName/versionCode raised). The app compares both and offers its one-tap update. Agents build and verify the unsigned release (`./gradlew :app:assembleRelease`); only the owner signs and publishes it by running `scripts/sign-release.sh`. Never ask for, store or pass the release key's password, never sign an APK into `artifacts/` with any other key, and never add a `signingConfig` to the release build.
- Orca ADE is a workflow reference. Preserve attribution if upstream code is copied. This implementation starts independently.
