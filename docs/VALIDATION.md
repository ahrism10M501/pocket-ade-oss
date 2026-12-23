# 검증 기록 — 2026-11-15

## 자동 검사

- `python3 -m unittest discover -s server/tests -v`: 14개 통과.
- `./gradlew :app:assembleDebug :app:lintDebug`: 성공.
- Android Lint: 오류 0개. 의존성 업데이트 권고, Bouncy Castle 내부의 앱에서 사용하지 않는 TLS 코드, 백업 설정 권고, KTX 스타일 권고가 남아 있다. 앱의 SSH 호스트 인증은 별도로 SHA-256 키를 고정해 실제 연결로 검증했다.
- `apksigner verify`: 배포용 debug APK 서명 확인.

## 실제 PC / ACP

- 생성한 제한 SSH 키로 OpenSSH에 접속해 강제 bridge 명령과 RPC 응답을 확인했다.
- Zed에 설치된 Claude ACP에서 저장된 대화를 불러와 과거 메시지·생각·도구 실행 기록이 복원됨을 확인했다.
- Zed에 설치된 Codex ACP에서 저장된 대화 복원과 새 세션 생성을 확인했다.
- Codex에 도구를 사용하지 않는 짧은 연결 확인 요청을 보내 `POCKET_ADE_OK` 응답을 받았다.
- Claude의 새 응답은 계정의 5시간 사용량 제한 때문에 확인하지 못했다. 저장된 기록의 목록 조회와 복원은 동작했다.

## Android API 35 에뮬레이터

1080 × 2340, density 480으로 S25 크기의 뷰포트를 사용했다. UI는 실제 SSH/PC 서비스와 연결했으며 모의 프로젝트나 모의 대화를 표시하지 않았다.

- 연결 파일을 앱 전용 파일 경로로 넣어 SSH 키 인증과 호스트 키 검증 성공.
- 실제 프로젝트 선택과 Claude/Codex 선택 UI 확인.
- 저장된 Codex 대화를 열고 앱 입력창에서 후속 메시지를 전송해 `POCKET_PHONE_OK` 응답 확인.
- 코드 편집기에서 임시 파일 수정·저장 후 실제 PC 파일의 변경 확인.
- 열린 파일을 PC에서 먼저 수정한 뒤 폰에서 저장했을 때 충돌 안내와 PC 내용 보존 확인.
- 터미널에서 앱 키보드 입력이 실제 PC 셸에 전달되고 결과가 돌아옴을 확인.
- 앱 강제 종료 → 재실행 → 재접속 후 같은 터미널 ID와 출력 기록 유지 확인.
- 세로·가로 화면에서 확인. 가로 화면은 상단과 하단 탐색 UI를 줄여 작업 공간을 확보했다.

화면 기록: `artifacts/chat.png`, `artifacts/code.png`, `artifacts/terminal.png`, `artifacts/landscape-final.png`.

실제 S25 기기의 설치, Samsung 키보드, 절전, Wi-Fi/모바일 네트워크 전환은 사용자 기기에서 확인해야 한다.

같은 Tailscale 계정의 S25가 온라인인 것을 확인했으나, PC의 Taildrop 파일 전송 권한과 sudo 비밀번호 요구 때문에 파일 전달은 완료하지 못했다. 전송 명령은 README에 기록했다.

## 자동 테스트가 확인하는 실패 처리

경로 탈출/심볼릭 링크, 바이너리와 큰 파일, 저장 충돌, 파일 권한 유지, JSONC 문자열 보존, 기존 대화 재생, 실패한 로드의 기록 복원, 에이전트 프로세스 재시작, 제공자별 세션 분리, 연결 종료 후 승인 유지, 잘못된 승인 거절, 중복 프롬프트 거절/취소, 유지되는 터미널, Git 경로 공백, daemon 재시작 후 기록 복원.
