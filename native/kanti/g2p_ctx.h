/* Words with two pronunciations (lives, read, record, use, close...), chosen from the neighbouring words.
 * Included by g2p.c.
 * Integer only, no heap, no RAM tables. Tables: g2p_ctx_data.h.
 *
 * For most words the noun/adjective (sense A) and the verb (sense B) compete: the classes of the word before and the
 * word after each add a small score, plus a bias per word; B wins above 0. A few words have their own rule. */

enum { CX_NV, CX_CUE, CX_READ, CX_USED, CX_DOES, CX_ADJ, CX_CAPS, CX_LEAD };   /* kinds, see the generator */

/* Word classes, marked in CX_WORDS and CX_ENDS by the letters 'A' + number: the, these, this, to, of, will, we, you, he,
 * is, have, in, and, me, not, very, plural noun, adjective, other word, past tense, sentence mark, comma */
enum { K_THE = 'A', K_THESE, K_THIS, K_TO, K_OF, K_WILL, K_WE, K_YOU, K_HE, K_IS, K_HAVE, K_IN, K_AND, K_ME, K_NOT, K_VERY,
       K_NOUNS, K_ADJ, K_X, K_PAST, K_MARK, K_COMMA };
/* Score for "verb": the word before a bare form / an -s form, then the word after a bare form / an -s form. */
static const int8_t CX_W[4][22] ESP_G2P_PROGMEM = {
    /*the these this to  of will we you he  is have in and me not very Ns adj  X past .  , */
    { -7, -5, -3,  7, -6,  7, 5, 5, 3, -5, -5, -6, 0, 2, 0, -5,  2, -4, -1, -1,  1, -1 },
    { -7, -5,  4, -3, -6, -3, 5, 6, 6, -5, -5, -6, 0, 0, 0, -4, -3, -4, -1, -1, -1, -1 },
    {  4,  4,  1,  0, -6, -5, 0, 3, 0, -5, -4,  0, 0, 4, 2,  0,  1,  1,  1,  1,  0,  0 },
    {  4,  4,  1,  0, -6, -5, 0, 3, 0, -5, -4, -1, 0, 4, 0,  0,  1,  1,  1,  1, -1, -1 },
};

static G2P_NOINLINE int cx_wordch(char c) { return is_alpha(c) || is_digit(c) || c == '\''; }

/* Search a list ("Kword word Kword ... .", K = an upper-case mark) for the word at w; returns the mark or 0.
 * mode 0: whole words, 1: an item may be only the start of w, 2: only the end of w. */
static G2P_NOINLINE int cx_find(const char *p, const char *w, int mode) {
    int mark = 0, n = 0, i;
    char c;
    while (cx_wordch(w[n])) n++;
    for (;; p += i) {
        c = (char)ESP_G2P_READ_U8(p);
        if (c == ' ') c = (char)ESP_G2P_READ_U8(++p);
        if (c == '.') return 0;
        if (is_upper(c)) { mark = c; p++; }
        for (i = 0; (c = (char)ESP_G2P_READ_U8(p + i)) >= 'a' || c == '\''; ) i++;
        if (mode ? i <= n : i == n) {
            int k = i;
            const char *t = mode == 2 ? w + n - i : w;
            while (k && to_lower(t[k - 1]) == (char)ESP_G2P_READ_U8(p + k - 1)) k--;
            if (!k) return mark;
        }
    }
}
static int cx_finite(int k) { return k == K_IS || k == K_WILL || k == K_HAVE || k == K_PAST; }
static int cx_score(int row, int cls) { return (int8_t)ESP_G2P_READ_U8(&CX_W[row][cls - 'A']); }

