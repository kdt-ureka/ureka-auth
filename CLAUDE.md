@AGENTS.md

# 작업 기준

## 판단 우선순위 (위가 우선)

1. 규의 최신 지시
2. 기준 문서: 요구사항 v1.0, API 명세서 v1.0, Validation v1.0, **ERD v1.1** (원본은 `ureka-docs`)
3. 이 레포의 코드 구조, 빌드 설정, 린터
4. 공통 컨벤션과 Python 컨벤션 (참고용)
5. 슈퍼파워 스킬은 계획·테스트·검증 절차로만 사용

## 규칙

- 컨벤션이 위 기준과 다르면 상위 기준을 따르고, 차이는 보고만 한다.
- 컨벤션의 "기존 코드 전체 정돈"은 하지 않는다. 이번 변경과 관련된 코드만 고친다.
- 입력 오류는 API 명세서와 Validation 기준 문서의 400을 따른다.
- 레포 구조와 의존성 도구는 현재 레포 기준을 따른다.
- 코드 규칙은 가능하면 린터와 CI로 강제한다. 문서로만 남은 규칙을 완료 조건으로 삼지 않는다.
- 스킬 절차가 문서 기준이나 규의 지시와 다르면 임의로 판단하지 말고 멈춰서 묻는다.
- 미결정 사항은 임의로 구현하지 않는다. 계획에 영향만 적는다.
- push, PR, main 브랜치 커밋은 요청 전까지 하지 않는다.

## 이 레포

Kotlin + Spring Boot 3.5.16 / Kotlin 1.9.25 / Java 21 / Gradle.
Kotlin은 별도 컨벤션이 없으므로 이 레포의 기존 방식을 따른다.
DB 설계의 기준은 `ureka-docs/db/erd-v1.1`이다. 이 레포의 Flyway
(`src/main/resources/db/migration`)는 그 설계를 auth 스키마에 적용한 것이고,
둘이 다르면 ERD가 맞다.
테스트는 PostgreSQL 54329와 Redis 63799가 필요하다. `scripts/test-env.sh start`로 띄운다.
API 문서 화면은 `/scalar`다(`API_DOCS_ENABLED=true`일 때).
