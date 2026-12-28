-- FIRST_RUN_SETUP_DESIGN §5.3 — 화면에서 넣은 기동 설정. 키는 환경변수 이름 그대로이고 BootSettingCatalog 에 있는 이름만 쓰고 읽는다.
-- BootConfigEnvironmentPostProcessor 가 기동 전에 읽어 systemEnvironment 바로 뒤에 넣는다 — 환경변수가 언제나 이긴다.
CREATE TABLE boot_config (
    key        TEXT PRIMARY KEY,
    value      TEXT NOT NULL,
    secret     INTEGER NOT NULL DEFAULT 0,   -- 1 이면 value 는 암호문(D1, 4단계)
    updated_at TEXT NOT NULL,                -- UTC, DbTimestamp.now()
    updated_by TEXT                          -- users.id
);
