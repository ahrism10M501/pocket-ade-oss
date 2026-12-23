# Pocket ADE

Android 휴대폰에서 내 Linux 개발 PC의 프로젝트·AI 대화·코드·터미널을 사용하는 개인용 앱.
Orca ADE의 프로젝트/작업 중심 흐름을 참고한 독립 구현입니다.

현재 버전은 **0.7.3**입니다. 생각 휠이 작아지고 글이 잘리지 않으며, 스트리밍 중 글이 떨리지 않고, 항목이 많은 작업 스레드도 열립니다([변경 안내](docs/UPDATE_0_7_3.md)).

0.7.2에서는 대화 목록에 모두 읽음 버튼과 마지막 대화 시각이 생겼고, Claude 대화가 백그라운드 작업 중에 끊기지 않습니다([변경 안내](docs/UPDATE_0_7_2.md)).

0.7.1에서는 긴 대화가 빨리 열리고, 대화 글이 위아래 막대 뒤로 비치던 문제를 고쳤습니다([변경 안내](docs/UPDATE_0_7_1.md)).

0.7.0에서는 같은 화면을 Windows·macOS·Linux 컴퓨터 앱으로도 쓸 수 있게 했고, 태블릿·Samsung DeX의 넓은 화면과 물리 키보드·마우스, 대화 그룹, 알림 목록, 생각 바퀴의 토큰 표시, Zed·터미널 등 PC에서 직접 돌린 작업의 표시를 넣었습니다([변경 안내](docs/UPDATE_0_7_0.md)).

0.7.0에 함께 들어간 0.6.8에서는 코드를 정리하고 보안 문제를 고쳤습니다. 앱 업데이트는 이제 소유자가 직접 서명한 APK만 받고, PC 주소 링크는 새 포트마다 확인한 뒤 엽니다([변경 안내](docs/UPDATE_0_6_8.md)).

0.6.7에서는 채팅의 `http://localhost:3000` 같은 PC 주소 링크를 누르면 SSH 터널을 열고 휴대폰 브라우저에서 열게 했습니다. 기존 연결 키는 PC에서 `python3 server/pocket_ade.py tunnels`를 한 번 실행해야 합니다([변경 안내](docs/UPDATE_0_6_7.md)).

0.6.6에서는 작업 완료·질문 알림, 홈에서 돌아올 때 화면 유지, 한 줄 프로필 요약을 넣었습니다([변경 안내](docs/UPDATE_0_6_6.md)). 0.6.5에서는 생각 캐러셀을 긴 작업에만 표시하도록 바꿨고([변경 안내](docs/UPDATE_0_6_5.md)), 0.6.4에서는 채팅의 PC 파일 링크를 이미지·영상·PDF 뷰어 또는 코드 화면의 파일 위치로 연결했습니다([변경 안내](docs/UPDATE_0_6_4.md)). 0.6.3의 [생각 링 개선](docs/UPDATE_0_6_3.md), 0.6.2의 [프로필 패널](docs/UPDATE_0_6_2.md), 0.6.1의 [설치 경로 수정](docs/UPDATE_0_6_1.md)도 포함합니다.

0.6.0에서는 계정 프로필·구독 사용량과 채팅 안의 생각 링, 읽지 않은 완료 표시, 컨텍스트 사용량·새 세션 이어가기를 통합했습니다([docs/UPDATE_0_6.md](docs/UPDATE_0_6.md)). 상세 동작은 [계정과 프로필](docs/UPDATE_0_5.md), [생각 링과 세션 이어가기](docs/UPDATE_0_4_1.md)를 참고하세요.

## 연결 구조

```text
Android 앱 ── SSH / Tailscale ── 강제 명령 bridge ── Unix socket ── PC daemon
                                                              ├─ Claude / Codex / Antigravity ACP
                                                              ├─ 프로젝트 파일 / Git
                                                              └─ 유지되는 PTY 터미널
```

