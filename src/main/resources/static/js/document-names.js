/*
 * 문서 관리 화면의 이름 바꾸기 — 이름은 바로 바뀌고(PATCH …/display-name), 검색용 글은 뒤에서 다시 임베딩한다. 여기서는 그 작업을 따라가며
 * 진행을 한 줄로 보이고, 끝나면 목록을 다시 읽는다. 문구는 documents.html 의 NAME_I18N, 따라가기는 admin-task.js 의 followTask.
 */
let followedNameTask = null;

async function followNameTask(taskId) {
    if (!taskId || followedNameTask === taskId) return;      // 도는 작업에 더해졌으면 이미 보고 있다
    followedNameTask = taskId;
    const line = document.getElementById('name-task');
    const say = (kind, text, spinning) => {
        line.className = 'small px-3 py-2 border-bottom text-' + kind;
        line.style.whiteSpace = 'pre-line';
        line.textContent = text;
        if (spinning) {
            const spinner = document.createElement('span');
            spinner.className = 'spinner-border spinner-border-sm me-2';
            line.prepend(spinner);
        }
    };
    say('secondary', NAME_I18N.working, true);
    try {
        const message = await followTask(taskId, e => say('secondary', `${NAME_I18N.working} ${e.filename || ''} (${e.done}/${e.total})`, true));
        say('success', message);
    } catch (e) {
        say('danger', e.signedOut ? VERSION_I18N.signedOut : e.lost ? NAME_I18N.lost : e.message || NAME_I18N.failed);
    } finally {
        followedNameTask = null;
        htmx.ajax('GET', '/ui/documents/list', { target: '#doc-table-body', swap: 'outerHTML' });
    }
}

/** @param docId 없으면 옛 이름으로 남은 문서 전부 */
async function refreshDocNames(docId) {
    const data = new FormData();
    if (docId) data.set('docIds', docId);
    try {
        const response = await fetch('/admin/document-names/refresh', { method: 'POST', headers: getCsrfHeaders(), body: data });
        if (sessionEnded(response)) return showToast(VERSION_I18N.signedOut, 'danger');
        const body = await response.json();
        if (body.taskId) followNameTask(body.taskId);
        else htmx.ajax('GET', '/ui/documents/list', { target: '#doc-table-body', swap: 'outerHTML' });      // 그사이 끝났다
    } catch (e) {
        showToast(NAME_I18N.failed, 'danger');
    }
}

document.body.addEventListener('doc-name-task', e => followNameTask(e.detail.taskId));
