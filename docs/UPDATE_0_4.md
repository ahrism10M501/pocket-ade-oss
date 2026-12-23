# Pocket ADE 0.4.0

## 업데이트

앱 상단의 **업데이트**로 PC 서비스와 앱을 함께 올린다. 0.4.0 앱의 `/` 명령·계정·스킬 화면은 PC 서비스 0.4.0(API 5)이 있어야 쓸 수 있다. 서비스가 이전 버전이면 해당 메뉴를 열 때 업데이트하라고 알려 준다.

```sh
cd ~/workspace/pocket-ade
./gradlew :app:assembleRelease && cp app/build/outputs/apk/release/app-release.apk artifacts/pocket-ade-0.4.0.apk
python3 server/pocket_ade.py upgrade      # 모든 AI 작업이 끝난 뒤, PC의 일반 터미널에서
```

## `/` 명령

입력창에 `/`를 치면 명령 목록이 뜬다. Codex에서는 `$`로 스킬만 따로 찾을 수 있다. 이름을 이어 치면 목록이 좁혀진다.

- **에이전트의 명령**: 에이전트가 세션마다 보내는 목록(ACP `available_commands_update`)을 그대로 보여 준다. Claude는 `/usage`·`/context`·`/compact`·`/model`·`/review`와 설치된 스킬을, Codex는 `/status`·`/review`·`/compact`와 `$스킬`을 보낸다. 0.3.2 PC 서비스는 이 목록을 기록만 하고 앱에 넘기지 않았다.
  - 고르면 입력창에 `/이름 `이 들어간다. 인자가 필요한 명령은 그 자리에 무엇을 쓸지(예: `<model>`)가 같이 보인다. 보내기를 눌러야 실행된다.
  - 스킬에는 `스킬` 표시가 붙는다.
- **Pocket 명령**(`Pocket` 표시)은 폰에서 바로 실행된다. 에이전트에 같은 이름이 있으면 에이전트 쪽이 우선이다.

| 명령 | 동작 |
| --- | --- |
| `/auth` | 계정 화면. 에이전트별 로그인 상태, 로그인, 로그아웃 |
| `/harness` (`/skills`) | 스킬·하네스 관리 화면 |
| `/usage` | Claude는 Claude의 `/usage`(5시간·주간 한도). Codex에는 `/usage`가 없어서 `/status`(사용량·한도)로 보낸다 |
| `/model` | 인자 없이 보내면 모델 선택 창을 연다. `/model opus`처럼 인자가 있으면 에이전트에 보낸다 |
| `/new`, `/clear` | 새 대화. Claude ACP는 `/clear`를 지원하지 않아 Pocket이 처리한다. 지금 대화는 목록에 남는다 |

- 에이전트가 `session/new` 응답 직후에 보내는 목록은 PC 서비스가 세션을 등록하기 전에 도착할 수 있다. 0.4.0은 이런 목록을 잠시 보관했다가 세션에 붙인다.
- 서비스를 다시 시작한 뒤에는 저장된 마지막 목록을 쓴다.
- 고른 명령이 입력창에 들어가면 커서가 끝으로 간다.

## 계정 (`/auth`)

상단 메뉴 **계정** 또는 `/auth`.

- **Claude**: 로그인 상태를 Claude ACP에서 직접 받는다(`auth/status`). 플랜(예: Claude Max)과 계정이 보인다. 로그인 방법은 Claude ACP가 알려 주는 대로 표시한다. **Claude Subscription**은 `claude auth login --claudeai`, **Anthropic Console**은 API 과금 방식이다.
- **Codex**: Codex ACP에는 상태 조회가 없어서 `codex login status` 결과를 보여 준다. 로그인은 **ChatGPT 기기 코드**(`codex login --device-auth`)다. 휴대폰에서 주소를 열고 코드를 입력하면 된다.
- **Antigravity**: 상태를 알 수 없어 "확인 불가"로 보인다.
- **로그인**: 로그인 명령은 PC의 Pocket 터미널에서 실행되고, 앱은 그 터미널을 연다. 주소가 나오면 휴대폰 브라우저로 열고, 받은 코드를 터미널에 붙여 넣는다. 로그인 명령은 셸에 입력된 채로 보이므로 무엇이 실행되는지 그대로 확인할 수 있다.
- **로그아웃**: 확인을 한 번 더 받는다. 이 PC의 해당 에이전트 로그인이 풀리고, Zed와 터미널의 에이전트에도 똑같이 적용된다. 그 에이전트가 작업 중이면 로그아웃하지 않는다.
- API 키 모델은 여기서 다루지 않는다. 계속 모델 선택의 **API 모델**에서 관리한다.

