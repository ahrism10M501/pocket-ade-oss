# 세션 유지 지표

Pocket을 거친 대화(Zed의 Pocket 에이전트, 폰)에서 백그라운드 작업이 끝까지 살아 있는지, 끝난 뒤 에이전트가 다시 반응하는지, 그리고 Codex의 락이 다른 프로그램을 막지 않는지를 숫자로 잰다. 아래 관문을 모두 넘어야 수정이 끝난 것으로 본다.

## 측정 도구

| 도구 | 하는 일 |
|---|---|
| `python3 -m server.tests.soak_sessions` | Pocket의 `App`을 별도 상태 폴더로 이 프로세스 안에 띄운다. 돌고 있는 데몬은 건드리지 않는다. 설치된 Claude/Codex ACP와 실제 모델을 쓴다. 결과는 `/tmp/pocket-soak/<시각>/result.json` |
| `python3 -m server.tests.history_background [일수]` | `~/.claude/projects`의 실제 대화 기록에서 백그라운드 작업이 완료 알림과 응답까지 이어진 비율을 entrypoint별로 센다. 개수만 출력한다 |

### Claude 시도 하나의 판정 (`soak_sessions`, 기본)

대화 N개가 동시에 `sleep T; touch <표시 파일>`을 `run_in_background`로 띄우고 턴을 끝낸다. T(150초)는 Pocket의 해제 시간(60초 + 점검 주기 15초)보다 길다. 작업이 끝나 알림이 오면 `WOKE-<i>`로 답해야 한다.

| 항목 | 뜻 |
|---|---|
| `survived` | 표시 파일이 생겼다. 백그라운드 프로세스가 죽지 않았다 |
| `woke` | 첫 턴이 끝난 뒤 `WOKE-<i>`가 Pocket에 기록됐다. 에이전트가 알림에 반응했다 |
| `finished` | 그 뒤 Pocket이 완료 상태(`finished`)를 냈다. 폰·Zed에 완료 알림이 간다 |
| `no_close` | 깨어나기 전에 Pocket이 그 대화에 `session/close`를 보내지 않았다 |

네 항목이 모두 참이어야 시도 하나가 통과한다. 실행 전체는 에이전트 연결 끊김 0, 이벤트 루프 예외 0이어야 한다.

### Codex 시도 하나의 판정 (`--agent codex`)

대화가 한 번 답한 뒤 쉬고, `--idle`초 뒤 바깥에서 `codex exec resume <id>`로 이어 쓴다. 성공하면 통과한다. Codex는 대화를 열어 둔 프로그램이 쓰기 락을 쥔다. 락이 남아 있으면 `thread-store conflict: … already has an active writer`로 실패한다.

## 관문

| 관문 | 조건 | 기준값 (수정 전) | 1차 루프 (2026-12-03) |
|---|---|---|---|
| A. 빠른 시험 | `test_release`의 백그라운드·스케줄 깨우기·Codex 해제·바깥 이어쓰기 시험 4개가 가짜 ACP로 통과 | 없음 | **통과** (전체 169개 통과) |
| B. Claude 동시 유지 | `--sessions 4 --rounds 3 --sleep 150`: `survived`·`no_close` 12/12, 시도 통과 12/12 (모델이 지시를 어긴 1건만 재시도 허용), 연결 끊김 0, 루프 예외 0 | **0/4**. 75~84초에 4개 모두 닫힘, claude 프로세스 4→0, 작업 완료 0, 깨어남 0 | **12/12**. 작업이 끝난 뒤 깨어나기까지 평균 2.5초, 최대 10초(측정 간격 10초) |
| B′. 해제 시간 안 | `--sessions 1 --sleep 20`: 시도 통과 | `survived`·`woke` 통과, **`finished` 실패**(깨어난 턴을 Pocket이 완료로 알리지 않음) | **통과**. 상태가 running → idle(finished)로 바뀜 |
| C. Codex 락 해제 | `--agent codex --sessions 2 --idle 30`: 바깥 resume 2/2. 락이 남는 시간 ≤ 30초 | idle 90초 1/1, idle 5초 0/1 (`active writer`). 락 약 75초 | **2/2**. 턴이 끝나고 약 21초 뒤 해제 |
| D. Claude 바깥 이어쓰기 | `--agent outside --sessions 2`: 터미널 `claude -p --resume`이 덧붙인 내용을 Pocket의 다음 답이 안다: 2/2 | 0/2. Pocket의 오래된 사본이 바깥 턴을 모른 채 답함 | **2/2** |
| E. 실제 사용 (배포 후 감시) | `history_background 7`의 sdk-ts 알림 도착률 ≥ 80% | 30일 기준 sdk-ts 36% (233건 중 83건), 응답 33% | 배포 뒤 측정 |

E는 관문이 아니라 배포 뒤 확인용이다. 사용자가 직접 멈춘 작업이나 턴 중에 끝난 작업도 섞여 있어 100%가 될 수 없다.

## 1차 루프에서 바꾼 것

| 문제 | 근본 원인 | 해결 |
|---|---|---|
| 턴이 끝나고 약 75초 뒤 백그라운드 작업·하위 에이전트가 죽음 | `release_idle`이 모든 에이전트를 60초 쉰 뒤 `session/close`. Claude는 대화마다 프로세스를 두고, 백그라운드 작업은 그 자식이라 함께 끝남 | Claude는 30분 쉰 뒤에만 해제. 백그라운드 작업(`run_in_background`, Monitor)이 보고하지 않았으면 최대 12시간, `ScheduleWakeup`이 있으면 그 시각까지 유지 |
| 작업이 끝나 알림이 와도 에이전트가 반응하지 못함 | 위와 같음. 알림을 받을 프로세스가 이미 없음. 기록상 Pocket 저장소에 `task-notification`으로 시작된 턴이 0건 | 위 수정으로 프로세스가 남음 |
| 깨어난 턴을 폰·Zed가 모름 | Pocket은 자기가 보낸 프롬프트만 running/finished로 표시 | 프롬프트 없이 온 에이전트 출력은 running, 그 턴의 마지막 사용량 보고(`cost` 포함)는 finished로 표시 |
| Codex 락이 약 75초 남음 | 해제 60초 + 점검 15초 | Codex·Antigravity 해제 20초, 점검 5초 |
| Claude를 오래 유지하면 바깥에서 이어 쓴 내용을 모르는 사본이 남음 | 기존에는 60초 해제가 이 문제를 가렸음 | 바깥 프로그램이 같은 대화를 실행하는 것이 보이면 사본을 오래된 것으로 표시하고, 쉬고 있으면 바로 해제, 아니면 다음 사용 전에 닫고 다시 불러옴 |

남은 한계:
- 바깥 실행 감지는 3초 간격이라 그보다 짧은 바깥 턴은 놓칠 수 있다.
- 한 턴에 알림 여러 개가 묶이면 백그라운드 개수가 남아, 그 대화는 최대 12시간 유지된다(프로세스 약 200MB).
- 30분 넘게 아무 신호 없이 도는 Monitor는 해제될 수 있다.
- `daemon.log`의 `KeyError`(알림 타이머가 지워진 대화를 찾음)는 이미 현재 코드에서 `projections.get`으로 고쳐져 있다.

## 기준값을 만든 실행

`docs/metrics/`에 원본 결과가 있다.

- `baseline-claude-4x150s.json`: 관문 B, 4개 동시
- `baseline-claude-1x20s.json`: 관문 B′
- `baseline-codex-idle90.json`, `baseline-codex-idle5.json`: 관문 C
- `loop1-*.json`: 1차 루프 결과
