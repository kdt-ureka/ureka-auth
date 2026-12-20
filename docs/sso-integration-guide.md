# 소셜 로그인(SSO) 연동 가이드


구글과 네이버 계정으로 가입하고 로그인하는 기능을 인증 서비스에 붙이는 방법입니다. API, 제공자 콘솔 등록, 환경 변수, 오류 처리, 남은 일을 순서대로 적었습니다.

## 1. 한눈에 보기

| 항목 | 내용 |
|---|---|
| 제공자 | 구글(`google`), 네이버(`naver`). ERD v1.1의 `auth.accounts.provider`가 허용하는 값입니다 |
| 방식 | OAuth 2.0 인가 코드 방식. 서버가 코드를 토큰으로 바꿉니다. 구글은 PKCE도 씁니다 |
| 계정 | 로그인 수단마다 별도 계정입니다. 같은 이메일의 일반 계정과 합치지 않습니다 |
| 가입 | 처음 온 사용자는 닉네임과 필수 약관 동의를 받아야 가입이 끝납니다 |
| 토큰 | 로그인 뒤에는 일반 로그인과 같습니다. 액세스 토큰 15분, `refreshToken` 쿠키 |
| DB | 새 테이블은 없습니다. `auth.accounts`에 `provider`, `provider_subject` 두 칸을 더했습니다(Flyway V10) |

## 2. 동작 흐름

```mermaid
sequenceDiagram
    participant B as 브라우저(프론트)
    participant A as 인증 서비스
    participant P as 제공자(구글·네이버)

    B->>A: GET /api/auth/v1/sso/{provider}/authorize (페이지 이동)
    A-->>B: 302 제공자 로그인 화면 + ssoState 쿠키
    B->>P: 로그인·동의
    P-->>B: 302 /api/auth/v1/sso/{provider}/callback?code&state
    B->>A: GET callback (ssoState 쿠키 포함)
    A->>P: 코드를 토큰으로 교환, 사용자 조회
    alt 가입을 끝낸 회원
        A-->>B: 302 프론트?result=LOGIN + refreshToken 쿠키
        B->>A: POST /token/refresh → accessToken
    else 처음이거나 가입 미완료
        A-->>B: 302 프론트?result=SIGNUP_REQUIRED + ssoSignup 쿠키
        B->>A: POST /sso/signup { nickname, agreements }
        A-->>B: 201 user, accessToken + refreshToken 쿠키
    else 실패
        A-->>B: 302 프론트?result=ERROR&error=...
    end
```

토큰과 가입 티켓은 주소에 싣지 않고 HttpOnly 쿠키로만 주고받습니다. 주소에는 결과 종류(`result`), 제공자(`provider`), 오류 코드(`error`)만 실립니다.

## 3. API

모두 인증 없이 호출합니다. 외부 경로는 `/api/auth/v1`입니다.

### 3.1 로그인 시작 — `GET /sso/{provider}/authorize`

`fetch`가 아니라 **페이지 이동**으로 엽니다. 제공자 로그인 화면으로 302 응답합니다.

| 상황 | 응답 |
|---|---|
| 정상 | 302, `Location`은 제공자 화면. `ssoState` 쿠키(HttpOnly, SameSite=Lax, 10분) |
| 제공자가 꺼져 있음 | 302, 프론트 `?result=ERROR&error=SSO_PROVIDER_UNAVAILABLE` |
| `{provider}`가 `google`·`naver`가 아님 | 404 `COMMON_NOT_FOUND` (JSON) |

### 3.2 콜백 — `GET /sso/{provider}/callback`

제공자가 브라우저를 돌려보내는 주소입니다. 프론트가 직접 부르지 않습니다. 결과는 항상 프론트 콜백 화면(`SSO_FRONTEND_CALLBACK_URL`)으로의 302입니다.

| `result` | 뜻 | 함께 오는 쿠키 |
|---|---|---|
| `LOGIN` | 가입을 끝낸 회원의 로그인 성공 | `refreshToken` |
| `SIGNUP_REQUIRED` | 처음 왔거나 가입을 끝내지 않음 | `ssoSignup`(HttpOnly, 30분) |
| `ERROR` | 실패. `error`에 코드 | 없음 |

### 3.3 가입 완료 — `POST /sso/signup`

`ssoSignup` 쿠키가 있어야 합니다. 요청과 응답은 일반 가입(API-AUTH-006)과 같은 모양입니다.

