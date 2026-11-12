-- 회원 탈퇴를 "접수 후 재시도"로 바꾼다 (API-AUTH-009, INT-USER-001, ERD v1.1).
-- 기준 SQL: ureka-docs/db/erd-v1.1/06_구조DDL_SQL/01_auth_db_schema.sql (auth.accounts, auth.withdrawal_*)
--
-- 탈퇴를 누르면 계정을 지우지 않고 WITHDRAWING으로 잠근다. 다른 서비스가 그 회원의 데이터를
-- 다 지웠다고 답한 뒤에야 계정을 지운다. 그 사이의 진행 상태를 아래 두 표(탈퇴 장부)에 둔다.

-- 이미 있는 계정은 모두 가입이 끝난 계정이라 ACTIVE로 채운다. 그 뒤 기본값을 ERD와 같게 돌린다.
ALTER TABLE auth.accounts ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE';
ALTER TABLE auth.accounts ALTER COLUMN status SET DEFAULT 'PENDING_SIGNUP';
ALTER TABLE auth.accounts ADD CONSTRAINT accounts_status_check CHECK (status IN ('PENDING_SIGNUP','ACTIVE','WITHDRAWING'));
ALTER TABLE auth.accounts ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 1;
ALTER TABLE auth.accounts ADD CONSTRAINT accounts_auth_version_check CHECK (auth_version > 0);

COMMENT ON COLUMN auth.accounts.status IS 'PENDING_SIGNUP / ACTIVE / WITHDRAWING';
COMMENT ON COLUMN auth.accounts.auth_version IS '탈퇴 요청이 확정될 때 증가';

-- 탈퇴 한 건의 전체 진행. 끝나면 user_id를 비우고 곧바로 지운다(purge_after = completed_at).
CREATE TABLE auth.withdrawal_requests (
    request_id   UUID NOT NULL,
    user_id      UUID,
    status       TEXT DEFAULT 'PROCESSING' NOT NULL,
    requested_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    completed_at TIMESTAMPTZ,
    purge_after  TIMESTAMPTZ,
    PRIMARY KEY (request_id),
    CHECK (status IN ('PROCESSING','COMPLETED')),
    CHECK ((status='PROCESSING' AND user_id IS NOT NULL AND completed_at IS NULL) OR (status='COMPLETED' AND completed_at IS NOT NULL)),
    CHECK (completed_at IS NULL OR completed_at >= requested_at),
    CHECK ((status='PROCESSING' AND purge_after IS NULL) OR (status='COMPLETED' AND user_id IS NULL AND purge_after IS NOT NULL AND purge_after=completed_at))
);
COMMENT ON COLUMN auth.withdrawal_requests.request_id IS '탈퇴 작업 ID. 대상 서비스에 cleanupRequestId로 보낸다';
COMMENT ON COLUMN auth.withdrawal_requests.user_id IS '처리 중 계정 ID 논리 연결. 계정 삭제 후 NULL로 정리 (삭제 원장을 남기려고 FK를 두지 않는다)';
COMMENT ON COLUMN auth.withdrawal_requests.status IS 'PROCESSING / COMPLETED';
COMMENT ON COLUMN auth.withdrawal_requests.requested_at IS '접수 시각';
COMMENT ON COLUMN auth.withdrawal_requests.completed_at IS '전체 삭제·자격 차단 확인 후 완료';
COMMENT ON COLUMN auth.withdrawal_requests.purge_after IS '전체 완료 즉시 삭제 대상 시각(=completed_at). 처리 중 NULL';

-- 정리해야 할 대상별 상태와 재시도 정보.
CREATE TABLE auth.withdrawal_targets (
    request_id        UUID NOT NULL,
    target_service    TEXT NOT NULL,
    status            TEXT DEFAULT 'PENDING' NOT NULL,
    attempt_count     INTEGER DEFAULT 0 NOT NULL,
    next_attempt_at   TIMESTAMPTZ,
    last_attempted_at TIMESTAMPTZ,
    lease_until       TIMESTAMPTZ,
    last_error_code   TEXT,
    completed_at      TIMESTAMPTZ,
    PRIMARY KEY (request_id, target_service),
    CHECK (target_service IN ('AUTH_REDIS','CHAT','CONTENT','OPS')),
    CHECK (status IN ('PENDING','PROCESSING','RETRY_WAIT','COMPLETED')),
    CHECK (attempt_count >= 0),
    CHECK ((status='COMPLETED') = (completed_at IS NOT NULL))
);
COMMENT ON COLUMN auth.withdrawal_targets.request_id IS '탈퇴 원장';
COMMENT ON COLUMN auth.withdrawal_targets.target_service IS 'AUTH_REDIS / CHAT / CONTENT / OPS';
COMMENT ON COLUMN auth.withdrawal_targets.status IS 'PENDING / PROCESSING / RETRY_WAIT / COMPLETED';
COMMENT ON COLUMN auth.withdrawal_targets.attempt_count IS '전송 시 증가';
COMMENT ON COLUMN auth.withdrawal_targets.next_attempt_at IS '재시도 예정 시각';
COMMENT ON COLUMN auth.withdrawal_targets.last_attempted_at IS '최근 시도';
COMMENT ON COLUMN auth.withdrawal_targets.lease_until IS '중단 worker의 작업 회수 기준';
COMMENT ON COLUMN auth.withdrawal_targets.last_error_code IS '정제된 오류 코드, 민감 원문 없음';
COMMENT ON COLUMN auth.withdrawal_targets.completed_at IS '정리 완료 응답을 받은 시각';

ALTER TABLE auth.withdrawal_targets ADD FOREIGN KEY (request_id) REFERENCES auth.withdrawal_requests (request_id) ON DELETE CASCADE;

-- 한 계정에 진행 중인 탈퇴는 하나뿐이다.
CREATE UNIQUE INDEX withdrawals_one_open ON auth.withdrawal_requests (user_id) WHERE status='PROCESSING';
CREATE INDEX withdrawal_retry_idx ON auth.withdrawal_targets (status, next_attempt_at);
