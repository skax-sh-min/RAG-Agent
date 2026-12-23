/*
 * 문서 편집 화면과 /admin 의 청크 편집이 함께 쓰는 것 — 문구는 부르는 화면의 것이다.
 */

/**
 * 로그인이 끝난 뒤의 응답인가. 읽기는 로그인 화면으로 넘겨져 200 의 HTML 로 오고(그대로 JSON 으로 읽으면 "Unexpected token '<'" 가 화면에 나온다),
 * 쓰기는 이 화면의 CSRF 토큰이 함께 낡아 403 이다. 동시 로그인 수를 넘겨 밀려난 세션도 로그인 화면으로 넘겨진다.
 */
function sessionEnded(response) {
    if (response.status === 403 || response.redirected && /\/login$/.test(new URL(response.url).pathname)) return true;
    return response.ok && response.status !== 204 && !/json/.test(response.headers.get('Content-Type') || '');
}

/** 서버가 이만큼 답하지 않으면 그만 기다린다 — 앱을 다시 띄우는 시간보다는 길게. */
const TASK_LOST_MS = 40000;

/**
 * 저장 작업의 진행(SSE)을 끝까지 따라간다. 끝나면 서버가 남긴 말(없으면 빈 문자열), 실패하면 예외.
 *
 * 연결이 끊기면 브라우저가 스스로 다시 잇지만, 서버가 내려가 있거나 로그인 화면 같은 다른 답을 받으면 아무 말 없이 멈춘다. 그래서 끊길 때마다 상태를 직접
 * 물어본다. 저장이 끝났는지 알 수 없게 되면 예외에 lost 를, 로그인이 끝났으면 signedOut 을 달아 넘긴다.
 *
 * @param onStage 진행 단계가 바뀔 때마다 받는다
 */
function followTask(taskId, onStage) {
    const url = '/ui/documents/progress/' + taskId;
    return new Promise((ok, fail) => {
        let stream = null, lostAt = 0, timer = null, over = false;

        const settle = (how, value) => {
            over = true;
            clearTimeout(timer);
            stream.close();
            how(value);
        };
        const handle = e => {
            if (over) return;
            lostAt = 0;
            if (e.stage === 'done') settle(ok, e.message || '');
            else if (e.stage === 'unknown') settle(fail, Object.assign(new Error(e.message), { lost: true }));      // 앱이 다시 떠 작업을 잊었다
            else if (e.stage === 'error' || e.stage === 'cancelled') settle(fail, new Error(e.message));
            else if (e.stage !== 'running') onStage(e);
        };
        const ask = () => {
            timer = null;
            fetch(url + '/status').then(r => {
                if (sessionEnded(r)) return settle(fail, Object.assign(new Error('signed out'), { signedOut: true }));
                return r.json().then(e => {
                    handle(e);
                    if (!over && stream.readyState === EventSource.CLOSED) open();
                });
            }).catch(() => {
                if (over) return;
                if (Date.now() - lostAt > TASK_LOST_MS) settle(fail, Object.assign(new Error('lost'), { lost: true }));
                else timer = setTimeout(ask, 2000);
            });
        };
        const open = () => {
            stream = new EventSource(url);
            stream.addEventListener('progress', m => handle(JSON.parse(m.data)));
            stream.onerror = () => {
                if (over || timer) return;
                if (!lostAt) lostAt = Date.now();
                timer = setTimeout(ask, 1500);
            };
        };
        open();
    });
}
