-- 약관 본문 4판: 구글 로그인(AUTH-004)에 맞춰 서비스 이용약관과 개인정보 수집·이용 동의를 고친다. 원본은 ureka-docs terms/.
-- 기존 행은 고치지 않고 새 version 행을 추가한다. 3판(V9)에서 바뀐 문장만 replace로 바꾸고 나머지 글은 3판 그대로다.
--  - service: 제5조 1항에 구글 가입 방법을 더한다.
--  - privacy: 1번에 구글 계정 식별값과 가입을 끝내지 않은 계정의 보관 기간을 더한다.
-- effective_at은 배포보다 뒤여야 기존 회원에게 변경 안내가 뜬다(이유는 V9 머리말). 구글 로그인은 이 시각 뒤에 켠다.
INSERT INTO auth.term_versions (term_version_id, term_code, version, title, body, required, effective_at, change_summary)
SELECT '00000000-0000-7000-8000-000000000031'::uuid, term_code, '4', title,
       replace(replace(body, '2026년 12월 20일', '2026년 12월 27일'),
               '이메일로 받은 인증 코드를 확인하면 완료됩니다.',
               '이메일로 받은 인증 코드를 확인하면 완료됩니다. 구글 계정으로 가입할 때는 구글 로그인을 한 뒤 닉네임을 입력하고 이 약관에 동의하면 완료됩니다.'),
       required, '2026-12-27T00:00:00Z'::timestamptz,
       '구글 계정으로 가입하는 방법을 추가했습니다.'
  FROM auth.term_versions WHERE term_code = 'service' AND version = '3'
UNION ALL
SELECT '00000000-0000-7000-8000-000000000032'::uuid, term_code, '4', title,
       replace(replace(replace(body, '2026년 12월 20일', '2026년 12월 27일'),
               E'항목: 아이디, 이메일, 비밀번호, 닉네임, 약관 동의 기록\n',
               E'항목: 아이디, 이메일, 비밀번호, 닉네임, 약관 동의 기록\n구글로 가입하는 경우: 아이디와 비밀번호 대신 구글 계정 식별값(구글이 계정마다 정한 고유 번호)을 받습니다. 이메일은 구글이 제공하는 경우에만 받습니다\n'),
               E'이용에 필요한 안내\n보유 기간: 탈퇴할 때까지\n',
               E'이용에 필요한 안내\n보유 기간: 탈퇴할 때까지. 구글 로그인만 하고 가입을 끝내지 않으면 7일이 지난 뒤 삭제합니다\n'),
       required, '2026-12-27T00:00:00Z'::timestamptz,
       '구글로 가입할 때 받는 정보와 가입을 끝내지 않은 계정의 보관 기간을 추가했습니다.'
  FROM auth.term_versions WHERE term_code = 'privacy' AND version = '3'
ON CONFLICT DO NOTHING;
