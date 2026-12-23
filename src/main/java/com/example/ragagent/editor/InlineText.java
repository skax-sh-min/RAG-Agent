package com.example.ragagent.editor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 한 블록의 글자 모양 ↔ MD(DOCUMENT_EDITOR_DESIGN §4.5). 다루는 모양은 굵게 {@code **} · 기울임 {@code *}(읽을 때는 {@code _} 도) · 밑줄 {@code <u>} ·
 * 코드 · 링크뿐이고, 읽지 못하는 것이 있으면 {@link Parsed#exact()} 가 거짓이다 — 그 블록은 화면이 아니라 MD 글자로 고친다.
 *
 * <p>강조의 짝은 CommonMark 의 규칙(앞뒤 글자로 열고 닫을 수 있는지 가른다)으로 맞춘다. 화면이 쓰는 {@code marked} 가 같은 규칙이라, 여기서 짝이 안 맞는
 * 표시는 화면에서도 글자로 나온다. 예: {@code **포트(기본)**은} 은 닫는 표시 앞이 문장부호, 뒤가 글자라 닫히지 않는다. 그래서 쓸 때는 그 문장부호를
 * 표시 밖으로 뺀다.
 */
public final class InlineText {

    /**
     * 글자 조각. {@code text} 의 줄바꿈은 그대로 줄바꿈이다.
     *
     * @param mark 기울임을 {@code _} 로 읽었으면 {@code "_"} — 그 글자를 고치지 않는 한 그대로 쓴다. 그 밖에는 {@code null}
     */
    public record Span(String text, boolean b, boolean i, boolean u, boolean c, String href, String mark) {
        public static Span plain(String t) {
            return new Span(t, false, false, false, false, null, null);
        }

        Span withText(String t) {
            return new Span(t, b, i, u, c, href, mark);
        }

        boolean sameStyle(Span o) {
            return b == o.b && i == o.i && u == o.u && c == o.c && Objects.equals(href, o.href) && Objects.equals(mark, o.mark);
        }
    }

    /** 읽은 결과. {@code exact} 가 거짓이면 조각들이 원문을 다 나타내지 못한다. */
    public record Parsed(List<Span> spans, boolean exact) {}

    private static final Pattern PUNCT = Pattern.compile("[\\p{P}$+<=>`^|~]");
    private static final Pattern HTML = Pattern.compile("</?[a-zA-Z][^>\\n]*>|<!--");
    /** {@code \} 를 붙여 글자로 쓰는 것들. */
    static final String ESCAPABLE = "\\`*_<[]#|>-+.!";

    private InlineText() {}

    // ── 읽기 ────────────────────────────────────────────────────────────────

    private static final class Node {
        String text;
        boolean code;
        String href;
        boolean b;
        boolean i;
        boolean u;
        String mark;
        // 강조 표시 묶음일 때만
        char delim;
        int count;
        boolean open;
        boolean close;
        int original;

        Node(String text) {
            this.text = text;
        }
    }

    public static Parsed parse(String md) {
        List<Node> nodes = new ArrayList<>();
        boolean exact = true;
        boolean u = false;
        StringBuilder plain = new StringBuilder();
        int n = md.length();
        int p = 0;
        while (p < n) {
            char ch = md.charAt(p);
            if (ch == '\\' && p + 1 < n && ESCAPABLE.indexOf(md.charAt(p + 1)) >= 0) {
                plain.append(md.charAt(p + 1));
                p += 2;
                continue;
            }
            if (ch == '`') {
                int run = run(md, p, '`');
                int end = closingTicks(md, p + run, run);
                String body = end < 0 ? null : md.substring(p + run, end);
                if (run != 1 || body == null || body.isBlank() || body.indexOf('\n') >= 0 || !body.equals(body.strip())) {
                    exact = false;          // 짝 없는 백틱·두 겹 백틱 — 글자로 고친다
                    plain.append(md, p, p + run);
                    p += run;
                    continue;
                }
                flush(nodes, plain, u);
                Node code = new Node(body);
                code.code = true;
                code.u = u;
                nodes.add(code);
                p = end + run;
                continue;
            }
            if (ch == '<') {
                if (md.startsWith("<u>", p) && !u) {
                    flush(nodes, plain, false);
                    u = true;
                    p += 3;
                    continue;
                }
                if (md.startsWith("</u>", p) && u) {
                    flush(nodes, plain, true);
                    u = false;
                    p += 4;
                    continue;
                }
                var m = HTML.matcher(md);
                if (m.find(p) && m.start() == p) exact = false;
            }
            if (ch == '!' && p + 1 < n && md.charAt(p + 1) == '[' && linkEnd(md, p + 1) > 0) exact = false;
            if (ch == '[') {
                int end = linkEnd(md, p);
                if (end > 0) {
                    int mid = md.indexOf("](", p);
                    String label = md.substring(p + 1, mid);
                    if (label.isBlank() || specials(label)) {
                        exact = false;
                    } else {
                        flush(nodes, plain, u);
                        Node link = new Node(label);
                        link.href = md.substring(mid + 2, end - 1);
                        link.u = u;
                        nodes.add(link);
                        p = end;
                        continue;
                    }
                }
            }
            if (ch == '*' || ch == '_') {
                int run = run(md, p, ch);
                flush(nodes, plain, u);
                nodes.add(delimiter(md, p, run, ch, u));
                p += run;
                continue;
            }
            plain.append(ch);
            p++;
        }
        flush(nodes, plain, u);
        if (u) exact = false;
        exact &= pair(nodes);
        List<Span> spans = new ArrayList<>();
        for (Node d : nodes) {
            if (d.text.isEmpty()) continue;
            add(spans, new Span(d.text, d.b, d.i, d.u, d.code, d.href, d.i ? d.mark : null));
        }
        return new Parsed(List.copyOf(spans), exact);
    }

    private static void add(List<Span> out, Span s) {
        if (s.text().isEmpty()) return;
        if (!out.isEmpty() && out.get(out.size() - 1).sameStyle(s) && !s.c() && s.href() == null) {
            Span l = out.remove(out.size() - 1);
            out.add(l.withText(l.text() + s.text()));
        } else {
            out.add(s);
        }
    }

    private static void flush(List<Node> nodes, StringBuilder plain, boolean u) {
        if (plain.isEmpty()) return;
        Node t = new Node(plain.toString());
        t.u = u;
        nodes.add(t);
        plain.setLength(0);
    }

    private static int run(String s, int p, char ch) {
        int e = p;
        while (e < s.length() && s.charAt(e) == ch) e++;
        return e - p;
    }

    private static int closingTicks(String s, int from, int run) {
        int p = from;
        while ((p = s.indexOf('`', p)) >= 0) {
            int r = run(s, p, '`');
            if (r == run) return p;
            p += r;
        }
        return -1;
    }

    /** {@code [글](주소)} 이면 끝 위치(다음 글자), 아니면 -1. */
    private static int linkEnd(String s, int p) {
        int close = s.indexOf(']', p);
        int nested = s.indexOf('[', p + 1);
        if (close < 0 || close + 1 >= s.length() || s.charAt(close + 1) != '(' || nested >= 0 && nested < close) return -1;
        int end = s.indexOf(')', close + 2);
        if (end < 0 || end == close + 2) return -1;
        String url = s.substring(close + 2, end);
        return url.chars().anyMatch(c -> Character.isWhitespace(c) || c == '(' || c == '<') ? -1 : end + 1;
    }

    private static boolean specials(String s) {
        return s.chars().anyMatch(c -> c == '*' || c == '_' || c == '`' || c == '<' || c == '\\' || c == '\n');
    }

    static boolean punct(int cp) {
        return PUNCT.matcher(new String(Character.toChars(cp))).matches();
    }

    private static Node delimiter(String s, int p, int run, char ch, boolean u) {
        int before = p == 0 ? '\n' : s.codePointBefore(p);
        int after = p + run >= s.length() ? '\n' : s.codePointAt(p + run);
        boolean wsB = Character.isWhitespace(before) || Character.isSpaceChar(before);
        boolean wsA = Character.isWhitespace(after) || Character.isSpaceChar(after);
        boolean pB = punct(before);
        boolean pA = punct(after);
        boolean left = !wsA && (!pA || wsB || pB);
        boolean right = !wsB && (!pB || wsA || pA);
        Node d = new Node(String.valueOf(ch).repeat(run));
        d.delim = ch;
        d.count = run;
        d.original = run;
        d.u = u;
        d.open = ch == '*' ? left : left && (!right || pB);
        d.close = ch == '*' ? right : right && (!left || pA);
        return d;
    }

    /** CommonMark 의 강조 짝 맞추기. 일부만 쓰이고 남은 표시가 있으면 거짓. */
    private static boolean pair(List<Node> nodes) {
        for (int c = 0; c < nodes.size(); c++) {
            Node closer = nodes.get(c);
            while (closer.delim != 0 && closer.close && closer.count > 0) {
                int o = c - 1;
                for (; o >= 0; o--) {
                    Node x = nodes.get(o);
                    if (x.delim != closer.delim || !x.open || x.count == 0) continue;
                    boolean odd = (closer.open || x.close) && (x.original + closer.original) % 3 == 0
                            && !(x.original % 3 == 0 && closer.original % 3 == 0);
                    if (!odd) break;
                }
                if (o < 0) break;
                Node opener = nodes.get(o);
                boolean strong = opener.count >= 2 && closer.count >= 2;
                for (int k = o + 1; k < c; k++) {
                    Node x = nodes.get(k);
                    if (strong) {
                        x.b = true;
                    } else {
                        x.i = true;
                        x.mark = closer.delim == '_' ? "_" : null;
                    }
                    if (x.delim != 0) {     // 사이에 남은 표시는 글자다
                        x.open = false;
                        x.close = false;
                    }
                }
                int used = strong ? 2 : 1;
                opener.count -= used;
                closer.count -= used;
                opener.text = String.valueOf(opener.delim).repeat(opener.count);
                closer.text = String.valueOf(closer.delim).repeat(closer.count);
            }
        }
        boolean clean = true;
        // 통째로 남은 표시는 화면(marked)에서도 글자로 나오므로 글자로 다룬다. 일부만 쓰인 표시는 모양이 애매해 MD 글자로 고치게 한다.
        for (Node x : nodes) {
            if (x.delim != 0 && x.count > 0 && x.count != x.original) clean = false;
        }
        return clean;
    }

    // ── 쓰기 ────────────────────────────────────────────────────────────────

    /** 조각들을 MD 로 — 다시 읽으면 같은 모양이 나오는 것이 보장된다. 그렇게 쓸 수 없는 모양은 기울임, 굵게 순으로 푼다. */
    public static String write(List<Span> spans) {
        List<Span> s = settle(spans);
        for (int drop = 0; drop < 4; drop++) {
            List<Span> t = new ArrayList<>();
            for (Span x : s) add(t, new Span(x.text(), x.b() && drop < 2, x.i() && drop < 1, x.u() && drop < 3, x.c(), x.href(), drop < 1 ? x.mark() : null));
            for (boolean escape : new boolean[] {false, true}) {
                String md = render(t, escape);
                Parsed back = parse(md);
                if (back.exact() && same(back.spans(), t)) return md;
            }
        }
        StringBuilder plain = new StringBuilder();
        for (Span x : s) plain.append(escape(x.text()));
        return plain.toString();
    }

    /** 모양을 모두 뺀 글. */
    public static String plain(List<Span> spans) {
        StringBuilder sb = new StringBuilder();
        for (Span s : spans) sb.append(s.text());
        return sb.toString();
    }

    private static boolean same(List<Span> a, List<Span> b) {
        if (a.size() != b.size()) return false;
        for (int k = 0; k < a.size(); k++) {
            if (!a.get(k).text().equals(b.get(k).text()) || !a.get(k).sameStyle(b.get(k))) return false;
        }
        return true;
    }

    /** 굵게·기울임의 양끝에서 공백과(필요하면) 문장부호를 밖으로 뺀다. */
    static List<Span> settle(List<Span> in) {
        List<Span> s = new ArrayList<>();
        for (Span x : in) {
            if (x.text() == null || x.text().isEmpty()) continue;
            String t = x.text().replace('\u00a0', ' ');
            if (x.c()) {
                String code = t.strip().replace("`", "").replace('\n', ' ');
                if (!code.isBlank()) add(s, new Span(code, x.b(), x.i(), x.u(), true, null, x.i() ? x.mark() : null));
            } else {
                String href = x.href() == null || x.href().isBlank() || x.href().chars().anyMatch(c -> Character.isWhitespace(c) || c == '(' || c == ')' || c == '<')
                        || specials(t) || t.contains("]") || t.contains("[") ? null : x.href();
                add(s, new Span(t, x.b(), x.i(), x.u(), false, href, x.i() ? x.mark() : null));
            }
        }
        for (int guard = 0; guard < 2_000; guard++) {
            List<Span> t = peel(s);
            if (t == null) break;
            s = t;
        }
        return s;
    }

    /** 강조 묶음 하나의 끝 글자 하나를 밖으로 뺀 새 목록, 뺄 것이 없으면 {@code null}. */
    private static List<Span> peel(List<Span> s) {
        for (boolean bold : new boolean[] {true, false}) {
            for (int a = 0; a < s.size(); a++) {
                if (!on(s.get(a), bold) || a > 0 && on(s.get(a - 1), bold) && s.get(a - 1).u() == s.get(a).u()) continue;
                int z = a;
                while (z + 1 < s.size() && on(s.get(z + 1), bold) && s.get(z + 1).u() == s.get(a).u()) z++;
                boolean u = s.get(a).u();
                Span first = s.get(a);
                Span last = s.get(z);
                int f = first.text().codePointAt(0);
                int l = last.text().codePointBefore(last.text().length());
                // 밑줄 태그의 <, > 는 문장부호라 안쪽 표시를 막지 않는다. 코드·링크의 끝(` · ])도 문장부호다.
                int before = a == 0 ? ' ' : s.get(a - 1).u() != u ? '>' : edge(s.get(a - 1), false);
                int after = z == s.size() - 1 ? ' ' : s.get(z + 1).u() != u ? '<' : edge(s.get(z + 1), true);
                if (first.c() || first.href() != null) f = '`';
                if (last.c() || last.href() != null) l = '`';
                boolean openOk = !blank(f) && (!punct(f) || blank(before) || punct(before));
                boolean closeOk = !blank(l) && (!punct(l) || blank(after) || punct(after));
                if (openOk && closeOk) continue;
                List<Span> out = new ArrayList<>();
                for (int k = 0; k < s.size(); k++) {
                    Span x = s.get(k);
                    if (!openOk && k == a) {
                        int cut = x.c() || x.href() != null ? x.text().length() : Character.charCount(x.text().codePointAt(0));
                        add(out, off(x.withText(x.text().substring(0, cut)), bold));
                        add(out, x.withText(x.text().substring(cut)));
                    } else if (openOk && k == z) {
                        int cut = x.c() || x.href() != null ? 0 : x.text().length() - Character.charCount(x.text().codePointBefore(x.text().length()));
                        add(out, x.withText(x.text().substring(0, cut)));
                        add(out, off(x.withText(x.text().substring(cut)), bold));
                    } else {
                        add(out, x);
                    }
                }
                return out;
            }
        }
        return null;
    }

    private static int edge(Span s, boolean start) {
        if (s.c() || s.href() != null) return '`';
        return start ? s.text().codePointAt(0) : s.text().codePointBefore(s.text().length());
    }

    private static boolean blank(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp);
    }

    private static boolean on(Span s, boolean bold) {
        return bold ? s.b() : s.i();
    }

    private static Span off(Span s, boolean bold) {
        return bold ? new Span(s.text(), false, s.i(), s.u(), s.c(), s.href(), s.mark())
                : new Span(s.text(), s.b(), false, s.u(), s.c(), s.href(), null);
    }

    private static String render(List<Span> s, boolean escape) {
        StringBuilder sb = new StringBuilder();
        for (int a = 0; a < s.size(); ) {
            int z = a;
            while (z < s.size() && s.get(z).u() == s.get(a).u()) z++;
            if (s.get(a).u()) sb.append("<u>");
            bold(s.subList(a, z), escape, sb);
            if (s.get(a).u()) sb.append("</u>");
            a = z;
        }
        return sb.toString();
    }

    private static void bold(List<Span> s, boolean escape, StringBuilder sb) {
        for (int a = 0; a < s.size(); ) {
            int z = a;
            while (z < s.size() && s.get(z).b() == s.get(a).b()) z++;
            if (s.get(a).b()) sb.append("**");
            italic(s.subList(a, z), escape, sb);
            if (s.get(a).b()) sb.append("**");
            a = z;
        }
    }

    private static void italic(List<Span> s, boolean escape, StringBuilder sb) {
        for (int a = 0; a < s.size(); ) {
            int z = a;
            while (z < s.size() && s.get(z).i() == s.get(a).i() && Objects.equals(s.get(z).mark(), s.get(a).mark())) z++;
            String m = !s.get(a).i() ? "" : "_".equals(s.get(a).mark()) ? "_" : "*";
            sb.append(m);
            for (Span x : s.subList(a, z)) {
                if (x.c()) sb.append('`').append(x.text()).append('`');
                else if (x.href() != null) sb.append('[').append(x.text()).append("](").append(x.href()).append(')');
                else sb.append(escape ? escape(x.text()) : x.text());
            }
            sb.append(m);
            a = z;
        }
    }

    private static String escape(String t) {
        StringBuilder sb = new StringBuilder(t.length() + 8);
        for (int k = 0; k < t.length(); k++) {
            char ch = t.charAt(k);
            boolean special = ch == '*' || ch == '_' || ch == '`' || ch == '<' || ch == '['
                    || ch == '\\' && k + 1 < t.length() && ESCAPABLE.indexOf(t.charAt(k + 1)) >= 0;
            if (special) sb.append('\\');
            sb.append(ch);
        }
        return sb.toString();
    }
}
