-- ERD v1.1의 auth.actors를 그대로 옮긴다.
-- 기준 SQL: ureka-docs/db/erd-v1.1/06_구조DDL_SQL/01_auth_db_schema.sql (50~68, 224, 233행)
--
-- 이용 주체(actor)는 회원·비회원을 가리지 않는 소유자 ID다. 채팅이 대화·한도·멱등키를
-- 이 ID로 묶기 때문에(chat.conversations.actor_id 등), 비회원도 계정 없이 자기 데이터를
-- 가질 수 있다. 회원은 actor가 만료되지 않고, 비회원은 발급 + guestTokenTtl 뒤 만료된다.

CREATE TABLE auth.actors (
    actor_id         UUID NOT NULL,
    kind             TEXT NOT NULL,
    user_id          UUID DEFAULT NULL,
    guest_token_hash TEXT DEFAULT NULL,
    created_at       TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    expires_at       TIMESTAMPTZ DEFAULT NULL,
    PRIMARY KEY (actor_id),
    UNIQUE (user_id),
    UNIQUE (guest_token_hash),
    CHECK (
        (kind = 'MEMBER' AND user_id IS NOT NULL AND guest_token_hash IS NULL AND expires_at IS NULL)
        OR
        (kind = 'GUEST' AND user_id IS NULL AND guest_token_hash IS NOT NULL AND expires_at IS NOT NULL)
    ),
    CHECK (expires_at IS NULL OR expires_at > created_at)
);

COMMENT ON COLUMN auth.actors.actor_id IS '대화·한도·요청의 공통 소유 ID';
COMMENT ON COLUMN auth.actors.kind IS 'MEMBER / GUEST';
COMMENT ON COLUMN auth.actors.user_id IS 'MEMBER의 회원 FK; GUEST는 NULL';
COMMENT ON COLUMN auth.actors.guest_token_hash IS 'guestToken Bearer 원문의 해시; MEMBER는 NULL';
COMMENT ON COLUMN auth.actors.created_at IS '회원 주체 또는 비회원 최초 발급 시각';
COMMENT ON COLUMN auth.actors.expires_at IS 'GUEST 만료 시각; MEMBER는 NULL';

ALTER TABLE auth.actors ADD FOREIGN KEY (user_id) REFERENCES auth.accounts (user_id) ON DELETE CASCADE;

-- 만료된 비회원 actor를 걷어낼 때 쓴다.
CREATE INDEX app_actors_idx_1 ON auth.actors (expires_at);

-- 이미 있는 계정에도 actor를 만들어 준다. 없으면 기존 회원이 로그인할 때 actor를
-- 찾지 못한다. actor_id는 user_id와 다른 값이어야 하므로(UNIQUE(user_id)가 둘을
-- 분리한 설계다) 새로 만든다.
INSERT INTO auth.actors (actor_id, kind, user_id, created_at)
SELECT gen_random_uuid(), 'MEMBER', a.user_id, a.created_at
FROM auth.accounts a;
