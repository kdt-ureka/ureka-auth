-- 로그인 아이디를 추가한다. 기존 계정은 사용자 ID로 채운다.
-- UUID의 하이픈은 아이디 규칙에 맞지 않아서 지운 뒤 앞 19자를 쓴다.
ALTER TABLE auth.accounts ADD COLUMN username TEXT;

UPDATE auth.accounts SET username = 'u' || left(replace(user_id::text, '-', ''), 19);

ALTER TABLE auth.accounts
    ALTER COLUMN username SET NOT NULL,
    ADD CONSTRAINT accounts_username_key UNIQUE (username),
    ADD CONSTRAINT accounts_username_format CHECK (username ~ '^[a-z0-9]{4,20}$');
