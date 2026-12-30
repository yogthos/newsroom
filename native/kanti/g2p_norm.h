/* Numbers, prices, times, units and abbreviations the older normaliser read wrongly (12,500; 5 km; 7 am; Dec 22;
 * U.S.; Plan B), phone numbers, initials, weekdays, St., 30s, Roman numerals
 * and codes (555-867-5309; J. K. Rowling; Mon-Fri; World War II; 007). Included by g2p.c after g2p_ctx.h. Integer only. */

/* After a number. "_" = space, "!" = no plural s. */
static const char CX_UNITS[] ESP_G2P_PROGMEM =
    "km=kilometer kg=kilogram g=gram lb=pound lbs=pound oz=ounce ml=milliliter cm=centimeter mm=millimeter m=meter ft=feet! "
    "mA=milliamp s=second W=watt V=volt kWh=kilowatt_hour min=minute sec=second hr=hour hrs=hour ms=millisecond 2=half 3=third 4=quarter ";
/* Next to a number, or with a dot inside a sentence. */
static const char CX_ABBR[] ESP_G2P_PROGMEM = "No=number ext=extension ";
/* Written short, a month or a day is the start of its name: Sept, Thurs. A, B: days (A is also an ordinary word). */
static const char CX_DATES[] ESP_G2P_PROGMEM =
    "Asaturday sunday Bmonday tuesday wednesday thursday friday "
    "Mjanuary february march april june july august september october november december.";
/* A single letter behind one of these is a label: "Grade A", "plan B." */
static const char CX_LABEL[] ESP_G2P_PROGMEM =
    "Aa an grade plan vitamin group type section part class point option team appendix exhibit hepatitis side unit room level gate door.";
/* The older normaliser's own titles and rates, as tables (smaller than its strcmp chains; same words). */
static const char CX_TITLES[] ESP_G2P_PROGMEM =
    "dr=doctor mr=mister mrs=missus prof=professor jr=junior sr=senior vs=versus etc=et_cetera ok=okay okay=okay blvd=boulevard sgt=sergeant ltd=limited ";
static const char CX_RATES[] ESP_G2P_PROGMEM =
    "MHz=megahertz kHz=kilohertz GHz=gigahertz Hz=hertz KB=kilobytes MB=megabytes GB=gigabytes mph=miles_per_hour hrs=hours lb=pound lbs=pounds ";

/* Roman numerals: "A" may stand before a lone I (World War I, Part I), "B" before the others; "K" are names of kings and popes (the eighth). */
static const char CX_ROMAN[] ESP_G2P_PROGMEM =
    "Awar part chapter act phase stage volume type division Bclass grade section title book level bowl article appendix schedule factor category "
    "tier scene Khenry elizabeth charles george edward richard william james louis paul john benedict pius leo gregory urban innocent clement "
    "alexander nicholas napoleon frederick philip peter catherine ferdinand francis ivan wilhelm.";

