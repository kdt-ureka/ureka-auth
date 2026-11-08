-- ERD v0.0.17의 auth 스키마를 인증 서비스 범위로 옮겼다. username은 아이디 입력 여부가 정해질 때까지 뺐다(PROGRESS.md 참고).
CREATE TABLE auth.accounts (
    user_id           UUID PRIMARY KEY,
    email             TEXT NOT NULL UNIQUE,
    password_hash     TEXT NOT NULL,
    nickname          TEXT NOT NULL UNIQUE,
    email_verified_at TIMESTAMPTZ NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (char_length(nickname) BETWEEN 2 AND 10),
    CHECK (nickname ~ '^[A-Za-z0-9가-힣]+$')
);
CREATE UNIQUE INDEX auth_accounts_nickname_lower_idx ON auth.accounts (lower(nickname));

CREATE TABLE auth.user_roles (
    user_id UUID NOT NULL REFERENCES auth.accounts (user_id) ON DELETE CASCADE,
    role    TEXT NOT NULL CHECK (role IN ('USER', 'ADMIN')),
    PRIMARY KEY (user_id, role)
);

CREATE TABLE auth.email_verifications (
    verification_id  UUID PRIMARY KEY,
    email            TEXT NOT NULL,
    code_digest      TEXT NOT NULL,
    proof_token_hash TEXT UNIQUE,
    status           TEXT NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'VERIFIED', 'INVALIDATED', 'FAILED')),
    failed_attempts  SMALLINT NOT NULL DEFAULT 0 CHECK (failed_attempts BETWEEN 0 AND 5),
    created_at       TIMESTAMPTZ NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    verified_at      TIMESTAMPTZ,
    consumed_at      TIMESTAMPTZ,
    consumed_user_id UUID REFERENCES auth.accounts (user_id) ON DELETE CASCADE,
    CHECK (expires_at > created_at),
    CHECK ((consumed_at IS NULL) = (consumed_user_id IS NULL))
);
CREATE INDEX auth_email_verifications_idx_1 ON auth.email_verifications (email, created_at DESC);
CREATE INDEX auth_email_verifications_idx_2 ON auth.email_verifications (expires_at);

CREATE TABLE auth.term_versions (
    term_version_id UUID PRIMARY KEY,
    term_code       TEXT NOT NULL,
    version         TEXT NOT NULL,
    title           TEXT NOT NULL,
    body            TEXT NOT NULL,
    required        BOOLEAN NOT NULL,
    effective_at    TIMESTAMPTZ NOT NULL,
    change_summary  TEXT,
    UNIQUE (term_code, version),
    UNIQUE (term_code, effective_at)
);

CREATE TABLE auth.user_consents (
    consent_id      UUID PRIMARY KEY,
    event_order     BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    user_id         UUID NOT NULL REFERENCES auth.accounts (user_id) ON DELETE CASCADE,
    term_version_id UUID NOT NULL REFERENCES auth.term_versions (term_version_id) ON DELETE RESTRICT,
    agreed          BOOLEAN NOT NULL,
    recorded_at     TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX auth_user_consents_idx_1 ON auth.user_consents (user_id, term_version_id, event_order DESC);