- PC 서비스에는 TCP 포트를 열지 않습니다. 기존 OpenSSH만 사용합니다.
- 휴대폰의 연결 종료·화면 잠금·앱 종료는 PC의 AI 작업과 터미널을 종료하지 않습니다.
- PC 서비스 프로세스 종료나 PC 재부팅 시 실행 중인 작업은 멈춥니다. 저장된 AI 대화는 다시 불러올 수 있습니다.
- Zed에서 **Pocket 공유 에이전트**로 연 대화는 폰과 같은 PC 런타임을 사용합니다. 일반 에이전트로 열어 둔 대화는 Pocket 에이전트에서 다시 열어 연결합니다. 폰에서 만든 대화는 Zed의 **Import Threads**로 가져와야 Zed 목록에 나타납니다([docs/UPDATE_0_3_1.md](docs/UPDATE_0_3_1.md)). Zed의 저장하지 않은 편집 버퍼는 자동으로 덮어쓰지 않습니다.

## 설치

1. PC에서 연결 파일을 만듭니다(아래 **PC 준비**).
2. APK를 빌드하고 직접 만든 릴리스 키로 서명해 휴대폰에 설치합니다(아래 **빌드와 검증**).
3. 휴대폰과 PC에서 Tailscale을 켭니다.
4. PC의 `~/.local/share/pocket-ade/phone-pairing.json`을 휴대폰에 옮깁니다.
5. 앱에서 **PC 연결 파일 가져오기**를 누르고 파일을 선택합니다. 사이드바에서 대화를 열거나, 폴더와 모델을 골라 새 대화를 시작합니다.

그다음부터는 앱 상단의 **업데이트**가 PC 서비스와 앱을 한 번에 갱신합니다. PC의 `artifacts/`에 같은 키로 서명한 새 APK가 있으면 업데이트를 알립니다.

연결 파일에는 **앱 전용 SSH 개인 키**가 있습니다. 공개 폴더나 Git에 넣지 마세요. 앱은 이를 Android Keystore로 암호화해서 보관합니다. 가져온 뒤 다운로드 폴더의 연결 파일 사본은 삭제하면 됩니다.

Tailscale SSH 기능이 아닌 일반 OpenSSH를 Tailscale 네트워크 위에서 사용합니다.

## PC 준비 / 연결 파일 다시 만들기

요구 사항: Python 3.11+, OpenSSH 서버, Git, Zed에 설치된 Claude, Codex 또는 Antigravity 외부 에이전트.

```sh
python3 server/pocket_ade.py pair --host <PC의-Tailscale-IP> --root "$HOME/workspace"
```

- `--root`를 여러 번 지정해 사용할 폴더를 정할 수 있습니다.
- 앱 전용 키는 `~/.ssh/authorized_keys`에 `restrict,command="… bridge"`로 등록됩니다.
- 이 키로 SSH에 접속하면 지정한 bridge만 실행됩니다. 별도의 SSH 셸이나 포트포워딩은 허용하지 않습니다.
- 첫 연결 시 daemon이 자동으로 시작됩니다. 별도의 systemd 설치가 필요 없습니다.
- daemon의 설정·로그·기록은 `~/.local/share/pocket-ade/` 안에 저장됩니다.
- 서비스가 실행 중일 때 허용 폴더를 바꿨다면 daemon을 종료한 다음 다시 연결해야 적용됩니다.

PC 서비스 업데이트: 앱의 **업데이트** 버튼이 아래 명령을 대신 실행합니다. PC에서 직접 적용하려면:

```sh
python3 server/pocket_ade.py upgrade
```

Zed 설정에 `Pocket · …` 항목이 있으면 `upgrade`가 `setup-zed`도 함께 처리합니다. 처음 Zed에 등록할 때만 `setup-zed`를 실행합니다.

새 버전을 배포할 때는 `server/common.py`의 `VERSION`과 앱의 versionName·versionCode를 올리고 `./gradlew :app:assembleRelease`로 빌드합니다. 그런 다음 소유자가 터미널에서 `scripts/sign-release.sh`를 실행해 릴리스 키로 서명합니다. 스크립트가 `artifacts/pocket-ade-<버전>.apk`와 `.sha256`을 만들고, 앱은 둘을 실행 중인 버전과 비교해 업데이트 알림을 띄웁니다. 키 비밀번호는 입력받을 뿐 저장하지 않습니다. 에이전트에게 알려 주지 마세요. 키와 계보 파일(`~/.config/pocket-ade/release.p12`, `release.lineage`)은 백업해 둡니다.

