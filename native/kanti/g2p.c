/*
 * English text to phonemes for the Kanti voices (52 KB flash with all tables, about 1.7 KB of stack, no static RAM)
 *
 * Pure C99, zero heap allocation, zero mutable static globals, PROGMEM-ready.
 * Pipeline:
 *   1. Streaming text normalizer (numbers 0..9999, years, decimals, times,
 *      percentages, currency, ordinals, abbreviations, acronyms, contractions).
 *   2. Words (g2p_words.h): a packed dictionary, regular endings, and spelling rules learned from CMUdict. No entry comes from
 *      another speech program.
 *   3. Words with two pronunciations (g2p_ctx.h), numbers, units, abbreviations and Roman numerals (g2p_norm.h).
 *   4. Per-token prosody flag pass (is_question, is_excl, is_punct, dist_to_punct).
 */

#include "g2p.h"

#include <string.h>
#include "g2p_ctx_data.h"

#if defined(__GNUC__) || defined(__clang__)
  #define G2P_NOINLINE __attribute__((noinline))
#else
  #define G2P_NOINLINE
#endif

/* -------------------------------------------------------------------------
 * Compact PROGMEM Helper Tables (UTF-8 vocab, letter names, number words)
 * ------------------------------------------------------------------------- */

/* Compact packed UTF-8 representation for debugging (3 bytes max per symbol + NUL) */
static const char G2P_VOCAB_UTF8[ESP_PH_VOCAB_SIZE][4] ESP_G2P_PROGMEM = {
    "",    " ",   "!",   "\"",  ",",   ".",   ":",   ";",   "?",
    "a",   "b",   "d",   "e",   "f",   "h",   "i",   "j",   "k",
    "l",   "m",   "n",   "o",   "p",   "s",   "t",   "u",   "v",
    "w",   "z",
    "\xC3\xA6",       /* 29: æ */
    "\xC3\xB0",       /* 30: ð */
    "\xC5\x8B",       /* 31: ŋ */
    "\xC9\x90",       /* 32: ɐ */
    "\xC9\x91",       /* 33: ɑ */
    "\xC9\x94",       /* 34: ɔ */
    "\xC9\x99",       /* 35: ə */
    "\xC9\x9A",       /* 36: ɚ */
    "\xC9\x9B",       /* 37: ɛ */
    "\xC9\x9C",       /* 38: ɜ */
    "\xC9\xA1",       /* 39: ɡ */
    "\xC9\xAA",       /* 40: ɪ */
    "\xC9\xB9",       /* 41: ɹ */
    "\xC9\xBE",       /* 42: ɾ */
    "\xCA\x83",       /* 43: ʃ */
    "\xCA\x8A",       /* 44: ʊ */
    "\xCA\x8C",       /* 45: ʌ */
    "\xCA\x92",       /* 46: ʒ */
    "\xCA\x94",       /* 47: ʔ */
    "\xCB\x88",       /* 48: ˈ */
    "\xCB\x8C",       /* 49: ˌ */
    "\xCB\x90",       /* 50: ː */
    "\xCE\xB8",       /* 51: θ */
    "\xE1\xB5\xBB"    /* 52: ᵻ */
};

/* Spoken names of letters A-Z (used for acronyms like ESP, USB, CPU, LED, API, AI).
 * Format: length (0..6) followed by raw phoneme IDs (no stress; caller adds stress). */
static const uint8_t G2P_LETTER_IPA[26][7] ESP_G2P_PROGMEM = {
    {2, ESP_PH_E, ESP_PH_IH, 0, 0, 0, 0},                         /* A: eɪ */
    {3, ESP_PH_B, ESP_PH_I, ESP_PH_LONG, 0, 0, 0},                /* B: biː */
    {3, ESP_PH_S, ESP_PH_I, ESP_PH_LONG, 0, 0, 0},                /* C: siː */
    {3, ESP_PH_D, ESP_PH_I, ESP_PH_LONG, 0, 0, 0},                /* D: diː */
    {2, ESP_PH_I, ESP_PH_LONG, 0, 0, 0, 0},                       /* E: iː */
    {2, ESP_PH_EH, ESP_PH_F, 0, 0, 0, 0},                         /* F: ɛf */
    {4, ESP_PH_D, ESP_PH_ZH, ESP_PH_I, ESP_PH_LONG, 0, 0},        /* G: dʒiː */
    {4, ESP_PH_E, ESP_PH_IH, ESP_PH_T, ESP_PH_SH, 0, 0},          /* H: eɪtʃ */
    {2, ESP_PH_A, ESP_PH_IH, 0, 0, 0, 0},                         /* I: aɪ */
    {4, ESP_PH_D, ESP_PH_ZH, ESP_PH_E, ESP_PH_IH, 0, 0},          /* J: dʒeɪ */
    {3, ESP_PH_K, ESP_PH_E, ESP_PH_IH, 0, 0, 0},                  /* K: keɪ */
    {2, ESP_PH_EH, ESP_PH_L, 0, 0, 0, 0},                         /* L: ɛl */
    {2, ESP_PH_EH, ESP_PH_M, 0, 0, 0, 0},                         /* M: ɛm */
    {2, ESP_PH_EH, ESP_PH_N, 0, 0, 0, 0},                         /* N: ɛn */
    {2, ESP_PH_O, ESP_PH_UH, 0, 0, 0, 0},                         /* O: oʊ */
    {3, ESP_PH_P, ESP_PH_I, ESP_PH_LONG, 0, 0, 0},                /* P: piː */
    {4, ESP_PH_K, ESP_PH_J, ESP_PH_U, ESP_PH_LONG, 0, 0},         /* Q: kjuː */
    {3, ESP_PH_AA, ESP_PH_LONG, ESP_PH_R, 0, 0, 0},               /* R: ɑːɹ */
    {2, ESP_PH_EH, ESP_PH_S, 0, 0, 0, 0},                         /* S: ɛs */
    {3, ESP_PH_T, ESP_PH_I, ESP_PH_LONG, 0, 0, 0},                /* T: tiː */
    {3, ESP_PH_J, ESP_PH_U, ESP_PH_LONG, 0, 0, 0},                /* U: juː */
    {3, ESP_PH_V, ESP_PH_I, ESP_PH_LONG, 0, 0, 0},                /* V: viː */
    {6, ESP_PH_D, ESP_PH_AH, ESP_PH_B, ESP_PH_SCHWA, ESP_PH_L, ESP_PH_J}, /* W: dʌbəljuː (handled) */
    {3, ESP_PH_EH, ESP_PH_K, ESP_PH_S, 0, 0, 0},                  /* X: ɛks */
    {3, ESP_PH_W, ESP_PH_A, ESP_PH_IH, 0, 0, 0},                  /* Y: waɪ */
    {3, ESP_PH_Z, ESP_PH_I, ESP_PH_LONG, 0, 0, 0}                 /* Z: ziː */
};

