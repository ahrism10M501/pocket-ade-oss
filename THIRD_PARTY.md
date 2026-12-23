# References and third-party components

Pocket ADE is an independent implementation. Orca ADE source code is not included.

- Workflow reference: [Orca ADE](https://github.com/camillanapoles/OrcaADE), MIT.
- Android: Jetpack Compose / AndroidX, Apache-2.0.
- Desktop and shared UI: [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform) with Skiko, and the JetBrains lifecycle libraries, Apache-2.0.
- Desktop terminal: [JediTerm](https://github.com/JetBrains/jediterm), dual-licensed LGPLv3 / Apache-2.0, used under Apache-2.0. Desktop JSON: [org.json](https://github.com/stleary/JSON-java), public domain.
- Kotlin / kotlinx.coroutines, Apache-2.0.
- SSHJ, Apache-2.0; EdDSA-Java, CC0; Bouncy Castle, MIT; SLF4J, MIT.
- Bundled terminal: [xterm.js 5.5.0](https://github.com/xtermjs/xterm.js), MIT, and addon-fit 0.10.0, MIT. Their license texts are included beside the bundled assets.
- Zed-installed [Claude ACP](https://github.com/zed-industries/claude-agent-acp) and [Codex ACP](https://github.com/zed-industries/codex-acp) run as external programs on the user's PC and are not bundled in the APK.
- Antigravity ACP is the Google-provided program already installed through Zed's ACP registry. It also runs on the PC and is not bundled in the APK.
- Agent logo vectors are derived from the local Zed ACP registry's `claude-acp.svg`, `codex-acp.svg`, and `antigravity-acp.svg`. The brand marks belong to their respective providers. Other small UI vectors are implemented directly in this repository.
- The Zed integration follows ACP's session/update interface, including protocol message IDs. Zed's handling was checked against its [ACP thread source](https://github.com/zed-industries/zed/blob/main/crates/acp_thread/src/acp_thread.rs).

Terminal assets were obtained from the corresponding published npm tarballs. Gradle resolves Android/JVM components from Google Maven and Maven Central.