## 스킬 · 하네스

상단 메뉴 **스킬 · 하네스** 또는 `/harness`. **이 프로젝트** 탭과 **전역** 탭이 있다.

### 무엇을 보여 주나

- **스킬**: 이름, 설명(SKILL.md 머리말), 에이전트마다 켬·끔 상태를 칩으로 보여 준다. 여러 에이전트에 깔린 같은 스킬은 한 줄로 합친다. 줄을 누르면 경로(링크면 원본 위치)와 **SKILL.md 보기**가 나온다.
- **Claude 플러그인**: 설명, 버전, 플러그인이 넣는 스킬, 켜고 끄는 스위치.
- **지침 파일**(CLAUDE.md·AGENTS.md·GEMINI.md), **서브에이전트**: 열어서 읽을 수 있다.
- **MCP 서버**: 이름과 연결 방식만 보인다. **훅**: 이벤트별 개수만 보인다. 환경 변수·헤더·인자 같은 비밀은 앱에 보내지 않는다.

에이전트가 읽는 위치는 실제 설치본으로 확인했다(Claude Code 2.1, claude-agent-acp 0.107, Codex 0.166).

| 에이전트 | 전역 | 프로젝트 | 켜고 끄기 |
| --- | --- | --- | --- |
| Claude | `~/.claude/skills` | `.claude/skills` | 설정 `skillOverrides` |
| Codex | `~/.agents/skills`, `~/.codex/skills` | `.agents/skills` | `~/.codex/config.toml`의 `[[skills.config]]` |
| Antigravity | `~/.gemini/config/skills`, `~/.gemini/antigravity/skills` | `.agents/skills` | 목록만 |

### 켜고 끄기

- **Claude**의 상태는 네 가지다. `켬`, `이름만`(설명 없이 목록에만), `직접 호출만`(모델이 스스로 고르지 않고 `/이름`으로만), `끔`이다.
  - 전역은 `~/.claude/settings.json`에 쓴다.
  - 프로젝트는 매니페스트를 거쳐 그 프로젝트의 `.claude/settings.local.json`에 쓴다. Claude가 설정을 키 단위로 합치기 때문에, 전역에서 끈 스킬을 한 프로젝트에서만 다시 켤 수도 있다.
- **Codex**는 켬·끔만 있다. 전역에서 끄면 `~/.codex/config.toml` 끝의 Pocket 구역(`# >>> pocket-ade … >>>`)에 `[[skills.config]] path = … enabled = false`를 쓴다.
  - 구역 밖의 내용은 건드리지 않는다. 쓰기 전에 파일 전체가 TOML로 읽히는지 확인하고, 깨지면 쓰지 않는다.
- **Codex는 전역 스킬을 프로젝트마다 끌 수 없다.** 실제로 시험해 본 결과다.
  - Codex는 스킬 켜고 끄기를 사용자 설정에서만 읽는다. 프로젝트 `.codex/config.toml`의 `skills.config`는 설정에 합쳐지기는 하지만 스킬에는 적용되지 않았다.
  - 링크를 실제 경로로 풀어 같은 스킬로 합치기 때문에, 전역에서 끈 스킬을 프로젝트에 링크해도 함께 꺼진다.
  - 그래서 일부 프로젝트에서만 쓸 Codex 스킬은 전역에서 빼고 그 프로젝트에 추가한다. 앱에서 프로젝트 탭의 Codex 칩을 누르면 이 안내가 나온다.