/* Number words (short ASCII keys fed directly through our dictionary/G2P!) */
static const char G2P_NUM_ONES[20][10] ESP_G2P_PROGMEM = {
    "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
    "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
    "seventeen", "eighteen", "nineteen"
};

static const char G2P_NUM_TENS[10][8] ESP_G2P_PROGMEM = {
    "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"
};

static const char G2P_ORD_ONES[20][12] ESP_G2P_PROGMEM = {
    "zeroth", "first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth",
    "tenth", "eleventh", "twelfth", "thirteenth", "fourteenth", "fifteenth", "sixteenth",
    "seventeenth", "eighteenth", "nineteenth"
};

static const char G2P_ORD_TENS[10][11] ESP_G2P_PROGMEM = {
    "", "", "twentieth", "thirtieth", "fortieth", "fiftieth", "sixtieth", "seventieth", "eightieth", "ninetieth"
};

/* -------------------------------------------------------------------------
 * Small Pure-C Character Helpers (no <ctype.h> locale overhead)
 * ------------------------------------------------------------------------- */
static int is_alpha(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
}
/* U+00C0..U+00FF in UTF-8. Only fold letters with an ASCII base and an
 * accent. Dots leave symbols and letters such as AE ligatures alone. */
static const char G2P_LATIN1[64] ESP_G2P_PROGMEM =
    "AAAAAA.CEEEEIIII" ".NOOOOO..UUUUY.."
    "aaaaaa.ceeeeiiii" ".nooooo..uuuuy.y";

