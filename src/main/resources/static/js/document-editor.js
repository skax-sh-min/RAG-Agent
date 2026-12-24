/*
 * 문서 편집 화면(docs/design/DOCUMENT_EDITOR_DESIGN.md).
 *
 * 규칙은 여기 두지 않는다 — 블록 읽기·쓰기, 청크를 어떻게 나누고 합칠지, 무엇을 저장할지는 전부 서버의 editor 패키지가 정한다(이 저장소에는
 * JS 테스트 하네스가 없다). 이 파일은 받은 블록을 그리고, 고친 블록을 모아 보낸다. 고친 글은 글자 조각 목록으로만 보내고 MD 로 쓰는 일은 서버가 한다. 문서 본문은 textContent 로만 넣는다.
 *
 * 큰 문서는 블록이 1만 개에 가까워 한 번에 그리지 않는다. 문서를 SEGMENT 개씩 자른 구간을 자리만 잡아 두고, 화면에 가까워지면 받아서 그린다.
 */
(function () {
    'use strict';

    const root = document.getElementById('doc-editor');
    if (!root) return;
    const T = window.EDITOR_TEXT || {};
    const $ = id => document.getElementById(id);
    const mid = $('ed-mid'), doc = $('ed-doc'), tocEl = $('ed-toc');
    const BASE = '/admin/documents/' + encodeURIComponent(root.dataset.docId) + '/edit';
    const SEGMENT = 120;
    const EST_BLOCK_PX = 44;
    /** 제목이 이보다 많으면 2단계까지만 펼친 채로 연다. */
    const MANY_HEADINGS = 300;
    /** 그림 설명의 글자 수 상한 — 서버의 값이다. */
    const MAX_CAPTION = +root.dataset.maxCaption;

    let outline = null;
    let segments = [];
    let tocLevel = 6;
    const tocOpen = new Set();

    function fmt(s) {
        const a = Array.prototype.slice.call(arguments, 1);
        return String(s || '').replace(/\{(\d+)}/g, (m, i) => a[i] === undefined ? m : a[i]);
    }

    function el(tag, cls, text) {
        const e = document.createElement(tag);
        if (cls) e.className = cls;
        if (text !== undefined) e.textContent = text;
        return e;
    }

    function status(text, cls) {
        const s = $('ed-status');
        s.textContent = text;
        s.className = 'ed-status' + (cls ? ' ' + cls : '');
    }

    /** 로그인이 끝났으면 그것을 알리고, 화면을 떠날 때처럼 조용히 멈춘다(부르는 쪽은 AbortError 를 흘려보낸다). */
    function guard(r) {
        if (!sessionEnded(r)) return r;
        signedOut();
        throw Object.assign(new Error(T.signedOut), { name: 'AbortError' });
    }

    function request(path, options) {
        return fetch(BASE + path, options).then(guard).then(r => {
            if (r.ok) return r.status === 204 ? null : r.json();
            return r.text().then(t => {
                const e = new Error(t && t.length < 400 && t.charAt(0) !== '<' && t.charAt(0) !== '{' ? t : T.failed + ' (' + r.status + ')');
                e.status = r.status;
                throw e;
            });
        });
    }

    // ── 블록 그리기 ──────────────────────────────────────────────────────────

    /** 글자 조각들을 부모에 붙인다. 줄바꿈은 <br> 로. */
    function putSpans(parent, spans) {
        (spans || []).forEach(s => {
            let node = document.createDocumentFragment();
            s.text.split('\n').forEach((line, i) => {
                if (i) node.appendChild(document.createElement('br'));
                if (line) node.appendChild(document.createTextNode(line));
            });
            const wrap = (tag, attr) => {
                const e = document.createElement(tag);
                if (attr) Object.keys(attr).forEach(k => { e.setAttribute(k, attr[k]); });
                e.appendChild(node);
                node = e;
            };
            if (s.c) wrap('code');
            // 편집 중 눌러서 나가 버리지 않게 주소는 href 가 아니라 data 로 둔다
            if (s.href) wrap('a', { 'data-href': s.href, title: s.href });
            if (s.i) wrap('i', s.mark ? { 'data-mark': s.mark } : null);
            if (s.b) wrap('b');
            if (s.u) wrap('u');
            parent.appendChild(node);
        });
        return parent;
    }

    function indentOf(prefix) {
        const m = /^\s*/.exec(prefix || '');
        return Math.min(6, Math.floor(m[0].replace(/\t/g, '    ').length / 2));
    }

    function figure(image) {
        const f = el('div', 'ed-fig');
        f.dataset.pic = image.index;
        const ext = (image.path.split('.').pop() || '').toLowerCase();
        if (image.unconvertible || ['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp'].indexOf(ext) < 0) {
            f.appendChild(el('div', 'ed-fig-none', '📎 ' + image.path + ' (' + T.noPreview + ')'));
        } else {
            const img = el('img');
            img.loading = 'lazy';
            img.alt = T.image;          // 설명은 바로 아래에 글로 있다
            img.onerror = () => img.replaceWith(el('div', 'ed-fig-none', fmt(T.imageMissing, image.path)));
            img.src = image.url;
            f.appendChild(img);
        }
        f.appendChild(el('p', 'ed-cap' + (image.description ? '' : ' none'), image.description || T.noCaption));
        return f;
    }

    function body(b) {
        if (b.md) return mdEditor(b);
        switch (b.type) {
            case 'HEADING': {
                const h = putSpans(el('div', 'ed-h ed-h' + b.level), b.spans);
                h.setAttribute('role', 'heading');
                h.setAttribute('aria-level', b.level);
                return h;
            }
            case 'PAGE':
                return el('div', 'ed-page', fmt(T.page, b.page));
            case 'RULE':
                return el('hr');
            case 'IMAGE': {
                const f = figure(b.image);
                f.tabIndex = -1;
                f.setAttribute('role', 'group');
                f.setAttribute('aria-label', T.image);
                return f;
            }
            case 'CODE':
                if (b.rich) return el('pre', 'ed-code', b.code);
                break;
            case 'TABLE':
                if (b.rich) return table(b);
                break;
            case 'LIST':
                if (b.rich) {
                    const list = el('div', 'ed-list');
                    b.items.forEach(it => {
                        const row = el('div', 'ed-item');
                        row.style.setProperty('--in', indentOf(it.prefix));
                        const mark = it.prefix.trim();
                        row.appendChild(el('span', 'ed-mark', /^[-*+]$/.test(mark) ? '•' : mark));
                        row.appendChild(putSpans(el('div', 'ed-text'), it.spans));
                        list.appendChild(row);
                    });
                    return list;
                }
                break;
            case 'QUOTE':
                if (b.rich) return putSpans(el('blockquote', 'ed-quote ed-text'), b.spans);
                break;
            case 'PARAGRAPH':
                if (b.rich) return putSpans(el('div', 'ed-p ed-text'), b.spans);
                break;
        }
        // 바로 고칠 수 없는 모양은 다른 화면과 같은 마크다운 렌더로 보인다(살균기가 없으면 평문)
        const raw = el('div', 'ed-raw markdown-body');
        renderMarkdownWithImageMarkers(raw, b.raw);
        return raw;
    }

    function table(b) {
        const wrap = el('div', 'ed-tw');
        const t = el('table');
        b.rows.forEach((row, r) => {
            const tr = el('tr');
            row.forEach(c => {
                const x = el(r ? 'td' : 'th', 'ed-text');
                putSpans(x, c.spans);
                c.images.forEach(i => { if (!i.gone) x.appendChild(figure(i)); });
                x.dataset.cell = '1';
                if (!c.rich) x.tabIndex = -1;       // 글자로 고치지 않는 칸도 고를 수 있게
                tr.appendChild(x);
            });
            t.appendChild(tr);
        });
        wrap.appendChild(t);
        return wrap;
    }

    function blockEl(b) {
        const e = el('div', 'ed-b' + (b.locked ? ' locked' : '') + (b === cur ? ' cur' : ''));
        e.dataset.i = b.index;
        e.edBlock = b;
        e.appendChild(el('i', 'ed-g'));
        e.appendChild(body(b));
        arm(e, b);
        return e;
    }

    // ── 구간 ────────────────────────────────────────────────────────────────

    const io = new IntersectionObserver(entries => {
        entries.forEach(x => { if (x.isIntersecting) load(x.target.edSegment); });
    }, { root: mid, rootMargin: '1200px 0px' });

    function buildSegments() {
        doc.textContent = '';
        segments = [];
        for (let from = 0; from < outline.blocks; from += SEGMENT) {
            const s = { from: from, to: Math.min(outline.blocks, from + SEGMENT), blocks: null, loading: null, el: el('div', 'ed-seg') };
            s.el.edSegment = s;
            s.el.style.minHeight = (s.to - s.from) * EST_BLOCK_PX + 'px';
            segments.push(s);
            doc.appendChild(s.el);
            io.observe(s.el);
        }
    }

    function load(s) {
        if (s.blocks) return Promise.resolve(s);
        if (s.loading) return s.loading;
        s.loading = request('/blocks?token=' + outline.token + '&from=' + s.from + '&to=' + s.to).then(blocks => {
            blocks.forEach(b => {
                b.was = b.raw;          // 받은 그대로의 MD — 바뀌었는지와 초안을 얹을 자리를 가린다
                uidOf(b);
                if (b.type === 'TABLE' && b.rich) asTable(b);
                if (b.type === 'IMAGE') b.base = b.image;       // 초안을 얹을 때 쓰는 받은 그대로의 그림
            });
            s.blocks = blocks;
            io.unobserve(s.el);
            draw(s);
            return s;
        }).catch(e => {
            s.loading = null;
            if (e.name === 'AbortError') throw e;
            s.el.textContent = '';
            const box = el('div', 'ed-lock', e.message + ' ');
            const b = el('button', 'btn btn-sm btn-outline-secondary', e.status === 409 ? T.reload : T.retry);
            b.type = 'button';
            b.onclick = () => e.status === 409 ? reopen(Math.floor(currentBlock()), setAside()) : load(s);
            box.appendChild(b);
            s.el.appendChild(box);
            throw e;
        });
        return s.loading;
    }

    function draw(s) {
        s.el.textContent = '';
        s.el.style.minHeight = '';
        let at = s.from, k = 0;
        s.blocks.forEach(b => {
            // 새 블록의 번호는 앞 원래 블록과 다음 사이의 소수 — 목차와 이동이 같은 번호를 쓴다
            if (b.isNew) b.index = at + (++k) / 10000;
            else { at = b.index; k = 0; }
            b.el = null;
            if (b.gone) return;
            b.el = blockEl(b);
            s.el.appendChild(b.el);
        });
        if (cur && s.blocks.some(b => b.uid === cur.uid)) cur = s.blocks.find(b => b.uid === cur.uid && !b.gone) || null;
        borders(s);
    }

    /** 청크 경계와 어긋난 구간의 안내를 블록 사이에 끼운다 — 블록 자체는 다시 그리지 않는다. */
    function borders(s) {
        const from = document.activeElement && document.activeElement.closest('.ed-lock');
        const held = from && s.el.contains(from) ? [from.dataset.region, document.activeElement.dataset.fix] : null;       // 누른 단추 — 다시 그린 뒤 초점을 돌려준다
        const inReport = document.activeElement && document.activeElement.closest('.ed-report') && s.el.contains(document.activeElement) ? document.activeElement : null;
        s.el.querySelectorAll(':scope > .ed-cb, :scope > .ed-lock, :scope > .ed-report').forEach(e => e.remove());
        s.blocks.forEach(b => { if (b.el) { b.kind = null; b.el.firstChild.className = 'ed-g'; } });
        const mark = (b, no, len, kind, inside) => {
            if (!b || !b.el) return;
            const k = kind && kind !== 'SAME' ? kind : null;
            const m = el('div', 'ed-cb' + (inside ? ' inside' : '') + (k ? ' ' + KIND(k) : ''),
                (inside ? fmt(T.chunkInside, no) : fmt(T.chunk, no, len.toLocaleString())) + (k ? ' · ' + T.kind[k] : ''));
            b.el.before(m);
            b.starts = { kind: k, inside: inside };
        };
        s.blocks.forEach(b => { b.starts = null; });
        if (plan && !plan.problem) {
            const mine = new Set(s.blocks);
            plan.borders.forEach(c => {
                const b = plan.byAnchor[c.anchor];
                if (b && mine.has(b)) mark(b, c.no, c.length, c.kind, c.inside);
            });
            // 바뀐 청크의 블록들에 왼쪽 띠를 — 경계에서 다음 경계까지
            let kind = null;
            s.blocks.forEach(b => {
                if (b.starts) kind = b.starts.kind;
                if (b.el && kind) { b.kind = kind; b.el.firstChild.className = 'ed-g ' + KIND(kind); }
            });
        } else {
            const first = s.blocks.find(b => !b.isNew), last = s.blocks.filter(b => !b.isNew).pop();
            if (first) outline.chunks.forEach(c => {
                if (c.line < first.id || c.line >= last.end) return;
                const b = s.blocks.find(x => !x.isNew && c.line < x.end);
                mark(b, c.no + 1, c.length, null, c.line > b.id);
            });
        }
        outline.diverged.forEach(d => {
            if (d.block >= outline.blocks) {        // 문서 끝에 있어야 할 청크 — 뒤에 블록이 없다
                if (s === segments[segments.length - 1]) s.el.appendChild(regionBox(d));
                return;
            }
            const b = s.blocks.find(x => x.index === d.block);
            if (b && b.el) b.el.before(regionBox(d));
        });
        reports.forEach(r => {
            if (r.block < 0 || segmentOf(r.block) !== s) return;
            const b = s.blocks.find(x => !x.isNew && x.index >= r.block && x.el);      // 그 블록을 지웠으면 다음 블록 위에
            if (b) b.el.before(reportBox(r));
            else s.el.appendChild(reportBox(r));
        });
        if (inReport && inReport.isConnected) inReport.focus({ preventScroll: true });
        const again = held && s.el.querySelector('.ed-lock[data-region="' + held[0] + '"] [data-fix="' + held[1] + '"]');
        if (again) again.focus({ preventScroll: true });
    }

    // ── 청크와 MD 가 다른 구간 ───────────────────────────────────────────────────
    //
    // 어느 쪽으로 맞출지는 처리 방법(choices)에 r번호 로 담아 편집과 함께 보낸다 — 계획·저장·취소가 같은 길을 탄다.

    const isRegion = k => k.charAt(0) === 'r';
    const NUMBERS = 'num';              // 제목 번호를 다시 매기기로 했다 — 이것도 처리 방법에 담아 보낸다
    /** 글을 고치지 않았어도 저장할 것이 있는 처리 방법인가. */
    const acts = k => isRegion(k) || k === NUMBERS;
    const resolving = () => Object.keys(choices).some(acts);
    let regionOpen = new Set();         // 차이를 펴 둔 구간
    let regionData = {};                // 받아 둔 차이
    let regionAt = null;                // [다음 곳 보기] 로 마지막에 간 구간

    function regionBox(d) {
        const how = choices['r' + d.index] || '';
        const kind = d.blocks === 0 ? 'noMd' : d.chunks === 0 ? 'noChunk' : 'both';
        const box = el('div', 'ed-lock');
        box.dataset.region = d.index;
        box.appendChild(el('p', 'mb-2', fmt(T.region[kind].text, d.chunks)));
        if (outline.state !== 'OK') return box;
        const row = el('div', 'ed-fix');
        const add = (fix, text, on, run) => {
            const b = el('button', 'btn btn-sm ' + (on ? 'btn-primary' : 'btn-outline-secondary'), text);
            b.type = 'button';
            b.dataset.fix = fix;
            b.disabled = !canEdit();
            b.onclick = run;
            row.appendChild(b);
            return b;
        };
        const open = regionOpen.has(d.index);
        if (kind !== 'noChunk') add('diff', open ? T.region.hide : T.region.show, false, () => toggleDiff(d)).setAttribute('aria-expanded', open);
        ['', 'md', 'chunks'].forEach(x => {
            add('to-' + x, x ? T.region[kind][x] : T.region.keep, how === x, () => fixRegion([d], x)).setAttribute('aria-pressed', how === x);
        });
        box.appendChild(row);
        if (how) box.appendChild(el('p', 'mt-2 mb-0', fmt(T.region[kind][how + 'Help'], d.chunks)));
        if (open) box.appendChild(diffView(d));
        return box;
    }

    function fixRegion(list, how) {
        if (!canEdit()) return;
        list.forEach(d => { if (how) choices['r' + d.index] = how; else delete choices['r' + d.index]; });
        segments.forEach(s => { if (s.blocks) borders(s); });
        chosen();
        drawRegions();
    }

    /** 처리 방법을 바꿨다 — 곧바로 계획을 다시 받는다. */
    function chosen() {
        clearTimeout(planTimer);
        dirty = collect().moved.length > 0 || resolving();
        if (dirty) status(T.dirty, 'dirty');
        askPlan();
    }

    /** 오른쪽 칸의 제목 번호 — 어긋난 번호가 있을 때만 보인다. 누르면 계획에 넣어 바뀔 청크를 보이고, 저장해야 실제로 바뀐다. */
    function drawNumbers() {
        const on = NUMBERS in choices, known = plan && !plan.problem;
        const wrong = known ? plan.misnumbered : outline ? outline.misnumbered : 0;
        $('ed-numbers').hidden = !outline || outline.state !== 'OK' || !on && !wrong;
        $('ed-numbers-text').textContent = !on ? fmt(T.numbers.wrong, wrong)
            : [known && plan.renumbered ? fmt(T.numbers.on, plan.renumbered) : '', known && wrong ? fmt(T.numbers.left, wrong) : ''].filter(Boolean).join(' ');
        const b = $('ed-renumber');
        b.textContent = on ? T.numbers.keep : T.numbers.fix;
        b.disabled = !canEdit();
    }

    $('ed-renumber').addEventListener('click', () => {
        if (!canEdit()) return;
        if (NUMBERS in choices) delete choices[NUMBERS];
        else choices[NUMBERS] = 'fix';
        chosen();
    });

    const redrawRegion = d => segments.forEach(s => { if (s.blocks && s.el.querySelector('.ed-lock[data-region="' + d.index + '"]')) borders(s); });

    function toggleDiff(d) {
        if (!regionOpen.delete(d.index)) regionOpen.add(d.index);
        redrawRegion(d);
        if (!regionOpen.has(d.index) || regionData[d.index]) return;
        const token = outline.token;
        request('/region?token=' + token + '&index=' + d.index).then(r => {
            if (token !== outline.token) return;
            regionData[d.index] = r;
            redrawRegion(d);
        }).catch(e => {
            regionOpen.delete(d.index);
            redrawRegion(d);
            if (e.name !== 'AbortError') showToast(e.message, 'danger');
        });
    }

    function diffView(d) {
        const data = regionData[d.index];
        if (!data) return el('p', 'ed-note', T.loading);
        const view = el('div', 'ed-diff');
        [[T.region.mdSide, data.md], [T.region.chunkSide, data.chunk]].forEach(p => {
            const side = el('div', 'ed-diff-side');
            side.appendChild(el('div', 'ed-diff-head', p[0]));
            p[1].forEach(r => {
                const line = el('div', r.mark ? 'rv-' + r.mark : '');
                r.segs.forEach(x => line.appendChild(el('span', x.changed ? 'rv-ch' : '', x.text)));
                if (!line.textContent) line.textContent = '\u00a0';
                side.appendChild(line);
            });
            view.appendChild(side);
        });
        return view;
    }

    /** 오른쪽 칸의 요약 — 몇 곳이 다르고 몇 곳을 맞추기로 했나. */
    function drawRegions() {
        const n = outline ? outline.diverged.length : 0;
        $('ed-regions').hidden = !n || outline.state !== 'OK';
        if (!n) return;
        $('ed-regions-text').textContent = fmt(T.region.count, n, Object.keys(choices).filter(isRegion).length);
        $('ed-regions').querySelectorAll('[data-all]').forEach(b => { b.disabled = !canEdit(); });
    }

    $('ed-regions').addEventListener('click', e => {
        const b = e.target.closest('button');
        if (!b || !outline) return;
        if (b.dataset.all !== undefined) return fixRegion(outline.diverged, b.dataset.all);
        // 처음에는 지금 보는 곳 다음부터, 그다음부터는 차례로
        const at = currentBlock();
        regionAt = regionAt === null ? Math.max(0, outline.diverged.findIndex(d => d.block > at)) : (regionAt + 1) % outline.diverged.length;
        const d = outline.diverged[regionAt];
        goBox(d.block, s => s.el.querySelector('.ed-lock[data-region="' + d.index + '"]'));
    });

    /** 블록 위에 끼운 상자로 옮겨 간다. */
    function goBox(block, find) {
        load(segmentOf(Math.min(block, outline.blocks - 1))).then(s => {
            const show = () => {
                const box = find(s);
                if (box && box.isConnected) mid.scrollTop += box.getBoundingClientRect().top - mid.getBoundingClientRect().top - 40;
            };
            show();
            // 위쪽 구간이 뒤늦게 그려지면 자리가 밀린다 — 다 그려진 뒤 한 번 더 맞춘다
            Promise.all([segments[segments.indexOf(s) - 1], segments[segments.indexOf(s) + 1]].filter(Boolean).map(load)).then(show, () => {});
        }, () => {});
    }

    // ── 열린 신고 ─────────────────────────────────────────────────────────────
    //
    // 신고는 표시일 뿐이다 — 고쳐 저장해도 저절로 닫히지 않는다. 어느 청크에 보일지는 서버가 정한다(ReportPlaces).

    let reports = [];

    /** 신고 상자 — 한 번 만들어 계속 쓴다. 경계를 다시 그릴 때 치던 반려 사유가 사라지지 않게. */
    function reportBox(r) {
        if (r.box) return r.box;
        const box = r.box = el('section', 'ed-report');
        box.setAttribute('aria-label', T.report.title);
        const button = (cls, text, run) => {
            const b = el('button', 'btn btn-sm ' + cls, text);
            b.type = 'button';
            b.onclick = run;
            return b;
        };
        box.appendChild(el('p', 'ed-report-head', T.report.title + (r.no ? ' · ' + fmt(T.report.chunk, r.no) : '') + (r.name ? ' · ' + r.name : '')));
        r.reports.forEach(x => {
            const item = el('div', 'ed-report-item');
            const top = el('div', 'top');
            top.appendChild(el('span', 'ed-tag k-gone', x.reason));
            top.appendChild(el('span', 'len', formatLocalTime(x.at, 'minute')));
            if (x.changed && r.no) top.appendChild(el('span', 'ed-tag k-edit', T.report.changed));
            item.appendChild(top);
            item.appendChild(el('p', 'say', x.comment));
            if (x.question) item.appendChild(el('p', 'ed-note', fmt(T.report.question, x.question)));
            box.appendChild(item);
        });
        if (r.moved || !r.no) box.appendChild(el('p', 'ed-note', r.moved ? T.report.moved : T.report.lost));
        const row = el('div', 'ed-fix mt-2'), form = el('form', 'ed-report-form mt-2');
        const reason = el('input', 'form-control form-control-sm');
        reason.placeholder = T.report.reason;
        reason.setAttribute('aria-label', T.report.reason);
        const ask = on => { form.hidden = !on; row.hidden = on; if (on) reason.focus(); };
        row.appendChild(button('btn-success', T.report.resolve, () => closeReport(r, null)));
        row.appendChild(button('btn-outline-secondary', T.report.reject, () => ask(true)));
        const send = button('btn-danger', T.report.reject, null);
        send.type = 'submit';
        form.append(reason, send, button('btn-outline-secondary', T.report.cancel, () => ask(false)));
        form.hidden = true;
        form.addEventListener('submit', e => {
            e.preventDefault();
            if (reason.value.trim()) closeReport(r, reason.value.trim());
            else { showToast(T.report.needReason, 'warning'); reason.focus(); }
        });
        reason.addEventListener('keydown', e => { if (e.key === 'Escape' && !e.isComposing) { e.stopPropagation(); ask(false); } });
        // 여기서 치는 글은 문서의 수정이 아니다
        ['beforeinput', 'input', 'paste', 'compositionstart', 'compositionend'].forEach(n => box.addEventListener(n, e => e.stopPropagation()));
        box.append(row, form);
        return box;
    }

    /** @param reason 반려 사유, 처리 완료면 null */
    function closeReport(r, reason) {
        if (busy || !reason && dirty && !confirm(T.report.unsaved)) return;
        const buttons = r.box.querySelectorAll('button');
        buttons.forEach(b => { b.disabled = true; });
        fetch('/admin/chunk-reports/chunks/' + encodeURIComponent(r.chunkId) + '/' + (reason ? 'reject' : 'resolve'), {
            method: 'POST',
            headers: Object.assign({ 'Content-Type': 'application/json' }, getCsrfHeaders()),
            body: JSON.stringify(reason ? { reason: reason } : {})
        }).then(guard).then(x => {
            if (!x.ok && x.status !== 409) throw new Error(T.report.failed);
            reports = reports.filter(y => y !== r);
            r.box.remove();
            drawReports();
            drawToc();
            showToast(x.status === 409 ? T.report.already : reason ? T.report.rejected : T.report.resolved, x.status === 409 ? 'info' : 'success');
        }).catch(e => {
            if (e.name === 'AbortError') return;
            buttons.forEach(b => { b.disabled = false; });
            showToast(T.report.failed, 'danger');
        });
    }

    const goReport = r => goBox(r.block, () => r.box);

    /** 오른쪽 칸의 목록 — 누르면 그 자리로 간다. 문서에 자리가 없는 신고는 여기서 바로 처리한다. */
    function drawReports() {
        $('ed-reports').hidden = !reports.length;
        $('ed-reports-title').textContent = fmt(T.report.count, reports.reduce((n, r) => n + r.reports.length, 0));
        const list = $('ed-reports-list');
        list.textContent = '';
        reports.forEach(r => {
            if (r.block < 0) { list.appendChild(reportBox(r)); return; }
            const card = el('div', 'ed-card'), c = el('button', 'go'), top = el('span', 'top');
            c.type = 'button';
            top.appendChild(el('span', 'ed-tag k-gone', r.reports[0].reason));
            top.appendChild(el('b', '', r.name));
            top.appendChild(el('span', 'len', fmt(T.report.chunk, r.no)));
            c.appendChild(top);
            c.appendChild(el('span', 'why', r.reports[0].comment + (r.reports.length > 1 ? ' ' + fmt(T.report.more, r.reports.length - 1) : '')));
            c.onclick = () => goReport(r);
            card.appendChild(c);
            list.appendChild(card);
        });
    }

    const segmentOf = i => segments[Math.floor(Math.floor(i) / SEGMENT)];

    function blockAt(i) {
        const s = segmentOf(i);
        return s && s.blocks ? s.blocks.find(b => b.index === i) : null;
    }

    function go(i, flash) {
        const s = segmentOf(i);
        if (!s) return;
        load(s).then(() => {
            const b = blockAt(i);
            if (!b || !b.el) return;
            const put = () => { mid.scrollTop += b.el.getBoundingClientRect().top - mid.getBoundingClientRect().top - 70; };
            put();
            // 위쪽 구간이 뒤늦게 그려지면 자리가 밀린다 — 다 그려진 뒤 한 번 더 맞춘다
            Promise.all([segments[segments.indexOf(s) - 1], segments[segments.indexOf(s) + 1]].filter(Boolean).map(load)).then(put, () => {});
            if (flash) {
                b.el.classList.add('flash');
                setTimeout(() => b.el.classList.remove('flash'), 1600);
            }
        }, () => {});
    }

    /** 지금 화면 위쪽에 보이는 블록 번호. */
    function currentBlock() {
        const top = mid.getBoundingClientRect().top + 90;
        let at = 0;
        for (const s of segments) {
            const r = s.el.getBoundingClientRect();
            if (r.top > top) break;
            at = s.from;
            if (r.bottom < top || !s.blocks) continue;
            for (const b of s.blocks) {
                if (!b.el) continue;
                if (b.el.getBoundingClientRect().top > top) break;
                at = b.index;
            }
        }
        return at;
    }

    // ── 제목 목록 ────────────────────────────────────────────────────────────

    /** 지금의 제목들 — 받아 둔 구간은 고친 모습에서, 아직 안 받은 구간은 처음 받은 목록에서. */
    function headings() {
        const out = [];
        segments.forEach(s => {
            if (s.blocks) live(s).forEach(b => { if (b.type === 'HEADING' && b.rich) out.push({ block: b.index, level: b.level, text: plainOf(b.spans), kind: b.kind }); });
            else outline.headings.forEach(h => { if (h.block >= s.from && h.block < s.to) out.push(h); });
        });
        return out;
    }

    function drawToc() {
        const q = $('ed-toc-q').value.trim().toLowerCase();
        tocEl.textContent = '';
        const path = [];                    // 지금까지의 상위 제목들: {level, shown, key}
        const frag = document.createDocumentFragment();
        const heads = headings();
        const seen = heads.map(h => {
            while (path.length && path[path.length - 1].level >= h.level) path.pop();
            const up = path[path.length - 1];
            const shown = q ? h.text.toLowerCase().includes(q) : h.level <= tocLevel || !!up && up.shown && tocOpen.has(up.key);
            path.push({ level: h.level, shown: shown, key: h.block });
            return shown;
        });
        heads.forEach((h, k) => {
            if (!seen[k]) return;
            const a = el('a', h.level > 2 ? 'deep' : '');
            a.href = '#';
            a.dataset.block = h.block;
            a.style.setProperty('--d', h.level - 1);
            const next = heads[k + 1];
            const folds = !q && next && next.level > h.level && next.level > tocLevel;
            if (folds) {
                const t = el('button', 'ed-fold', tocOpen.has(h.block) ? '▾' : '▸');
                t.type = 'button';
                t.title = T.expand;
                t.setAttribute('aria-expanded', tocOpen.has(h.block));
                a.appendChild(t);
            } else if (!q && h.level >= tocLevel) {
                a.appendChild(el('span', 'ed-fold'));       // 접는 표시가 없는 제목도 글의 시작을 맞춘다
            }
            a.title = h.text;
            a.appendChild(el('span', 't', h.text || T.emptyHeading));
            // 접힌 아래 제목에 있는 표시는 보이는 위 제목이 대신 단다. 찾는 중에는 보이는 제목이 이어지지 않으므로 자기 자리만 본다
            const below = q ? k + 1 : seen.indexOf(true, k + 1);
            const end = below > 0 && below < heads.length ? heads[below].block : outline.blocks;
            if (outline.diverged.some(d => d.block >= h.block && d.block < end)) {
                const dot = el('span', 'ed-dot k-follow');
                dot.title = T.divergedDot;
                a.appendChild(dot);
            } else if (h.kind) {
                const dot = el('span', 'ed-dot ' + KIND(h.kind));
                dot.title = T.kind[h.kind];
                a.appendChild(dot);
            }
            if (reports.some(r => r.block >= h.block && r.block < end)) {
                const flag = el('i', 'bi bi-flag-fill k-gone ed-flag');
                flag.title = T.report.title;
                a.appendChild(flag);
            }
            frag.appendChild(a);
        });
        if (!frag.childNodes.length) frag.appendChild(el('p', 'ed-note px-2', T.noHeadings));
        tocEl.appendChild(frag);
        spy();
    }

    function spy() {
        if (!outline) return;
        const at = currentBlock();
        let on = null;
        tocEl.querySelectorAll('a').forEach(a => { if (+a.dataset.block <= at) on = a; });
        tocEl.querySelectorAll('a.on').forEach(a => { if (a !== on) a.classList.remove('on'); });
        if (on && !on.classList.contains('on')) {
            on.classList.add('on');
            on.scrollIntoView({ block: 'nearest' });
        }
    }

    function setLevel(n) {
        tocLevel = n;
        root.querySelectorAll('[data-level]').forEach(b => b.setAttribute('aria-pressed', +b.dataset.level === n));
    }

    tocEl.addEventListener('click', e => {
        const a = e.target.closest('a');
        if (!a) return;
        e.preventDefault();
        const i = +a.dataset.block;
        if (e.target.closest('.ed-fold')) {
            if (!tocOpen.delete(i)) tocOpen.add(i);
            drawToc();
            return;
        }
        $('ed-left').classList.remove('open');
        go(i);
    });
    root.querySelector('.ed-levels').addEventListener('click', e => {
        const b = e.target.closest('[data-level]');
        if (!b) return;
        setLevel(+b.dataset.level);
        tocOpen.clear();
        drawToc();
    });
    $('ed-toc-q').addEventListener('input', drawToc);
    $('ed-open-toc').addEventListener('click', () => $('ed-left').classList.toggle('open'));
    let spying = false;
    mid.addEventListener('scroll', () => {
        if (spying) return;
        spying = true;
        requestAnimationFrame(() => { spying = false; spy(); });
    });
    $('ed-show-chunks').addEventListener('change', e => doc.classList.toggle('show-chunks', e.target.checked));

    // ── 찾기 ────────────────────────────────────────────────────────────────

    const findList = $('ed-find-list');
    $('ed-find').addEventListener('submit', e => {
        e.preventDefault();
        const q = $('ed-find-q').value.trim();
        if (!q || !outline) return;
        request('/find?token=' + outline.token + '&q=' + encodeURIComponent(q)).then(found => {
            findList.textContent = '';
            found.forEach(f => {
                const b = el('button', '', f.text);
                b.type = 'button';
                b.dataset.block = f.block;
                findList.appendChild(b);
            });
            if (!found.length) findList.appendChild(el('p', 'ed-note m-2', T.findNone));
            if (found.length >= 200) findList.appendChild(el('p', 'ed-note m-2', fmt(T.findMany, found.length)));
            findList.hidden = false;
        }).catch(x => { if (x.name !== 'AbortError') showToast(x.message, 'danger'); });
    });
    findList.addEventListener('click', e => {
        const b = e.target.closest('button');
        if (b) go(+b.dataset.block, true);
    });
    document.addEventListener('click', e => { if (!e.target.closest('#ed-find')) findList.hidden = true; });
    document.addEventListener('keydown', e => {
        if (e.key === 'Escape') {
            findList.hidden = true;
            $('ed-left').classList.remove('open');
        }
    });

    // ── 편집 상태 ─────────────────────────────────────────────────────────────
    //
    // 구간(segment)의 blocks 가 문서의 지금 모습이다. 원래 블록은 지워도 목록에 남겨 둔다(gone) — 새 블록이 "어느 원래 블록 뒤"인지로 자리를 말하기
    // 때문이다. 글자를 치는 동안에는 화면을 다시 그리지 않는다(한글 조합이 깨진다). 구조가 바뀔 때만 그 구간을 다시 그린다.

    let plan = null;            // 마지막으로 받은 저장 계획
    let planned = null;         // 그 계획을 받을 때 보낸 수정
    let choices = {};           // 청크마다 고른 처리 방법 {이름: 방법} — 자동은 담지 않는다. 지킬 수 있는지는 서버가 정한다
    const FEW_FOLLOWERS = 6;
    let followOpen = false;     // 따라 바뀌는 청크 목록을 펴 두었나
    let planSeq = 0;
    let planTimer = null;
    let cur = null;             // 고른 블록
    let cell = null;            // 고른 표 칸 {uid, r, c} — r 0 은 머리글
    let pic = 0;                // 고른 칸 안의 몇째 그림
    let caption = null;         // 설명을 고치는 중인 그림 {uid, r, c, i, b, was}
    const unsaid = {};          // 너무 길어 적용하지 못한 설명 — 그 그림을 다시 고치면 이어서 줄인다
    let uploading = false;
    let undoStack = [], redoStack = [];
    let typing = null;          // 이어서 치는 중인 블록 — 한 번에 되돌린다
    let typingTimer = null;
    let composing = false;
    let busy = false;
    let blocked = false;        // 문서가 그사이 바뀌어 더 진행할 수 없다
    let newSeq = 0;
    let dirty = false;

    const canEdit = () => !!outline && outline.state === 'OK' && !busy && !blocked && !uploading;
    const live = s => s.blocks.filter(b => !b.gone);
    const segOf = b => segments.find(s => s.blocks && s.blocks.includes(b));
    const editable = b => !b.locked && b.type !== 'PAGE';
    const isText = b => b.rich && !b.md && ['HEADING', 'PARAGRAPH', 'QUOTE'].includes(b.type);
    const uidOf = b => b.uid || (b.uid = 'b' + b.id);
    const isTable = b => b.rich && !b.md && b.type === 'TABLE';

    function fresh(type, o) {
        return Object.assign({ uid: 'n' + (++newSeq), isNew: true, type: type, level: 0, rich: true, spans: [], items: null, code: null, raw: null, locked: false }, o || {});
    }

    /** 화면의 글을 조각 목록으로 — putSpans 의 반대. */
    function readSpans(node) {
        const out = [];
        const push = (text, st) => { if (text) out.push(Object.assign({ text: text }, st)); };
        (function walk(n, st) {
            n.childNodes.forEach(c => {
                if (c.nodeType === 3) return push(c.data.replace(/\u00a0/g, ' '), st);
                if (c.nodeType !== 1) return;
                if (c.nodeName === 'BR') return push('\n', st);
                const s = Object.assign({}, st);
                switch (c.nodeName) {
                    case 'B': case 'STRONG': s.b = true; break;
                    case 'I': case 'EM': s.i = true; s.mark = c.dataset.mark || null; break;
                    case 'U': s.u = true; break;
                    case 'CODE': s.c = true; break;
                    case 'A': s.href = c.dataset.href || null; break;
                    case 'DIV': case 'P': if (out.length && !/\n$/.test(out[out.length - 1].text)) push('\n', st); break;
                }
                walk(c, s);
            });
        })(node, { b: false, i: false, u: false, c: false, href: null, mark: null });
        // 줄 끝의 <br> 은 커서 자리로 브라우저가 넣는 것이다
        while (out.length && /\n$/.test(out[out.length - 1].text)) {
            const l = out.pop();
            const t = l.text.replace(/\n$/, '');
            if (t) { l.text = t; out.push(l); break; }
        }
        return out;
    }

    const plainOf = spans => (spans || []).map(s => s.text).join('');

    // 표의 칸은 원래 어느 칸이었는지(row·col, 새 칸은 -1)를 들고 다닌다 — 손대지 않은 칸은 그 이름만 보내고 글은 서버가 원문에서 옮긴다.

    /** 받은 표에 칸마다의 이름을 붙인다. base 는 받은 그대로의 칸들(초안을 얹을 때 쓴다). */
    function asTable(b) {
        b.rows = b.rows.map((row, r) => row.map((c, k) => Object.assign({}, c, { row: r, col: k, edited: false })));
        b.cols = b.rows[0].map((c, k) => k);
        b.base = b.rows;
    }

    const blankCell = () => ({ row: -1, col: 0, spans: [], rich: true, images: [], edited: false });
    const cellsOf = b => [...b.el.querySelectorAll('tr')].map(tr => [...tr.children]);

    /** 같은 모양끼리 이은 조각 — 화면에서 읽은 글과 받은 글을 견준다. */
    function joined(spans) {
        const out = [];
        (spans || []).forEach(s => {
            const x = { text: s.text, b: !!s.b, i: !!s.i, u: !!s.u, c: !!s.c, href: s.href || null, mark: s.mark || null };
            const l = out[out.length - 1];
            if (l && ['b', 'i', 'u', 'c', 'href', 'mark'].every(k => l[k] === x[k])) l.text += x.text;
            else out.push(x);
        });
        return out;
    }

    function readTable(b) {
        const els = cellsOf(b);
        b.rows = b.rows.map((row, r) => row.map((c, k) => {
            if (!c.rich) return c;
            const spans = joined(readSpans(els[r][k]));
            return JSON.stringify(spans) === JSON.stringify(joined(c.spans)) ? c : Object.assign({}, c, { spans: spans, edited: true });
        }));
    }

    /** 고치는 중인 블록의 화면 글을 모델로 옮긴다. */
    function sync() {
        clearTimeout(typingTimer);
        if (!typing) return;
        const b = typing;
        typing = null;
        if (!b.el) return;
        if (b.md) b.raw = b.el.querySelector('textarea').value;
        else if (b.type === 'LIST') b.items = [...b.el.querySelectorAll('.ed-item')].map((r, i) => ({ prefix: b.items[i].prefix, spans: readSpans(r.querySelector('.ed-text')) }));
        else if (b.type === 'CODE') b.code = b.el.querySelector('.ed-code').innerText.replace(/\n$/, '');
        else if (b.type === 'TABLE') readTable(b);
        else b.spans = readSpans(b.el.querySelector('[data-ed]'));
    }

    // ── 되돌리기 ──────────────────────────────────────────────────────────────

    const copy = segs => segs.map(s => ({ s: s, blocks: s.blocks.map(b => Object.assign({}, b, { el: null })), cur: cur && cur.uid, cell: cell }));

    /** 구조를 바꾸는 작업 하나 — 앞의 모습을 쌓고, 바꾸고, 그 구간만 다시 그린다. */
    function change(blocks, work) {
        if (!canEdit()) return;
        leaveCaption();
        sync();
        const segs = [...new Set(blocks.map(segOf).filter(Boolean))];
        if (!segs.length) return;
        undoStack.push(copy(segs));
        if (undoStack.length > 100) undoStack.shift();
        redoStack = [];
        const next = work();
        segs.forEach(draw);
        if (next) focusBlock(next.block, next.at, next.item);
        changed();
    }

    function hop(from, to) {
        if (!canEdit()) return;
        sync();
        const snap = from.pop();
        if (!snap) return;
        to.push(copy(snap.map(x => x.s)));
        snap.forEach(x => {
            x.s.blocks = x.blocks;
            draw(x.s);
        });
        const b = snap[0].s.blocks.find(x => x.uid === snap[0].cur && !x.gone);
        if (b) focusBlock(b, 'end', snap[0].cell && snap[0].cell.uid === b.uid ? snap[0].cell : undefined);
        else select(null);
        changed();
    }

    // ── 그리기(편집) ──────────────────────────────────────────────────────────

    function arm(e, b) {
        if (!canEdit() || !editable(b)) return;
        if (b.md) return;
        if (b.rich && b.type === 'CODE') ready(e.querySelector('.ed-code'), true);
        else if (isText(b)) ready(e.querySelector('.ed-h, .ed-text'));
        else if (b.rich && b.type === 'LIST') e.querySelectorAll('.ed-text').forEach(x => ready(x));
        else if (isTable(b)) e.querySelectorAll('tr').forEach((tr, r) => [...tr.children].forEach((x, c) => { if (b.rows[r][c].rich) ready(x); }));
    }

    function ready(x, plain) {
        x.dataset.ed = '1';
        x.tabIndex = -1;        // Tab 은 문서를 한 번에 지나간다 — 블록 사이는 화살표로 오간다
        x.spellcheck = false;
        x.contentEditable = 'true';
        if (plain) { try { x.contentEditable = 'plaintext-only'; } catch (ignored) { /* 옛 브라우저 — 그냥 편집 */ } }
        if (!x.childNodes.length) x.appendChild(document.createElement('br'));
    }

    function mdEditor(b) {
        const t = el('textarea', 'ed-md');
        t.value = b.raw;
        t.spellcheck = false;
        t.setAttribute('aria-label', T.mdEdit);
        const grow = () => { t.style.height = 'auto'; t.style.height = t.scrollHeight + 2 + 'px'; };
        t.addEventListener('input', grow);
        setTimeout(grow);
        return t;
    }

    function focusBlock(b, at, item) {
        select(b);
        if (!b || !b.el) return;
        if (isTable(b)) return focusCell(b, item ? item.r : 0, item ? item.c : 0, at);
        if (b.type === 'IMAGE' && !b.md) b.el.querySelector('.ed-fig').focus({ preventScroll: true });
        const t = b.md ? b.el.querySelector('textarea') : b.type === 'LIST' ? b.el.querySelectorAll('[data-ed]')[item || 0] : b.el.querySelector('[data-ed]');
        const r = b.el.getBoundingClientRect(), m = mid.getBoundingClientRect();
        if (r.top < m.top + 10 || r.top > m.bottom - 60) mid.scrollTop += r.top - m.top - 120;
        if (!t) return;
        t.focus({ preventScroll: true });
        if (b.md) return;
        const sel = getSelection();
        if (typeof at === 'number') {
            const p = position(t, at);
            sel.collapse(p.node, p.offset);
        } else {
            sel.selectAllChildren(t);
            if (at === 'start') sel.collapseToStart(); else sel.collapseToEnd();
        }
    }

    /** 표의 칸으로 — 글자로 고치지 않는 칸은 고르기만 한다. */
    function focusCell(b, r, c, at) {
        const rows = cellsOf(b);
        const row = rows[Math.max(0, Math.min(r, rows.length - 1))];
        const x = row[Math.max(0, Math.min(c, row.length - 1))];
        const box = x.getBoundingClientRect(), m = mid.getBoundingClientRect();
        if (box.top < m.top + 10 || box.bottom > m.bottom - 20) mid.scrollTop += box.top - m.top - 120;
        x.focus({ preventScroll: true });
        x.scrollIntoView({ block: 'nearest', inline: 'nearest' });      // 넓은 표는 옆으로도 밀어 보인다
        if (x.dataset.ed) {
            const sel = getSelection();
            sel.selectAllChildren(x);
            if (at === 'start') sel.collapseToStart(); else sel.collapseToEnd();
        }
        pickCell(b, x);
    }

    /** 이 칸을 고른다. 다른 칸으로 옮겨 가면 앞 칸에서 친 글을 한 번의 되돌리기로 묶는다. */
    function pickCell(b, x) {
        const next = { uid: b.uid, r: x.parentNode.rowIndex, c: x.cellIndex };
        if (cell && cell.uid === next.uid && cell.r === next.r && cell.c === next.c) return;
        leaveCaption();
        if (typing === b && !composing) sync();
        cell = next;
        pic = 0;
        tools();
    }

    /** 고른 블록이 표일 때의 고른 칸, 없으면 null. */
    function cellNow() {
        if (!cur || !isTable(cur) || !cell || cell.uid !== cur.uid) return null;
        return cell.r < cur.rows.length && cell.c < cur.cols.length ? cell : null;
    }

    // 그림의 설명·파일은 원래 그림에 얹은 수정(p 새 파일, d 새 설명, gone 뺌)으로 들고 있다 — 손대지 않은 것은 서버가 원문에서 옮긴다.

    const imageEdited = i => !!i.gone || !!i.p || i.d !== undefined;
    const spotOf = t => [t.uid, t.r, t.c, t.i].join(':');

    /** 고른 그림 — 그림 블록이거나 고른 표 칸 안의 그림. 없으면 null. */
    function imageNow() {
        if (!cur || cur.md || !cur.rich) return null;
        if (cur.type === 'IMAGE') return { uid: cur.uid, b: cur, i: cur.image.index, image: cur.image, all: [cur.image] };
        const at = cellNow();
        const all = at ? cur.rows[at.r][at.c].images.filter(i => !i.gone) : [];
        if (!all.length) return null;
        const image = all.find(i => i.index === pic) || all[0];
        return { uid: cur.uid, b: cur, r: at.r, c: at.c, i: image.index, image: image, all: all };
    }

    function figureOf(t) {
        if (!t.b.el) return null;
        return (t.r === undefined ? t.b.el : cellsOf(t.b)[t.r][t.c]).querySelector('.ed-fig[data-pic="' + t.i + '"]');
    }

    function patchImage(t, patch) {
        const b = t.b;
        b.touched = true;
        if (t.r === undefined) b.image = Object.assign({}, b.image, patch);
        else b.rows = b.rows.map((row, r) => r !== t.r ? row : row.map((x, c) => c !== t.c ? x
            : Object.assign({}, x, { images: x.images.map(i => i.index === t.i ? Object.assign({}, i, patch) : i) })));
    }

    const newFile = up => ({ p: up.path, path: up.path, url: up.url, unconvertible: false, description: '', described: false, d: undefined });

    /** 저장될 모습 그대로 — 바꾸는 규칙은 서버(ChunkImageEditor.cleanDescription)의 것이고, 여기서는 미리 보이려고 같은 글자를 바꾼다. */
    const flat = s => s.replace(/[\[\]|]/g, m => ({ '[': '(', ']': ')', '|': '/' })[m]).replace(/\s+/g, ' ').trim();

    /** 설명을 넣는다. 그림을 다시 그리지 않고 설명 글만 바꾼다 — 다른 곳을 누르는 도중에 불려도 그 누름이 끊기지 않게. */
    function setCaption(t, text) {
        sync();
        undoStack.push(copy([segOf(t.b)]));
        redoStack = [];
        patchImage(t, { d: text, description: text, described: !!text });
        const p = figureOf(t) && figureOf(t).querySelector('.ed-cap');
        if (p) { p.textContent = text || T.noCaption; p.classList.toggle('none', !text); }
        changed();
    }

    function openCaption() {
        const t = imageNow();
        if (!t || !canEdit()) return;
        caption = { uid: t.uid, b: t.b, r: t.r, c: t.c, i: t.i, was: t.image.description || '' };
        const x = $('ed-cap-text');
        x.value = unsaid[spotOf(t)] || caption.was;
        captionNote();
        tools();
        x.focus();
        x.setSelectionRange(x.value.length, x.value.length);
    }

    function captionNote() {
        const raw = $('ed-cap-text').value, n = flat(raw).length;
        $('ed-cap-len').textContent = fmt(T.captionLen, n, MAX_CAPTION);
        $('ed-cap-note').textContent = n > MAX_CAPTION ? fmt(T.captionLong, MAX_CAPTION) : /[\[\]|]/.test(raw) ? T.captionChars : T.captionHelp;
        $('ed-cap-note').classList.toggle('ed-problem', n > MAX_CAPTION);
        root.querySelector('[data-image="apply"]').disabled = n > MAX_CAPTION || !canEdit();
    }

    const captionDirty = () => !!caption && flat($('ed-cap-text').value) !== caption.was;

    /** 설명 고치기를 끝낸다 — 고친 것이 있으면 넣는다. 너무 길면 넣지 않고 글을 맡아 둔다. */
    function leaveCaption() {
        const t = caption;
        if (!t) return true;
        const text = flat($('ed-cap-text').value), was = t.was;
        caption = null;
        delete unsaid[spotOf(t)];
        if (text === was) return true;
        if (text.length > MAX_CAPTION) {
            unsaid[spotOf(t)] = text;
            showToast(fmt(T.captionKept, text.length), 'warning');
            return false;
        }
        setCaption(t, text);
        return true;
    }

    function dropCaption() {
        if (!caption) return;
        delete unsaid[spotOf(caption)];
        caption = null;
        tools();
        root.querySelector('[data-image="edit"]').focus();
    }

    function pickImage(i) {
        if (pic === i) return;
        leaveCaption();
        pic = i;
        tools();
    }

    let onFile = null;

    function chooseFile(then) {
        onFile = then;
        $('ed-file').click();
    }

    $('ed-file').addEventListener('change', e => {
        const file = e.target.files[0], then = onFile;
        e.target.value = '';
        onFile = null;
        if (!file || !then || !canEdit()) return;
        const body = new FormData();
        body.append('file', file);
        const before = $('ed-status').textContent, cls = $('ed-status').className;
        uploading = true;
        status(T.uploading);
        tools();
        fetch('/admin/chunk-images', { method: 'POST', headers: getCsrfHeaders(), body: body })
            .then(guard)
            .then(r => r.json().catch(() => ({})).then(d => { if (!r.ok) throw new Error(d.message || d.detail || T.uploadFailed); return d; }))
            .then(d => { uploading = false; $('ed-status').textContent = before; $('ed-status').className = cls; then(d); })
            .catch(x => {
                uploading = false;
                tools();
                if (x.name === 'AbortError') return;
                $('ed-status').textContent = before;
                $('ed-status').className = cls;
                showToast(x.message || T.uploadFailed, 'danger');
            });
    });

    function replaceImage() {
        const t = imageNow();
        if (!t) return;
        chooseFile(up => {
            const had = !!t.image.description;
            change([t.b], () => {
                patchImage(t, newFile(up));
                return { block: t.b, at: 'end', item: t.r === undefined ? undefined : { r: t.r, c: t.c } };
            });
            pic = t.i;
            showToast(had ? T.imageReplaced : T.imageReplacedNone, 'info');
            openCaption();
        });
    }

    function removeImage() {
        const t = imageNow();
        if (!t) return;
        if (t.r === undefined) return op('del');
        change([t.b], () => { patchImage(t, { gone: true }); return { block: t.b, at: 'end', item: { r: t.r, c: t.c } }; });
    }

    function insertImage(b) {
        chooseFile(up => {
            change([b], () => ({ block: put(segOf(b), b, fresh('IMAGE', { image: Object.assign({ index: 0 }, newFile(up)), touched: true })) }));
            openCaption();
        });
    }

    /** 그림의 도구 칸 — 설명 전문, 고치는 중이면 입력 칸. */
    function imagePanel(on) {
        const t = imageNow();
        const editing = !!t && !!caption && spotOf(caption) === spotOf(t);
        $('ed-for-image').hidden = !t;
        doc.querySelectorAll('.ed-fig.pic').forEach(x => x.classList.remove('pic'));
        if (!t) return;
        const many = t.all.length > 1;
        const pics = $('ed-pics');
        pics.hidden = !many;
        pics.textContent = '';
        if (many) {
            if (figureOf(t)) figureOf(t).classList.add('pic');
            t.all.forEach((x, k) => {
                const b = el('button', x.index === t.i ? 'on' : '', T.image + ' ' + (k + 1));
                b.type = 'button';
                b.dataset.pic = x.index;
                b.setAttribute('aria-pressed', x.index === t.i);
                pics.appendChild(b);
            });
        }
        $('ed-cap-view').hidden = editing;
        $('ed-cap-edit').hidden = !editing;
        $('ed-cap-tools').hidden = editing;
        root.querySelectorAll('[data-image]').forEach(x => { x.disabled = !on; });
        if (editing) return captionNote();
        const text = t.image.description || '';
        $('ed-cap-len').textContent = text ? fmt(T.captionChar, text.length) : '';
        $('ed-cap-view').textContent = text || T.captionNone;
        $('ed-cap-view').classList.toggle('none', !text);
        root.querySelector('[data-image="edit"]').textContent = text ? T.captionEdit : T.captionWrite;
    }

    /** 글자 수 n 만큼 들어간 자리. */
    function position(rootNode, n) {
        const w = document.createTreeWalker(rootNode, NodeFilter.SHOW_TEXT);
        let last = null;
        while (w.nextNode()) {
            last = w.currentNode;
            if (n <= last.length) return { node: last, offset: n };
            n -= last.length;
        }
        return last ? { node: last, offset: last.length } : { node: rootNode, offset: 0 };
    }

    function select(b) {
        if (caption && (!b || b.uid !== caption.uid)) leaveCaption();
        if (cur && cur.el) cur.el.classList.remove('cur');
        cur = b && !b.gone ? b : null;
        if (cur && cur.el) cur.el.classList.add('cur');
        tools();
    }

    function tools() {
        const on = canEdit() && cur && editable(cur);
        const text = on && isText(cur);
        const at = on ? cellNow() : null;
        const table = !!cur && isTable(cur);
        $('ed-for-text').hidden = table || !!cur && cur.type === 'IMAGE' && !cur.md;
        imagePanel(on);
        $('ed-for-table').hidden = !table;
        doc.querySelectorAll('.ed-tw .at').forEach(x => x.classList.remove('at'));
        doom(null);
        if (at && cur.el) cellsOf(cur)[at.r][at.c].classList.add('at');
        if (table) $('ed-cell').textContent = !at ? T.cellNone
            : fmt(at.r ? T.cellAt : T.cellHead, at.c + 1, at.r) + ' · ' + fmt(T.tableSize, cur.rows.length - 1, cur.cols.length);
        root.querySelectorAll('[data-table]').forEach(x => {
            const why = !at ? null : x.dataset.table === 'row-above' && !at.r ? T.tableNoAbove : x.dataset.table === 'row-del' && !at.r ? T.tableNoHead
                : x.dataset.table === 'row-del' && cur.rows.length <= 2 ? T.tableLastRow : x.dataset.table === 'col-del' && cur.cols.length <= 1 ? T.tableLastCol : null;
            x.disabled = !at || !!why;
            x.title = why || '';
        });
        const letters = !!at && cur.rows[at.r][at.c].rich;
        root.querySelectorAll('[data-type]').forEach(x => {
            x.disabled = !text;
            x.classList.toggle('on', !!cur && !cur.md && (cur.type === 'HEADING' ? 'h' + cur.level : cur.type === 'PARAGRAPH' ? 'p' : '') === x.dataset.type);
        });
        root.querySelectorAll('[data-fmt]').forEach(x => {
            const list = on && cur.rich && cur.type === 'LIST' && !cur.md;
            // 머리글 칸은 이미 굵게 그려져 굵게를 더해도 달라 보이지 않는다
            x.disabled = !(text || list || letters) || cur.type === 'HEADING' && x.dataset.fmt !== 'code' || letters && !at.r && x.dataset.fmt === 'bold';
        });
        root.querySelectorAll('[data-insert]').forEach(x => { x.disabled = !canEdit() || !cur || cur.locked; });
        root.querySelectorAll('[data-op]').forEach(x => { x.disabled = !on; });
        const md = $('ed-md');
        md.disabled = !on || cur.type === 'RULE';
        md.setAttribute('aria-pressed', !!cur && !!cur.md);
        $('ed-hint').textContent = !cur ? T.hintNone : cur.locked ? T.hintLocked : cur.type === 'PAGE' ? T.hintPage : cur.md ? T.hintMd
            : at && !letters ? T.hintCell : cur.rich || cur.type === 'RULE' ? '' : T.hintRaw;
        root.querySelectorAll('[data-choice], [data-fix], [data-all], [data-edits]').forEach(x => { x.disabled = !canEdit(); });
        $('ed-undo').disabled = !canEdit() || !undoStack.length && !typing;
        $('ed-redo').disabled = !canEdit() || !redoStack.length;
        $('ed-save').disabled = !canEdit() || !plan || !!plan.problem || planned === null;
    }

    // ── 수정 모으기 ───────────────────────────────────────────────────────────

    function contentOf(b) {
        const c = { type: b.type, level: b.level || 0 };
        if (b.md || !b.rich || b.type === 'RULE' || !b.touched && b.raw !== null) return { raw: b.raw === null ? '---' : b.raw };
        if (b.type === 'TABLE') {
            c.rows = b.rows.map(row => row.map(x => ({ row: x.row, col: x.col, spans: x.edited ? x.spans : null,
                images: x.images.some(imageEdited) ? x.images.map(i => imageEdited(i) ? { gone: !!i.gone, path: i.p || null, description: i.d === undefined ? null : i.d } : null) : null })));
            c.cols = b.cols;
        } else if (b.type === 'IMAGE') {
            c.path = b.image.p || null;
            c.description = b.image.d === undefined ? null : b.image.d;
        } else if (b.type === 'LIST') c.items = b.items;
        else if (b.type === 'CODE') c.code = b.code;
        else c.spans = b.spans;
        // 옮긴 표·그림 — 손대지 않은 칸의 글이나 그림이 있는 곳
        if (['TABLE', 'IMAGE'].includes(b.type) && b.isNew && b.id !== undefined) c.from = b.id;
        return c;
    }

    /** 고친 블록들 — 원래 블록마다 "그대로·고침·지움"과 그 뒤에 넣은 블록들. byAnchor 는 서버가 말하는 자리 이름 → 블록. */
    function collect() {
        const touches = [];
        const byAnchor = {};
        segments.forEach(s => {
            if (!s.blocks) return;
            let t = null;
            s.blocks.forEach(b => {
                if (b.isNew) {
                    byAnchor['a' + t.touch.block + ':' + t.touch.after.length] = b;
                    t.touch.after.push(contentOf(b));
                    return;
                }
                t = { touch: { block: b.id, action: b.gone ? 'delete' : b.touched || b.md && b.raw !== b.was ? 'set' : 'keep', after: [] }, was: b.was };
                if (t.touch.action === 'set') t.touch.content = contentOf(b);
                byAnchor['b' + b.id] = b;
                touches.push(t);
            });
        });
        return { moved: touches.filter(t => t.touch.action !== 'keep' || t.touch.after.length), byAnchor: byAnchor };
    }

    function changed() {
        tools();
        clearTimeout(planTimer);
        dirty = collect().moved.length > 0 || resolving();
        if (dirty) status(T.dirty, 'dirty');
        planTimer = setTimeout(askPlan, 450);
    }

    /** 저장할 것이 없는 상태로. */
    function clean() {
        plan = null;
        planned = null;
        choices = {};
        dirty = false;
        dropDraft(MINE);
        status(T.saved);
        drawPlan();
    }

    function askPlan() {
        sync();
        if (composing || !outline || blocked) return;
        const got = collect();
        const seq = ++planSeq;
        if (!got.moved.length && !resolving()) return clean();
        keepDraft(MINE, nowDraft(got.moved));
        const draft = { token: outline.token, touches: got.moved.map(m => m.touch), choices: Object.assign({}, choices) };
        post('/plan', draft).then(p => {
            if (seq !== planSeq) return;
            if (!p.changed) return clean();         // 고쳤다가 되돌려 결국 같아졌다
            plan = p;
            planned = draft;
            plan.byAnchor = got.byAnchor;
            const n = p.items.length;
            status(p.problem ? T.cannotSave : n ? fmt(T.dirtyCount, n) : T.dirty, p.problem ? 'bad' : 'dirty');
            drawPlan();
        }).catch(e => {
            if (seq !== planSeq || e.name === 'AbortError') return;
            if (e.status === 409) return conflict(e.message);
            plan = { problem: e.message, items: [], md: [], borders: [], byAnchor: {} };
            planned = null;
            status(T.cannotSave, 'bad');
            drawPlan();
        });
    }

    function post(path, bodyValue) {
        return request(path, { method: 'POST', headers: Object.assign({ 'Content-Type': 'application/json' }, getCsrfHeaders()), body: bodyValue === undefined ? undefined : JSON.stringify(bodyValue) });
    }

    const KIND = k => 'k-' + k.toLowerCase();

    function choose(key, how) {
        if (!canEdit()) return;
        if (how === 'auto') delete choices[key];
        else choices[key] = how;
        clearTimeout(planTimer);
        askPlan();
    }

    /** 나누기·합치기를 고르는 칸 — 무엇을 고를 수 있는지는 계획에 담겨 온다. */
    function chooser(i) {
        const row = el('label', 'ed-choice');
        row.appendChild(el('span', '', T.choice));
        const s = el('select', 'form-select form-select-sm');
        s.dataset.choice = i.key;
        s.setAttribute('aria-label', T.choice + ' — ' + i.name);
        i.options.forEach(o => {
            const x = el('option', '', T.how[o]);
            x.value = o;
            s.appendChild(x);
        });
        s.value = i.choice;
        s.disabled = !canEdit();
        s.onchange = () => choose(i.key, s.value);
        row.appendChild(s);
        return row;
    }

    function drawPlan() {
        const box = $('ed-plan');
        const held = document.activeElement && document.activeElement.dataset.choice;       // 고르던 칸 — 다시 그린 뒤 초점을 돌려준다
        box.textContent = '';
        const n = plan ? plan.items.length : 0;
        $('ed-plan-title').textContent = n ? fmt(T.planCount, n) : T.plan;
        if (!plan) box.appendChild(el('p', 'ed-note mt-0', T.planNone));
        else if (plan.problem) box.appendChild(el('p', 'ed-problem', plan.problem));
        else {
            box.appendChild(el('p', 'ed-note mt-0', n ? fmt(T.planSum, plan.edited, plan.added, plan.removed, plan.followed, plan.same) : plan.md.length ? T.planMdFix : T.planMdOnly));
            // 따라 바뀌는 청크가 많으면 접어 둔다 — 제목 번호 하나가 수백 개를 바꿀 수 있어, 직접 고친 청크가 묻힌다
            const follow = plan.items.filter(i => i.kind === 'FOLLOW').length > FEW_FOLLOWERS ? el('details', 'ed-follow') : null;
            if (follow) {
                follow.open = followOpen;
                follow.ontoggle = () => { followOpen = follow.open; };
                follow.appendChild(el('summary', '', fmt(T.followMany, plan.followed)));
            }
            plan.items.concat(plan.md).forEach(i => {
                const card = el('div', 'ed-card');
                const c = el('button', 'go');
                c.type = 'button';
                const top = el('span', 'top');
                top.appendChild(el('span', 'ed-tag ' + KIND(i.kind), T.kind[i.kind]));
                top.appendChild(el('b', '', i.name));
                top.appendChild(el('span', 'len', i.kind === 'NEW' ? fmt(T.lenNew, i.after) : i.kind === 'GONE' ? fmt(T.lenGone, i.before) : i.kind === 'MD' ? fmt(T.lenMd, i.after, i.before) : fmt(T.lenEdit, i.before, i.after)));
                c.appendChild(top);
                c.appendChild(el('span', 'why', i.why));
                const b = i.anchor && plan.byAnchor[i.anchor];
                if (b) c.onclick = () => go(b.index, true);
                else if (i.anchor) c.onclick = () => go(outline.ids.indexOf(+i.anchor.slice(1)), true);
                else c.disabled = true;
                card.appendChild(c);
                if (i.key) card.appendChild(chooser(i));
                (follow && i.kind === 'FOLLOW' ? follow : box).appendChild(card);
            });
            if (follow) box.appendChild(follow);
        }
        // 고른 것이 하나라도 있으면 모두 되돌리는 길을 남긴다 — 고른 칸이 다른 수정에 가려졌거나, 고른 탓에 저장할 수 없게 됐을 때도
        const picked = Object.keys(choices).filter(k => !acts(k));
        if (plan && picked.length) {
            const n = el('p', 'ed-note', T.choiceNote + ' ');
            const b = el('button', 'btn btn-sm btn-outline-secondary', T.choiceReset);
            b.type = 'button';
            b.disabled = !canEdit();
            b.onclick = () => { if (canEdit()) { picked.forEach(k => { delete choices[k]; }); clearTimeout(planTimer); askPlan(); } };
            n.appendChild(b);
            box.appendChild(n);
        }
        const again = held && [...box.querySelectorAll('[data-choice]')].find(x => x.dataset.choice === held);
        if (again) again.focus({ preventScroll: true });
        segments.forEach(s => { if (s.blocks) borders(s); });
        drawRegions();
        drawNumbers();
        drawToc();
        tools();
    }

    // ── 입력 ────────────────────────────────────────────────────────────────

    const blockOf = node => {
        const e = node && (node.nodeType === 1 ? node : node.parentElement);
        const x = e && e.closest('.ed-b');
        return x ? x.edBlock : null;
    };

    const cellOf = node => node.nodeType === 1 ? node.closest('[data-cell]') : null;

    doc.addEventListener('focusin', e => {
        const b = blockOf(e.target);
        if (!b) return;
        if (b !== cur) select(b);
        if (isTable(b) && cellOf(e.target)) pickCell(b, cellOf(e.target));
    });
    doc.addEventListener('mousedown', e => {
        const b = blockOf(e.target);
        if (!b) return;
        if (b !== cur) { sync(); select(b); }
        if (isTable(b) && cellOf(e.target)) pickCell(b, cellOf(e.target));
        const f = e.target.closest('.ed-fig');
        if (f && isTable(b)) pickImage(+f.dataset.pic);
    });
    doc.addEventListener('dblclick', e => {
        const b = blockOf(e.target);
        if (b && canEdit() && editable(b) && !b.md && !b.rich && b.type !== 'RULE') toggleMd(b);
    });

    /** 이 블록을 치기 시작한다 — 앞의 모습을 한 번만 쌓는다. */
    function begin(b) {
        if (typing === b) return;
        sync();
        undoStack.push(copy([segOf(b)]));
        redoStack = [];
        typing = b;
        if (!b.md) b.touched = true;
        $('ed-undo').disabled = false;
    }

    doc.addEventListener('beforeinput', e => {
        const b = blockOf(e.target);
        if (!b) return;
        if (!canEdit()) return e.preventDefault();
        if (/^history/.test(e.inputType)) {     // 되돌리기는 이 화면의 것을 쓴다
            e.preventDefault();
            return e.inputType === 'historyUndo' ? undo() : redo();
        }
        if (/^format/.test(e.inputType) && (b.type === 'HEADING' || b.type === 'CODE')) return e.preventDefault();
        if (e.inputType === 'formatBold' && e.target.closest('th')) return e.preventDefault();
        if (e.inputType === 'insertFromDrop' || e.inputType === 'deleteByDrag') return e.preventDefault();
        begin(b);
    });
    doc.addEventListener('compositionstart', () => { composing = true; });
    doc.addEventListener('compositionend', () => { composing = false; touchedNow(); });
    doc.addEventListener('input', e => {
        // beforeinput 없이 들어온 입력(execCommand 등)도 놓치지 않는다 — 모델은 아직 옛 글이라 지금 쌓아도 앞의 모습이다
        const b = blockOf(e.target);
        if (b && canEdit()) begin(b);
        if (!composing) touchedNow();
    });

    function touchedNow() {
        dirty = true;
        status(T.dirty, 'dirty');
        clearTimeout(planTimer);
        clearTimeout(typingTimer);
        planTimer = setTimeout(askPlan, 600);
        // 잠시 쉬면 여기까지를 한 번의 되돌리기로 묶는다
        typingTimer = setTimeout(() => { if (!composing) { sync(); tools(); } }, 1500);
    }

    function caret(ed) {
        const sel = getSelection();
        if (!sel.rangeCount || !ed.contains(sel.anchorNode)) return null;
        const r = sel.getRangeAt(0);
        const left = document.createRange(), right = document.createRange();
        left.selectNodeContents(ed);
        left.setEnd(r.startContainer, r.startOffset);
        right.selectNodeContents(ed);
        right.setStart(r.endContainer, r.endOffset);
        const read = x => { const d = el('div'); d.appendChild(x.cloneContents()); return readSpans(d); };
        return { left: read(left), right: read(right), collapsed: r.collapsed, atStart: !left.toString() && r.collapsed && !left.cloneContents().querySelector('br'), range: r };
    }

    const put = (s, at, b) => { s.blocks.splice(s.blocks.indexOf(at) + 1, 0, b); return b; };
    /** 원래 블록은 표시만 하고 새 블록은 목록에서 뺀다. */
    function drop(s, b) { if (b.isNew) s.blocks.splice(s.blocks.indexOf(b), 1); else b.gone = true; }

    doc.addEventListener('keydown', e => {
        const b = blockOf(e.target);
        if (!b || !canEdit() || e.isComposing || e.keyCode === 229 || b.md) return;
        if (isTable(b)) return tableKey(e, b);
        const arrow = (e.key === 'ArrowUp' || e.key === 'ArrowDown') && !e.shiftKey && !e.ctrlKey && !e.altKey;
        if (b.type === 'IMAGE') {
            if (e.key === 'Enter') { e.preventDefault(); openCaption(); }
            if (e.key === 'Delete' || e.key === 'Backspace') { e.preventDefault(); op('del'); }
            if (arrow && step(e.target, e.key === 'ArrowUp')) e.preventDefault();
            return;
        }
        const ed = e.target.closest('[data-ed]');
        if (!ed) return;
        const s = segOf(b);
        if (e.key === 'Enter' && !e.shiftKey && !e.ctrlKey && !e.altKey) {
            if (b.type === 'CODE') return;
            e.preventDefault();
            if (b.type === 'QUOTE') { begin(b); document.execCommand('insertLineBreak'); return; }
            const c = caret(ed);
            if (!c) return;
            if (b.type === 'LIST') return listEnter(b, s, ed, c);
            change([b], () => {
                // 제목 맨 앞에서 누르면 제목을 밀어 내리고 위에 빈 문단을 둔다
                if (c.atStart && plainOf(c.right)) {
                    const n = fresh(b.type, { level: b.level, spans: b.spans, touched: true });
                    put(s, b, n);
                    b.type = 'PARAGRAPH'; b.level = 0; b.spans = []; b.touched = true;
                    return { block: n, at: 'start' };
                }
                b.spans = c.left;
                b.touched = true;
                return { block: put(s, b, fresh('PARAGRAPH', { spans: c.right, touched: true })), at: 'start' };
            });
        } else if (e.key === 'Enter' && e.shiftKey && b.type === 'HEADING') {
            e.preventDefault();
        } else if (e.key === 'Backspace') {
            const c = caret(ed);
            if (!c || !c.atStart) return;
            if (b.type === 'LIST') return listBackspace(e, b, s, ed);
            if (b.type === 'CODE') return;
            e.preventDefault();
            if (b.type === 'HEADING' || b.type === 'QUOTE') return setType('p');
            const all = live(s);
            const prev = all[all.indexOf(b) - 1];
            if (!plainOf(readSpans(ed)).trim()) {
                change([b], () => { drop(s, b); return prev ? { block: prev, at: 'end' } : null; });
            } else if (prev && prev.rich && !prev.md && !prev.locked && ['HEADING', 'PARAGRAPH'].includes(prev.type)) {
                change([b], () => {
                    const n = plainOf(prev.spans).length;
                    prev.spans = prev.spans.concat(b.spans);
                    prev.touched = true;
                    drop(s, b);
                    return { block: prev, at: n };
                });
            }
        } else if (e.key === 'Tab' && b.type === 'LIST') {
            e.preventDefault();
            const k = [...b.el.querySelectorAll('[data-ed]')].indexOf(ed);
            change([b], () => {
                b.items = b.items.map((it, i) => i !== k ? it : { prefix: e.shiftKey ? it.prefix.replace(/^ {1,2}/, '') : '  ' + it.prefix, spans: it.spans });
                b.touched = true;
                return { block: b, at: 'end', item: k };
            });
        } else if (arrow) {
            const up = e.key === 'ArrowUp';
            if (atEdge(ed, up) && step(ed, up)) e.preventDefault();
        }
    });

    /** 화살표로 오가는 자리들 — 글 칸, MD 로 고치는 칸, 그림 블록. */
    const stops = () => [...doc.querySelectorAll('[data-ed], .ed-md, .ed-b > .ed-fig')];

    /** 바로 위아래 자리로 옮긴다. 옮겼으면 true. */
    function step(from, up) {
        const all = stops();
        const next = all[all.indexOf(from) + (up ? -1 : 1)];
        if (next) leaveTo(next, up);
        return !!next;
    }

    /** 커서가 이 편집 칸의 첫 줄(위로)이나 마지막 줄(아래로)에 있는가. */
    function atEdge(ed, up) {
        const sel = getSelection();
        if (!sel.rangeCount) return false;
        const box = ed.getBoundingClientRect();
        const r = sel.getRangeAt(0).getClientRects()[0];
        if (!r) return true;                    // 빈 칸
        return up ? r.top - box.top <= r.height * 0.8 : box.bottom - r.bottom <= r.height * 0.8;
    }

    function leaveTo(next, up) {
        next.focus();
        if (!next.dataset.ed) return;
        const sel = getSelection();
        sel.selectAllChildren(next);
        if (up) sel.collapseToEnd(); else sel.collapseToStart();
    }

    function tableKey(e, b) {
        const x = cellOf(e.target);
        if (!x) return;
        const r = x.parentNode.rowIndex, c = x.cellIndex, width = b.cols.length;
        if (e.key === 'Enter' && !e.ctrlKey && !e.altKey) {
            e.preventDefault();
            if (!x.dataset.ed) return openCaption();
            begin(b);
            document.execCommand('insertLineBreak');
        } else if (e.key === 'Tab' && !e.ctrlKey && !e.altKey) {
            const n = r * width + c + (e.shiftKey ? -1 : 1);
            if (n < 0) return;                  // 첫 칸에서 뒤로 — 표를 나간다
            e.preventDefault();
            if (n < b.rows.length * width) focusCell(b, Math.floor(n / width), n % width, 'end');
            else tableOp('row-below', 0);       // 마지막 칸에서 — 행을 하나 더한다
        } else if ((e.key === 'ArrowUp' || e.key === 'ArrowDown') && !e.shiftKey && !e.ctrlKey && !e.altKey) {
            const up = e.key === 'ArrowUp';
            if (x.dataset.ed && !atEdge(x, up)) return;
            e.preventDefault();
            const to = r + (up ? -1 : 1);
            if (to >= 0 && to < b.rows.length) return focusCell(b, to, c, up ? 'end' : 'start');
            const own = stops().filter(y => b.el.contains(y));
            if (own.length) step(up ? own[0] : own[own.length - 1], up);
        }
    }

    /**
     * 표의 행·열을 넣고 뺀다. 지금 칸이 있는 행·열이 기준이다.
     *
     * @param column 끝난 뒤 커서를 둘 열(없으면 지금 열)
     */
    function tableOp(name, column) {
        const b = cur;
        const at = b && cellNow();
        if (!at || !canEdit() || !editable(b)) return;
        change([b], () => {
            let r = at.r, c = column === undefined ? at.c : column;
            const row = i => b.rows.slice(0, i).concat([b.cols.map(blankCell)], b.rows.slice(i));
            const col = i => {
                b.cols = b.cols.slice(0, i).concat([-1], b.cols.slice(i));
                return b.rows.map(x => x.slice(0, i).concat([blankCell()], x.slice(i)));
            };
            switch (name) {
                case 'row-above': b.rows = row(r); break;
                case 'row-below': b.rows = row(++r); break;
                case 'row-del': b.rows = b.rows.filter((x, i) => i !== r); r = Math.min(r, b.rows.length - 1); break;
                case 'col-left': b.rows = col(c); break;
                case 'col-right': b.rows = col(++c); break;
                case 'col-del':
                    b.rows = b.rows.map(x => x.filter((y, i) => i !== c));
                    b.cols = b.cols.filter((y, i) => i !== c);
                    c = Math.min(c, b.cols.length - 1);
                    break;
            }
            b.touched = true;
            return { block: b, at: 'end', item: { r: r, c: c } };
        });
    }

    /** 지우기 단추에 올렸을 때 지워질 행·열을 보인다. */
    function doom(name) {
        doc.querySelectorAll('.ed-tw .doom').forEach(x => x.classList.remove('doom'));
        const at = name && cellNow();
        if (!at || !cur.el) return;
        cellsOf(cur).forEach((row, r) => row.forEach((x, c) => { if (name === 'row-del' ? r === at.r : c === at.c) x.classList.add('doom'); }));
    }

    function listEnter(b, s, ed, c) {
        const k = [...b.el.querySelectorAll('[data-ed]')].indexOf(ed);
        change([b], () => {
            b.touched = true;
            if (!plainOf(c.left).trim() && !plainOf(c.right).trim() && b.items.length > 1 && k === b.items.length - 1) {
                b.items = b.items.slice(0, k);      // 빈 마지막 항목에서 Enter — 목록을 끝낸다
                return { block: put(s, b, fresh('PARAGRAPH', { touched: true })), at: 'start' };
            }
            const prefix = b.items[k].prefix.replace(/\d+/, d => +d + 1);
            const items = b.items.slice();
            items.splice(k, 1, { prefix: items[k].prefix, spans: c.left }, { prefix: prefix, spans: c.right });
            b.items = items;
            return { block: b, at: 'start', item: k + 1 };
        });
    }

    function listBackspace(e, b, s, ed) {
        const k = [...b.el.querySelectorAll('[data-ed]')].indexOf(ed);
        e.preventDefault();
        change([b], () => {
            b.touched = true;
            if (/^ {2}/.test(b.items[k].prefix)) {
                b.items = b.items.map((it, i) => i === k ? { prefix: it.prefix.slice(2), spans: it.spans } : it);
                return { block: b, at: 'start', item: k };
            }
            if (k > 0) {
                const n = plainOf(b.items[k - 1].spans).length;
                const items = b.items.slice();
                items.splice(k - 1, 2, { prefix: items[k - 1].prefix, spans: items[k - 1].spans.concat(items[k].spans) });
                b.items = items;
                return { block: b, at: n, item: k - 1 };
            }
            const p = fresh('PARAGRAPH', { spans: b.items[0].spans, touched: true });
            if (b.items.length > 1) {
                const rest = fresh('LIST', { items: b.items.slice(1), touched: true });
                put(s, b, rest);
            }
            put(s, b, p);
            drop(s, b);
            return { block: p, at: 'start' };
        });
    }

    doc.addEventListener('paste', e => {
        const b = blockOf(e.target);
        if (!b || b.md) return;
        e.preventDefault();
        if (!canEdit()) return;
        const text = ((e.clipboardData && e.clipboardData.getData('text/plain')) || '').replace(/\r\n?/g, '\n').replace(/\u00a0/g, ' ');
        if (!text) return;
        if (b.type === 'TABLE' && !e.target.closest('[data-ed]')) return;
        if (b.type !== 'CODE' && b.type !== 'TABLE' && /\n\s*\n/.test(text.trim())) return pasteParagraphs(b, text.trim());
        begin(b);
        const flat = b.type === 'HEADING' || b.type === 'LIST' ? text.replace(/\s*\n\s*/g, ' ').trim()
            : b.type === 'TABLE' ? text.replace(/\t/g, ' ').replace(/\s*\n\s*/g, '\n').trim() : text.replace(/\n+$/, '');
        if (b.type === 'CODE') document.execCommand('insertText', false, flat);
        else flat.split('\n').forEach((l, i) => {
            if (i) document.execCommand('insertLineBreak');
            if (l) document.execCommand('insertText', false, l);
        });
    });

    /** 줄 첫머리의 제목·목록·인용·코드·표 표시 — MD 로 읽으면 글이 아니라 문서의 구조가 된다. */
    const MD_MARKS = /^ {0,3}(?:#{1,6}\s|[-*+]\s|\d{1,9}[.)]\s|>|```|~~~|\|.*\|\s*$)/m;

    /**
     * 여러 문단을 이 블록 뒤에 넣는다. 글자 그대로가 기본이다 — 스크립트의 "# 설명" 을 제목으로 읽으면 그 뒤의 절들이 그 아래로 들어간다. MD 표시가 있을 때만
     * 어느 쪽인지 묻는다.
     */
    function pasteParagraphs(b, text) {
        const asMd = MD_MARKS.test(text) && confirm(T.pasteMd);
        const s = segOf(b);
        change([b], () => {
            let at = b;
            if (asMd) at = put(s, at, fresh('PARAGRAPH', { rich: false, raw: text, touched: true }));
            else text.split(/\n[ \t]*(?:\n[ \t]*)+/).forEach(p => {
                at = put(s, at, fresh('PARAGRAPH', { spans: [{ text: p, b: false, i: false, u: false, c: false, href: null, mark: null }], touched: true }));
            });
            if (isText(b) && !plainOf(b.spans).trim()) drop(s, b);      // 빈 문단에 붙였다
            return { block: at, at: 'end' };
        });
    }

    // ── 도구 ────────────────────────────────────────────────────────────────

    function setType(t) {
        const b = cur;
        if (!b || !canEdit() || !isText(b)) return;
        change([b], () => {
            b.type = t === 'p' ? 'PARAGRAPH' : 'HEADING';
            b.level = t === 'p' ? 0 : +t.slice(1);
            // 제목 글은 목차·출처에 그대로 쓰여 코드 말고는 모양을 싣지 않는다
            if (t !== 'p') b.spans = b.spans.map(s => ({ text: s.text.replace(/\n/g, ' '), b: false, i: false, u: false, c: s.c, href: s.href, mark: null }));
            b.touched = true;
            return { block: b, at: 'end' };
        });
    }

    function format(f) {
        if (!canEdit() || !cur) return;
        const sel = getSelection();
        if (!sel.rangeCount || sel.isCollapsed || !cur.el.contains(sel.anchorNode)) { showToast(T.selectFirst, 'info'); return; }
        begin(cur);
        if (f !== 'code') {
            document.execCommand('styleWithCSS', false, false);
            document.execCommand(f);
            return;
        }
        const ed = sel.anchorNode.parentElement.closest('[data-ed]');
        if (!ed || !ed.contains(sel.focusNode)) return;
        const inside = (sel.anchorNode.nodeType === 1 ? sel.anchorNode : sel.anchorNode.parentElement).closest('code');
        const r = sel.getRangeAt(0);
        if (inside && ed.contains(inside)) {
            const t = document.createTextNode(inside.textContent);
            inside.replaceWith(t);
            sel.selectAllChildren(t.parentNode);
        } else {
            const c = el('code', '', r.toString().replace(/\n/g, ' '));
            r.deleteContents();
            r.insertNode(c);
            sel.selectAllChildren(c);
        }
        touchedNow();
    }

    /** 지금 절과 같은 수준(문서 제목 아래에서는 2). */
    function nearLevel(s, b) {
        const all = live(s);
        for (let i = all.indexOf(b); i >= 0; i--) if (all[i].type === 'HEADING') return Math.max(2, all[i].level);
        return 2;
    }

    function emptyTable() {
        const row = () => [blankCell(), blankCell(), blankCell()];
        return fresh('TABLE', { rows: [row(), row(), row()], cols: [-1, -1, -1] });
    }

    function insert(kind) {
        const b = cur;
        if (!b || b.locked) return;
        if (kind === 'img') return insertImage(b);
        change([b], () => {
            const s = segOf(b);
            const n = kind === 'table' ? emptyTable() : kind === 'h' ? fresh('HEADING', { level: nearLevel(s, b) }) : kind === 'ul' ? fresh('LIST', { items: [{ prefix: '- ', spans: [] }] })
                : kind === 'code' ? fresh('CODE', { code: '' }) : fresh('PARAGRAPH');
            n.touched = true;
            return { block: put(s, b, n), at: 'start' };
        });
    }

    function op(name) {
        const b = cur;
        if (!b || !canEdit() || !editable(b)) return;
        const s = segOf(b);
        const all = live(s);
        const i = all.indexOf(b);
        if (name === 'del') {
            const near = all[i + 1] || all[i - 1];
            change([b], () => { drop(s, b); return near ? { block: near, at: 'start' } : null; });
            return;
        }
        // 옮기기는 이웃과 자리 바꾸기 — 앞의 것을 지우고 뒤의 것 다음에 다시 넣는다. 그래야 원래 블록의 순서가 그대로여서 자리를 말할 수 있다
        const pair = name === 'up' ? [all[i - 1], b] : [b, all[i + 1]];
        if (!pair[0] || !pair[1]) { if (name === 'down' || s !== segments[0]) showToast(T.moveEdge, 'info'); return; }
        if (pair.some(x => !editable(x))) { showToast(T.moveBlocked, 'info'); return; }
        change(pair, () => {
            const moved = Object.assign({}, pair[0], { uid: 'n' + (++newSeq), isNew: true, el: null });
            drop(s, pair[0]);
            put(s, pair[1], moved);
            return { block: name === 'up' ? b : moved, at: 'end' };
        });
    }

    function toggleMd(b) {
        leaveCaption();
        sync();
        // 화면에서 고친 블록은 고친 모습의 MD 를 서버에서 받아 연다 — 받아 둔 raw 는 고치기 전 글이다
        if (!b.md && b.rich && b.touched) {
            const sent = JSON.stringify(contentOf(b));
            post('/markdown', { token: outline.token, block: b.isNew ? null : b.id, content: contentOf(b) }).then(r => {
                if (cur !== b || JSON.stringify(contentOf(b)) !== sent) return;      // 그사이 더 고쳤거나 다른 곳으로 갔다
                change([b], () => { b.raw = r.raw; b.md = true; return { block: b }; });
            }).catch(e => { if (e.name !== 'AbortError') showToast(e.message, 'danger'); });
            return;
        }
        change([b], () => {
            if (b.md) {
                b.md = false;
                if (b.isNew || b.touched || b.raw !== b.was) { b.rich = false; b.touched = true; }      // 고친 글은 저장할 때 서버가 다시 읽는다
            } else {
                b.md = true;
            }
            return { block: b };
        });
    }

    // ── 글자판으로 다니기 ─────────────────────────────────────────────────────
    //
    // 문서는 Tab 하나로 지나간다(#ed-mid). 거기서 Enter 를 누르면 보이는 블록에 커서가 들어가고, 블록 사이는 화살표로 오간다. 목록과 표는 Tab 을 들여쓰기와
    // 다음 칸에 쓰므로, 어디서든 도구로 가는 길(Alt+F10)과 돌아오는 길(Esc)을 따로 둔다.

    function toTools() {
        const first = [...$('ed-right').querySelectorAll('button, input, textarea, select')].find(x => !x.disabled && x.offsetParent);
        (first || $('ed-right')).focus();
    }

    function toDocument() {
        if (cur && !cur.gone && cur.el) return focusBlock(cur, 'end', cell && cell.uid === cur.uid ? cell : undefined);
        const top = mid.getBoundingClientRect().top;
        const seen = stops().find(x => x.getBoundingClientRect().bottom > top + 10);
        if (seen) leaveTo(seen, false); else mid.focus();
    }

    mid.addEventListener('keydown', e => { if (e.target === mid && e.key === 'Enter') { e.preventDefault(); toDocument(); } });
    root.querySelectorAll('[data-skip]').forEach(x => x.addEventListener('click', () => x.dataset.skip === 'tools' ? toTools() : mid.focus()));
    document.addEventListener('keydown', e => {
        if (e.key === 'F10' && e.altKey) { e.preventDefault(); toTools(); }
    });
    $('ed-right').addEventListener('keydown', e => {
        if (e.key === 'Escape' && !e.isComposing) { e.preventDefault(); toDocument(); }
    });

    const undo = () => { leaveCaption(); sync(); hop(undoStack, redoStack); };
    const redo = () => { leaveCaption(); hop(redoStack, undoStack); };

    root.addEventListener('mousedown', e => { if (e.target.closest('[data-fmt], [data-type], [data-table]')) e.preventDefault(); });
    ['pointerover', 'focusin'].forEach(n => $('ed-for-table').addEventListener(n, e => {
        const x = e.target.closest('[data-table$="-del"]');
        doom(x && !x.disabled ? x.dataset.table : null);
    }));
    ['pointerleave', 'focusout'].forEach(n => $('ed-for-table').addEventListener(n, () => doom(null)));
    $('ed-right').addEventListener('click', e => {
        const x = e.target.closest('button');
        if (!x || x.disabled) return;
        const d = x.dataset;
        if (d.type) setType(d.type);
        else if (d.fmt) format(d.fmt);
        else if (d.insert) insert(d.insert);
        else if (d.op) op(d.op);
        else if (d.table) tableOp(d.table);
        else if (d.pic) pickImage(+d.pic);
        else if (d.image === 'edit') openCaption();
        else if (d.image === 'apply') applyCaption();
        else if (d.image === 'cancel') dropCaption();
        else if (d.image === 'replace') replaceImage();
        else if (d.image === 'remove') removeImage();
    });

    function applyCaption() {
        if (!canEdit() || flat($('ed-cap-text').value).length > MAX_CAPTION) return;
        leaveCaption();
        tools();
        root.querySelector('[data-image="edit"]').focus();
    }

    $('ed-cap-text').addEventListener('input', captionNote);
    $('ed-cap-text').addEventListener('keydown', e => {
        if (e.isComposing || e.keyCode === 229) return;
        if (e.key === 'Enter') { e.preventDefault(); applyCaption(); }
        if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); dropCaption(); }
    });
    $('ed-md').addEventListener('click', () => cur && toggleMd(cur));
    $('ed-undo').addEventListener('click', undo);
    $('ed-redo').addEventListener('click', redo);
    document.addEventListener('keydown', e => {
        if (!(e.ctrlKey || e.metaKey)) return;
        const k = e.key.toLowerCase();
        const n = /^(?:Digit|Numpad)([0-6])$/.exec(e.code);
        if (e.altKey) {
            if (n && cur && isText(cur)) { e.preventDefault(); setType(n[1] === '0' ? 'p' : 'h' + n[1]); }
            return;
        }
        if (k === 's') { e.preventDefault(); save(); return; }
        if (document.activeElement.closest('.ed-report')) return;       // 반려 사유를 치는 중 — 되돌리기는 그 칸의 것이다
        const inDoc = mid.contains(document.activeElement) || document.activeElement === document.body;
        if (!inDoc) return;
        if (k === 'z') { e.preventDefault(); if (e.shiftKey) redo(); else undo(); }
        if (k === 'y') { e.preventDefault(); redo(); }
    });

    // ── 저장 ────────────────────────────────────────────────────────────────

    function setBusy(on) {
        busy = on;
        root.classList.toggle('busy', on);
        const locked = on || blocked;
        doc.querySelectorAll('[data-ed]').forEach(x => { x.contentEditable = locked ? 'false' : 'true'; });
        doc.querySelectorAll('.ed-md').forEach(x => { x.readOnly = locked; });
        $('ed-progress').hidden = !on;
        if (on) $('ed-stages').textContent = '';
        tools();
    }

    /** 작업의 진행을 보다가 끝나면 메시지를, 실패하면 예외를 돌려준다. */
    function follow(taskId) {
        const seen = [];
        const show = e => {
            const name = T.stage[e.stage];
            if (!name) return;
            if (!seen.includes(e.stage)) seen.push(e.stage);
            const list = $('ed-stages');
            list.textContent = '';
            seen.forEach((s, i) => list.appendChild(el('li', i < seen.length - 1 ? 'done' : '', T.stage[s] + (i < seen.length - 1 ? ' ✓' : e.total ? ' ' + e.done + '/' + e.total : '…'))));
        };
        return followTask(taskId, show);
    }

    function save() {
        if (!canEdit()) return;
        if (!leaveCaption()) return tools();
        sync();
        clearTimeout(planTimer);
        if (!plan || plan.problem || !planned) { askPlan(); return; }
        // 마지막 입력이 계획에 들어갔는지 — 아니면 계획부터 다시 보여 준다
        if (JSON.stringify([collect().moved.map(m => m.touch), choices]) !== JSON.stringify([planned.touches, planned.choices])) {
            askPlan();
            showToast(T.planFirst, 'info');
            return;
        }
        run(T.saving, () => post('/save', { draft: planned, digest: plan.digest, keywords: $('ed-keywords').checked }), T.savedToast);
    }

    function run(label, call, doneText) {
        const at = Math.floor(currentBlock());
        setBusy(true);
        status(label);
        call().then(r => follow(r.taskId)).then(message => {
            dropDraft(MINE);
            showToast(message || doneText, message ? 'warning' : 'success');
            // 새 문서를 받을 때까지 잠근 채로 둔다 — 그 사이에 친 글은 앞의 화면과 함께 사라진다
            return reopen(at).then(() => setBusy(false));
        }).catch(e => {
            setBusy(false);
            if (e.name === 'AbortError') return;
            if (e.signedOut) return signedOut();
            if (e.lost) return lostTrack(at);
            if (e.status === 409) return conflict(e.message);
            showToast(e.message, 'danger');
            status(e.message, 'bad');
            if (e.status === 423) askPlan();
        });
    }

    $('ed-save').addEventListener('click', save);
    $('ed-undo-save').addEventListener('click', () => {
        if (!canEdit() || dirty) { showToast(T.undoSaveDirty, 'info'); return; }
        const last = outline.lastSave;
        const ask = [last.by && fmt(T.undoSaveOther, last.by), last.retouched ? fmt(T.undoSaveRetouched, last.retouched) : T.undoSaveConfirm].filter(Boolean).join('\n\n');
        if (confirm(ask)) run(T.undoing, () => post('/undo?token=' + outline.token), T.undone);
    });

    // ── 초안·충돌 ─────────────────────────────────────────────────────────────
    //
    // 저장하지 않은 수정은 이 브라우저에 남긴다 — 열린 화면마다 따로. 문서마다 하나만 두면 남아 있던 초안을 새로 친 글이 덮어쓰고, 다른 탭의 저장이 지운다.
    // 이름에 사용자가 들어가 다른 관리자의 초안은 묻지 않는다. 로그아웃하면 그 사용자의 것을 지우고(layout/base.html), 오래된 것은 아무 문서나 열 때 지운다.

    const DRAFTS = 'doc-edit:' + root.dataset.user + ':';
    const DRAFT_DAYS = 30;
    const newPage = () => Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
    const draftKey = page => DRAFTS + page + ':' + root.dataset.docId;
    const PAGE = newPage();
    const MINE = draftKey(PAGE);

    const hasDraft = d => !!d && ((d.moved || []).length > 0 || Object.keys(d.choices || {}).some(acts));
    const nowDraft = moved => ({ token: outline.token, moved: moved, choices: Object.assign({}, choices), at: Date.now() });

    function keepDraft(key, d) {
        if (window.loggingOut || !hasDraft(d)) return;
        try { localStorage.setItem(key, JSON.stringify(d)); } catch (ignored) { /* 저장 공간이 없으면 초안만 못 남긴다 */ }
    }

    function dropDraft(key) {
        try { localStorage.removeItem(key); } catch (ignored) { /* 저장 공간을 막아 둔 브라우저 — 남긴 것도 없다 */ }
    }

    // 같은 문서를 연 다른 탭이 지금 고치는 초안은 "남은 것"이 아니다 — 물으면 대답한다
    const openTabs = new Set();
    const tabs = 'BroadcastChannel' in window ? new BroadcastChannel(DRAFTS + root.dataset.docId) : null;
    if (tabs) tabs.onmessage = e => {
        if (e.data.ask) tabs.postMessage({ here: PAGE });
        else openTabs.add(e.data.here);
    };

    /** 이 문서에 남은 초안들, 새것부터. */
    function leftovers() {
        const found = [];
        let keys = [];
        try { keys = Object.keys(localStorage).filter(k => k.startsWith('doc-edit:')); } catch (ignored) { /* 위와 같다 */ }
        keys.forEach(k => {
            let d = null;
            try { d = JSON.parse(localStorage.getItem(k)); } catch (ignored) { /* 읽을 수 없는 것은 아래에서 지운다 */ }
            if (!d || !(d.at > Date.now() - DRAFT_DAYS * 86400000)) return dropDraft(k);
            if (k === MINE || !k.startsWith(DRAFTS) || !hasDraft(d)) return;
            const [page, ...id] = k.slice(DRAFTS.length).split(':');
            if (id.join(':') === root.dataset.docId && !openTabs.has(page)) found.push(Object.assign(d, { key: k }));
        });
        return found.sort((a, b) => b.at - a.at);
    }

    /** 다른 탭이 대답할 틈을 준 뒤, 남은 초안이 있으면 알린다. */
    function lookForDrafts() {
        openTabs.clear();
        if (tabs) tabs.postMessage({ ask: true });
        setTimeout(() => { if ($('ed-notice').hidden) offer(leftovers()[0]); }, 300);
    }

    /** 고르기 전에는 지우지 않는다 — 그 사이에 친 글은 이 화면의 초안으로 따로 남는다. */
    function offer(d) {
        if (!d || !outline || outline.state !== 'OK') return;
        notice(fmt(T.draft, formatLocalTime(new Date(d.at), 'minute')), [
            { text: T.draftUse, main: true, edits: true, run: () => restore(d) },
            { text: T.draftDrop, edits: true, run: () => { dropDraft(d.key); notice(''); lookForDrafts(); } }]);
    }

    /** @param buttons 글·할 일. {@code edits} 는 문서를 고칠 수 있을 때만 눌리는 단추 */
    function notice(text, buttons) {
        const n = $('ed-notice');
        n.textContent = '';
        n.hidden = !text;
        if (!text) return n;
        n.appendChild(el('p', 'mb-2', text));
        (buttons || []).forEach(b => {
            const x = el('button', 'btn btn-sm me-1 ' + (b.main ? 'btn-primary' : 'btn-outline-secondary'), b.text);
            x.type = 'button';
            x.onclick = b.run;
            if (b.edits) { x.dataset.edits = ''; x.disabled = !canEdit(); }
            n.appendChild(x);
        });
        return n;
    }

    function freeze() {
        blocked = true;
        doc.querySelectorAll('[data-ed]').forEach(x => { x.contentEditable = 'false'; });
        doc.querySelectorAll('.ed-md').forEach(x => { x.readOnly = true; });
        tools();
    }

    /** 화면에 있는 수정을 남은 초안으로 옮겨 둔다. 없으면 null. */
    function setAside() {
        sync();
        const kept = Object.assign(nowDraft(collect().moved), { key: draftKey(newPage()) });
        keepDraft(kept.key, kept);
        dropDraft(MINE);
        return hasDraft(kept) ? kept : null;
    }

    /** 다른 사람이 먼저 저장했거나 재인덱싱했다. 문서를 다시 받아, 고치던 것을 그 위에 얹는다. */
    function conflict(message) {
        const kept = setAside();
        freeze();
        status(T.conflict, 'bad');
        notice(message + ' ' + T.conflictHelp, [{ text: T.conflictReload, main: true, run: () => reopen(Math.floor(currentBlock()), kept) }]);
    }

    /** 문서를 다시 받고, 고치던 것이 있으면 얹는다. */
    function reopen(at, kept) {
        return start(at, true).then(ok => {
            if (ok === false) return stuck(() => reopen(at, kept));
            if (ok) return kept ? restore(kept) : lookForDrafts();
        });
    }

    /** 문서를 받지 못했다 — 화면에 남은 옛 문서를 고치면 이미 저장한 글이 두 번 들어가므로, 고치지 못하게 두고 다시 시도하게 한다. */
    function stuck(again) {
        freeze();
        notice($('ed-status').textContent, [{ text: T.retry, main: true, run: again }]);
    }

    /** 서버와 끊겨 저장이 끝났는지 알 수 없다. 이미 저장됐을 수도 있으므로 고치던 것을 저절로 얹지 않고, 다시 받은 문서를 보고 고르게 한다. */
    function lostTrack(at) {
        setAside();
        freeze();
        status(T.lostTrack, 'bad');
        notice(T.lostTrackHelp, [{ text: T.reload, main: true, run: () => reopen(at) }]);
    }

    /** 로그인이 끝났다. 이 화면의 토큰도 함께 낡아, 다시 로그인한 뒤 새로 고쳐야 한다 — 고치던 것은 초안으로 남겨 그때 이어 간다. */
    function signedOut() {
        if (outline) {
            sync();
            keepDraft(MINE, nowDraft(collect().moved));
        }
        freeze();
        status(T.signedOut, 'bad');
        notice(T.signedOutHelp, [{ text: T.signIn, main: true, run: () => window.open('/login', '_blank') }, { text: T.refresh, run: () => location.reload() }]);
    }

    /** 초안을 지금 문서에 얹는다. 이 화면에서 이미 다시 고친 블록은 덮지 않고, 자리를 찾지 못한 것과 함께 글로 보여 준다. */
    function restore(d) {
        sync();
        notice('');
        const same = d.token === outline.token;
        const found = same ? Promise.resolve({ placed: d.moved, lost: [] }) : post('/rebase?token=' + outline.token, d.moved);
        return found.then(r => {
            const mine = new Set(collect().moved.map(m => m.touch.block));
            const placed = r.placed.filter(m => !mine.has(m.touch.block));
            const lost = r.lost.concat(r.placed.filter(m => mine.has(m.touch.block)));
            const where = placed.map(m => m.touch.block === -1 ? 0 : outline.ids.indexOf(m.touch.block));
            const sources = placed.flatMap(m => (m.touch.after || []).filter(c => c.from !== null && c.from !== undefined).map(c => outline.ids.indexOf(c.from)));
            return Promise.all([...new Set(where.concat(sources).map(i => Math.floor(i / SEGMENT)))].map(k => load(segments[k]))).then(() => {
                if (where.length) undoStack.push(copy([...new Set(where.map(i => segmentOf(i)))]));
                placed.forEach((m, k) => apply(m.touch, blockAt(where[k])));
                new Set(where.map(i => segmentOf(i))).forEach(draw);
                if (where.length) go(where[0], true);
                // 처리 방법은 그때의 줄·청크 번호에 달려 있어, 문서가 바뀌었으면 다시 고르게 한다
                if (same) choices = Object.assign({}, d.choices, choices);
                else {
                    if (NUMBERS in (d.choices || {})) choices[NUMBERS] = 'fix';         // 번호 매기기는 자리에 매이지 않는다
                    if (Object.keys(d.choices || {}).some(k => k !== NUMBERS)) showToast(T.choiceLost, 'info');
                }
                changed();
                keepDraft(MINE, nowDraft(collect().moved));     // 이 화면의 것이 된 뒤에 지운다
                dropDraft(d.key);
                if (lost.length) lostList(lost);
                else lookForDrafts();
            });
        }).catch(e => {
            if (e.name === 'AbortError') return;
            if (e.status === 409) return conflict(e.message);
            showToast(e.message, 'danger');
            offer(d);
        });
    }

    function apply(t, b) {
        if (!b) return;
        const s = segOf(b);
        const from = (c, own) => c.raw !== null && c.raw !== undefined ? fresh('PARAGRAPH', { rich: false, raw: c.raw, touched: true })
            : c.type === 'TABLE' ? tableFrom(c, own)
            : c.type === 'IMAGE' ? imageFrom(c, own)
            : fresh(c.type, { level: c.level, spans: c.spans || [], items: c.items, code: c.code, touched: true });
        if (t.action === 'delete') b.gone = true;
        if (t.action === 'set') {
            const n = from(t.content, b);
            ['type', 'level', 'rich', 'spans', 'items', 'code', 'rows', 'cols', 'image', 'touched'].forEach(k => { b[k] = n[k]; });
            if (n.raw !== null) b.raw = n.raw;
        }
        let at = b;
        (t.after || []).forEach(c => { at = put(s, at, from(c)); });
    }

    /** 초안의 표 — 손대지 않은 칸은 이름만 남아 있어 원래 표(옮긴 표면 옮기기 전 자리)에서 글을 찾는다. */
    function tableFrom(c, b) {
        const moved = c.from !== null && c.from !== undefined;
        const src = moved ? blockAt(outline.ids.indexOf(c.from)) : b;
        const base = src && src.base || [];
        const n = fresh('TABLE', { cols: c.cols, touched: true, rows: c.rows.map(row => row.map(x => {
            const was = x.row >= 0 && base[x.row] && base[x.row][x.col];
            const y = Object.assign(was ? Object.assign({}, was) : blankCell(), x.spans ? { spans: x.spans, edited: true } : {});
            if (x.images) y.images = y.images.map((i, k) => patched(i, x.images[k]));
            return y;
        })) });
        if (moved) { n.id = c.from; n.base = base; }
        return n;
    }

    /** 초안에 남은 그림 수정을 원래 그림에 얹는다. */
    function patched(i, e) {
        if (!e) return i;
        if (e.gone) return Object.assign({}, i, { gone: true });
        const n = Object.assign({}, i, e.path ? newFile({ path: e.path, url: '/api/v1/' + e.path }) : {});
        return e.description === null || e.description === undefined ? n : Object.assign(n, { d: e.description, description: e.description, described: !!e.description });
    }

    function imageFrom(c, b) {
        const moved = c.from !== null && c.from !== undefined;
        const src = moved ? blockAt(outline.ids.indexOf(c.from)) : b;
        const n = fresh('IMAGE', { touched: true, image: patched(src && src.base || { index: 0, description: '' }, c) });
        if (moved) { n.id = c.from; n.base = src && src.base; }
        return n;
    }

    function lostList(lost) {
        const n = notice(fmt(T.lost, lost.length), [{ text: T.lostClose, run: () => { notice(''); lookForDrafts(); } }]);
        lost.forEach(m => {
            const c = m.touch.content;
            const mine = [c].concat(m.touch.after || []).filter(Boolean).map(x => x.raw || x.code || x.description || x.path || plainOf(x.spans) || (x.rows || []).map(r => r.map(y => y.spans ? plainOf(y.spans) : '…').join(' | ')).join('\n') || (x.items || []).map(i => i.prefix + plainOf(i.spans)).join('\n')).join('\n\n');
            const p = el('pre', 'ed-lost', mine || T.kind.GONE + ': ' + m.was);
            n.appendChild(p);
        });
    }

    window.addEventListener('beforeunload', e => {
        if (!window.loggingOut && (busy || uploading || (dirty || captionDirty()) && !blocked)) e.preventDefault();
    });

    // ── 시작 ────────────────────────────────────────────────────────────────

    /** 문서를 받아 처음부터 그린다. 받았으면 true, 받지 못했으면 false(화면과 잠금은 앞의 것 그대로), 화면을 떠나는 중이면 null. */
    function start(at, keepPlace) {
        status(T.loading);
        clearTimeout(planTimer);
        planSeq++;
        return request('/outline').then(o => {
            plan = null;
            planned = null;
            choices = {};
            regionOpen = new Set();
            regionData = {};
            regionAt = null;
            cur = null;
            cell = null;
            caption = null;
            typing = null;
            blocked = false;
            dirty = false;
            undoStack = [];
            redoStack = [];
            outline = o;
            reports = o.reports;
            status(o.state === 'OK' ? T.saved : T.readonly);
            notice(o.state === 'OK' ? '' : T.state[o.state] || '');
            $('ed-proposals').hidden = !o.proposals;
            $('ed-proposals').textContent = o.proposals ? fmt(T.proposals, o.proposals) : '';
            const last = o.lastSave;
            $('ed-last').hidden = !last;
            if (last) {
                const n = last.summary, mdOnly = !(n.edited || n.added || n.removed || n.followed);
                const when = formatLocalTime(last.at, 'minute') + (last.by ? ' · ' + fmt(T.lastSaveBy, last.by) : '');
                $('ed-last-text').textContent = fmt(mdOnly ? T.lastSaveMd : T.lastSave, when, n.edited, n.added, n.removed, n.followed);
            }
            if (!tocEl.childNodes.length) setLevel(o.headings.length > MANY_HEADINGS ? 2 : 6);
            buildSegments();
            drawReports();
            drawPlan();
            if (at) go(at, !keepPlace);
            if (!o.blocks) doc.appendChild(el('p', 'ed-note', T.state[o.state] || ''));
            return true;
        }).catch(e => {
            if (e.name === 'AbortError') return null;
            status(e.message, 'bad');
            return false;
        });
    }

    start(+root.dataset.start || 0).then(ok => {
        if (ok === false) return stuck(() => reopen(+root.dataset.start || 0));
        if (!ok) return;
        // 신고된 청크로 열었으면 신고가 보이는 자리에서 시작한다 — 재인덱싱으로 없어진 청크면 서버가 찾은 비슷한 자리다
        const reported = root.dataset.chunk && reports.find(r => r.chunkId === root.dataset.chunk && r.block >= 0);
        if (reported) goReport(reported);
        lookForDrafts();
    });
})();
