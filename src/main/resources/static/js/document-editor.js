/*
 * 문서 편집 화면(docs/DOCUMENT_EDITOR_DESIGN.md).
 *
 * 규칙은 여기 두지 않는다 — 블록 읽기·쓰기, 청크를 어떻게 나누고 합칠지, 무엇을 저장할지는 전부 서버의 editor 패키지가 정한다(이 저장소에는
 * JS 테스트 하네스가 없다). 이 파일은 받은 블록을 그리고, 고친 블록을 모아 보낸다. 문서 본문은 textContent 로만 넣는다.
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

    function request(path, options) {
        return fetch(BASE + path, options).then(r => {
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
            case 'IMAGE':
                return figure(b.image);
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
                const cell = el(r ? 'td' : 'th', 'ed-text');
                if (c.images && c.images.length) c.images.forEach(i => cell.appendChild(figure(i)));
                else putSpans(cell, c.spans);
                tr.appendChild(cell);
            });
            t.appendChild(tr);
        });
        wrap.appendChild(t);
        return wrap;
    }

    function blockEl(b) {
        const e = el('div', 'ed-b' + (b.locked ? ' locked' : ''));
        e.dataset.i = b.index;
        e.appendChild(el('i', 'ed-g'));
        e.appendChild(body(b));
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
            b.onclick = () => e.status === 409 ? start(currentBlock()) : load(s);
            box.appendChild(b);
            s.el.appendChild(box);
            throw e;
        });
        return s.loading;
    }

    function draw(s) {
        s.el.textContent = '';
        s.el.style.minHeight = '';
        s.blocks.forEach(b => {
            b.el = blockEl(b);
            s.el.appendChild(b.el);
        });
        borders(s);
    }

    /** 청크 경계와 어긋난 구간의 안내를 블록 사이에 끼운다 — 블록 자체는 다시 그리지 않는다. */
    function borders(s) {
        s.el.querySelectorAll(':scope > .ed-cb, :scope > .ed-lock').forEach(e => e.remove());
        const first = s.blocks[0], last = s.blocks[s.blocks.length - 1];
        if (!first) return;
        outline.chunks.forEach(c => {
            if (c.line < first.id || c.line >= last.end) return;
            const b = s.blocks.find(x => c.line < x.end);
            const inside = c.line > b.id;
            const mark = el('div', 'ed-cb' + (inside ? ' inside' : ''), inside ? fmt(T.chunkInside, c.no + 1) : fmt(T.chunk, c.no + 1, c.length.toLocaleString()));
            b.el.before(mark);
        });
        outline.diverged.forEach(d => {
            const b = s.blocks.find(x => x.index === d.block);
            if (!b) return;
            b.el.before(el('div', 'ed-lock', d.blocks === 0 ? fmt(T.divergedNoMd, d.chunks) : d.chunks === 0 ? T.divergedNoChunk : T.diverged));
        });
    }

    const segmentOf = i => segments[Math.floor(i / SEGMENT)];

    function blockAt(i) {
        const s = segmentOf(i);
        return s && s.blocks ? s.blocks.find(b => b.index === i) : null;
    }

    function go(i, flash) {
        const s = segmentOf(i);
        if (!s) return;
        load(s).then(() => {
            const b = blockAt(i);
            if (!b) return;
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
                if (!b.el || b.el.getBoundingClientRect().top > top) break;
                at = b.index;
            }
        }
        return at;
    }

    // ── 제목 목록 ────────────────────────────────────────────────────────────

    function drawToc() {
        const q = $('ed-toc-q').value.trim().toLowerCase();
        tocEl.textContent = '';
        const path = [];                    // 지금까지의 상위 제목들: {level, shown, key}
        const frag = document.createDocumentFragment();
        const heads = outline.headings;
        heads.forEach((h, k) => {
            while (path.length && path[path.length - 1].level >= h.level) path.pop();
            const up = path[path.length - 1];
            const shown = q ? h.text.toLowerCase().includes(q) : h.level <= tocLevel || !!up && up.shown && tocOpen.has(up.key);
            path.push({ level: h.level, shown: shown, key: h.block });
            if (!shown) return;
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
            const end = next ? next.block : outline.blocks;
            if (outline.diverged.some(d => d.block >= h.block && d.block < end)) {
                const dot = el('span', 'ed-dot k-follow');
                dot.title = T.divergedDot;
                a.appendChild(dot);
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

    // ── 시작 ────────────────────────────────────────────────────────────────

    function start(at) {
        status(T.loading);
        return request('/outline').then(o => {
            outline = o;
            const notice = $('ed-notice');
            notice.hidden = o.state === 'OK';
            notice.textContent = o.state === 'OK' ? '' : T.state[o.state] || '';
            status(o.state === 'OK' ? T.saved : T.readonly);
            if (!tocEl.childNodes.length) setLevel(o.headings.length > MANY_HEADINGS ? 2 : 6);
            buildSegments();
            drawToc();
            if (at) go(at, true);
            if (!o.blocks) doc.appendChild(el('p', 'ed-note', T.state[o.state] || ''));
        }).catch(e => {
            if (e.name !== 'AbortError') status(e.message, 'bad');
        });
    }

    start(+root.dataset.start || 0);
})();
