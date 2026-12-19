# ureka-auth

> 공통 기준 문서(요구사항·API 계약·ERD·아키텍처·개발 규칙)는 [kdt-ureka/ureka-docs](https://github.com/kdt-ureka/ureka-docs)에 있습니다. 이 저장소 문서와 다르면 ureka-docs가 기준입니다. Docker 등 공통 가이드는 [ureka-docs/guides](https://github.com/kdt-ureka/ureka-docs/tree/main/guides)를 봅니다.

Ureka 인증 서비스. 이메일 인증, 가입, 로그인, 토큰 재발급(쿠키 `refreshToken`, 경로 `/api/auth/v1`), 비회원 토큰, 약관, 계정 수정, 탈퇴(접수 후 채팅·콘텐츠에 정리 요청을 보내고, 모두 끝나면 계정 삭제)를 담당합니다. 외부 경로는 `/api/auth/v1`입니다.

Kotlin 1.9.25 / Spring Boot 3.5.16 / Java 21 / Gradle 8.14.5를 사용합니다. API는 `ureka_API명세서_v1.0`, DB는 ERD 1부(단일 DB `ureka`, 스키마는 Flyway가 만듭니다)를 따릅니다. 공통 코드(`com.ureka.common`: 오류 형식, 토큰 검증, 내부 토큰 필터, 요청 ID, 엄격한 JSON)는 세 Spring 서비스에 같은 내용으로 들어 있습니다.

## Docker로 실행

Docker가 실행 중인 상태에서 이 저장소 폴더 안에서 실행합니다. 이미지 빌드는 테스트 없이 `bootJar`만 합니다(테스트는 PostgreSQL·Redis가 필요해 CI와 로컬에서 돌립니다).

```sh
docker build -t ureka-auth:local .
docker run --rm --env-file .env -p 127.0.0.1:8081:8080 ureka-auth:local
curl -fsS http://localhost:8081/healthz
curl -fsS http://localhost:8081/readyz
```

- 컨테이너 안 포트는 8080, 호스트 포트는 8081입니다.
- 단독으로 띄우면 DB·Redis가 없어 `/readyz`가 503입니다. 전체를 함께 띄우는 compose는 `kdt-ureka/ureka-local/docker/compose.yml`에 있습니다.

## Java 21로 직접 실행

```sh
./gradlew bootJar
set -a; source .env; set +a
SERVER_PORT=8081 java -jar build/libs/app.jar
```

`.env`는 `.env.example`을 복사해 채웁니다. 여러 서비스를 한 컴퓨터에서 띄울 때 호스트 포트는 README 기준(auth 8081, chat 8082, content 8083, ops 8084, 추천 8000)입니다. 한 번에 띄우는 스크립트는 `kdt-ureka/ureka-local/run.sh`입니다.

## 테스트

테스트는 Docker 없이 `127.0.0.1:54329`의 PostgreSQL(사용자 `postgres`, 비밀번호 없음, DB `ureka_auth_test`·`ureka_content_test`·`ureka_chat_test`)과 `127.0.0.1:63799`의 Redis를 씁니다. `scripts/test-env.sh start`(그만둘 때 `stop`, 상태 `status`)가 macOS(Homebrew)와 Linux(apt) 모두에서 띄웁니다. PostgreSQL 18·pgvector·Redis가 없으면 스크립트가 설치 명령을 알려 주고 멈춥니다. CI는 service container로 같은 포트를 엽니다.

```sh
./gradlew test
```

API 문서는 `API_DOCS_ENABLED=true`일 때 열립니다. 기준 화면은 API 명세서가 정한 **Scalar `/scalar`**이고, `/swagger-ui/index.html`도 같이 제공합니다(토큰을 넣고 호출해 보기 편합니다). 원본 JSON은 `/v3/api-docs`입니다. `/scalar`는 화면 스크립트를 CDN에서 받으므로 망이 막힌 환경에서는 swagger-ui를 씁니다.

## 환경 변수

| 변수 | 설명 |
|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | PostgreSQL. 스키마 `auth` |
| `REDIS_HOST`, `REDIS_PORT` | Redis |
| `MAIL_HOST`, `MAIL_PORT`, `MAIL_FROM` | SMTP. 로컬은 Mailpit(1025) |
| `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_SMTP_AUTH`, `MAIL_STARTTLS` | SMTP 인증·TLS. 인증 없는 로컬 메일 서버에서만 `false` |
| `JWT_PRIVATE_KEY`, `JWT_PUBLIC_KEY` | RS256 키 쌍 PEM. 개인키는 인증 서비스에만 둡니다 |
| `EMAIL_CODE_SECRET` | 인증 코드 HMAC 키 |
| `COOKIE_SECURE` | HTTPS가 아니면 false |
| `CHAT_SERVICE_URL`, `CONTENT_SERVICE_URL` | 탈퇴 정리 요청(`PUT /internal/v1/subject-cleanups/{id}`)을 보낼 곳. 기본 `http://localhost:8082`, `http://localhost:8083` |
| `OPS_SERVICE_URL` | 비워 두면 탈퇴 정리 대상에서 ops를 뺀다. ops에 정리 요청을 받는 API가 생기면 채운다 |
| `INTERNAL_SERVICE_TOKEN` | chat, content의 `/internal` 호출에 싣는 토큰. 비어 있으면 정리 요청이 거부되어 탈퇴가 끝나지 않고 재시도만 반복 |
| `API_DOCS_ENABLED` | API 문서 공개 여부 |
| `LOG_FORMAT` | 로그 형식. 비우면 JSON. 로컬에서만 `text`를 씁니다([로그](#로그)) |
| `SSO_REDIRECT_BASE_URL`, `SSO_FRONTEND_CALLBACK_URL` | 소셜 로그인의 콜백 주소 앞부분과 결과를 받을 프론트 화면. 브라우저가 보는 주소를 씁니다 |
| `SSO_GOOGLE_ENABLED`, `SSO_NAVER_ENABLED` | 소셜 로그인 켜기/끄기. 기본 `false`. 모든 Pod가 새 버전이 된 뒤에 켭니다 |
| `SSO_LIMIT_IP_PER_MINUTE`, `SSO_LIMIT_IP_PER_DAY` | 같은 IP의 소셜 로그인 요청 제한. 기본 1분 30번, 하루 500번 |
| `SSO_GOOGLE_CLIENT_ID`, `SSO_GOOGLE_CLIENT_SECRET`, `SSO_NAVER_CLIENT_ID`, `SSO_NAVER_CLIENT_SECRET` | 소셜 로그인 제공자 자격. 비어 있는 제공자는 꺼집니다 |

진행 기록은 `docs/PROGRESS.md`, 구현 계획은 `docs/plans`에 있습니다. 소셜 로그인(구글·네이버) 연동 방법은 `docs/sso-integration-guide.md`에 있습니다.

## 로그

로그는 stdout에 JSON 한 줄씩 남깁니다. 칸 이름과 넣지 않는 값은 ureka-docs `guides/로그-기준.md`를 따릅니다.

```json
{"timestamp":"2026-11-27T13:04:59.036Z","level":"INFO","service":"ureka-auth","requestId":"req_58239c17-5219-4424-a09a-85dc46565d50","message":"요청 처리","logger":"com.ureka.common.RequestIdFilter","method":"POST","path":"/api/auth/v1/email-verifications","status":202,"durationMs":4}
```

- 요청 ID는 서버가 만듭니다. 바깥에서 보낸 `X-Request-Id`는 쓰지 않습니다. 서비스끼리의 호출(`/internal` 경로이고 `X-Internal-Token`이 맞음)만 받은 ID를 이어 씁니다. 응답 헤더 `X-Request-Id`와 `meta.requestId`에는 서버가 정한 값이 돌아갑니다.
- 요청이 끝나면 한 줄을 남깁니다. `path`는 실제 경로가 아니라 경로 틀입니다. 헬스체크(`/healthz`, `/readyz`, `/actuator/*`)는 남기지 않습니다.
- 예외는 종류와 코드 위치만 남기고 문구는 남기지 않습니다. DB 오류 문구에 입력값이 섞여 나오기 때문입니다.
- 추가 칸은 `method`, `path`, `status`, `durationMs`만 실립니다. 새 칸이 필요하면 `JsonLogFormatter`의 허용 목록에 더합니다.
- 문장과 값에 이메일, 토큰, `password=…` 같은 모양이 있으면 `[가림]`으로 바꿉니다. 모양으로 찾는 것이라 이름 없이 적힌 비밀번호나 인증 코드는 못 찾습니다. 그런 값은 처음부터 로그에 넘기지 않습니다.
- 한 줄은 UTF-8 바이트로 16KiB를 넘지 않습니다. `message`는 4,000바이트, `error`는 8,000바이트, 나머지 칸은 256바이트에서 자르고 끝에 `…`를 붙입니다.

### 로컬에서 텍스트 로그로 보기

JSON 로그에는 예외 문구가 없어서, 로컬에서 오류 원인을 찾기 어려울 때가 있습니다. 그럴 때만 `LOG_FORMAT=text`를 붙여 띄우면 예전처럼 사람이 읽는 텍스트 로그가 나옵니다. 예외 문구와 스택이 그대로 보이고, 줄마다 요청 ID도 `[req_…]`로 붙습니다.

```bash
LOG_FORMAT=text ./gradlew bootRun
```

| `LOG_FORMAT` | 로그 |
|---|---|
| 없음 또는 `json` | JSON 한 줄 (기본값. 배포 환경과 같음) |
| `text` | 텍스트. 예외 문구가 그대로 나옴 |
| 그 밖의 값 | 서비스가 뜨지 않음 |

- **dev·prod 배포 설정에는 `LOG_FORMAT=text`를 넣지 않습니다.** 예외 문구에 섞인 입력값이 CloudWatch에 남고, JSON이 아니라서 요청 ID로 검색되지 않습니다.
- 변경이 적용됐는지 확인할 때는 변수 없이 띄웁니다. 그때 나오는 JSON이 배포 환경과 같은 모양입니다.

## 협업 및 배포 원칙

### 선택형 JVM 지표 수집

`observability` 프로필에서만 별도 관리 포트(기본 9091)를 엽니다. `METRICS_SCRAPE_TOKEN`은 업무용 `INTERNAL_SERVICE_TOKEN`과 다른 임의의 값으로 준비합니다. 비어 있거나 공백이면 지표 조회를 거부합니다. 헤더 이름은 기존 `X-Internal-Token`을 유지하지만, `/actuator/prometheus`에 싣는 자격은 수집 전용입니다. 수집 토큰을 업무 `/internal` 자격으로 재사용하지 않습니다.

관리 포트의 `/actuator/health`는 기존 probe 동작을 위해 노출을 유지하고 상세 정보는 공개하지 않습니다. 업무 포트·JWT·내부 업무 API 규칙은 바꾸지 않습니다. 배포 Secret과 9091 NetworkPolicy는 별도 GitOps 리뷰 후 연결합니다.

- 작업 브랜치 → PR → main을 사용하며 develop 브랜치는 두지 않습니다.
- dev/prod는 GitOps 환경별 설정으로 구분합니다.
- main 병합은 prod 배포를 뜻하지 않습니다.

