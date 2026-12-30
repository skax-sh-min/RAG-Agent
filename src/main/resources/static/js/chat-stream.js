/**
 * chat-stream.js — SSE streaming client for /ui/chat/stream
 *
 * Intercepts the chat form submit, replaces the HTMX flow with a
 * fetch POST that reads a Server-Sent Events response.
 * The existing hx-post="/ui/chat" attribute is kept for the non-JS fallback
 * and for server-rendering previous turns.
 */
(function () {
    'use strict';

    // ── Active stream cancellation — only one stream can be in flight at a time
    // (the send button is repurposed as a stop button while streaming) ──────
    let currentAbort = null;

    // ── Auto-scroll anchoring ────────────────────────────────────────────────
    // While an answer streams we only stick to the bottom if the user is already
    // there. If they scroll up (e.g. to re-read earlier content), auto-scroll is
    // suppressed and a "jump to latest" button appears until they return.
    let stickToBottom = true;
    const NEAR_BOTTOM_PX = 80;

    // ── Live markdown ────────────────────────────────────────────────────────
    // 답변은 스트리밍 중에도 마크다운으로 렌더된다(renderLive). 그래서 답변 칸의 DOM 은 더 이상 원문을 들고
    // 있지 않다 — 원문은 여기(bubbleId → { raw, timer, delay })에 쌓이고, 재시도·재분석·완료·중단은 전부
    // 여기서 원문을 읽는다. 예전처럼 contentEl.textContent 를 읽으면 렌더된 화면의 글자(표 칸·목록 기호가
    // 사라진 것)가 나온다.
    // 다시 그리는 것은 새로 들어온 블록뿐이다(renderNewBlocks) — 이미 끝난 문단·표·코드 블록은 한 번 그린 DOM
    // 을 그대로 둔다. 매번 전체를 다시 그리던 때는 표·코드 블록이 촘촘한 2만 자 답변에서 렌더 한 번이 100ms 를
    // 넘었다(살균과 레이아웃이 답변 전체에 걸렸다). 남는 비용은 브라우저의 레이아웃이다 — 끝에 블록 하나만
    // 붙여도 답변 전체를 다시 배치해서 표·코드 블록이 촘촘한 2만 자면 30~40ms 가 든다(contain: layout 으로
    // 감싸도, 컨테이너 쿼리·flex 를 빼도 줄지 않았다). 렌더는 토큰마다가 아니라 묶어서 하고, 간격은 50ms 와 직전
    // 렌더(어휘 분석+레이아웃) 시간의 4배 중 큰 값이다(렌더가 CPU 의 1/5 를 넘지 않게).
    const LIVE_RENDER_MIN_DELAY_MS = 50;
    const liveAnswers = new Map();

    // ── 답변 뒤 보강(다듬은 질문 · 추가 질문) ────────────────────────────────
    // 답변이 끝나면 서버가 백그라운드에서 LLM 을 한 번 더 불러 질문을 다듬고 이어서 물어볼 질문을 만든다
    // (PostAnswerService). 추가 질문은 답변 직후 기다렸다 받아 가장 최근 답변 아래에만 붙이고, 다음 질문을
    // 보내면 지운다(서버는 대화마다 마지막 답변의 것만 저장한다). 결과가 없으면 엔드포인트는 204 다(대상이 아니었거나 꺼져 있다).
    // 대기 상한은 서버의 PostAnswerService.MAX_EXTRAS_WAIT(25초) 안쪽이다.
    const EXTRAS_WAIT_MS = 20000;
    let extrasAbort = null;

    // ── Stage label map ──────────────────────────────────────────────────────
    const STAGE_LABELS = {
        classifier: '질문 분류 중...',
        retrieval:  '관련 문서 검색 중...',
        tool:       '도구로 조회 중...',   // §6.33 3단계 — TOOL 노드(카탈로그 조회·관련 문서 찾기)
        answer:     '답변 생각 중...',
        thinking:   '모델이 생각하는 중...',   // §6.29 — 모델의 생각 델타가 오는 동안(서버가 경과 초를 붙여 보낸다)
        critic:     '답변 검증 중...',
        upgrade:    '고추론 재분석 중...',
    };

    // ── Utility ──────────────────────────────────────────────────────────────

    function escHtml(s) {
        return String(s)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;')
            .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
    }

    /* 지금 보내는 메시지라 사실상 늘 시:분만 나오지만, 표기 규칙은 복원된 turn 과 한 곳
       (base.html 의 formatBubbleTime)에서 나와야 같은 대화의 버블이 서로 다른 형식을 달지 않는다. */
    function nowTimeStr() {
        return formatBubbleTime(new Date());
    }

    function stripImagePreviewFromSourceMarkdown(raw) {
        if (!raw) return '';
        return String(raw)
            .replace(/!\[[^\]]*\]\([^)]*\)/g, '')
            .replace(/<img\b[^>]*>/gi, '')
            .replace(/\[이미지(?:\(변환불가\))?:[^\]]*\]/g, '');
    }

    function renderSourcePreviewHtml(raw) {
        const text = stripImagePreviewFromSourceMarkdown(raw);
        if (!text.trim()) return '<span class="text-muted small">미리보기 없음</span>';
        // 살균기가 없으면 마크다운 렌더를 아예 포기하고 평문으로 떨어진다 — 예전에는
        // DOMPurify 가 없을 때 marked 의 출력을 그대로 innerHTML 에 넣었는데, 여기 들어오는
        // 본문은 업로드된 문서와 LLM 출력(신뢰 경계 밖)이고 CSP 가 'unsafe-inline' 이라
        // 마지막 방어선이 DOMPurify 하나다. marked 미로드는 이미 이렇게 처리하고 있었으니,
        // 두 라이브러리를 같은 게이트에 두는 것이 원래의 대칭이다.
        if (typeof marked === 'undefined' || typeof DOMPurify === 'undefined') {
            return `<div class="md-content small">${escHtml(text)}</div>`;
        }
        const sanitized = DOMPurify.sanitize(marked.parse(text));
        const wrap = document.createElement('div');
        wrap.innerHTML = sanitized;
        wrap.querySelectorAll('img').forEach(img => img.remove());
        return `<div class="md-content small">${wrap.innerHTML}</div>`;
    }

    let idSeq = 0;

    /**
     * Unique-within-this-page id for a streaming bubble's DOM element.
     *
     * Deliberately does NOT use crypto.randomUUID(): that API only exists in a secure context
     * (HTTPS or localhost). Served over plain HTTP from a LAN address — e.g. a colleague opening
     * http://10.x.x.x:8080 while the host itself works fine on localhost — it is undefined, and
     * this threw on the first line of submitStream(), before the user's own bubble was appended.
     * The rejection was never awaited or caught, so the send silently did nothing: no bubble, no
     * request, no server log. This id only has to be unique within one page, so a counter plus a
     * random suffix is sufficient and works everywhere.
     */
    function genId() {
        return 'b' + (idSeq++).toString(36) + Math.random().toString(36).slice(2, 10);
    }

    function isNearBottom(el) {
        return el.scrollHeight - el.scrollTop - el.clientHeight <= NEAR_BOTTOM_PX;
    }

    /**
     * Scrolls the message list to the bottom, but only while "stuck" — i.e. the user
     * hasn't scrolled up. Pass force=true (e.g. when the user sends a new message or
     * clicks the jump button) to re-anchor and jump regardless.
     */
    function scrollToBottom(force) {
        const el = document.getElementById('chat-messages');
        if (!el) return;
        if (force === true) stickToBottom = true;
        if (stickToBottom) el.scrollTo({ top: el.scrollHeight, behavior: 'instant' });
        updateScrollButton();
    }

    function updateScrollButton() {
        const btn = document.getElementById('scroll-to-bottom-btn');
        if (btn) btn.classList.toggle('d-none', stickToBottom);
    }

    /** Toggles the send button between "send" and "stop" while a stream is active. */
    function setStreamingUiState(active) {
        const sendBtn = document.getElementById('send-btn');
        if (!sendBtn) return;
        sendBtn.classList.toggle('btn-primary', !active);
        sendBtn.classList.toggle('btn-danger', active);
        sendBtn.innerHTML = active ? '<i class="bi bi-stop-fill"></i>' : '<i class="bi bi-send-fill"></i>';
        sendBtn.setAttribute('aria-label', active
            ? (sendBtn.dataset.stopLabel || 'Stop')
            : (sendBtn.dataset.sendLabel || 'Send'));
    }

    // ── DOM builders ─────────────────────────────────────────────────────────

    function appendUserBubble(question, responseMode, directMode, bubbleId, excludeHistory) {
        const timeStr = nowTimeStr();
        const wrap = document.createElement('div');
        // .user-turn + data-question: chat.html's question navigation (the floating
        // current-question bubble and the all-questions list) reads only this marker.
        // The server-rendered turns in chat.html carry the same one — fix one path
        // without the other and freshly sent questions drop out of the list.
        wrap.className = 'd-flex justify-content-end mb-3 align-items-end user-turn';
        wrap.dataset.question = question;
        // The turn id does not exist yet (the turn is saved when the stream ends); onDone()
        // finds this bubble by id and stamps data-turn-id then — the key chat.html's question
        // suggestions use to jump to an earlier question in this conversation.
        if (bubbleId) wrap.id = `user-turn-${bubbleId}`;
        // 질문 앞의 [RN]/[DS] 표기(앞이 검색 축, 뒤가 답변의 성격). data-question 에는 넣지 않는다 —
        // 그 값은 질문 '원본'이고, 질문 내비게이션이 표기를 붙이는 일은 data-response-mode 를 보고
        // 스스로 한다. 규칙은 base.html 의 bubbleModeLabel() 하나뿐이다.
        const mode = bubbleModeLabel(responseMode, directMode);
        wrap.dataset.responseMode = mode;
        wrap.innerHTML =
            `<div class="me-1">` +
            `<div class="bubble-user p-3">` +
                `<div><span class="bubble-user-mode">[${escHtml(mode)}] </span>${bubbleHistoryMark(excludeHistory)}${escHtml(question)}</div>` +
                `<small class="text-white bubble-user-time">🕐 ${escHtml(timeStr)}</small>` +
            `</div>` +
            `</div>`;
        document.getElementById('chat-messages').appendChild(wrap);
    }

    function appendStreamingBubble(bubbleId) {
        const wrap = document.createElement('div');
        wrap.id = `bubble-${bubbleId}`;
        wrap.className = 'd-flex align-items-end mb-3';
        // 배지(본문 위) → 본문 → 안내 줄 → 이미지 → 출처 → 피드백+메타데이터 — 서버 렌더러 둘(chat.html 기록
        // 루프 · fragments/message-assistant.html)과 같은 순서다. 배지·안내 줄은 done 에서야 채워진다.
        wrap.innerHTML = `
            <div class="bubble-assistant p-3 flex-grow-1">
                <div id="stream-stage-${bubbleId}" class="stream-stage small text-muted mb-1">
                    <span class="spinner-border spinner-border-sm me-1" aria-hidden="true"></span>
                    <span id="stream-stage-text-${bubbleId}" role="status">질문 분석 중...</span>
                    <button type="button" id="stream-skip-images-${bubbleId}"
                            class="btn btn-sm btn-link p-0 ms-2 d-none stream-skip-btn">건너뛰기</button>
                </div>
                <div id="stream-badges-${bubbleId}"></div>
                <div id="stream-content-${bubbleId}" class="md-content stream-content"><span class="stream-caret"></span></div>
                <div id="stream-notices-${bubbleId}"></div>
                <div id="stream-images-${bubbleId}"></div>
                <div id="stream-sources-${bubbleId}"></div>
                <div id="stream-meta-${bubbleId}" class="mt-2 d-flex align-items-center flex-wrap gap-2"></div>
            </div>`;
        document.getElementById('chat-messages').appendChild(wrap);

        const skipBtn = document.getElementById(`stream-skip-images-${bubbleId}`);
        if (skipBtn) skipBtn.addEventListener('click', () => skipImageAnalysis(bubbleId));
    }

    /**
     * "건너뛰기" click during the "이미지 분석 중 (N/M)" stage — tells the server (still running
     * this same turn) to stop waiting on the remaining Lazy Vision calls, not to abort the turn
     * (that's the separate 중지/stop button — see setStreamingUiState). Fire-and-forget: the next
     * stage event (however the server proceeds) is what actually updates the badge, this call
     * just disables the button so a slow double-click can't double-fire it.
     */
    async function skipImageAnalysis(bubbleId) {
        const skipBtn = document.getElementById(`stream-skip-images-${bubbleId}`);
        const skipToken = skipBtn?.dataset.skipToken;
        if (!skipToken) return;
        skipBtn.disabled = true;
        try {
            const response = await fetch('/ui/chat/stream/skip-images', {
                method: 'POST',
                headers: typeof getCsrfHeaders === 'function' ? getCsrfHeaders() : {},
                body: new URLSearchParams({ skipToken }),
            });
            if (response.status !== 204) throw new Error('Skip request failed');
        } catch (e) {
            skipBtn.disabled = false;
            showToast(I18N.requestFailed, 'danger');
        }
    }

    // ── SSE event handlers ────────────────────────────────────────────────────

    function onStage(bubbleId, data) {
        const el = document.getElementById(`stream-stage-text-${bubbleId}`);
        if (el) el.textContent = data.text || STAGE_LABELS[data.id] || data.id;
        // "건너뛰기" only makes sense while the server is actually waiting on image analysis —
        // every other stage (including the very next one once analysis finishes or is skipped)
        // hides it again, so it can never linger on an unrelated stage badge.
        const skipBtn = document.getElementById(`stream-skip-images-${bubbleId}`);
        if (skipBtn) {
            skipBtn.dataset.skipToken = data.skipToken || '';
            skipBtn.classList.toggle('d-none', data.id !== 'image_analysis' || !data.skipToken);
        }
        // PROGRESSIVE upgrade: clear accumulated content so premium answer re-fills
        if (data.id === 'upgrade') resetLiveText(bubbleId);
        // RETRIEVAL (re)entry: clear the prior search's images/sources first. A retry that
        // finds no images doesn't send an "images" event at all (see onImages), so without
        // this the previous search's now-unrelated thumbnails/badges would linger.
        if (data.id === 'retrieval') {
            const imagesEl = document.getElementById(`stream-images-${bubbleId}`);
            if (imagesEl) imagesEl.innerHTML = '';
            const sourcesEl = document.getElementById(`stream-sources-${bubbleId}`);
            if (sourcesEl) sourcesEl.innerHTML = '';
        }
        // NOTE: on a verification-failure retry the live content is preserved (not cleared) by
        // onRetry(), which moves it into a collapsed "미검증" block before the fresh attempt
        // re-streams — so no answer-stage clearing here.
    }

    /**
     * A verification-failure retry (answer insufficient / critic ungrounded). Preserve the
     * just-streamed unverified answer as a collapsed, 미검증-marked block, leave a retry notice,
     * then clear the live area so the next (wider-scope) attempt streams fresh. The preserved
     * block is transient — onDone()/onAborted() remove it once a final answer arrives.
     */
    function onRetry(bubbleId, data) {
        const contentEl = document.getElementById(`stream-content-${bubbleId}`);
        if (!contentEl) return;
        const rawText = liveText(bubbleId);

        // Superseded-answers container, kept above the live content.
        let container = document.getElementById(`stream-superseded-${bubbleId}`);
        if (!container) {
            container = document.createElement('div');
            container.id = `stream-superseded-${bubbleId}`;
            contentEl.parentNode.insertBefore(container, contentEl);
        }
        // 한 글자도 스트리밍되지 않은 시도라도 블록은 남긴다 — 예전에는 여기서 조용히
        // 건너뛰어 "재시도 안내만 있고 접힌 답변은 없는" 화면이 됐고, 그게 정상 동작인지
        // 모델이 빈 응답을 낸 것인지 화면만으로는 구분할 수 없었다. 항상 재시도 횟수만큼
        // 블록이 쌓이게 두고, 빈 시도는 그렇다고 표시한다.
        const emptyAttempt = !rawText.trim();
        const details = document.createElement('details');
        details.className = 'superseded-answer border rounded mb-2';
        const summary = document.createElement('summary');
        summary.className = 'small text-muted p-2';
        // 사유가 있으면 접힌 상태에서도 보이게 요약줄에 붙인다 — 펼쳐야만 알 수 있으면
        // "왜 실패했는지"를 확인할 수 있게 한 목적이 반쯤 사라진다.
        summary.innerHTML =
            `<span class="badge bg-warning text-dark me-1">미검증</span>` +
            `<span aria-label="싫어요">👎</span> ` +
            (emptyAttempt
                ? `검증 미통과 — 이전 시도는 빈 응답이었습니다`
                : `검증 미통과 — 이전 답변 펼쳐보기`) +
            (data.detail ? `<div class="text-warning mt-1">사유: ${escHtml(data.detail)}</div>` : '');
        const body = document.createElement('div');
        body.className = 'md-content p-2 pt-0';
        renderMarkdown(body, emptyAttempt ? '(모델이 이 시도에서 아무 내용도 생성하지 않았습니다.)' : rawText, true);
        details.appendChild(summary);
        details.appendChild(body);
        container.appendChild(details);

        // Persistent retry notice (removed on done/abort).
        let notice = document.getElementById(`stream-retry-notice-${bubbleId}`);
        if (!notice) {
            notice = document.createElement('div');
            notice.id = `stream-retry-notice-${bubbleId}`;
            notice.className = 'retry-notice small text-warning mb-2 d-flex align-items-center gap-1';
            contentEl.parentNode.insertBefore(notice, contentEl);
        }
        // 아이콘+본문은 한 줄, 사유는 그 아래 줄 → flex 방향을 바꿔야 줄바꿈이 먹는다.
        notice.className = 'retry-notice small text-warning mb-2 d-flex flex-column';
        notice.innerHTML =
            `<div class="d-flex align-items-center gap-1">` +
                `<i class="bi bi-arrow-repeat"></i>` +
                `<span>${escHtml(data.text || '검증 미통과 — 검색 범위를 넓혀 재시도 중...')}</span>` +
            `</div>` +
            // 사유는 안내 바로 아래 줄에 둔다. 접힘 블록 요약에도 같은 값이 들어가지만,
            // 블록은 '이전 시도'의 것이고 이 줄은 '지금 왜 다시 도는지'라 성격이 다르다.
            // (ca68b6a에서 무관한 리팩토링에 휩쓸려 이 줄이 사라졌던 회귀를 복구)
            (data.detail ? `<div class="ms-4">사유: ${escHtml(data.detail)}</div>` : '');

        // Clear the live area for the fresh attempt (this also drops the "verifying" indicator).
        resetLiveText(bubbleId);
        scrollToBottom();
    }

    /** Removes the transient retry UI (superseded answers + notice) once a final state is reached. */
    function clearRetryArtifacts(bubbleId) {
        document.getElementById(`stream-superseded-${bubbleId}`)?.remove();
        document.getElementById(`stream-retry-notice-${bubbleId}`)?.remove();
    }

    function onImages(bubbleId, imageRefs) {
        const container = document.getElementById(`stream-images-${bubbleId}`);
        if (!container || !imageRefs || imageRefs.length === 0) return;
        const thumbs = imageRefs.map(ref => {
            const url = escHtml('/api/v1/' + encodeURI(ref));
            return `<a href="#" class="chat-image-thumb" data-image-ref="${escHtml(ref)}" data-turn-id="" data-bubble-id="${bubbleId}">
                <img src="${url}" alt="참조 이미지" loading="lazy"
                     style="max-height:120px; max-width:180px; object-fit:contain; border:1px solid var(--border-default, #dee2e6); border-radius:4px;" />
            </a>`;
        }).join('');
        container.innerHTML = `<div class="mt-2 d-flex flex-wrap gap-2">${thumbs}</div>`;
    }

    /* 검색 진단 수치 — 채팅에는 "근거 품질" 한 칸 + 응답 참여도만 싣는다.
       검색기여(retrieval_share)는 순위 기반 RRF라 값이 평평해 한 턴 안에서 변별력이 거의
       없다(1위 13% vs 8위 12%). 여러 턴의 경향으로 읽어야 의미가 생기므로 /admin 진단
       패널에만 남기고 여기서는 뺀다 — 페이로드에는 그대로 실려 있다.

       유사도와 축별 순위는 비는 조건이 서로 배타적이라 한 칸을 폴백 체인으로 채운다:
         · 순수 BM25 히트  → 키워드 축 문서는 SQL 행이라 거리값이 없다(유사도 null)
         · 확장 실패 폴백  → RRF를 건너뛰어 축 순위가 없다(유사도는 살아 있음)
       그래서 둘 다 비는 경우는 실질적으로 없고, 축 표기로 대체됐다는 사실 자체가
       "의미가 아니라 단어로 걸린 청크"라는 신호가 된다. */
    function renderSourceMetrics(s) {
        const quality = typeof s.similarity === 'number'
            ? `유사도 ${s.similarity.toFixed(2)}`
            : (s.axis_ranks ? escHtml(s.axis_ranks) : '');
        if (!quality) return '';
        return `<span class="source-metrics text-muted">${quality}</span>`;
    }

    /* 출처 표시 순서 비교 — 1순위 응답 참여도, 2순위 유사도, 둘 다 내림차순이며 값이 없는
       쪽이 뒤로 간다. 서버의 SourceRef.DISPLAY_ORDER와 같은 규칙이다: 블로킹/기록 조회는
       서버가 이미 정렬해 내려주지만, 스트리밍은 출처가 답변보다 먼저 도착해 그 시점에
       참여도가 존재하지 않으므로 클라이언트가 같은 규칙을 한 번 더 적용해야 한다. */
    function descNullsLast(a, b) {
        const an = typeof a === 'number', bn = typeof b === 'number';
        if (an && bn) return b - a;
        if (an) return -1;
        if (bn) return 1;
        return 0;
    }
    function compareSourceOrder(a, b) {
        const d = descNullsLast(a.share, b.share);
        return d !== 0 ? d : descNullsLast(a.similarity, b.similarity);
    }

    /* 그려진 출처 배지를 표시 순서대로 다시 붙인다. 정렬 키는 DOM의 data-* 에 실려 있어
       (참여도는 applyAttribution이 채운다) 원본 배열을 다시 들고 있을 필요가 없다. */
    function reorderSources(container) {
        const wrap = container.firstElementChild;
        if (!wrap) return;
        const items = Array.from(wrap.querySelectorAll(':scope > .source-item'));
        if (items.length < 2) return;
        const num = (el, key) => {
            const v = el.dataset[key];
            if (v === undefined || v === '' || v === 'null') return null;
            const n = parseFloat(v);
            return Number.isFinite(n) ? n : null;
        };
        items
            .map(el => ({ el, share: num(el, 'share'), similarity: num(el, 'similarity') }))
            .sort(compareSourceOrder)
            .forEach(entry => wrap.appendChild(entry.el));
    }

    /* done 이벤트의 attribution {chunkId: 0.0~1.0}을 이미 그려진 출처 배지에 덧붙이고,
       참여도가 생겼으므로 목록을 다시 정렬한다. 수치 표시가 꺼져 있으면 .source-metrics
       자체가 없어 문구는 붙지 않지만, 정렬은 그와 무관하게 이뤄진다. */
    function applyAttribution(bubbleId, attribution) {
        if (!attribution) return;
        const container = document.getElementById(`stream-sources-${bubbleId}`);
        if (!container) return;
        container.querySelectorAll('.source-ref[data-chunk-id]').forEach(badge => {
            const share = attribution[badge.getAttribute('data-chunk-id')];
            if (typeof share !== 'number') return;
            const item = badge.closest('.source-item');
            if (item) item.dataset.share = String(share);
            const metrics = badge.nextElementSibling;
            if (!metrics || !metrics.classList.contains('source-metrics')) return;
            if (metrics.dataset.hasAttribution === '1') return;   // 재진입 방지(멱등)
            metrics.dataset.hasAttribution = '1';
            metrics.insertAdjacentHTML('beforeend', ` · <strong>응답 ${Math.round(share * 100)}%</strong>`);
        });
        reorderSources(container);
    }

    /* done 이벤트의 sections(chunkId → 이름·절 제목들) — 어느 절을 썼는지는 답변이 끝나야 안다. 이름의 장 번호를 그 절들로 바꾸고, 원문 보기가
       그 절로 가게 제목을 싣는다(서버 렌더러 둘의 data-sections 와 같다). */
    function applySections(bubbleId, sections) {
        const container = document.getElementById(`stream-sources-${bubbleId}`);
        if (!container || !sections) return;
        container.querySelectorAll('.source-ref[data-chunk-id]').forEach(badge => {
            const used = sections[badge.getAttribute('data-chunk-id')];
            if (!used) return;
            badge.textContent = used.label;
            /* 미리보기가 켜져 있으면 Bootstrap 이 title 을 옮겨 놓았다 — title 을 다시 달면 말풍선이 둘이 된다. */
            badge.setAttribute(badge.hasAttribute('data-bs-original-title') ? 'data-bs-original-title' : 'title', used.label);
            const item = badge.closest('.source-item');
            if (item) item.dataset.sections = used.titles;
        });
    }

    /* done 이벤트의 promptExcluded(chunkId 배열)를 이미 그려진 출처 배지에 덧붙인다.
       참여도(applyAttribution)와 같은 사후 갱신이고 이유도 같다 — 배지는 RETRIEVAL 직후에
       그려지는데 축소는 ANSWER 에서 일어난다.
       '읽고도 안 썼다'(응답 0%)와 '읽지도 못했다'는 전혀 다른 사실이라 따로 표시한다.
       서버 렌더러 둘과 같은 문구를 쓴다 — 바꾸면 세 곳을 함께 고쳐야 한다. */
    function applyPromptExcluded(bubbleId, excludedIds) {
        if (!excludedIds || excludedIds.length === 0) return;
        const container = document.getElementById(`stream-sources-${bubbleId}`);
        if (!container) return;
        const excluded = new Set(excludedIds);
        container.querySelectorAll('.source-ref[data-chunk-id]').forEach(badge => {
            if (!excluded.has(badge.getAttribute('data-chunk-id'))) return;
            const item = badge.closest('.source-item');
            if (!item || item.dataset.hasExcluded === '1') return;   // 재진입 방지(멱등)
            item.dataset.hasExcluded = '1';
            badge.insertAdjacentHTML('afterend',
                ` <span class="badge source-flag bg-secondary-subtle text-secondary-emphasis border border-secondary-subtle"`
                + ` style="cursor:help;"`
                + ` title="컨텍스트 한도로 이 출처는 답변 생성에 사용되지 않았습니다.`
                + ` 모델이 읽지 못한 문서이므로 답변이 이 내용을 반영하지 못했을 수 있습니다.">미사용</span>`);
        });
    }

    function onSources(bubbleId, sources) {
        const container = document.getElementById(`stream-sources-${bubbleId}`);
        if (!container || !sources || sources.length === 0) return;
        const previewEnabled = typeof window.isSourcePreviewEnabled === 'function'
            ? window.isSourcePreviewEnabled()
            : true;
        const metricsEnabled = typeof window.isRetrievalMetricsEnabled === 'function'
            && window.isRetrievalMetricsEnabled();
        /* 참여도는 아직 없다(답변보다 먼저 도착) — 이 시점의 순서는 유사도 기준이고,
           done 이벤트가 참여도를 붙이는 순간 applyAttribution()이 다시 정렬한다. */
        const ordered = sources.slice().sort((a, b) => compareSourceOrder(
            { share: a.answer_share, similarity: a.similarity },
            { share: b.answer_share, similarity: b.similarity }));
        const refs = ordered.map(s => {
            const label = escHtml(s.label || '출처');
            const previewAttr = previewEnabled
                ? `data-bs-toggle="popover" data-bs-trigger="hover focus" data-bs-placement="top" data-preview-md="${escHtml(s.preview || '')}"`
                : '';
            const chunkIdAttr = s.chunk_id ? `data-chunk-id="${escHtml(s.chunk_id)}"` : '';
            const badge = `<a href="#" class="source-ref badge bg-secondary text-decoration-none" ${previewAttr} ${chunkIdAttr} title="${label}">${label}</a>`;
            /* 배지와 그 수치는 .source-item 한 단위로 묶는다 — 느슨한 inline 형제로 두면
               줄바꿈이 배지와 수치 사이에서 일어나 수치가 다음 배지 것처럼 읽힌다.
               간격은 .source-item의 gap/margin이 담당하므로 배지에 me-1 mb-1을 걸지 않는다. */
            const metrics = metricsEnabled ? renderSourceMetrics(s) : '';
            /* 정렬 키를 DOM에 실어둔다 — 참여도가 도착하면 reorderSources()가 이 값들만 보고
               재정렬하므로 원본 sources 배열을 버블별로 보관할 필요가 없다. */
            const simAttr = typeof s.similarity === 'number' ? ` data-similarity="${s.similarity}"` : '';
            return `<span class="source-item"${simAttr}>${badge}${metrics}</span>`;
        }).join('');
        container.innerHTML = `<div class="mt-2">${refs}</div>`;
        if (previewEnabled) {
            container.querySelectorAll('[data-bs-toggle="popover"]').forEach(bindSourcePopover);
        }
    }

    /* trigger를 hover/focus 자동 바인딩 대신 manual로 두고 show/hide를 직접 제어한다 —
       배지에서 마우스를 떼는 순간 Bootstrap 기본 동작(hide 지연 없음)이 팝오버 박스에
       닿기도 전에 먼저 닫아버려 미리보기 텍스트를 드래그로 선택/복사할 수 없었다. 짧은
       유예(250ms) 뒤에 닫되, 팝오버 박스 위에 마우스가 있는 동안은 유예를 계속 취소한다. */
    function bindSourcePopover(el) {
        const popover = new bootstrap.Popover(el, {
            html: true,
            sanitize: false,
            trigger: 'manual',
            // 채팅 글자 크기 설정을 따르게 하는 표식 — app.css '채팅 글자 크기'. 관리 화면 팝오버는 달지 않는다.
            customClass: 'source-preview-popover',
            content: () => renderSourcePreviewHtml(el.getAttribute('data-preview-md') || '')
        });
        let hideTimer = null;
        const cancelHide = () => { clearTimeout(hideTimer); hideTimer = null; };
        const scheduleHide = () => { cancelHide(); hideTimer = setTimeout(() => popover.hide(), 250); };
        el.addEventListener('mouseenter', () => { cancelHide(); popover.show(); });
        el.addEventListener('mouseleave', scheduleHide);
        el.addEventListener('focus', () => { cancelHide(); popover.show(); });
        el.addEventListener('blur', scheduleHide);
        el.addEventListener('shown.bs.popover', function () {
            const tipId = el.getAttribute('aria-describedby');
            const tip = tipId ? document.getElementById(tipId) : null;
            if (!tip || tip.dataset.hoverBridged) return;
            tip.dataset.hoverBridged = '1';
            tip.addEventListener('mouseenter', cancelHide);
            tip.addEventListener('mouseleave', scheduleHide);
        });
    }

    /**
     * 원문 마크다운을 el 에 렌더한다 — marked·DOMPurify 가 둘 다 있을 때만. 하나라도 없으면 평문으로 떨어진다
     * (renderSourcePreviewHtml() 과 같은 게이트 — 살균기 없이 렌더하느니 렌더하지 않는다). 평문에는 원문
     * 줄바꿈을 살리는 md-plain 을 단다.
     * highlight=false 는 스트리밍 중의 중간 렌더다: 코드 하이라이트는 블록 전체를 다시 칠해 비싸고, 다음 렌더가
     * 그 블록을 어차피 새로 만든다. 완료·중단·접힌 이전 답변처럼 마지막 렌더에서만 칠한다.
     */
    function renderMarkdown(el, raw, highlight) {
        if (!el) return;
        const text = raw || '';
        if (typeof marked === 'undefined' || typeof DOMPurify === 'undefined') {
            el.textContent = text;
            el.classList.add('md-plain');
            return;
        }
        el.classList.remove('md-plain');
        el.innerHTML = DOMPurify.sanitize(marked.parse(text));
        if (highlight && typeof hljs !== 'undefined') {
            el.querySelectorAll('pre code').forEach(block => hljs.highlightElement(block));
        }
    }

    function newCaret() {
        const caret = document.createElement('span');
        caret.className = 'stream-caret';
        return caret;
    }

    /**
     * 깜빡이는 커서(▋)를 본문 마지막 글자 바로 뒤에 둔다 — 그 글자가 든 요소 안에(코드 블록이면 코드 안,
     * 표면 마지막 칸 안). 답변 칸 자체의 ::after 로 두면 렌더된 본문에서는 마지막 문단·목록 같은 블록
     * '뒤'에 붙어 늘 다음 줄로 떨어진다.
     */
    function placeCaret(el) {
        el.querySelectorAll('.stream-caret').forEach(c => c.remove());
        // 마지막 글자는 뒤에서부터 찾는다 — 앞에서부터 훑으면 렌더마다 답변 전체를 지나간다(2만 자면 텍스트
        // 노드 7천 개, 렌더 한 번에 6ms).
        const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT, {
            acceptNode: n => (n.nodeValue.trim() ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_SKIP),
        });
        let end = el;
        while (end.lastChild) end = end.lastChild;
        walker.currentNode = end;
        const last = end.nodeType === Node.TEXT_NODE && end.nodeValue.trim() ? end : walker.previousNode();
        if (last) last.parentNode.insertBefore(newCaret(), last.nextSibling);
        else el.appendChild(newCaret());
    }

    /**
     * blocks: 이미 그려서 고정한 블록들의 원문(앞에서부터), blockNodes: 그 블록들이 답변 칸 맨 앞에서 차지하는
     * 자식 노드 수 — 그 뒤의 노드(쓰이는 중인 마지막 블록·커서·검증 중 표시)는 렌더마다 걷어내고 다시 만든다.
     */
    function liveState(bubbleId) {
        let s = liveAnswers.get(bubbleId);
        if (!s) {
            s = { raw: '', timer: null, delay: LIVE_RENDER_MIN_DELAY_MS, blocks: [], blockNodes: 0 };
            liveAnswers.set(bubbleId, s);
        }
        return s;
    }

    /** 블록 단위로 그릴 수 있는가 — 렌더 게이트(marked·DOMPurify)에 더해 어휘 분석기·파서를 따로 쓴다. */
    function canRenderBlocks() {
        return typeof marked !== 'undefined' && typeof DOMPurify !== 'undefined'
            && typeof marked.lexer === 'function' && typeof marked.parser === 'function';
    }

    // 닫는 태그가 없는 요소 — 열린 채로 남아 뒤 블록을 감쌀 수 없다(LLM 이 표 칸에 흔히 쓰는 <br> 등).
    const VOID_HTML_TAG = /^<\/?(br|hr|img|wbr)\b[^>]*>$/i;

    /**
     * 블록에 열린 채로 남을 수 있는 날 HTML(블록·인라인 어느 쪽이든)이 있는가. 그런 블록은 따로 그리면 브라우저가
     * 그 자리에서 요소를 닫아 버려서(<details> 를 홀로 넣으면 바로 </details>), 뒤 블록이 그 안에 들어가는
     * 전체 렌더와 달라진다. 코드 블록·인라인 코드 안의 <...> 는 HTML 토큰이 아니라서 걸리지 않는다.
     */
    function hasOpenableHtml(node) {
        if (Array.isArray(node)) return node.some(hasOpenableHtml);
        if (!node || typeof node !== 'object') return false;
        if (node.type === 'html' && !VOID_HTML_TAG.test(String(node.raw || '').trim())) return true;
        return Object.keys(node).some(k => typeof node[k] === 'object' && hasOpenableHtml(node[k]));
    }

    /** 블록 토큰들을 그려 el 끝에 붙이고, 붙은 자식 노드 수를 돌려준다. 붙이는 HTML 은 전부 DOMPurify 를 지난다. */
    function appendBlocks(el, tokens) {
        const before = el.childNodes.length;
        el.insertAdjacentHTML('beforeend', DOMPurify.sanitize(marked.parser(tokens)));
        return el.childNodes.length - before;
    }

    /**
     * 새로 들어온 블록만 그린다. 원문 전체를 매번 어휘 분석하되(답변 전체를 다시 그리는 것보다 훨씬 싸다 —
     * 2만 자에 수 ms), 마지막 블록 앞의 것들은 다음 블록이 시작됐으니 끝난 것으로 보고 한 번만 그려 고정한다.
     * 마지막 블록은 아직 쓰이는 중이라 매번 다시 그린다 — 빈 줄로 끝났어도 그렇다(목록은 빈 줄 뒤에도 항목이
     * 이어 붙는다). 고정한 블록의 원문이 이번 분석 결과의 앞부분과 다르면(뒤에 온 글자가 앞 블록의 해석을
     * 바꿨다) 처음부터 다시 그린다 — 그래서 화면이 원문 전체를 한 번에 렌더한 결과와 어긋나지 않는다(예외
     * 하나: 참조식 링크 [글][1] 의 정의가 나중에 오면 앞 블록은 원문이 같아 그대로라, 완료 렌더에서야 링크가 된다).
     * 완료 시점의 최종 렌더는 이와 별개로 전체를 한 번에 다시 그린다(renderMarkdown).
     */
    function renderNewBlocks(el, s) {
        // 커서는 마지막 블록에 글자가 없으면(구분선 등) 고정 블록 안에 들어가 있다 — 노드를 세기 전에 뺀다.
        el.querySelectorAll('.stream-caret').forEach(c => c.remove());
        const tokens = marked.lexer(s.raw);
        let last = tokens.length;
        while (last > 0 && tokens[last - 1].type === 'space') last--;
        last = Math.max(0, last - 1);   // 쓰이는 중인 마지막 블록 — 그 앞까지가 끝난 블록이다

        let sameStart = s.blocks.length <= last;
        for (let i = 0; sameStart && i < s.blocks.length; i++) sameStart = s.blocks[i] === tokens[i].raw;
        if (!sameStart) {
            el.textContent = '';
            s.blocks = [];
            s.blockNodes = 0;
        }
        el.classList.remove('md-plain');
        while (el.childNodes.length > s.blockNodes) el.lastChild.remove();

        // 고정은 열린 채로 남을 수 있는 HTML 이 든 첫 블록 앞에서 멈춘다 — 그 블록부터 끝까지는 매번 한 번에
        // 그려야 브라우저가 전체 렌더와 같은 맥락에서 해석한다.
        let i = s.blocks.length;
        for (; i < last && !hasOpenableHtml(tokens[i]); i++) {
            s.blockNodes += appendBlocks(el, [tokens[i]]);
            s.blocks.push(tokens[i].raw);
        }
        appendBlocks(el, tokens.slice(i));
    }

    /** 지금까지 스트리밍된 원문 — 렌더된 화면이 아니라. */
    function liveText(bubbleId) {
        const s = liveAnswers.get(bubbleId);
        return s ? s.raw : '';
    }

    function renderLive(bubbleId) {
        const s = liveAnswers.get(bubbleId);
        const el = document.getElementById(`stream-content-${bubbleId}`);
        if (!s || !el) return;
        const started = performance.now();
        if (canRenderBlocks()) renderNewBlocks(el, s);
        else renderMarkdown(el, s.raw, false);   // 게이트에 막히면 평문 — 블록으로 나눌 것이 없다
        placeCaret(el);
        // 레이아웃을 여기서 끝내 간격 계산에 넣는다. 긴 답변에서는 파싱보다 레이아웃이 비싼데, 이 줄이 없으면
        // 레이아웃은 바닥에 붙어 있을 때만(scrollToBottom 이 scrollHeight 를 읽을 때) 재는 구간에 들어와서,
        // 사용자가 위로 올려 읽는 동안에는 간격이 실제 비용보다 짧게 잡혔다. 어차피 다음 프레임에 할 일이라
        // 앞당길 뿐 더하지 않는다.
        void el.offsetHeight;
        s.delay = Math.max(LIVE_RENDER_MIN_DELAY_MS, (performance.now() - started) * 4);
        scrollToBottom();
    }

    /** 걸려 있는 렌더를 지금 한다 — 이 뒤에 덧붙이는 것(검증 중 표시)을 늦게 돈 렌더가 지우지 않도록. */
    function flushLiveRender(bubbleId) {
        const s = liveAnswers.get(bubbleId);
        if (!s) return;
        if (s.timer != null) {
            clearTimeout(s.timer);
            s.timer = null;
        }
        renderLive(bubbleId);
    }

    /** 새 시도(검증 실패 재시도·고추론 재분석)를 위해 비운다 — 커서만 남는다. */
    function resetLiveText(bubbleId) {
        liveState(bubbleId).raw = '';
        flushLiveRender(bubbleId);
    }

    /**
     * 스트리밍이 끝났다(완료·중단·오류) — 원문을 돌려주고 상태를 지운다. 걸려 있던 중간 렌더도 취소한다:
     * 최종 렌더 뒤에 돌면 하이라이트 없는 본문과 커서를 되살린다.
     */
    function endLive(bubbleId) {
        const s = liveAnswers.get(bubbleId);
        liveAnswers.delete(bubbleId);
        if (!s) return '';
        if (s.timer != null) clearTimeout(s.timer);
        return s.raw;
    }

    function onToken(bubbleId, text) {
        if (!text) return;
        const s = liveState(bubbleId);
        s.raw += text;
        if (s.timer == null) {
            s.timer = setTimeout(() => {
                s.timer = null;
                renderLive(bubbleId);
            }, s.delay);
        }
    }

    /**
     * Streaming has finished but the turn isn't done — a blocking sufficiency+grounded LLM
     * check (several seconds to tens of seconds) runs before the next event. Append a small
     * indicator after the answer and move the blinking caret behind it, same as during token
     * streaming. The indicator lives only in the DOM, never in the raw answer text, so the
     * next render of that text — onRetry()/onStage('upgrade') resetting it, onDone()/onAborted()
     * rendering it for good — drops it without any cleanup.
     */
    function onVerifying(bubbleId) {
        const contentEl = document.getElementById(`stream-content-${bubbleId}`);
        if (!contentEl || document.getElementById(`stream-verifying-${bubbleId}`)) return;
        flushLiveRender(bubbleId);
        contentEl.querySelectorAll('.stream-caret').forEach(c => c.remove());
        const indicator = document.createElement('span');
        indicator.id = `stream-verifying-${bubbleId}`;
        indicator.className = 'text-muted small ms-1';
        indicator.textContent = '(응답결과 검증 중)';
        contentEl.appendChild(indicator);
        contentEl.appendChild(newCaret());
        scrollToBottom();
    }

    function onDone(bubbleId, data) {
        const contentEl = document.getElementById(`stream-content-${bubbleId}`);
        const stageEl   = document.getElementById(`stream-stage-${bubbleId}`);
        const metaEl    = document.getElementById(`stream-meta-${bubbleId}`);

        // 1. End the live stream — cancels a pending intermediate render and hands back the raw
        //    text. The final render below replaces the caret and the "verifying" indicator too.
        const streamed = endLive(bubbleId);

        // 1-bis. 서버가 스트리밍 이후 답변을 손봤으면(요약 전용 가드, 20,000자 절단, PROGRESSIVE
        //    재생성) 그 최종본으로 교체한다. 이 신호가 없던 시절엔 화면엔 스트리밍된 원본이 남고
        //    DB엔 손본 답변이 저장돼, 새로고침해야 비로소 달라진 것이 드러났다 — 그 사이 사용자는
        //    화면의 답변을 보고 좋아요를 눌렀고 저장된 건 다른 텍스트였다.
        //    같으면 서버가 키 자체를 안 보내므로 스트리밍된 원문을 그대로 쓴다.
        const answer = typeof data.finalAnswer === 'string' ? data.finalAnswer : streamed;

        // Raw answer length for the char-count metadata below (not the rendered text, which
        // has lost the markdown syntax).
        const answerLen = answer.length;

        // 2. Final render — the live render's pipeline plus code highlighting.
        renderMarkdown(contentEl, answer, true);

        // 3. Hide stage spinner + drop any superseded (unverified) retry answers — a final
        //    answer arrived, so the "삭제 예정" attempts are removed (retry succeeded/exhausted).
        if (stageEl) stageEl.remove();
        clearRetryArtifacts(bubbleId);

        // 3-bis. 응답 참여도 사후 갱신 — 출처 배지는 RETRIEVAL 직후 `sources`로 이미 그려졌고,
        //    참여도는 답변이 끝나야 나오므로 여기서 chunkId로 찾아 덧붙인다. 재시도가 있었으면
        //    `sources`가 다시 와서 배지가 새로 그려졌을 수 있으므로 항상 현재 DOM 기준으로 찾는다.
        applyAttribution(bubbleId, data.attribution);
        applySections(bubbleId, data.sections);
        applyPromptExcluded(bubbleId, data.promptExcluded);

        // 4. 배지는 본문 위, 안내 줄은 본문 아래, 피드백+메타데이터는 맨 아래 한 줄 — 서버 렌더러 둘(chat.html
        //    기록 루프 · fragments/message-assistant.html)과 같은 자리·같은 클래스다. 예전에는 배지와 안내 줄까지
        //    font-size:0.72rem 인 메타 줄 안에 넣었는데, .badge(0.75em)·.small(0.875em)은 부모 기준이라 한 번 더
        //    줄어 같은 답변이 새로고침 전후로 배지 8.6px↔12px, 안내 줄 10px↔14px 로 달랐다.
        const invented = Array.isArray(data.inventedSymbols) ? data.inventedSymbols : [];
        const badgesEl = document.getElementById(`stream-badges-${bubbleId}`);
        if (badgesEl) {
            const qt = data.questionType;
            const badges = [];
            if (qt)                   badges.push(`<span class="badge badge-${escHtml(qt)} me-1 mb-2">${escHtml(qt)}</span>`);
            if (data.premiumUpgraded) badges.push(`<span class="badge-upgraded me-1 mb-2">⬆ 고추론 재분석 → ${escHtml(data.premiumUpgraded)}</span>`);
            // 통과 배지는 '무엇을 검증했는가'에 따라 갈린다 — 표준 모드의 grounded 는 "답변이 문서에
            // 근거하는가"를, 창의 모드의 apiGrounded 는 "문서 유래라고 제시한 이름이 실재하는가"를
            // 물었다. 같은 초록 배지를 붙이면 사용자가 뒤엣것을 앞엣것으로 읽는다.
            // 판정(generative)은 서버가 ResponseMode.generative() 로 계산해 내려준다 — 여기서 모드
            // 문자열을 비교하지 않는다(message-assistant.html 도 같은 필드를 쓴다).
            if (data.grounded === true && data.generative) badges.push(
                `<span class="badge bg-primary me-1 mb-2" title="문서를 재료로 생성된 답변입니다. 문서에 없는 이름을 지어내지 않았는지만 검증했습니다.">생성</span>`);
            else if (data.grounded === true) badges.push(`<span class="badge bg-success me-1 mb-2">검증됨</span>`);
            // 재시도를 다 쓰고도 통과하지 못한 답변 — 배지에 사유를 실어 왜 미검증인지 알 수 있게 한다
            // (네이티브 title. 사유는 본문 아래 안내 줄에도 한 번 더 나온다).
            else if (data.grounded === false) badges.push(
                `<span class="badge bg-warning text-dark me-1 mb-2"${data.evalReason ? ` title="${escHtml(data.evalReason)}" style="cursor:help;"` : ''}>미검증</span>`);
            // 발명된 이름 경고 — 재시도를 걸지 않는 값이라(§6.24 Step 2-d) 통과한 답변에도 붙는다.
            // 그래서 grounded 조건을 걸지 않는다(envNote 와 같은 규칙).
            if (invented.length) badges.push(
                `<span class="badge bg-warning text-dark me-1 mb-2" style="cursor:help;" title="${escHtml(invented.join(', '))}">문서 밖 이름 ${invented.length}</span>`);
            badgesEl.innerHTML = badges.join('');
        }

        const noticesEl = document.getElementById(`stream-notices-${bubbleId}`);
        if (noticesEl) {
            let notices = '';
            // 미검증으로 확정된 답변의 사유는 배지 툴팁에만 두지 않고 한 줄로도 보여준다 —
            // 마우스를 올려봐야 알 수 있으면 모바일에서는 확인할 방법이 없다.
            if (data.grounded === false && data.evalReason) {
                notices += `<div class="small text-warning mt-2">`
                        +  `<i class="bi bi-exclamation-triangle me-1"></i>`
                        +  `검증 미통과 사유: ${escHtml(data.evalReason)}</div>`;
            }

            // 경로·주소·포트·환경변수처럼 실행 환경에 따라 달라지는 값 안내. 이런 값은 문서와 달라도
            // 검증 실패로 치지 않으므로(prompt.answer.eval 의 환경 의존 값 예외) 검증됨 배지가 붙은
            // 답변에도 실린다 — grounded 조건을 걸지 않는 이유다(message-assistant.html 과 동일).
            // 발명된 이름 목록 — 배지 툴팁만으로는 모바일에서 확인할 방법이 없다(evalReason 과 같은
            // 이유). C 에서는 이것이 안전 신호라 통과·미통과와 무관하게 항상 펼쳐 보여준다.
            if (invented.length) {
                notices += `<div class="small text-warning mt-2">`
                        +  `<i class="bi bi-exclamation-triangle me-1"></i>`
                        +  `문서에서 확인되지 않은 이름: ${escHtml(invented.join(', '))}</div>`;
            }

            if (data.envNote) {
                notices += `<div class="small text-info mt-2">`
                        +  `<i class="bi bi-info-circle me-1"></i>`
                        +  `환경에 따라 달라질 수 있는 값: ${escHtml(data.envNote)}</div>`;
            }

            /* 축소 안내 — 서버가 문구를 통째로 만들어 내려주므로 여기서 조립하지 않는다.
               출처 목록은 검색된 전부를 그대로 그리므로, 이 줄이 빠지면 사용자는 모델이
               그 출처를 다 봤다고 믿게 된다(서버 렌더러 둘과 같은 규칙). */
            if (data.budgetNote) {
                notices += `<div class="small text-warning mt-2">`
                        +  `<i class="bi bi-scissors me-1"></i>`
                        +  `${escHtml(data.budgetNote)}</div>`;
            }

            /* §10.12 검색어 재작성 — 질문 버블에는 원문이 그대로 남으므로, 검색이 다른 문장으로
               돌았다는 사실을 말하지 않으면 잘못된 재작성이 "엉뚱한 답변"으로만 보인다. 사용자가 실제 검색에
               쓰인 질문을 알 수 있게 설정과 무관하게 항상 그린다(서버 렌더러 둘과 같은 규칙). */
            if (data.condensedQuestion) {
                notices += `<div class="condensed-question small text-muted mt-2">`
                        +  `<i class="bi bi-search me-1"></i>`
                        +  `검색에 사용된 질문: ${escHtml(data.condensedQuestion)}</div>`;
            }
            noticesEl.innerHTML = notices;
        }

        // Feedback buttons (like/dislike) + metadata, same line — feedback first (left).
        // Uses the same .feedback-btn/.feedback-controls markup the chat.html delegated
        // click handler listens for on #chat-messages.
        if (metaEl) {
            let html = '';
            if (data.turnId != null) {
                const threadIdInput = document.querySelector('#chat-form input[name="threadId"]');
                const tId = threadIdInput ? threadIdInput.value : '';
                // 좋아요가 지식 제안을 열어 주는 모드에서만 누를 수 있다(§10.11). 막힌 모드에서
                // 버튼을 살려 두면 눌린 채 남아 사용자는 기여했다고 믿게 된다. 판정과 사유 문구
                // 모두 서버가 내려준다(done.proposable / done.likeDisabledReason) — 여기서 모드
                // 문자열을 비교하면 모드가 늘 때마다 이 파일을 사람이 기억해서 찾아야 한다.
                // 싫어요는 모드와 무관하게 그대로 동작한다.
                const likeBtn = (data.proposable === false)
                    ? `<button type="button" class="btn btn-sm btn-outline-secondary feedback-btn opacity-50" disabled aria-label="${escHtml(data.likeDisabledReason || '')}" title="${escHtml(data.likeDisabledReason || '')}">👍</button>`
                    : `<button type="button" class="btn btn-sm btn-outline-secondary feedback-btn" data-feedback="LIKE" aria-label="좋아요" title="좋아요">👍</button>`;
                html += `<div class="feedback-controls d-flex gap-1" data-turn-id="${data.turnId}" data-thread-id="${escHtml(tId)}">
                    ${likeBtn}
                    <button type="button" class="btn btn-sm btn-outline-secondary feedback-btn" data-feedback="DISLIKE" aria-label="싫어요" title="싫어요 (다음 대화 컨텍스트에서 제외)">👎</button>
                </div>`;
            }

            const parts = [];
            if (data.usedProvider)        parts.push(`🤖 ${escHtml(data.usedProvider)}`);
            if (data.elapsedMs != null)   parts.push(`⏱ ${(data.elapsedMs / 1000).toFixed(1)}s`);
            const inp = data.inputTokens  || 0;
            const out = data.outputTokens || 0;
            if (inp || out)               parts.push(`📥 ${inp} · 📤 ${out} · 합계 ${inp + out} tok`);
            if (data.llmCalls)            parts.push(`🔄 ${data.llmCalls}`);
            if (answerLen)                parts.push(`📝 ${answerLen}자`);
            parts.push(`🕐 ${nowTimeStr()}`);
            html += `<span class="text-muted bubble-meta">${parts.join(' · ')}</span>`;
            metaEl.innerHTML = html;
        }

        // 5. Trigger thread list refresh
        if (data.refreshThreadList && typeof htmx !== 'undefined') {
            htmx.trigger(document.body, 'refreshThreadList');
        }

        scrollToBottom();

        if (data.turnId) {
            // 질문 버블에도 턴 id — 서버 렌더 경로의 .user-turn[data-turn-id] 와 같은 표식
            // (chat.html 의 findThreadQuestionTurn 이 읽는다).
            const userTurn = document.getElementById(`user-turn-${bubbleId}`);
            if (userTurn) userTurn.dataset.turnId = String(data.turnId);
            document.querySelectorAll(`#stream-images-${bubbleId} .chat-image-thumb`)
                .forEach(el => { el.dataset.turnId = String(data.turnId); });
            /* 출처 배지에도 같은 턴 id를 심는다 — 원문 보기 모달의 "현재 대화에서 이 청크 제거"가
               어느 턴의 출처인지 알아야 하고, 그 값은 지금(턴 저장 후)에야 존재한다. */
            document.querySelectorAll(`#stream-sources-${bubbleId} .source-item`)
                .forEach(el => { el.dataset.turnId = String(data.turnId); });

            // 답변 뒤 보강 — 서버는 이 턴을 저장하면서 이미 기다림을 등록해 두었다(PostAnswerService).
            loadTurnExtras(data.turnId, userTurn, document.getElementById(`bubble-${bubbleId}`), EXTRAS_WAIT_MS);
        }
    }

    // ── 답변 뒤 보강 ─────────────────────────────────────────────────────────

    /** 추가 질문 칩을 지우고 기다리던 요청을 끊는다 — 칩은 가장 최근 답변 아래에만 있어야 한다. */
    function clearFollowUps() {
        if (extrasAbort) {
            extrasAbort.abort();
            extrasAbort = null;
        }
        document.querySelectorAll('#chat-messages .follow-up-questions').forEach(el => el.remove());
    }

    /**
     * 이 턴의 답변 뒤 결과를 기다렸다 붙인다. userTurnEl 이 있으면 다듬은 질문을 질문 버블에(원문과 다를 때만
     * 서버가 보낸다), assistantEl 이 있으면 추가 질문 칩을 그 답변 바로 아래에. waitMs=0 은 기다리지 않고 지금 있는
     * 것만 묻는다(대화를 다시 열 때).
     */
    async function loadTurnExtras(turnId, userTurnEl, assistantEl, waitMs) {
        const threadIdInput = document.querySelector('#chat-form input[name="threadId"]');
        const threadId = threadIdInput ? threadIdInput.value : '';
        if (!threadId || !turnId) return;
        clearFollowUps();
        const controller = new AbortController();
        extrasAbort = controller;
        try {
            const url = `/ui/threads/${encodeURIComponent(threadId)}/turns/${encodeURIComponent(turnId)}`
                      + `/extras?waitMs=${waitMs}`;
            const res = await fetch(url, { signal: controller.signal });
            if (res.status !== 200) return;
            const data = await res.json();
            if (controller.signal.aborted) return;
            if (data.clarifiedQuestion && userTurnEl) applyClarifiedQuestion(userTurnEl, data.clarifiedQuestion);
            if (Array.isArray(data.followUps) && data.followUps.length && assistantEl) {
                renderFollowUps(assistantEl, data.followUps);
            }
        } catch (e) {
            // 끊겼거나(다음 질문을 보냈다) 네트워크 오류 — 없어도 되는 제안이라 조용히 넘긴다.
        } finally {
            if (extrasAbort === controller) extrasAbort = null;
        }
    }

    /** 서버 렌더(chat.html 의 기록 루프)와 같은 자리·같은 표식 — 질문 내비게이션이 data-clarified-question 을 읽는다. */
    function applyClarifiedQuestion(userTurnEl, clarified) {
        userTurnEl.dataset.clarifiedQuestion = clarified;
        const bubble = userTurnEl.querySelector('.bubble-user');
        if (!bubble) return;
        let line = bubble.querySelector('.bubble-user-clarified');
        if (!line) {
            line = document.createElement('div');
            line.className = 'bubble-user-clarified';
            bubble.insertBefore(line, bubble.querySelector('.bubble-user-time'));
        }
        line.textContent = `(${clarified})`;
    }

    function renderFollowUps(assistantEl, followUps) {
        const box = document.createElement('div');
        box.className = 'follow-up-questions mb-3';
        box.setAttribute('role', 'group');
        box.setAttribute('aria-label', '이어서 물어볼 만한 질문');
        const label = document.createElement('div');
        label.className = 'follow-up-label text-muted';
        label.innerHTML = '<i class="bi bi-chat-dots me-1"></i>이어서 물어보기';
        box.appendChild(label);
        const list = document.createElement('div');
        list.className = 'd-flex flex-wrap gap-2';
        followUps.forEach(question => {
            const chip = document.createElement('button');
            chip.type = 'button';
            chip.className = 'btn btn-sm btn-outline-primary follow-up-chip';
            chip.textContent = question;
            chip.title = '입력창에 넣기 — 고쳐서 보낼 수 있습니다';
            chip.addEventListener('click', () => fillQuestionInput(question));
            list.appendChild(chip);
        });
        box.appendChild(list);
        assistantEl.insertAdjacentElement('afterend', box);
        scrollToBottom();
    }

    /**
     * 칩을 누르면 보내지 않고 입력창에 넣는다 — 비었으면 그 질문으로, 쓰던 글이 있으면 다음 줄에 덧붙인다(같은
     * 질문이 이미 한 줄로 있으면 다시 넣지 않는다). 사용자가 고쳐서 직접 보낸다.
     */
    function fillQuestionInput(question) {
        const input = document.getElementById('question-input');
        if (!input) return;
        const current = input.value.replace(/\s+$/, '');
        const lines = current ? current.split('\n').map(l => l.trim()) : [];
        if (!lines.includes(question.trim())) {
            input.value = current ? `${current}\n${question}` : question;
        }
        input.focus();
        input.setSelectionRange(input.value.length, input.value.length);
        // 높이 맞춤·질문 추천처럼 입력에 반응하는 것들이 사람이 친 것과 똑같이 돌게 한다.
        input.dispatchEvent(new Event('input', { bubbles: true }));
    }

    // chat.html 의 재사용 경로가 새 답변을 붙일 때 부른다 — 칩은 그 답변이 넘겨받는다.
    window.clearChatFollowUps = clearFollowUps;

    function onError(bubbleId, message) {
        endLive(bubbleId);
        const bubble = document.getElementById(`bubble-${bubbleId}`);
        if (bubble) {
            bubble.outerHTML =
                `<div class="d-flex align-items-start mb-3">` +
                `<div class="bubble-assistant p-3 flex-grow-1 text-danger" role="alert">` +
                `<i class="bi bi-exclamation-triangle me-1"></i>${escHtml(message || '오류가 발생했습니다.')}` +
                `</div>` +
                `</div>`;
        }
    }

    /** User-initiated stop (AbortController). Keeps whatever partial answer already streamed in. */
    function onAborted(bubbleId, message = '사용자가 중단함') {
        // The stage line lives exactly as long as the stream: onDone() removes it and onError()
        // replaces the bubble. Gone means the turn already ended — the server completes the
        // emitter right after "done", and a stop pressed in those last milliseconds used to
        // re-render the answer from the already-emptied live text (a blank bubble) and swap the
        // feedback buttons for "사용자가 중단함".
        const stageEl = document.getElementById(`stream-stage-${bubbleId}`);
        if (!stageEl) return;
        clearRetryArtifacts(bubbleId);
        stageEl.remove();

        renderMarkdown(document.getElementById(`stream-content-${bubbleId}`), endLive(bubbleId), true);

        const metaEl = document.getElementById(`stream-meta-${bubbleId}`);
        if (metaEl) {
            metaEl.innerHTML = `<span class="text-muted bubble-meta" role="status"><i class="bi bi-stop-circle me-1" aria-hidden="true"></i>${escHtml(message)} · ${escHtml(nowTimeStr())}</span>`;
        }
    }

    // ── SSE fetch + parse ────────────────────────────────────────────────────

    async function submitStream(formData, question) {
        const bubbleId = genId();

        appendUserBubble(question, formData.get('responseMode'), formData.get('directMode'), bubbleId,
                         formData.get('excludeHistory'));
        appendStreamingBubble(bubbleId);
        scrollToBottom(true);   // user just sent — re-anchor to bottom

        const abortController = new AbortController();
        currentAbort = abortController;
        setStreamingUiState(true);

        const interruptedMessage = document.getElementById('send-btn').dataset.interruptedLabel;
        try {
            const response = await fetch('/ui/chat/stream', {
                method: 'POST',
                body: formData,
                headers: typeof getCsrfHeaders === 'function' ? getCsrfHeaders() : {},
                signal: abortController.signal,
            });

            if (!response.ok) {
                onError(bubbleId, `서버 오류 (HTTP ${response.status})`);
                return;
            }
            // 이제 대화가 서버에 있다 — 뒤에 전략을 바꾸면 그 자리에서 저장된다(chat.html 의 전략 선택)
            const routing = document.getElementById('routing-mode-select');
            if (routing) routing.dataset.hasThread = 'true';

            const reader  = response.body.getReader();
            const decoder = new TextDecoder();
            let   buffer  = '';
            let terminal = false;

            while (true) {
                const { done, value } = await reader.read();
                if (done) break;
                buffer += decoder.decode(value, { stream: true });

                // SSE events are separated by \n\n
                const parts = buffer.split('\n\n');
                buffer = parts.pop(); // last element may be incomplete

                for (const chunk of parts) {
                    if (!chunk.trim()) continue;
                    let evName = '', evData = '';
                    for (const line of chunk.split('\n')) {
                        if (line.startsWith('event:')) evName = line.slice(6).trim();
                        else if (line.startsWith('data:')) evData = line.slice(5).trim();
                    }
                    if (evName && evData && dispatchSseEvent(bubbleId, evName, evData)) terminal = true;
                }
            }

            // Flush any remaining buffer
            if (buffer.trim()) {
                let evName = '', evData = '';
                for (const line of buffer.split('\n')) {
                    if (line.startsWith('event:')) evName = line.slice(6).trim();
                    else if (line.startsWith('data:')) evData = line.slice(5).trim();
                }
                if (evName && evData && dispatchSseEvent(bubbleId, evName, evData)) terminal = true;
            }
            if (!terminal) onAborted(bubbleId, interruptedMessage);

        } catch (e) {
            if (e.name === 'AbortError') {
                onAborted(bubbleId);
            } else {
                onAborted(bubbleId, interruptedMessage);
            }
        } finally {
            currentAbort = null;
            setStreamingUiState(false);
        }
    }

    function dispatchSseEvent(bubbleId, name, rawData) {
        let data;
        try {
            data = JSON.parse(rawData);
        } catch (e) {
            console.warn('SSE JSON parse error:', e, rawData);
            return;
        }
        switch (name) {
            case 'stage':     window.lockChatVersion?.();   // 서버가 메시지를 받아들였다 — 대화의 문서 버전이 정해졌다
                              onStage(bubbleId, data);          break;
            case 'sources':   onSources(bubbleId, data);        break;
            case 'images':    onImages(bubbleId, data);         break;
            case 'token':     onToken(bubbleId, data.text);     break;
            case 'verifying': onVerifying(bubbleId);            break;
            case 'retry':     onRetry(bubbleId, data);          break;
            case 'done':      onDone(bubbleId, data);           break;
            case 'error':     onError(bubbleId, data.message);  break;
        }
        return name === 'done' || name === 'error';
    }

    // ── Form intercept ────────────────────────────────────────────────────────

    document.addEventListener('DOMContentLoaded', function () {
        // Track scroll position: the user scrolling up suppresses auto-scroll and
        // reveals the jump-to-latest button; returning near the bottom re-anchors.
        const chatMessages = document.getElementById('chat-messages');
        if (chatMessages) {
            chatMessages.addEventListener('scroll', function () {
                stickToBottom = isNearBottom(chatMessages);
                updateScrollButton();
            }, { passive: true });
        }
        const scrollBtn = document.getElementById('scroll-to-bottom-btn');
        if (scrollBtn) {
            scrollBtn.addEventListener('click', function () { scrollToBottom(true); });
        }

        // 대화를 다시 열었을 때 — 가장 최근 턴의 추가 질문이 저장돼 있으면 다시 붙인다. 다듬은
        // 질문은 서버 렌더가 이미 그렸으므로 칩만 본다. 기록 루프는 질문 버블 바로 뒤에 답변을 둔다.
        if (chatMessages) {
            const turns = chatMessages.querySelectorAll('.user-turn[data-turn-id]');
            const lastTurn = turns.length ? turns[turns.length - 1] : null;
            const answerEl = lastTurn ? lastTurn.nextElementSibling : null;
            if (answerEl && answerEl.querySelector('.bubble-assistant')) {
                loadTurnExtras(lastTurn.dataset.turnId, null, answerEl, 0);
            }
        }

        const form = document.getElementById('chat-form');
        if (!form) return;

        form.addEventListener('submit', function (e) {
            e.preventDefault();
            e.stopImmediatePropagation(); // prevent HTMX from also handling it

            // 답변 중에는 전송 버튼이 중지 버튼이다. 버튼을 누르지 않은 제출(Enter)은 다음 질문을 보내려는 것이라 답변을 끊지 않고,
            // 쓴 글을 입력창에 둔 채 기다리라고만 말한다.
            if (currentAbort) {
                if (e.submitter) currentAbort.abort();
                else showToast(document.getElementById('send-btn').dataset.busyLabel, 'info');
                return;
            }

            const questionEl = document.getElementById('question-input');
            const question   = questionEl ? questionEl.value.trim() : '';
            if (!question) return;

            // Defensive sync: capture the currently checked S/N/C radio into the hidden field
            // right before FormData is built. This avoids stale hidden values when users
            // quickly switch mode and submit in one interaction.
            const selectedMode = document.querySelector('input[name="response-mode-radio"]:checked');
            const hiddenMode = document.getElementById('form-response-mode');
            if (selectedMode && hiddenMode) hiddenMode.value = selectedMode.value;

            // Capture FormData BEFORE clearing the textarea
            const formData = new FormData(form);

            if (questionEl) {
                questionEl.value = '';
                questionEl.style.height = 'auto';
                delete questionEl.dataset.summaryPrecomputed; // §6.10: allow next question to trigger precompute again
            }

            // 추가 질문 칩은 가장 최근 답변 아래에만 — 새 질문을 보내는 순간 지난 답변의 것은 치운다.
            clearFollowUps();
            submitStream(formData, question);
        }, true); // capture phase — fires before HTMX listener
    });

})();