/* Say the entry for the n letters at w (case matters). Returns 0 when there is none. */
static G2P_NOINLINE int cx_say(g2p_out_t *o, const char *p, const char *w, int n, int plural) {
    char c, b[16];
    int i;
    for (; ESP_G2P_READ_U8(p); p++) {
        for (i = 0; i < n && w[i] == (char)ESP_G2P_READ_U8(p + i); ) i++;
        if (i == n && ESP_G2P_READ_U8(p + i) == '=') {
            for (p += i + 1, i = 0; ; p++) {
                c = (char)ESP_G2P_READ_U8(p);
                if (c >= 'a') { b[i++] = c; continue; }
                if (c == ' ' && plural) b[i++] = 's';
                b[i] = 0; i = 0;
                emit_word(o, b);
                if (c != '_') return 1;
            }
        }
        while (ESP_G2P_READ_U8(p) != ' ') p++;
    }
    return 0;
}
/* The full name of the day or month at w in b; returns its mark in CX_DATES, 0 = none. */
static G2P_NOINLINE int cx_date(const char *w, char *b) {
    const char *p = CX_DATES;
    char c;
    int mark = 0, n = 0, i, same;
    while (is_alpha(w[n])) n++;
    if (n < 3 || !is_upper(*w)) return 0;
    do {
        for (i = 0, same = 1; (c = (char)ESP_G2P_READ_U8(p++)) >= 'A'; ) {
            if (c < 'a') { mark = c; continue; }
            if (i < n && to_lower(w[i]) != c) same = 0;
            b[i++] = c;
        }
        b[i] = 0;
        if (same && n <= i) return mark;
    } while (c != '.');
    return 0;
}
static G2P_NOINLINE void cx_count(g2p_out_t *o, long v) {              /* 0 .. 999,999,999 */
    if (v >= 1000000) { cx_count(o, v / 1000000); emit_word(o, "million"); v %= 1000000; if (!v) return; }
    if (v >= 10000) { cx_count(o, v / 1000); emit_word(o, "thousand"); v %= 1000; if (!v) return; }
    emit_number_0_9999(o, (int)v, 0);
}
/* p at the dot of an abbreviation: is the sentence going on (so the dot is not a full stop)? */
static int cx_inside(const char *p) {
    while (*p == '.' || *p == ' ') p++;
    return is_digit(*p) || *p == ',' || (is_alpha(*p) && !is_upper(*p));
}
/* Behind a dot: 1 = a capital that can go on a name ("J. Smith"), 2 = a new sentence ("Main St. We...") or the end. */
static G2P_NOINLINE int cx_next(const char *p) {
    while (*p == '.' || *p == ' ') p++;
    return !*p ? 2 : !is_upper(*p) ? 0 : cx_find(CX_WORDS, p, 0) ? 2 : 1;
}
/* The word in front of p, or "" when there is a mark or nothing. */
static G2P_NOINLINE const char *cx_back(const char *text, const char *p) {
    const char *e;
    while (p > text && p[-1] == ' ') p--;
    for (e = p; p > text && cx_wordch(p[-1]); ) p--;
    return p == e ? "" : p;
}
static int cx_dash(const char *p) {                                      /* - or an en dash: its length */
    return *p == '-' ? 1 : (uint8_t)p[0] == 0xE2 && (uint8_t)p[1] == 0x80 && (uint8_t)p[2] == 0x93 ? 3 : 0;
}
static int cx_digits(const char *p) { int n = 0; while (is_digit(p[n])) n++; return n; }

/* Phone and part numbers, digit by digit with a short pause between the groups: 555-867-5309, (555) 867-5309,
 * +44 20 7946 0958, 100-4532-01. Dates (2026-12-22) and ranges (100-1500) are left alone. */
static G2P_NOINLINE int cx_phone(g2p_out_t *o, const char *text, const char **pp) {
    const char *p = *pp, *q = p, *r;
    int plus = *p == '+', sig = 0, n = 0, tot = 0, hy = 0, big = 0, yr = 0, ok = 0, i, d;
    if (p > text && (cx_wordch(p[-1]) || p[-1] == '-' || p[-1] == '.')) return 0;
    if (plus) q++;
    do {
        r = q;
        while (*q == ' ' || *q == '-' || *q == '(' || *q == ')' || (*q == '.' && is_digit(q[1]))) q++;
        d = cx_digits(q);
        if (!d || (n && q == r) || q - r > 3 || d > 15 || ((q[d] == ':' || q[d] == '/' || q[d] == ',') && is_digit(q[d + 1]))) break;
        if (n) { if (r[0] == '-' && q == r + 1) hy++; else if (hy > 1 && !plus) break; }
        sig = (sig & 0xFFF) << 4 | d; tot += d; n++; big += d > 2; yr |= d == 4;
        r = q += d;
        if ((sig & 0xFFF) == 0x334 && (*q != '-' || !is_digit(q[1]))) ok = n == 3 || plus || (n == 4 && sig == 0x1334);
        if (sig == 0x34 && hy && *p > '1' && *q != '-' && (q[-1] != '0' || q[-2] != '0')) ok = 1;
    } while (!ok && tot < 13);
    if (!ok) {
        q = r;                                                           /* the end of the last group */
        ok = n == 1 ? tot > 9 : plus ? tot > 7 : *p == '0' ? is_digit(p[2]) && tot > 8
           : big && hy > 1 && hy == n - 1 && (n > 3 || big > 1 || !yr);
        if (!ok) return 0;
    }
    if (plus) emit_word(o, "plus");
    for (r = p; r < q; r++) {
        if (!is_digit(*r)) continue;
        d = cx_digits(r);
        for (i = d; i--; r++) {
            emit_digits_individually(o, r, 1);
            if (i ? d > 6 && (i == 4 || (d > 8 && (i == 7 || i == 10))) : r + 1 < q) out_punct(o, ESP_PH_COMMA);
        }
        r--;
    }
    *pp = q;
    return 1;
}