`upgrade`는 AI 작업/승인 또는 셸의 자식 명령이 실행 중이면 적용하지 않습니다. 유휴 셸은 경로·이름·ID·출력 기록을 보존해 새 프로세스로 재생성합니다. 셸의 메모리 안에 있던 변수나 활성화한 환경까지 복구하는 기능은 아닙니다. 전송 연결은 다시 맺습니다.

PC 서비스를 완전히 종료하려면:

```sh
python3 server/pocket_ade.py stop
```

실행 중인 AI와 터미널도 종료됩니다. 휴대폰 연결만 끊으려면 앱의 연결 메뉴를 사용하세요.

키 해제:

```sh
python3 server/pocket_ade.py revoke
```

이 명령은 해당 키만 `authorized_keys`에서 제거합니다. 기존 SSH 연결은 앱에서도 끊어 주세요.

## 컴퓨터에서 사용 (Windows · macOS · Linux)

노트북 같은 다른 컴퓨터에서도 같은 화면으로 이 PC의 대화·코드·터미널을 씁니다. 휴대폰과 똑같이 Tailscale 위의 SSH로 연결하고, PC 서비스는 휴대폰과 컴퓨터를 동시에 받습니다.

1. 컴퓨터용 키를 따로 만듭니다. 휴대폰 키는 그대로 둡니다.
   ```sh
   python3 server/pocket_ade.py pair --device laptop --host <PC의-Tailscale-IP>
   ```
   `~/.local/share/pocket-ade/laptop-pairing.json`이 생깁니다. 노트북으로 옮겨 앱의 **PC 연결 파일 가져오기**에서 고르고, 옮길 때 쓴 사본은 지웁니다.
2. 앱을 만듭니다. 둘 중 하나를 고릅니다.
   - 모든 OS에서 도는 JAR 하나(Java 17 이상 필요): `./gradlew :app:packageUberJarForCurrentOS -PallOs` → `app/build/compose/jars/`. 실행은 `java -jar <파일>.jar`.
   - Java가 들어 있는 설치 파일: 그 OS에서 `./gradlew :app:packageDeb`(Linux), `packageMsi`(Windows), `packageDmg`(macOS).
3. 노트북에서도 Tailscale을 켭니다.

- 연결 파일의 SSH 키는 설정 폴더의 `settings.json`에 이 사용자만 읽을 수 있게 둡니다(Linux `~/.config/pocket-ade`, macOS `~/Library/Application Support/Pocket ADE`, Windows `%APPDATA%\Pocket ADE`). 휴대폰처럼 하드웨어 키로 암호화하지는 않습니다. 노트북의 디스크 암호화와 사용자 계정이 이 키를 지킵니다.
- 노트북만 해제하려면 PC에서 `python3 server/pocket_ade.py revoke --device laptop`.
- 창이 넓으면 대화 목록·대화·도구를 한 화면에 놓습니다(아래 넓은 화면 참고). Enter로 보내고 Shift+Enter로 줄을 바꿉니다. 코드는 Ctrl+S(macOS는 Cmd+S)로 저장합니다. 터미널은 JediTerm으로 그리고 Ctrl+Shift+C/V(macOS는 Cmd+C/V)로 복사·붙여넣기합니다. Esc는 도구 화면에서 뒤로 갑니다. 터미널 안의 Esc는 셸이 받습니다.
- 알림은 Linux에서는 데스크톱 알림(`notify-send`), Windows·macOS에서는 트레이 알림으로 옵니다. 창을 떠나 있으면 지금 연 대화의 결과도 알립니다.
- 사진은 창 안에서 보고 휠로 확대합니다. PDF와 영상은 컴퓨터의 기본 앱으로 엽니다.
- 컴퓨터 앱 자체는 원터치 업데이트를 받지 않습니다. 새 버전은 다시 만들어 설치합니다. PC 서비스 업데이트는 컴퓨터 앱에서도 됩니다.

