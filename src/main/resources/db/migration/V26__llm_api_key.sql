-- LLM API 키 보관함 — /settings 에서 이름을 붙여 등록하고 프로바이더마다 골라 쓴다(ApiKeyStore · ProviderCatalog).
-- value 는 암호문이다(SecretBox — 암호 키는 DB 밖의 {DATA_DIR}/secret.key). 이름은 그대로 두고 값만 바꿀 수 있다.
CREATE TABLE llm_api_key (
    name       TEXT PRIMARY KEY,
    value      TEXT NOT NULL,
    updated_at TEXT NOT NULL,   -- UTC, DbTimestamp.now()
    updated_by TEXT             -- users.id
);

-- 예전에는 키 셋만 boot_config 에 둘 수 있었다. 암호문과 이름을 그대로 옮긴다 — 설정 파일의 프로바이더가 같은 이름으로 찾는다.
INSERT INTO llm_api_key(name, value, updated_at, updated_by)
SELECT key, value, updated_at, updated_by FROM boot_config
WHERE secret = 1 AND key IN ('OPENAI_API_KEY', 'GEMINI_API_KEY1', 'GEMINI_API_KEY2');
DELETE FROM boot_config WHERE key IN ('OPENAI_API_KEY', 'GEMINI_API_KEY1', 'GEMINI_API_KEY2');

-- 이 프로바이더가 쓸 키의 이름. NULL = 고르지 않음(설정 파일의 키 그대로, 화면에서 추가한 것이면 키 없음).
ALTER TABLE llm_provider_override ADD COLUMN api_key_name TEXT;
