/* 이전 파일에서 이어받기(DOCUMENT_VERSION_DESIGN §7.3) — 올리기 전에 견준 결과를 파일 행 아래에 보이고, 거기서 고른 것을 올릴 때 함께 보낸다. documents.html 이 쓴다. */

/** 문서 행의 [파일 교체]으로 고른, 바꿀 문서 — 다음에 고르는 파일 하나에만 쓴다. */
let replaceTarget = null;

function carryBox(i) {
    return document.getElementById(`file-compare-${i}`);
}

/** 올릴 때 함께 보낼 값. */
function carryFields(i) {
    const fields = [];
    if (!document.getElementById('carry-over-checkbox').checked) fields.push(['previous', 'none']);
    const box = carryBox(i);
    if (box && box.dataset.replaces) fields.push(['replaces', box.dataset.replaces]);
    if (box) box.querySelectorAll('input[name=keep]:checked').forEach(el => fields.push(['keep', el.value]));
    return fields;
}

/** 절을 견줘 이어받을 수 있는 형식인가 — 나머지는 전체를 색인하므로 견주려고 파일을 보내지 않는다(서버의 CarryOverService.supports 와 같다). */
function canCompare(i) {
    return ['docx', 'md'].includes(extOf(selectedFiles[i].name));
}

function editionHint(i, params) {
    return fetch('/admin/documents/edition-hint?' + new URLSearchParams({ name: selectedFiles[i].name, version: selectedVersion(), ...params }));
}

/**
 * 이 버전에 이름이 비슷한 문서가 있으면 그 문서를 고친 파일인지 묻는다 — 파일 이름만 보고, 답하지 않으면 따로 올린다. 묻지 못해도 올리기는 그대로다.
 * @returns 물었는가
 */
async function askEdition(i) {
    const box = carryBox(i);
    if (!box || !selectedVersion()) return false;
    try {
        const res = await editionHint(i, {});
        if (!res.ok || res.redirected || res.status === 204) return false;
        const html = await res.text();
        // 기다리는 사이 목록을 다시 그렸거나, 견주기를 눌렀거나, 올리기 시작했으면 버린다
        if (carryBox(i) !== box || box.textContent || box.dataset.replaces || uploadSkips) return false;
        box.innerHTML = html;
        box.closest('tr').classList.remove('d-none');
        return true;
    } catch {
        return false;
    }
}

/** 답하지 않은 물음을 치운다 — 올리기 시작하면 따로 올리는 것으로 정해진다. */
function dropQuestions() {
    document.querySelectorAll('#file-list-body .doc-ask').forEach(el => {
        el.closest('tr').classList.add('d-none');
        el.remove();
    });
}

/** 견준 결과를 그린다. 견주지 못해도 올리기는 막지 않는다. */
async function compareFile(i, replaces) {
    const box = carryBox(i);
    if (!box) return;
    box.dataset.replaces = replaces || '';
    document.getElementById(`file-status-${i}`).innerHTML = waitingStatus(replaces ? null : checkDuplicate(selectedFiles[i].name, existingFilenames()));
    box.closest('tr').classList.remove('d-none');
    if (!canCompare(i) && !replaces) {
        box.textContent = '';
        if (!await askEdition(i) && carryBox(i) === box && !box.textContent) box.textContent = CARRY_I18N.unsupported;
        return;
    }
    box.textContent = CARRY_I18N.comparing;
    const form = new FormData();
    form.append('file', selectedFiles[i]);
    form.append('version', selectedVersion());
    form.append('addHeadingNumbers', document.getElementById('add-heading-numbers-checkbox').checked);
    if (replaces) form.append('replaces', replaces);
    try {
        const res = canCompare(i) ? await fetch('/admin/documents/compare', { method: 'POST', headers: getCsrfHeaders(), body: form }) : await editionHint(i, { replaces });
        if (res.redirected || res.status === 403) throw new Error(VERSION_I18N.signedOut);
        if (!res.ok) throw new Error(await extractError(res));
        box.innerHTML = await res.text();
    } catch (e) {
        box.textContent = `${CARRY_I18N.failed} ${e.message || ''}`;
    }
}

async function compareFiles() {
    if (uploadSkips || !selectedVersion()) return;
    const btn = document.getElementById('compare-btn');
    btn.disabled = true;
    try {
        for (let i = 0; i < selectedFiles.length; i++) await compareFile(i, carryBox(i).dataset.replaces);
    } finally {
        btn.disabled = false;
    }
}

/** 이어받은 결과 — 올린 뒤에도 남아 있게 견준 결과가 있던 자리에 적는다. */
function showCarried(i, message) {
    const box = carryBox(i);
    if (!box) return;
    box.closest('tr').classList.remove('d-none');
    box.textContent = message;
}

/** 문서 행의 [파일 교체] — 파일을 고르면 그 문서를 바꿀 파일로 놓는다. */
function pickNewEdition(btn) {
    if (uploadSkips) {
        showToast(PAGE_I18N.uploadBusy, 'warning');
        return;
    }
    replaceTarget = { docId: btn.dataset.docId, version: btn.dataset.version };
    fileInput.value = '';
    fileInput.click();
}

document.getElementById('file-list-body').addEventListener('click', e => {
    const btn = e.target.closest('[data-carry]');
    if (!btn || uploadSkips) return;
    const i = Number(btn.closest('[id^=file-compare-]').id.slice('file-compare-'.length));
    compareFile(i, btn.dataset.carry === 'replace' ? btn.dataset.docId : '');
});