/* Which sense? 0 = A, 1 = B. text = whole input, at = the word, s = 1 for an -s form, cue = its cue lists or 0. */
#define CX_WIN 48
static int cx_sense(int kind, int bias, int s, const char *cue, const char *text, const char *at) {
    uint8_t c[CX_WIN + 8];                 /* classes of the words; a clause mark is a K_MARK, so is all behind the last word */
    const char *w[CX_WIN + 8], *p = text;
    int n = 4, me = 0, i, a, b, v, aux = 0, fin = 0, lead, subj = 0, rel;
    memset(c, K_MARK, sizeof(c));
    for (i = 0; i < CX_WIN + 8; i++) w[i] = "";                         /* "... I used to" looks two words ahead */
    while (*p) {
        const char *t = p;
        if (!cx_wordch(*p) || *p == '\'') {
            i = *p == ',' ? K_COMMA : *p == '.' || *p == '!' || *p == '?' || *p == ':' || *p == ';' ? K_MARK : 0;
            p++;
        } else {
            while (cx_wordch(*p)) p++;
            if (at >= t && at < p) { me = n; t = at; }
            else if (cue) {
                i = cx_find(cue, t, 1);
                if (i == 'S') bias += 20;
                if (i == 'T') bias -= 40;
            }
            i = is_digit(*t) ? K_THE : cx_find(CX_WORDS, t, 0);
            if (!i) i = cx_find(CX_ENDS, t, 2);
            if (!i) i = K_X;
        }
        if (i && n < CX_WIN + 4) { w[n] = t; c[n++] = (uint8_t)i; }
        if (n > CX_WIN && !me) {                                         /* long text: keep the last four words */
            for (n = 0; n < 4; n++) { c[n] = c[CX_WIN - 3 + n]; w[n] = w[CX_WIN - 3 + n]; }
            memset(c + 4, K_MARK, sizeof(c) - 4);
        }
    }
    b = c[me + 1];
    for (a = me - 1; a > 2 && c[a] == K_NOT; ) a--;                      /* step over adverbs */
    for (i = 1; i < 4 && a > i; i++) if (c[a - i] == K_WILL) aux = 5;
    v = c[a - 1];                                                        /* class of the second word before */
    for (lead = me; lead > 1 && (i = c[lead - 1]) < K_MARK && i != K_AND && i != K_THIS; lead--) {   /* does the clause have another verb? */
        fin |= cx_finite(i); subj |= i >= K_WE && i <= K_HE;
    }
    for (i = me + 1; c[i] == K_IN || c[i] == K_THE || ((c[i] == K_X || c[i] == K_NOUNS) && i > me + 1); ) i++;
    fin |= cx_finite(c[i]);
    rel = c[lead - 1] == K_AND && cx_find("Awhere.", w[lead - 1], 0);
    lead = me - lead;                                                    /* words of the clause before this one */
    if (cue && b < K_MARK) {
        i = cx_find(cue, w[me + 1], 1);
        if (i == 'N') bias += 20;
        if (i == 'M') bias -= 40;
    }
    p = w[a]; i = a < me - 1;                                            /* a, b: class before, after */
    a = c[a] == K_TO && cx_find("Adue according thanks prior access comes.", w[a - 1], 0) ? K_IN : c[a];     /* "due to import laws" */
    if (kind == CX_NV) {
        if (cue && a < K_MARK && cx_find(cue, p, 1) == 'P') bias -= 40;
        if (s && bias < 0 && !cue) bias = 0;                             /* that bias is for the adjective */
        n = cx_score(s, a);
        if (n < 5 || (b != K_IS && b != K_WILL && b != K_HAVE)) n += cx_score(2 + s, b);
        if (a == K_X && v <= K_THIS) n += s ? 2 : -1;        /* "my sister lives", "the world record" */
        else if (s && (a == K_X || a == K_NOUNS) && is_upper(*p) && v != K_MARK) n += a == K_X ? 2 : 5;   /* a name */
        if (s && a == K_X && fin && !(rel && is_upper(*p))) n -= 3;      /* "the tax increases hurt us", not "where Ann lives in Rome is" */
        else if (s && a == K_X && lead < 6 && !subj && c[me - lead] != K_IN && b != K_WE && b != K_COMMA && (b != K_MARK || v <= K_THIS) &&
                 cx_find("Aincrease decrease conduct convert produce extract contrast conflict alternate separate live.", at, 1)) n += 3;
                                                                         /* "demand increases in winter" */
        if (!s && a == K_THIS && v == K_NOUNS) n += 8;                   /* "rules that permit" */
        if (is_upper(*at) && a < K_MARK && is_upper(*p) && (b >= K_MARK || !is_upper(*w[me + 1]))) n -= 4;         /* "Delphian Records" */
        if (!s && a >= K_MARK && bias < 0 && b == K_X && is_upper(*at) && is_upper(*w[me + 1])) n -= 6;                 /* "Project Management" */
        if (!s && b == K_NOUNS && ((a >= K_MARK && bias < 0) || (cx_finite(c[me + 2]) && (a >= K_MARK || a == K_AND || (a == K_NOUNS && c[me + 2] != K_PAST))))) n -= 6;   /* "import duties went up", "contest winners" */
        if (!s && a > K_THIS && a != K_IN && a != K_OF) n += aux;        /* "why did the soldiers rebel" */
        return bias + n + i > 0;
    }
    if (kind == CX_USED)                /* "I used to live", "am used to the noise", but "is used to cut" */
        return b == K_TO && (a != K_IS || (b = c[me + 2]) <= K_THIS || b == K_YOU || b == K_ME || cx_find("Aing.", w[me + 2], 2));
    if (kind == CX_DOES) return a == K_THE;                              /* "the does", "two does" */
    if (kind == CX_CAPS) return is_upper(*at) && (at != text || cx_score(2, b) < 3);
    if (kind == CX_READ) {              /* past tense: "she read", "has read", "I read it yesterday" */
        if (a == K_HAVE || a == K_IS) return 1;
        if (a == K_X && b >= K_MARK && v <= K_THESE) return 0;   /* "a good read." */
        if (a == K_HE || a == K_X || a == K_THIS) return !aux;
        if (aux || a <= K_TO || a == K_WILL || a >= K_MARK) return 0;
    }
    if (kind == CX_LEAD && (a == K_IN || a == K_OF || (a == K_AND && p[1] == 's')) && b != K_X) return 1;   /* made of lead */
    if (kind == CX_ADJ && (a == K_IS || a == K_VERY) && b != K_X && b != K_NOUNS) return 1;
    if (kind == CX_CUE && cue && a < K_MARK && cx_find(cue, p, 1) == 'P') return 0;
    return bias > 0;
}

