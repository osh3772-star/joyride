# 뮤즈 폰 조종 (muse-phone)

뮤즈가 사용자의 안드로이드 폰을 음성 지시로 조종하기 위한 동반 앱 + CLI.
[Joyride](https://github.com/fundotinc/joyride)의 접근성 조종부와 [Open Skydive](https://github.com/Anil-matcha/open-skydive)의 명령·안전 설계를 가져오고, 두뇌를 뮤즈로 교체했다. PC·릴레이 서버 없음.

```
뮤즈 VM ── phone CLI ── 프록시 3130 CONNECT ── 테일넷 ──▶ 폰 앱 내장 WS :8790 (세션 중에만)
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

## 서명 키
릴리스 APK는 고정 PKCS12 키(`MUSEPHONE_STORE_B64`, `MUSEPHONE_PASSWORD` 시크릿)로 서명된다. 원본 키 파일은 레포에 없고 소유자 PC에 백업되어 있다. 키를 잃으면 업데이트 설치가 안 되므로(재설치 필요) 별도 백업할 것.

## 범위
느린 차선(뮤즈 두뇌)만 구현. Gemini Live 빠른 차선(13절)은 이 실행기 위에 이어서 붙인다.