- **전역 스킬: 모두 사용 / 켠 것만**(프로젝트 탭): **켠 것만**으로 바꾸면 이 프로젝트에서는 전역 Claude 스킬을 모두 끄고, 프로젝트에서 켠 것만 남긴다. 나중에 전역 스킬을 새로 설치해도 다음 동기화 때 같이 꺼진다.
- 설정 파일이 심볼릭 링크(dotfiles)이면 링크를 유지한 채 원본을 고친다. JSON이 깨진 설정 파일은 덮어쓰지 않는다.
- 이미 열린 대화에는 바로 반영되지 않을 수 있다. 새 대화부터는 확실히 적용된다.

### uv처럼 관리하기

프로젝트에 필요한 스킬을 매니페스트에 적어 두면 Pocket이 각 에이전트 폴더에 맞춰 놓는다. `uv add`·`uv sync`와 같은 흐름이다.

```toml
# <프로젝트>/.pocket/harness.toml — 커밋해서 같이 쓴다
[harness]
global-skills = "none"          # 생략하면 "all"

[skills.paper-study]
path = "~/workspace/docs_review/skills/paper-study"   # 로컬 폴더: 링크(편집 즉시 반영)

[skills.issue-journal]
git = "https://github.com/<owner>/<skills-repo>"
subdir = "skills/issue-journal"
rev = "main"
agents = ["claude"]             # 생략하면 Claude와 Codex 모두

[switches]                      # 이 프로젝트에서의 Claude 상태
ppt-maker = "off"
graphify = "on"
```

- **harness.lock**은 Git 스킬의 커밋과 내용 해시를 기록한다. 동기화는 잠긴 커밋을 그대로 쓴다. 메뉴의 **Git 스킬 최신으로**(`sync --upgrade`)가 새 커밋을 받아 다시 잠근다. 같은 커밋인데 내용이 기록과 다르면 설치하지 않는다.
- Git 스킬은 PC 서비스 폴더의 `harness/store/<이름>-<해시>`에 받아 두고 링크한다. 로컬 폴더 스킬은 원본을 그대로 링크한다.
- 링크는 프로젝트에서는 `.claude/skills/<이름>`과 `.agents/skills/<이름>`, 전역에서는 `~/.claude/skills`와 `~/.agents/skills`에 만든다.
  - 링크는 이 PC의 경로를 가리키므로 `.gitignore`를 바꾸지 않고 `.git/info/exclude`에서 뺀다. `settings.local.json`도 같이 뺀다.
- **충돌**: 같은 이름으로 누군가 직접 만든 폴더가 있으면 덮어쓰지 않고 "충돌"로 알린다. 빼기·제거도 Pocket이 만든 링크만 지운다. 직접 둔 폴더는 남기고 그렇다고 알려 준다.
- 출처 폴더를 옮겼거나 오프라인이라 받지 못한 스킬은 오류로 알리고, 기존 링크를 그대로 둔다.
- **추가**(+): 폴더 경로, Git 주소, 또는 브라우저에서 복사한 GitHub 폴더 링크(`…/tree/main/skills/x`)를 받는다. 로컬 폴더는 허용한 작업 폴더 안의 것만 받는다.
  - 경로는 다른 PC에서도 통하도록 `~/…`나 `./…`(저장소 기준)로 적는다.
- **에이전트에 설치·제거**: 칩의 `+ Codex`를 누르면 Claude에만 있던 스킬을 Codex에도 링크한다. 이때 그 스킬이 매니페스트에 들어가 Pocket 관리 대상이 된다. 원본은 그대로다.
- **프로젝트에서만 Codex에 주기**: 프로젝트 탭에서 Claude에만 있는 전역 스킬의 `+ Codex`를 누르면, 그 스킬을 이 프로젝트의 `.agents/skills`에만 링크한다. Codex에서 일부 프로젝트에만 스킬을 쓰는 방법이다.
- 매니페스트는 Pocket이 다시 쓸 때 주석을 지운다.
- **전역 매니페스트**는 PC 서비스 폴더의 `harness/global.toml`이다. 전역 켬·끔은 매니페스트를 거치지 않고 각 에이전트 설정에 바로 쓴다. Claude의 `/skills` 화면에서 바꿔도 Pocket에 똑같이 보인다.