/* World War II, Chapter IV, Henry VIII, the XIX century: n letters at p, up to LXXXIX. Returns 1 when it was a number and has been said. */
static G2P_NOINLINE int cx_roman(g2p_out_t *o, const char *text, const char *p, int n) {
    static const char R[7][3] ESP_G2P_PROGMEM = { "L", "XL", "X", "IX", "V", "IV", "I" };
    static const uint8_t V[7] ESP_G2P_PROGMEM = { 50, 40, 10, 9, 5, 4, 1 };
    const char *b = cx_back(text, p);
    int v = 0, i = 0, k, r, cent, cue;
    for (k = 0; k < 7; k++) {
        const int len = 1 + (k & 1);
        for (r = k == 2 || k == 6 ? 3 : 1; r-- && i + len <= n && p[i] == (char)ESP_G2P_READ_U8(&R[k][0]) && (len < 2 || p[i + 1] == (char)ESP_G2P_READ_U8(&R[k][1])); i += len)
            v += ESP_G2P_READ_U8(&V[k]);
    }
    if (!v || i < n || !*b) return 0;
    cent = n > 1 && p[n] == ' ' && cx_find("Acentur.", p + n + 1, 1);
    cue = cx_find(CX_ROMAN, b, 0);
    if (cue == 'K' && (!is_upper(*b) || (v == 1 && !cx_find("Aking queen pope emperor tsar czar.", cx_back(text, b), 0)))) cue = 0;
    if (!cent && (v == 1 ? cue != 'K' && (cue != 'A' || !is_upper(*b)) :
                  !cue && (n < 2 || v == 4 || v == 40 || !is_upper(*b) || is_upper(b[1]) || cx_find(CX_WORDS, b, 0)))) return 0;
    if (cue == 'K' && !cent) {
        out_begin_word(o); out_push(o, ESP_PH_DH);
        out_push(o, v == 8 || v == 11 || v == 18 || v / 10 == 8 ? ESP_PH_IH : ESP_PH_SCHWA);
    }
    emit_number_0_99(o, v, cent || cue == 'K');
    return 1;
}