/* Phonemes of the lower-case word `low` when it is in the table, else 0. at = the same word inside text. */
static int cx_lookup(const char *low, const char *text, const char *at, uint8_t *out, int cap) {
    const uint8_t *e = CX_TAB, *q, *b; int n;
    for (; (n = ESP_G2P_READ_U8(e)) != 0; e += n + 1) {
        const char *r = low; int u, last, hd, kind, k = 0, s;
        for (q = e + 1; ; r++) {
            u = ESP_G2P_READ_U8(q++); last = u & 0x7F;
            if (*r != last || (u & 0x80)) break;
        }
        if (*r == last) r++;
        else if (u != ('e' | 0x80) || *r != 'i') continue;               /* no match; but us-ing, separat-ing */
        hd = ESP_G2P_READ_U8(q++); kind = hd & 7;
        if (*r == last && kind == CX_NV) r++;                            /* permit-t-ed, rebel-l-ing */
        if (*r) {
            if (last == 'e' && (*r == 'd' || *r == 'r')) r--;            /* use-d -> ed */
            k = cx_find("Ss A's Ded Rer Iing Lly.", r, 0);
            if (!k || (kind != CX_NV && k > 'D' && k != 'S') || (kind != CX_NV && k == 'D') || (k == 'R' && low[2] == 'v')) continue;   /* Dover */
        }
        for (b = q; !(ESP_G2P_READ_U8(b++) & 0x80); ) {}                 /* q = sense A, b = sense B, then cues */
        for (n = 0; !(ESP_G2P_READ_U8(b + n++) & 0x80); ) {}
        if (k == 'D' || k == 'I' || k == 'R') s = !(hd & 8) && !(k == 'R' && low[1] == 'l');   /* verb; clos-er */
        else if (k == 'L' || k == 'A' || (k && (kind != CX_NV || (hd & 8)))) s = 0;
        else s = cx_sense(kind, (hd >> 5) - 4, k == 'S', (hd & 16) ? (const char *)b + n : 0, text, at);
        last = s && ESP_G2P_READ_U8(b) == 0x80;                          /* sense B = sense A with a full "ate" */
        if (s && !last) q = b;
        n = 0; cap -= 4;
        do { u = ESP_G2P_READ_U8(q++); if (u & 0x7F) n = cx_expand((uint8_t)(u & 0x7F), out, n, cap); } while (!(u & 0x80));
        if (!n) return 0;                                                /* sense A is what the dictionary says */
        if (last) { out[n - 2] = ESP_PH_STRESS2; out[n - 1] = ESP_PH_E; out[n++] = ESP_PH_IH; out[n++] = ESP_PH_T; }
        cap += 4;
        if (k == 'S' || k == 'A') return append_plural_s(out, n, cap);
        if (k == 'D') return append_past_ed(out, n, cap);
        if (k == 'R') out[n++] = ESP_PH_ER;
        if (k == 'L') { out[n++] = ESP_PH_L; out[n++] = ESP_PH_I; }
        if (k == 'I') { out[n++] = ESP_PH_IH; out[n++] = ESP_PH_NG; }
        return n;
    }
    return 0;
}

/* emit_word() for a word of the input text, with its context. */
static G2P_NOINLINE void cx_emit_word(g2p_out_t *o, const char *low, const char *text, const char *at) {
    uint8_t ph[48];
    int n = cx_lookup(low, text, at, ph, (int)sizeof(ph));
    if (!n) { emit_word(o, low); return; }
    out_begin_word(o);
    for (int i = 0; i < n; i++) out_push(o, ph[i]);
}
