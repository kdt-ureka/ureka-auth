-- 소셜 로그인 (AUTH-004). ERD v1.1의 auth.accounts 중 로그인 수단(provider, provider_subject)을 옮긴다.
-- 기준 SQL: ureka-docs/db/erd-v1.1/06_구조DDL_SQL/01_auth_db_schema.sql (auth.accounts)
--
-- 계정은 로그인 수단마다 따로 만든다. 같은 이메일의 일반 계정과 소셜 계정은 합치지 않는다.
-- 소셜 계정은 아이디·비밀번호가 없고, 가입을 끝내기 전(PENDING_SIGNUP)에는 닉네임도 없다.
-- 관리자 계정(kind = ADMIN)은 아이디로 로그인하므로 LOCAL이다.

ALTER TABLE auth.accounts
    ADD COLUMN provider TEXT,
    ADD COLUMN provider_subject TEXT;

-- 지금까지의 계정은 회원도 관리자도 모두 아이디로 로그인한다.
UPDATE auth.accounts SET provider = 'LOCAL', provider_subject = username;

ALTER TABLE auth.accounts
    ALTER COLUMN provider SET NOT NULL,
    ALTER COLUMN provider_subject SET NOT NULL,
    ALTER COLUMN username DROP NOT NULL,
    ALTER COLUMN password_hash DROP NOT NULL;

-- provider를 적지 않고 넣으면 아이디로 로그인하는 계정으로 채운다.
-- 배포 중에는 이 칸을 모르는 이전 버전이 같은 DB에 회원을 넣고, 첫 슈퍼관리자도 SQL로 직접 넣기 때문이다.
CREATE FUNCTION auth.fill_local_provider() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.provider := 'LOCAL';
    NEW.provider_subject := NEW.username;
    RETURN NEW;
END $$;

CREATE TRIGGER accounts_fill_local_provider BEFORE INSERT ON auth.accounts
    FOR EACH ROW WHEN (NEW.provider IS NULL AND NEW.provider_subject IS NULL)
    EXECUTE FUNCTION auth.fill_local_provider();

-- 이메일 중복은 일반 계정끼리만 막는다. 다른 제공자의 같은 이메일은 허용한다.
ALTER TABLE auth.accounts DROP CONSTRAINT accounts_email_key;
CREATE UNIQUE INDEX accounts_local_email_uk ON auth.accounts (email) WHERE provider = 'LOCAL';

-- V8의 검사는 모든 회원에게 이메일·닉네임·인증 시각을 요구해서 소셜 계정을 막는다. 로그인 수단과 가입 상태에 따라 나눠 다시 건다.
ALTER TABLE auth.accounts DROP CONSTRAINT accounts_kind_fields_check;

ALTER TABLE auth.accounts
    ADD CONSTRAINT accounts_provider_subject_key UNIQUE (provider, provider_subject),
    ADD CONSTRAINT accounts_provider_check CHECK (provider IN ('LOCAL', 'GOOGLE', 'NAVER')),
    ADD CONSTRAINT accounts_subject_not_blank_check CHECK (char_length(btrim(provider_subject)) > 0),
    ADD CONSTRAINT accounts_local_fields_check
        CHECK (provider <> 'LOCAL' OR (username IS NOT NULL AND password_hash IS NOT NULL AND (kind = 'ADMIN' OR email IS NOT NULL))),
    ADD CONSTRAINT accounts_local_subject_check CHECK (provider <> 'LOCAL' OR provider_subject = username),
    ADD CONSTRAINT accounts_social_fields_check CHECK (provider = 'LOCAL' OR (username IS NULL AND password_hash IS NULL)),
    ADD CONSTRAINT accounts_active_nickname_check CHECK (status <> 'ACTIVE' OR kind = 'ADMIN' OR nickname IS NOT NULL),
    ADD CONSTRAINT accounts_active_local_verified_check
        CHECK (status <> 'ACTIVE' OR provider <> 'LOCAL' OR kind = 'ADMIN' OR email_verified_at IS NOT NULL),
    ADD CONSTRAINT accounts_member_fields_check
        CHECK (kind <> 'MEMBER' OR (name IS NULL AND NOT password_change_required AND last_login_at IS NULL AND status <> 'DISABLED')),
    ADD CONSTRAINT accounts_admin_fields_check
        CHECK (kind <> 'ADMIN' OR (provider = 'LOCAL' AND email IS NULL AND nickname IS NULL AND email_verified_at IS NULL
            AND name IS NOT NULL AND char_length(name) BETWEEN 1 AND 30 AND status IN ('ACTIVE', 'DISABLED')));

COMMENT ON COLUMN auth.accounts.provider IS 'LOCAL / GOOGLE / NAVER';
COMMENT ON COLUMN auth.accounts.provider_subject IS 'LOCAL은 username, 소셜은 제공자의 불변 사용자 ID';