## 화면

- **대화**: 왼쪽 가장자리 스와이프/메뉴로 여는 통합 사이드바. 폴더·에이전트에 관계없이 대화를 찾고, 실제 모델과 추론 강도를 선택합니다. 대화마다 응답 필요·작업 중·완료·오류를 표시하고 이 순서로 위에 올립니다. Zed의 기본 에이전트, 터미널의 Claude Code·Codex CLI, Codex 앱처럼 Pocket 밖에서 PC가 돌리는 Claude·Codex 작업도 "Zed에서 작업 중"처럼 표시하고, 끝나면 완료로 표시해 알립니다. 그런 대화는 그 프로그램에서 작업이 끝난 뒤에 열 수 있습니다. 완료·오류는 대화를 열면 사라지고, 다른 대화에 응답 필요나 새 결과가 있으면 메뉴 버튼에 점이 뜹니다. 검색·명령·생각 기록은 요청별 작업 스레드에서 확인합니다.
- **코드**: 폴더 탐색, UTF-8 파일 편집, 문법 강조, PC 저장, 선택한 코드 대화에 첨부. 저장 전 PC 변경을 확인합니다. 미저장 초안은 기기에 암호화해 보관합니다.
- **변경**: 파일별 간결한 목록과 선택한 파일의 diff/새 파일 미리보기.
- **스킬 · 하네스**: 전역과 프로젝트의 스킬, Claude 플러그인, 지침 파일·MCP·훅·서브에이전트. 에이전트별로 켜고 끄고, 프로젝트에 필요한 스킬은 `.pocket/harness.toml`로 관리합니다. PC에서는 `python3 server/pocket_ade.py harness …`.
- **터미널**: 여러 xterm.js 기반 PTY, 셸 전환·이름 변경·종료, ANSI 색상·커서·키 입력, Ctrl-C/Tab/방향키, 재접속. 활성 화면 하나만 렌더링합니다.
- **넓은 화면 · Samsung DeX · 컴퓨터**: 창 폭이 840dp 이상이면(태블릿, DeX 창) 코드·변경·터미널을 대화 옆에 열고, 사이의 줄을 끌어 폭을 나눕니다. 1200dp 이상이면 대화 목록도 왼쪽에 고정되고 메뉴 버튼으로 접습니다. 넓은 화면에서는 대화를 바꿔도 열어 둔 터미널이 남습니다. 물리 키보드에서는 Enter로 보내고 Shift+Enter로 줄을 바꿉니다(`/` 명령 제안이 떠 있으면 첫 제안을 고릅니다). 코드 편집은 Ctrl+S로 저장하고, 터미널은 Ctrl+Shift+C/V로 복사·붙여넣기하며 보조 키 줄을 숨깁니다. 마우스 오른쪽 클릭은 길게 누르기와 같습니다. 휴대폰 화면과 DeX를 오갈 때 앱 프로세스를 유지하도록 Samsung 설정을 넣었습니다.
- **알림**: 대화가 끝나거나(완료·중단·오류) 에이전트가 질문·실행 승인을 기다리면 Android 알림을 보냅니다. 지금 화면에 띄워 둔 대화는 알리지 않고, 알림을 누르면 그 대화가 열립니다. Pocket 밖에서 돌린 작업의 알림은 "PC에서 하는 작업" 채널로 따로 오므로, PC 앞에 있을 때는 이 채널만 끌 수 있습니다. 작업이 도는 동안에는 조용한 "에이전트 작업 중" 알림이 PC 연결을 유지해 화면이 꺼져도 결과가 도착합니다. 앱을 최근 앱 목록에서 지우면 연결과 함께 멈춥니다. 알림 권한은 첫 메시지를 보낼 때 한 번 묻고, 채널별 소리·팝업은 시스템 설정에서 바꿉니다. 앱 상단의 안내·오류 띠는 읽을 시간이 지나면 스스로 사라집니다. 상단의 종 아이콘은 알림 목록입니다. 완료·중단·오류(시각, 프로젝트 이름과 위치, 답의 첫 문장), 질문·승인 요청, 새 버전과 적용된 업데이트, 끊긴 연결이 이 폰에 최근 200개까지 남고, 누르면 그 대화가 열립니다. 저절로 사라진 업데이트 띠 대신 여기서 업데이트를 시작할 수 있습니다. PC에 연결되어 있던 동안 받은 것만 기록됩니다.

