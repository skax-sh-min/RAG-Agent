# UI — 채팅 에이전트 Thymeleaf UI 참조 문서

> 구현 완료. 이 문서는 현재 UI 구조와 운영 참조 가이드입니다.

---

## 1. 기술 스택

| 레이어 | 기술 | 설명 |
|--------|------|------|
| 템플릿 | Thymeleaf + Layout Dialect | `layout/base.html` 공통 레이아웃 |
| CSS | Bootstrap 5 (WebJars 5.3.8) | CDN 없이 번들 — 정확한 버전은 `pom.xml`의 webjars 의존성이 진실 |
| 아이콘 | Bootstrap Icons (WebJars 1.13.2) | |
| 동적 갱신 | HTMX 2.0.11 (WebJars) | JS 없이 서버 fragment 교체 |
| 마크다운 | marked.js 18.4.1 + DOMPurify 3.5.2 (WebJars) | XSS sanitize 후 렌더 — **둘 다 있을 때만** 렌더하고 아니면 평문(CLAUDE.md 규약) |
| LaTeX 기호 | `static/js/markdown-tex-symbols.js` (marked 인라인 확장) | 모델이 쓴 `$\rightarrow$`·`$\le$` 같은 기호 표기를 →·≤ 문자로 그린다. 수식 렌더러(KaTeX 등)는 없다 — 구간 안의 명령이 **전부** 알려진 기호일 때만 바꾸고, 분수·중괄호 같은 구조가 있으면 원문 그대로. 코드 안은 건드리지 않는다. `base.html` 이 marked 바로 뒤에 실어 모든 렌더 지점에 걸리며, 저장된 원문은 바꾸지 않는다 |
| 코드 하이라이트 | highlight.js 11.11.1 (스크립트), 11.12.0 (WebJar CSS) | 스크립트는 `static/js/vendor/highlight.min.js` 로컬 번들, CSS 테마만 WebJar — `sanitize → hljs.highlightElement()` |
| 차트 | Chart.js 4.6.3 (WebJars) | LLM 사용량 일별 히스토리 stacked bar |

---

## 2. 파일 구조

```
src/main/resources/
├── templates/
│   ├── layout/base.html                   # navbar, dark mode toggle, scripts, showToast(),
│   │                                      #   renderMarkdownWithImageMarkers() — [이미지: …] 마커를
│   │                                      #   <img>로 치환해 marked→DOMPurify 렌더하는 전역 유틸(§3.5-bis)
│   ├── chat.html                          # 채팅 페이지 (이전 turn 서버 렌더 포함)
│   ├── documents.html                     # 문서 관리 페이지
│   ├── admin.html                         # 벡터 스토어 관리 (청크 브라우저 + 임베딩 재생성 + 청크 오류 신고 + 지식 제안 검토 + 큐레이션 Q&A
│   │                                      #   + 대화 목록 + DB 백업 + 새 버전 + 검색 진단 수치 + Tool 호출 추적)
│   ├── curated-submissions.html           # 지식 제안 게시판 (등록 폼 + 이미지 업로드 + "내 제안" 목록)
│   ├── impact-job.html                    # 영향도 분석 리포트 (§6.33 4a — `/ui/impact-jobs/{id}`, 진행 중 3초 폴링)
│   ├── admin-change-jobs.html             # 유지보수 요청 폼 + 최근 작업 (§6.33 4b — `/admin/change-jobs`)
│   ├── admin-change-job.html              # 유지보수 수정안 검토·승인 (`/admin/change-jobs/{id}`, 진행 중 3초 폴링)
│   ├── admin-change-review.html           # 수정안 검토 화면 (`/admin/change-jobs/{id}/review`)
│   ├── document-editor.html               # 문서 편집 화면 (`/admin/documents/{docId}/edit`)
│   ├── model-benchmark.html               # 「성능 측정」 창
│   ├── auth/ · setup/wizard.html          # 로그인·가입 · 첫 실행 마법사
│   ├── llm-usage.html                     # LLM 사용량 통계 페이지
│   ├── settings.html                      # 화면 표시(채팅 글자 크기, 브라우저별) + LLM/RAG 설정 조회·핫 수정 페이지
│   └── fragments/
│       ├── message-user.html              # 사용자 메시지 버블
│       ├── message-assistant.html         # 어시스턴트 버블 (메타데이터 포함)
│       ├── message-error.html             # 오류 버블
│       ├── thread-list.html               # 대화 목록 사이드바
│       ├── thread-item.html               # 대화 목록 항목 1건
│       ├── doc-table-body.html            # 문서 목록 tbody (새로고침용)
│       ├── admin-chunks.html              # 청크 테이블 (컬렉션/문서 필터 + 페이지네이션)
│       ├── admin-curated.html             # 큐레이션 Q&A 패널 (펼칠 때 지연 로딩)
│       ├── admin-submissions.html         # 지식 제안 검토 패널 (지연 로딩, 상태 필터)
│       ├── admin-chunk-reports.html       # 청크 오류 신고 대기열(panel) + 청크별 신고 상세·차이 보기(detail) (§10.14, 지연 로딩)
│       ├── admin-retrieval-metrics.html   # 검색 진단 수치 패널 (지연 로딩, 사용자/대화 필터)
│       ├── admin-threads.html             # 대화 목록 패널 + 턴 드릴다운 (§6.25, 지연 로딩)
│       ├── admin-source-table.html        # 출처별 진단 표 — 위 두 패널이 공유
│       ├── admin-agent-tools.html         # Tool 호출 추적 패널 (지연 로딩)
│       ├── change-proposal-card.html      # 유지보수 수정안 카드 1장 (고치기 · 맥락 다시 만들기)
│       ├── doc-images.html                # 「그림 위치」 다이얼로그 내용
│       ├── readiness.html                 # 「준비 상태」 카드 + 모든 화면 위의 알림줄
│       ├── boot-settings.html             # 기동 설정 묶음(카드마다) · 재시작 막대
│       ├── settings-group.html            # 설정 그룹 카드 1장
│       ├── settings-thinking.html         # 생각(추론) 수준 카드
│       ├── time.html                      # UTC 시각 태그 (브라우저가 시간대를 바꾼다)
│       ├── llm-usage-cards.html           # 프로바이더 + 임베딩(EMBEDDING) + orphan(ORPHAN, 삭제 가능) 상태 카드 (30초 자동 갱신)
│       ├── settings-item.html             # 설정 항목 1행(조회 또는 편집 입력 + 저장/기본값 버튼) — HTMX 부분 갱신 대상
│       └── settings-providers.html        # LLM providers 표(활성화 배지 + 관리자 활성/비활성 버튼) — settings.html에 인라인 포함 + 토글 응답 시 테이블 전체 교체
└── static/
    ├── css/app.css                        # 버블·배지·타이핑·반응형(오프캔버스/dvh/16px/44px)
    ├── css/theme.css                      # light/dark CSS 변수
    ├── manifest.webmanifest               # PWA 매니페스트 (이름·아이콘·standalone)
    ├── sw.js                              # 서비스 워커 (NETWORK-FIRST, 오프라인 fallback 전용)
    ├── offline.html                       # 오프라인 fallback 페이지 (자체 완결 정적 HTML)
    ├── icons/icon.svg                     # 앱 아이콘 (SVG, any maskable)
    └── js/
        ├── chat-stream.js                # SSE 스트리밍 클라이언트 (fetch + ReadableStream)
        ├── document-editor.js            # 문서 편집 화면
        ├── admin-task.js                 # 관리 작업의 진행 따라가기 · 로그인 만료 판정
        ├── document-versions.js          # 「버전」 카드의 이름 바꾸기 · 문서 옮기기 · 복사 다이얼로그
        ├── document-names.js             # 이름 바꾸기 뒤 검색용 글을 다시 만드는 진행
        ├── document-history.js           # 문서 이력 다이얼로그 · 되돌리기의 진행
        ├── document-carry.js             # 올리기 전에 이전 파일과 견주기 · 파일 교체
        ├── markdown-tex-symbols.js       # LaTeX 기호 → 문자 (marked 확장)
        └── vendor/highlight.min.js       # 코드 하이라이트
```

---

## 3. 라우팅 (컨트롤러 엔드포인트)

### 3.1 채팅 / 스레드 (ChatController)

| Method | Path | 반환 | 설명 |
|--------|------|------|------|
| GET | `/` | `chat.html` | 새 대화 |
| GET | `/chat/{threadId}` | `chat.html` | 기존 대화 이어하기 (이전 turn 서버 렌더) |
| POST | `/ui/chat` | `fragments/message-assistant` | 질문 전송 (동기 fallback) |
| POST | `/ui/chat/stream` | `text/event-stream` (SseEmitter) | SSE 스트리밍 응답 — `chat-stream.js`가 사용 |
| POST | `/ui/chat/stream/skip-images` | `204` | 현재 스트리밍 중인 턴의 쿼리 시점 이미지 분석(Lazy Vision) 대기를 건너뜀(`threadId` 파라미터) — 턴 전체를 끊는 `/ui/chat/stream`의 abort/중지와는 별개, 아래 §8 참고 |
| GET | `/api/v1/questions/suggest` | JSON 배열 | 질문 입력 중 추천 목록 조회 (`q`, `limit`, `threadId` — 범위 파라미터는 받지 않는다, 항상 shared 기준). 항목마다 `origin`(`thread`/`mine`/`others`/`elsewhere`)이 붙는다 — `threadId`와 같은 대화의 턴이 `thread`이고, 화면은 그 항목만 재사용 대신 **그 질문 위치로 이동**한다. `askedAt` 은 그 턴이 저장된 UTC 순간(ISO-8601, `Z`) — `conversation_turns.created_at` 은 시간대 표시가 없는 UTC 문자열이라 서버가 바꿔 싣는다 |
| POST | `/api/v1/questions/reuse` | JSON | 추천 항목 재사용 시도. 반환 직전 출처 청크 유효성 재검증 후 성공 시 `reused=true`(+ `responseMode`/`directMode` — 원본 턴의 값, 새 턴에도 그대로 저장), 실패 시 `fallback=true`로 일반 질의 전환 신호 반환 |
| POST | `/ui/chat/new` | redirect `/chat/{newId}` | 새 대화 생성 |
| POST | `/ui/chat/summary/precompute` | `202` | 입력창에 첫 글자를 칠 때 발화 — 이전 대화 요약 선계산(콜드스타트 안전망, OPERATOR_MANUAL §6.1) |
| GET | `/api/v1/chunks/{chunkId}` | JSON `{"content"}` / `404` | 출처 배지 클릭 → "원문 보기" 팝업이 부르는 청크 전문(잘리지 않음, 이미지 마커 포함). 관리자 게이트 없음 — 문서·큐레이션은 공유 저장소 |
| POST | `/ui/chunk-reports` | `200 {"status":"created","id"}` / `409 {"status":"duplicate"}` / `400` | 출처 원문 팝업의 **내용 오류 신고**(§10.14) — `chunkId`·`reason`(4종)·`comment`(필수)·`threadId`·`turnId`. 게스트 개방(CSRF 필요). 중복 키는 (청크, 신고자, 대화). 관리자에게는 이 버튼 대신 **청크 수정**이 보이고 `/admin` 편집 화면을 새 탭으로 연다(신고 기록 없음). 관리자 처리는 §3.4 |
| PATCH | `/ui/threads/{threadId}/title` | `fragments/thread-item` | 대화 제목 수정 |
| PATCH | `/ui/threads/{threadId}/routing-mode` | `204` | 대화별 라우팅 모드 저장 |
| DELETE | `/ui/threads/{threadId}` | `200` | 대화 삭제 |
| PATCH | `/ui/threads/{threadId}/turns/{turnId}/feedback` | `204` / `404` | 👍/👎 토글(`feedback=LIKE\|DISLIKE\|NONE`) — §4 좋아요 피드백 |
| DELETE | `/ui/threads/{threadId}/turns/{turnId}` | `204` | 턴 하나(질문+답변) 삭제 — 싫어요 직후 확인 대화상자에서만 호출된다(§ 피드백). 소유권은 피드백 엔드포인트와 같은 `getFeedback(userId, threadId, turnId)` 스코핑이라 남의 턴·없는 턴 모두 `404` |
| PATCH | `/ui/threads/{threadId}/turns/{turnId}/images/exclude` | `204` | 썸네일 확대 모달의 **대화에서 제외** — 그 턴의 그 이미지만 숨김(`turn_image_ref.status`, 파일·색인은 그대로) |
| PATCH | `/ui/threads/{threadId}/turns/{turnId}/sources/exclude` | `204` | 출처 원문 팝업의 **현재 대화에서 이 청크 제거** — 표시 전용(`turn_source_ref` 숨김). 재사용 검증은 계속 그 청크를 본다 |
| POST | `/api/v1/chat` | JSON `ChatResponse` | REST 채팅(블로킹) — 요청·응답 필드는 [USER_MANUAL.md §3](../USER_MANUAL.md) |
| GET | `/ui/threads` | `fragments/thread-list` | 대화 목록 새로고침 |

### 3.2 문서 관리 (DocumentController)

