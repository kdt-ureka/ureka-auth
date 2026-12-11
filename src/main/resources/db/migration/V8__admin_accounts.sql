-- 관리자 전용 계정 (ADMIN-004·005, API-AUTH-016~023).
-- 관리자 계정은 회원과 같은 표에 두되 kind로 가른다. 아이디·이름·비밀번호만 있고 이메일·닉네임은 없다.
-- 회원 행은 바뀌지 않는다. 새 칸은 기본값으로 채워지고, 회원에게 걸려 있던 필수 조건은 아래 CHECK로 그대로 지킨다.

ALTER TABLE auth.accounts ADD COLUMN kind TEXT NOT NULL DEFAULT 'MEMBER';
ALTER TABLE auth.accounts ADD COLUMN name TEXT;
ALTER TABLE auth.accounts ADD COLUMN password_change_required BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE auth.accounts ADD COLUMN last_login_at TIMESTAMPTZ;

-- 관리자는 이메일·닉네임·이메일 인증 시각이 없다. 칸의 NOT NULL을 풀고, 회원에게는 CHECK로 다시 건다.
ALTER TABLE auth.accounts
    ALTER COLUMN email DROP NOT NULL,
    ALTER COLUMN nickname DROP NOT NULL,
    ALTER COLUMN email_verified_at DROP NOT NULL;

ALTER TABLE auth.accounts ADD CONSTRAINT accounts_kind_check CHECK (kind IN ('MEMBER', 'ADMIN'));

ALTER TABLE auth.accounts DROP CONSTRAINT accounts_status_check;
ALTER TABLE auth.accounts ADD CONSTRAINT accounts_status_check
    CHECK (status IN ('PENDING_SIGNUP', 'ACTIVE', 'WITHDRAWING', 'DISABLED'));

ALTER TABLE auth.accounts ADD CONSTRAINT accounts_kind_fields_check CHECK (
    (kind = 'MEMBER'
        AND email IS NOT NULL AND nickname IS NOT NULL AND email_verified_at IS NOT NULL
        AND name IS NULL AND NOT password_change_required AND last_login_at IS NULL
        AND status <> 'DISABLED')
    OR
    (kind = 'ADMIN'
        AND email IS NULL AND nickname IS NULL AND email_verified_at IS NULL
        AND name IS NOT NULL AND char_length(name) BETWEEN 1 AND 30
        AND status IN ('ACTIVE', 'DISABLED'))
);

COMMENT ON COLUMN auth.accounts.kind IS 'MEMBER(회원) / ADMIN(관리자 전용 계정)';
COMMENT ON COLUMN auth.accounts.name IS '관리자 이름; 회원은 NULL';
COMMENT ON COLUMN auth.accounts.password_change_required IS '관리자가 임시 비밀번호를 아직 안 바꿨으면 true';
COMMENT ON COLUMN auth.accounts.last_login_at IS '관리자의 마지막 로그인 시각; 회원은 NULL';
COMMENT ON COLUMN auth.accounts.status IS 'PENDING_SIGNUP / ACTIVE / WITHDRAWING / DISABLED(관리자 계정을 끔)';

-- 역할에 SUPER_ADMIN을 더한다. V1의 CHECK는 이름 없이 만들어서 정의로 찾아 지운다.
DO $$
DECLARE c text;
BEGIN
  SELECT conname INTO c FROM pg_constraint
   WHERE conrelid = 'auth.user_roles'::regclass AND contype = 'c' AND pg_get_constraintdef(oid) LIKE '%role%';
  IF c IS NULL THEN RAISE EXCEPTION 'user_roles role CHECK constraint not found'; END IF;
  EXECUTE format('ALTER TABLE auth.user_roles DROP CONSTRAINT %I', c);
END $$;

ALTER TABLE auth.user_roles ADD CONSTRAINT user_roles_role_check CHECK (role IN ('USER', 'ADMIN', 'SUPER_ADMIN'));
