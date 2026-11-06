-- ERD v1.1: 닉네임 규칙을 Validation 기준문서 v1.0(^[A-Za-z0-9가-힣]{2,10}$, NFC 후 검사)과 맞춘다.
-- 기준 SQL: ureka-docs/db/erd-v1.1/15_v1.0_to_v1.1_migration_auth.sql (내용 동일)
-- 적용 전 위반 행이 없는지 확인한다:
--   SELECT user_id FROM auth.accounts WHERE nickname IS NOT NULL AND nickname !~ '^[A-Za-z0-9가-힣]+$';
DO $$
DECLARE c text;
BEGIN
  SELECT conname INTO c FROM pg_constraint
   WHERE conrelid = 'auth.accounts'::regclass AND contype = 'c'
     AND pg_get_constraintdef(oid) LIKE '%nickname%' AND pg_get_constraintdef(oid) LIKE '%char_length%';
  IF c IS NULL THEN RAISE EXCEPTION 'nickname CHECK constraint not found'; END IF;
  EXECUTE format('ALTER TABLE auth.accounts DROP CONSTRAINT %I', c);
END $$;

ALTER TABLE auth.accounts ADD CONSTRAINT accounts_nickname_format
  CHECK (nickname IS NULL OR (char_length(nickname) BETWEEN 2 AND 10 AND nickname ~ '^[A-Za-z0-9가-힣]+$'));

-- V1의 형식 CHECK는 새 제약에 같은 조건이 들어 있어 중복이다. 기준 SQL에는 없지만 여기서 정리한다.
ALTER TABLE auth.accounts DROP CONSTRAINT IF EXISTS accounts_nickname_check1;
