/*
 * 지식 항목(제안·큐레이션 Q&A)의 「적용 버전」 칸 — 어느 문서 버전으로 묻는 검색에 쓰는가 (DOCUMENT_VERSION_DESIGN §6.3).
 *
 * 문서 버전이 하나뿐이면 칸을 보이지 않고 read() 는 null 이다. 서버는 null 을 "고르지 않았다"로 읽어 저장된 값을 그대로 둔다 —
 * 빈 목록([] = 모든 버전)과 다르다. 고를 수 있는 버전인지, 비었을 때의 처음 값은 서버가 정한다(CuratedSubmissionService).
 */
(function () {
    let versions = null;   // 페이지마다 한 번만 읽는다

    function loadVersions() {
        if (!versions) {
            versions = fetch('/api/v1/versions')
                .then(r => r.ok ? r.json() : [])
                .then(v => Array.isArray(v) ? v : [])
                .catch(() => []);
        }
        return versions;
    }

    window.docVersionScope = {
        /**
         * @param box      d-none 인 빈 상자. data-label · data-hint 가 칸의 글이다
         * @param selected 고른 버전 이름들 — 비었으면 모든 버전
         */
        fill(box, selected, readOnly) {
            if (!box) return;
            loadVersions().then(names => {
                if (names.length < 2) return;
                const chosen = new Set(selected || []);
                const title = document.createElement('div');
                title.className = 'form-label small fw-semibold mb-1';
                title.textContent = box.dataset.label || '';
                const row = document.createElement('div');
                row.className = 'd-flex flex-wrap gap-3';
                names.forEach((name, i) => {
                    const wrap = document.createElement('div');
                    wrap.className = 'form-check form-check-inline small mb-0 me-0';
                    const input = document.createElement('input');
                    input.type = 'checkbox';
                    input.className = 'form-check-input';
                    input.name = 'docVersions';
                    input.value = name;
                    input.id = box.id + '-' + i;
                    input.checked = chosen.has(name);
                    input.disabled = !!readOnly;
                    const label = document.createElement('label');
                    label.className = 'form-check-label';
                    label.htmlFor = input.id;
                    label.textContent = name;
                    wrap.append(input, label);
                    row.append(wrap);
                });
                // 폼으로 보낼 때 "하나도 고르지 않음(모든 버전)"과 "칸이 없었음"을 가른다
                const shown = document.createElement('input');
                shown.type = 'hidden';
                shown.name = 'docVersionsShown';
                shown.value = '1';
                const hint = document.createElement('div');
                hint.className = 'form-text small';
                hint.textContent = box.dataset.hint || '';
                box.replaceChildren(title, row, shown, hint);
                box.classList.remove('d-none');
            });
        },

        /** 고른 이름들 — 칸이 보이지 않으면 null(서버는 저장된 값을 그대로 둔다). */
        read(box) {
            if (!box || box.classList.contains('d-none')) return null;
            return [...box.querySelectorAll('input[name="docVersions"]:checked')].map(i => i.value);
        }
    };
})();