```json
{ "nickname": "string", "agreements": [{ "termId": "string", "agreed": true }] }
```

| 상태 | 에러 코드 | 상황 |
|---|---|---|
| 201 | | 가입 완료. 본문은 `{ user, accessToken, expiresAt, nextPath }`, `refreshToken` 쿠키 발급, `ssoSignup` 쿠키 삭제 |
| 400 | `COMMON_INVALID_INPUT` | 닉네임 형식, 필수 약관 미동의, 약관 중복, 모르는 필드. `details[].field`는 `nickname` 또는 `agreements` |
| 401 | `AUTH_UNAUTHORIZED` | 쿠키 없음, 만료(30분), 이미 가입을 끝낸 티켓 |
| 409 | `AUTH_DUPLICATED_VALUE` | 닉네임 중복(`details[0].field = nickname`) |
| 409 | `AUTH_TERM_VERSION_CHANGED` | 약관 버전이 바뀜. 약관을 다시 조회 |
| 429 | `RATE_LIMITED` | 같은 IP에서 너무 많이 보냄(1분 30번, 하루 500번) |
| 503 | `COMMON_SERVICE_UNAVAILABLE` | 저장소 장애, 그 제공자를 끔 |

400과 409는 같은 티켓으로 고쳐서 다시 보낼 수 있습니다. 닉네임 규칙과 약관 규칙은 Validation 기준 문서 v1.0의 회원가입과 같습니다.

**응답의 `user`가 일반 계정과 다른 점:** 소셜 계정은 `username`이 `null`입니다. 제공자가 이메일을 주지 않았으면 `email`도 `null`입니다. `GET /users/me`도 같습니다.

### 3.4 콜백의 `error` 코드

| 코드 | 상황 | 프론트 처리 |
|---|---|---|
| `SSO_ACCESS_DENIED` | 사용자가 제공자 화면에서 취소 | 안내 없이 로그인 화면으로 |
| `SSO_INVALID_STATE` | 시작한 브라우저가 아님, 10분 초과, 같은 주소 재사용 | "다시 시도해 주세요" 후 로그인 화면 |
| `SSO_PROVIDER_ERROR` | 제공자 응답 실패·시간 초과(5초) | 재시도 안내 |
| `SSO_PROVIDER_UNAVAILABLE` | 그 제공자가 꺼져 있거나 키가 없음 | 해당 버튼을 쓸 수 없다고 안내 |
| `SSO_ACCOUNT_UNAVAILABLE` | 탈퇴 처리 중인 계정 | 로그인할 수 없다고 안내 |
| `SSO_TEMPORARILY_UNAVAILABLE` | 서버 저장소 장애 등 | 재시도 안내 |
| `SSO_RATE_LIMITED` | 같은 IP에서 너무 많이 시작함(1분 30번, 하루 500번) | 재시도 안내 |

## 4. 제공자 콘솔 등록

콜백 주소는 `{SSO_REDIRECT_BASE_URL}/api/auth/v1/sso/{provider}/callback`입니다. 콘솔에 등록한 값과 한 글자라도 다르면 제공자가 거부합니다.

| 환경 | 구글 콜백 | 네이버 콜백 |
|---|---|---|
| 로컬 | `http://localhost:5173/api/auth/v1/sso/google/callback` | `http://localhost:5173/api/auth/v1/sso/naver/callback` |
| dev·prod | `https://{도메인}/api/auth/v1/sso/google/callback` | `https://{도메인}/api/auth/v1/sso/naver/callback` |