/* Try at *pp; when something was said, move *pp on and return 1. */
static G2P_NOINLINE int cx_norm(g2p_out_t *o, const char *text, const char **pp) {
    const char *p = *pp, *q, *cur = 0;
    int n, i, num;
    char name[12], next[12];
    long v = 0;
    if (*p == '#' && is_digit(p[1])) { emit_word(o, "number"); *pp = p + 1; return 1; }
    if ((*p == '+' || *p == '(' || is_digit(*p)) && cx_phone(o, text, pp)) return 1;
    if (*p == '=') { emit_word(o, "equals"); *pp = p + 1; return 1; }

    /* 12,500   10000   $1,299.99   $2.5 million   20 pounds, 15 euros by sign */
    q = p;
    if (*q == '$') { cur = "dollars"; q++; }
    if ((uint8_t)q[0] == 0xC2 && (uint8_t)q[1] == 0xA3) { cur = "pounds"; q += 2; }
    if ((uint8_t)q[0] == 0xE2 && (uint8_t)q[1] == 0x82 && (uint8_t)q[2] == 0xAC) { cur = "euros"; q += 3; }
    n = cx_digits(q);
    if (n && n < 10) {
        const char *big = 0, *r;
        const int glued = p > text && (is_alpha(p[-1]) || (p[-1] == '-' && p > text + 1 && is_upper(p[-2])));  /* ESP32, F-150 */
        if (*p == '0' && n > 1 && !((q[n] == ':' || q[n] == '/' || q[n] == '.') && is_digit(q[n + 1])) && !cx_dash(q + n) && (glued || !cx_dash(p - (p > text))) &&
            (n > 2 || glued || cx_find(CX_LABEL, cx_back(text, p), 0))) {
            emit_digits_individually(o, p, n); *pp = p + n; return 1;     /* 007, gate C07 */
        }
        if (*p == '1' && (n == 3 || n == 4) && q[n] == 's' && !is_alpha(q[n + 1]) && parse_uint(p, n) % 100 == 0 && p[1] == '0') {
            emit_word(o, n == 3 ? "hundreds" : "thousands"); *pp = p + n + 1; return 1;            /* 100s of people */
        }
        for (r = p + n; is_upper(*r); ) r++;
        if ((n == 3 || n == 4) && *p != '0' && parse_uint(p, n) % 1000 && (glued || (r > p + n && is_digit(*r)) || (p[n] == 'p' && !is_alpha(p[n + 1])))) {
            emit_year(o, parse_uint(p, n)); *pp = p + n; return 1;       /* BME280, WS2812, 74HC595, 1080p */
        }
        for (i = 0; i < n; i++) v = v * 10 + (*q++ - '0');
        for (i = n > 3; n < 7 && !i && *q == ',' && cx_digits(q + 1) == 3; q += 4, n += 3) v = v * 1000 + parse_uint(q + 1, 3);
        i = *q == '.' ? cx_digits(q + 1) : 0;
        r = i ? q + 1 + i : q;                              /* behind the decimals */
        if (cur && *r == ' ') {
            num = cx_find("Mmillion Bbillion.", r + 1, 0);
            big = num == 'M' ? "million" : num ? "billion" : 0;
        }
        if (cur && *q == 's' && !is_alpha(q[1])) {                       /* the mid $200s */
            cx_count(o, v); o->len = append_plural_s(o->buf, o->len, o->cap); *pp = q + 1; return 1;
        }
        num = q - p > n || (n > 4 && q[-1] == '0' && q[-2] == '0');      /* 12,500 or 10000; 48213 stays digit by digit */
        if (cur ? big || *cur != 'd' || n > 3 : num) {
            cx_count(o, v);
            if (r != q && (!cur || big || i != 2)) { emit_word(o, "point"); emit_digits_individually(o, q + 1, i); i = 0; }
            if (big) { emit_word(o, big); r += 8; }
            if (cur) {
                char one[8];
                read_progmem_str(cur, one, v == 1 && !big ? strlen(cur) : sizeof(one));
                emit_word(o, one);
                if (r != q && i == 2 && !big) {
                    emit_word(o, "and"); emit_number_0_99(o, parse_uint(q + 1, 2), 0);
                    emit_word(o, *cur == 'p' ? "pence" : "cents");
                }
            }
            *pp = r;
            return 1;
        }
        return 0;
    }

    for (q = p; q > text && q[-1] == ' '; ) q--;
    num = q > text && is_digit(q[-1]);                                   /* right behind a number */
    for (n = 0; is_alpha(p[n]); ) n++;
    /* Leave a prefix like the M in München to the whole-word reader. */
    if (n && (word_letter(p + n) || combining_mark(p + n))) return 0;
    if (num) {
        const char *s = q;
        while (s > text && is_digit(s[-1])) s--;
        i = (int)(q - s);                                                /* its digits */
        if ((num = cx_dash(p)) != 0 && s[-(s > text)] != '-' && (uint8_t)s[-(s > text)] != 0x93 && !is_alpha(s[-(s > text)])) {  /* 10-20, 2019-2021 */
            int b = cx_digits(p + num);
            if (b && (b == i || b + i < 5 || (i == 3 && b == 4)) && b < 5 && p[num + b] != '-') { emit_word(o, "to"); *pp = p + num; return 1; }
        }
        num = 1;
        if (*p == '/' && i == 1 && p[1] >= '2' && p[1] <= '4' && !is_digit(p[2]) && p[2] != '/') {                 /* 1/2, 2/3, 3/4 */
            cx_say(o, CX_UNITS, p + 1, 1, *s != '1'); *pp = p + 2; return 1;
        }
        if (p == q && *p == 's' && n == 1) {                             /* the 1990s, the 80s; "wait 30s" = seconds */
            const char *w = p + 1 + (p[1] == ' ');
            cur = "Afor wait every after within in hold about to Btimer left remaining countdown then.";
            v = cx_find(cur, w, 0) == 'B' || (cx_find(cur, cx_back(text, s), 0) && (!is_alpha(*w) || cx_find(CX_WORDS, w, 0)));
            if (i > 3) v = 0;
            if (s > text && s[-1] == '.') v = 1;                         /* 22.1s */
            if (!v && (i > 1 ? q[-1] == '0' || i > 2 : !is_upper(cx_back(text, s)[0]) && !is_upper(cx_back(text, s)[*cx_back(text, s) != 0]))) {
                o->len = append_plural_s(o->buf, o->len, o->cap); *pp = p + 1; return 1;     /* the 80s, open 3s; not iPhone 5s */
            }
            num = v || i > 1;                                            /* else a letter: iPhone 5s */
        }
        if (n <= 2 && (*p == 'a' || *p == 'p')) {                        /* 7 am, 7am, 9 a.m. */
            const char *e = p + 1;
            if (*e == '.') e++;
            if (*e == 'm' && !is_alpha(e[1])) {
                emit_acronym(o, *p == 'a' ? "AM" : "PM", 2);
                e++; if (*e == '.' && e[-2] == '.' && (cx_inside(e) || cx_date(e + (e[1] ? 2 : 0), name))) e++;
                *pp = e; return 1;
            }
        }
        if (n && num && cx_say(o, CX_UNITS, p, n, (i != 1 || *s != '1' || (s > text && !is_space_ch(s[-1]))) && !cx_find("Aa an.", cx_back(text, s), 0))) {
            p += n;
            if (p[0] == '/' && p[1] == 'h' && !is_alpha(p[2])) { emit_word(o, "per"); emit_word(o, "hour"); p += 2; }
            else if (*p == '.' && cx_inside(p)) p++;
            *pp = p; return 1;
        }
    }
    if (num && *p == 'x' && (is_digit(p[1]) || (p[1] == ' ' && is_digit(p[2])))) { emit_word(o, "by"); *pp = p + 1; return 1; }   /* 4 x 4 */
    if (!n || (p > text && p[-1] == '\'')) return 0;
    q = p + n;
    if (cx_roman(o, text, p, n)) {
        i = *q == '\'' ? 1 : (uint8_t)q[0] == 0xE2 && (uint8_t)q[1] == 0x80 && (uint8_t)q[2] == 0x99 ? 3 : 0;
        if (i && q[i] == 's' && !is_alpha(q[i + 1])) { o->len = append_plural_s(o->buf, o->len, o->cap); q += i + 1; }     /* World War II's */
        *pp = q; return 1;
    }
    if (n == 2 && (*q == '.' || *p == 'S') && to_lower(*p) == 's' && p[1] == 't') {     /* St. Louis, St Ives; Main St., 12 Elm St. Springfield, King St W */
        const char *r = cx_back(text, p);
        i = cx_next(q + (*q == '-'));
        if (i == 1 && q[1] && !is_alpha(q[1 + (*q == '.' && q[1] == ' ') + 1])) i = 0;
        if (i == 1 && (!is_digit(*r) || is_alpha(r[cx_digits(r)]))) while (is_upper(*r)) r = cx_back(text, r);
        else r = "";
        emit_word(o, i == 1 && !is_digit(*r) ? "saint" : "street");
        *pp = q + (*q == '.' && i != 2); return 1;
    }
    if (n < 6 && (v = cx_date(p, name)) != 0 && (v != 'M' || num || (cx_inside(q) && (*q == '.' || (*q == ' ' && is_digit(q[1])))))) {
        const char *e = q;
        i = cx_find(CX_WORDS, cx_back(text, p), 0);
        while (*e && (*e < '0' || cx_dash(e)) && (uint8_t)*e != 0xC2) e += cx_dash(e) ? cx_dash(e) : 1;      /* the next word: Sat Jun 14, Sat/Sun, Sun 3 */
        if (v != 'A' || (i != K_THE && (is_digit(*e) || cx_date(e, next) || (*q == '.' && cx_inside(q)) || i == K_IN || i == K_AND || i == K_TO))) {
            for (;;) {
                emit_word(o, name);
                if (*q == '.' && cx_next(q) != 2) q++;
                for (e = q; *e == ' '; ) e++;
                if ((i = cx_dash(e)) == 0) break;                        /* Mon-Fri, Mon - Fri, Jan-Mar */
                for (e += i; *e == ' '; ) e++;
                if (!cx_date(e, name)) break;
                emit_word(o, "to");
                for (q = e; is_alpha(*q); ) q++;
            }
            *pp = q; return 1;
        }
    }
    if ((n == 2 || n == 3) && (num || (cx_inside(q) && ((*q == '.' && q[1] != '.') || (n > 2 && *q == ' ' && is_digit(q[1]))))) &&
        cx_say(o, CX_ABBR, p, n, 0)) {
        *pp = q + (*q == '.' && cx_inside(q)); return 1;
    }
    if (n == 1 && (*q != '\'' || !word_letter(q + 1))) {                                      /* Plan B, U.S., e.g., J. K. Rowling, Grade A, v2 */
        char b[8];
        int lab, say = is_upper(*p);
        lab = cx_find(CX_LABEL, cx_back(text, p), 0);
        for (b[0] = *p, i = 1; i < 7 && *q == '.'; q = cur + 1) {
            cur = q + 1;
            if (*cur == ' ' && is_upper(cur[1]) && cur[2] == '.' && !lab) cur++;
            if (!is_alpha(*cur) || is_alpha(cur[1])) break;
            b[i++] = *cur;
        }
        if (*p == 'I') say = *q == '.' && cx_next(q) == 1;
        if (*p == 'A') {
            const char *r = cx_back(text, p);
            const int k = *r && r > text && (uint8_t)r[-1] == 0x99 ? 0 : cx_find(CX_WORDS, r, 0);      /* not the s of it’s */
            say = lab || k == K_THE || (p > text && p[-1] == '-' && *q == '-' && !is_digit(q[1]) ? 0 : (is_upper(*r) && !k && *q && (is_digit(q[1]) || (is_alpha(q[1]) && !is_upper(q[1])))) || (*q != ' ' && (uint8_t)*q < 128) || (cx_find("Ato and or.", q + 1, 0) && q[3] != '-'));     /* not Whac-A-Mole */
        }
        if (to_lower(*p) != 'i' && (is_digit(*q) || (p > text && is_digit(p[-1])))) say = 1;
        if (i > 1 || say) {
            emit_acronym(o, b, i);
            *pp = q + (*q == '.' && (cx_inside(q) || is_alpha(q[1]) || ((!lab || i > 1) && cx_next(q) == 1))); return 1;
        }
    }
    if ((n == 2 || (n == 3 && !(is_vowel_ch(p[1]) && !is_vowel_ch(*p) && !is_vowel_ch(p[2])))) && is_upper(*p) && is_upper(p[1]) && is_upper(q[-1]) &&
        (is_digit(q[*q == '-']) || (p > text && is_digit(p[-1])))) {      /* BME280, CO2, AK-103, C-3PO */
        emit_acronym(o, p, n); *pp = q; return 1;
    }
    return 0;
}