static char word_letter(const char *p) {
    if (is_alpha(*p)) return *p;
    if ((uint8_t)p[0] != 0xc3 || ((uint8_t)p[1] & 0xc0) != 0x80) return 0;
    char c = (char)ESP_G2P_READ_U8(&G2P_LATIN1[(uint8_t)p[1] & 63]);
    return c == '.' ? 0 : c;
}
static int combining_mark(const char *p) {
    /* U+0300..U+036F, as in i followed by a combining diaeresis. */
    uint8_t c = (uint8_t)*p;
    if (c != 0xcc && c != 0xcd) return 0;
    uint8_t b = (uint8_t)p[1];
    return b >= 0x80 && b <= (c == 0xcc ? 0xbf : 0xaf);
}
static const char *after_letter(const char *p) {
    p += (uint8_t)*p < 128 ? 1 : 2;
    while (combining_mark(p)) p += 2;
    return p;
}
static int is_upper(char c) {
    return (c >= 'A' && c <= 'Z');
}
static int is_digit(char c) {
    return (c >= '0' && c <= '9');
}
static char to_lower(char c) {
    return (c >= 'A' && c <= 'Z') ? (char)(c + ('a' - 'A')) : c;
}
static int is_vowel_ch(char c) {
    c = to_lower(c);
    return (c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u');
}
static int is_space_ch(char c) {
    return (c == ' ' || c == '\t' || c == '\r' || c == '\n');
}
static int is_punct_id(uint8_t id) {
    return (id == ESP_PH_COMMA || id == ESP_PH_DOT || id == ESP_PH_EXCL ||
            id == ESP_PH_QUEST || id == ESP_PH_COLON || id == ESP_PH_SEMI);
}

/* Output stream state (lives entirely on caller's stack: 16 bytes!) */
typedef struct {
    uint8_t *buf;
    int      len;
    int      cap;
    uint8_t  need_space;
} g2p_out_t;

static void out_push(g2p_out_t *o, uint8_t id) {
    if (o->len < o->cap) {
        o->buf[o->len++] = id;
    }
}

static void out_begin_word(g2p_out_t *o) {
    if (o->need_space && o->len > 1 && o->buf[o->len - 1] != ESP_PH_SPACE) {
        out_push(o, ESP_PH_SPACE);
    }
    o->need_space = 1;
}

static void out_punct(g2p_out_t *o, uint8_t punct_id) {
    /* Attach punctuation directly to preceding token (no leading space) */
    if (o->len > 1 && o->buf[o->len - 1] == ESP_PH_SPACE) {
        o->len--;
    }
    if (o->len > 1 && o->buf[o->len - 1] == punct_id) {
        /* Collapse repeated punctuation like "..." or "!!" */
        o->need_space = 1;
        return;
    }
    out_push(o, punct_id);
    o->need_space = 1;
}

/* Copy a PROGMEM C-string into a tiny stack buffer */
static void read_progmem_str(const char *src, char *dst, size_t max_len) {
    size_t i = 0;
    while (i + 1 < max_len) {
        char c = (char)ESP_G2P_READ_U8(src + i);
        dst[i] = c;
        if (c == '\0') return;
        i++;
    }
    dst[i] = '\0';
}

/* -------------------------------------------------------------------------
 * 1. Phoneme pairs: a byte from 53 up in the table of g2p_ctx_data.h stands for two others
 * ------------------------------------------------------------------------- */

/* Append symbol sym to dst, with an explicit stack (no recursion). */
static int cx_expand(uint8_t sym, uint8_t *dst, int dst_len, int cap) {
    uint8_t stk[16];
    int sp = 0;
    stk[sp++] = sym;
    while (sp > 0) {
        uint8_t cur = stk[--sp];
        if (cur < ESP_PH_VOCAB_SIZE) {
            if (dst_len < cap) dst[dst_len++] = cur;
        } else {
            uint8_t idx = (uint8_t)(cur - ESP_PH_VOCAB_SIZE);
            if (idx < sizeof(CX_PAIRS) / 2 && sp + 2 <= 16) {
                /* Push right first so left is popped first */
                stk[sp++] = ESP_G2P_READ_U8(&CX_PAIRS[idx][1]);
                stk[sp++] = ESP_G2P_READ_U8(&CX_PAIRS[idx][0]);
            }
        }
    }
    return dst_len;
}


/* -------------------------------------------------------------------------
 * 2. Phonological Assimilation Helpers (for -s/-es, -ed, -ing, etc.)
 * ------------------------------------------------------------------------- */
static int is_sibilant_ph(uint8_t p) {
    return (p == ESP_PH_S || p == ESP_PH_Z || p == ESP_PH_SH || p == ESP_PH_ZH);
}
static int is_voiceless_ph(uint8_t p) {
    return (p == ESP_PH_P || p == ESP_PH_T || p == ESP_PH_K || p == ESP_PH_F ||
            p == ESP_PH_TH || p == ESP_PH_S || p == ESP_PH_SH);
}
static int is_vowel_ph(uint8_t p) {
    return (p == ESP_PH_A || p == ESP_PH_E || p == ESP_PH_I || p == ESP_PH_O ||
            p == ESP_PH_U || p == ESP_PH_AE || p == ESP_PH_TURN_A || p == ESP_PH_AA ||
            p == ESP_PH_AO || p == ESP_PH_SCHWA || p == ESP_PH_ER || p == ESP_PH_EH ||
            p == ESP_PH_ER3 || p == ESP_PH_IH || p == ESP_PH_UH || p == ESP_PH_AH ||
            p == ESP_PH_IH_BAR);
}

static G2P_NOINLINE int append_plural_s(uint8_t *buf, int len, int cap) {
    if (len <= 0) return len;
    uint8_t last = buf[len - 1];
    if (is_sibilant_ph(last)) {
        if (len < cap) buf[len++] = ESP_PH_IH_BAR;
        if (len < cap) buf[len++] = ESP_PH_Z;
    } else if (is_voiceless_ph(last)) {
        if (len < cap) buf[len++] = ESP_PH_S;
    } else {
        if (len < cap) buf[len++] = ESP_PH_Z;
    }
    return len;
}

static G2P_NOINLINE int append_past_ed(uint8_t *buf, int len, int cap) {
    if (len <= 0) return len;
    uint8_t last = buf[len - 1];
    if (last == ESP_PH_T || last == ESP_PH_D || last == ESP_PH_FLAP) {
        if (last == ESP_PH_T && len >= 2 && is_vowel_ph(buf[len - 2])) {
            buf[len - 1] = ESP_PH_FLAP;
        }
        if (len < cap) buf[len++] = ESP_PH_IH_BAR;
        if (len < cap) buf[len++] = ESP_PH_D;
    } else if (is_voiceless_ph(last)) {
        if (len < cap) buf[len++] = ESP_PH_T;
    } else {
        if (len < cap) buf[len++] = ESP_PH_D;
    }
    return len;
}

/* -------------------------------------------------------------------------
 * 3. Compact English Letter-to-Sound (LTS) Rule Engine
 * ------------------------------------------------------------------------- */

#if defined(__GNUC__) && !defined(__clang__)
  /* From here on (spelling rules, context rules, text normaliser) compile for size: this runs once per word, so speed
   * does not matter, and it pays back most of the flash of the context tables. */
  #pragma GCC push_options
  #pragma GCC optimize ("Os")
#endif
static int ends_with(const char *w, int len, const char *suf) {
    int slen = (int)strlen(suf);
    if (len < slen) return 0;
    return memcmp(w + len - slen, suf, (size_t)slen) == 0;
}

static void lts_push(uint8_t *out, int *olen, int cap, uint8_t p) {
    if (*olen < cap) out[(*olen)++] = p;
}

#include "g2p_words.h"
int esp_g2p_word_rules_only(const char *word, uint8_t *out_ids, int max_ids) {
    int n = 0;
    while (word[n] >= 'a' && word[n] <= 'z') n++;
    return n ? wx_rules(word, n, 0, 0, out_ids, max_ids) : 0;
}

static void emit_acronym(g2p_out_t *o, const char *s, int len);
/* Emit a single lowercase ASCII word into the output stream */
static G2P_NOINLINE void emit_word(g2p_out_t *o, const char *word) {
    uint8_t tmp[48];
    int k = 0;
    while (word[k] >= 'a' && word[k] <= 'z' && !is_vowel_ch(word[k]) && word[k] != 'y') k++;
    const int own = k > 1 && word[k] == '\'' && word[k + 1] == 's' && !word[k + 2];           /* LLC's, TV's */
    if ((!word[k] || own) && k < 6 && (k > 1 ? word[k - 1] != word[k - 2] : word[0] != 's' && word[0] != 't') && !wx_dict(word, tmp, (int)sizeof(tmp))) {
        emit_acronym(o, word, k);
        if (own) o->len = append_plural_s(o->buf, o->len, o->cap);
        return;                                           /* pc, tv, phd: no vowel, so letter by letter; not "hmm", "shh" */
    }
    int n = wx_word(word, tmp, (int)sizeof(tmp), 0);
    if (n <= 0) return;
    out_begin_word(o);
    for (int i = 0; i < n; i++) {
        out_push(o, tmp[i]);
    }
}

  #include "g2p_ctx.h"

/* Emit a PROGMEM ASCII word (from number/abbreviation tables) */
static void emit_progmem_word(g2p_out_t *o, const char *pm_word) {
    char buf[16];
    read_progmem_str(pm_word, buf, sizeof(buf));
    if (buf[0] != '\0') emit_word(o, buf);
}

/* Spell out an uppercase acronym letter-by-letter (e.g. ESP, USB, CPU, LED, API, AI) */
static void emit_acronym(g2p_out_t *o, const char *s, int len) {
    out_begin_word(o);
    for (int i = 0; i < len; i++) {
        char c = to_lower(s[i]);
        if (c < 'a' || c > 'z') continue;
        int idx = c - 'a';
        uint8_t plen = ESP_G2P_READ_U8(&G2P_LETTER_IPA[idx][0]);
        uint8_t stress = (i == len - 1) ? ESP_PH_STRESS1 : ESP_PH_STRESS2;
        int placed = 0;
        for (uint8_t k = 0; k < plen; k++) {
            uint8_t ph = ESP_G2P_READ_U8(&G2P_LETTER_IPA[idx][1 + k]);
            if (!placed && is_vowel_ph(ph)) {
                out_push(o, stress);
                placed = 1;
            }
            out_push(o, ph);
        }
        if (c == 'w') {
            /* Complete 'w': dʌbəljuː */
            out_push(o, ESP_PH_U);
            out_push(o, ESP_PH_LONG);
        }
    }
}

/* -------------------------------------------------------------------------
 * 5. Streaming Text Normalizer (Numbers, Years, Times, Currency, %, Abbrev)
 * ------------------------------------------------------------------------- */

static void emit_number_0_99(g2p_out_t *o, int val, int ordinal) {
    if (val < 0 || val > 99) return;
    if (val < 20) {
        emit_progmem_word(o, ordinal ? G2P_ORD_ONES[val] : G2P_NUM_ONES[val]);
    } else {
        int tens = val / 10;
        int ones = val % 10;
        if (ones == 0) {
            emit_progmem_word(o, ordinal ? G2P_ORD_TENS[tens] : G2P_NUM_TENS[tens]);
        } else {
            emit_progmem_word(o, G2P_NUM_TENS[tens]);
            emit_progmem_word(o, ordinal ? G2P_ORD_ONES[ones] : G2P_NUM_ONES[ones]);
        }
    }
}

static void emit_number_0_9999(g2p_out_t *o, int val, int ordinal) {
    if (val < 0) {
        emit_word(o, "minus");
        val = -val;
    }
    if (val == 0) {
        emit_progmem_word(o, ordinal ? G2P_ORD_ONES[0] : G2P_NUM_ONES[0]);
        return;
    }
    int thou = val / 1000;
    int rem = val % 1000;
    if (thou > 0) {
        emit_number_0_99(o, thou, 0);
        emit_word(o, (ordinal && rem == 0) ? "thousandth" : "thousand");
    }
    int hund = rem / 100;
    int tail = rem % 100;
    if (hund > 0) {
        emit_number_0_99(o, hund, 0);
        emit_word(o, (ordinal && tail == 0) ? "hundredth" : "hundred");
    }
    if (tail > 0) {
        emit_number_0_99(o, tail, ordinal);
    }
}

/* Speak 4-digit year naturally: 1998 -> nineteen ninety eight, 2005 -> two thousand five,
 * 2025 -> twenty twenty five, 2000 -> two thousand */
static void emit_year(g2p_out_t *o, int year) {
    if (year >= 2000 && year <= 2009) {
        emit_word(o, "two");
        emit_word(o, "thousand");
        if (year % 100 != 0) emit_number_0_99(o, year % 100, 0);
        return;
    }
    int hi = year / 100;
    int lo = year % 100;
    emit_number_0_99(o, hi, 0);
    if (lo == 0) {
        emit_word(o, "hundred");
    } else if (lo < 10) {
        emit_word(o, "oh");
        emit_number_0_99(o, lo, 0);
    } else {
        emit_number_0_99(o, lo, 0);
    }
}

static void emit_digits_individually(g2p_out_t *o, const char *s, int len) {
    for (int i = 0; i < len; i++) {
        if (is_digit(s[i])) {
            emit_progmem_word(o, G2P_NUM_ONES[s[i] - '0']);
        }
    }
}

/* Parse unsigned integer from s[0..len-1] */
static int parse_uint(const char *s, int len) {
    int v = 0;
    for (int i = 0; i < len; i++) {
        v = v * 10 + (s[i] - '0');
    }
    return v;
}

/* Check if next word in text starts with a vowel sound (for "the" -> ðɪ vs ðə) */
static int next_word_starts_vowel(const char *p) {
    while (*p && is_space_ch(*p)) p++;
    if (*p == '8') return 1;         /* the 80s, the 8th */
    char first = word_letter(p);
    char c = to_lower(first);
    if (c == 'a' || c == 'e' || c == 'i' || c == 'o') return 1;
    if (c == 'u') {
        /* "university", "use", "user", "unit", "USB", "URL", "UI", "UART" start with /j/ */
        const char *next = after_letter(p);
        char second = word_letter(next);
        if (is_upper(first) && is_upper(second)) return 0;
        char n1 = to_lower(second);
        char n2 = n1 ? to_lower(word_letter(after_letter(next))) : 0;
        if (*next == '.') return 0;   /* the U.S. */
        if ((n1 == 's' && n2 == 'e') || (n1 == 'n' && n2 == 'i')) return 0;
        return 1;
    }
    if (c == 'h' && to_lower(p[1]) == 'o' && to_lower(p[2]) == 'u' && to_lower(p[3]) == 'r') return 1;
    if (c == 'h' && to_lower(p[1]) == 'o' && to_lower(p[2]) == 'n' && to_lower(p[3]) == 'e') return 1;
    return 0;
}

#include "g2p_norm.h"

/* Handle common abbreviations & maker acronyms. Returns 1 if handled. */
static int handle_abbreviation(g2p_out_t *o, const char *raw, int raw_len,
                               int had_dot, const char *after_ptr) {
    char low[16];
    if (raw_len <= 0 || raw_len >= (int)sizeof(low)) return 0;
    int all_upper = 1;
    int has_vowel = 0;
    for (int i = 0; i < raw_len; i++) {
        if (!is_upper(raw[i])) all_upper = 0;
        low[i] = to_lower(raw[i]);
        if (is_vowel_ch(low[i])) has_vowel = 1;
    }
    low[raw_len] = '\0';

    (void)after_ptr;
    /* Title / Latin abbreviations (with or without dot, or specific dotted forms) */
    if (cx_say(o, CX_TITLES, low, raw_len, 0)) return 1;
    if (strcmp(low, "ms") == 0 && (had_dot || is_upper(raw[0]))) {
        out_begin_word(o);
        out_push(o, ESP_PH_M); out_push(o, ESP_PH_STRESS1);
        out_push(o, ESP_PH_IH); out_push(o, ESP_PH_Z);
        return 1;
    }

    /* Tech / Maker / Common acronyms */
    if (strcmp(low, "wifi") == 0) {
        out_begin_word(o);
        out_push(o, ESP_PH_W); out_push(o, ESP_PH_STRESS1);
        out_push(o, ESP_PH_A); out_push(o, ESP_PH_IH);
        out_push(o, ESP_PH_F); out_push(o, ESP_PH_STRESS2);
        out_push(o, ESP_PH_A); out_push(o, ESP_PH_IH);
        return 1;
    }
    if (strcmp(low, "ram") == 0 && all_upper) { emit_word(o, "ram"); return 1; }
    if ((all_upper && cx_find("Aid esp usb cpu led api ai gpio pwm uart spi ip url ui os am pm uk us usa eu un fbi cia ceo iot dna rna hiv usd nba mba "
        "vip ufc dui ibm nyc usc pta ieee espn irs ncaa gop fda epa oem utc nih aol faa aclu oecd nyse mit ngo uv av cfo cto coo tsa uae faq ev "
        "adhd suv mri rfid aws omg sos mma ucla amd pga atm bmi diy isp ups hvac seo abc bbc ny la ussr amc asap php gpa eta isbn ecg eeg ivf imf "
        "itv ocd ipo roi eps usps nsa dea esa aaa ac iq ama ira nda usda ucl uci ptsd aka "
        "ap hbo ufo cio uss ems atp afl iv.", raw, 0)) ||
        strcmp(raw, "IoT") == 0) { emit_acronym(o, raw, raw_len); return 1; }

    if (raw_len > 4 && raw[raw_len - 2] == '\'' && raw[raw_len - 1] == 's' && is_upper(raw[raw_len - 3])) {     /* the NBA's */
        low[raw_len - 2] = 0;
        for (int i = 0; low[i]; i++) low[i] = raw[i];
        if (!handle_abbreviation(o, low, raw_len - 2, 0, after_ptr)) return 0;
        o->len = append_plural_s(o->buf, o->len, o->cap); return 1;
    }
    if (raw_len > 2 && raw[raw_len - 1] == 's' && is_upper(raw[raw_len - 2])) {       /* CEOs, TVs, IDs */
        int k = 0;
        while (is_upper(raw[k])) k++;
        /* SEALs and PACs are said as words, like SEAL and PAC */
        if (k == raw_len - 1 && (k < 4 || !has_vowel) && !cx_find("Apacs arms aids mods cons his.", raw, 0)) { emit_acronym(o, raw, k); o->len = append_plural_s(o->buf, o->len, o->cap); return 1; }
    }

    /* Units (case-sensitive where needed to avoid clashing with common words) */
    if (cx_say(o, CX_RATES, raw, raw_len, 0)) return 1;

    /* Any other 2..4 letter ALL-CAPS consonant-only acronym (e.g. LCD, DNS, SSH, SDK, GPS, NFC, RGB) */
    if (all_upper && !has_vowel && raw_len >= 2 && raw_len <= 4) {
        emit_acronym(o, raw, raw_len);
        return 1;
    }

    return 0;
}

/* -------------------------------------------------------------------------
 * 6. Prosody Flags Pass (exact match to Neural TTS v2 build_prosody_feats)
 * ------------------------------------------------------------------------- */
static void fill_prosody_flags(const uint8_t *ids, int n_ids, uint8_t *flags) {
    if (!flags || n_ids <= 0) return;

    uint8_t base = 0;
    for (int i = 0; i < n_ids; i++) {
        if (ids[i] == ESP_PH_QUEST) base |= ESP_PROSODY_QUESTION;
        if (ids[i] == ESP_PH_EXCL)  base |= ESP_PROSODY_EXCL;
    }

    /* Backward pass: compute distance to next clause punctuation or EOS (n_ids - 1) */
    int next_p = n_ids - 1;
    for (int i = n_ids - 1; i >= 0; i--) {
        uint8_t f = base;
        if (is_punct_id(ids[i])) {
            next_p = i;
            f |= ESP_PROSODY_IS_PUNCT;
        }
        int dist = next_p - i;
        if (dist < 0) dist = 0;
        if (dist > (int)ESP_PROSODY_MAX_DIST) dist = (int)ESP_PROSODY_MAX_DIST;
        flags[i] = (uint8_t)(f | (uint8_t)dist);
    }
}

/* -------------------------------------------------------------------------
 * 7. Main Entrypoint: esp_g2p_text_to_ids
 * ------------------------------------------------------------------------- */
int esp_g2p_text_to_ids(const char *text,
                        uint8_t *out_ids,
                        int max_ids,
                        uint8_t *out_prosody_flags) {
    if (!text || !out_ids || max_ids < 2) return -1;

    g2p_out_t out;
    out.buf = out_ids;
    out.len = 0;
    out.cap = max_ids - 1; /* Reserve 1 slot for trailing EOS (0) */
    out.need_space = 0;

    /* Leading BOS = 0 */
    out_push(&out, ESP_PH_PAD);

    const char *p = text;
    while (*p != '\0' && out.len < out.cap) {
        /* Skip whitespace */
        if (is_space_ch(*p)) {
            p++;
            continue;
        }

        if (cx_norm(&out, text, &p)) continue;

        /* UTF-8 degree sign U+00B0 (0xC2 0xB0) followed by C or F */
        if ((unsigned char)p[0] == 0xC2u && (unsigned char)p[1] == 0xB0u) {
            p += 2;
            emit_word(&out, "degrees");
            if (*p == 'C' || *p == 'c') { emit_word(&out, "celsius"); p++; }
            else if (*p == 'F' || *p == 'f') { emit_word(&out, "fahrenheit"); p++; }
            continue;
        }

        /* Currency: $5, $12.50, $100 */
        if (*p == '$' && is_digit(p[1])) {
            p++;
            const char *dstart = p;
            while (is_digit(*p)) p++;
            int dlen = (int)(p - dstart);
            int dollars = (dlen <= 4) ? parse_uint(dstart, dlen) : -1;
            if (dollars >= 0) emit_number_0_9999(&out, dollars, 0);
            else emit_digits_individually(&out, dstart, dlen);
            emit_word(&out, (dollars == 1) ? "dollar" : "dollars");
            if (*p == '.' && is_digit(p[1])) {
                p++;
                const char *cstart = p;
                while (is_digit(*p)) p++;
                int clen = (int)(p - cstart);
                if (clen == 2) {
                    int cents = parse_uint(cstart, 2);
                    if (cents > 0) {
                        emit_word(&out, "and");
                        emit_number_0_99(&out, cents, 0);
                        emit_word(&out, (cents == 1) ? "cent" : "cents");
                    }
                } else {
                    emit_word(&out, "point");
                    emit_digits_individually(&out, cstart, clen);
                }
            }
            continue;
        }

        /* Symbols with spoken words */
        if (*p == '&') { emit_word(&out, "and"); p++; continue; }
        if (*p == '+') { emit_word(&out, "plus"); p++; continue; }
        if (*p == '@') { emit_word(&out, "at"); p++; continue; }
        if (*p == '%') { emit_word(&out, "percent"); p++; continue; }

        /* Clause punctuation */
        if (*p == ',') { out_punct(&out, ESP_PH_COMMA); p++; continue; }
        if (*p == '.') { out_punct(&out, ESP_PH_DOT);   p++; continue; }
        if (*p == '!') { out_punct(&out, ESP_PH_EXCL);  p++; continue; }
        if (*p == '?') { out_punct(&out, ESP_PH_QUEST); p++; continue; }
        if (*p == ':') { out_punct(&out, ESP_PH_COLON); p++; continue; }
        if (*p == ';') { out_punct(&out, ESP_PH_SEMI);  p++; continue; }

        /* Negative sign directly before a digit (e.g. "-5", "-12.5") */
        if (*p == '-' && is_digit(p[1]) && (p == text || is_space_ch(p[-1]))) {
            emit_word(&out, "minus");
            p++;
            continue;
        }

        /* Numbers, Times (7:30), Decimals (3.14), Percentages (85%), Ordinals (1st..), Years */
        if (is_digit(*p)) {
            const char *start = p;
            while (is_digit(*p)) p++;
            int dlen = (int)(p - start);

            /* Time: H:MM or HH:MM (e.g. 7:30, 12:05, 3:00, 7:30am) */
            if (*p == ':' && is_digit(p[1]) && is_digit(p[2]) && !is_digit(p[3]) && dlen <= 2) {
                int hour = parse_uint(start, dlen);
                int mins = parse_uint(p + 1, 2);
                p += 3;
                emit_number_0_99(&out, hour, 0);
                if (mins == 0) {
                    /* Check for trailing am/pm before saying o'clock */
                    if (!((to_lower(p[0]) == 'a' || to_lower(p[0]) == 'p') && to_lower(p[1]) == 'm')) {
                        emit_word(&out, "o'clock");
                    }
                } else if (mins < 10) {
                    emit_word(&out, "oh");
                    emit_number_0_99(&out, mins, 0);
                } else {
                    emit_number_0_99(&out, mins, 0);
                }
                if ((to_lower(p[0]) == 'a' || to_lower(p[0]) == 'p') && to_lower(p[1]) == 'm' && !is_alpha(p[2])) {
                    emit_acronym(&out, (to_lower(p[0]) == 'a') ? "AM" : "PM", 2);
                    p += 2;
                }
                continue;
            }

            /* Decimals and version numbers: 3.14, 12.5%, 1.2.3 */
            if (*p == '.' && is_digit(p[1])) {
                int val = (dlen <= 4) ? parse_uint(start, dlen) : -1;
                if (val >= 0) emit_number_0_9999(&out, val, 0);
                else emit_digits_individually(&out, start, dlen);
                do {
                    p++;
                    emit_word(&out, "point");
                    const char *fstart = p;
                    while (is_digit(*p)) p++;
                    emit_digits_individually(&out, fstart, (int)(p - fstart));
                } while (*p == '.' && is_digit(p[1]) && out.len < out.cap);
                if (*p == '%') { emit_word(&out, "percent"); p++; }
                continue;
            }

            /* Ordinal suffix: 1st, 2nd, 3rd, 4th, 21st, etc. */
            int ordinal = 0;
            if (is_alpha(p[0]) && is_alpha(p[1]) && !is_alpha(p[2])) {
                char a = to_lower(p[0]), b = to_lower(p[1]);
                if ((a == 's' && b == 't') || (a == 'n' && b == 'd') ||
                    (a == 'r' && b == 'd') || (a == 't' && b == 'h')) {
                    ordinal = 1;
                    p += 2;
                }
            }

            /* 4-digit year heuristic (1900..2099 when not ordinal and not followed by %) */
            if (!ordinal && dlen == 4 && *p != '%') {
                int val = parse_uint(start, 4);
                if (val >= 1900 && val <= 2099) {
                    emit_year(&out, val);
                    continue;
                }
            }

            if (dlen <= 4) {
                emit_number_0_9999(&out, parse_uint(start, dlen), ordinal);
            } else {
                emit_digits_individually(&out, start, dlen);
            }
            if (*p == '%') { emit_word(&out, "percent"); p++; }
            continue;
        }

        /* Special hyphenated compound: Wi-Fi / wi-fi */
        if ((p[0] == 'W' || p[0] == 'w') && (p[1] == 'i' || p[1] == 'I') &&
            p[2] == '-' && (p[3] == 'F' || p[3] == 'f') && (p[4] == 'i' || p[4] == 'I') &&
            !is_alpha(p[5])) {
            handle_abbreviation(&out, "wifi", 4, 0, p + 5);
            p += 5;
            continue;
        }

        /* Alphabetic word (allowing internal apostrophe like don't, I'm, o'clock) */
        if (word_letter(p)) {
            char raw[32];
            char low[32];
            int wlen = 0;
            const char *word_at = p;
            while (*p && wlen < 30) {
                char letter = word_letter(p);
                if (letter) {
                    raw[wlen] = letter;
                    low[wlen] = to_lower(letter);
                    wlen++;
                    p = after_letter(p);
                } else if ((*p == '\'' || ((unsigned char)p[0] == 0xE2u &&
                                           (unsigned char)p[1] == 0x80u &&
                                           (unsigned char)p[2] == 0x99u)) &&
                           wlen > 0) {
                    /* ASCII apostrophe ' or UTF-8 right single quote ’ followed by letter */
                    const char *next = (*p == '\'') ? (p + 1) : (p + 3);
                    if (word_letter(next)) {
                        raw[wlen] = '\'';
                        low[wlen] = '\'';
                        wlen++;
                        p = next;
                    } else {
                        break;
                    }
                } else {
                    break;
                }
            }
            raw[wlen] = '\0';
            low[wlen] = '\0';

            /* Check for alphanumeric maker part like ESP8266, I2C, I2S */
            if (is_digit(*p) && wlen == 1 && (raw[0] == 'I' || raw[0] == 'i') &&
                p[0] == '2' && (p[1] == 'C' || p[1] == 'c' || p[1] == 'S' || p[1] == 's') && !is_alpha(p[2])) {
                emit_acronym(&out, "I", 1);
                emit_word(&out, "squared");
                emit_acronym(&out, p + 1, 1);
                p += 2;
                continue;
            }

            /* Check trailing dot for abbreviations (Dr., Mr., Mrs., Ms., St., Prof., etc.) */
            int had_dot = 0;
            if (*p == '.' && wlen <= 4) {
                int k = cx_find("Adr mr mrs ms prof vs sgt Bjr sr blvd Cetc hrs lb lbs ltd.", low, 0);
                if (k && (k == 'A' || cx_next(p) < (k == 'B' ? 2 : 1))) {      /* "etc. We": the full stop stays */
                    had_dot = 1;
                    p++;
                }
            }

            if (handle_abbreviation(&out, raw, wlen, had_dot, p)) {
                continue;
            }

            /* Context-aware "the" -> ðɪ before vowel, ðə before consonant */
            if (strcmp(low, "the") == 0) {
                out_begin_word(&out);
                out_push(&out, ESP_PH_DH);
                out_push(&out, next_word_starts_vowel(p) ? ESP_PH_IH : ESP_PH_SCHWA);
                continue;
            }

            /* The context scanner needs an ASCII letter at the word start. */
            if (is_alpha(*word_at)) cx_emit_word(&out, low, text, word_at);
            else emit_word(&out, low);
            continue;
        }

        /* Skip unhandled punctuation/quotes/hyphens (word separators) */
        p++;
    }

    /* Strip trailing space before EOS */
    if (out.len > 1 && out.buf[out.len - 1] == ESP_PH_SPACE) {
        out.len--;
    }

    /* Trailing EOS = 0 */
    out.buf[out.len++] = ESP_PH_PAD;

    /* Fill optional prosody flags */
    fill_prosody_flags(out.buf, out.len, out_prosody_flags);

    return out.len;
}

/* -------------------------------------------------------------------------
 * 8. Debugging & Footprint Helpers
 * ------------------------------------------------------------------------- */
int esp_g2p_ids_to_utf8(const uint8_t *ids, int n_ids, char *out_utf8, int max_bytes) {
    if (!ids || !out_utf8 || max_bytes <= 0) return -1;
    int pos = 0;
    for (int i = 0; i < n_ids; i++) {
        uint8_t id = ids[i];
        if (id == ESP_PH_PAD || id >= ESP_PH_VOCAB_SIZE) continue;
        for (int k = 0; k < 4; k++) {
            char c = (char)ESP_G2P_READ_U8(&G2P_VOCAB_UTF8[id][k]);
            if (c == '\0') break;
            if (pos + 1 < max_bytes) out_utf8[pos++] = c;
        }
    }
    out_utf8[pos] = '\0';
    return pos;
}

size_t esp_g2p_flash_bytes(void) {
    return
           sizeof(WX_BOOK_AT) + sizeof(WX_BOOKS) + sizeof(WX_SETS) + sizeof(WX_UNIT_AT) + sizeof(WX_UNITS) + sizeof(WX_TREE_AT) +
           sizeof(WX_TREES) + sizeof(WX_DICT_AT) + sizeof(WX_DICT) +
           sizeof(CX_TAB) + sizeof(CX_WORDS) + sizeof(CX_ENDS) + sizeof(CX_W) +
           sizeof(CX_UNITS) + sizeof(CX_ABBR) + sizeof(CX_TITLES) + sizeof(CX_RATES) + sizeof(CX_DATES) + sizeof(CX_LABEL) + sizeof(CX_ROMAN) +
           sizeof(CX_PAIRS) +
           sizeof(G2P_LATIN1) + sizeof(G2P_VOCAB_UTF8) +
           sizeof(G2P_LETTER_IPA) +
           sizeof(G2P_NUM_ONES) +
           sizeof(G2P_NUM_TENS) +
           sizeof(G2P_ORD_ONES) +
           sizeof(G2P_ORD_TENS);
}

size_t esp_g2p_dict_word_count(void) {
    return (size_t)WX_WORDS;
}

size_t esp_g2p_ram_bytes(void) {
    /* Static mutable RAM: 0 bytes!
     * Peak stack: about 0.3 KB for the text loop, 0.5 KB for the word window of g2p_ctx.h, 0.9 KB for the spelling rules and
     * nested endings of g2p_words.h (compiler figures). */
    return 1700u;
}

#if defined(__GNUC__) && !defined(__clang__)
  #pragma GCC pop_options
#endif