| Method | Path | 반환 | 설명 |
|--------|------|------|------|
| GET | `/documents` | `documents.html` | 문서 관리 페이지 |
| POST | `/ui/documents/upload` | 202 `{"taskId":"..."}` / 409 `{"status":"preflight_warnings","filename","problems":[…]}` | 파일 업로드 수신 → 비동기 인덱싱 시작. 폼 필드 `version`·`tags`·`addImageDescriptions`·`addHeadingNumbers`·`skipLlmCorrection`(`.md` 전용)·`force`·`previous`(`auto`·`none`·문서 ID)·`keep`(앱에서 고친 글을 남길 절, 여러 번)·`replaces`(바꿀 같은 버전의 문서). `.md` + `skipLlmCorrection=true` + `force` 없음이면 코드 펜스 사전 점검에 걸릴 때 **아무것도 저장하지 않고** 409(아래 "LLM 교정 건너뛰기" 참고) |
| POST | `/admin/documents/compare` | `fragments/doc-compare :: result` | 올리기 전에 이전 파일과 견주기(관리자) — 파일·`version`·`addHeadingNumbers`·`replaces` 를 받아 이어받을 문서, 바뀌는 절, 고를 수 있는 절을 그린다. 아무것도 저장하지 않는다. 파일 행 아래에 놓이고 `js/document-carry.js` 가 고른 값을 업로드에 싣는다 |
| GET | `/admin/documents/edition-hint` | `fragments/doc-compare :: ask` / `:: result` / 204 | 고른 파일이 이 버전에 있는 문서를 고친 파일인지 묻기(관리자) — `name`·`version` 만 받고 파일은 받지 않는다(`EditionName`). 이름이 비슷한 문서가 1~3개면 [이 파일로 교체]와 함께 묻고, 없거나 더 많으면 204. `replaces` 를 주면 그 문서를 바꾼다는 안내를 그린다 — 절을 견주지 못하는 PPTX · PDF · TXT 는 `compare` 대신 이것을 부른다 |
| GET | `/ui/documents/progress/{taskId}` | `text/event-stream` (SSE) | 인덱싱 진행 이벤트 (`stage`, `done`, `error`) |
| GET | `/ui/documents/progress/{taskId}/status` | JSON (`IndexingProgressEvent`) | 1회성 상태 조회 — SSE를 새로 열지 않고도 마지막 상태(`buffers`에 있으면 그 이벤트, 워커만 등록돼 있으면 `running`, 둘 다 없으면 `unknown`)를 즉시 확인 |
| POST | `/ui/documents/progress/{taskId}/cancel` | `204` | 진행 중인 업로드/인덱싱 취소(워커 `interrupt()`, §6.16.1) — 관리자 게이트 |
| DELETE | `/ui/documents/{docId}` | `200` | 문서 삭제 |
| GET | `/ui/documents/{docId}/export` | 바이너리(MD/TXT/DOCX, MD+이미지는 ZIP) | 현재 색인된 청크로 문서를 재구성해 다운로드(§ 문서 내보내기, [ADMIN_MANUAL.md §3.3](../ADMIN_MANUAL.md#33-문서-내보내기) 참고) — 관리자 전용 |
| GET / PATCH | `/ui/documents/{docId}/tags/edit`·`/tags/view`·`/tags` | 프래그먼트 | 문서 태그 인라인 편집(편집 폼 / 보기 / 저장 — `doc_registry.tags`·벡터 메타·`chunk_fts.doc_tags` 세 곳을 함께 갱신). 편집·저장은 관리자 게이트, 보기는 게스트 개방 |
| GET / PATCH | `/ui/documents/{docId}/display-name/edit`·`/display-name/view`·`/display-name` | 프래그먼트 | 이름과 개정 번호 편집(`displayName` · `edition` — `edition` 을 보내지 않으면 그대로). 이름은 바로 바뀌고, 검색용 글을 다시 만드는 작업이 시작되면 `HX-Trigger: {"doc-name-task":{"taskId"}}` 로 알린다(`js/document-names.js` 가 따라간다). 다른 작업이 쥔 문서면 409 `RAG-DOC-002` |
| POST | `/admin/document-names/refresh` (`docIds` 없으면 전부) | JSON `{"taskId"}` / `{}` | 옛 이름으로 남은 검색용 글 다시 만들기 — 진행은 `/ui/documents/progress/{taskId}`(`stage=renaming`). 이미 돌고 있으면 그 작업에 더하고 같은 번호를 돌려준다 |
| GET | `/ui/documents/list` | `fragments/doc-table-body` | 문서 목록 새로고침 |
| GET | `/admin/versions` | `fragments/doc-versions :: card` | 「버전」 카드(`DocumentVersionController`, 관리자 전용) — 화면은 `viewerAdmin` 일 때만 부른다(`isAdmin` 은 정식 인증에서 누구에게나 참) |
| GET | `/admin/versions/dialog?action=rename\|move\|copy&from=&to=` | `fragments/doc-versions :: dialog` | 이름 바꾸기 · 문서 옮기기 · 버전 복사 다이얼로그 본문 — `to` 가 있으면(첫 버전 나누기) 미리보기까지 그려서 준다 |
| POST | `/admin/versions/plan` | `fragments/doc-versions :: plan` | 미리보기 — 바뀌는 것 또는 막는 까닭. 아무것도 쓰지 않는다 |
| POST | `/admin/versions/rename` · `/admin/versions/copy` (`from`·`to`) · `/admin/versions/move` (`docIds`·`to`) | `202 {"taskId"}` / `409` ProblemDetail(`detail` = 까닭) | 시작 — 진행은 업로드와 같은 `/ui/documents/progress/{taskId}`(`stage=version`, `message` 가 단계 문구) |
| POST | `/admin/versions/default` · `/admin/versions/delete` (`name`) | `204` + `HX-Refresh: true` / `409` | 기본 버전 바꾸기 · 빈 버전 지우기 — 버전 이름이 화면 여러 곳에 있어 페이지를 새로 그린다 |
| GET | `/admin/versions/check?name=` | `fragments/doc-links :: check` | [기본으로]를 누르면 여는 점검 — 바꾸면 기본 검색에서 빠지는 것. 바꾸기는 그 안의 버튼이 `POST /admin/versions/default` 로 한다 |
| GET / POST | `/admin/versions/links?left=&right=` | `fragments/doc-links :: dialog` | 두 버전의 같은 문서 잇기(`DocumentFamilyController`) — POST 는 `pair`(`왼쪽 id/오른쪽 id`, 여러 개) 또는 `manualLeft`·`manualRight`, `fill`. `HX-Trigger: doc-links-changed` 로 목록과 카드를 새로 읽게 하고, 이름을 채웠으면 `doc-name-task` 도 싣는다 |
| GET / POST | `/admin/documents/{docId}/history` | `fragments/doc-history :: panel` | 문서 이력(`DocumentHistoryController`) — 목록 · 찍기(`label` · `note`). 문서 행의 [이력]이 다이얼로그로 연다. 이름을 고치거나(`POST /admin/document-history/{id}`) 지워도(`DELETE`) 같은 조각을 돌려준다 |
| POST | `/admin/document-history/{id}/restore` | `202 {taskId}` | 되돌리기 — 진행은 `/ui/documents/progress/{taskId}`(`js/document-history.js`). 할 수 없는 까닭은 오류 이벤트의 문장으로 온다 |
| GET | `/admin/documents/diff?left=&right=` | `document-diff.html` | 두 모습을 절로 나란히 — 값은 `doc:<문서 ID>`(지금) 또는 `snap:<번호>`(찍은 것) |
| GET | `/admin/versions/diff?left=&right=` | `version-diff.html` | 두 버전에 이어 둔 문서마다의 수와, 한쪽에만 있는 문서 |
| POST | `/admin/versions/links/remove` (`docId`) | `fragments/doc-links :: dialog` | 끊기 |
| GET | `/admin/versions/links/count?version=` | 글자(`후보 2` / 빈 글자) | 카드의 배지 — 카드를 그린 뒤에 따로 묻는다 |
| GET / POST | `/ui/documents/{docId}/images` · `/ui/documents/{docId}/images/move?target=db\|local` | `fragments/doc-images :: panel` | 행의 **그림** 버튼이 여는 「그림 위치」 다이얼로그 — 이 문서 그림의 위치(디스크/DB)와 개수를 보여 주고 전부 옮긴다(동기 실행). 관리자 전용 |
| GET | `/api/v1/tags` | JSON 배열 | 태그 목록 — `?version`, `?excludeCommon=true`(채팅 칩: 스코프 내 모든 문서에 공통인 태그 제외), `?includeCurated=true`(지식 제안 폼: 큐레이션 태그 합집합) — §4 |
| GET | `/api/v1/versions` | JSON 배열 | 문서 버전 이름(`doc_version`) — 기본 버전이 맨 앞. 채팅의 버전 셀렉터 · 업로드의 버전 목록(새 버전이 생기면 다시 읽는다) · 「적용 버전」 칸(`js/doc-version-scope.js`)이 채운다 |
| GET | `/api/v1/images/{dir}/{file}` · `/api/v1/images/db/{dir}/{file}` | 이미지 / 404 | 답변·출처·편집 화면이 쓰는 그림 — 앞은 디스크, 뒤는 DB 에 둔 문서 그림. 래스터 형식이 아니면 첨부 파일로 내려보낸다 |

> **관리 전용 인증 모드**(`app.auth.management-only=true`, §6.17 B안)에서는 `POST /ui/documents/upload`, `POST /ui/documents/progress/*/cancel`, `DELETE /ui/documents/{docId}`, `PATCH /ui/documents/{id}/tags`, `GET /ui/documents/{id}/tags/edit`, `PATCH /ui/documents/{id}/display-name`, `GET /ui/documents/{id}/display-name/edit`, `GET /ui/documents/{id}/export`, 그리고 REST 쓰기 3종(`POST /api/v1/documents`, `POST /api/v1/documents/sync`, `DELETE /api/v1/documents/{id}`)이 `hasRole("ADMIN")`로 게이트된다(`SecurityConfig.gateDocumentManagement()` — 전체 인증 모드도 같은 목록) — 비로그인은 `/login` 리다이렉트, 관리자 아닌 로그인은 403. `GET /documents`·`GET /ui/documents/list`·태그 조회는 게스트에게 그대로 열려 있다. 자세한 내용은 [OPERATOR_MANUAL.md §9.4.2](../OPERATOR_MANUAL.md#942-관리-전용-인증-management-only) 참고. 내보내기는 읽기 동작이지만 문서 전체를 한 번에 반출하는 벌크 기능이라 이 그룹에 포함됐다.
>
> **인덱싱 진행 스테이지**(`stage` 값): `loading` → `structuring`(TXT만) → `describing_images`(Vision 이미지 분석, "이미지 설명 추가" 체크 시만 — "이미지 분석 중 (N/M)") → `correcting`(DOCX/TXT/MD/PPTX/PDF[비스캔]) → `chunking` → `enriching` → `storing` → `done`/`error`/`cancelled`. 각 이벤트는 `stage`와 함께 `done`/`total`/`filename`/`message`를 실어 나르며, `documents.html`의 `stageHtml`/`STAGE_LABELS`가 단계별 진행률 바와 오류 로그 라벨을 렌더링한다. 상세는 [PIPELINE.md §6.3](PIPELINE.md#63-docx--md--임베딩-db-저장-상세-이미지-포함) 참고.
>
> **연결 재접속 처리**(`IndexingProgressService`): 인덱싱은 (특히 로컬 LLM이 느릴 때) 수 시간까지 걸릴 수 있어, 그 사이 브라우저의 SSE 연결이 끊겼다 재접속하는 일이 드물지 않다. 마지막으로 알려진 상태(진행 중 이벤트 이력 포함)는 **4시간**(코드 상수, 프로퍼티화되어 있지 않음) 보관되므로 재접속 시점에도 실제 결과(`done`/`error`/`cancelled`)를 그대로 재생해 받을 수 있다. 그보다 오래 끊겨 있었다면(4시간 초과) 서버는 조용히 연결만 열어두는 대신 **`unknown`** 종결 이벤트를 즉시 보낸다 — `documents.html`은 이를 실패가 아닌 "상태 확인 불가"(⚠️, 문서 목록에서 직접 확인 권장)로 표시하고, 순차 업로드 루프도 다음 파일로 넘어간다. 이 처리 이전에는 만료된 taskId로 재접속하면 heartbeat만 오갈 뿐 아무 이벤트도 오지 않는 "좀비 연결" 상태로 남아, 화면이 영구히 "처리 중"에 멈추고 이후 파일 업로드까지 함께 멈추는 문제가 있었다(순차 업로드 루프가 그 `await`에서 빠져나오지 못함).
>
> **"소제목 숫자 생성" 체크박스 자동 기본값**(`documents.html`, 순수 클라이언트 로직, 서버 API 변경 없음): 파일을 선택할 때마다(드래그앤드롭·파일 선택창 둘 다 `handleFiles()` 경유) `syncHeadingNumbersCheckbox()`가 재계산한다 — 선택된 파일에 PPTX가 하나라도 있으면 체크 해제, 없으면(PDF 포함) 체크. 파일을 지울 때(`removeFile()`)도 남은 구성 기준으로 다시 계산된다. 이 기본값은 `DocumentIndexer`의 `.pptx` 분기가 체크박스 상태와 무관하게 항상 `addHeadingNumbers=false`를 넘기는 서버 동작(§3.3 [OPERATOR_MANUAL.md](../OPERATOR_MANUAL.md#소제목-숫자-생성-addheadingnumbers) 참고)을 UI에 미리 반영한 것이며, PDF는 `PdfToMarkdownConverter`가 헤딩 자체를 만들지 않아 체크해도 무해하므로 자동 해제 대상에서 제외된다. PPTX와 다른 형식이 같은 배치에 섞이면 업로드가 배치 전체에 값 하나만 전송하는 구조라 `warnIfPptxMixed()`가 토스트 경고를 띄운다(업로드 자체는 막지 않음). 둘 다 기본값 제안일 뿐이라 체크박스는 언제든 수동으로 바꿀 수 있다.
>
> **"LLM 교정 건너뛰기" 체크박스**(`documents.html`, `skip-llm-correction-checkbox`): `.md` 에만 의미가 있어 `syncSkipLlmCheckbox()` 가 파일 선택/삭제 때마다 선택 파일에 `.md` 가 있을 때만 활성화하고, 없으면 해제까지 한다. 기본은 해제. 업로드 옵션 셋은 `uploadFiles(files, version, tags, options)` 의 `options` 객체 하나로 흐르며(`addImageDescriptions`/`addHeadingNumbers`/`skipLlmCorrection`/`force`), `uploadWithProgress()` 가 XHR 응답 `409` + `status=preflight_warnings` 를 받으면 `formatFencePreflight()` 로 `/admin` 재인덱싱과 같은 모양의 `confirm()` 을 띄우고, [확인]이면 `{...options, force: true}` 로 자기 자신을 다시 불러 같은 `resolve`/`reject` 에 잇는다. [취소]는 `err.cancelled=true` 로 거부해 행이 "⏹ 취소됨"으로 남는다(서버는 아무것도 저장하지 않았다). 다른 409 는 `isFencePreflight()` 가 거르므로 일반 오류 경로로 간다. 서버 동작은 [OPERATOR_MANUAL.md §3.3 LLM 교정 건너뛰기](../OPERATOR_MANUAL.md#llm-교정-건너뛰기-skipllmcorrection-md-전용) 참고.
>
> **문서 내보내기 다이얼로그**(`documents.html`, `openExportDialog()`/`runExport()`): 행의 **내보내기** 버튼(`fragments/doc-table-body.html`, `th:if="${isAdmin}"`)을 누르면 형식(MD/TXT/DOCX 라디오, 기본 MD)과 옵션(그림 설명 태그 제외 — 기본 켬, 소제목 번호·목차 추가 — 기본 끔) 선택 모달이 뜬다. 파일명이 `.pptx`로 끝나면 소제목 번호·목차 체크박스가 `disabled`되고 이유가 `form-text`로 표시된다(서버의 PPTX 제외 규칙을 UI에 미리 반영 — §3.3의 소제목 번호 체크박스 자동 해제와 같은 패턴). **내보내기** 클릭 시 `fetch()`로 `GET /ui/documents/{docId}/export`를 호출해 응답을 `Blob`으로 받아 `<a download>`로 저장한다 — `location.href` 이동 대신 `fetch`를 쓴 이유는 실패 시(예: `IllegalArgumentException` → 400) 브라우저가 오류 페이지로 넘어가는 대신 `ProblemDetail` JSON의 `detail`을 읽어 토스트로 보여주기 위해서다. 다운로드 파일명은 `Content-Disposition` 헤더에서 RFC 5987 `filename*=UTF-8''...` 형식을 우선 파싱하고(한글 파일명 대응), 없으면 `filename="..."` 폴백을 쓴다.

### 3.3 운영 / LLM 사용량 (OperationsController)

| Method | Path | 반환 | 설명 |
|--------|------|------|------|
| GET | `/llm-usage` | `llm-usage.html` | LLM 사용량 페이지 |
| GET | `/ui/llm-usage/cards` | `fragments/llm-usage-cards` | 카드 HTMX 자동 갱신(30초). 채팅 프로바이더 + 임베딩(제목 `embed`, `EMBEDDING` 배지, 모델명은 본문 — 표·차트도 같은 이름) + orphan(설정에 없는 채팅 프로바이더 이름, `ORPHAN` 배지 + 삭제 버튼) 카드 포함 |
| DELETE | `/admin/llm-usage/{provider}` | `fragments/llm-usage-cards` | orphan 프로바이더의 누적 사용 기록 삭제. `/admin/**` 경로 아래 있어 `ROLE_ADMIN` 전용(no-auth 모드는 관리자 자동 인증 상속) — 컨트롤러는 `OperationsController` 소속, 경로만 admin 네임스페이스 |
| GET | `/api/v1/llm/ping` | JSON `{"available","ok","deep","checkedAt","providers":[{"name","model","reachable","latencyMs","modelListed","modelState","circuitBlockedSeconds","inference","error","ok"}]}` — 전부 통과면 200, 하나라도 실패면 503 | 로컬 LLM 생사 확인. `?deep=true` 면 `max_tokens=1` 완성을 실제로 보낸다(서버는 살았는데 엔진이 죽은 경우를 잡는 유일한 검사). 라우터·브레이커를 우회하는 날것의 HTTP 라 결과가 상태를 바꾸지 않는다. `baseUrl` 은 관리자 응답에만 실린다 |
| GET | `/ui/threads/{threadId}/turns/{turnId}/extras` | JSON `{"clarifiedQuestion","followUps":[…]}` 또는 204 | 답변 뒤 보강(다듬은 질문·추가 질문)을 `?waitMs`(기본 20000, 서버 상한 25초) 동안 기다렸다 돌려준다(`PostAnswerService.awaitExtras`). 대상이 아니던 턴·설정 꺼짐·아직 없음·마지막 답변이 아닌 턴·남의 턴은 전부 204 — 화면이 하는 일이 같고, 남의 턴이라고 알려 주지 않는다. 대화를 다시 열 때는 `waitMs=0` — 기다림이 없으면 저장된 추가 질문(`thread_follow_up`)이 나온다 |
| GET | `/api/v1/llm/concurrency` | JSON `{"available":true,"inUse":N,"capacity":N,"blockedSeconds":N,"llm":S,"embedding":S}`(`S` = `UNKNOWN`·`OK`·`DOWN`·`NOT_CONFIGURED`) 또는 `{"available":false}` | 헤더의 **LLM 동시성** 표시가 폴링하는 REST 엔드포인트. `role=LOCAL, priority=1`(우선 처리 계층 — MICRO_TEXT 전용 `priority=0` 소형 모델은 제외)이면서 등록됐고 런타임에 끄지 않았고 **닿지 않는 것으로 확인되지 않은** 프로바이더들의 concurrency 합계가 `capacity`, 실제 사용 중인 permit 수가 `inUse`. 그런 프로바이더가 하나도 없으면 `available=false`만 반환(다른 필드 생략) — 로컬 LLM이 없는 배포에서는 지표 자체가 무의미하므로 |

REST API: `GET /api/v1/llm/usage`, `GET /api/v1/llm/usage/history?days=N` — 둘 다 임베딩·orphan 항목 포함(상세는 [OPERATOR_MANUAL.md](../OPERATOR_MANUAL.md) 참고)

> **네비게이션 바 상태 표시**(`layout/base.html`, 모든 페이지 공통 헤더): 우측 상단에 **API 상태**(`#api-status`)와 그 옆 **LLM 동시성**(`#llm-concurrency`, `LLM: {inUse}/{capacity}` — 서킷 브레이커가 프로바이더를 막고 있으면 `LLM: 차단 중 {blockedSeconds}s` 로 바뀌고 툴팁이 `GET /api/v1/llm/ping` 을 가리킨다: `3/3`(바쁨)과 "방금 실패해서 재시도를 기다림"은 운영자의 반응이 다르다) 두 지표가 나란히 표시된다. LLM 앞의 점(`#llm-dot`)은 로컬 LLM 과 임베딩을 합친 것이다 — 초록(둘 다 됨) · 노랑(임베딩을 못 씀) · 빨강(로컬 LLM 을 못 씀) · 회색(모름), 툴팁에 둘의 상태가 따로 나온다. 닿는 서버가 하나도 없으면 숫자 대신 `연결 안 됨`. API 상태는 페이지 로드 시 `GET /api/v1/health`를 딱 1회만 확인하고 이후 재확인하지 않는 반면, LLM 동시성은 `setInterval`로 위 엔드포인트를 **~3초마다** 재조회해 값을 갱신한다 — 이 문서의 다른 폴링(HTMX `hx-trigger="every Ns"`)과 달리 재사용할 만한 3초 간격 폴링이 기존에 없어 `base.html` 자체의 순수 JS `fetch`+`setInterval`로 새로 구현했다. 응답이 `available:false`면 `.d-none`으로 엘리먼트 자체를 감춘다(값이 없는데 `0/0`처럼 표시되는 것을 방지) — `fetch` 실패 시에도 동일하게 숨김 처리된다.
>
> **헤더 알림 배지 2종**(`layout/base.html`, 지식 제안 게시판): 네비의 **지식 제안** 링크 옆에 작성자 본인의 미확인 처리 건수(`#my-submission-badge` ← `GET /curated/submissions/unread-count`), **관리자** 링크 옆에 검토 대기 건수(`#pending-submission-badge` ← `GET /admin/submissions/pending-count`)가 빨간 배지로 붙는다. 둘 다 **60초 폴링**이며(위 LLM 동시성 지표의 3초와 달리 게시글은 초 단위 신선도가 불필요) 0건이면 `.d-none`으로 감춘다. 관리자 배지는 `isAdmin`일 때만 렌더링되고, 폴링 스크립트는 **엘리먼트가 있을 때만** 시작하므로 비관리자 브라우저에서는 요청 자체가 나가지 않는다. 로그인 직후 첫 폴링이 바로 실행되므로 "관리자가 로그인하면 알림"이 함께 충족된다.
>
> **`inUse`가 채팅 요청만이 아니라 임베딩 활동·서킷브레이커 차단까지 반영한다**: `inUse`는 채팅 동시성 게이트 사용량 + `EmbeddingConcurrencyTracker`(인덱싱·검색 임베딩 in-flight 카운터, 채팅 게이트와 완전히 별개의 `EmbeddingModel` 데코레이터 체인이라 이게 없으면 임베딩 중에도 항상 0으로 보였다) + `BackgroundLlmConcurrencyTracker`(인덱싱·백그라운드 LLM 호출 — 역시 채팅 게이트 밖)를 합산하고, `capacity`를 넘지 않게 clamp된 값이다(임베딩 동시성은 `EMBED_MAX_CONCURRENT_BATCHES` 등 별도 한도라 합산 결과가 capacity를 초과할 수 있음). 서킷브레이커로 차단된 로컬 프로바이더는 `capacity`에는 그대로 남되 전체 용량이 `inUse`로 집계된다(제외되는 게 아니라 "완전 포화"로 표시됨). `inUse`가 `capacity`에 도달하면(즉 값이 같아지면) 헤더 스크립트가 숫자에 Bootstrap `text-danger`+`fw-bold`를 토글해 굵은 빨간 글씨로 강조한다.

### 3.3-bis 채팅 입력 추천 UI

`chat.html` 입력 영역에 `#question-suggest-box`가 표시되며 추천 범위는 항상 shared로 동작한다.

- 입력값이 2글자 이상이면 220ms 디바운스로 `/api/v1/questions/suggest`를 호출한다(`limit=20`, 목록 상자는 220px에서 스크롤). `q` 는 입력의 **앞 200자**만 보낸다(`SUGGEST_MAX_QUERY_CHARS` — 서버 `QuestionReuseService` 의 상수를 인라이닝하고 서버도 같은 값으로 자른다): GET 이라 입력 전문을 실으면 긴 붙여넣기가 Tomcat 의 요청 줄 한도(8KB)를 넘어 400 이 난다. 매칭은 서버가 한다 — `QuestionKeywords`가 의문·기능어·조사·어미를 뺀 내용어(최대 6개)를 뽑고 그 전부가 든 질문을 찾는다(어순·대소문자 무관); 내용어가 없으면 입력 전체 부분 일치로 폴백. 폼의 hidden `threadId`를 함께 보내고, 서버는 그 값으로 항목의 **출처**(`origin`)를 가른다.
- 항목 앞에 출처 배지가 붙는다 — **현재 대화**(`thread`, 파랑·↑) / **내 대화**(`mine`, 초록) / **다른 사용자**(`others`, 회색) / **다른 대화**(`elsewhere`, 회색). 마지막 것은 `guest-identity=shared`처럼 모든 방문자가 한 id를 쓰는 배포용이다 — 그 id로는 내 것과 남의 것이 같아서, 그대로 "내 대화"로 표시하면 남이 물은 질문까지 전부 내 것으로 뜬다(`QuestionReuseService.originOf()`). 목록 순서는 현재 대화 → 내 대화 → 그 외, 그 안에서 최신순(SQL `ORDER BY`)이고, 같은 질문이 여럿이면 그 순서의 첫 항목만 남는다.
- **항목 오른쪽 끝에 날짜**(`.suggest-date`, `YY-MM-DD`, 보는 사람의 시간대 — `suggestDate()` 가 `askedAt` 을 로컬 날짜로 바꾼다; `title` 에 `YYYY-MM-DD HH:mm`). UTC 문자열을 그대로 날짜로 자르면 KST 에서 오전 9시 전에 물은 질문이 하루 앞 날짜로 뜬다. `askedAt` 이 없으면 날짜를 그리지 않는다.
- **목록이 좁으면 배지가 이모지로 바뀐다**(📍 현재 대화 · 🙋 내 대화 · 👥 다른 사용자 · 💬 다른 대화 — 배경색 없이). 기준은 뷰포트가 아니라 **목록 자신의 폭**이다: `#question-suggest-box` 가 `container: suggest / inline-size` 이고 `@container suggest (max-width: 479.98px)` 에서 바꾼다. 사이드바가 768px 이상에서 펼쳐지므로 뷰포트로 재면 768px 창의 목록(441px)이 767px 창의 목록(735px)보다 좁은데도 넓은 모양을 받는다. 글자(`.suggest-origin-text`)는 지우지 않고 화면에서만 감춰 화면 낭독기가 계속 읽는다. 375px 실측: 글자 배지에 날짜만 더하면 질문 폭이 242→187px 로 줄어 항목마다 한 줄씩 늘었고, 이모지 + 날짜는 224px 로 줄 수가 예전과 같았다.
- **현재 대화 항목의 클릭은 재사용이 아니라 이동이다** — 같은 대화에 같은 답변을 한 번 더 붙일 이유가 없으므로, `jumpToThreadQuestion()`이 그 질문 버블(`.user-turn[data-turn-id]`, 없으면 `data-question` 원문 일치 중 마지막)로 질문 내비게이션과 같은 `qnavJumpTo()`로 스크롤·강조하고 입력 텍스트는 그대로 둔다. 서버 쪽도 이 항목에는 재사용 자격 조건(싫어요·S/C 모드·Direct 제외·활성 출처·출처 청크 검증)을 걸지 않는다 — 이동 대상은 그 조건과 무관하다. 그래서 `data-turn-id`가 세 렌더 경로 모두에 심긴다: 서버 렌더(`turn.id`), 스트리밍(`chat-stream.js`가 `done`의 `turnId`를 `#user-turn-{bubbleId}`에 스탬프), 재사용 버블(`appendReusedTurn()` — 이 경로는 예전엔 `.user-turn` 표식 자체가 없어 새로고침 전까지 질문 내비게이션에도 안 잡혔다).
- 나머지 항목의 클릭은 `/api/v1/questions/reuse`를 호출하며 `turnId`, `threadId`, `version`을 보낸다(범위 파라미터는 없다 — 항상 shared 기준).
- 재사용 성공(`reused=true`)이면 페이지 새로고침 없이 사용자 버블 + 어시스턴트 버블을 즉시 렌더링하고 provider 배지에 `db-reuse`를 표시한다. 질문 버블의 두 글자 표기는 **응답의 `responseMode`/`directMode`**(= 원본 답변이 만들어진 모드·검색 축, 서버가 새 턴에 그대로 저장한 값)로 그린다 — 폼에 지금 선택된 모드가 아니다(그렇게 그리면 새로고침 뒤 서버 렌더와 어긋난다).
- 서버는 턴을 저장하기 **전에** `threadMetaService.getOrCreate()`로 대화 행을 보장한다 — HTMX·SSE 경로와 같은 순서다. 예전에는 이 경로만 그것을 빠뜨려, 재사용 답변이 **새 대화의 첫 메시지**일 때 `thread_meta` 행이 없어 사이드바에 뜨지 않고 제목 생성도 건너뛰었으며, `/chat/{threadId}`를 다시 열면 `meta == null`이라 턴을 아예 싣지 않아 **대화가 사라진 것처럼** 보였다(일반 메시지를 한 번 보내야 나타났다).
- 재사용 실패(`fallback=true`)면 토스트 안내 후 질문 입력창에 질문을 채워 일반 질의를 바로 전송한다.
- Direct 모드로 답한 턴은 좋아요 여부와 무관하게 추천/재사용 후보에서 빠진다 — 근거 청크가 없어 재사용 검증(`validateTurn()`)이 성립하지 않고, 좋아요는 지식 제안을 여는 신호이지 재사용 자격이 아니다. 판정은 원본 행 기준이라 옛 재사용 턴도 원본이 Direct면 빠진다. 현재 대화의 Direct 턴은 이동 대상으로 여전히 뜬다.
- 활성 출처가 하나도 없는 턴(검색을 돌리지 않았거나 출처 전부가 무효화된 턴)은 추천 SQL이 미리 빼고, 검증에 떨어진 후보는 서버가 10분간 기억해 다음 입력에서 검증 없이 건너뛴다 — 재사용 클릭(`/reuse`)은 그 캐시를 보지 않고 늘 새로 판정한다.
- `Esc`, 전송(Enter), blur 시 추천 목록을 닫는다.

### 3.4 벡터 스토어 관리 (AdminController)

접근 제어는 인증 모드에 따라 다르다:
- 전체 인증(`app.auth.enabled=true`) — `ROLE_ADMIN` 으로 로그인(가입만 한 계정은 403)
- 평문 no-auth(`app.auth.enabled=false`, `app.auth.management-only=false`) — `/admin/**`에 관리자 자동 주입
- 관리 전용 인증(`app.auth.management-only=true`, §6.17 B안) — 게스트 자동 주입 없이 실제 로그인 필요

**chroma·sqlite-vec 두 백엔드 모두** 동작하며, sqlite-vec에선 "collection" 식별자가 version 문자열이다.

| Method | Path | 반환 | 설명 |
|--------|------|------|------|
| GET | `/admin` | `admin.html` | Vector Store 상태 카드 + 컬렉션/버전 목록(왼쪽)·문서 레지스트리(오른쪽) 한 줄 + 청크 패널(전체 폭) |
| GET | `/admin/chunks` | `fragments/admin-chunks :: table` | 컬렉션(또는 버전)·docId별 청크 페이지네이션 |
| GET | `/admin/chunks/{chunkId}/detail` | JSON | 청크 텍스트·메타데이터 (편집 패널) |
| GET | `/admin/chunks/{chunkId}/link?collection=` | JSON `{"link":"MD\|DIVERGED\|DOCUMENT_DIVERGED\|NO_MD\|NONE"}` | 이 청크가 변환 MD 와 이어져 있는가 — 편집 패널이 저장하기 전에 알린다 |
| POST | `/admin/chunks/{chunkId}` (JSON `{text, metadata, base, chunkOnly, confirmed}`) | `202` `{done:"MD", taskId, …}` / `200` `{done:"CHUNK\|META\|NOTHING\|CONFIRM", …}` / `409`·`422`·`423` 평문 사유 | 청크 저장(`ChunkEditController` → `ChunkScreenService`). 변환 MD 와 이어진 청크의 본문은 MD 까지 함께 바꾼다(진행은 `/ui/documents/progress/{taskId}`). `CONFIRM` = 다른 청크도 바뀌므로 확인받은 뒤 `confirmed` 로 다시 보낸다. `422` = MD 로 옮길 수 없는 수정 — 사유를 보이고 `chunkOnly` 로 다시 보낼지 묻는다. `base` 는 `/detail` 의 `textHash`. 메타데이터는 `excerpt_keywords`·`chunk_context` 두 키만 저장본 위에 병합(`AdminService.mergeEditableMeta()`), 큐레이션 청크는 그 둘도 거부 |
| POST | `/admin/chunks/{chunkId}/reindex` | `200` / `404` | **이 청크만 재인덱싱** — body `{"regenerateKeywords": true\|false}`. id 보존 upsert + FTS 재색인; 큐레이션 청크는 서버가 `doc_type`으로 갈라 `CuratedQaService.reembedRow()`(행 단위)로 보낸다(ADMIN_MANUAL §4.5) |
| DELETE | `/admin/chunks/{chunkId}?collection=&chunkOnly=&confirmed=&renumber=` | 위와 같음 | 청크 삭제 — 변환 MD 와 이어진 청크면 MD 에서도 지운다. **`confirmed` 가 없으면 지우지 않고** 무엇이 바뀌는지만 돌려준다(`CONFIRM`). 지우면 뒤 제목의 번호가 어긋날 때만 `numbering`(`{headings, chunks, from, to}`)이 실리고, 화면은 브라우저 확인 창 대신 `#deleteChunkModal` 로 번호도 다시 매길지 묻는다(`renumber=true`) |
| POST | `/admin/chunk-images` (multipart `file`) · `/admin/chunk-images/markers` · `/admin/chunk-images/edit` | JSON `{"path","url"}` · `[{"index","path","url","exists","unconvertible","described","description"}]` · `{"text","markers","warning"}` | 청크 편집 패널의 **「이미지」 패널**(그림 추가·교체·삭제·설명 생성, `AdminChunkImageController` → `ChunkImageService`/`ChunkImageEditor`). 업로드는 `images/chunks/{해시}.ext` 에 저장하고 경로만 돌려준다; `markers`·`edit`(`action` = `insert`/`replace`/`remove`/`describe`)은 **본문 텍스트를 받아 바뀐 본문을 돌려줄 뿐 저장하지 않는다** — 저장은 청크의 「저장」 하나(규칙을 JS 가 아니라 서버에 둔 이유: JS 테스트 하네스가 없다). 전부 `/admin/**` 라 `ROLE_ADMIN` 전용 |
| GET / POST | `/admin/chunk-images/overwrite-info?path=` · `/admin/chunk-images/overwrite`(multipart `path`·`file`) | JSON `{path, format, documents, answerRefs, hasOriginal}` · `{path, bytes, version}` | 그림 행의 📋 **붙여넣기로 내용 바꾸기** — 문서에서 뽑은 그림(png·jpg·gif)의 이름은 두고 내용만 바꾼다. 먼저 이 그림을 쓰는 문서·과거 답변 수를 보여 주고, 바꾸면 **즉시 저장**된다(재색인 없음). 감사 `chunk.image_overwrite` |
| GET | `/admin/embedding-rebuild` | JSON `Status` | **임베딩 재생성 카드**(sqlite-vec 전용 — `EmbeddingRebuildController`, 백엔드가 chroma 면 빈이 없다) 상태 — `tableDimension`·`configuredDimension`·`dimensionMismatch`·`totalChunks`·`vectorCount`·`missingVectors`(청크 수 − 벡터 수, 불일치면 청크 전부)·`running`·`job`(`state` RUNNING/DONE/CANCELLED/FAILED, `mode`, `phase`, `total`·`done`·`skipped`·`failed`, `failures`(최대 20개 예시)). 페이지를 열 때 한 번, 작업이 도는 동안만 2초마다 호출된다 |
| POST | `/admin/embedding-rebuild/start?mode=rebuild\|resume` | JSON `Status` / 400 / 409 | `rebuild` = 벡터 테이블을 지우고 설정 차원으로 다시 만든 뒤 전체 재임베딩, `resume` = 벡터 없는 청크만(테이블 차원이 설정과 다르면 400). 알 수 없는 mode 는 400, 이미 도는 작업이 있으면 409. 감사 로그 `admin.embedding-rebuild.start` |
| POST | `/admin/embedding-rebuild/cancel` | JSON `Status` | 중단 요청 — 지금 청크 하나까지 끝내고 멈춘다(스레드를 끊지 않는다). 감사 로그 `admin.embedding-rebuild.cancel` |
| GET | `/admin/update` | JSON `Status` | **새 버전 카드**와 `/settings` 「앱 관리」 카드가 읽는 상태(`UpdateController`, 관리자 전용). 확인·받기·설치는 앱이 아니라 **app-launcher** 가 하고 앱은 그 답을 옮긴다(30초 캐시, `?fresh=true` 면 캐시 없이 — 재시작을 따라가는 화면이 쓴다) — `mode`(`OK` · `OFF` 연동 꺼짐 · `UNMANAGED` 런처가 띄운 앱이 아님 · `CONFIG_ERROR` · `UNREACHABLE`) · `message` · `appId` · `launcherUrl` · `fetchedAt` · `update`(`current`·`latest`·`available`·`notes`·`checkedAt`·`checkError` · `job`(`version`·`stage`·`waitingSince`·`waitReason`·`waitDeadline`) · `lastResult` · `lifecycleOperation`(처리 중인 재시작·중지 — `operation`·`stage`·`waitingSince`·`waitReason`·`waitDeadline`, 런처 0.3.0+) · `lastLifecycleResult`(`operation`·`status`·`waitReason`·`finishedAt` …) · `canCheck`·`canApply`·`canRestart`) |
| POST | `/admin/update/check` | JSON `Status` / 409 · 429 · 503 | 런처에게 지금 새 버전을 확인하게 한다. 런처의 400·409·429 는 그대로, 401·403·404 는 409, 그 밖은 503 이고 사유가 `detail` 에 실린다(적용·취소·재시작도 같다). 감사 `admin.update.check` |
| GET | `/admin/update/available` | JSON `{available, version}` | 관리 메뉴 `NEW` 배지가 60초마다 읽는 최소 응답 |
| POST | `/admin/update/apply?version=X` | JSON `Status` / 400 / 409 | 런처에 업데이트를 요청한다 — `version` 은 화면이 본 최신 버전 그대로(없으면 400). 채팅 답변·인덱싱 등 진행 중인 작업이 있으면 런처가 끝나기를 기다린다(`job.waitReason`). 감사 `admin.update.apply` |
| POST | `/admin/update/cancel` | JSON `Status` | 기다리는 중인 업데이트를 취소한다. 감사 `admin.update.cancel` |
| POST | `/admin/update/restart` | JSON `{restarting, delaySeconds}` | 이 앱만 다시 띄워 달라고 요청한다(런처 설정 `app-api.allow-restart` 필요, 약 5초 뒤 — 런처 0.3.0 부터는 정지 확인이 끝나기를 기다린 뒤). 감사 `admin.app.restart` |
| POST | `/admin/update/restart/cancel` | JSON `Status` / 409 | 정지 확인을 기다리는 **이 앱이 요청한** 재시작을 취소한다(앱은 그대로 돈다). 기다리는 것이 없거나 런처 관리자가 요청한 것이면 409. 감사 `admin.app.restart.cancel` |
| GET / POST | `/admin/update/connection` · `/admin/update/connect` | JSON `{state, canConnect, message, code, launcherUrl, nextAttemptAt}` | 런처 자동 등록의 상태와, 지금 한 번 더 묻기(「런처 접속」 버튼, 최대 10초 기다림). 감사 `admin.launcher.connect` |
| GET / POST | `/admin/db-backup` · `/admin/db-backup/run` | JSON `Status` | **DB 백업 카드** — `enabled`·`cron`·`zone`·`keep`·`dir`·`running`·`last`·`backups`(이름·크기·시각). `run` 은 지금 한 번 뜬다. 감사 `admin.db-backup.run` |
| GET | `/admin/agent-tools?days=14` | `fragments/admin-agent-tools :: panel` | **Tool 호출 추적 카드**(처음 펼칠 때 로딩) — 기간은 1·7·14·30·90일 중 가까운 값으로 맞춘다. 읽기 전용 |
| POST | `/admin/registry/reconcile-chunks` | JSON `{"checked","fixed"}` | 문서 레지스트리의 청크 수를 벡터 스토어 실측으로 다시 세어 맞춘다(문서 레지스트리 카드의 **청크 수 재계산** 버튼, 완료 후 `location.reload()`) |
| POST | `/admin/documents/{docId}/reindex[?force=true]` | 202 `{"taskId":"..."}` / 409 `{"status":"preflight_warnings","docId","editedChunks","problems":[{line,kind,message}]}` | 저장된 MD로 재인덱싱 (DOCX/TXT/MD/PPTX/PDF 전용, 스캔 PDF 제외 — 스캔 PDF는 MD 변환 없이 OCR로 바로 인덱싱되어 재사용할 MD 파일이 없다). 진행률은 업로드와 **같은** `GET /ui/documents/progress/{taskId}` SSE를 그대로 쓴다(위 §3.2 재접속 처리도 동일 적용) — `admin.html`의 `subscribeReindexProgress()`는 연결 오류 시 즉시 포기하지 않고 최대 5회까지 재시도하며, `unknown` 종결 이벤트를 받으면 "새로고침하여 확인" 경고로 표시한다 |
| GET | `/admin/curated` | `fragments/admin-curated :: panel` | §10.10 — 큐레이션 Q&A 패널 지연 로딩 프래그먼트. `offset`(기본 0)·`limit`(기본 20, 20/50/100) 쿼리 파라미터로 페이지네이션. `/admin` 페이지 자체는 이 데이터를 조회하지 않고, 카드를 처음 펼칠 때만(`<details>` `toggle` 이벤트) HTMX로 호출되며, 이후 페이지 이동·페이지당 건수 변경은 `loadCurated()`(페이지 레벨 JS, plain fetch)가 같은 엔드포인트를 다시 호출함 |
| GET | `/admin/curated/{id}/detail` | JSON | §10.10 — 큐레이션 Q&A 항목의 질문·답변·요약·키워드 조회 (편집 패널) |
| POST | `/admin/curated/{id}` | `200` / `404` | §10.10 — 큐레이션 Q&A 수정 → 재임베딩 1회. body `{"question","answer","summary","keywords"}` 전부 선택(보낸 값만 반영, `CuratedQaService.updateEntry()`). 저자와 무관하게 관리자가 어떤 항목이든 편집 가능 |
| POST | `/admin/curated/{id}/suggest-question` | `200 {"question"}` / `204` | 편집 패널의 **본문으로 구체화** — 본문에서 더 구체적인 질문을 `MICRO_TEXT` 1콜로 **제안만** 한다(`CuratedQuestionSuggester`). 저장은 [적용]→[저장]을 눌러야 일어난다 |
| DELETE | `/admin/curated/{id}` | `200` | §10.10 — 큐레이션 Q&A 강제 삭제(비활성화+de-index). 좋아요 주체의 동의 없이도 관리자가 제거 가능(모더레이션). 사용자 제안에서 온 행이면 **같은 제안의 모든 청크가 함께** 내려간다(전부/전무) |
| GET | `/admin/retrieval-metrics` | `fragments/admin-retrieval-metrics :: panel` | 3단계 — 턴별 검색 진단 수치 패널 지연 로딩(`offset`/`limit`, 기본 20). **읽기 전용**이며 사용자 스코프가 아니다(배포 전체의 검색 동작을 보는 운영자 뷰, `/admin/**`의 ROLE_ADMIN 게이트 상속). §6.25로 `userId`·`threadId` 필터가 추가됐다 — 둘은 **배타**라 `threadId`가 오면 서버가 `userId`를 떨군다(한 대화는 소유자가 한 명이므로 둘을 함께 들면 원인이 화면에 없는 빈 목록이 나온다) |
| GET | `/admin/retrieval-metrics/turns/{turnId}/sources` | `fragments/admin-source-table :: standalone` | §6.25 — 한 턴의 출처별 진단 표. 대화 목록 패널의 드릴다운이 지연 로딩하며, 진단 패널의 **상세**와 같은 프래그먼트를 쓴다 |
| GET | `/admin/threads` | `fragments/admin-threads :: panel` | §6.25 — 전 사용자 대화 목록 지연 로딩. `userId`(소유자 필터)·`sort`(`RECENT`/`TURNS`/`REUSED`)·`offset`·`limit`. `sort`는 닫힌 enum으로 파싱된다(`ORDER BY`는 바인드 파라미터가 될 수 없어 알 수 없는 값은 `RECENT`로 떨어진다) |
| GET | `/admin/threads/{threadId}/turns` | `fragments/admin-threads :: turns` | §6.25 — 그 대화의 턴 목록(드릴다운). **답변 전문은 실리지 않는다** — 응답 레코드에 `answer` 필드 자체가 없다 |
| GET | `/admin/threads/{threadId}/delete-preview` | JSON | §6.25 — 삭제 확인 대화상자의 숫자(제목·소유자·턴 수·재사용됨·진단 수·큐레이션 수). 렌더된 행이 아니라 **클릭 시점**에 다시 읽는다 |
| DELETE | `/admin/threads/{threadId}` | JSON `{deleted,turnCount,curatedRetracted}` / `404` | §6.25 — 대화 삭제. **thread id만 받는다**(소유자는 서버가 PK로 조회 — `userId`를 받으면 남의 대화를 지정하는 파라미터가 된다). 큐레이션 회수 → 기록 삭제 → `thread_meta` 순이며 `admin.thread.delete` 감사 기록. 벌크 삭제 없음 |
| GET | `/admin/threads/turns/{turnId}/content` | JSON `{question,answer,askedAt,responseMode}` / `404` | §6.25 — 답변 원문 열람. **호출 자체가 `admin.thread.read` 감사 이벤트**를 남기며, 내용이 실제로 나갈 때만 기록한다(없는 턴은 404이고 열람이 아니다) |
| GET | `/admin/submissions` | `fragments/admin-submissions :: panel` | 지식 제안 검토 패널 지연 로딩. `status`(기본 `pending`, `all`=전체)·`offset`·`limit` 파라미터. 큐레이션 패널과 동일한 `<details>` + `toggle once` 패턴 |
| GET | `/admin/submissions/pending-count` | JSON `{"count":N}` | 검토 대기 건수 — 헤더 배지·카드 pill이 60초마다 폴링. **`/api/v1/**`이 아니라 `/admin/**` 아래**에 둔 이유는 아래 참고 |
| GET | `/admin/submissions/{id}/detail` | JSON | 제안 전문(제목·본문·태그·작성자·상태·예상 청크 수) — 검토 오프캔버스 채우기용 |
| POST | `/admin/submissions/{id}/approve` | `200 {"curatedId":N}` / `400` / `409` | 임베딩 실행. body의 `title`/`body`/`tags`는 관리자 수정본(생략 시 작성자 원문 유지). 이미 처리된 제안이면 409, 이미지 개수 상한 초과면 400(메시지 포함 — UI가 서버 문구를 그대로 토스트로 띄운다). **본문에 이미지가 있으면 이 요청이 이미지 수만큼의 Vision 호출을 동기로 기다린다**(설명이 임베딩되는 텍스트의 일부여야 해서 배경으로 미룰 수 없다) — 그동안 `임베딩 실행` 버튼은 잠기고 스피너로 바뀐다 |
| POST | `/admin/submissions/{id}/reject` | `200` / `409` | 거부 — body의 `reason` 필수(작성자에게 전문 노출) |
| GET | `/admin/chunk-reports` | `fragments/admin-chunk-reports :: panel` | §10.14 — 청크 오류 신고 대기열 지연 로딩(`offset`/`limit`). **행 단위는 신고가 아니라 청크**(배지 숫자 = 그 청크에 모인 신고 수) |
| GET | `/admin/chunk-reports/open-count` | JSON `{"count":N}` | 헤더 배지·카드 pill 60초 폴링 — **열린 신고를 가진 청크 수** |
| GET | `/admin/chunk-reports/chunks/{chunkId}` | `fragments/admin-chunk-reports :: detail` | 그 청크의 신고 전부 + 신고 시점 원문 스냅샷 ↔ 현재 내용(줄·낱말 단위 차이, `ChunkDiff`) + 수정/삭제 여부. 편집기는 없고 **청크 편집 열기**가 기존 오프캔버스를, **문서에서 고치기**가 문서 편집 화면을 신고된 자리에서 연다 |
| POST | `/admin/chunk-reports/chunks/{chunkId}/resolve` | `200 {"closed":N}` / `409`(열린 신고 없음) | 「처리 완료」 — 그 청크의 열린 신고를 전부 닫는다(청크 자체는 건드리지 않음). 감사 `chunk.report.resolve` |
| POST | `/admin/chunk-reports/chunks/{chunkId}/reject` | `200 {"closed":N}` / `409` | 「반려」 — body `{"reason"}` 필수. 감사 `chunk.report.reject` |
| POST | `/admin/chunk-reports/chunks/{chunkId}/propose` | 리다이렉트 `/admin/change-jobs/{id}` | 신고 상세의 **수정안 만들기** 폼 — 대상이 그 청크 하나인 유지보수 작업을 시작한다(§3.5-ter). 이미 도는 작업이 있으면 `?error=busy`, 입력이 틀리면 `?error=invalid` |

> 상태 카드는 `AdminService.vectorStoreView()` → `VectorStoreAdminView`. 백엔드별 표시 차이는 [OPERATOR_MANUAL.md §7.1](../OPERATOR_MANUAL.md) 참고.
>
> **큐레이션 Q&A 카드**(`/admin` 하단, §10.10): 기본적으로 접힌 `<details>` 카드이며, 처음 펼칠 때만(`hx-trigger="toggle once"` → `GET /admin/curated`) 승인된 큐레이션 항목을 최신순으로 조회해 표시한다 — `AdminController.adminPage()`는 더 이상 `curatedQaService.listActive()`를 즉시 호출하지 않으므로 `/admin` 페이지 로드 자체는 이 조회를 하지 않는다. 페이지당 건수는 20/50/100 중 선택(기본 20 — `AdminController.curatedPanel()`의 `limit` 기본값), 이전/다음 버튼으로 페이지 이동한다(`CuratedQaRepository.findAllActive(offset, limit)`) — 이전의 고정 상한 50건·페이지네이션 없음 방식에서, 큐레이션 항목이 계속 쌓여도 패널이 무거워지지 않도록 청크 목록과 동일한 페이지네이션 UI로 전환됐다. 편집(연필 아이콘)은 저장 시 자동 재임베딩되는 점이 위 청크 편집과 다르다 — 청크 편집은 원본 벡터를 그대로 유지하지만, 큐레이션 Q&A 편집은 검색 정확도가 목적이라 항상 재임베딩된다. **편집 오프캔버스는 청크 편집과 동일한 조건·동일한 렌더러로 좌측 미리보기 컬럼을 띄운다**(화면 폭이 `MD_PREVIEW_2COL_MIN_WIDTH`(`layout/base.html`) 이상일 때만, `renderChunkPreview()` → `renderMarkdownWithImageMarkers()`, 입력 200ms 디바운스) — 큐레이션 답변은 표·코드블록·이미지 마커를 포함한 마크다운이 그대로 검색 근거가 되므로 원문만 보고 고치면 서식이 깨진 것을 알아채기 어렵다. 좁은 화면은 기존 단일 컬럼 그대로다. 질문 앞에 노란 ⚠ 배지가 보이면 `embed_status='failed'`(전체+핵심 섹션 재시도 모두 실패, `CuratedQaService.tryEmbedWithFallback()`) — 해당 항목은 검색에 전혀 반영되지 않고 있다는 뜻이며, 답변을 편집해 저장하면 재시도된다. 저자에게는 같은 사실이 `/curated/submissions`의 자기 제안 옆 경고로 뜬다(백그라운드 임베딩이 몇 초 뒤 실패하는 구조라 실시간 토스트는 없고, 다음 페이지 로드 시 표시) — §10.11 이 채팅 쪽 배지를 없앤 뒤로 그 자리가 여기다. 상세는 [ADMIN_MANUAL.md §5.2](../ADMIN_MANUAL.md#52-큐레이션-qa-관리-1010) 참고.

> **검색 진단 수치 카드**(`/admin` 최하단, 3단계): 같은 `<details>` 지연 로딩 구조(`hx-trigger="toggle once"` → `GET /admin/retrieval-metrics`). 턴 한 줄에 **시각·질문·대화·사용자·응답모드·최고 유사도·사용/검색 개수**를 보여주고, **상세**를 누르면 그 턴의 출처별 4개 수치(유사도·검색기여·축별 순위·응답참여)가 펼쳐진다 — 그 표는 대화 목록 패널과 공유하는 `fragments/admin-source-table`이다. 채팅의 배지는 그 순간만 보이므로, `SEARCH_RRF_KEYWORD_WEIGHT`·`SEARCH_SIMILARITY_THRESHOLD` 같은 값을 조정하려면 **여러 턴에 걸친 경향**을 봐야 한다는 것이 이 패널의 존재 이유다.
> - **사용/검색** 열(`3/8`)이 이 패널에서 가장 볼 만한 수치다 — 검색된 출처의 절반 이상이 답변에 반영되지 않으면 ⚠가 붙는다(topK 과다 또는 프롬프트 문제 의심).
> - 값이 `-`인 칸은 0이 아니라 **측정 안 됨**이다(벡터 축에 없던 청크, 확장 실패 폴백 턴 등).
> - **시각은 보는 사람의 시간대로 표시된다**(§6.25) — 저장은 UTC이고, 서버는 `<time class="utc-time" datetime="…Z">`(`fragments/time`)로 내보내며 `layout/base.html`의 `localizeTimes()`가 바꾼다(마우스를 올리면 원래 UTC 값). 이 패널·대화 목록·큐레이션·지식 제안·청크 신고·문서 목록·DB 백업 카드·`/settings` 생각 수준 카드가 전부 같은 규칙이다. 예전에는 서버가 KST로 고정 변환했고(`KstDateFormat`), 그 전에는 UTC를 로컬인 양 찍어 대화 목록의 `최종 활동`과 실측 9시간 어긋났다. JS가 돌지 않으면 'UTC'를 붙인 값이 보인다.
> - **사용자·대화 필터는 배타다** — 대화 필터가 걸리면 사용자 select가 잠기고 해제 가능한 칩(`대화: {제목} ✕`)이 뜬다. 필터를 걸면 목록과 `전체 N턴` 배지가 **함께** 움직인다(페이지네이션 버튼은 크기 기반이라 개수만 어긋나도 아무것도 안 깨지고, 그래서 발견이 늦는다). `대화` 열을 누르면 그 대화로 좁혀지고, 반대 방향은 대화 목록의 `진단` 버튼이다.
> - **응답 모드 `C` 턴의 `사용/검색`은 `해당 없음`이다** — 창의 평가기가 인용 문서(`usedDocs`)를 묻지 않아 응답 참여도가 구조적으로 0이라, `0/8`로 그리면 검색 실패로 오독된다.
> - 페이지네이션·필터 JS(`loadRetrievalMetrics()`/`applyMetricsUserFilter()`/`filterMetricsByThread()`/`clearMetricsThreadFilter()`)는 큐레이션 패널과 **같은 이유로** `admin.html` 페이지 레벨에 있다 — 재조회가 plain `innerHTML` 삽입이라 프래그먼트 내장 `<script>`는 실행되지 않는다. 현재 필터 상태는 JS 변수가 아니라 **렌더된 DOM**(사용자 select 값, 칩의 `data-metrics-thread-id`)에서 읽는다 — 패널 전체가 매번 교체되므로 서버가 돌려준 마크업이 언제나 최신이다.
> - 기록은 `conversation_turns.retrieval_metrics`(JSON blob — 컬럼은 Flyway V4)에서 읽으며, **수치를 가진 턴만** 목록에 오른다(meta/Direct/DB 재사용 턴은 빈 행으로 끼지 않는다). 읽기는 모르는 필드를 무시하도록 명시적으로 관대하게 파싱한다 — 이 행들은 자신을 쓴 코드보다 오래 살아남으므로, `SourceRef`에 필드가 하나 추가됐다고 과거 기록 전체가 안 읽히면 안 된다.

> **대화 목록 카드**(`/admin`, 검색 진단 수치 카드 바로 위, §6.25): 같은 `<details>` 지연 로딩 구조(`hx-trigger="toggle once"` → `GET /admin/threads`). **전 사용자**의 대화를 한 줄씩 보여준다 — `최종 활동 · 제목 · 사용자 · 턴 · 진단 · 재사용함 · 재사용됨 · 피드백` + `상세`/`진단`/`삭제`.
> - **재사용 열이 둘인 이유**: `재사용함`은 이 대화가 과거 답변을 재사용한 횟수, `재사용됨`은 **이 대화의 답변이** 다른 턴에서 재사용된 횟수다. 삭제 버튼 옆에서 읽어야 할 값은 후자다 — 지우면 그 턴들이 전부 `"참조 원문 삭제됨"`이 되므로 0보다 크면 ◆ 표시가 붙는다.
> - `진단` 열은 검색이 실제로 돈 턴 수다. 턴 수와 크게 벌어지면(⚠) 재사용·Direct 위주의 대화라는 뜻이다.
> - 상단 요약 스트립은 **배포 전체 기준**이라 아래 목록을 걸러도 움직이지 않는다. 여기 `소속 대화 없는 턴 N건`이 뜨면 `thread_meta` 행 없이 남은 턴이 있다는 뜻 — 목록 쿼리가 구조적으로 볼 수 없는 상태라 숫자로만 알린다(`/admin/registry/reconcile-chunks`와 같은 성격의 정합성 표시).
> - `app.auth.guest-identity=shared` 이면 전 방문자가 하나의 게스트 id를 공유해 목록이 사용자 한 명으로 뭉친다 — "한 명이 썼다"로 오독하지 않도록 패널이 그 이유를 배너로 밝힌다.
> - **상세**는 그 대화의 턴 목록(시각·질문·모드·경로·피드백)을 지연 로딩한다. `경로` 배지가 `재사용`/`Direct`/`검색`으로 이 턴이 무엇을 했는지 알려주고, `검색`인 턴에만 **출처** 버튼이 붙어 진단 패널과 같은 표를 편다. **원문** 버튼은 질문·답변 전문을 오프캔버스로 여는데, 그 호출이 `admin.thread.read` 감사를 남긴다(목록 자체에는 답변이 실리지 않는다 — [ADMIN_MANUAL.md §4.8](../ADMIN_MANUAL.md#48-대화-목록--전-사용자-대화-조회삭제-625) 참고).
> - **삭제**는 되돌릴 수 없고 남의 대화에까지 닿으므로, 확인 문구의 숫자를 렌더된 행이 아니라 **클릭 시점에 서버에서 다시 읽는다**(`delete-preview`). 대가가 있는 줄만 조건부로 붙는다 — 큐레이션 0건·재사용됨 0건이면 그 줄이 아예 없다(늘 "0건 회수"를 보여주면 정작 값이 있을 때의 경고가 묻힌다). 삭제 후에는 행 하나를 빼지 않고 목록 전체를 다시 그린다(요약·전체 개수·페이지 경계가 모두 움직인다).
> - 표에 `min-width`가 걸려 있다 — 고정 폭 열 합계가 좁은 창의 테이블 폭을 다 먹으면 유연 열(제목)이 `max-width:0`(말줄임 관용구) 때문에 몇 px로 눌린다. 넘치는 만큼은 `.table-responsive`가 가로 스크롤로 흡수한다.

> **카드 순서**: `/admin` 하단은 **청크 오류 신고 → 지식 제안 검토 → 큐레이션 Q&A → 대화 목록 → DB 백업 → 새 버전 → 검색 진단 수치 → Tool 호출 추적** 순이다. 앞의 둘은 관리자의 조치를 기다리는 대기열(열린 건수 pill 이 붙는다)이다. 뒤의 둘은 조치 대기열도, 반영 확인용도 아닌 분석·운영 뷰라 아래에 두고, 서로 드릴다운하는 짝이라 붙여 놓는다(대화 행 → 그 대화의 진단, 진단 행 → 그 대화). 앞쪽은 관리자의 조치를 기다리는 대기열(검토 대기 pill이 붙는다)이고, 뒤쪽은 이미 반영된 것을 확인·회수하는 용도라 열어볼 일이 드물어 최하단에 둔다.

> **지식 제안 검토 카드**(`/admin` 하단, 큐레이션 Q&A 카드 바로 위) — 사용자 화면의 **지식 제안**(`nav.submissions`)과 같은 이름을 쓴다. 예전에는 이 카드만 "청크 추가 제안"이라 같은 기능이 화면마다 다른 이름으로 불렸다: 같은 `<details>` 지연 로딩 구조(`hx-trigger="toggle once"` → `GET /admin/submissions`)이며, 카드 제목 옆에 검토 대기 건수 pill(`#submission-pending-pill`)이 붙는다(0건이면 `.d-none`). 기본 필터는 `pending` — 상태 드롭다운으로 등록 완료/반려/철회됨/전체 전환. 행의 아이콘을 누르면 검토 오프캔버스(`#submissionReviewOffcanvas`)가 열려 제목·태그·본문을 **전문 그대로** 보여주고 수정한 뒤 **임베딩 실행**/**거부**할 수 있다 — 승인된 본문이 곧 답변 프롬프트의 검색 컨텍스트가 되므로 본문을 잘라 보여주지 않고, 일괄·자동 승인 버튼도 없다([ADMIN_MANUAL.md §6.2](../ADMIN_MANUAL.md#62-지식-제안-검토-61) 참고). 본문 영역은 **원문/미리보기 탭**으로 전환되며 미리보기는 `marked` → `DOMPurify.sanitize()`를 거친다(사용자가 작성한 마크다운을 관리자 화면에서 렌더하므로 sanitize가 필수). 오프캔버스 상단에는 **승인 시 몇 개 청크로 나뉘는지**(승인 후에는 실제 생성 개수)가 표시된다 — 본문 길이 제한이 없어진 대신 `ChunkSplitter`가 분할하기 때문. 페이지 레벨 JS(`loadSubmissions()`/`openSubmissionReview()`/`approveSubmission()`/`rejectSubmission()`)는 큐레이션 패널과 같은 이유로 `admin.html`에 둔다.
>
> **`pending-count`가 `/api/v1/**`이 아닌 이유**: 관리 전용 인증 모드(§6.17)에서 `/api/v1/**`은 CSRF 예외 + 게스트 개방이라 거기 두면 검토 대기 건수가 누구에게나 노출된다. `/admin/**` 아래 두면 `ROLE_ADMIN` 게이트를 그대로 상속한다.
>
> **청크 목록 컬럼**(`fragments/admin-chunks :: table`): ID·텍스트 미리보기·크기·파일명·페이지/슬라이드·챕터·키워드·**수정일시**(`xl` = 1200px 이상에서만, 칸이 좁으면 날짜/시각 두 줄)·작업. **파일명**은 청크 메타데이터가 아니라 **문서 레지스트리의 표시 이름**이다(`AdminController.chunks()` 가 `docLabels` — doc_id → `DocumentInfo.displayLabel()` — 를 내려주고, 레지스트리에 없는 큐레이션 청크만 메타데이터 `filename` 으로 되돌린다). **수정일시**는 `edited_at`(관리자 편집)과 `collected_at`(인덱싱·청크 재인덱싱) 중 더 최신 값이다(`ChunkRow.lastModifiedAt()`). **챕터** 열은 `MetaKey.CHAPTER_NO`(H2~H6 헤딩 기반 계층 번호, 예: `1.5.3`)를 보여주며, "0"(프롤로그·PPTX·스캔 PDF — 실제 챕터 없음)이면 빈 칸으로 표시된다 — [§4 출처 Hover 미리보기](#출처-hover-미리보기)의 인용 라벨 로직과 동일한 컨벤션.
>
> **청크 목록 페이지네이션·정렬**: 페이지당 건수는 20/50/100 중 선택(기본 20 — `AdminController.chunks()`의 `limit` 기본값), 필터 폼의 드롭다운 변경 시 `offset=0`으로 다시 조회한다. 정렬은 `doc_id` → `MetaKey.CHUNK_INDEX`(인덱싱 시 부여되는 0-based 문서 내 위치) 순 — 두 백엔드 모두 문서 원본 순서 그대로 표시된다(청크 id 순서 아님). sqlite-vec는 `ORDER BY doc_id, json_extract(metadata,'$.chunk_index'), spring_doc_id`로 DB에서 정렬하고, Chroma는 `get()`에 서버 측 정렬이 없어 매치 전체(최대 `AdminService.CHUNK_FETCH_CAP`=10,000건)를 가져와 애플리케이션에서 정렬 후 페이지네이션한다.
>
> **문서 레지스트리 페이지네이션은 이 카드만 클라이언트 측이다**: 페이지당 5/10/20/50건(기본 10, 선택은 `localStorage['adminRegistryPageSize']`에 저장) + 이전/다음. 다른 패널(청크·큐레이션·대화 목록·제안)은 `offset`/`limit`을 서버에 보내 프래그먼트를 갈아끼우지만 레지스트리는 두 가지가 다르다: ① 목록이 이미 `DocRegistry`의 인메모리 맵 전체이고 `admin.html`에 통째로 렌더돼 있어 서버로 다시 다녀와도 줄일 질의가 없다(다른 패널은 DB를 페이지 단위로 읽는다), ② 이 카드에는 청크 삭제 후 청크 수 제자리 갱신(`doc-chunks-<docId>`)·재인덱싱 SSE 진행 표시·`setRegistryBusy()`가 얽혀 있어 프래그먼트로 빼면 그 배선을 전부 다시 해야 한다. 그래서 `applyRegistryPage()`가 `<tr>`을 보이고 숨기기만 한다 — 모든 행이 DOM에 남으므로 그 배선은 그대로 동작하고, 뒤집어 말하면 **이 페이징은 화면을 줄일 뿐 초기 응답 크기를 줄이지 않는다**(레지스트리가 아주 커지면 그때 서버 측으로 옮길 일이다). 두 가지 함정: `setRegistryBusy(false)`의 버튼 일괄 해제가 페이지 경계에서 비활성이어야 할 이전/다음까지 되살리므로 해제 직후 `applyRegistryPage()`를 다시 부르고, 페이지 크기를 저장하는 이유는 청크 수 재계산·재인덱싱이 끝나면 `location.reload()`가 돌기 때문이다(`offset`은 저장하지 않는다 — 목록이 인덱싱 시각 내림차순이라 새 문서 하나로 순서가 밀린다).
>
> **청크 필터/페이지네이션 JS는 `admin.html`(페이지 레벨)에 있다, `fragments/admin-chunks.html`이 아니라**: 예전엔 프래그먼트 자체의 `<script>`에 `applyDocFilter`/`applyLimitFilter`/`loadChunks`를 정의했는데, `loadChunks()`가 다음 페이지 응답을 `#chunk-panel.innerHTML = html`로 삽입한다 — 브라우저는 `innerHTML` 대입으로 들어온 `<script>`를 실행하지 않으므로, 문서 레지스트리의 **청크 보기**(`loadChunksByDoc()`, 이것도 plain `innerHTML`)로 패널에 먼저 진입하면 이 함수들이 아예 정의되지 않아 다음 버튼·페이지당 건수 변경이 조용히 무반응이었다(컬렉션(버전) 목록 버튼의 `hx-swap`은 스크립트를 실행하므로 그 경로로 먼저 들어오면 우연히 동작했다 — 진입 경로에 따라 동작 여부가 갈리는 버그). 지금은 세 함수 모두 상시 로드되는 `admin.html` 스크립트에 있어 진입 경로와 무관하게 항상 정의돼 있고, 현재 컬렉션 값은 Thymeleaf 인라인 JS 대신 청크 카드 루트의 `data-collection` 속성에서 읽는다(`currentChunkCollection()`) — DOM 속성은 삽입 방식과 무관하게 항상 반영되기 때문. 큐레이션 Q&A 패널의 `loadCurated()`/`applyCuratedLimitFilter()`도 같은 이유로 처음부터 `admin.html`에 둔다.
>
> **재인덱싱 사전 점검**(`AdminController.reindexFromMd()`, `force=false`일 때): 작업을 시작하기 전에 읽기 전용으로 (a) 저장된 MD의 코드 펜스 결함(`RagService.checkReindexFenceHealth()` → `MarkdownCorrectionService.findFenceProblems()`, 줄 번호·종류·설명)과 (b) 변환 MD 에 없는 편집을 가진 청크 수(손으로 쓴 요약·키워드, 청크에만 저장한 본문 — `MetaKey.EDITED_AT`, `AdminService.countEditedChunks()`)를 확인하고, 하나라도 있으면 409 로 돌려준다 — `admin.html`의 `reindexFromMd()`는 1차 요청을 `force` 없이 보내고, 409면 `formatReindexWarnings()`(펜스 문제는 최대 10건 나열)로 `confirm()` 한 번을 띄운 뒤 [확인]이면 `force=true`로 재요청한다(`postReindex(docId, force)`). 두 경고를 한 대화상자에 합치는 이유는 연달아 두 번 물으면 확인을 습관적으로 누르게 되기 때문. 서버 동작은 [ADMIN_MANUAL.md §4.4](../ADMIN_MANUAL.md#44-md-재인덱싱-흐름) 참고.
>
> **재인덱싱 시 수행 작업**(`DocumentIndexer.reindexFromMd()`) — 챕터 번호 재계산뿐 아니라 전체 파이프라인을 다시 돈다: 존재하지 않는 이미지 참조(`[이미지: ...]`) 제거 → 소제목 번호 재계산(PPTX 제외) → 마크다운 후처리(`MarkdownCorrectionService.postProcess()` — 빈 줄 정리·`[DOCUMENT]` 마커/내용 없는 `-` 제거·펜스·표 앞뒤 빈 줄 보장, LLM 미사용) → 전체 재청킹 → 태그 보존 → LLM 키워드+컨텍스트 재추출(§10.1) → 재임베딩 및 벡터 스토어 저장 → FTS 재인덱싱 → 기존 청크 삭제(신규 저장 이후, 실패 시 기존 데이터 보존). 즉 원본 MD가 수정된 이후 상태를 기준으로 사실상 전체를 다시 인덱싱한다.
>
> `fixClosingFences`/`normalizeCodeBlocks`(코드 블록 언어 보정)는 의도적으로 재인덱싱에 포함하지 않는다 — 저장된 MD를 운영자가 직접 편집한 뒤 재인덱싱하면 코드 블록 내부의 의도된 빈 줄을 지우거나(`normalizeCodeContent`는 함수/클래스 시작·여러 줄 주석 시작 직전이 아닌 빈 줄은 삭제) 펜스 짝이 어긋난 입력에서 여는 펜스의 언어 태그를 잘못 벗길 수 있어, 매 재인덱싱마다 부작용으로 감수하기보다 필요할 때만 문서를 재업로드하도록 남겨둔 것이다.
>
> **편집 화면의 미리보기·폭 규칙**(`layout/base.html` 공용): 같은 형식의 마크다운(표·코드펜스·`[이미지: ...]` 마커)을 다루는 화면이 여섯이다 — `/admin` 의 청크 편집·큐레이션 편집·지식 제안 검토·대화 원문, 그리고 지식 제안 작성·수정. 규칙 한 벌을 `base.html` 에 두고 전부가 읽는다(`MD_PREVIEW_2COL_MIN_WIDTH`=1040 · `isTwoColumnWidth()` · `previewToggleBar()`/`previewTogglePane()`/`wirePreviewToggle()` · `bindLivePreview()`, 렌더는 `renderMarkdownWithImageMarkers` → DOMPurify).
>
> - **폭은 언제나 뷰포트 전체다.** 화면 크기가 바꾸는 것은 폭이 아니라 **컬럼 수**뿐이다. 예전에는 1컬럼일 때 520px 로 고정돼 800px 짜리 창에서 오른쪽 280px 을 backdrop 으로 버렸다.
> - **≥1040px**: 좌 미리보기 + 우 편집(200ms 디바운스 라이브). **<1040px**: 같은 자리를 `원문`/`미리보기` 탭으로 번갈아. 기본으로 열리는 쪽은 화면 성격이 정한다 — 편집·작성은 원문(작성)이, 읽기 전용 열람(대화 원문)은 미리보기가 먼저다. 그 기본값의 출처는 마크업의 `checked` 하나이고 `wirePreviewToggle()` 이 읽어 초기 상태를 맞춘다.
> - **대화 원문**만 2컬럼에서 비율이 다르다(미리보기 6 : 원문 4, `flex-basis:0`). 읽으러 온 화면이라 렌더된 쪽이 넓어야 하고, `flex-grow` 만 주면 마크다운 기호까지 든 원문이 더 길어 오히려 원문이 넓어진다.
> - **지식 제안 검토**는 우측 컬럼이 [스크롤되는 필드] + [고정된 액션 바]로 나뉜다 — 본문이 길 때 승인/거부가 스크롤 끝으로 밀리면 안 되기 때문이다(저장 버튼 하나뿐인 나머지 편집기에는 이 구분이 없다).
>
> **`chunk_context` 를 나누는 것은 서버다.** `GET /admin/chunks/{id}/detail` 이 `contextBreadcrumb`(읽기 전용 위치 표시)·`contextSummary`(편집 대상)·`enrichmentEditable` 을 함께 준다. 규칙이 `doc_type` 에 따라 갈리고 화면에서 소비하는 자리가 둘이라(편집 패널 열기, 키워드·요약 재생성 뒤 갱신) 화면에 두면 한쪽만 고쳐지고 그 차이가 보이지 않는다 — 재생성 한 번이 요약을 읽기 전용 칸으로 옮겨 놓고, 그 상태로 저장하면 요약이 사라진다. 게다가 이 저장소에는 JS 테스트 하네스가 없다. 되돌려 붙이는 `joinChunkContext()` 만 화면에 남는다.
>
> **큐레이션 청크에서 요약·키워드는 읽기 전용이다.** 두 값의 단일 출처는 `curated_qa.summary`/`.keywords` 이고 청크 메타데이터의 값은 `CuratedQaService.buildDocument()` 가 재임베딩마다 거기서 다시 쓰는 사본이다 — 편집을 받아 주면 "저장되었습니다" 뒤에 다음 재임베딩이 조용히 되돌린다. 잠그는 자리는 화면(읽기 전용 배지 + 안내)과 **`AdminService.mergeEditableMeta()`** 둘이며, 후자가 규칙이다(순수 함수 하나라 sqlite-vec·Chroma 두 경로가 함께 막히고 REST 직접 호출 구멍도 없다). 고치는 자리는 `/admin` 큐레이션 Q&A 패널의 요약·키워드 칸이고, 그 저장은 `POST /admin/curated/{id}` 가 질문·답변과 함께 실어 **재임베딩 한 번**으로 반영한다.
>
> **큐레이션 청크의 '요약(맥락)'에는 빵부스러기가 없다.** 문서 청크의 `chunk_context` 는 `{파일명} > {헤딩}` 한 줄 + LLM 문장이라 편집 패널이 첫 줄을 읽기 전용 위치 표시로 떼어 낸다. 큐레이션 청크(지식 제안 승인본)의 `chunk_context` 는 **작성자가 쓴 요약 그 자체**이고 파일 위치라는 개념이 없다 — 그래서 줄바꿈이 없고, 문서 규칙을 그대로 적용하면 요약 <b>전체</b>가 읽기 전용 칸으로 들어가 편집란은 비고 그 상태로 저장하면 요약이 사라진다. 서버의 `AdminService.ChunkRow.hasBreadcrumb()`(= `doc_type` 이 `curated_qa` 가 아님)가 두 규칙을 가르고(`/detail` 응답의 `enrichmentEditable`·`contextBreadcrumb`·`contextSummary`), 큐레이션 쪽 위치 표시는 `(지식 제안 — 파일 위치 없음)` 으로 뜬다. 재생성 뒤에도 **같은 `/detail` 응답**을 다시 읽어 그대로 채운다 — 화면이 따로 판정하면 재생성 한 번이 요약을 읽기 전용 칸으로 옮겨 놓는다.
>
> **청크 편집의 메타데이터(JSON)는 읽기 전용이다** — 접힌 `<details>` 안에서 조회만 된다. 여기 있는 키는 전부 인덱싱 시점에 파생되는 값이고, 손으로 고칠 의도가 있는 둘(키워드·요약)은 전용 필드로 빠져 있다. 편집을 없앤 이유는 [PITFALLS](../PITFALLS.md#청크-편집의-메타데이터json-는-읽기-전용이다) 참고 — 저장이 조용히 무효가 되거나, 바로 아래 '이 청크만 재인덱싱'과 짝지으면 청크가 고아가 된다.
>
> **'이 청크만 재인덱싱'은 큐레이션 청크에서 다른 경로로 간다.** 이 표에는 승인된 지식 제안도 함께 나오는데(`docId` 없이 컬렉션 전체를 훑는다), 그 축의 검색 텍스트는 `제목 + 본문`이고 제목은 벡터 메타데이터에 없다 — 문서 청크용 경로로 보내면 그 청크만 조용히 제목을 잃는다. 서버가 `doc_type` 을 보고 `CuratedQaService.reembedRow()` 로 갈라 보내며, 단위는 청크가 아니라 **행 하나**다(ADMIN_MANUAL §4.5).
>
> **읽기 전용은 화면 규칙이 아니라 서버 규칙이다.** 화면은 저장 시 열 때 받은 맵을 그대로 되돌려 보내지만, `AdminService.updateChunk()` 는 그 맵에서 `excerpt_keywords`·`chunk_context`(= 위 전용 필드 둘)만 골라 **저장된 메타데이터 위에** 얹는다. 그래서 요청 본문에 임의의 키를 넣어도 저장되지 않고, 반대로 화면이 보내지 않는 키도 편집으로 사라지지 않는다.

### 3.4-bis 문서 편집 (DocumentEditController)

문서 하나를 이어서 보면서 고치는 화면(`document-editor.html` · `js/document-editor.js`). 전부 `/admin/**` 라 관리자만. 설계는 [DOCUMENT_EDITOR_DESIGN.md](DOCUMENT_EDITOR_DESIGN.md).

| 메서드 · 경로 | 하는 일 |
|---|---|
| `GET /admin/documents/{docId}/edit?chunk=` | 화면(그 청크 자리에서 열기) |
| `GET …/edit/outline` | 제목 · 청크 경계 · 어긋난 구간 · 마지막 저장(`lastSave` — 다른 사람이 했으면 이름 `by`, 그 뒤에 맥락·키워드를 손질한 청크 수 `retouched`) · 번호가 어긋난 제목 수(`misnumbered`) · 열린 신고(`reports` — 보일 블록과 사유·코멘트. 닫는 것은 `/admin/chunk-reports/chunks/{id}/resolve`·`reject`). `token` 은 이 시점 문서의 해시 |
| `GET …/edit/blocks?token=&from=&to=` | 블록 묶음(화면은 120개씩, 가까워질 때 받는다) |
| `GET …/edit/find?token=&q=` | 문서 전체에서 찾기 |
| `GET …/edit/region?token=&index=` | 청크와 MD 가 다른 구간의 차이(두 칸, 숨은 줄은 뺀다) |
| `POST …/edit/plan` | 저장하면 바뀌는 청크. 아무것도 쓰지 않는다. `choices` 에 청크의 처리 방법과 어긋난 구간의 방향(`r번호` → `md`·`chunks`)을 함께 보낸다 |
| `POST …/edit/markdown` | 화면에서 고치던 블록 하나의 MD 글자(`{"raw"}`) — [MD 글자로 고치기]가 고친 내용을 이어받는다. 아무것도 쓰지 않는다 |
| `POST …/edit/save` · `POST …/edit/undo?token=` | 저장 · 마지막 저장 취소(202 + `taskId`, 진행은 `/ui/documents/progress/{taskId}`) |
| `POST …/edit/rebase?token=` | 문서가 바뀐 뒤 초안을 다시 얹기 |

그림 올리기는 청크 화면의 `POST /admin/chunk-images` 를 함께 쓴다.

거절: 409 문서가 바뀜 · 423 다른 쓰기 작업 중이거나 계획이 달라짐 · 422 저장할 수 없는 내용. 사유는 평문이고 보는 사람의 언어다(`editor.why.*`).

화면 쪽: 저장 진행과 로그인 만료는 `js/admin-task.js`(`followTask` · `sessionEnded`)를 청크 편집과 함께 쓴다. 저장하지 않은 수정은 `localStorage` 의 `doc-edit:<사용자>:<화면>:<문서>` 에 남고, 로그아웃 폼(`layout/base.html`)이 그 사용자의 것을 지운다.

### 3.5 설정 관리 (SettingsController)

조회(`GET /settings`)는 게스트에게도 열려 있다 — 관리자 전용 카드(준비 상태 · 벡터 DB · 앱 관리 · 인덱싱 · 문서 변환 · 운영 · 보안 · 생각 수준)는 `SettingsView.forViewer()` 가 **모델에서 빼고** 그린다. API 키는 값을 내보내지 않는다: 게스트에게는 줄과 칸 자체가 없고, 관리자에게도 앞뒤 세 글자만(기동 설정 묶음) 또는 설정됨/없음만(프로바이더 표) 보인다.

수정 엔드포인트(`/admin/settings/**`)는 `/admin/**`과 동일한 인가를 상속한다:
- 평문 no-auth — 관리자 자동 주입
- 관리 전용 인증(`app.auth.management-only=true`) — `ROLE_ADMIN` 으로 로그인
- 전체 인증 — `ROLE_ADMIN` 으로 로그인(가입만 한 계정은 403)

화면에서도 편집 입력·저장/기본값 버튼은 `isAdmin`일 때만 렌더되고(그 외는 값만 표시), 서버 인가가 1차 방어선이다.

**"화면 표시" 카드는 예외다** — 채팅 글자 크기(최소·작게·보통·크게)를 고르는 카드로, 서버에 아무것도 보내지 않고 이 브라우저에만 저장하므로 누구나 바꿀 수 있다(§9.4). 그래서 "관리자만 값을 변경할 수 있습니다" 안내는 화면 맨 위가 아니라 서버 설정이 있는 칸마다 두고, 「화면 (UI)」 칸에서는 이 카드 아래에 둔다.

**메뉴와 칸**: 카드는 주제별 메뉴 아홉으로 나뉜다 — 상태(준비 상태 · 앱 관리) → LLM(LLM 라우팅 · LLM 튜닝 · 생각 수준) → 벡터 DB → 검색(검색 튜닝 · 리랭크) → 문서 처리(인덱싱/청킹 · 문서 변환) → 접속 · 보안(보안·접속 · 요청 제한) → 운영(백업 · 로그 · 저장 공간 · app-launcher 연동) → 화면 (UI)(화면 표시 · UI) → 정보. 핫 설정 그룹의 메뉴는 `SettingGroup.menu()` 가 정하고 템플릿은 `settings.groupsIn('…')` 로 그린다. **카드는 주제로 나누고 한 값은 한 곳에만 둔다** — 다시 시작해야 반영되는 값은 같은 주제의 카드 아래에 기동 설정 묶음으로 놓인다(`SettingGroup.bootSection()`). 그룹 카드 마크업은 `fragments/settings-group.html` 하나다.
- 칸(`section.settings-pane#pane-<메뉴>`)은 모두 페이지에 있고 스크립트가 하나만 보인다. 그래서 메뉴를 오가도 넣던 값이 남고, 카드의 HTMX 는 메뉴와 상관없이 처음에 한 번 불러온다.
- 다른 화면이 거는 `/settings#vector-db-card` 같은 링크는 그 자리가 든 칸을 열고 거기로 간다. 주소가 없으면 이 탭에서 마지막에 본 메뉴(`sessionStorage`), 처음이면 관리자는 상태, 아니면 LLM 이다.
- 볼 것이 없는 메뉴는 나오지 않는다. 비관리자에게는 LLM · 검색 · 화면 (UI) · 정보 넷이다. 정보 카드의 폴더 표(데이터 · DB 백업 · 지운 문서의 원본 · 로그의 실제 경로)는 실제 관리자에게만 그린다. 재시작 막대는 메뉴와 상관없이 위에 붙는다.

| Method | Path | 반환 | 설명 |
|--------|------|------|------|
| GET | `/settings` | `settings.html` | 화면 표시(채팅 글자 크기, 브라우저별 — §9.4) + LLM/RAG 유효 설정 조회 페이지(프로바이더, 임베딩, 벡터 스토어, 검색·인덱싱 튜닝) |
| GET | `/settings/llm-status` | `fragments/settings-providers :: statuses` | 프로바이더 표의 **상태 칸**을 서버에 실제로 접속해 본 결과(모델 목록 API `GET {base}/v1/models`)로 채운다 — 칸마다 `hx-swap-oob` 로 같은 id(`prov-status-N`)를 바꿔 끼우는 조각들이다. `/settings` 가 "확인 중"으로 그려 두고 이 요청을 붙인다. `/settings` 와 같은 권한(게스트 개방 모드에서는 게스트도), 서버 여러 대를 병렬로 묻고 3초 안에 끝난 결과는 재사용한다. 같은 응답이 임베딩·리랭커 서버의 **주소별** 배지(`embed-status-N`·`rerank-status-N`)도 바꿔 끼운다 |
| GET / POST | `/admin/readiness` · `/admin/readiness/refresh` · `/admin/readiness/mute` | `fragments/readiness :: card` | 「준비 상태」 카드 — 보기 · 다시 확인 · 알림에서 빼기 |
| GET | `/ui/readiness/banner` · `/api/v1/readiness` | 프래그먼트 / JSON | 모든 화면 위의 알림줄(60초마다) · 같은 결과의 API |
| GET / POST | `/admin/boot-settings?section=` · `/restart-bar` · `/save` · `/reset` · `/admin/boot/restart` | 프래그먼트 / JSON | 기동 설정 — 묶음 하나(`BootSettingCatalog.GROUPS`) · 재시작 막대 · 저장 · 지우기 · 다시 시작. 저장과 지우기는 그 묶음과 함께 막대를 `hx-swap-oob` 로 돌려준다 |
| POST | `/admin/settings/update` | `fragments/settings-item :: item` | 핫 수정 가능 항목 하나에 오버라이드 저장(`key`, `value`) — 재기동 없이 다음 검색부터 반영, 감사 로그 기록 |
| POST | `/admin/settings/reset` | `fragments/settings-item :: item` | 오버라이드 삭제 → 프로퍼티 기본값으로 복귀, 감사 로그 기록 |
| POST | `/admin/settings/provider/toggle` | `fragments/settings-providers :: providers` | LLM 프로바이더 활성/비활성 토글(`name`, `enabled`) — `ProviderToggle`(메모리 전용, `settings_override`와 무관)이라 **재기동 시 초기화**됨. 이름이 같은 프로바이더는 함께 토글되고, 마지막 활성 프로바이더는 비활성화 거부(400). 감사 로그 기록 |
| POST | `/admin/settings/context-window/reprobe` | `fragments/settings-providers :: providers` | §6.26 A5 — 등록된 LOCAL 프로바이더의 컨텍스트 창을 지금 다시 탐지해 프로바이더 표 전체를 되돌린다(프로바이더별 결과 배지 포함 — 창이 16K 미만이면 **16K 미만 — 지원 밖** 배지). 감사 `settings.context-window.reprobe` |
| GET | `/admin/settings/provider/editor` | `fragments/settings-providers :: editor` | 프로바이더 편집 폼(`name`) — 없으면 새 프로바이더 폼. 표 조각 안의 `#provider-editor` 에 열린다 |
| POST | `/admin/settings/provider/save` | `…:: providers` / 실패 시 `…:: editor` | 저장(`name`·`baseUrl`·`model`·`type`·`role`·`priority`·`contextSize`·`apiKeyName`·`confirmKeyHost`·`create`) — 컨텍스트는 즉시, 나머지는 재기동 뒤. 검증 실패는 400 이 아니라 사유와 입력값을 담은 폼을 `HX-Retarget: #provider-editor` 로 돌려준다. `HX-Trigger: restart-bar-stale`(화면 위 재시작 막대), 컨텍스트가 바뀌면 `thinking-preview-stale` 도. 감사 `settings.provider.save` |
| POST | `/admin/settings/provider/delete` | `…:: providers` / 실패 시 `…:: editor-error` | 삭제(`name`) — properties 정의는 재기동 뒤 숨김, 아직 돌지 않는 추가분은 바로 지움. 감사 `settings.provider.delete` |
| POST | `/admin/settings/provider/revert` | `…:: providers` / 실패 시 `…:: editor-error` | 화면 편집 되돌리기(`name`) — 컨텍스트는 즉시, 나머지는 재기동 뒤 properties 값으로. 감사 `settings.provider.revert` |
| POST | `/admin/settings/api-key/save` · `/delete` | `…:: providers` / 실패 시 `…:: key-error` | API 키 등록·값 바꾸기(`keyName`·`keyValue`·`create`) / 삭제(`keyName`). 값은 응답·로그·감사 기록에 싣지 않는다. 거절 사유는 `HX-Retarget: #api-key-message`. 감사 `settings.api-key.save`·`settings.api-key.delete` |
| GET | `/admin/settings/thinking` | `fragments/settings-thinking :: card` | **생각(추론) 수준 카드** — 관리자 전용이라 `/settings` 는 자리만 그리고 이 조각을 따로 불러온다. 창 재탐지·컨텍스트 저장 뒤 `thinking-preview-stale` 이벤트로 다시 불러온다 |
| GET / POST | `/admin/settings/benchmark` · `/run` · `/jobs/{id}` · `/jobs/{id}/cancel` | 페이지 `model-benchmark` · 이하 `model-benchmark :: job` | 「성능 측정」 팝업(`ModelBenchmarkController`) — 고른 LLM·임베딩·리랭커에 정해진 입력을 보내 시간과 TPS 를 잰다. 앱 전체에서 하나만 돌고 화면이 2초마다 `/jobs/{id}` 를 다시 읽는다 |

- 핫 수정 가능 항목만 `key`를 받아 수정할 수 있다:
  - **검색 튜닝**(다음 검색부터 반영) — 유사도 임계값·RRF 가중치/k·태그 후보 배수·질의 확장 최소 길이·답변 재시도 상한·재시도 후보 확대·검색 문서 수(topK)·질의 확장 · 독립화·하이브리드 검색·**큐레이션 검색·큐레이션 가중치·큐레이션 최소 유사도**
  - **리랭크**(다음 검색부터 반영) — LLM 리랭크 후보 배수·재검색 점수 문턱·턴당 최대 검색 횟수. 리랭크 후보 수·최종 컷은 topK 의 파생값이라 조회만 된다. LLM 리랭크 켜기는 카드 아래의 기동 설정이고, 리랭커 서버의 주소·모델은 접속 상태를 함께 보이는 LLM 라우팅 카드에 남는다
  - **인덱싱/청킹**(다음 인덱싱/↺ 재인덱싱부터 반영) — 청크 크기·오버랩·최소 크기·**소제목 분할(`chunk-split-granular`)**·동시 파일 수(`1~4`)·동시 LLM 호출 수(`1~8`)·키워드 추출 배치 크기와 시간 제한·임베딩 청크 최대 글자 수와 동시 배치 수·그림 저장 위치.
    두 동시성 값의 범위는 **`/settings` 입력 한계일 뿐**이다 — `indexingSafe()`는 `<= 0`만 걸러내고
    상한 clamp가 없어서, 환경변수로 더 큰 값을 준 배포는 그대로 동작하되 설정 화면에서 그 값을 다시
    넣을 수는 없다(온도들과 다른 점이다. 아래 참고).
  - **문서 변환**(다음 업로드부터 반영) — PPTX 슬라이드 정리 넷·PPTX 도형 그림 넷·DOCX 그림·도형 합성·코드 블록 기본 언어. 이미지 설명·OCR·EMF/WMF 변환은 빈을 켜고 끄는 값이라 카드 아래의 기동 설정 묶음에 있다
  - **운영 메뉴의 카드 넷** — 백업(DB 정기 백업과 보관 개수·문서 백업 보관 일수와 용량) · 로그(로그 수준·감사 로그) · 저장 공간(저장 상한·사용량) · app-launcher 연동(조회 전용). 용량 칸은 `20GB` 처럼 단위가 필수다(`Kind.SIZE`)
  - **요청 제한**(다음 요청부터 반영) — 켜기와 분당 한도 여섯
  - **LLM**(다음 LLM 호출부터 반영, §6.18) — **temperature 4종 전부**: 일반/RAG(`llm.temperature`, clamp `[0.0, 0.3]`)·Direct 응답(`llm.direct-temperature`, `[0.0, 1.0]`)·인덱싱/백그라운드(`llm.indexing-temperature`, `[0.0, 0.1]`)·C(응용) 창의(`llm.creative-temperature`, `[0.0, 1.0]`). 각각 자기 계열의 다음 호출부터 반영된다.
    이 넷은 **`/settings` 스펙 범위와 `llmSafe()`의 clamp가 같은 값**이라, 환경변수로 범위를 벗어난 값을 줘도 같은 상한에서 잘린다 — 화면이 거부하는 값이 뒤에서 적용되는 일이 없다. 한쪽만 고치면 그 성질이 깨진다.
  - **응용(C) 모드**(`llm.creative-mode-enabled`, BOOL, 기본 ON) — 같은 LLM 그룹에 **창의 온도 바로 다음**에 놓인다(온도가 "어떻게", 이쪽이 "열어 둘까"). 끄면 채팅 입력창의 C 버튼이 렌더되지 않고 서버가 요청을 `N`으로 강등한다(§3.4 응답 모드 토글).
  - **출력 상한 (max-tokens)** — 블로킹 호출의 출력 상한(`llm.max-tokens`, INT 8,000~64,000, step 500) — 단순한 출력 길이 손잡이가 아니다. 대화 이력 예산(×0.5) · MD 교정 섹션 크기 · 인덱싱 출력 예약 · 컨텍스트 입력 예산이 모두 여기서 파생되므로, 내리면 그 다섯이 함께 내려간다. 범위의 바닥이 0 이 아닌 이유가 그것이다.
  - **초과 시 제외 문서 수** — 컨텍스트 초과 재시도당 제외할 문서 수(`llm.shrink-step`, INT 1~10, 기본 **1**) — LLM 서버가 프롬프트를 컨텍스트 초과로 거절했을 때 재시도마다 덜어낼 문서 수(§6.26-9). 값이 클수록 왕복이 줄지만 버려지는 근거가 늘어난다; 문서를 덜어내는 걸음이 5번까지라 **이 값 × 5** 가 도달 가능한 최대 축소폭이다.
  - **그 밖의 LLM 튜닝 줄** — 답변 뒤 질문 다듬기·추가 질문(개수)·답변 무진행 제한·연결 절대 상한·동시 호출 대기 상한·질문 최대 글자 수·이력 조회 턴 수·요약 셋. 범위는 [ADMIN_MANUAL §2](../ADMIN_MANUAL.md) 의 표가 단일 출처다
  - **프로바이더 표의 열 순서는 상태 → 활성화 → 생각 제어**(마지막은 관리자만)다. **상태**는 미설정 · 접속불가 · 정상 세 단계(+ 확인하는 동안의 "확인 중")다 — 미설정은 설정이 갖춰지지 않아(주소·키 없음) 서버가 만들어지지 않은 것이고, 나머지는 화면을 열 때 모델 목록 API 로 **실제로 접속해 본 결과**다. 페이지는 서버를 기다리지 않고 "확인 중"으로 먼저 그려진 뒤 `GET /settings/llm-status` 가 칸을 채운다(죽은 서버의 연결 타임아웃 3초가 페이지를 붙잡지 않게). 배지의 말풍선에 응답 시간 또는 접속하지 못한 사유가 있고, 서킷 브레이커가 건너뛰는 중이면 "차단 중"이 덧붙는다(접속 여부와 별개의 사실). 토글·재탐지 뒤의 표는 마지막 확인을 그대로 보여 준다. **카드 하단의 임베딩·리랭커 표**(`역할 · 모델 · 주소 · 기타` — 주소 칸이 가장 넓고 기타 칸이 가장 좁다)에서 **주소마다 한 줄**에 같은 3단계 배지가 붙는다(서버는 응답하는데 설정한 모델이 `/v1/models` 목록에 없으면 정상 대신 **모델없음**) — 두 서버는 LLM 라우터 밖이라 프로바이더 표에 행이 없고 이 표가 유일한 확인 자리다(`{주소}/v1/models` 로 접속, 주소가 비면 `-` + 미설정). 기타 칸에는 임베딩 차원.
  - **"재기동 필요" 배지는 고칠 수 있는데 재기동해야 반영되는 칸(프로바이더 편집)에만 붙는다**. 기동 설정 묶음은 제목 옆에 "저장하면 다시 시작한 뒤 반영됩니다"를 적는다. **생각(추론) 수준 카드는 접힌 채로 시작한다**(머리말을 눌러 펴고 닫으며, 펴 둔 상태는 [다시 계산]·창 재탐지로 카드가 갱신된 뒤에도 이 화면을 연 동안 유지된다).
  - **컨텍스트 다시 탐지** 버튼(LLM 라우팅 카드 **제목 줄 오른쪽 끝**, `isAdmin` 일 때만 렌더 — 프로바이더 표 조각 `#llm-providers` 밖에 둔다: 표는 토글·재탐지마다 통째로 바뀌므로 그 안에 두면 버튼도 매번 다시 그려진다) — 등록된 LOCAL 프로바이더에게 컨텍스트 창을 지금 다시 물어본다(§6.26 A5, `POST /admin/settings/context-window/reprobe` → 프로바이더 표 전체를 되돌려 `컨텍스트` 열이 제자리에서 갱신된다). 결과는 조각 안, 표 위에 프로바이더별 배지로 남고(**갱신됨** / **변화 없음** / **응답 없음 — 이전 값 유지** / **선언됨 — 탐지 안 함**, 그리고 창이 16K 미만이면 **16K 미만 — 지원 밖**), **"물어봤고 같았다"와 "안 물어봤다"를 반드시 구분해 보여야 한다** — 후자로 오해하면 버튼이 고장 난 것처럼 보인다. 출력 예약이 새 창과 어긋나면 재기동 안내가 함께 뜬다(그 값은 빈 생성 시점에 굳는다).
  - **저장 용량** — 저장 공간 카드의 두 줄이다: 문서 저장 사용량(`documents`+`converted`+`images`, `documents/backup/` 제외 — 측정값이라 조회만)과 상한(`app.upload.max-total-size`, 핫 — 다음 업로드부터). 사용량을 함께 내는 이유는, 상한만 적혀 있으면 운영자가 어디쯤 와 있는지 알 방법이 업로드가 거부되는 순간뿐이기 때문이다. 이 값은 30초 memoize된다(화면을 열 때마다 디렉터리를 훑지 않게) — 업로드 검사 경로는 이 캐시를 쓰지 않고 매번 다시 잰다
  - **UI**(다음 페이지 렌더부터 반영) — 출처 미리보기(`ui.source-preview-enabled`, 기본 ON). 끄면 채팅 출처 배지의 팝오버 미리보기(§4)가 사라진다. **출처 검색 수치 표시**(`ui.retrieval-metrics-enabled`, 기본 **OFF**) — 켜면 출처마다 `유사도 0.72 · 응답 31%`가 붙는다(§4 "출처 검색 진단 수치")
  - 그 외 키(기동 설정: `rerank-enabled`·쿼리 임베딩 캐시 등)는 400(`IllegalArgumentException`)으로 거부된다.
- **기동 설정**(`fragments/boot-settings`, 관리자) — 기동할 때 굳는 값을 **환경변수 이름 그대로** 받는다(허용 목록 `BootSettingCatalog`, 테이블 `boot_config`). 카드 하나로 모으지 않고 값이 속한 카드마다 묶음 하나씩 놓는다: LLM 라우팅(`providers` · `embedding`) · 벡터 DB(`vectorstore`) · LLM 튜닝 · 검색 튜닝 · 리랭크 · 문서 변환 · 백업 · 로그 · 보안·접속(이 카드는 묶음만 있다). 예전에는 카드 하나에 46줄이 있었고 그중 36줄이 다른 카드의 조회 줄과 겹쳤다(2026-12-30 정리).
  - 줄에는 지금 쓰는 값과 출처(환경변수 / 화면 / 기본값)만 보이고 [고치기]를 눌러야 입력칸이 열린다. 환경변수로 정해진 줄은 잠근다. 비밀 값은 암호화해 두고 다시 보이지 않는다.
  - 타임아웃 · 동시 호출 · 캐시 크기는 "고급"으로 접는다(`advanced`). 다른 값에 기대는 줄은 그 값일 때만 보인다(`onlyWhen` — 차원은 sqlite-vec, `CHROMA_*` 는 chroma, tessdata 는 OCR). 저장해 두고 재시작을 기다리는 값으로 판단하고, 바꿔 둔 줄은 감추지 않는다.
  - 바꾼 것이 있으면 화면 위에 "재시작하면 반영되는 변경 N개" 막대와 [다시 시작]이 붙어 있다(`#boot-restart`, 앱을 다시 띄워 줄 실행 방식이 아니면 안내만).
- **「벡터 DB」 카드**(`#vector-db-card`, 관리자) — LLM 라우팅 바로 아래. sqlite-vec(기본)와 Chroma 를 고르고, 바꾸면 재인덱싱이 필요하다고 저장 전에 묻는다. 저장소를 더하려면 `BootSettingCatalog` 의 선택지와 그 저장소의 줄, `ONLY_WHEN` 을 함께 더한다(pgvector 는 아직 없다).
- **「준비 상태」 카드와 알림줄**(`fragments/readiness`) — 기능마다 사용 가능·일부 제한·설정 필요·연결 안 됨·재시작 후 반영 중 하나와 그 이유를 보인다. 알림줄은 모든 화면 위에 뜨고 60초마다 다시 그린다. [쓰지 않음]은 핫 설정 `ui.readiness-muted` 에 남는다(이 카드의 버튼으로만 바뀐다).
- 값 검증 실패(범위 초과, 타입 불일치)도 400 — `GlobalExceptionHandler`가 처리.
- **항목 이름은 짧게, 설명은 이름의 풍선으로** — 라벨 키 `settings.item.X` 는 짧은 이름만 담고, 설명은 짝 키 `settings.desc.X`(`SettingsService.descriptionKey()`)에 있다. `fragments/settings-item.html` 이 이름과 ⓘ 를 한 `span.setting-label-tip`(점선 밑줄 · `cursor: help` · `tabindex=0` 이라 키보드 포커스로도 뜬다)으로 묶어 툴팁을 단다. **편집 가능한 숫자 항목은 설명 아래 줄에 허용 범위**(`settings.range.number`, 입력칸 툴팁과 같은 문구)를 덧붙인다 — 입력칸이 없는 게스트에게도 범위가 보이게. 줄바꿈은 `custom-class` `setting-desc-tip` 의 `white-space: pre-line` 이 살린다(bool 은 값이 둘뿐이라 붙이지 않는다). 편집 가능한 항목을 새로 만들면 두 번들에 설명도 넣을 것 — 빠지면 화면에 메시지 키가 그대로 보인다(`SettingsDescriptionTest`).
  - 풍선 폭(`settings.html` 의 `.tooltip-wide`)은 **`min(480px, 100vw − 32px)`** — 0.875rem 본문에서 한 줄에 한글 약 32자라 설명 대부분이 두세 줄에 끝난다. `/admin` 의 같은 이름 클래스는 한두 문장짜리 안내용 320px 이고 페이지 로컬이라 공유되지 않는다. 좁은 화면에서는 양옆 16px 여백을 남기고 줄어든다.
- **편집 칸에 마우스를 올리면 허용 범위가 툴팁으로 뜬다** — 숫자 칸은 `설정 가능 범위 1 ~ 1000 (입력 단위 1)`, bool 칸은 `설정 가능 값 true 또는 false`(`settings.range.number`/`.bool`). 툴팁은 행이 아니라 `<input>`/`<select>` 자신에 붙어 있어(타입별로 요소가 이미 갈라져 있으므로 조건 분기가 없다) 조작할 칸 바로 옆에 뜬다. 경계값은 `Double`이라 그대로 찍으면 `1.0 ~ 1000.0`이 되므로 `SettingItem.minLabel()/maxLabel()/stepLabel()`이 다듬는다(레코드 컴포넌트가 아닌 일반 메서드 — `SourceRef.staleBadge()` 선례). `data-bs-trigger="hover"`를 명시하는데, Bootstrap 기본값 `'hover focus'`로 두면 값을 고치려고 클릭한 순간 툴팁이 떠서 아래 행을 가린 채 blur까지 남는다.
  - 툴팁 재초기화 훅은 `htmx:afterSwap`이 아니라 **`htmx.onLoad`**여야 한다: `hx-swap=outerHTML`은 기존 행을 DOM에서 떼어내므로 그 행에서 발화하는 `afterSwap`이 `document.body`까지 버블링하지 못할 수 있고, `htmx:load`는 **새로 삽입된** 노드에서 발화하니 항상 도달한다. 편집 가능한 행에 툴팁이 생기기 전에는 스왑되는 행에 툴팁이 하나도 없어 드러나지 않던 차이다.
- 기동할 때 굳는 값(LLM 리랭크 · 벡터 스토어 백엔드 · 임베딩 설정 · 기본 라우팅 모드 등)은 이 격자가 아니라 같은 카드의 기동 설정 묶음에 있다. **`max-tokens`는 §6.26 A6 이후 LLM 핫 그룹의 편집 가능한 행이다** — 프로바이더 빈의 `defaultOptions`에 구워지는 값은 여전히 기동 시점 것이지만, 그건 옵션을 안 싣는 프레임워크 내부 호출자의 폴백일 뿐이고 앱의 모든 블로킹 호출은 자기 옵션을 실어 보내 `MaxTokensCappingChatModel`의 호출마다 재계산되는 상한을 받는다.
- **LLM 라우팅 표의 열**: 우선순위(맨 왼쪽) · 프로바이더 · role · 모델 · 컨텍스트 · 접속 주소 · API 키(관리자에게만, 설정됨/없음만) · 상태 · 활성화 · 생각 제어(관리자) · 편집(관리자, 맨 오른쪽).
- **프로바이더 편집**(관리자, `ProviderCatalog`) — 제목 줄의 [프로바이더 추가]와 행마다 [편집]이 표 위(`#provider-editor`)에 폼을 연다. 폼: 우선순위 · 이름(새 프로바이더만) · role · type · 컨텍스트(자동 탐지가 안 될 때만 — 탐지값이 있거나 선언됐으면 칸이 잠긴다. 넣은 값은 나중에 탐지가 성공하면 덮이고, 실패하면 남는다) · 모델 · 접속 주소 · **API 키**(이름을 고른다. 첫 항목은 "설정 파일 값 그대로 (이름)", 추가한 프로바이더면 "키 없음"). 쓰던 키가 새 호스트로 나가게 되면 사유와 확인 칸이 함께 돌아온다. 표 바로 아래에 **API 키** 목록(관리자)이 있다 — 이름 · 가린 값 · 출처(🔒 환경변수 · 등록됨 · 읽을 수 없음 · 없음) · 쓰는 프로바이더 · [값 바꾸기]·[삭제], 위에 [키 추가]. 표의 API 키 칸은 그 이름을 보인다. **컨텍스트는 저장 즉시**, 나머지는 **재기동 뒤** 반영되며 그동안 이름 옆에 배지가 붙는다(삭제한 로컬 LLM 은 재기동 뒤에도 표에서 빠지지 않고 `삭제됨` 배지와 [되돌리기]만 있는 흐린 줄로 남는다 — 줄까지 없애면 되돌릴 자리가 없다. 삭제한 원격 프로바이더는 숨는다): `화면에서 고침`/`화면에서 추가`(출처) · `재기동 후 적용: 모델·접속 주소…` · `재기동 후 추가`(아직 돌지 않는 행 — 흐리게, 상태·활성화·생각 제어 칸이 비어 있다) · `재기동 후 삭제` · `기동 검증 실패`(지난 기동에서 화면 값으로 모델 검증에 실패해 설정 파일 값으로 떴다 — 사유는 말풍선). 화면에 남긴 것이 있으면 [되돌리기]가 보인다. 저장이 성공하면 표 조각 전체가 바뀌어 폼이 닫히고 위에 안내가 남는다.
- **프로바이더 활성/비활성**(`/admin/settings/provider/toggle`)은 위 `key`/`value` 오버라이드 메커니즘과 별개다 — `settings_override`에 저장되지 않는 메모리 전용(`ProviderToggle`) 토글이라 **재기동하면 초기화**된다. LLM 라우팅 표의 각 행에서 관리자에게만 활성화/비활성화 버튼이 보인다. 표 본문 행 사이의 구분선은 CSS로 숨겨져 있다(`app.css`의 `#llm-providers tbody > tr > *`) — 헤더 밑줄만 남아 열 제목과 데이터를 구분한다.
- **LOCAL_ONLY 배포에서는 NORMAL/PREMIUM 프로바이더가 표에서 통째로 숨겨진다**: `app.llm.default-routing-mode=LOCAL_ONLY`일 때 `SettingsService.visibleProviders()`가 `role != LOCAL`인 프로바이더를 필터링한다(`providerRows()`/`setProviderEnabled()` 둘 다 동일하게 적용) — NORMAL/PREMIUM 항목이 향후 모드 전환에 대비해 `application.properties`에 여전히 남아있을 수 있다. 숨겨진 프로바이더는 토글 엔드포인트로도 조작할 수 없다(이름이 "알 수 없는 프로바이더"로 거부됨) — 표시 범위와 조작 가능 범위가 항상 일치한다. (안내 배너·토글 휘발성 안내 문구는 UX 정리 차원에서 제거됨 — 동작 자체는 그대로.)
- LLM 라우팅 카드는 프로바이더 표 → 기본 전략·원격 API 키 묶음 → 임베딩·리랭커 표(주소마다 접속 상태) → 임베딩·리랭커 서버 묶음 순서다. 임베딩·리랭커의 주소와 모델은 표에 보이므로 묶음의 줄은 값을 되풀이하지 않는다(`shownAbove`). 관리자가 아니면 두 묶음 대신 라우팅 모드와 차원만 조회로 보인다.
- 상세는 [ADMIN_MANUAL.md §2](../ADMIN_MANUAL.md#2-설정-페이지-settings--llmrag-옵션-조회핫-수정) 참고.

### 3.5-bis 지식 제안 게시판 (CuratedSubmissionController)

사용자가 검색에 넣고 싶은 내용을 등록하는 게시판이자, **§10.11 이후 검색 코퍼스로 들어가는 유일한 문**.
직접 쓸 수도 있고, 채팅에서 답변에 좋아요를 누르면 그 답변으로 채워져 열린다.
**모든 인증 모드에서 게스트에게 열려 있다** —
등록이 만드는 것은 검색에 영향을 주지 않는 `pending` 행 하나뿐이고, 실제 색인은 관리자 승인(§3.4)을 거친다.
모든 조회·쓰기가 `CurrentUser.userId()` 스코프이며, no-auth 모드에서 "내 제안"이 방문자별로 갈리려면
`app.auth.guest-identity`가 `shared`가 아니어야 한다(기본값은 `hybrid`)([OPERATOR_MANUAL.md §9.4.3](../OPERATOR_MANUAL.md#943-접속자별-채팅-개인화-appauthguest-identity)).

| Method | Path | 반환 | 설명 |
|--------|------|------|------|
| GET | `/curated/submissions` | `curated-submissions.html` | 등록 폼 + "내 제안" 목록(`?status=` 로 상태 필터). **페이지를 여는 것 자체가 읽음 처리**(`markAllReadForAuthor`)라 헤더 배지가 사라진다. `?fromThread=&fromTurn=` 이 붙으면 그 턴의 답변으로 폼을 채운다 — **본문은 서버가 턴에서 읽는다**(3,000자 답변은 URL로 나를 수 없고, 클라이언트가 나르면 임의 텍스트를 "채팅 답변에서 온 것"으로 위장할 수 있다). 같은 턴에 살아 있는 제안이 이미 있으면 두 번째 초안을 열지 않고 그 항목을 가리킨다 |
| POST | `/curated/submissions` | redirect + flash | 등록(`title`/`body`/`tags`/`summary`/`keywords`, 좋아요 출신이면 `sourceThreadId`/`sourceTurnId`). HTMX가 아니라 **평범한 폼 POST + 플래시 리다이렉트** — HTML 폼이므로 검증 실패가 `GlobalExceptionHandler`의 JSON으로 나가면 안 된다. 실패 시 입력 초안(출처 턴 포함)을 되돌려준다. 출처 턴은 서버가 소유권을 다시 확인하므로 위조해도 손으로 쓴 제안이 될 뿐이다 |
| POST | `/curated/submissions/{id}/withdraw` | redirect + flash | 작성자 본인의 `pending`·`approved` 제안 철회. **등록 완료 건이면 검색에서도 함께 회수된다**(확인 문구가 그 사실을 먼저 말한다) — §10.11 이전에는 `pending`만 가능해 한 번 승인된 지식을 저자가 내릴 방법이 없었다 |
| GET | `/curated/submissions/{id}/detail` | JSON | 저자 수정 오프캔버스가 읽는 전문. 작성자 스코프로 걸러지므로 남의 초안은 열리지 않는다 |
| POST | `/curated/submissions/{id}` | `200` / `409` / `400` | 저자 수정 저장(JSON). 저장하면 어느 상태에서든 `pending`으로 돌아가지만 **등록본은 검색에 그대로 남는다**(정책 3) — 관리자가 새 본문을 승인할 때 교체된다. 409=이미 처리됨, 400=검증 실패(둘 다 오프캔버스가 인라인으로 렌더) |
| POST | `/curated/submissions/enrich` | JSON `{"summary","keywords","llmCalled"}` / `400` | 요약·키워드 **빈 칸만** 자동 생성(본문 + 현재 두 값을 보낸다). 채워진 칸을 덮지 않는 판정은 **서버**가 한다 — 규칙의 출처를 하나로 두기 위해서다. 둘 다 차 있으면 LLM 을 부르지 않고 `llmCalled:false` 로 돌아온다. 본문이 비면 400 |
| POST | `/curated/submissions/images` | JSON `{"path","marker"}` / `400` / `422` | 본문 이미지 업로드(multipart `file`). 위 등록 POST와 달리 **진짜 API 호출**(폼 JS의 `fetch`)이라 오류를 JSON으로 돌려주는 것이 맞다 — 크기/빈 파일은 `GlobalExceptionHandler` 경유 400, 확장자·매직바이트 불일치는 422 |
| GET | `/curated/submissions/unread-count` | JSON `{"count":N}` | 헤더 배지 폴링(60초) — 처리됐지만 아직 확인하지 않은 내 제안 수. **읽음 처리는 하지 않는다**(폴링이 지우면 보기도 전에 사라짐) |

**폼 구성**(`curated-submissions.html`):

- **제목** — `curated_qa.question` 컬럼에 그대로 저장되어 임베딩 입력의 앞부분이 된다. 질문형 제목일수록 검색이 잘 걸린다.
- **태그**(선택) — 자유 입력 + 아래 **기존 태그** 칩 클릭 추가. `documents.html` 업로드 태그와 동일한 패턴이며, 목록은 `GET /api/v1/tags?includeCurated=true`로 **문서 태그 ∪ 큐레이션 태그**를 받는다 — 합집합이 아니면 제안에서만 쓴 태그가 다음 사람에게 안 보이고 표기가 갈린다(큐레이션 태그의 출처는 `curated_qa.tags` 이지 FTS 가 아니다). 비워 두면 모든 태그 스코프에서 검색된다(§4 "큐레이션 태그 스코프" 참고).
- **본문** — **길이 제한 없음**. 오른쪽 위 **작성/미리보기** 탭으로 전환하며, 미리보기는 `renderMarkdownWithImageMarkers()` → `marked` → `DOMPurify.sanitize()`(관리자 검토 화면과 동일 파이프라인). 입력창 아래에 글자 수와 **예상 청크 수**(`chunkSize`로 나눈 클라이언트 추정치 — 정확한 값은 소제목 위치에 따라 달라지므로 관리자 검토 화면이 서버 계산으로 보여준다)가 표시된다.
- **요약 · 키워드**(선택) — 본문 아래 두 칸. **비워 둔 채 등록하면 서버가 등록 시점에 채운다**(`CuratedSubmissionService.submitInternal` → `enrichQuietly()`, LLM 1회) — 버튼을 누르지 않고 그냥 등록한 제안도 BM25 축에서 제 몫을 하도록. '빈 칸만' 규칙은 그대로라 사람이 쓴 값은 덮이지 않고, 둘 다 차 있으면 호출 자체가 없다. 추출이 실패하면 **비워 둔 채 등록된다** — 사용자가 요청한 일은 제안 등록이지 요약 생성이 아니라서, 부속값 때문에 쓴 글을 잃게 하지 않는다. 승인되면 각각 `chunk_context`/`excerpt_keywords` 로 실려 `/admin` 청크 화면의 같은 이름 칸에 보이고, **키워드는 `chunk_fts` 의 전용 컬럼으로 들어가 BM25 가 직접 읽는다**(요약은 그 축의 검색 텍스트 앞에만 붙는다 — 벡터 입력은 `제목 + 본문` 그대로). 화면을 채우려고 있는 칸이 아니라는 뜻이다. 라벨 옆 **빈 칸 자동 생성** 버튼이 본문에서 LLM 1회로 만들어 주고, **이미 쓴 칸은 덮지 않는다**(판정은 서버 — `CuratedSubmissionService.enrich()`). 프롬프트에 실리는 것은 본문 전체가 아니라 **첫 청크**다(`enrichmentInput()`) — `enrichSingle()` 의 계약이 청크 하나인데 제안 본문에는 길이 제한이 없고 이 경로는 게스트가 부를 수 있어서다. 자르는 것은 `splitBody()` 로, 승인 시 쓰는 같은 분할기라 표·코드 경계가 보존된다. 작성 폼과 저자 수정 오프캔버스가 같은 `wireEnrichButton()` 을 쓴다 — 같은 두 칸을 편집하는 화면이 둘이라 규칙이 갈리면 한쪽만 고쳐진다.
- **이미지 추가** — 본문 라벨 옆 버튼. 파일을 고르면 즉시 `POST /curated/submissions/images`로 올라가고, 응답의 `[이미지: images/submissions/{해시}.png]` 마커가 **textarea의 커서 위치**에 삽입된다(앞뒤 빈 줄 포함, 삽입 후 `input` 이벤트를 발생시켜 글자 수·예상 청크 수를 갱신). **마커의 위치가 곧 이미지의 위치**이므로 그 뒤의 이동·복사·삭제는 전부 평범한 텍스트 편집이고, 승인 시 본문이 청크로 나뉠 때 이미지가 자기가 설명하는 문단을 따라간다. png·jpg·gif·webp / 파일당 5MB / 본문당 10장. CSRF 토큰은 폼의 히든 인풋에서 읽어 `FormData`에 실으므로 세 인증 모드에서 분기가 필요 없다(no-auth에서는 값이 비어 생략).
- **좋아요에서 열린 경우** — 폼 위에 출처 안내가 붙는다: 그 턴의 **두 글자 표기**(`[RN]`/`[DN]` — 관리자가 검토할 때 보는 것과 같은 값), 본문 이미지 개수/상한(`validateImageCount()`가 문서 이미지까지 세므로 이미지 많은 답변은 제출 단계에서 걸린다 — 미리 보여 준다. 세는 대상은 **요약을 뗀 뒤의 본문**이다: 화면이 보여 줄 것도, 제출 단계가 검사할 것도, 승인 시 Vision 을 부르게 될 것도 그쪽이라 원문을 세면 상한을 넘었다고 미리 겁을 준다), 원 대화 링크. 제목은 질문을 200자로 **자른** 값이다(질문은 기본 10,000자까지 가능하다). 답변의 **`## 요약` 섹션은 본문에서 떼어 요약 칸으로** 들어간다(`CuratedTextUtils.stripSummarySection`/`extractSummarySection` — 자를 자리와 꺼낼 자리를 같은 클래스가 정의하므로 두 조각이 어긋날 수 없다). 두 곳에 같은 문장이 남으면 승인 후 그 문장이 BM25 입력에 두 번 들어가고(요약은 검색 텍스트 앞에 붙고 본문은 본문대로 색인된다) 화면에서도 같은 말이 두 번 보인다. 요약 헤딩이 없는 답변(Direct·meta)은 본문을 건드리지 않고 요약 칸만 빈다.
- **내 제안 목록** — 상태 뱃지(검토 대기/등록 완료/반려/철회함/회수됨), 반려 사유 **전문**, 임베딩 실패 경고, 태그 뱃지, 등록된 **벡터 수**(행 수가 아니다 — 좋아요 출신은 행 하나가 벡터 N개다), 상태 필터, 그리고 검토 대기·등록 완료 건의 **수정·철회** 버튼. 상태는 전부/전무로 파생된다(청크가 하나라도 살아 있으면 등록 완료). `pending`인데 활성 등록본이 있으면 "현재 등록본은 계속 사용 중"이 함께 뜬다 — 수정 중에도 그 지식이 검색에 남아 있다는 뜻이고, 새 파생 상태를 만들지 않고 두 값의 조합으로 표기한다.

> **이미지 마커 렌더링은 전역 1벌**(`layout/base.html`의 `renderMarkdownWithImageMarkers()`) — `/admin` 청크 뷰(`renderChunkPreview()`)·제안 작성 미리보기·관리자 검토 미리보기가 모두 같은 본문 형식을 그린다. `CHUNK_IMAGE_MARKER`/`PREVIEWABLE_IMAGE_EXT`는 이제 전역 상수이므로 **페이지 스크립트에서 다시 선언하면 안 된다**(최상위 `const` 중복 = 그 페이지 스크립트 전체가 죽는 `SyntaxError`).

---

### 3.5-ter 영향도 분석 리포트 · 문서 유지보수 (ImpactJobController · AdminChangeController, §6.33)

> 채팅이 Tool 을 골라야(`AGENT_ENABLED`, 기본 꺼짐) 영향도 분석으로 들어오고, 유지보수는 관리자만 쓴다. 동작·한도·복구는 [ADMIN_MANUAL §10.1](../ADMIN_MANUAL.md), 사용법은 [USER_MANUAL §2.8 · ADMIN_MANUAL §10.2](../USER_MANUAL.md).

| Method | Path | 응답 | 설명 |
|---|---|---|---|
| GET | `/ui/impact-jobs/{id}` · `/ui/impact-jobs/{id}/body` | 페이지 · HTMX 조각 | 영향도 리포트. 진행 중이면 `/body` 를 **3초마다** 폴링해 본문만 바꾼다(끝나면 폴링이 멈춘다). **요청자와 관리자만** — 남의 작업은 존재 여부를 알리지 않으려고 404 와 같은 응답(번호가 순번이다). 배지: 영향 있음(근거 확인) · **근거 미확인** · 영향 없음 · 판정 실패, 그리고 한계 안내(3글자 미만 · 40곳 상한 · 잘림) |
| GET | `/admin/change-jobs` | 페이지 | 유지보수 요청 폼(지시문 · 바꿀 말 · 새 말 · 수정 유형 · 대상 · 넣을 문장 · 대안 · 옵션 둘 — 「대소문자만 다른 표기도 함께 바꾸기」·「글자 치환 외에 함께 바뀔 내용도 AI 가 제안」) + 최근 작업 목록. `?from=&to=` 와 `?type=&subject=&content=` 로 칸이 미리 채워진다(채팅 되묻기가 주는 링크 — 값은 이스케이프) |
| POST | `/admin/change-requests` | 리다이렉트 | 작업 시작(CSRF). 사용자당 동시 1건 |
| GET | `/admin/change-jobs/{id}` · `/admin/change-jobs/{id}/body` | 페이지 · HTMX 조각 | 리포트(언급 M곳 중 수정안 N곳 · 큐레이션 수동 처리 필요 수 · 버려진 수정안과 사유 · **대소문자 변형 경고**)와 문서별 청크 Diff(`ChunkDiff` + `UnifiedDiffFormatter`, 의미 변경은 「검토 필요」 배지). 적용 중에는 승인된 수정안이 남아 있는 동안 3초 폴링 |
| POST | `/admin/change-jobs/{id}/docs/approve` · `/reject` | 리다이렉트 | **문서 단위** 승인·거절(되살릴 수 없음). 승인은 원문에 넣기만 하는 자연어 수정(사용 중단 표시·주의 사항 추가)에서만 되고 곧바로 적용이 시작된다 — 그 밖의 작업은 `?notice=review-only` 로 돌아와 검토 화면에서 하나씩 확인한다. 적용 결과는 수정안별 `applied`/`stale`/`failed` + 문서별 변환 MD 상태(반영됨 · 글자 치환만 · 바뀌지 않음 · 없음)와 "원본 파일은 바뀌지 않는다" 경고 |
| POST | `/admin/change-jobs/{id}/proposals/{pid}/edit` · `/regenerate-context` · `/withdraw` | `fragments/change-proposal-card :: card` · 같음 · `204` + `HX-Refresh` | 작업 화면에서 수정안 하나를 고치기 · 맥락과 키워드 다시 만들기 · 빼기(검토 대기 중일 때만) |
| POST | `/admin/change-jobs/{id}/chunks/propose` | 리다이렉트 | 자연어 작업의 리포트에서 고른 청크(`chunkIds`)에도 수정안을 만든다 |
| GET | `/admin/change-jobs/{id}/review?p=&status=&doc=` · `/review/list` · `/review/{pid}` | 페이지 `admin-change-review` · 목록 조각 · 항목 조각 | **수정안 검토 화면**(`AdminChangeReviewController`) — 목록 1 : 수정 전 3 : 수정 후 3. `status` = `open`(기본)·`applying`·`applied`·`withdrawn`·`problems`·`all` |
| POST | `/admin/change-jobs/{id}/review/{pid}/diff` · `/draft` · `/confirm` · `/withdraw` · `/restore` · `/reapply` | 조각 · `204`/`422` · 다음 항목 조각 · 같음 · 항목 조각 · 같음 | 강조만 다시 계산(저장 안 함) · 고친 글 저장 · **확인하고 적용** · 빼기 · 처음 수정안으로 · 실패한 것 다시 적용. 그사이 다른 관리자가 고쳤으면 409(평문 사유) |
| POST | `/admin/change-jobs/{id}/review/batch` · `/review/retry` | 목록 조각 / 409 | 넣기만 하는 수정안 한꺼번에 적용(위 승인과 같은 규칙) · 미뤄진 적용 다시 시도 |

- 전부 `/admin/**` 는 ADMIN 전용(보안 체인), 리포트 `/ui/impact-jobs/**` 는 로그인한 요청자·관리자. 폴링 조각은 HTMX 가 끝난 작업에서 `hx-trigger` 를 내려 스스로 멈춘다.
- 채팅 쪽 표시: TOOL 노드 진입은 SSE `stage`(`id=tool`, "도구로 조회 중...", `chat-stream.js` 의 `STAGE_LABELS`), 재검색은 `stage`(`id=search_retry`). 영향도·유지보수 시작·되묻기는 **정형 답**(응답 모드 S, 출처·검증 배지 없음)이고 작업 링크를 담는다.

### 3.6 인증 (AuthController)

| Method | Path | 반환 | 설명 |
|--------|------|------|------|
| GET | `/login` | `auth/login.html` | 로그인 페이지 — `app.auth.enabled=true`(전체 인증) 또는 `app.auth.management-only=true`(관리 전용 인증, §6.17 B안)일 때 활성. 그 외(평문 no-auth)는 `redirect:/` |
| GET | `/signup` | `auth/signup.html` | 회원가입 페이지 |
| POST | `/signup` | redirect `/` 또는 오류 | 회원가입 처리 (성공 시 자동 로그인) |
| GET | `/setup` | `setup/wizard.html` | 첫 실행 마법사 — **모든 인증 모드**에서 DB에 관리자가 없을 때만(있으면 `redirect:/`). 확인 코드는 앱이 만들고(`{DATA_DIR}/setup-code.txt`), `AUTH_SETUP_TOKEN`(32자 이상)이 있으면 그 값이다 |
| POST | `/setup/verify` · `/setup/test/{llm\|embedding\|vector}` · `/setup/complete` | JSON | 확인 코드 검사 · 연결 시험(서버에서 나간다) · 저장(관리자 + 기동 설정 + 로컬 LLM 을 한 트랜잭션으로) 뒤 다시 시작. 요청마다 확인 코드를 싣고 IP 당 분당 10회. 끝나면 `/login`(로그인 없음 모드는 `/`)으로 간다 |
| POST | `/setup` | redirect | 관리자만 만드는 예전 폼 — 화면에서는 쓰지 않지만 남아 있다. 같은 확인 코드를 받고, 틀리면 403 |

---

## 3.9 사이드바 대화 목록 항목 (thread-list.html / thread-item.html)

단일 행 구조 — `fragments/thread-list.html`(전체 목록, `GET /ui/threads`)과 `fragments/thread-item.html`
(항목 1건, `PATCH /ui/threads/{id}/title` 응답)은 제목/날짜 한 줄만 렌더링한다.

```
{제목, 왼쪽 정렬}                              {날짜, 오른쪽 정렬}
```

- 버전과 태그는 사이드바 목록에서 표시하지 않는다.
- 제목(`text-truncate small`)과 날짜(`.thread-date.text-muted`, `font-size:0.72rem`)는 기존 스타일 유지.
- **제목의 `[버전]` 접두사 제거**: `ThreadMetaService`는 여전히 `title` 컬럼에 `"[{version}] {summary}"`를
  그대로 저장한다(하위 호환, DB 마이그레이션 없음) — 화면에는 `ThreadMeta.displayTitle()`이 선행
  `[..]` 브래킷을 정규식으로 잘라낸 값을 쓴다. 버전은 사이드바에 따로 표시하지 않는다.
- **태그는 스레드에 스냅샷 저장되지만 사이드바에 표시하지는 않는다**: `thread_meta.tags`(`V3__thread_tags.sql`)는
  그 스레드에서 **가장 최근에 보낸 메시지의 태그 선택**을 담는다 — `ChatController`가 `/ui/chat`·`/ui/chat/stream`
  양쪽에서 매 전송마다 `ThreadMetaService.updateTags()`를 호출해 무조건 덮어쓴다(제목 생성과 달리 "커스텀이면
  건너뛰기" 가드 없음). 렌더링용 헬퍼 `ThreadMeta.tagsDisplay()`(CSV → `"tag1, tag2"`)는 남아 있으나 현재 어느
  템플릿에서도 호출하지 않는다 — 2행 표시를 되돌리려면 이 헬퍼를 다시 쓰면 된다.

---

## 4. 라우팅 전략 UI

### 사이드바 드롭다운

| 선택지 | RoutingMode | 비고 |
|--------|------------|------|
| 비용 우선 | COST_FIRST | 기본값 (`app.llm.default-routing-mode`) |
| 품질 우선 | QUALITY_FIRST | |
| 단계적 | PROGRESSIVE | 품질 미달 시 PREMIUM 자동 전환 |
| 로컬 전용 | LOCAL_ONLY | LOCAL 미연결 시 오류 발생 경고 |

변경 시 `PATCH /ui/threads/{threadId}/routing-mode` → `thread_meta.routing_mode` 저장.

> **드롭다운 전체 숨김**: 위 표는 LOCAL_ONLY 옵션이 `disabled`되는 경우고, `app.llm.default-routing-mode`(`LLM_ROUTING_MODE`)가 `LOCAL_ONLY`면 드롭다운 컨테이너 자체가 렌더링되지 않는다 — 배포에 LOCAL 프로바이더만 있어 어떤 모드를 골라도 결과가 동일하기 때문. 판단 기준은 대화별 `routingMode`가 아니라 **배포 전체의 기본 모드**다(`ChatController`의 `localOnlyDeployment` 모델 속성, `chat.html` `th:if="${!localOnlyDeployment}"`).

### 입력 바 상단 행 (버전 · 태그 칩 · 이력 제외 · 응답 모드)

한 행에 좌측부터 **버전 셀렉터 → 태그 칩 → (여백) → 이력 제외 체크박스 → 세로 구분선 → 응답 모드 토글**을 배치한다
(`flex-grow-1` 스페이서로 뒤의 셋을 행 오른쪽 끝에 붙임). 구분선(Bootstrap `.vr` + `.chat-option-divider` — 글자 높이로 줄여
가운데 정렬)은 두 손잡이가 다른 축(이 메시지가 무엇을 보는가 / 답변의 성격)이라 체크박스가 `응답옵션`의 일부로 읽히지 않게 가른다. 좁은 화면에서는 `flex-wrap` 으로 다음 줄로 내려간다(375px 에서 가로 넘침 없음).

> **버전 셀렉터는 첫 메시지 뒤에 잠긴다**: 대화 하나에 문서 버전 하나다(`DOCUMENT_VERSION_DESIGN` §6.1). 다시 연 대화는 서버가 `disabled` 로
> 그리고(`versionLocked` = `thread_meta` 행이 있다), 새 대화는 서버가 메시지를 받아들인 첫 신호(SSE `stage`, 답변 재사용의 성공)에
> `lockChatVersion()` 이 잠근다. 화면이 무엇을 보내든 서버는 저장된 버전을 쓴다(`ChatController.conversationVersion`). 옆의 **다른 버전으로
> 새 대화** 메뉴는 버전이 둘 이상일 때만 있고 `GET /?version=…` 로 간다.

> **태그 입력창은 없다**: 검색 스코프 태그는 이 행의 **칩을 클릭해서만** 토글한다(별도 텍스트 입력창 없음).
> 칩 토글 결과는 hidden 필드 `#chat-tags-input`(`name="tags"`)에 쉼표로 모여 전송되므로 서버 계약은 그대로다.

**태그 칩 목록의 `All`**: 칩 목록 맨 앞에 항상 `All` 칩이 붙는다. `All`을 클릭하면 태그 선택을 모두
비운다 — 태그가 하나도 선택되지 않은 기존 "미선택 = 전체 문서 검색" 의미론을 그대로 재사용하는 UI일 뿐,
서버에 별도의 "all" 태그가 존재하는 게 아니다. `chatSyncTagChips()`가 현재 선택 개수(0 = `All` 활성,
1개 이상 = `All` 비활성)로 매번 다시 계산하므로, 새 대화의 기본 상태(hidden 필드가 비어 있음)에서 `All`이
자동으로 활성 표시되고, 다른 태그를 하나라도 고르면 `All`이 자동으로 꺼진다 — 별도의 "기본 선택" 로직은
없다. 목록 자체는 `GET /api/v1/tags?excludeCommon=true`로 받아온다 — 스코프(버전) 내 **모든 문서에 공통인
태그**는 어차피 아무것도 좁히지 못하는 필터라 애초에 응답에서 빠진다(`DocRegistry
.distinctTagsExcludingCommon()` — doc_id별 태그 집합의 교집합을 계산해 제외; 태그가 하나도 없는 문서가
스코프에 있으면 교집합이 비어 아무것도 제외되지 않는다). 문서 업로드/편집 화면(`documents.html`)의 태그
제안 입력은 이 필터를 타지 않는 `excludeCommon` 없는 기본 호출을 그대로 쓴다 — 태그를 붙이는 쪽은 흔한
태그일수록 오히려 더 봐야 하기 때문이다. 지식 제안 게시판(§3.5-bis)은 여기에 더해
`includeCurated=true`를 붙여 **문서 태그 ∪ 큐레이션 태그**를 받는다(큐레이션 항목은 문서가 아니라
`doc_registry` 에 없어 기본 호출로는 잡히지 않는다).

**응답 모드 토글 (S/N/C)**: 콤보박스가 아니라 `.btn-check` 기반 버튼 토글 그룹(`#response-mode-group` 안의
`#response-mode-s/n/c`. **`#response-mode-c`는 `app.llm.creative-mode-enabled`가 켜져 있을 때만 렌더된다** —
아래 "운영자 스위치" 참고) — 왼쪽에 `응답옵션`(`chat.response.group.label`) 라벨이 붙는다. 버튼 폭은 기본
`btn-group-sm`의 약 1.5배(`.response-mode-btn { min-width: 2.6rem }`, `app.css`)로 넓히고 `font-weight:700`으로
굵게 표시한다. 버튼에는 `S`/`N`/`C` 글자만 표시하고, 마우스를 올리면 상세 설명이 뜬다 — 단 네이티브 `title`
속성이 아니라 **Bootstrap Tooltip**(`data-bs-toggle="tooltip"` + `new bootstrap.Tooltip(el, {delay:{show:100,
hide:0}})`, 하단 스크립트에서 초기화)이다. 네이티브 title 툴팁은 브라우저 기본 지연(~1.5초)이 있어 체감상
너무 늦게 뜨는 문제가 있었고, `bootstrap.bundle.min.js`가 `layout/base.html`에 이미 로드돼 있어(Popper 포함)
추가 의존성 없이 전환 가능했다. 선택은 hidden 필드 `#form-response-mode`(`name="responseMode"`)에 동기화되고
`localStorage['chatResponseMode']`에 저장되어 재방문 시 복원된다 — HTMX 폼 전송과 SSE(`new FormData(form)`)
둘 다 이 hidden 필드를 그대로 집어간다.

| 선택지 | ResponseMode | 답변 성격 | 프롬프트의 분량 지침 |
|--------|-------------|----------|--------------------|
| S | `S` | 요약 하나로 (`## 요약` 섹션만) | **1,000자 이내** + 4~7줄 |
| N | `N` | 문서에 충실하게, 5섹션 (기본값) | 숫자 없음 — "구체적이고 자세하게" |
| C | `C` | 문서를 **재료로** 코드·설정 생성, 4섹션 | 숫자 없음 — "구체적이고 자세하게" |

**이력 제외 체크박스 (PLAN §6.31)**: `#exclude-history-toggle`(라벨 `chat.exclude-history.label`, 툴팁은 감싼
`#exclude-history-wrapper` 의 Bootstrap Tooltip — `chat.exclude-history.tooltip`). 값은 hidden 필드
`#form-exclude-history`(`name="excludeHistory"`, `true`/`false`)로 가서 HTMX 폼·SSE 의 `FormData(form)` 가 그대로 싣는다(태그 칩의
`#chat-tags-input` 선례). 켜면 그 메시지의 RAG 답변 프롬프트에서 `[이전 대화]` 를 빼고 그 자리만큼 문서를 더 검색한다
(`RetrievalService.historyBoostFor`). 수명은 응답 모드와 같되 **저장하지 않는다** — 보낸 뒤에도 남고, RAG↔Direct 토글(어느 방향이든
해제)과 페이지 로드(새 대화·다시 연 대화)에서 풀린다. Direct 에서도 쓸 수 있다 — 그때는 `[이전 대화]` 만 빼고 문서 부스트는 없다
(`DirectAnswerService.withoutExcludedHistory`).

**질문 버블의 `이력 제외` 표시**: 켠 턴의 질문 버블에 두 글자 표기(`[RN]`) 다음 작은 테두리 표시(`.bubble-user-flag`)가 붙는다 —
표기에는 섞지 않는다(렌더러 넷·규칙의 출처 둘, `data-question`·`data-response-mode` 도 그대로). 모양은 `base.html` 의
`bubbleHistoryMark()` 하나이고 클라이언트 렌더러 셋(스트리밍 · 재사용 · HTMX 낙관적 버블)이 부른다. 서버 렌더(기록 루프)는 같은 마크업을
`turn.excludeHistory` 로 그린다(`HistoryExclusionRendererConventionTest` 가 넷을 고정). 답변 아래 안내 줄(`budgetNote` 자리)에는
"이전 대화를 제외하고 문서를 N개 더 사용했습니다."가 사실로 나온다 — 창에 막혀 문서를 덜었으면 축소 안내 문장이 뒤에 붙는다.

**옛 `L`(원문 최대)은 제거됐다** — 같은 검색 결과를 받아 재료가 동일했고 실측 분량이 M과 4.6%밖에
차이 나지 않았다(PLAN §6.24). 화이트리스트(`CREATIVE_MODE_ENABLED`가 켜져 있으면 `['S','N','C']`, 꺼져 있으면 `['S','N']`)에
없는 값은 기본값 `N`으로 떨어지므로
브라우저 `localStorage`에 남아 있던 `'M'`·`'L'`도 그대로 흡수된다 — 서버의 `ResponseMode.parse()`와
같은 규칙이다.

**분량은 프롬프트가 정하고, 토큰 예산은 안전판이다.** `ResponseMode.maxTokens()`
(`= min(설정값, max(256, max(round(설정값×비율), 하한)))`, S 0.15/2,000 · N·C 0.70/5,000)가 내는 값은
**블로킹 호출의 `ChatOptions.maxTokens`에만** 붙는다 — 스트리밍 채팅에는 토큰 상한이 없다. 예전에는
이 숫자가 `prompt.answer.style.*`의 "약 N자 이내로" 목표치로도 재사용됐지만, 긴 출력에서 그 목표가
아무 일도 하지 않는다는 것이 확인돼(옛 M/L이 구분되지 않은 원인) **그 층 자체가 제거됐다**. 지금은
모드별 전용 시스템 프롬프트(`prompt.answer.system.{s,n,c}`)가 분량을 지시한다. `/settings`의 생각(추론)
수준 카드(관리자 전용)가 답변 사이트마다 모드별 블로킹 예산과 어느 항이 이겼는지를 계산 근거에 적는다. `AnswerService.truncate()`의 20,000자 컷은
모드와 무관한 절대 상한으로 그대로 유지된다.

> **Direct 배타는 `C`에만 걸린다**: S/N은 검색 없이도 의미가 있어(`prompt.direct.system.{s,n}`) Direct 토글이
> 그 두 버튼을 건드리지 않는다. C는 `directSystemPromptKey`가 `null`이라(`allowsDirect()=false`) Direct에서
> 성립하지 않으므로, `updateResponseModeAvailability(isDirect)`가 `#response-mode-c`를 `disabled` 처리하고
> 선택 중이었다면 `localStorage`까지 `N`으로 되돌린다(RAG로 돌아가도 자동 재선택하지 않는다 — 구 `L`과 같은 규칙).
> **클라이언트 비활성화는 편의일 뿐이다** — 구 `L`은 이것만 있고 서버 가드가 없어 손으로 만든 요청이 통과했다.
> 실제 방어는 `ChatRequest`(REST) 컴팩트 생성자와 `ChatForm.responseModeOrDefault()`(HTMX 폼 + SSE가
> 공유하는 값 객체)에 있고, 거기서 `N`으로 강등되므로 저장되는 `conversation_turns.response_mode`까지
> 실제 동작과 일치한다. 두 가드가 **레코드 안**에 있는 이유는 이 판정이 요청 자체에서만 파생되기
> 때문이다(설정 조회가 필요 없다).
>
> ⚠️ 예전 판에는 "`ChatController.normalizeResponseMode()`는 SSE 경로를 지나가지 않는다"고 적혀 있었는데
> **사실이 아니다** — `streamChat()`과 `postChat()`이 모두 그 메서드를 부른다. 아래 운영자 스위치가 바로
> 그 지점에 걸려 있으므로, 이 문장을 믿고 "SSE는 컨트롤러 가드를 안 탄다"고 읽으면 안 된다.

> **운영자 스위치 — C는 통째로 닫을 수 있다**: `app.llm.creative-mode-enabled`(기본 ON, `/settings`의
> "LLM 튜닝"에서 핫 수정)를 끄면 `#response-mode-c`가 **비활성이 아니라 아예 렌더되지 않는다** — 사용자가
> 영영 켤 수 없는 회색 버튼을 입력창에 남길 이유가 없기 때문이고, 그래서 `updateResponseModeAvailability()`와
> `applyResponseMode()`는 이 요소의 **부재를 견뎌야 한다**(`getElementById`가 `null`을 주고, 그걸 건드리면
> `TypeError`로 `DOMContentLoaded` 블록 전체가 죽는다 — 제거된 `L` 참조가 그 사례였다). 서버 판정은 이와
> 독립적으로 `SettingsService.effectiveResponseMode()` 한 곳에서 이뤄지고, 세 진입점
> (`postChat`·`streamChat`의 `normalizeResponseMode()`, REST 의 `withAvailableResponseMode()`)이 전부 그것을
> 지난다. "어떤 모드가 이 스위치에 종속되는가"는 `ResponseMode.operatorToggleable()`이 알고(지금은 C 뿐),
> 기본 모드는 절대 여기 해당할 수 없다(강등 대상이 자기 자신이 되어 스위치가 무의미해진다).
> **과거 기록은 건드리지 않는다** — 이미 C로 답한 턴의 `[RC]` 표기와 검증 배지는 그대로 남는다.

> **컨텍스트 축소 표시 (§6.26)**: 프롬프트가 프로바이더의 창을 넘으면 서버가 문서·이력을 미리 덜어내고,
> 그 사실을 두 곳에 남긴다 — 답변 아래 한 줄(`컨텍스트 한도로 검색된 문서 10개 중 6개만 사용했습니다.`)과
> 프롬프트에 실리지 못한 출처의 `미사용` 배지. **출처 목록은 검색된 전부를 그대로 보여주므로** 이 표시가
> 없으면 모델이 읽지 않은 청크가 읽은 것과 똑같이 나열된다. `응답 0%`(읽고도 안 썼다)와는 다른 사실이라
> 배지를 따로 둔다 — 뒤엣것만이 "답변이 불완전할 수 있다"는 뜻이다.
> 렌더러는 늘 그렇듯 셋이고, 스트리밍은 출처 배지가 RETRIEVAL 직후에 그려지므로 `done` 이벤트의
> `promptExcluded`(chunkId 배열)로 사후에 붙인다 — 참여도(`attribution`)와 같은 자리, 같은 이유다.

> **`S`에서는 좋아요 버튼이 비활성이다**(`allowsSubmission() = false`) — 사유가 툴팁에 붙는다. S는 배경·이유·전제를
> 일부러 덜어낸 형식이라 오래 남길 지식의 원본이 아니기 때문이다. **`C`는 §10.11에서 열렸다** — 예전에 막았던 이유
> (만들어 낸 코드가 다음 턴의 "문서"가 되는 되먹임)가 치명적이었던 것은 게이트가 없었기 때문이고, 사람이 편집하고
> 관리자가 승인하는 지금은 C 답변도 같은 심사를 받는다. 싫어요는 모드와 무관하게 동작한다. 상세는 PIPELINE §3.1.

> **`C`는 답변 재사용 후보에서도 빠진다**(`allowsReuse() = false`). "다시 만들어 줘"에 저장된 코드를 그대로
> 돌려주면 요청한 바로 그 일을 하지 않는 셈이 되기 때문이다 — 근거 청크가 그대로여도 마찬가지다.
> 판정은 `QuestionReuseRepository`의 WHERE 술어가 enum에서 만들어 추천 조회와 재사용 조회가 함께 쓴다.

### 질문 글자 수 카운터 (긴 질문)

입력창 오른쪽 아래의 `#question-counter` (`현재 / 최대`)는 질문이 **500자를 넘을 때만** 보이고(`LongQuestionQuery.SHORT_LIMIT` — 짧은 질문에는 군더더기라 숨긴다) 최대를 넘으면 붉게 바뀐다. 최대는 서버 설정 `app.chat.max-question-chars`(기본 10,000, `/chat` 이 `maxQuestionChars` 모델 속성으로 내려준다)이고, 실제로 받는 상한은 거기에 **서빙 모델의 창에 들어가는 길이**(`QuestionLimit`)를 더해 둘 중 작은 쪽이다 — 창이 작으면 서버가 "이 모델에서는 약 N자까지"로 거절한다(화면의 최대 숫자는 설정값이라 그보다 클 수 있다). 마우스를 올리면 뜨는 풍선(`chat.input.counter.title`)이 500자 초과는 앞뒤 발췌+핵심 낱말로, 1,000자 초과는 LLM 이 만든 검색문으로 검색하고 답변에는 질문 전문이 쓰인다는 것을 알려 준다([ADMIN_MANUAL §9](../ADMIN_MANUAL.md)).

### 질문 내비게이션 (현재 질문 풍선 · 전체 질문 보기)

답변이 수십 줄인 것이 보통이라, 조금만 스크롤하면 그 답변이 **어떤 질문에 대한 것인지** 화면에서 사라진다. 두 가지로 보완한다.

| 요소 | 위치 | 동작 |
|------|------|------|
| `#current-question-float` | 대화 영역 **우측 상단** (`.chat-messages-wrap` 기준 absolute) | 지금 읽고 있는 턴의 질문을 사용자 버블과 같은 색 풍선으로 최대 3줄까지 표시(원문 + 다음 줄 `(다듬은 질문)`). 클릭(또는 Enter/Space)하면 그 질문 위치로 이동 |
| `#question-nav-btn` / `#question-nav-panel` | **'맨 아래로' 버튼 바로 위** | 이 대화의 질문 전체 목록(번호 · 질문 2줄 · 그 아래 `(다듬은 질문)` 2줄 · 시각)을 카드 풍선으로 열고, 항목을 누르면 그 질문으로 이동 후 닫힘. 바깥 클릭 · `Esc` · X 로도 닫힌다 |

- **질문 원본은 `.user-turn[data-question]` 하나에서만 읽는다.** 서버 렌더 경로(`chat.html`의 `turns` 루프)와 스트리밍 경로(`chat-stream.js`의 `appendUserBubble()`)가 같은 표식을 심는다 — 한쪽만 고치면 새로 보낸 질문이 목록에서 빠진다.
- **답변 뒤에 다듬은 질문**(`PostAnswerService`, `conversation_turns.clarified_question`)은 원문과 **다를 때만** 질문 버블 아래 `(다듬은 질문)` 줄과 `data-clarified-question` 속성으로 붙는다. 같은지 판정은 서버 한 곳(`PostAnswerService.differs()` — 공백·끝 문장부호·대소문자만 다르면 같다)이고, 목록·풍선(`qnavClarifiedOf()`)은 그 속성을 그대로 보여줄 뿐이다. `data-question`에는 섞지 않는다. 다듬기는 턴 저장 뒤 비동기로 끝나므로 방금 보낸 질문에는 **답변이 끝난 뒤 몇 초 안에** 붙는다(`chat-stream.js` 의 `loadTurnExtras()` → `applyClarifiedQuestion()` 이 서버 렌더와 같은 자리·같은 표식으로 넣는다 — 아래 "이어서 물어보기"와 같은 응답이다).

### 이어서 물어보기 (답변 아래 추가 질문 칩)

답변이 끝나면 서버가 LLM 을 한 번 더 불러 **이어서 물어볼 만한 질문**(`llm.follow-up-questions-count` 개, 2~5·기본 3)을 만든다(`PostAnswerService`, 질문 다듬기와 한 번의 호출). 대화마다 마지막 답변의 것만 DB(`thread_follow_up`)에 저장한다.

- **가장 최근 답변 아래에만** 붙는다 — `onDone` 이 턴 id 를 받으면 `GET /ui/threads/{threadId}/turns/{turnId}/extras` 를 한 번 기다리고(20초), 결과의 칩을 그 답변 버블 바로 뒤(`.follow-up-questions`)에 넣는다. 새 질문을 보내는 순간(`submit`)·재사용 답변이 붙는 순간(`appendReusedTurn()` → `window.clearChatFollowUps()`) 칩을 치우고 기다리던 요청도 끊는다(`AbortController`) — 늦게 온 결과가 엉뚱한 답변 아래에 붙지 않는다.
- **누르면 입력창에 넣을 뿐 보내지 않는다** — 비었으면 그 질문으로, 쓰던 글이 있으면 다음 줄에 덧붙인다(같은 질문이 이미 한 줄로 있으면 다시 넣지 않는다). 포커스·커서 끝 이동 후 `input` 이벤트를 쏴서 높이 맞춤·질문 추천이 사람이 친 것과 똑같이 돈다. 사용자가 고쳐서 직접 보낸다.
- **대화를 다시 열 때**는 마지막 턴에 대해 `waitMs=0` 으로 한 번 묻는다 — 저장된 제안이 그 턴의 것이면 칩이 다시 붙는다(서버 재시작 뒤에도). 설정을 끈 뒤에는 저장돼 있어도 내주지 않는다.
- 응답이 204 면(대상이 아니었거나 설정이 꺼졌다) 아무것도 붙이지 않는다. 검색 0건 정형 답변·인사처럼 근거 없는 답변 뒤에는 처음부터 만들지 않는다.
- 크기는 채팅 글자 크기의 비율(`.follow-up-chip` 0.875em, 라벨 메타 단계) — 인라인 크기를 쓰지 않는다(`ChatFontSizeConventionTest`).
- 풍선 표시 규칙은 `qnavUpdateFloat()` 하나에 있다: 목록 상단에서 `QNAV_ANCHOR_PX`(48px) 아래를 기준선으로 잡아 그 위로 시작점이 올라간 **마지막** 턴이 "지금 읽는 턴"이고, 그 질문 버블이 아직 화면에 남아 있으면 풍선은 숨는다(같은 문구를 두 번 보여줄 이유가 없다). 기준선을 상단 딱 그 지점이 아니라 조금 아래로 잡는 이유는 목록에서 이동했을 때 질문이 상단 12px 아래에 놓이기 때문 — 상단 기준이면 방금 이동해 온 질문이 '다음 턴'으로 분류돼 풍선이 바로 앞 질문을 가리킨다.
- 목록은 **열 때마다 DOM에서 다시 만든다**(별도 상태 없음). 버블 추가는 `#chat-messages`의 `MutationObserver`(`childList`, `subtree` 없음 — 스트리밍 토큰은 답변 버블 *안*에서 일어나므로 잡히지 않는다)로 감지해 버튼 노출/목록을 갱신한다.
- `.chat-messages-wrap`은 순전히 위치 기준용 래퍼다. 풍선을 스크롤 컨테이너(`#chat-messages`) 안에 두면 내용과 함께 흘러가고, 바깥 채팅 영역에 두면 상단바·이어가기 배너 위에 얹힌다.
- 두 버튼의 `bottom` 값은 서로 물려 있다 — `.scroll-to-bottom-btn`(7.125rem) + 높이 2.5rem + 간격 0.425rem = `.question-nav-btn`(10.05rem). 하나를 옮기면 나머지도 함께 옮겨야 한다.

### 응답 메타데이터 (어시스턴트 버블 하단)

```
🤖 gemini-flash  ·  ⏱ 4.2초  ·  📥 1,284 tokens in  ·  📤 512 tokens out  ·  🔄 LLM 4회
```

PROGRESSIVE 업그레이드 시 `🔝 고추론 재분석 → {premiumProvider}` 배지 추가.

> **시각 표기**(`layout/base.html`의 `formatBubbleTime()`): 오늘 주고받은 메시지는 `14:32`, 오늘이 아니면 ISO 날짜가 앞에 붙어 `2025-09-21  14:32`. 로케일 표기(`2025년 9월 21일` / `September 21, 2025`)를 쓰지 않는 이유는 시각과 한 줄에 붙여 놓으면 단위 글자가 섞인 표기가 어디까지 날짜인지 읽기 어렵기 때문이다. **다섯 렌더 경로가 이 함수 하나를 쓴다** — 서버 렌더 복원 턴(`applyMsgTimes()`), 재사용 버블(`appendReusedTurn()`), HTMX 낙관적 버블, SSE 스트리밍(`chat-stream.js`의 `nowTimeStr()`), 중단 메시지. 질문 내비게이션 목록은 그려진 버블의 텍스트를 그대로 읽으므로(`qnavTimeOf()`) 자동으로 같은 표기다. 날짜와 시각 사이는 **NBSP 두 개**(`\u00A0`)다 — HTML은 연속 공백을 한 칸으로 접어 일반 공백 두 개로는 한 칸이 되고(이 값은 `textContent`와 `innerHTML` 양쪽으로 들어간다), NBSP 라 날짜와 시각이 서로 다른 줄로 갈라지지도 않는다. **서버는 시각을 포맷하지 않는다** — `data-utc-time`에 UTC 원문만 싣고 변환·표기는 전부 클라이언트다.

### 출처 Hover 미리보기

**출처 라벨 형식**: `RetrievalService.formatSource()`가 청크 메타데이터의 `chapter_no`(H2~H6 헤딩 기반 계층 번호, 예: `1.5.3`)가 "0"이 아니면 `"파일명 | ch 1.5.3"`, PPTX·PDF 는 `"파일명 | p.12"`, 그 밖(DOCX·MD·TXT 의 첫 소제목 앞)은 `"파일명"` 만 표시한다. 번호는 지금 문서의 것이고, 다시 연 대화에서 답변 당시와 다르면 뒤에 `(답변 당시 1.5.3)`, 슬라이드·쪽은 `(답변 당시 p.7)` 이 붙는다(`SourceRef.positionThen`, 문구 `sources.position-then`). 답변이 쓴 절을 가릴 수 있으면 첫 절 대신 그 절들을 적는다(`"파일명 | ch 26.20, 26.21"`, 셋까지 — `ChunkSections`, 어림). 스트리밍은 검색 직후 첫 절로 그렸다가 `done` 의 `sections` 로 바꾼다. 절의 제목은 `data-sections` 에 실려, 출처를 누르면 원문 보기가 첫 절로 가고 그 제목들을 칠한다(`.used-section`). 문서 버전이 **둘 이상일 때만** 이름 뒤에 버전이 붙는다(`"파일명 (9.0) | p.12"`, `DocumentVersions.labelOf`; 하나면 글자까지 예전과 같다). **페이지도 모르면 그 자리를 비운다**(`"파일명"`) — 예전에는 `"파일명 | p.?"` 였는데, 챕터 쪽은 이미 같은 규칙(`"ch ?"` 대신 파일명만)이라 페이지 쪽만 물음표를 찍고 있었다. 이게 드러나는 자리는 **삭제된 청크**다: 다시 연 대화의 출처는 위치를 라이브 조인으로 가져오므로 청크가 지워지면 그 조인이 비어 온다(그래서 `turn_source_ref` 가 턴 저장 시 위치를 함께 스냅샷해 두고, 조인이 비면 그 값을 쓴다 — 다만 그 컬럼이 생기기 전에 저장된 턴은 스냅샷이 없어 여전히 비어 온다). 그때 `?` 는 "페이지가 있는데 못 읽었다"처럼 보이지만 실제로는 가리킬 페이지가 더는 존재하지 않는다. **스냅샷도 없으면 파일명은 `doc_id` 에서 꺼낸다**(`DocRegistry.filenameFromDocId()`) — `doc_id` 가 `파일명_sha256앞8자리`라 파일명이 거기 들어 있고, 문서 목록도 같은 규칙으로 파일명을 얻는다. 추가 조회가 없으니 대화를 열 때 턴마다 도는 경로(SQLite pool=1)에 부담이 없고, 문서까지 지워진 출처도 같은 이름을 얻는다. 처음에는 `doc_registry` 에서 파일명을 읽으려 했는데(`DocRegistry.findFilenames()`) 그 테이블에는 파일명 컬럼이 없어, 이 경로를 타는 대화가 열리지 않았다(2026-09-28 수정). **큐레이션 Q&A**(§10.10 · §10.11, 승인된 지식 제안)가 출처로 포함된 경우엔 파일명·페이지가 없으므로 `"💬 큐레이션 Q&A"` 고정 라벨로 표시된다.

출처 목록 항목에 Bootstrap Popover (`hover focus` 트리거). `SourceRef.preview`에 청크 텍스트 앞 700자 포함.

### 검색어 재작성 안내 (§10.12)

짧은 후속 질문이 검색용으로 다시 쓰인 턴에는 **설정과 무관하게 항상** 한 줄이 붙는다(예전에는 `ui.retrieval-metrics-enabled` 를 켜야 보이는 진단값이었다 — 사용자가 실제로 검색에 쓰인 질문을 알 수 있게 바꿨다).

```
🔍 검색에 사용된 질문: SSE 타임아웃 설정은 어디에 있어?
```

**질문 버블에는 원문(`그거 어디야?`)이 그대로 남는다** — 답변 프롬프트의 질문도 원문이고, 재작성은 검색 축과 분류기만 쓰기 때문이다. 그래서 재작성이 빗나가면 사용자에게는 "나쁜 검색어"가 아니라 **"엉뚱한 답변"** 으로만 보이고, 이 줄이 없으면 원인을 짚을 방법이 없다.

- 렌더러는 여기서도 **셋**이다(`message-assistant.html` · `chat.html` 의 기록 루프 · `chat-stream.js`). 서버 렌더 둘과 스트리밍(SSE `done.condensedQuestion`) 모두 숨김 없이 그린다. 출처 수치(`source-metrics`)만 여전히 `ui.retrieval-metrics-enabled` 를 따른다.
- **새로고침 후에도 남는다** — `VerificationSnapshot.condensedQuestion` 으로 `conversation_turns.verification` 에 함께 저장한다(`budgetNote` 와 같은 이유: 화면에 남은 것만으로는 판단할 수 없는 값이라 기록이 사라지면 진단이 끊긴다).
- 재작성이 없었던 턴(대부분)에는 값 자체가 없어 줄도 없다.

### 출처 검색 진단 수치 (1단계)

`ui.retrieval-metrics-enabled`(기본 **OFF**, §3.5)를 켜면 출처마다 수치가 붙는다 — **"왜 이 청크가 검색됐는가"를 설명하는 값이지, 답변에 얼마나 쓰였는지가 아니다**(그건 아래 `answerShare`).

> **채팅에 실제로 보이는 것은 아래 표의 전부가 아니다.** 4개 필드는 REST/SSE 페이로드와 `/admin` 패널에 모두 실리지만, 채팅 출처 줄에는 **근거 품질 한 칸 + 응답 참여도**만 렌더한다:
>
> ```
> 유사도 0.72 · 응답 31%      ← 유사도가 있으면 유사도
> bm25:1 · 응답 12%           ← 없으면 축 표기로 대체
> ```
>
> - **`retrievalShare`는 채팅에서 뺐다** — 순위 기반 RRF라 한 턴 안에서는 값이 평평해(1위 13% vs 8위 12%) 출처끼리 비교하는 용도로는 변별력이 거의 없다. 여러 턴의 경향으로 읽어야 의미가 생기므로 `/admin` 패널의 몫이다.
> - **유사도와 축별 순위는 비는 조건이 서로 배타적**이라 한 칸을 폴백 체인으로 채운다 — 순수 BM25 히트는 키워드 축 문서가 SQL 행이라 거리값이 없고(유사도 null), 쿼리 확장 실패 폴백 턴은 RRF를 건너뛰어 축 순위가 없다(유사도는 `Document.getScore()`로 살아 있음). 둘 다 비는 경우는 실질적으로 없다.
> - 축 표기로 대체됐다는 사실 자체가 **"의미가 아니라 단어로 걸린 청크"**라는 신호가 된다.
> - 폴백 체인은 **세 렌더 경로**(`chat-stream.js`의 `renderSourceMetrics()`, `message-assistant.html`, 그리고 `chat.html`의 이전 turn 복원 마크업)에 같은 규칙으로 구현돼 있다 — `/chat/{threadId}`를 다시 열면 이전 turn은 프래그먼트가 아니라 `chat.html` 자체 마크업으로 그려지므로, 여기를 빠뜨리면 새로고침하는 순간 수치가 사라진다.
> - **복원 값의 출처는 `conversation_turns.retrieval_metrics`**(3단계 영속). 출처 목록 자체는 현재 청크 기준으로 재구성한 쪽(`QuestionReuseService.sourceRefsForTurn()`)이 권위이고 — 라벨·미리보기·삭제된 청크 placeholder는 저장 blob이 알 수 없다 — `RetrievalMetricsService.enrich()`가 **수치만 `chunkId`로 병합**한다. 저장 기록이 없는 출처·턴은 그대로 통과하므로 목록에서 사라지지 않는다. DB 재사용 turn은 검색을 돌리지 않아 기록 자체가 없다.

| 값 | `SourceRef` 필드 | 의미 |
|---|---|---|
| `유사도 0.72` | `similarity` | 질의와의 코사인 유사도(`1 - distance`). 벡터 축에 없던 청크는 **null**(0.0 아님) |
| `검색 18%` | `retrievalShare` | 가중 RRF 점수 ÷ 최종 컷 전체 합. 후보 풀이 아니라 **답변 노드가 실제로 받은 문서들** 기준으로 정규화 |
| `vec:2, bm25:5` | `axisRanks` | 축별 순위. 여러 MultiQuery 벡터 축에 걸치면 **최선 순위** |
| `응답 31%` | `answerShare` | **응답 참여도(2단계)** — 답변 텍스트 중 이 청크에서 온 것으로 추정되는 비율. 아래 별도 설명 |

- **`retrievalShare`는 순위 기반이라 의도적으로 평평하다** — RRF가 `w/(rank+1+k)`이고 k 기본값이 60이라 1위(0.0164)와 8위(0.0145)의 차이가 작다. 변별력은 `similarity` 쪽에서 봐야 하며, 실제 진단에 가장 쓸모 있는 건 `axisRanks`다("벡터 12위인데 BM25 1위라 올라옴" → `SEARCH_RRF_KEYWORD_WEIGHT` 조정 근거).
- **null은 "측정 안 됨"이지 0이 아니다.** BM25/큐레이션 축에만 걸린 청크는 유사도가 없고, 쿼리 확장 LLM 호출이 실패해 폴백 경로로 빠진 턴은 RRF 자체를 건너뛰어 share·순위가 전부 없다. 세 표시 지점 모두 해당 항목만 생략한다.
- 수치는 `RetrievalService.mergeRrfScored()`가 융합 부산물로 계산하며 **LLM·임베딩 추가 호출이 0회**다. 기존 `mergeRrf()` 오버로드는 이 메서드에 위임 후 메트릭을 버리므로 랭킹 동작은 완전히 동일하다(`RetrievalServiceRrfTest`가 두 경로의 문서 순서 일치를 검증).
- 메트릭은 `Document` 메타데이터가 아니라 `docKey` 기준 **사이드 맵**으로 나른다 — 검색 결과 문서는 답변 프롬프트와 (큐레이션·관리자 경로에서는) 벡터 스토어로 다시 흘러가므로, `MetaKey.SEARCH_TEXT`처럼 "영속 전 제거해야 하는 임시 키"를 하나 더 만들지 않기 위함이다. 태그 필터·리랭크가 문서 목록을 재구성해도 살아남는다는 이점도 있다.
- 전달: REST `ChatResponse.sources[]`와 SSE `sources` 이벤트는 토글과 무관하게 **항상** 필드를 싣는다(`similarity`/`retrieval_share`/`axis_ranks`/`answer_share`) — 토글은 렌더링만 막는다. 서버 렌더 경로(`message-assistant.html`)는 값을 `.source-metrics.d-none`으로 항상 그려두고 `window.isRetrievalMetricsEnabled()`가 `d-none`을 벗기며, 스트리밍 경로(`chat-stream.js`)는 애초에 켜졌을 때만 만든다.

#### 응답 참여도 (2단계) — `answerShare`

앞의 세 값과 달리 **검색 시점에는 존재할 수 없는 값**이다(답변이 끝나야 나온다). 그래서 SSE는 2단계로 전달한다:

```
sources 이벤트 (RETRIEVAL 직후) → 유사도 · 검색기여도 · 축별 순위
done 이벤트    (답변 완료 후)   → attribution {chunkId: 0.0~1.0} → 배지 사후 갱신
```

`chat-stream.js`의 `applyAttribution()`이 `data-chunk-id`로 배지를 찾아 `· 응답 31%`를 덧붙인다. 재시도가 있었으면 `sources`가 다시 와서 배지가 새로 그려지므로 항상 현재 DOM 기준으로 찾고, `data-has-attribution`으로 멱등성을 보장한다. 블로킹/REST 경로는 한 번에 다 나오므로 분기가 없다.

**계산은 `AnswerAttribution`**(Spring 의존 없는 순수 클래스, `ChunkReassembler` 선례)이 하며, `FinalizeService`가 그래프 끝에서 딱 한 번 호출한다 — ANSWER 노드는 재시도·PROGRESSIVE 업그레이드로 여러 번 돌 수 있어서, 버려질 답변에 대해 계산하면 낭비다. **추가 LLM·임베딩 호출 0회**(순수 CPU).

**알고리즘**: 답변을 문장 단위로 쪼개 각 문장을 가장 닮은 청크에 배정하고, 청크별 배정 글자수 비율을 몫으로 낸다.
- **문자 4-gram 매칭** — 한국어는 공백 토큰화가 조사/어미를 잘못 끊는다("포트를" vs "포트는"은 토큰이 다르다). 4-gram은 어간 위를 미끄러지므로 활용형이 달라도 잡힌다.
- **희소도 가중(`1/문서빈도`)** — 이게 없으면 같은 문서에서 온 청크들이 머리말·제품명·breadcrumb 같은 보일러플레이트만으로 서로 비슷해져, 몫이 "가장 긴 청크"로 쏠린다. 모든 청크에 있는 4-gram은 귀속 정보가 0이고, 한 청크에만 있는 4-gram이 실제로 출처를 식별한다.
- **매칭되지 않은 문장은 분모에서 빠진다** — 모델이 자기 말로 쓴 연결 문장·요약 문장을 억지로 가까운 청크에 밀어 넣지 않는다. 마크다운 헤딩 줄(`## 요약`)도 매 턴 동일한 골격이라 제외한다.

**인용 신호(`usedDocs`)**: 평가 LLM 호출(⑤)이 이미 답변과 모든 발췌를 함께 들고 있으므로, "실제로 근거로 쓴 `[Dn]` 번호"를 같은 호출에서 함께 받는다(**추가 왕복 0회**). 발췌 블록에 `[D1]`, `[D2]` … 번호가 붙는 이유가 이것이다. 이 값은 **후보를 좁히기만 하고 몫을 만들어내지는 않는다** — 모델이 인용한 문서라도 답변이 그 내용을 닮지 않았으면 몫은 0이다. 범위 밖 번호는 무시하고, 목록이 비면 전체 문서가 후보가 된다(`method`: `citation+lexical` / `lexical` / `none`).

> ⚠️ **이 값은 추정이지 측정이 아니다.** 진짜 인과적 기여도는 청크를 하나씩 빼고 답변을 다시 생성해야(leave-one-out) 알 수 있고, 그건 턴당 LLM 호출이 topK배라 오프라인 평가 하네스(OPERATOR_MANUAL §6.4) 영역이다. 또한 `responseMode=S`는 평가 호출 자체가 없어 인용 신호 없이 어휘 기반으로만 계산된다.

**팝오버 크기 (`app.css`, ≥768px 전용)**: Bootstrap 기본값(`max-width: 276px`, `font-size: 0.875rem`)은 미리보기가 세로로 길게 줄바꿈되어 가독성이 떨어졌다 — `max-width: 620px`(약 2배), `font-size: 0.8rem`으로 넓히고 살짝 줄여 같은 600자가 더 적은 줄로 읽기 좋게 표시된다. `@media (min-width: 768px)` 블록 안에 있어 모바일(<768px)은 Bootstrap 기본값 그대로 — 좁은 화면에서 팝오버를 더 넓히면 화면 밖으로 넘칠 여지가 있기 때문.

### 좋아요 피드백 (§10.10 · §10.11)

어시스턴트 버블 하단(피드백 컨트롤 영역, `.feedback-controls`)에 👍/👎 두 버튼만 있다.

```
👍  👎
```

> **§10.11 — 채팅에는 큐레이션 상태가 없다.** 예전에는 좋아요한 턴에 연필(✏) 아이콘과 `임베딩 실패` 배지가 함께 떴다.
> 등록·수정·철회가 전부 지식 제안 페이지로 옮겨가면서 둘 다 제거됐다 — 두 화면이 같은 것을 서로 다르게 말할 자리를
> 없앤 것이다. 채팅은 감상만 다룬다.

| 동작 | 트리거 | 서버 반영 |
|------|--------|----------|
| 좋아요 | 👍 클릭(재클릭 시 취소) | 먼저 `confirm.propose`("이 답변을 지식 제안으로 등록할까요?")를 묻는다 — **예**: `PATCH /ui/threads/{id}/turns/{turnId}/feedback` 로 좋아요를 기록하고 `/curated/submissions?fromThread=&fromTurn=` 로 이동(본문은 서버가 그 턴에서 읽어 폼을 채운다) / **아니오**: 아무것도 저장하지 않고 돌아간다(= 좋아요 취소). 좋아요만 남기고 제안은 안 하는 중간 상태를 만들지 않는 것이 이 화면의 계약이다 |
| 싫어요 | 👎 클릭 | 동일 엔드포인트 — 다음 대화 컨텍스트에서 해당 turn 제외(§6.8). **세 경로 모두에서 빠진다**: 원본 폴백(`getHistory()`의 SQL `feedback <> 'DISLIKE'`), 요약(`dedupeTurns()`), 그리고 요약 경로가 덧붙이는 `[Recent]` 원문 구간. 마지막 것은 `buildContext()`가 `getRecentTurns()`를 그대로 쓰다가 누락됐던 자리 — 그 SQL에는 feedback 조건이 없어서, 싫어요 답변이 요약에서만 빠지고 원문으로는 다시 들어갔다 |

**싫어요를 누르면 저장보다 먼저 삭제 여부를 묻는다.** `confirm.delete.turn`("이 질문과 답변을 대화에서 삭제할까요?") 확인 대화상자가 뜨고, '예'면 `DELETE /ui/threads/{threadId}/turns/{turnId}`를 호출한 뒤 질문·답변 버블 한 쌍을 DOM에서 걷어낸다 — **이 경로에서는 피드백 PATCH를 아예 보내지 않는다**(턴이 사라지므로 피드백을 남길 대상이 없다). '아니오'면 평소대로 `DISLIKE`를 저장한다. 즉 **삭제와 싫어요는 배타적인 두 선택지**다 — 지울 것인가, 화면에는 남기되 이후 맥락에서만 뺄 것인가.

- **묻는 시점은 `NONE → DISLIKE` 전이뿐이다.** 싫어요를 다시 눌러 해제하거나(`DISLIKE → NONE`) 좋아요를 누를 때는 묻지 않는다.
- **삭제가 실패하면 아무것도 저장하지 않고** 실패 토스트만 띄운다. 사용자가 고른 것은 삭제이지 싫어요가 아니므로 조용히 약한 쪽으로 바꿔 적용하지 않는다.
- 삭제 엔드포인트는 `curatedQaService.onTurnDeleted()`를 **좋아요 여부와 무관하게** 먼저 부른다 — 이것이 큐레이션 고아 행(턴이 사라진 뒤에도 검색에 계속 기여하는 행)을 막는 유일한 장치다. §10.11 이후 엔트리의 존재가 피드백 값과 무관해졌으므로 `LIKE`를 확인하고 들어가면 나중에 마음이 바뀐 저자의 엔트리를 전부 놓친다.
- 삭제 범위는 **그 턴 하나**다(대화 전체가 아니다 — 사이드바 휴지통의 `confirm.delete.thread`와 구분할 것). `conversation_turns` + `turn_source_ref` + `turn_image_ref`에서 그 `turn_id`만 지우며, 이는 `clearHistory()`가 스레드 단위로 지우는 것과 같은 테이블 집합이다.
- 그 턴을 재사용한 **다른 턴의 `reused_from_turn_id`는 일부러 그대로 둔다.** 그 컬럼을 읽는 모든 SQL이 LEFT JOIN + `"참조 원문 삭제됨"` 폴백이라 이미 사라진 원본을 견디게 되어 있다.
- DOM 제거는 피드백 컨트롤에서 `#chat-messages`의 **직계 자식**까지 거슬러 올라가 답변 행을 찾고 그 앞 형제를 질문 행으로 삼는다 — 서버 복원·스트리밍 두 경로가 모두 '질문 행 다음 답변 행'을 직계 자식으로 붙이기 때문에 이 규칙 하나로 양쪽이 처리된다. 제거 후에는 질문 내비게이션의 `MutationObserver`가 목록을 자동으로 갱신한다.

- **`S`(간단히) 모드 답변은 좋아요 버튼이 비활성으로 렌더된다**(`ResponseMode.S.allowsSubmission() = false`) — 사유가 툴팁에 붙는다. 이전에 눌린 `LIKE` 기록이 남아 있어도 강조하지 않는다: 그 좋아요는 아무것도 만든 적이 없으므로 기여 중인 것처럼 칠하는 것이 여기서 고치려는 거짓말이다. 싫어요는 모드와 무관하게 동작한다.
- 자기 제안의 수정·철회는 `/curated/submissions`에서 한다 — 목록의 각 항목에 수정·철회 버튼이 있고, 수정은 `/admin` 검토 오프캔버스와 같은 컴포넌트를 쓴다.
- 관리자용 전체 큐레이션 Q&A 관리(모든 사용자 대상)는 `/admin` 페이지에 별도로 있다 — [§3.4](#34-벡터-스토어-관리-admincontroller) 및 [ADMIN_MANUAL.md §5.2](../ADMIN_MANUAL.md#52-큐레이션-qa-관리-1010) 참고.
- 동작 원리(디바운스, 재임베딩, 문서 재인덱싱/대화 삭제와의 관계)는 [ADMIN_MANUAL.md §5.1](../ADMIN_MANUAL.md#51-큐레이션-qa-공유-지식-축-1010--1011) 참고.

**큐레이션 태그 스코프**: 좋아요로 연 제안 폼에는 **그 질문이 검색된 태그 스코프**(입력 바의 태그 칩 선택값)가 미리 채워지고, 승인 시 그 값이 `curated_qa.tags`로 들어간다 — 그 태그로 좁혀 얻은 답변이므로 이후 같은 스코프 검색에서 살아남아야 하기 때문(저자와 관리자가 등록 전에 고칠 수 있다). `RetrievalService.filterByTags()`가 벡터·키워드·큐레이션이 합쳐진 후보 풀 **전체**에 걸리므로, 태그 메타데이터가 없던 이전에는 사용자가 태그 칩을 하나라도 켜는 순간 좋아요한 답변이 전부 결과에서 빠졌다. 태그 없이(= `All` 칩) 물은 질문은 스코프가 비어 승계되고, **스코프를 알 수 없는 큐레이션 항목은 어느 스코프에도 속하지 않는 대신 모든 스코프를 통과**한다(문서 청크는 엄격 AND 그대로 — 태그 없는 문서는 여전히 탈락). 사용자 제안(§3.5-bis)의 태그도 같은 컬럼·같은 판정을 쓴다.

---

## 5. HTMX 인터랙션 흐름

```
[채팅 전송]  chat-stream.js가 form submit을 capture 단계에서 가로챔
              → fetch POST /ui/chat/stream (text/event-stream)
              → ReadableStream으로 SSE 이벤트 파싱
              → stage 이벤트: 단계 배지 교체 (classifier/retrieval/answer/critic/upgrade)
              → sources 이벤트: Bootstrap Popover 출처 배지 삽입
              → token 이벤트: 원문 누적 + 마크다운 실시간 렌더. 새로 들어온 블록만 그린다 — 끝난 블록은
                             한 번 그려 고정하고 쓰이는 중인 마지막 블록만 다시 그린다(열린 채 남을 수 있는
                             날 HTML 이 든 블록부터는 고정하지 않고 함께 다시 그린다). 묶어서 — 간격은 50ms 와
                             직전 렌더(어휘 분석+레이아웃) 시간의 4배 중 큰 값. 원문은 DOM 이 아니라 liveAnswers 에 있다
              → done 이벤트: 최종 렌더(전체를 한 번에 — finalAnswer 반영 + 코드 하이라이트) + 메타데이터 footer 표시
                             + htmx.trigger(body, "refreshThreadList")
              → error 이벤트: 오류 버블 교체
              hx-post="/ui/chat" 속성은 JS 비활성 시 fallback으로 유지
              → message-assistant fragment 반환
              → HX-Trigger: "refreshThreadList" (사이드바 자동 갱신)

[제목 수정]  대화 상단 헤더의 Edit(연필) 버튼(startTitleEdit) → 제목이 인라인 input 으로 바뀜 → 포커스 아웃/Enter
              → PATCH /ui/threads/{id}/title → fragments/thread-item (사이드바 항목 교체)

[대화 목록]  항목 클릭 → GET /chat/{threadId} → 전체 페이지 전환

[파일 업로드] Fetch API → POST /ui/documents/upload → 202 {taskId}
              → GET /ui/documents/progress/{taskId} SSE 구독
              → progress 이벤트로 파일별 상태 갱신(로드→구조화→이미지 분석→교정→청킹→키워드→저장,
                단계별 진행률 바 + "이미지 분석 중 (N/M)" 등 메시지) → done/error 이벤트 후 목록 자동 새로고침

[문서 삭제]  hx-delete → hx-swap="outerHTML swap:0.3s" (페이드아웃)
[LLM 카드]   hx-trigger="load, every 30s" → 30초마다 자동 갱신
[LLM orphan 삭제] 🗑 버튼(orphan 카드에만 노출) → hx-confirm 확인 → hx-delete="/admin/llm-usage/{provider}"
              → hx-target="#llm-cards-target" → 응답으로 받은 fragments/llm-usage-cards로 즉시 교체
              (카드만 즉시 반영; 차트·기간별 표는 별도 vanilla JS fetch라 다음 로드/새로고침에 반영)

[지식 제안 검토 카드] <details id="submission-card"> 첫 펼침 → hx-trigger="toggle once"
              → GET /admin/submissions (기본 status=pending) → #submission-body 삽입
[제안 검토/승인]  행 아이콘 → openSubmissionReview(id) → GET /admin/submissions/{id}/detail
              → 오프캔버스 렌더(원문/미리보기 탭 — 미리보기는 renderMarkdownWithImageMarkers()라
                본문 이미지가 실제 그림으로 보인다. 승인은 그 그림까지 검색에 넣는 허가다)
              → 임베딩 실행 시 버튼 잠금 + 스피너(이미지가 있으면 Vision 호출을 기다린다)
              → POST /admin/submissions/{id}/approve|reject → loadSubmissions()로 목록 재조회

[큐레이션 Q&A 카드] <details id="curated-qa-card"> — 제안 카드 아래, 페이지 최하단.
              첫 펼침(브라우저 native toggle 이벤트, this.open=true)
              → hx-trigger="toggle once" → GET /admin/curated
              → hx-target="#curated-qa-body" → fragments/admin-curated::panel 삽입
              (htmx 트리거는 최초 1회만 — 접었다 다시 펴도 재조회하지 않음, 새로고침 시 초기화)
[큐레이션 Q&A 페이지네이션] 이전/다음 버튼, 페이지당 건수 드롭다운 → loadCurated(offset, limit)
              (페이지 레벨 JS, htmx 아닌 plain fetch) → GET /admin/curated?offset=&limit=
              → #curated-qa-body.innerHTML 교체 (몇 번이든 재호출 가능, 위 최초-1회 제약과 무관)
[큐레이션 편집]   ✏ 버튼 → openCuratedEdit(id) → GET /admin/curated/{id}/detail
              → 넓은 화면이면 좌측 미리보기 + 우측 편집 컬럼(공용 isTwoColumnWidth() 기준),
                좁으면 단일 컬럼 + 원문/미리보기 탭
              → [본문으로 구체화] → POST /admin/curated/{id}/suggest-question
                → 200 이면 제안 상자(현재 취소선 + 제안) → [적용]이 입력란에 넣을 뿐,
                  저장은 아니다 / 204 면 "제안할 것이 없습니다"
              → 저장 → POST /admin/curated/{id} (question + answer + summary + keywords) → 백그라운드 재임베딩 1회
[큐레이션 삭제]   🗑 버튼 → deleteCuratedInline(id, btn) → DELETE /admin/curated/{id}
              → 성공 시 해당 <tr> 제거

[헤더 알림 배지]  setInterval 60초 → GET /curated/submissions/unread-count (전체 사용자)
              + GET /admin/submissions/pending-count (isAdmin 일 때만 엘리먼트가 존재 → 폴링도 그때만)
```

---

## 6. 세션 관리

| 데이터 | 저장 위치 | 생명주기 |
|--------|----------|---------|
| `threadId` (현재 선택) | HTTP 세션 (`HttpSession`) — **페이지 라우트만 만든다**(`ChatController` 의 `/`·`/chat/{id}`). `ThreadContextResolver` 는 `getSession(false)` 로 읽기만 하므로 REST 호출은 세션을 만들지 않는다(만들면 쿠키 없는 스크립트 호출 하나마다 12시간짜리 세션이 남는다) | 브라우저 세션 |
| 대화 이력 텍스트 | SQLite `conversation_turns` | 영속 |
| 대화 제목·버전·라우팅 모드·태그 | SQLite `thread_meta` | 영속 |
| turn별 응답 모드·검색 스코프 태그 | SQLite `conversation_turns` (`response_mode`, `selected_tags`) | 영속 — 좋아요 승격 시 재사용(§4) |
| turn별 이력 제외 여부(§6.31) | SQLite `conversation_turns.exclude_history` (V11) | 영속 — 질문 버블의 `이력 제외` 표시, 재사용이 복사 |
| 입력줄의 이력 제외 체크 | 페이지 상태(hidden `#form-exclude-history`) | 저장 안 함 — 페이지 로드·RAG↔Direct 토글에서 풀린다 |
| 선택 테마 (light/dark) | `localStorage` | 브라우저 영속 |

대화 제목은 첫 질문 직후 비동기(Virtual Thread)로 LLM 요약 생성 후 업데이트.

---

## 7. 에러 처리

| 상황 | 처리 방식 |
|------|----------|
| 채팅 API 오류 | `message-error.html` fragment (빨간 버블) |
| 파일 업로드 실패 | 파일 행 상태 ❌ + 오류 토스트 |
| 문서 삭제 실패 | `htmx:responseError` → 오류 토스트 |
| 문서 내보내기 실패 | `fetch` 응답이 실패(`!res.ok`)면 `ProblemDetail`(JSON)의 `detail`을 파싱해 오류 토스트로 표시(§3.2 문서 내보내기 다이얼로그 참고) — 저장 다이얼로그가 뜨지 않고 조용히 실패하는 대신 사유가 보임 |
| LOCAL_ONLY, LOCAL 미연결 | 빨간 버블 + `LlmOutageMessages` 가 고른 현지화 문구 — 차단 잔여가 있으면 "AI 서버가 일시적으로 응답하지 않습니다. N초 후 다시 시도해 주세요.", 같은 프로바이더가 연속 3회 실패하면 "AI 서버가 연속 N회 응답하지 않습니다. 서버(모델) 상태를 확인해 주세요.", 둘 다 아니면 `error.llm.exhausted`. 헤더 표시기는 그동안 `LLM: 차단 중 Ns` |
| 동시 사용자 급증으로 프로바이더 용량 초과 (§6.12, 429) | 빨간 버블 + "현재 요청이 몰려 있습니다. 잠시 후 다시 시도해 주세요." — 서킷브레이커 전면차단이 아니라 일시적 대기 상한 초과이므로 잠시 후 재시도하면 대개 성공 |
| 제안 등록 검증 실패 | 폼 POST → 플래시 리다이렉트로 페이지 상단 빨간 안내 + 입력 초안 복원(제목 200자 초과·태그 정책 위반·대기 20건 초과). 본문 길이는 애초에 제한이 없다 |
| 빈 질문 전송 | 클라이언트 validation, API 호출 차단 |
| 대용량 파일 | 업로드 전 200 MB 초과 감지 → 즉시 오류 표시 |

---

## 8. SSE 스트리밍

`POST /ui/chat/stream` → `SseEmitter(props.sseTimeoutMs())` → Virtual Thread에서 `StreamingAgentService.run()` 실행.

> **타임아웃은 두 겹이다**: `SseEmitter`에 들어가는 값은 활동 여부와 무관한 절대 상한
> `app.sse-timeout-seconds`(`SSE_TIMEOUT_SECONDS`, 기본 **7200초** — 폭주 생성에 대한 백스톱일 뿐)이고,
> 실제로 "멈춘 응답"을 끊는 건 `StreamingAgentService`가 직접 감시하는 무활동 타임아웃
> `app.sse-idle-timeout-seconds`(`SSE_IDLE_TIMEOUT_SECONDS`, 기본 **1800초**)다 — 노드 전환·토큰·
> sources 이벤트가 올 때마다 리셋되므로 느리지만 계속 생성 중인 로컬 LLM 응답은 잘리지 않는다.

```
stage(classifier) → stage(retrieval) → sources → stage(answer) → token × N
→ stage(critic) → [stage(answer) × retry] → done
```

### SSE 이벤트 스펙

| event | data | 설명 |
|-------|------|------|
| `stage` | `{"id":"retrieval","text":"관련 문서 검색 중..."}` | 노드 진입 시 배지 교체 |
| `sources` | `[{"label":"...","preview":"..."}]` JSON 배열 | RETRIEVAL 완료 후 출처 배지 삽입 |
| `images` | `["images/…"]` JSON 배열 | 검색된 청크의 그림 — 있을 때만 |
| `verifying` | `{}` | 답변이 끝나고 검증 호출이 도는 동안의 표시 |
| `token` | `{"text":"텍스트 조각"}` | ANSWER 스트리밍 토큰 — 원문 버퍼(`liveAnswers`)에 쌓이고 묶어서 마크다운으로 렌더된다. 다시 그리는 것은 새로 들어온 블록뿐(코드 하이라이트 제외) |
| `done` | 메타데이터 JSON (`usedProvider`, `inputTokens`, `elapsedMs`, `grounded`, `evalReason`, `generative`, `inventedSymbols` 등) | 최종 렌더(`finalAnswer` 가 있으면 그것으로 교체 + 코드 하이라이트) |
| `retry` | `{"reason":"answer\|critic","retryCount":1,"detail":"...","text":"..."}` | 검증 미통과 → 이전 답변을 미검증 블록으로 접고 재시도 안내. **`reason`이 다음에 무슨 일이 일어나는지를 가른다** — `answer`(근거 부족)는 재검색까지 하므로 `sources`가 다시 오지만, `critic`(근거 이탈)은 검색을 건너뛰고 답변만 다시 쓰므로 출처가 재발행되지 않는다(클라이언트는 이미 갖고 있다) |
| `error` | `{"message":"오류 설명"}` | 오류 버블로 교체 |

> **검증 배지는 '무엇을 검증했는가'로 갈린다**: 같은 통과라도 `N`의 `grounded`는 "답변이 문서에 근거하는가"를, `C`의 `apiGrounded`는 "문서 유래라고 제시한 이름이 실재하는가"를 물었다. 그래서 통과 배지가 `N`은 초록 **검증됨**, `C`는 파랑 **생성**이다 — 같은 초록을 붙이면 사용자가 뒤엣것을 앞엣것으로 읽는데, 창의 모드에서 가장 비싼 오해다. 판정은 클라이언트가 모드 문자열을 비교하는 게 아니라 서버가 `ResponseMode.generative()`로 계산해 `done`의 `generative` 필드로 내려준다. 평가가 지목한 발명된 이름(`inventedSymbols`)이 있으면 노랑 **문서 밖 이름 N** 배지와 펼친 목록이 함께 붙고, 이것은 **재시도를 걸지 않는 경고 전용 값**이라 통과한 답변에도 나타난다(`envNote`와 같은 규칙).
>
> **렌더러가 셋이라 규칙은 `model/VerificationSnapshot` 한 곳에 있다** — 방금 보낸 메시지를 그리는 no-JS HTMX 폴백(`fragments/message-assistant.html`), 새로고침 후의 대화 기록(`chat.html`의 자체 루프), 그리고 스트리밍(`chat-stream.js`). 서버 렌더러 둘은 그 레코드의 `verdictLabel()`/`verdictClass()`/`verdictTitle()`/`hasInventedSymbols()`를 그대로 읽고, JS는 SSE 이벤트가 템플릿을 거치지 않아 같은 규칙을 한 번 더 구현한다 — **바꾸면 양쪽을 함께 고쳐야 한다**(`SourceRef.staleBadge()`와 같은 구조). **자리도 셋이 같다**: 배지는 본문 위, 안내 줄(미통과 사유·발명된 이름·환경 값·축소 안내·검색어 재작성)은 본문 아래, 피드백+메타데이터(`.bubble-meta`)는 맨 아래 한 줄. 배지·안내 줄을 `.bubble-meta` 안에 넣지 말 것 — `.badge`(0.75em)·`.small`(0.875em)은 부모 기준이라 한 번 더 줄어, 예전 스트리밍 경로에서는 같은 답변이 새로고침 전후로 배지 8.6px↔12px, 안내 줄 10px↔14px 였다.
>
> **배지는 새로고침 후에도 남는다**: 같은 레코드가 `conversation_turns.verification`에 JSON으로 저장된다(컬럼은 Flyway V4, `retrieval_metrics` 선례). 예전에는 기록 루프가 검증 배지를 아예 그리지 않아 새로고침 한 번으로 배지가 사라졌는데, C의 "문서 밖 이름"은 안전 신호라 그렇게 둘 수 없다. 컬럼이 `NULL`이면 검증 기록이 없는 턴(이 컬럼 이전의 모든 턴 + meta/Direct·S)이고 배지를 띄우지 않는 예전 동작 그대로다.

> **검증 미통과 사유(`detail` / `evalReason`)**: `AnswerService.evaluate()`의 평가 LLM 호출이 `sufficient`/`grounded`와 함께 `reason`(한 문장)을 돌려주고, 그 값이 `AgentState.evalReason` → `GraphListener.onRetry(reason, retryCount, detail)` → `retry` 이벤트의 `detail`, 그리고 최종 `done` 이벤트의 `evalReason`으로 흐른다. 두 게이트가 모두 통과하면 `null`이라 UI가 알아서 생략한다. 표시 지점은 세 곳 — 재시도 안내 줄 아래("사유: …"), 접힌 미검증 블록의 요약줄, 그리고 재시도를 다 쓰고도 통과하지 못한 최종 답변(본문 위 **미검증** 배지의 `title` + 본문 아래 경고 한 줄). **툴팁만으로 끝내지 않는 이유**는 모바일에서 hover가 없기 때문이다. 블로킹/REST 경로도 같은 값을 `ChatResponse.grounded`/`eval_reason`으로 내보내고 `fragments/message-assistant.html`이 동일하게 렌더한다.

> **이미지 분석 진행 표시도 `stage` 이벤트를 재사용한다**: RETRIEVAL 중 쿼리 시점 Lazy Vision이 실행되면
> `{"id":"image_analysis","text":"이미지 분석 중 (2/5)"}`가 여러 번 발행된다 — 새 이벤트 타입을 만들지 않고
> 기존 `onStage()` 핸들러가 그대로 텍스트만 갱신하도록 재사용했다(단, `id`가 `"retrieval"`이 아니므로
> `onStage()`의 출처/이미지 패널 초기화 분기는 타지 않는다). 이 단계에서만 `chat-stream.js`가 배지 옆에
> **건너뛰기** 버튼(`#stream-skip-images-{bubbleId}`)을 노출하며, 클릭 시 `POST /ui/chat/stream/skip-images`를
> 호출한다(§3.1). 이미지 분석이 끝나거나 다음 단계(`answer` 등)로 넘어가면 버튼은 자동으로 다시 숨겨진다.

### 컴포넌트

| 파일 | 역할 |
|------|------|
| `service/StreamingAgentService.java` | SSE 파이프라인 오케스트레이터; `AgentGraph.runStreaming()` 호출; 턴 시작/종료에 `ChatImageAnalysisSkipRegistry.begin()`/`end()` |
| `service/GraphListener.java` | 노드/토큰/출처 이벤트 hook 인터페이스 (`NOOP` 상수로 동기 경로 오버헤드 0); `onImageAnalysisProgress(done, total)` — 쿼리 시점 Lazy Vision 진행 |
| `agent/AgentGraph.java` | `runStreaming(state, listener)` 메서드 — `AnswerService.executeStreaming()` 호출 |
| `service/RetrievalService.java` | `execute(state, listener)` — `LazyVisionService.describeIfNeeded()`에 진행 콜백 + 건너뛰기 신호(`BooleanSupplier`) 전달; 이미 설명이 임베드된 이미지는 애초에 제외(`hasEmbeddedDescription()` — 줄바꿈 형태와 **표 셀의 `<br>` 형태를 모두** 인식한다. 표 안에서는 개행이 행을 깨뜨려 두 주입 지점(`MarkdownCorrectionService`·`CuratedImageStore`)이 `<br>`를 쓰기 때문이며, 이걸 놓치면 표에 들어간 이미지는 매 턴 캐시 미스로 잡혀 같은 설명이 한 번 더 덧붙는다) |
| `service/LazyVisionService.java` | 쿼리 시점 이미지 설명 캐시 조회 + 미스만 Vision 호출; `describeIfNeeded(paths, onProgress, skipRequested)` — 건너뛰기 시 대기만 중단, 이미 제출된 백그라운드 작업은 계속 진행돼 캐시에 저장됨 |
| `service/ChatImageAnalysisSkipRegistry.java` | 서버가 SSE 턴마다 발급한 토큰의 건너뛰기 플래그 — 이미지 분석 단계에서만 토큰을 화면에 전달하며, `/ui/chat/stream/skip-images`는 같은 사용자의 활성 턴만 변경한다. `RetrievalService`가 폴링한다 |
| `service/AnswerService.java` | `executeStreaming(state, listener)` — `AnswerStreamer` 가 연 스트림을 읽어 `listener.onToken()` |
| `static/js/chat-stream.js` | 클라이언트 SSE 파서; form submit capture, 버블 DOM 생성, 이벤트별 핸들러; 이미지 분석 건너뛰기 버튼 |

### PROGRESSIVE / 재시도 처리

- **PROGRESSIVE 업그레이드**: `listener.onUpgrade(provider)` → `stage(id=upgrade)` 이벤트, 콘텐츠 div 초기화 후 premium 답변 재채움
- **재시도**: ANSWER 노드 2회 이상 진입 → 콘텐츠 div 초기화 → 새 답변으로 채움

---

## 9. 모바일 / PWA / 접근성

### 9.1 반응형 레이아웃

| 영역 | 구현 |
|------|------|
| 사이드바 | `chat.html` 사이드바에 `offcanvas-md offcanvas-start` — **≥md**: 고정 컬럼(280px), **<md**: 햄버거(`#threadDrawer`)로 여는 슬라이드 드로어. 드로어 헤더 닫기 버튼은 `d-md-none` |
| 입력창 고정 | 외곽 `.chat-shell`(`height: calc(100dvh - 56px)`) + `#chat-messages`를 `flex:1 1 auto; min-height:0; overflow-y:auto`로 두어 메시지만 스크롤되고 입력창은 하단 고정 |
| 테이블 넘침 | `documents.html` 두 테이블을 `.table-responsive`로 래핑(가로 페이지 스크롤 제거) |
| 차트 넘침 | `llm-usage.html` 차트를 `height:280px` 컨테이너 + Chart.js `maintainAspectRatio:false` |
| iOS 자동 확대 | `@media (max-width:767.98px)`에서 모든 폼 컨트롤 `font-size:16px` |
| 출처 미리보기 팝오버 | `@media (min-width:768px)`에서 팝오버 폭 확대(`max-width:620px`, `<768px`는 기본값 유지) — 배경·수치는 [§4 출처 Hover 미리보기](#출처-hover-미리보기) 참고 |

> ⚠️ Bootstrap `.offcanvas-md`는 ≥md에서 `background-color:transparent!important`를 강제한다. 데스크톱 사이드바 배경은 `app.css`에서 `.sidebar.offcanvas-md { background-color: var(--bg-elevated) !important }`로 복구(라이트/다크 변수 일치).

### 9.2 PWA

| 파일 | 역할 |
|------|------|
| `static/manifest.webmanifest` | 앱 이름·아이콘·`display:standalone`·theme/background color. `WebConfig`에서 `.webmanifest` → `application/manifest+json` MIME 매핑 |
| `static/sw.js` | **NETWORK-FIRST**. GET 내비게이션만 가로채 네트워크 실패 시 `offline.html` 제공. RAG 답변·HTMX 프래그먼트·SSE·인증 응답은 **캐시하지 않음**(프라이버시/쿠키 안전). 폼 POST(로그인 등)는 미가로챔 |
| `static/offline.html` | 자체 완결 오프라인 fallback(다크모드 대응, 다시시도 버튼) |
| `static/icons/icon.svg` | 앱 아이콘 (SVG `any maskable`) |

- `base.html` `<head>`에 manifest/theme-color/apple-touch-icon meta, 본문 하단에 SW 등록 + iOS Safari "홈 화면에 추가" 1회 힌트 토스트(`localStorage` 플래그).
- `SecurityConfig` permitAll에 `/manifest.webmanifest`, `/sw.js`, `/offline.html`, `/icons/**` 추가(auth 모드).

### 9.3 접근성

- 아이콘 전용 버튼(햄버거·드로어 닫기·전송·테마·로그아웃·navbar 토글)에 i18n `aria-label`(`th:attr="aria-label=#{...}"`).
- 모바일 `pointer:coarse`에서 아이콘 버튼 최소 44×44px 터치 영역.
- `:focus-visible` 키보드 포커스 인디케이터, `prefers-color-scheme` 자동 감지(기존 유지).
- 채팅 접근성 확인: 한국어·영어에서 질문 입력의 이름이 입력 중에도 유지되고, 키보드로 전송·중단할 수 있는지 확인한다. NVDA 또는 VoiceOver로 단계 변경·중단·오류가 안내되고 답변 토큰마다 본문을 반복해서 읽지 않는지 확인한다.
- 채팅 글자 크기를 사용자가 고른다(§9.4).

### 9.4 채팅 글자 크기 (최소·작게·보통·크게)

`/settings` 맨 위 **화면 표시** 카드에서 고른다. 카드는 좌우 2단(`row` › `col-md-5` 설정 / `col-md-7` 미리보기, `< md`(768px) 에서는 쌓임)이고 왼쪽에 **언어(KO/EN)** 와 글자 크기가 있다 — 언어 링크(`?lang=`)는 예전에 `layout/base.html` 헤더에 있었고, 쿠키(`lang`, `CookieLocaleResolver`)에 남아 역시 브라우저별이다. 고르는 즉시 적용되고 **이 브라우저의 `localStorage.chatFontSize` 에만** 저장된다(서버 설정이 아니다 — 누구나 바꿀 수 있고, 기기마다 따로다). 카드에는 같은 클래스로 그린 미리보기 말풍선이 있어 설정 화면에서도 차이가 보인다.

| 단계 | 기준 | 메타 단계 (0.75em) | 미세 단계 (0.625em) | 출처 미리보기 팝오버 본문 (데스크톱) |
|---|---|---|---|---|
| 최소 | 12px | 9px | 8.5px (하한, 원래 7.5) | 8.5px (하한, 원래 8.4) |
| 작게 | 14px | 10.5px | 8.75px | 9.8px |
| **보통** (기본) | 16px | 12px | 10px | 11.2px |
| 크게 | 18px | 13.5px | 11.25px | 12.6px |

- **적용 범위**: 메시지 목록(질문·답변 말풍선 전부), 출처 미리보기 팝오버, 원문 보기 모달. 말풍선 안은 전부 기준에 대한 em 이라 함께 움직인다 — 본문 1, 제목 1.3125→1, 안내 줄·인라인 코드 0.875, 코드 블록 0.85, 표 0.9, **메타 단계 0.75**(메타데이터 줄·배지·출처 수치·질문 시각·👍👎·고추론 배지·건너뛰기), **미세 단계 0.625**(미사용·변경 배지). 팝오버는 기준의 0.8배(좁은 화면 0.875배)이고 그 안의 코드 블록·표는 본문과 같은 크기다.
- **작은 글자 하한 8.5px** — 실제로 닿는 것은 최소 단계의 미세 배지와 팝오버 글자뿐이다.
- **따르지 않는 것**: 입력창(모바일에서 16px 미만이면 iOS 가 화면을 확대하므로 고정 — 최소에서는 입력 글자가 메시지보다 크다), 태그 칩·질문 추천, 질문 내비게이션, 사이드바·상단 바, 관리 화면.
- **동작**: `base.html` `<head>` 가 테마와 같은 자리에서 `<html data-chat-font>` 를 걸어 첫 렌더부터 적용한다(보통은 속성 없음). 이미 열려 있는 다른 탭도 `storage` 이벤트로 새로고침 없이 따라온다. 크기는 `app.css` '채팅 글자 크기' 섹션 한 곳에만 있다 — 채팅 렌더러에 인라인 `font-size` 를 쓰면 `ChatFontSizeConventionTest` 가 실패한다. 배경과 함정은 [PITFALLS § 채팅 글자 크기](../PITFALLS.md#채팅-글자-크기-최소작게보통크게).
