/* Word -> phonemes: a packed dictionary, regular endings, and spelling rules learned from CMUdict.
 * Included by g2p.c; tables in g2p_words_data.h.
 *
 * Spelling rules: one decision tree per letter, read from the last letter to the first. A tree asks for the letters
 * around it, the number of vowels before and after, and whether the stress is already placed; a leaf names the sound.
 * Trees and dictionary are bit streams of canonical Huffman codes. No heap, no RAM tables. */
#include "g2p_words_data.h"

typedef struct { const uint8_t *p; uint8_t bit; } wx_bits;
typedef struct { uint8_t at, cls; } wx_fix;               /* letter, sound: a correction to the trees */
enum { WX_WEAK = 63, WX_CPLX = 53, WX_MAXFIX = 12, WX_JUMP = 60 };

#if defined(__GNUC__) && !defined(__clang__)
  #define G2P_FAST __attribute__((noinline, optimize("O2")))   /* the innermost steps: speed before size */
#else
  #define G2P_FAST G2P_NOINLINE
#endif

/* The next 17 or more bits, from the top bit down. */
static G2P_NOINLINE uint32_t wx_peek(const wx_bits *b) {
    return (((uint32_t)ESP_G2P_READ_U8(b->p) << 24) | ((uint32_t)ESP_G2P_READ_U8(b->p + 1) << 16) | ((uint32_t)ESP_G2P_READ_U8(b->p + 2) << 8)) << b->bit;
}

static G2P_NOINLINE void wx_move(wx_bits *b, int n) { n += b->bit; b->p += n >> 3; b->bit = n & 7; }

/* Next symbol of a bit stream in code book k (table: number of code lengths, codes per length, symbols). */
static G2P_FAST int wx_sym(wx_bits *b, int k) {
    const uint8_t *t = WX_BOOKS + ESP_G2P_READ_U16(&WX_BOOK_AT[k]);
    const uint8_t *s = t + ESP_G2P_READ_U8(t) + 1;
    uint32_t w = wx_peek(b), code = 0;
    int l = 0, c;
    for (;;) {                                            /* at most 15 bits; every bit string is a code */
        code = code * 2 + (w >> 31);
        w <<= 1; c = ESP_G2P_READ_U8(t + ++l);
        if (code < (uint32_t)c) break;
        code -= (uint32_t)c; s += c;
    }
    wx_move(b, l);
    return ESP_G2P_READ_U8(s + code);
}

/* Next node of a tree. WX_JUMP: 14 bits come first, the length of the node's "yes" branch. */
static G2P_NOINLINE int wx_node(wx_bits *b, int v, int *jump) {
    int s = wx_sym(b, WX_O0 + v);
    *jump = 0;
    if (s == WX_JUMP) { *jump = (int)(wx_peek(b) >> 18); wx_move(b, 14); s = wx_sym(b, WX_O0 + v); }
    return s;
}

