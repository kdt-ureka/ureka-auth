# 인증 서비스 MVP 구현 계획

**목표:** 회원가입부터 로그아웃까지 동작하는 ureka 인증 서비스를 테스트와 함께 완성한다.

**구조:** Spring MVC 단일 서비스. 계정·약관·이메일 인증은 PostgreSQL `auth` 스키마, 리프레시 토큰 계열은 Redis에 둔다. 공통 코드는 `common` 패키지에 모아 나중에 `ureka-common`으로 옮긴다.

**기술:** Kotlin 2.2.21, Java 21, Spring Boot 4.1.2, JPA, Flyway, Redis, nimbus-jose-jwt, BCrypt.

## 전역 제약
- 기준 경로 `/api/v1`, 성공 `{data, meta:{requestId}}`, 실패 `{error:{code,message,details[]}, meta}`
- 입력 오류 `400 COMMON_INVALID_INPUT`, 로그인 실패 `401 AUTH_INVALID_CREDENTIALS` (Validation 문서 우선)
- 액세스 토큰 15분 JWT는 응답 본문, 리프레시 토큰은 HttpOnly 쿠키 + Redis, 7일 미사용 또는 최초 로그인부터 30일 만료, 일회용 회전
- 이메일 코드 숫자 6자리, 5분 유효, 오류 5회 무효, 재발송 60초
- 비밀값은 로그·오류에 남기지 않고 인증·개인정보 응답은 `Cache-Control: no-store`

## 작업
1. 입력 규칙: `InputRules`와 Validation 경계값 테스트.
2. 공통 응답: `ApiResponse`, `ErrorCode`, `ApiException`, 예외 처리, 요청 ID, no-store, 보안 설정.
3. 이메일 인증: API-AUTH-004, 005. 재발송 간격, 만료, 오류 5회, 이전 코드 무효화.
4. 약관과 가입: API-TERMS-001, API-AUTH-003(닉네임), API-AUTH-006. 필수 약관, 중복, 증명 1회 사용, 자동 로그인.
5. 로그인과 토큰: API-AUTH-007, 009, 008. 회전, 재사용 감지, 계열 폐기, 만료.
6. 계정 조회와 탈퇴: API-AUTH-002, API-USER-003, API-USER-006.
7. 전체 검증, PROGRESS.md, 폴더 전달.

## 검토 초점
- 동시에 같은 이메일로 가입: DB 유일 제약으로 하나만 성공하고 409.
- 소비된 리프레시 토큰 재사용: 계열 전체 폐기.
- 대소문자만 다른 닉네임, 이메일: 같은 값으로 보고 409.
- 필드 누락과 미등록 필드, 깨진 JSON: 500이 아니라 400.
- 로그아웃 또는 탈퇴 직후 액세스 토큰: 만료 전이어도 401.
