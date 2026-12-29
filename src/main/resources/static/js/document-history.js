/* 문서 이력 다이얼로그(DOCUMENT_VERSION_DESIGN §8) — 본문은 서버 조각(fragments/doc-history), 여기서는 열고 되돌리기를 따라간다(followTask — admin-task.js).
   documents.html 이 쓴다. 문구는 HISTORY_I18N. */
let restoreRunning = false;

function openHistoryDialog(btn) {
    const body = document.getElementById('history-modal-body');
    body.textContent = PAGE_I18N.imagesLoading;
    bootstrap.Modal.getOrCreateInstance(document.getElementById('historyModal')).show();
    htmx.ajax('GET', `/admin/documents/${encodeURIComponent(btn.dataset.docId)}/history`, { target: '#history-modal-body', swap: 'innerHTML' });
}

async function restoreSnapshot(btn) {
    if (restoreRunning || !confirm(btn.dataset.confirm)) return;
    restoreRunning = true;
    const panel = document.getElementById('history-panel');
    const say = (kind, text) => {
        const box = document.createElement('div');
        box.className = 'alert small py-2 alert-' + kind;
        box.style.whiteSpace = 'pre-line';
        box.textContent = text;
        document.getElementById('history-task')?.replaceChildren(box);
    };
    panel.querySelectorAll('input, button').forEach(el => { el.disabled = true; });
    say('info', HISTORY_I18N.working);
    try {
        const response = await fetch(`/admin/document-history/${btn.dataset.id}/restore`, { method: 'POST', headers: getCsrfHeaders() });
        if (sessionEnded(response)) throw Object.assign(new Error(), { signedOut: true });
        const body = await response.json();
        if (!response.ok) throw new Error(body.detail || HISTORY_I18N.failed);
        say('success', await followTask(body.taskId, e => say('info', e.total ? `${e.message} (${e.done}/${e.total})` : HISTORY_I18N.working)));
        // 문서 id 가 바뀌었을 수 있어 이 창의 버튼은 다시 쓰지 않는다 — 목록에서 다시 연다
        htmx.ajax('GET', '/ui/documents/list', { target: '#doc-table-body', swap: 'outerHTML' });
    } catch (e) {
        say('danger', e.signedOut ? VERSION_I18N.signedOut : e.lost ? VERSION_I18N.lost : e.message || HISTORY_I18N.failed);
    } finally {
        restoreRunning = false;
    }
}
