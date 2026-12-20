# 뮤즈 폰 조종 (muse-phone)

뮤즈가 사용자의 안드로이드 폰을 음성 지시로 조종하기 위한 동반 앱 + CLI.
[Joyride](https://github.com/fundotinc/joyride)의 접근성 조종부와 [Open Skydive](https://github.com/Anil-matcha/open-skydive)의 명령·안전 설계를 가져오고, 두뇌를 뮤즈로 교체했다. PC·릴레이 서버 없음.

두뇌는 둘이고 실행기와 안전 게이트는 하나다.

| | 느린 차선 | 빠른 차선 |
|---|---|---|
| 두뇌 | 뮤즈 | Gemini Live 1 |
| 입력 | 전사문 + 화면 트리/스크린샷 | 마이크 + 화면 프레임(최대 1fps) + 번호 붙은 요소 목록 |
| 화면이 가는 곳 | 테일넷 안의 뮤즈 | Google |
| 위험 동작 확인 | 뮤즈가 묻고 `--confirmed` | 폰 화면의 확인 카드 |

```
뮤즈 VM ── phone CLI ── 프록시 3130 CONNECT ── 테일넷 ──▶ 폰 앱 내장 WS :8790 (세션 중에만)
                                                            │
Gemini Live ◀── 마이크·프레임 ── FastLane ── act/look ──▶ Commands ──▶ 게이트(단어 규칙 + Jev) ──▶ 접근성
```

- `app/` 안드로이드 앱 (`star.osh3772.musephone`, minSdk 34). 접근성 서비스 + 포그라운드 세션 + WS 서버(테일넷 주소에만 바인딩) + 푸시투토크.
- `muse/phone.mjs` 뮤즈 CLI (Node 단일 파일, 의존성 0). `muse/SKILL.md` 뮤즈 스킬 문서.
- `muse/test/` 가짜 폰 서버/프록시와 CLI 테스트: `node --test muse/test/cli.test.mjs`
- 빌드: GitHub Actions (`.github/workflows/build.yml`) → Releases에 APK + sha256.

## 설치 (폰)
1. Tailscale 설치 후 같은 계정으로 로그인.
2. Releases에서 최신 `musephone-*.apk` 설치(출처를 알 수 없는 앱 허용).
3. 설정 → 접근성 → 설치된 앱 → 뮤즈 폰 조종 켜기 (삼성에서 막히면: 앱 정보 → ⋮ → 제한된 설정 허용).
4. 앱에서 "페어링 문자열 복사" → 뮤즈에게 전달 → 세션 Start.

## 프로토콜 v1
WebSocket 텍스트 JSON. `hello{token}` → `welcome{device, session_ends_at}` → `cmd{id, cmd, args}` / `result{id, ok, data|error}`.
명령: status, screenshot, ui_tree, tap(x,y | text), swipe, long_press, type, key, launch, wait, wait_voice.
오류: unauthorized, password_field_focused, screen_locked, app_blocked, user_touch_pause, confirmation_required, timeout, invalid_args, accessibility_off, busy, secure_window, not_found, ambiguous.

추가 명령: check(condition), fastlane_start, fastlane_stop, fastlane_log. tap/type/key 는 `request`(사용자 말), tap 은 `what`·`expect` 를 받는다.
추가 오류: user_declined, sensitive_field, screen_changed, judge_off, judge_failed, fastlane_off, fastlane_running.

## Jev 판단
누르기 직전에 [TypeSafe Jev](https://docs.typesafe.ai)에 두 가지를 묻는다: 이 한 동작이 되돌리기 어려운가, 사용자가 시킨 일인가. 질문·모델·기준값은 `app/src/main/assets/judge.json` 한 곳에 있고, 같은 파일로 실제 API를 재는 평가가 `muse/test/judge-eval.mjs` 다(`TYPESAFE_API_KEY` 필요, 지어낸 화면만 보냄).

- Jev는 확인을 **추가만** 한다. 위험 단어 규칙이 걸린 동작을 풀어 주지 않는다.
- 키가 없거나 1.5초 안에 답이 없으면 단어 규칙만으로 동작하고 `status.judge` 에 이유가 보인다.
- 키는 앱 설정에서 직접 넣고 Android Keystore로 암호화된다. 4자리 이상 번호와 메일 주소는 가리고 보낸다.

## 서명 키
릴리스 APK는 고정 PKCS12 키(`MUSEPHONE_STORE_B64`, `MUSEPHONE_PASSWORD` 시크릿)로 서명된다. 원본 키 파일은 레포에 없고 소유자 PC에 백업되어 있다. 키를 잃으면 업데이트 설치가 안 되므로(재설치 필요) 별도 백업할 것.

## 범위
빠른 차선의 묶음 실행·번호 목록·안정화·반복 탭 차단은 [Stardive](https://github.com/DanielOu1208/stardive)의 설계를 참고해 새로 썼다(코드 복사 없음). 부분 전사로 문장이 끝나기 전에 시작하는 방식은 아직 없다.