/* Spelling rules for w[0..len-1] (lower-case letters only), with nf corrections sorted from the last letter. */
static G2P_NOINLINE int wx_rules(const char *w, int len, const wx_fix *fix, int nf, uint8_t *out, int cap) {
    static const int8_t POS[9] ESP_G2P_PROGMEM = { -4, -3, -2, -1, 1, 2, 3, 4, 5 }, NEAR[5] ESP_G2P_PROGMEM = { -2, -1, 1, 2, 3 };
    static const uint8_t PAIR[10][2] ESP_G2P_PROGMEM = {
        { ESP_PH_AA, ESP_PH_LONG }, { ESP_PH_AO, ESP_PH_LONG }, { ESP_PH_A, ESP_PH_UH }, { ESP_PH_A, ESP_PH_IH }, { ESP_PH_E, ESP_PH_IH },
        { ESP_PH_O, ESP_PH_UH }, { ESP_PH_AO, ESP_PH_IH }, { ESP_PH_U, ESP_PH_LONG }, { ESP_PH_ER3, ESP_PH_LONG }, { ESP_PH_I, ESP_PH_LONG } };
    uint8_t L[44], cls[32], u[76], from[76];              /* L: letters 1..26 with room on both sides */
    int i, k, n = 0, nb = 0, na = 0, dist = 0, stress = 0, silent = 0, olen = 0, first = -1;
    uint32_t vow = 0;
#define WX_IS(l, set) ((ESP_G2P_READ_U32(&WX_SETS[set]) >> (l)) & 1)
    if (len > 30) len = 30;
    memset(L, 0, sizeof(L));
    for (i = 0; i < len; i++) L[5 + i] = (uint8_t)(w[i] - 'a' + 1);
    for (i = 0; i < len; i++) if (WX_IS(L[5 + i], 0) && !(w[i] == 'u' && i && w[i - 1] == 'q')) vow |= 1u << i;
    if (len > 2 && w[len - 1] == 'e' && !((vow >> (len - 2)) & 1)) vow &= ~(1u << (len - 1));
    for (i = 0; i < len; i++) if ((vow >> i & 3) == 1) nb++;         /* vowel groups */
    for (i = len - 1; i >= 0; i--) {
        const uint8_t *x = L + 5 + i;
        int l = *x, v = (int)WX_IS(l, 0), c, more;
        const uint8_t *q;
        if ((vow >> i & 3) == 1) nb--;                    /* groups that end before this letter */
        if (nf && fix->at == i) { c = fix->cls; fix++; nf--; }
        else {
            wx_bits b;
            b.p = WX_TREES + ESP_G2P_READ_U16(&WX_TREE_AT[l - 1]); b.bit = 0;
            for (;;) {
                int jump, r, s = wx_node(&b, v, &jump);
                if (!s) { c = wx_sym(&b, WX_L0 + v); break; }
                if (s <= 12) {
                    r = s <= 9 ? x[(int8_t)ESP_G2P_READ_U8(&POS[s - 1])] : len > s - 10 ? L[5 + len - (s - 9)] : 0;
                    r = r == wx_sym(&b, WX_V);
                } else if ((s -= 13) < 30) r = (int)WX_IS(x[(int8_t)ESP_G2P_READ_U8(&NEAR[s % 5])], s / 5);
                else if ((s -= 30) < 3) r = nb > s;
                else if (s < 7) r = na > s - 3;
                else if (s < 9) r = s == 7 ? stress : silent;
                else r = dist > s - 9;
                if (!r) for (k = 1; ; ) {                 /* step over the "yes" branch */
                    if (jump) { wx_move(&b, jump); k--; }
                    if (!k) break;
                    s = wx_node(&b, v, &jump);
                    if (!s) { wx_sym(&b, WX_L0 + v); k--; } else { if (s <= 12) wx_sym(&b, WX_V); k++; }
                }
            }
        }
        cls[i] = (uint8_t)c;
        if ((vow >> i & 1) && !(i && (vow >> (i - 1) & 1))) na++;
        q = WX_UNITS + ESP_G2P_READ_U16(&WX_UNIT_AT[l - 1]);
        while (c && q < WX_UNITS + sizeof(WX_UNITS) - 1) if (ESP_G2P_READ_U8(q++) & 0x80) c--;
        silent = ESP_G2P_READ_U8(q) == 0x80;
        do {                                              /* what later letters may ask: stress placed, vowels since */
            more = ESP_G2P_READ_U8(q++); k = more & 63;
            if (more & 0x40) { stress = 1; dist = 0; }
            else if (k >= WX_CPLX || is_vowel_ph((uint8_t)k)) dist++;
        } while (!(more & 0x80));
        if (dist > 3) dist = 3;
    }
    for (i = 0; i < len; i++) {                           /* all sounds in order; exactly one main stress */
        const uint8_t *q = WX_UNITS + ESP_G2P_READ_U16(&WX_UNIT_AT[L[5 + i] - 1]);
        int c = cls[i];
        while (c && q < WX_UNITS + sizeof(WX_UNITS) - 1) if (ESP_G2P_READ_U8(q++) & 0x80) c--;
        do {
            c = ESP_G2P_READ_U8(q++); k = c & 0x7F;
            if (k && n < 71) {
                if (k & 0x40) { if (first < 0) first = n; else if ((k &= 63) > WX_CPLX + 7) k = k == WX_WEAK ? k : k == WX_CPLX + 8 ? ESP_PH_ER : ESP_PH_I; }
                u[n] = (uint8_t)k; from[n++] = (uint8_t)i;
            }
        } while (!(c & 0x80));
    }
    u[n] = u[n + 1] = u[n + 2] = u[n + 3] = 0;
    for (k = 0; first < 0 && k < 2; k++)                  /* no stress: the first full vowel, else the first vowel */
        for (i = 0; i < n && first < 0; i++)
            if (u[i] >= WX_CPLX ? (k || u[i] != WX_WEAK) : is_vowel_ph(u[i]) && (k || (u[i] != ESP_PH_ER && u[i] != ESP_PH_I))) { first = i; u[i] |= 0x40; }
    /* Second stress (bit 7), where CMUdict mostly has it: a full vowel two or more vowels away from the main stress, or right behind
     * it inside the word (under-stand, down-load; not win-dow, vid-e-o, val-ue-s). k: this vowel, counted from the main stress. */
    for (i = k = 0; i < first; i++) k -= u[i] >= WX_CPLX || is_vowel_ph(u[i]);
    for (i = 0; i < n; i++) {
        int p = u[i] & 63;
        if (p < WX_CPLX && !is_vowel_ph((uint8_t)p)) continue;
        if (p == ESP_PH_I && (u[i] & 0x40)) u[i] = 0x40 | (WX_CPLX + 9);                 /* a stressed i is long */
        if ((p >= WX_CPLX ? p != WX_WEAK || (k < -1 && w[from[i]] == 'i') : p == ESP_PH_AE || p == ESP_PH_EH || p == ESP_PH_UH || p == ESP_PH_AH) &&
            (k < -1 || (k > 0 && (u[i + 1] ? k > 1 || p != WX_CPLX + 7 : k > 1 && p != WX_CPLX + 5)))) u[i] |= 0x80;
        k++;
    }
    for (i = 0; i < n; i++) {
        int p = u[i] & 63, nx = u[i + 1] & 63, prev = i ? u[i - 1] & 63 : 0;
        char ch = w[from[i]];
        const int us = p == WX_WEAK && ch == 'u' && nx == ESP_PH_W && w[from[i + 1]] == 'u';     /* us-u-al: one long u, no w */
        if (us) p = WX_CPLX + 7;
        if (u[i] & 0xC0) lts_push(out, &olen, cap, u[i] & 0x40 ? ESP_PH_STRESS1 : ESP_PH_STRESS2);
        if (p == WX_WEAK) {                               /* the weak vowel, by its letter */
            p = ESP_PH_SCHWA;
            if (u[i] & 0x40) p = ESP_PH_AH;
            else if (u[i] & 0x80) p = ESP_PH_IH;
            else if (ch == 'u' && !from[i]) p = ESP_PH_AH;                                /* un-, up- */
            else if (ch == 'e') {
                if ((nx == ESP_PH_D && u[i + 2] != ESP_PH_ZH) || nx == ESP_PH_Z ||
                    (from[i] == 1 && (prev == ESP_PH_B || prev == ESP_PH_D || prev == ESP_PH_R || prev == ESP_PH_S))) p = ESP_PH_IH_BAR;
                else if (!from[i] || (nx == ESP_PH_D) || (nx && nx != ESP_PH_L && nx != ESP_PH_M && nx != ESP_PH_N && nx != ESP_PH_S)) p = ESP_PH_IH;
            } else if (ch == 'i' || ch == 'y') { if (nx != ESP_PH_L || u[i + 2]) p = ESP_PH_IH; }
            else if (ch == 'a' && nx == ESP_PH_D && u[i + 2] == ESP_PH_ZH) p = ESP_PH_IH;
        } else if (p == WX_CPLX + 9 && nx == ESP_PH_R && (u[i] & 0x40)) p = ESP_PH_IH;       /* here, zero: like ear */
        else if (p >= WX_CPLX) {
            lts_push(out, &olen, cap, ESP_G2P_READ_U8(&PAIR[p - WX_CPLX][0]));
            p = ESP_G2P_READ_U8(&PAIR[p - WX_CPLX][1]);
        } else if (p == ESP_PH_T && i && !(u[i + 1] & 0xC0) && (prev >= WX_CPLX || prev == ESP_PH_R || is_vowel_ph((uint8_t)prev)) &&
                   (nx >= WX_CPLX || is_vowel_ph((uint8_t)nx)) && !(nx == WX_WEAK && (u[i + 2] & 63) == ESP_PH_N)) p = ESP_PH_FLAP;
        if (p == ESP_PH_T && i && nx == WX_WEAK && u[i + 2] == ESP_PH_N && (prev == ESP_PH_R || (u[i - 1] & 0x40)) && prev != ESP_PH_N &&
            !(u[i + 3] >= WX_CPLX || is_vowel_ph(u[i + 3]))) { p = ESP_PH_GLOT; i++; }     /* button, certain */
        lts_push(out, &olen, cap, (uint8_t)p);
        if ((p == ESP_PH_ER || (u[i] & 63) == WX_CPLX + 8) && (nx >= WX_CPLX || is_vowel_ph((uint8_t)nx))) lts_push(out, &olen, cap, ESP_PH_R);
        i += us;
    }
    return olen;
}