## 빌드와 검증

JDK 17+와 Android SDK 35가 필요합니다. `local.properties`의 `sdk.dir` 또는 `ANDROID_HOME`을 설정합니다.

```sh
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease :app:lintRelease
python3 -m unittest discover -s server/tests -v
```

코드는 한 모듈의 세 소스 묶음으로 나뉩니다. 화면·모델·SSH는 `app/src/commonMain`, Android 전용(알림 서비스, WebView 터미널, PDF·영상 뷰어, APK 설치)은 `androidMain`, 컴퓨터 전용(창, JediTerm 터미널, 파일 대화상자)은 `desktopMain`에 둡니다. 컴퓨터 앱은 `./gradlew :app:run`으로 띄우고 `./gradlew :app:compileKotlinDesktop`으로 확인합니다.

배포 빌드: `app/build/outputs/apk/release/app-release-unsigned.apk`. 코드와 리소스를 축소하고 서명은 하지 않습니다. `scripts/sign-release.sh`로 서명합니다. 0.6.8부터 폰의 앱은 릴리스 키를 따르므로 debug 빌드를 그 위에 덮어 설치할 수 없습니다. 개발 APK는 `app/build/outputs/apk/debug/app-debug.apk`입니다.

서버는 Python 표준 라이브러리만 사용합니다. Zed가 설치한 ACP 실행 파일과 CLI 인증을 재사용합니다. API 모델의 키는 PC의 비공개 상태 폴더에 저장하며 앱에는 다시 반환하지 않습니다. Zed의 `agent_servers.<agent>-acp.env`도 PC에서 적용합니다.

직접 설치한 다른 ACP 실행 파일은 환경 변수 `POCKET_ADE_AGENT_CLAUDE` 또는 `POCKET_ADE_AGENT_CODEX`로 지정할 수 있습니다. 공통 ACP 연결 기능을 전제로 하며, 임의의 에이전트 호환성을 보장하지는 않습니다.

## 현재 범위

- 내장 Zed Agent 대화, Inline Assistant, LSP, 디버거, 자동완성은 아직 연결하지 않았습니다.
- 공유 대화는 한 턴이 끝난 뒤 다른 쪽에서 이어서 지시합니다. 서버가 같은 세션의 동시 실행을 막습니다. Zed에서도 `Pocket · Codex`, `Pocket · Claude`, `Pocket · Antigravity` 중 해당 공유 에이전트로 대화를 열어야 합니다.
- 데스크톱에서 임의로 열었던 터미널을 가져오지는 않습니다. 앱이 만든 터미널을 PC 서비스가 유지합니다.
- Git diff 확인까지 제공하며 파일 되돌리기·커밋·워크트리 생성은 후속 작업입니다.
- 초기 버전은 한 대의 PC와 한 명의 사용자를 대상으로 합니다. Android 앱을 삭제하면 기기의 연결 정보와 초안도 삭제됩니다.
- SSH 경로의 파일 범위 검사는 모바일 API에 적용됩니다. AI와 터미널은 로그인한 PC 사용자의 권한으로 실행되며 OS 샌드박스가 아닙니다.

설계와 후속 작업은 [docs/PLAN.md](docs/PLAN.md), 의존성은 [THIRD_PARTY.md](THIRD_PARTY.md)를 참고하세요.

## 라이선스

[MIT](LICENSE). 포함된 외부 구성 요소의 라이선스는 [THIRD_PARTY.md](THIRD_PARTY.md)를 참고하세요.
