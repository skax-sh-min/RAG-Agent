-- 두 버전의 같은 문서 잇기 (DOCUMENT_VERSION_DESIGN §7.1)
--
-- family_id 가 같은 행이 같은 문서의 다른 버전이다. 값은 뜻이 없는 식별자이고 NULL = 잇지 않았다. 사람이 확정한 것만 적는다.
ALTER TABLE doc_registry ADD COLUMN family_id TEXT;

-- 한 버전에 같은 문서는 하나만
CREATE UNIQUE INDEX idx_doc_registry_family ON doc_registry(version, family_id) WHERE family_id IS NOT NULL;