로컬 주소가 8081이 아니라 5173인 이유는 [6장](#6-환경별-설정)에 있습니다.

### 구글

1. Google Cloud Console → API 및 서비스 → OAuth 동의 화면을 만듭니다. 범위는 `openid`, `email`만 씁니다.
2. 사용자 인증 정보 → OAuth 클라이언트 ID 만들기 → 유형 "웹 애플리케이션".
3. "승인된 리디렉션 URI"에 위 콜백 주소를 환경별로 넣습니다.
4. 발급된 클라이언트 ID와 보안 비밀을 `SSO_GOOGLE_CLIENT_ID`, `SSO_GOOGLE_CLIENT_SECRET`에 넣고 `SSO_GOOGLE_ENABLED=true`로 켭니다. 운영은 [8장](#8-배포할-때-알아둘-것)의 순서를 따릅니다.
5. `openid`, `email`만 요청하는 앱은 "테스트" 상태여도 테스트 사용자로 등록하지 않은 사람이 로그인할 수 있습니다([구글 안내](https://support.google.com/cloud/answer/15549945)). 범위를 늘리면 이 예외가 사라집니다.
6. 콜백 주소를 넣으면 그 도메인이 동의 화면의 승인된 도메인에 자동으로 추가됩니다.

### 네이버

1. 네이버 개발자 센터 → Application 등록 → 사용 API "네이버 로그인".
2. 제공 정보는 "이메일 주소"만 선택합니다(필수 여부는 팀 결정. 사용자가 거부하면 이메일 없이 가입됩니다).
3. 서비스 환경 "PC 웹"을 추가하고 서비스 URL과 Callback URL을 넣습니다.
4. Client ID와 Client Secret을 `SSO_NAVER_CLIENT_ID`, `SSO_NAVER_CLIENT_SECRET`에 넣습니다.
5. "개발 중" 상태에서는 등록한 멤버 아이디만 로그인할 수 있습니다. 공개하려면 검수를 요청해야 합니다.

## 5. 환경 변수

| 변수 | 설명 | 기본값 |
|---|---|---|
| `SSO_REDIRECT_BASE_URL` | **브라우저가 보는** 인증 서비스 주소. 콜백 주소의 앞부분 | `http://localhost:5173` |
| `SSO_FRONTEND_CALLBACK_URL` | 결과를 받아 처리할 프론트 화면 | `http://localhost:5173/sso/callback` |
| `SSO_GOOGLE_ENABLED`, `SSO_NAVER_ENABLED` | 켜기/끄기 스위치. `true`여야 켜집니다 | `false` |
| `SSO_GOOGLE_CLIENT_ID`, `SSO_GOOGLE_CLIENT_SECRET` | 구글 OAuth 클라이언트 | 빈 값 |
| `SSO_NAVER_CLIENT_ID`, `SSO_NAVER_CLIENT_SECRET` | 네이버 애플리케이션 | 빈 값 |

- 스위치가 `true`이고 ID와 시크릿이 모두 있는 제공자만 켜집니다. 꺼진 제공자로 시작하면 `SSO_PROVIDER_UNAVAILABLE`로 돌려보냅니다.
- 시크릿은 저장소에 커밋하지 않습니다. prod는 `ureka-gitops`의 비밀 묶음으로 넣습니다.
- `SSO_LIMIT_IP_PER_MINUTE`(30), `SSO_LIMIT_IP_PER_DAY`(500)로 같은 IP의 요청 제한을 바꿉니다.
- 쿠키의 `Secure` 여부는 기존 `COOKIE_SECURE`를 따릅니다.
- 제공자 주소, state 유효 시간(10분), 가입 티켓 유효 시간(30분), 호출 제한 시간(5초)은 `application.yml`의 `ureka.auth.sso`에 있습니다.

## 6. 환경별 설정

쿠키(`ssoState`, `ssoSignup`, `refreshToken`)가 프론트와 같은 사이트에서 오가야 합니다. 그래서 콜백 주소는 인증 서비스의 내부 주소가 아니라 **브라우저가 쓰는 주소**로 잡습니다.

| 환경 | `SSO_REDIRECT_BASE_URL` | `SSO_FRONTEND_CALLBACK_URL` | `COOKIE_SECURE` |
|---|---|---|---|
| 로컬(`run.sh`, Vite) | `http://localhost:5173` | `http://localhost:5173/sso/callback` | `false` |
| 로컬(compose, 프론트 3000) | `http://localhost:3000` | `http://localhost:3000/sso/callback` | `false` |
| dev·prod | `https://{도메인}` | `https://{도메인}/sso/callback` | `true` |

- 로컬은 Vite 프록시가 `/api/auth`를 8081로 넘깁니다. 브라우저는 5173만 보므로 콜백도 5173으로 등록합니다.
- dev와 prod는 도메인이 같고 인그레스가 `/api/auth`를 인증 서비스로 보냅니다(API 명세서 공통 규칙의 CORS 항목). 별도 CORS 설정은 필요 없습니다.
- 인증 서비스에서 제공자로 나가는 HTTPS가 열려 있어야 합니다. `accounts.google.com`, `oauth2.googleapis.com`, `openidconnect.googleapis.com`, `nid.naver.com`, `openapi.naver.com`입니다. NetworkPolicy로 외부 통신을 막고 있다면 허용 규칙이 필요합니다.

## 7. 프론트가 하는 일

1. **버튼.** 누르면 `fetch`가 아니라 페이지를 이동시킵니다: `/api/auth/v1/sso/{provider}/authorize`.
2. **콜백 화면(`/sso/callback`).** 쿼리의 `result`로 나눕니다.
   - `LOGIN`: `POST /token/refresh`로 액세스 토큰을 받습니다. 쿠키는 이미 있습니다.
   - `SIGNUP_REQUIRED`: 닉네임과 약관 동의를 받아 `POST /sso/signup`을 부릅니다. 약관 조회와 닉네임 중복 확인은 일반 가입과 같은 API입니다.
   - `ERROR`: [3.4](#34-콜백의-error-코드)의 표대로 안내합니다.
3. **빈 값.** `username`과 `email`이 `null`일 수 있습니다.

## 8. 배포할 때 알아둘 것

- **V10과 이전 버전.** `provider`를 적지 않고 계정을 넣으면 DB가 `LOCAL`과 아이디로 채웁니다. 카나리 배포 중에 이전 버전이 넣는 회원과, SQL로 직접 넣는 첫 슈퍼관리자가 그대로 들어가게 하려는 것입니다.
- **약관 4판(V11).** 서비스 이용약관·개인정보 수집·이용 동의에 구글 가입 내용을 더합니다. 적용 시각은 마이그레이션이 도는 때(배포 시점)이며, 그래서 적용 뒤에 배포해도 먼저 접속한 회원에게 변경 안내가 갑니다. 이번 시행은 테스터 한정 시험입니다. 일반 공개 전에는 약관이 약속한 사전 공지(7일, 불리한 변경은 30일)가 따로 필요합니다(`ureka-docs` `terms/시행-기록.md`). 법률 검토를 마친 것이 아닙니다.
- **켜는 순서.** 스위치(`SSO_GOOGLE_ENABLED`)가 `false`인 채로 배포하고, 새 버전이 100%가 된 뒤에 `true`로 바꿉니다. 프론트 버튼은 그다음에 켭니다. 키는 미리 넣어 두어도 됩니다.
- **카나리 중에 켜면 안 되는 이유.** 이전 버전 파드에는 SSO 경로가 없습니다. 또 이전 버전은 이메일 하나에 계정이 하나라고 보고 조회합니다. 같은 이메일의 일반 계정과 소셜 계정이 함께 생기면 이전 파드로 간 이메일 로그인, 아이디 찾기, 비밀번호 재설정이 오류가 납니다.
- **되돌리기.** 소셜 계정이 하나라도 있으면 **V10 이전 이미지로 되돌리지 않습니다.** 위의 조회 문제가 모든 요청에 생기고, 아이디·비밀번호가 빈 계정도 이전 버전이 다루지 못합니다. 스위치를 끄고, 소셜 로그인이 들어간 이미지(V10 이후)로만 되돌립니다. 이전 이미지로 되돌려도 되는지는 다음 순서로 확인합니다.
  1. 모든 파드에서 스위치를 끕니다. 카나리면 100% 승격합니다.
  2. 이전 파드가 종료되어 진행 중인 요청이 모두 끝날 때까지 기다립니다.
  3. 소셜 계정 수를 셉니다: `SELECT count(*) FROM auth.accounts WHERE provider <> 'LOCAL'`
  4. 0개면 이전 이미지로 되돌리고 V10은 그대로 둡니다. 스위치가 켜진 채로 세면 0개를 확인한 직후에 계정이 생길 수 있습니다.
- **긴급 차단.** 스위치를 `false`로 바꿔 모든 파드에 반영합니다. 새 로그인과 가입 완료가 막히고 일반 회원 기능은 그대로입니다. 이미 로그인한 소셜 회원의 토큰은 끊지 않습니다.
- **키 없이 배포.** 키가 없으면 스위치가 켜져 있어도 그 제공자만 꺼집니다. 서비스는 그대로 뜹니다.

## 9. 남은 일과 한계

- **실제 구글·네이버 확인.** 구글은 로컬에서 실제 계정으로 가입과 다시 로그인을 확인했습니다. 구글 화면에서 취소하기와 소셜 회원 탈퇴는 자동 테스트로만 확인했습니다. 네이버는 앱을 등록하지 않아 가짜 서버로만 시험했습니다.
- **계정 연결.** 같은 이메일의 일반 계정이 있어도 합치지 않고 따로 만듭니다. 기존 계정에 소셜 로그인을 붙이는 기능은 없습니다.
- **가입을 끝내지 않은 계정.** 제공자 로그인만 하고 닉네임·약관을 안 낸 계정(`PENDING_SIGNUP`)은 만든 지 7일이 지나면 제공자가 준 이메일과 함께 지웁니다(1시간마다). 그 전에 다시 오면 이어서 가입합니다.
- **요청 제한.** 같은 IP에서 로그인 시작과 가입 완료를 각각 1분 30번, 하루 500번까지 받습니다. 콜백은 시작할 때 만든 state가 있어야 제공자를 부르므로 따로 세지 않습니다.
- **아이디 찾기·비밀번호 재설정.** 일반 계정만 됩니다. 소셜 계정만 있는 이메일은 404입니다.
- **탈퇴.** 접수 뒤의 처리는 일반 회원과 같습니다(202, 접수 후 재시도). 소셜 회원은 비밀번호가 없어서 이메일·비밀번호 확인을 건너뛰고 로그인 토큰만으로 받습니다. 프론트는 한 번 더 묻습니다. 구글·네이버 쪽의 연결 동의는 취소하지 않습니다.
- **구글 사용자 확인.** ID 토큰은 쓰지 않습니다. 서버가 우리 클라이언트 시크릿과 PKCE로 인가 코드를 직접 교환하고, 그 응답으로 받은 액세스 토큰으로 구글의 사용자 정보 주소를 HTTPS로 조회합니다. 브라우저가 보낸 토큰이나 사용자 ID는 받지 않으므로, 다른 앱에 발급된 토큰이나 꾸민 값이 들어올 길이 없습니다. 계정은 바뀔 수 있는 이메일이 아니라 `sub`로만 찾습니다.
- **이메일.** 제공자가 준 이메일은 저장만 합니다. 우리가 인증한 것이 아니라서 `email_verified_at`은 비워 둡니다.
- **카카오.** DB가 `LOCAL`·`GOOGLE`·`NAVER`만 받습니다. 넣으려면 ERD부터 바꿉니다.

## 10. 보안 점검표

- [ ] 시크릿은 환경 변수로만 넣고 커밋하지 않았다
- [ ] 제공자 콘솔의 콜백 주소가 환경별로 정확히 등록되어 있고, 쓰지 않는 주소는 없다
- [ ] `SSO_FRONTEND_CALLBACK_URL`이 우리 도메인이다(이 값으로만 리다이렉트합니다)
- [ ] dev·prod는 `COOKIE_SECURE=true`이고 HTTPS다
- [ ] 로그에 인가 코드, 제공자 토큰, 시크릿이 남지 않는다(코드는 남기지 않게 되어 있습니다. 프록시·인그레스 접근 로그의 쿼리 문자열 기록 여부도 확인)
- [ ] 구글 동의 화면 게시 상태, 네이버 검수 상태를 확인했다

## 11. 코드 위치

| 파일 | 역할 |
|---|---|
| `src/main/kotlin/com/ureka/auth/sso/SsoController.kt` | 경로 3개, 쿠키, 프론트로의 리다이렉트 |
| `.../sso/SsoService.kt` | state 검증, 계정 찾기·만들기, 결과 판단 |
| `.../sso/SsoClient.kt` | 제공자 호출(토큰 교환, 사용자 조회) |
| `.../sso/SsoProvider.kt` | 제공자별 차이(PKCE, 응답 모양) |
| `.../sso/SsoStore.kt` | Redis의 state와 가입 티켓 |
| `.../sso/SsoProperties.kt` | 설정 |
| `.../sso/PendingSignupCleaner.kt` | 가입을 끝내지 않은 계정 정리 |
| `.../ratelimit/IpRateLimiter.kt` | 같은 IP의 요청 횟수(인증 메일과 함께 씀) |
| `.../account/SignupService.kt` | `completeSocial`: 가입 대기 계정을 닉네임·약관으로 활성화 |
| `src/main/resources/db/migration/V10__account_provider.sql` | `provider`, `provider_subject`와 제약 |
| `src/test/kotlin/com/ureka/auth/SsoApiTest.kt` | 통합 테스트 |
