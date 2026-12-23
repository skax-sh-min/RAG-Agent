/*
 * 문서 편집 화면과 /admin 의 청크 편집이 함께 쓰는 것 — 문구는 부르는 화면의 것이다.
 */

/**
 * 로그인이 끝난 뒤의 응답인가. 읽기는 로그인 화면으로 넘겨져 200 의 HTML 로 오고(그대로 JSON 으로 읽으면 "Unexpected token '<'" 가 화면에 나온다),
 * 쓰기는 이 화면의 CSRF 토큰이 함께 낡아 403 이다. 동시 로그인 수를 넘겨 밀려난 세션은 200 의 글자로 온다.
 */
function sessionEnded(response) {
    if (response.status === 403 || response.redirected && /\/login$/.test(new URL(response.url).pathname)) return true;
    return response.ok && response.status !== 204 && !/json/.test(response.headers.get('Content-Type') || '');
}