PC 터미널에서도 같은 일을 할 수 있다.

```sh
python3 server/pocket_ade.py harness list                      # 현재 프로젝트 + 전역
python3 server/pocket_ade.py harness add ~/workspace/x/skills/y
python3 server/pocket_ade.py harness add https://github.com/o/r/tree/main/skills/y --agent claude
python3 server/pocket_ade.py harness switch ppt-maker off      # 이 프로젝트의 Claude
python3 server/pocket_ade.py harness switch graphify off --global --agent codex
python3 server/pocket_ade.py harness sync [--upgrade]
python3 server/pocket_ade.py harness remove y [--global]
```

프로젝트는 현재 폴더에서 가장 가까운 `.pocket/harness.toml`이나 Git 저장소로 정한다. `--project 경로`로 직접 지정할 수 있다.

## 검증

- 백엔드 테스트 88개 통과(`python3 -m unittest discover -s server/tests -v`). 추가한 23개가 확인하는 것:
  - SKILL.md 머리말 해석(따옴표, 접힌 값, 블록 값)과 GitHub 폴더 링크 해석.
  - 에이전트별 목록 합치기와 숨김 폴더 제외.
  - 전역·프로젝트 켜고 끄기: 다른 설정 키 보존, 켰다 끄면 원래 파일로 돌아오기, 심볼릭 링크 유지, 깨진 파일은 덮어쓰지 않기.
  - 직접 적은 프로젝트 설정 존중, 전역에서 끈 스킬을 한 프로젝트에서만 켜기, **켠 것만** 모드에 나중에 설치한 스킬도 포함하기.
  - Codex 프로젝트 제한 안내, 플러그인 스위치, 비밀을 보내지 않는 MCP·훅 목록.
  - 프로젝트 링크와 `.git/info/exclude`, 충돌 폴더 보존, 저장소 기준 경로, 허용 폴더 밖 거부.
  - 전역 스킬을 다른 에이전트에 설치하고 다시 제거하기, 프로젝트에서만 Codex에 설치하기, Git 스킬 잠금·`--upgrade`, 출처가 사라져도 링크 유지, CLI.
  - 명령 목록 전달과 재시작 뒤 복원, 계정 상태·터미널 로그인·로그아웃.
- 실제 설치본으로 확인한 것:
  - Claude: 프로젝트 `skillOverrides`의 `off`가 명령 목록에서 스킬을 빼고 `user-invocable-only`가 `/이름`을 남긴다. `settings.local.json`의 `on`이 `settings.json`의 `off`를 이긴다(키 단위 병합).
  - Codex 0.166: 사용자 `[[skills.config]]`가 스킬을 끈다. 프로젝트 설정의 같은 항목은 무시되고, 링크는 실제 경로로 합쳐진다.
  - Pocket 런타임: Claude 대화 하나에서 명령 92개(그중 스킬 17개)가 앱으로 넘어온다. 계정 상태는 Claude(Max)·Codex(ChatGPT)·Antigravity(확인 불가)로 나온다.
- `./gradlew :app:assembleDebug :app:lintDebug` 통과. 새 경고 없음.
- **확인하지 못한 것**:
  - 휴대폰·에뮬레이터에서 화면을 직접 눌러 보지는 않았다. 이 PC의 페어링 키는 원래 폴더의 PC 서비스로만 연결되고, 이 작업용 PC 서비스에 붙이려면 `~/.ssh/authorized_keys`에 키를 하나 더 넣어야 하기 때문이다.
  - Antigravity가 `.agents/skills`를 실제로 읽는지는 바이너리 문자열로만 짐작했다.
