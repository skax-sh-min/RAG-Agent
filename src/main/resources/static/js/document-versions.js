/*
 * 문서 관리 화면의 「버전」 카드 — 이름 바꾸기 · 문서 옮기기 다이얼로그(fragments/doc-versions).
 * 무엇이 바뀌는지와 할 수 없는 까닭은 서버가 정하고, 여기서는 열고 · 시작하고 · 진행을 따라간다(followTask — admin-task.js).
 * 문구는 documents.html 의 VERSION_I18N.
 */
let versionTaskRunning = false;
let versionTaskDone = false;

/** @param action rename | move   @param to 새 이름을 이미 받았으면(첫 버전 나누기) — 미리보기까지 바로 연다 */
function openVersionDialog(action, from, to) {
    const query = new URLSearchParams({ action, from, to: to || '' });
    htmx.ajax('GET', '/admin/versions/dialog?' + query, { target: '#version-modal-body', swap: 'innerHTML' }).then(() => {
        bootstrap.Modal.getOrCreateInstance(document.getElementById('versionModal')).show();
        if (to) htmx.trigger('#version-form', 'submit');
    });
}

async function startVersionTask(form) {
    if (versionTaskRunning) return;
    versionTaskRunning = true;
    const data = new FormData(form);                  // 잠그면 값이 실리지 않으므로 먼저 읽는다
    const plan = document.getElementById('version-plan');
    form.querySelectorAll('input, button').forEach(el => { el.disabled = true; });
    const say = (kind, text) => {
        const box = document.createElement('div');
        box.className = 'alert small py-2 mb-0 alert-' + kind;
        box.style.whiteSpace = 'pre-line';
        box.textContent = text;
        plan.replaceChildren(box);
    };
    say('info', VERSION_I18N.starting);
    try {
        const response = await fetch('/admin/versions/' + data.get('action'), { method: 'POST', headers: getCsrfHeaders(), body: data });
        if (sessionEnded(response)) throw Object.assign(new Error(), { signedOut: true });
        const body = await response.json();
        if (!response.ok) throw new Error(body.detail || VERSION_I18N.failed);
        const message = await followTask(body.taskId, e => say('info', `${e.message} (${e.done}/${e.total})`));
        versionTaskDone = true;
        say('success', message);
    } catch (e) {
        versionTaskDone = !!e.lost;                   // 끝났는지 모른다 — 닫을 때 지금의 상태를 다시 읽는다
        say('danger', e.signedOut ? VERSION_I18N.signedOut : e.lost ? VERSION_I18N.lost : e.message || VERSION_I18N.failed);
        form.querySelectorAll('input, button').forEach(el => { el.disabled = false; });
    } finally {
        versionTaskRunning = false;
    }
}

(() => {
    const modal = document.getElementById('versionModal');
    if (!modal) return;
    modal.addEventListener('hide.bs.modal', e => { if (versionTaskRunning) e.preventDefault(); });
    // 버전의 이름은 이 화면 여러 곳(업로드의 버전, 문서 목록, 거르기)에 있다
    modal.addEventListener('hidden.bs.modal', () => { if (versionTaskDone) location.reload(); });
})();