/* Dictionary: phonemes of the word, or 0. The words themselves are not stored: a hash names the group (about 32 words) and a
 * check number of WX_CHECK bits names the word. gen.py picks each group's salt so that no known word or stem that is not in
 * the dictionary is taken for one that is; an unknown string is, about once in 1,000 lookups (WX_CHECK 15).
 * A group: the check numbers in rising order (Golomb-Rice differences), then the entries in the same order. */
static G2P_NOINLINE int wx_dict(const char *w, uint8_t *out, int cap) {
    uint32_t h = WX_SEED, f;
    int g, i, n, c, at = -1, len = (int)strlen(w);
    wx_bits b;
#ifdef WX_TRACE
    WX_TRACE(w);
#endif
    for (i = 0; i < len; i++) h = (h ^ (uint8_t)w[i]) * 16777619u;
    g = (int)(((h >> 16) * WX_GROUPS) >> 16);
    h ^= ESP_G2P_READ_U8(&WX_SALT[g]) * 0x9E3779B1u;
    h ^= h >> 15; h *= 0x85EBCA6Bu; h >>= 32 - WX_CHECK;
    b.p = WX_DICT + ESP_G2P_READ_U16(&WX_DICT_AT[g]); b.bit = 0;
    n = ESP_G2P_READ_U8(&WX_COUNT[g]);
    for (i = 0, f = 0; i < n; i++) {
        uint32_t v;
        while ((v = wx_peek(&b)) >> 31) { f += 1u << WX_RICE; wx_move(&b, 1); }
        f += v >> (31 - WX_RICE);                         /* the 0 that ends the count, then WX_RICE bits */
        wx_move(&b, 1 + WX_RICE);
        if (f == h) at = i;
        else if (f > h && at < 0) return 0;
    }
    if (at < 0) return 0;
    for (;; at--) {
        c = wx_sym(&b, WX_G);
        if (c) {                                          /* corrections to the spelling rules */
            wx_fix x[WX_MAXFIX];
            for (n = 0, i = len; c; c = wx_sym(&b, WX_H)) {
                int v = wx_sym(&b, WX_F0 + (c & 1));
                i -= (c + 1) >> 1;
                if (n < WX_MAXFIX && i >= 0) { x[n].at = (uint8_t)i; x[n++].cls = (uint8_t)v; }
            }
            if (!at) {
                for (i = 0; i < len; i++) if (w[i] < 'a' || w[i] > 'z') return 0;       /* a false match: not a plain word */
                return wx_rules(w, len, x, n, out, cap);
            }
        } else {                                          /* all phonemes */
            for (n = 0, i = 0; (c = wx_sym(&b, WX_I0 + i)) != 0; ) {
                if (n < cap) out[n++] = (uint8_t)c;
                i = c == ESP_PH_STRESS1 || c == ESP_PH_STRESS2 ? 1 : c == ESP_PH_LONG || is_vowel_ph((uint8_t)c) ? 2 : 0;
            }
            if (!at) return n;
        }
    }
}

/* Phonemes of a lower-case word: dictionary, regular ending of a dictionary word (also two: research-er-s),
 * then the spelling rules. deep > 0: called for a stem, 0 when the dictionary does not help. */
static G2P_NOINLINE int wx_word(const char *w, uint8_t *out, int cap, int deep) {
    char s[32];
    int len = (int)strlen(w), n, i, k;
    if ((len < 9 || w[len - 2] != '\'') && (n = wx_dict(w, out, cap)) != 0) return n;       /* not "somebody's" */
    n = 0;
    if (len > 30) len = 30;
    for (i = 0; i < len && w[i] != '\''; i++) {}
    if (i < len) {                                        /* John's, it'll, who'd, could've, isn't */
        char c = w[i + 1];
        if (i == 1 && len > 4 && w[0] == 'o' && w[3] != '\'') {           /* O'Brien */
            out[0] = ESP_PH_O; out[1] = ESP_PH_UH;
            return 2 + wx_word(w + 2, out + 2, cap - 2, 0);
        }
        if (c == 't' && w[len - 1] == 's') {              /* don'ts */
            memcpy(s, w, (size_t)len); s[len - 1] = 0;
            return append_plural_s(out, wx_word(s, out, cap - 2, 0), cap);
        }
        memcpy(s, w, (size_t)i); s[i] = 0;
        if (c == 't' && i > 2 && s[i - 1] == 'n') s[i - 1] = 0;
        if (!i || !(n = wx_word(s, out, cap - 4, 0)) || c == 'm' || !c) return n;
        if (c == 's') return append_plural_s(out, n, cap);
        k = is_vowel_ph(out[n - 1]) || out[n - 1] == ESP_PH_LONG;
        if (c == 'd') { if (k) out[n++] = ESP_PH_D; else { out[n++] = ESP_PH_SCHWA; out[n++] = ESP_PH_D; } return n; }
        if (c == 'r') { out[n++] = ESP_PH_ER; return n; }
        if (!k || c == 't') out[n++] = ESP_PH_SCHWA;
        if (c == 't') { out[n - 1] = ESP_PH_SCHWA; out[n++] = ESP_PH_N; }
        out[n++] = c == 'l' ? ESP_PH_L : c == 'v' ? ESP_PH_V : ESP_PH_T;
        return n;
    }
    /* endings after a dictionary word: s ed ing er est ly ness ment ful less */
    for (k = 0; k < 10; k++) {
        static const char END[10][5] ESP_G2P_PROGMEM = { "s", "ed", "ing", "er", "est", "ly", "ness", "ment", "ful", "less" };
        static const uint8_t SND[10][5] ESP_G2P_PROGMEM = { {0}, {0}, { ESP_PH_IH, ESP_PH_NG }, { ESP_PH_ER }, { ESP_PH_IH_BAR, ESP_PH_S, ESP_PH_T },
            { ESP_PH_L, ESP_PH_I }, { ESP_PH_N, ESP_PH_SCHWA, ESP_PH_S }, { ESP_PH_M, ESP_PH_SCHWA, ESP_PH_N, ESP_PH_T }, { ESP_PH_F, ESP_PH_UH, ESP_PH_L },
            { ESP_PH_L, ESP_PH_SCHWA, ESP_PH_S } };
        char e[5];
        int t;
        read_progmem_str(END[k], e, sizeof(e));
        i = len - (int)strlen(e);
        if (i < 3 - (k == 0) || !ends_with(w, len, e) || (!k && w[i - 1] == 's')) continue;
        for (t = 0; t < 4 && !n; t++) {                   /* love-d, wait-ed, stop-p-ed, carr-i-ed */
            memcpy(s, w, (size_t)i); s[i] = 0;
            if (t == 0) { if (k < 1 || k > 5 || (k == 5 && s[i - 1] == 'l')) continue; if (k == 5) s[i++] = 'l'; s[i] = 'e'; s[i + 1] = 0; if (k == 5) i--; }
            if (t == 1 && k && k < 5 && i < 5 && is_vowel_ch(s[i - 2]) && !is_vowel_ch(s[i - 1]) && !memchr("wxy", s[i - 1], 3) &&
                (i < 3 || (!is_vowel_ch(s[i - 3]) && (i < 4 || !is_vowel_ch(s[0]))))) continue;       /* ton-er would be tonner */
            if (t == 2) { if (k == 0 ? !(s[i - 1] == 'e' && i > 3 && memchr("xszho", s[i - 2], 5)) : (k > 4 || i < 4 || s[i - 1] != s[i - 2] || s[i - 1] == 's')) continue; s[i - 1] = 0; }
            if (t == 3) { if (k == 0 && s[i - 1] == 'e') s[--i] = 0; if (k == 2 || s[i - 1] != 'i') continue; s[i - 1] = 'y'; }
            n = deep < 2 ? wx_word(s, out, cap - 4, deep + 1) : wx_dict(s, out, cap - 4);
        }
        if (n) {
            if (k == 0) return append_plural_s(out, n, cap);
            if (k == 1) return append_past_ed(out, n, cap);
            if (k == 5 && out[n - 1] == ESP_PH_L) n--;
            if (k > 1 && k < 5 && (out[n - 1] == ESP_PH_ER || (n > 1 && out[n - 2] == ESP_PH_ER3))) out[n++] = ESP_PH_R;            /* offer-ing */
            for (t = 0; t < 5 && (i = ESP_G2P_READ_U8(&SND[k][t])) != 0; t++) out[n++] = (uint8_t)i;
            return n;
        }
    }
    /* un- re- de- dis- mis- pre- non- in front of a dictionary word: un-plug, re-fill */
    for (k = 0; k < 7 && deep < 2; k++) {
        static const char PRE[7][4] ESP_G2P_PROGMEM = { "un", "dis", "mis", "non", "re", "pre", "de" };
        static const uint8_t PSND[7][4] ESP_G2P_PROGMEM = { { ESP_PH_AH, ESP_PH_N }, { ESP_PH_D, ESP_PH_IH, ESP_PH_S }, { ESP_PH_M, ESP_PH_IH, ESP_PH_S },
            { ESP_PH_N, ESP_PH_AA, ESP_PH_N }, { ESP_PH_R, ESP_PH_I, ESP_PH_LONG }, { ESP_PH_P, ESP_PH_R, ESP_PH_I }, { ESP_PH_D, ESP_PH_I } };
        read_progmem_str(PRE[k], s, 5);
        i = (int)strlen(s);
        if (len < i + 4 || memcmp(w, s, (size_t)i)) continue;
        while (n < 4 && (i = ESP_G2P_READ_U8(&PSND[k][n])) != 0) out[n++] = (uint8_t)i;
        /* un-, dis-, mis-, non- come off any word, the others only when the dictionary knows the rest */
        i = wx_word(w + strlen(s), out + n, cap - n, deep || k >= 4 || !memcmp(w, "uni", 3) || !memcmp(w, "under", 5));
        if (i) return n + i;
        n = 0;
    }
    if (deep) return 0;
    for (i = 0; i < len && w[i] >= 'a' && w[i] <= 'z'; i++) {}
    return wx_rules(w, i, 0, 0, out, cap);
}
