/* Kanti Tiny voice engine 2 (see kt.h).
 *
 *   text -> g2p.c -> phoneme ids -> encoder passes -> durations
 *   then in tiles of KT_F frames, so the memory does not grow with the sentence:
 *     62.5 fps passes -> pitch, voicing -> 125 fps passes -> filter-shape coefficients             (kt_ids: the network half)
 *     -> harmonic and noise gains on the spectra of a pulse train and of noise -> overlap-add -> PCM   (synth_job: the sound half)
 *   With KT_DUAL the sound half of tile n runs on the second core while the first core computes tile n + 1.
 *
 * All tables are one stream (adaptive binary range coder), unpacked once into kt_ram: 3-bit weights as bit planes, 4-bit as nibbles, the rest as bytes.
 * Matrix products are int8 x int8 with exact int32 sums (the vector units of the ESP32-S3 and ESP32-P4 do 16 at a time); the rest is float32 (kt_math.inc). */
#include <string.h>
#include "kt.h"
#include "g2p.h"
#define NFFT 1024
#define NB 513
#define HOP 192
#define WIN 768
#include "kt_math.inc"

typedef struct { uint32_t w; uint16_t s, b; float ss, bs; uint16_t in, out; uint8_t bits; } kt_lin;      /* places in kt_ram; ss: largest row scale; bs = 0: no bias */
typedef struct { uint16_t t; float dss, gs, bs, rs; uint8_t k, d, u; } kt_pass;                           /* t: tap scales, gain, offset, output gain, taps */
typedef struct { const kt_lin *up, *dn; const kt_pass *p; uint16_t g; float gs; uint8_t n, pad; } kt_stack;
#include KT_WEIGHTS
#ifndef KT_RAM_ATTR
#define KT_RAM_ATTR             /* where the unpacked tables live, e.g. EXT_RAM_BSS_ATTR for the S3's external memory (read at about 3 MB per second of speech) */
#endif
#ifdef KT_TABLES                /* a file made by "make tables": the same bytes, read from flash. Saves 237,936 bytes of RAM and the unpacking at the start */
static const uint8_t kt_ram[KT_RAM + 32] __attribute__((aligned(16))) = {
#include KT_TABLES
};
#else
static uint8_t kt_ram[KT_RAM + 32] KT_RAM_ATTR __attribute__((aligned(16)));
#endif

#if defined(KT_PROF) && defined(__riscv)
#include "esp_cpu.h"
uint32_t kt_prof[16];
#define PF(k, ...) do { const uint32_t c_ = esp_cpu_get_cycle_count(); __VA_ARGS__; kt_prof[k] += esp_cpu_get_cycle_count() - c_; } while (0)
#elif defined(KT_PROF)
uint32_t kt_prof[16]; static uint32_t cc(void) { uint32_t c; __asm__ volatile("rsr.ccount %0" : "=r"(c)); return c; }
#define PF(k, ...) do { uint32_t c_ = cc(); __VA_ARGS__; kt_prof[k] += (cc() - c_) % 499990u; } while (0)      /* the simulator's esp32s3 board now and then jumps its clock by 500,000 ticks */
#else
#define PF(k, ...) do { __VA_ARGS__; } while (0)
#endif
#if defined(__GNUC__) && !defined(__clang__)
#define COLD __attribute__((noinline, optimize("Os")))
#else
#define COLD
#endif
#define KT_NC (KT_RH + KT_RN + KT_RP)
#ifndef KT_F
#define KT_F 8                  /* tile: 125 fps frames per step (even) */
#endif
#define KW (KT_F + 1)           /* rows a tile can hold (the last tile carries frame T) */
#define P16(n) (((n) + 15) & ~15)
#define MX(a, b) ((a) > (b) ? (a) : (b))
#define NF (KT_DA + 2 + KT_NW)
#define EMAX P16(MX(KT_EP, MX(KT_EA, KT_ED)))
#define DMAX P16(MX(KT_DP + 4, MX(NF, KT_DD)))

#ifdef KT_TICK
extern void kt_tick(void);
#define TICK() kt_tick()
#else
#define TICK() (void)0
#endif

#ifndef KT_TABLES
/* ---- the table stream: every value is a walk down a binary tree of adaptive probabilities */
static struct { const uint8_t *p; uint32_t r, c; } Z;
static COLD int zsym(int bits, uint16_t *t) {
    int n = 1;
    for (int i = 0; i < bits; i++) {
        uint16_t *q = t + 2 * n; const uint32_t x = (Z.r >> 16) * (((uint32_t)q[0] + q[1]) >> 1);
        if (Z.c < x) { Z.r = x; n *= 2; q[0] += (65535 - q[0]) >> 5; q[1] += (65535 - q[1]) >> 7; } else { Z.c -= x; Z.r -= x; n = 2 * n + 1; q[0] -= q[0] >> 5; q[1] -= q[1] >> 7; }
        while (Z.r < 1u << 24) { Z.r <<= 8; Z.c = Z.c << 8 | *Z.p++; }
    }
    return n - (1 << bits);
}
static COLD void unpack_all(void) {
    uint16_t *t = (uint16_t *)(void *)g_fr;                                                           /* 512 probabilities; the FFT buffer is free at this point */
    Z.p = kt_z; Z.r = 0xFFFFFFFFu; Z.c = 0; for (int i = 0; i < 4; i++) Z.c = Z.c << 8 | *Z.p++;
    memset(kt_ram, 0, sizeof kt_ram);
    for (const kt_seg *s = kt_segs; s->bits; s++) {
        uint8_t *o = kt_ram + s->at; if (s->fresh) for (int i = 0; i < 1024; i++) t[i] = 32768;
        const int st = P16(s->in);
        for (int r = 0; r < s->out; r++, TICK()) for (int i = 0; i < st; i++) {
            if (s->bits > 4 && i >= s->in) break;
            const int v = i < s->in ? zsym(s->bits, t) : 1 << (s->bits - 1);
            if (s->bits == 3) { const int k = r * st + i, a = k & 15, g = k >> 4 & 7; uint8_t *b = o + (k >> 7) * 48; b[(g >> 2) * 16 + a] |= (uint8_t)((v & 3) << (2 * (g & 3))); b[32 + a] |= (uint8_t)((v >> 2) << g); }
            else if (s->bits == 4) { const int k = r * st + i; o[(k >> 5) * 16 + (k & 15)] |= (uint8_t)(v << (k >> 2 & 4)); }
            else o[r * s->in + i] = (uint8_t)(v - (1 << (s->bits - 1)));
        }
    }
}
#endif

/* ---- matrix products */
typedef struct { int8_t xq[KW * EMAX], row[8 * EMAX + 128]; float sx[KW]; } kt_wk __attribute__((aligned(16)));      /* scratch of one core; the vector unit wants 16-byte places */
static kt_wk g_wk;
#ifdef KT_DUAL
static kt_wk g_wk2;
#else
#define g_wk2 g_wk
#endif
#if defined(KT_PIE)
static const uint8_t KM[5][16] __attribute__((aligned(16))) = {{3,3,3,3,3,3,3,3,3,3,3,3,3,3,3,3}, {4,4,4,4,4,4,4,4,4,4,4,4,4,4,4,4}, {15,15,15,15,15,15,15,15,15,15,15,15,15,15,15,15}, {8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8}, {0}};
static void planes(const uint8_t *b, int8_t *o, int n) {      /* n blocks of 128 3-bit weights (48 bytes) -> int8 */
    const uint8_t *m = KM[0]; __asm__ volatile("ee.vld.128.ip q6, %0, 16\n ee.vld.128.ip q7, %0, 0\n" : "+r"(m));
#define PL(S, C, T) "movi.n a8, " #S "\n wsr.sar a8\n ee.vsr.32 q3, q0\n movi.n a8, " #C "\n wsr.sar a8\n ee.andq q3, q3, q6\n " T " q4, q2\n ee.andq q4, q4, q7\n ee.orq q3, q3, q4\n ee.vsubs.s8 q3, q3, q7\n ee.vst.128.ip q3, %1, 16\n"
    while (n--) __asm__ volatile("ee.vld.128.ip q0, %0, 16\n ee.vld.128.ip q1, %0, 16\n ee.vld.128.ip q2, %0, 16\n"
        PL(0, 2, "ee.vsl.32") PL(2, 1, "ee.vsl.32") PL(4, 0, "ee.vsr.32") PL(6, 1, "ee.vsr.32") "mv.qr q0, q1\n" PL(0, 2, "ee.vsr.32") PL(2, 3, "ee.vsr.32") PL(4, 4, "ee.vsr.32") PL(6, 5, "ee.vsr.32") : "+r"(b), "+r"(o) :: "a8", "memory");
}
static void nibbles(const uint8_t *b, int8_t *o, int n) {     /* n blocks of 32 4-bit weights (16 bytes) -> int8 */
    const uint8_t *m = KM[2]; __asm__ volatile("ee.vld.128.ip q6, %0, 16\n ee.vld.128.ip q7, %0, 0\n movi.n a8, 4\n wsr.sar a8\n" : "+r"(m) :: "a8");
    while (n--) __asm__ volatile("ee.vld.128.ip q0, %0, 16\n ee.vsr.32 q1, q0\n ee.andq q0, q0, q6\n ee.andq q1, q1, q6\n ee.vsubs.s8 q0, q0, q7\n ee.vsubs.s8 q1, q1, q7\n ee.vst.128.ip q0, %1, 16\n ee.vst.128.ip q1, %1, 16\n" : "+r"(b), "+r"(o) :: "memory");
}
static inline int32_t dot8(const int8_t *w, const int8_t *x, int c) {
    int32_t v; __asm__ volatile("ee.zero.accx\n ee.vld.128.ip q0, %1, 16\n loopnez %3, 1f\n ee.vld.128.ip q1, %2, 16\n ee.vmulas.s8.accx.ld.ip q0, %1, 16, q0, q1\n 1:\n rur.accx_0 %0\n" : "=r"(v), "+r"(w), "+r"(x) : "r"(c) : "memory"); return v;
}
#elif defined(KT_PIE_P4)
#include "kt_p4.inc"
#else
static void planes(const uint8_t *b, int8_t *o, int n) { for (; n--; b += 48) for (int g = 0; g < 8; g++) for (int a = 0; a < 16; a++) *o++ = (int8_t)(((b[(g >> 2) * 16 + a] >> (2 * (g & 3)) & 3) | (b[32 + a] >> g & 1) << 2) - 4); }
static void nibbles(const uint8_t *b, int8_t *o, int n) { for (; n--; b += 16) for (int g = 0; g < 8; g += 4) for (int a = 0; a < 16; a++) *o++ = (int8_t)((b[a] >> g & 15) - 8); }
static inline int32_t dot8(const int8_t *w, const int8_t *x, int c) { int32_t a = 0; for (int i = 0; i < 16 * c; i++) a += (int32_t)w[i] * x[i]; return a; }
#endif
static void quant(kt_wk *K, const float *X, int J, int n, int xs) {
    const int st = P16(n);
    for (int j = 0; j < J; j++) {
        const float *x = X + j * xs; int8_t *q = K->xq + j * st; float m = 1e-20f; int i = 0;
        for (i = 0; i < n; i++) { const float a = f_abs(x[i]); if (a > m) m = a; }
        const float inv = 127.0f * f_recip(m); for (i = 0; i < n; i++) { union { float f; int32_t i; } v; v.f = x[i] * inv + 12582912.0f; q[i] = (int8_t)v.i; }
        for (; i < st; i++) q[i] = 0;
        K->sx[j] = m * (1.0f / 127.0f);
    }
}
static inline float scale(uint32_t at, int i) { return f_exp((float)(kt_ram[at + i] ^ 128) * -0.0288811325f); }      /* 2^(-k/24) */
/* Y[j] = W X[j] + b for J rows; matrix rows are unpacked in groups that fill whole vector blocks */
static void lin(kt_wk *K, const kt_lin *l, const float *X, int J, int xs, float *Y, int ys) {
    const int st = P16(l->in), blk = l->bits == 3 ? 128 : 32; int g = 1; while (g * st & (blk - 1)) g *= 2;
    PF(0, quant(K, X, J, l->in, xs));
    const uint8_t *w = kt_ram + l->w; const int8_t *row = K->row;
    for (int o = 0; o < l->out; o++, row += st) {
        if (l->bits == 8) row = (const int8_t *)w + o * st;
        else if (!(o & (g - 1))) { row = K->row; const int n = g * st / blk; PF(1, l->bits == 3 ? planes(w, K->row, n) : nibbles(w, K->row, n)); w += n * (l->bits == 3 ? 48 : 16); }
        const float s = l->s == 0xFFFF ? l->ss : scale(l->s, o) * l->ss, b = l->bs != 0.0f ? (float)(int8_t)kt_ram[l->b + o] * l->bs : 0.0f; float *y = Y + o; const int8_t *x = K->xq;
        for (int j = 0; j < J; j++, y += ys, x += st) *y = (float)dot8(row, x, st >> 4) * (K->sx[j] * s) + b;
    }
}

/* ---- the passes. A pass keeps the last 2 * pad rows of its input, so it answers pad rows late. */
static void norm(float *x, int n) {
    float mu = 0.0f, v = 0.0f; const float r = f_recip((float)n); for (int i = 0; i < n; i++) mu += x[i]; mu *= r;
    for (int i = 0; i < n; i++) { const float d = x[i] - mu; x[i] = d; v += d * d; } v = f_rsqrt(v * r + 1e-6f); for (int i = 0; i < n; i++) x[i] *= v;
}
static float g_h[KW * EMAX], g_t[KW * DMAX];
static void run_pass(const kt_stack *S, const kt_pass *p, const float *x, float *y, int J, int D) {      /* rows x[-pad .. J-1+pad] are readable */
    const int k = p->k, c = k / 2; const uint8_t *q = kt_ram + p->t; const int8_t *g = (const int8_t *)q + D, *bi = g + D, *re = bi + D, *w = re + D; float ts[DMAX]; for (int i = 0; i < D; i++) ts[i] = scale(p->t, i) * p->dss;
    for (int j = 0; j < J; j++) {
        float *t = g_t + j * D; const float *r = x + (j - c * p->d) * D; const int dD = p->d * D;
        PF(2, for (int i = 0; i < D; i++) { const int8_t *a = w + i * k; const float *z = r + i; float v = 0.0f; for (int n = 0; n < k; n++, z += dD) v += (float)a[n] * *z; t[i] = v * ts[i]; });
        PF(3, norm(t, D); for (int i = 0; i < D; i++) t[i] = t[i] * ((float)g[i] * p->gs) + (float)bi[i] * p->bs);
    }
    const kt_lin *up = S->up + p->u, *dn = S->dn + p->u; const int E = up->out; PF(4, lin(&g_wk, up, g_t, J, D, g_h, E));
    PF(5, for (int i = 0; i < J * E; i++) g_h[i] = f_gelu(g_h[i]));
    PF(4, lin(&g_wk, dn, g_h, J, E, g_t, D));
    TICK();
    for (int j = 0; j < J; j++) for (int i = 0; i < D; i++) y[j * D + i] = x[j * D + i] + g_t[j * D + i] * ((float)re[i] * p->rs);
}
static float g_hist[MX(KT_HISTP * KT_DP, KT_HISTA * KT_DA + KT_HISTD * KT_DD)], g_x[MX((2 * KT_PADP + KW) * KT_DP, MX((2 * KT_PADA + KW) * KT_DA, (2 * KT_PADD + KW) * KT_DD))];
typedef struct { float *hist; int have[8], outn[8]; } kt_run;
/* in: J rows in x (rows after the end of the sentence are zero); out: x holds the rows that became ready, scaled by the stack's last norm; returns their count */
COLD static int push(const kt_stack *S, kt_run *R, float *x, int J, int D, int total) {
    float *h = R->hist;
    for (int i = 0; i < S->n; i++) {
        const kt_pass *p = S->p + i; const int pad = p->k / 2 * p->d; const size_t H = (size_t)(2 * pad * D) * sizeof(float);
        memcpy(g_x, h, H); memcpy(g_x + 2 * pad * D, x, (size_t)(J * D) * sizeof(float)); memcpy(h, g_x + J * D, H); h += 2 * pad * D;
        const int first = R->have[i] - pad, skip = first < 0 ? (-first < J ? -first : J) : 0; int m = J - skip; if (R->outn[i] + m > total) m = total - R->outn[i]; if (m < 0) m = 0;
        if (m) run_pass(S, p, g_x + (pad + skip) * D, x, m, D);
        R->have[i] += J; R->outn[i] += m; J -= skip; if (J <= 0) return 0;
        memset(x + m * D, 0, (size_t)((J - m) * D) * sizeof(float));
    }
    const int8_t *g = (const int8_t *)kt_ram + S->g; int m = J; for (int j = 0; j < m; j++) { float *r = x + j * D; norm(r, D); for (int i = 0; i < D; i++) r[i] *= (float)g[i] * S->gs; }
    return m;
}

/* ---- the sound half */
static int16_t r_sh[2048], r_sn[2048]; static float g_ola[WIN], g_aH[2][NB], g_aN[2][NB], g_ph[2][NB], g_Y[4][NB], g_S[4][NB];
#define SRC 4096.0f             /* fixed point of the two source rings */
typedef struct { uint32_t ph, rs; int src, T, n, done; int16_t K, rest; float rK; kt_sink out; void *user; } kt_syn;
#define KT_REST 7               /* the last 56 ms after a mark such as . or , are silence: the voice is quiet by then, and would let a faint puff of noise rise at the very edge */
static int mark(int v) { return v >= ESP_PH_EXCL && v <= ESP_PH_QUEST; }
static kt_syn Q; static float hz[256]; static uint8_t vu[256];                       /* pitch and voicing of the frames (ring) */
typedef struct { int j, n, last; float C[(KW + 1) * KT_NC]; } kt_job;

/* one hop of source from frame centre i0 to i1: a pulse train with all harmonics up to 11 kHz at equal strength, sum of sin(kx) in closed form, and white noise */
static void source(int i0, int i1, int s0, int s1) {
    const float f0 = hz[i0 & 255], f1 = hz[i1 & 255]; const int u0 = vu[i0 & 255], u1 = vu[i1 & 255];
    for (int s = s0; s < s1; s++) {
        const float w = (float)((s + HOP / 2) % HOP) * (1.0f / HOP); float f = f0 + (f1 - f0) * w, a = 0.0f; if (f < 40.0f) f = 40.0f;
        Q.ph += (uint32_t)f_round(f * 2796.20264f) << 6;                                           /* 2^32 / 24000 / 64 */
        if (u0 | u1) {
            int K = Q.K; while (K < 120 && f * (float)(K + 1) <= 11000.0f) K++; while (K > 1 && f * (float)K > 11000.0f) K--;
            if (K != Q.K) { Q.K = (int16_t)K; Q.rK = f_rsqrt((float)K) * (SRC / 1.0f); }
            const uint32_t h = Q.ph >> 1; const float d = s32(h);                                   /* half the angle */
            if (d > 1e-3f) a = s32((uint32_t)((uint64_t)Q.ph * (uint32_t)K >> 1)) * s32((uint32_t)((uint64_t)Q.ph * (uint32_t)(K + 1) >> 1)) * f_recip(d);
            else a = (float)(int32_t)Q.ph * 1.46291804e-9f * (float)(K * (K + 1) / 2);
            a *= Q.rK * ((float)u0 + (float)(u1 - u0) * w);
        }
        r_sh[s & 2047] = (int16_t)f_round(a * 0.5f); Q.rs = Q.rs * 1664525u + 1013904223u; r_sn[s & 2047] = (int16_t)((int32_t)Q.rs >> 16);
    }
}
COLD static int fill(const int16_t *r, int j, float g, float *dst) {                       /* windowed source frame j, reflected at both ends; 0 if silent */
    int any = 0; memset(dst, 0, NFFT * sizeof(float)); int t = j * HOP - WIN / 2; const int in = t >= 0 && t + WIN <= Q.n; dst += (NFFT - WIN) / 2;
    for (int i = 0; i < WIN; i++, t++) { int u = t; if (!in) { if (u < 0) u = -u; if (u >= Q.n) u = 2 * (Q.n - 1) - u; if (u < 0) u = 0; } const int v = r[u & 2047]; any |= v; dst[i] = (float)v * g * g_win[i]; }
    return any;
}
COLD static void emit(int j) {                                                           /* the 192 samples that frame j completes */
    int16_t pcm[HOP]; int k = 0; const int s0 = j * HOP - WIN / 2;
    for (int i = 0; i < HOP; i++) {
        const int s = s0 + i; if (s < 0 || s >= Q.n) continue;
        float r = 1.0f / 1.5f; if (j < 4 || j > Q.T) { float ws = 0.0f; for (int q = j > 3 ? j - 3 : 0; q <= Q.T && q * HOP - WIN / 2 <= s; q++) { const int t = s - q * HOP + WIN / 2; if (t < WIN) ws += g_win[t] * g_win[t]; } r = ws > 1e-11f ? f_recip(ws) : 0.0f; }
        const int c = s >= Q.n - Q.rest ? 0 : f_round(g_ola[i] * r * (KT_GAIN * 32768.0f)); pcm[k++] = (int16_t)(c > 32767 ? 32767 : c < -32768 ? -32768 : c);
    }
    if (k) { Q.out(pcm, k, Q.user); Q.done += k; }
    memmove(g_ola, g_ola + HOP, (WIN - HOP) * sizeof(float)); memset(g_ola + WIN - HOP, 0, HOP * sizeof(float));
}
static void frames2(int j, const float *C, int two) {                                /* frames j and j + 1 (two = 0: only j) */
    const int8_t *mt = (const int8_t *)kt_ram + KT_MEANS; const uint8_t *ks = kt_ram + KT_BSCALE; float x[2 * KT_NC]; const int nr = two + 1;
    for (int r = 0; r < nr; r++) for (int k = 0; k < KT_NC; k++) x[r * KT_NC + k] = C[r * KT_NC + k] * f_exp((float)(ks[k] ^ 128) * -0.0288811325f) * kt_bss;
    PF(6, lin(&g_wk2, &kt_BH, x, nr, KT_NC, g_aH[0], NB); lin(&g_wk2, &kt_BN, x + KT_RH, nr, KT_NC, g_aN[0], NB)); if (!two) memset(g_aH[1], 0, sizeof g_aH[1]);
    for (int r = 0; r < nr; r++) for (int b = 0; b < NB; b++) { float a = g_aH[r][b] + (float)mt[b] * kt_mHs; g_aH[r][b] = a > 6.0f ? 6.0f : a < -12.0f ? -12.0f : a; a = g_aN[r][b] + (float)mt[NB + b] * kt_mNs; g_aN[r][b] = a > 6.0f ? 6.0f : a; }
    /* phase: alpha x minimum phase + beta + a learned part below 4 kHz */
    PF(7, join2(g_aH[0], NULL, g_aH[1], NULL); for (int i = 0; i < NFFT; i++) { const float w = i == 0 || i == NFFT / 2 ? 1.0f / NFFT : i < NFFT / 2 ? 2.0f / NFFT : 0.0f; g_fr[i] *= w; g_fi[i] *= w; } fftn(g_fr, g_fi); split2(NULL, g_ph[0], NULL, g_ph[1]));
#if KT_RP
    float *rp = g_Y[0]; lin(&g_wk2, &kt_BP, x + KT_RH + KT_RN, nr, KT_NC, rp, KT_NPH);
    for (int r = 0; r < nr; r++) for (int b = 0; b < NB; b++) { g_ph[r][b] = g_ph[r][b] * ((float)mt[2 * NB + b] * kt_pas) + (float)mt[3 * NB + b] * kt_pbs + (b < KT_NPH ? rp[r * KT_NPH + b] : 0.0f); }
#endif
    for (int r = 0; r < nr; r++) {
        int v = 0; PF(8, v = fill(r_sh, j + r, 2.0f / (SRC * 256.0f), g_fr); fill(r_sn, j + r, 1.0f / (32768.0f * 256.0f), g_fi); fftn(g_fr, g_fi); split2(g_S[0], g_S[1], g_S[2], g_S[3])); float *yr = g_Y[2 * r], *yi = g_Y[2 * r + 1];
        PF(9, for (int b = 0; b < NB; b++) {
            const float mn = f_exp(g_aN[r][b]); float re = mn * g_S[2][b], im = mn * g_S[3][b];
            if (v) { float s, c; const float m = f_exp(g_aH[r][b]); f_sincos(g_ph[r][b], &s, &c); s *= m; c *= m; re += c * g_S[0][b] - s * g_S[1][b]; im += c * g_S[1][b] + s * g_S[0][b]; }
            yr[b] = re; yi[b] = im;
        });
    }
    if (!two) memset(g_Y[2], 0, 2 * sizeof g_Y[0]);
    PF(10, join2(g_Y[0], g_Y[1], g_Y[2], g_Y[3]));
    for (int r = 0; r < nr; r++) { const float *y = (r ? g_fi : g_fr) + (NFFT - WIN) / 2; for (int i = 0; i < WIN; i++) g_ola[i] += y[i] * g_win[i] * (1.0f / NFFT); PF(11, emit(j + r)); }
}
static void synth_job(void *arg) {
    const kt_job *q = arg;
    for (int k = 0; k < q->n; k += 2) {
        const int two = k + 1 < q->n, end = q->last && k + 2 >= q->n; int need = (q->j + k + two) * HOP + WIN / 2; if (need > Q.n || end) need = Q.n;
        while (Q.src < need) { int i0 = Q.src < HOP / 2 ? 0 : (Q.src - HOP / 2) / HOP, i1 = i0 + 1 < Q.T ? i0 + 1 : Q.T - 1, e = (i0 + 1) * HOP + HOP / 2; if (Q.src < HOP / 2) { i1 = 0; e = HOP / 2; } if (e > need) e = need; PF(12, source(i0, i1, Q.src, e)); Q.src = e; }
        frames2(q->j + k, q->C + k * KT_NC, two);
        TICK();
    }
    if (q->last) { emit(q->j + q->n); emit(q->j + q->n + 1); }
}

/* ---- the network half */
static int8_t g_enc[KT_MAX_TOK * KT_DP]; static float g_es[KT_MAX_TOK];               /* encoder output, 8 bits and a scale per symbol */
static COLD void encode(const uint8_t *ids, int L, uint8_t *dur) {
    static float x[KW * KT_DP]; const int D = KT_DP; float mu[KT_DP] = {0}; const uint8_t *q = kt_ram; 
#if KT_CTX
    int ask = 0, exc = 0, mark = -1;
#endif
   
    kt_run R = {g_hist, {0}, {0}}; memset(g_hist, 0, sizeof g_hist); int in = 0, out = 0;
    for (int go = !KT_CTX; go < 2; go++) for (int i = 0; go ? out < L : i < L;) {                 /* first the mean over the sentence, then the passes */
        const int m = go ? KT_F : 1; if (go) memset(x, 0, sizeof x);
        for (int k = 0; k < m; k++) {
            const int t = go ? in + k : i; if (t >= L) break; float *r = x + k * D; const int v = ids[t]; int8_t *w = g_wk.row; const int st = P16(D), blk = 128; (void)st;
            planes(q + kt_emb_w + v * D / blk * 48, w, 1 + (D - 1) / blk); const float s = scale(kt_emb_s, v) * kt_emb_ss; for (int c = 0; c < D; c++) r[c] = (float)w[c] * s;
#if KT_CTX
            if (t > mark || !t) { mark = t; while (mark < L - 1 && ids[mark] != ESP_PH_DOT && ids[mark] != ESP_PH_QUEST && ids[mark] != ESP_PH_EXCL) mark++; ask = ids[mark] == ESP_PH_QUEST; exc = ids[mark] == ESP_PH_EXCL; }   /* the end mark of this symbol's own sentence */
            const int8_t *cx = (const int8_t *)q + kt_cx; const float a = ask ? kt_cxs[0] : 0.0f, b = exc ? kt_cxs[1] : 0.0f, n0 = t < 32 ? (1.0f - (float)t * 0.03125f) * kt_cxs[2] : 0.0f, n1 = L - 1 - t < 32 ? (1.0f - (float)(L - 1 - t) * 0.03125f) * kt_cxs[3] : 0.0f;
#if KT_CTX > 2
            const float n5 = ask && mark - t < 16 ? (1.0f - (float)(mark - t) * 0.0625f) * kt_cxs[5] : 0.0f; for (int c = 0; c < D; c++) r[c] += (float)cx[5 * D + c] * n5;
#endif
            for (int c = 0; c < D; c++) { r[c] += (float)cx[c] * a + (float)cx[D + c] * b + (float)cx[2 * D + c] * n0 + (float)cx[3 * D + c] * n1; if (go) r[c] += mu[c] * ((float)cx[4 * D + c] * kt_cxs[4]); else mu[c] += r[c]; }
#endif
        }
        if (!go) { i++; if (i == L) { const float n = f_recip((float)L); for (int c = 0; c < D; c++) mu[c] *= n; } continue; }
        in += m; const int n = push(&kt_enc, &R, x, m, D, L);
        for (int j = 0; j < n && out < L; j++, out++) {
            const float *r = x + j * D; float ld, a = 1e-20f; lin(&g_wk, &kt_dur, r, 1, D, &ld, 1); const int v = f_round(f_exp(ld) - 1.0f);
#ifdef KT_DUMP
            kt_dump("ld", out, &ld, 1);
#endif
            dur[out] = (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v);
            for (int c = 0; c < D; c++) { const float b = f_abs(r[c]); if (b > a) a = b; } g_es[out] = a * (1.0f / 127.0f); a = 127.0f * f_recip(a); for (int c = 0; c < D; c++) g_enc[out * D + c] = (int8_t)f_round(r[c] * a);
        }
    }
}

void kt_init(void) { static int ready; if (!ready) {
#ifndef KT_TABLES
    unpack_all();
#endif
    tables(); ready = 1; } }
COLD int kt_ids(const uint8_t *ids, int L, uint32_t seed, kt_sink out, void *user) {
    static uint8_t dur[KT_MAX_TOK]; static float xa[KW * (KT_DP + 4)], za[KW * MX(KT_DA, KT_DP + 4)], xd[KW * KT_DD], f[(KW + 1) * NF], g[KW * NF], C[KW * KT_NC], qa[(KT_F / 2 + 3) * KT_DA], lr[64]; static uint8_t vr[64]; static kt_job job[2];
    kt_init(); if (L < 2 || L > KT_MAX_TOK) return -1;
#ifdef KT_DUMP
    { float t[KT_MAX_TOK]; for (int i = 0; i < L; i++) t[i] = ids[i]; kt_dump("ids", L, t, L); }
#endif
    PF(13, encode(ids, L, dur)); int T2 = 0; for (int i = 0; i < L; i++) T2 += dur[i];
    if (T2 < 8) return -2;
    const int T = 2 * T2, J = T + 1, F2 = KT_F / 2; kt_run ra = {g_hist, {0}, {0}}, rd = {g_hist + KT_HISTA * KT_DA, {0}, {0}};
    memset(g_hist, 0, sizeof g_hist); memset(g_ola, 0, sizeof g_ola); memset(f, 0, sizeof f); memset(&Q, 0, sizeof Q); Q.rs = seed ? seed : 1u; Q.T = T; Q.n = T * HOP; Q.rest = mark(ids[L - 2]) ? KT_REST * HOP : 0; Q.out = out; Q.user = user;
    int tok = 0, r = 0, in2 = 0, a_in = 0, a_out = 0, qn = 0, d_in = 0, d_out = 0, jb = 0, busy = 0; job[0].n = job[1].n = 0; job[0].j = 0;
    while (d_out < J) {
        /* 62.5 fps: up to F2 rows in; every row is its symbol's encoding and the place inside the symbol */
        int real = 0; for (; real < F2 && in2 + real < T2; real++) {
            float *u = xa + real * (KT_DP + 4); while (r >= dur[tok]) { tok++; r = 0; }
            const float ln = (float)dur[tok], rel = (float)r + 0.5f, q = f_recip(ln), s = g_es[tok]; const int8_t *e = g_enc + tok * KT_DP; for (int c = 0; c < KT_DP; c++) u[c] = (float)e[c] * s;
            u[KT_DP] = rel * q; u[KT_DP + 1] = 1.0f - rel * q; u[KT_DP + 2] = f_log(ln) * (1.0f / 3.0f); u[KT_DP + 3] = rel < ln * 0.5f ? 1.0f : 0.0f; r++;
        }
        memset(za, 0, sizeof za); if (real) lin(&g_wk, &kt_fin, xa, real, KT_DP + 4, za, KT_DA);
        in2 += F2; int na = push(&kt_a, &ra, za, F2, KT_DA, T2); if (na > T2 - a_in) na = T2 - a_in;
        /* pitch and voicing; a row waits in qa until the 2 frames after it are known (5-tap pitch filter over voiced frames) */
        if (na > 0) {
            float pv[4 * KW]; memcpy(qa + qn * KT_DA, za, (size_t)(na * KT_DA) * sizeof(float)); lin(&g_wk, &kt_pit, za, na, KT_DA, pv, 4);
            for (int k = 0; k < 2 * na; k++) { const int t = 2 * a_in + k; lr[t & 63] = pv[2 * k]; vr[t & 63] = pv[2 * k + 1] > 0.0f; }
            a_in += na; qn += na;
        }
        na = a_in == T2 ? qn : qn - 1; if (na > F2) na = F2;
        /* f row 0 = the frame before this tile; rows 1.. = new 125 fps frames; conditioning row j = mean(frame j-1, frame j) */
        int nn = 0, rows = 0;
        for (int k = 0; k < 2 * na; k++) {
            const int t = 2 * a_out + k; float *v = f + (1 + nn) * NF, lf = lr[t & 63]; const int on = vr[t & 63]; nn++;
            if (on) { static const uint8_t K5[5] = {1, 3, 4, 3, 1}; float a = 0.0f, b = 0.0f; for (int q = -2; q <= 2; q++) if (t + q >= 0 && t + q < T && vr[(t + q) & 63]) { a += (float)K5[q + 2] * lr[(t + q) & 63]; b += (float)K5[q + 2]; } lf = a * f_recip(b); }
            hz[t & 255] = 200.0f * f_exp(lf * 0.693147182f); vu[t & 255] = (uint8_t)on; memcpy(v, qa + (k >> 1) * KT_DA, KT_DA * sizeof(float)); v[KT_DA] = k & 1 ? 1.0f : -1.0f; v[KT_DA + 1] = (float)on;
            for (int w = 0; w < KT_NW / 2; w++) { float s = 0.0f, c = 0.0f; if (on) f_sincos(lf * (float)(w + 1) * 1.57079633f, &s, &c); v[KT_DA + 2 + w] = s; v[KT_DA + 2 + KT_NW / 2 + w] = c; }
        }
        if (nn) {
            if (a_out == 0) memcpy(f, f + NF, NF * sizeof(float));
            a_out += na; qn -= na; memmove(qa, qa + na * KT_DA, (size_t)(qn * KT_DA) * sizeof(float));
            for (int k = 0; k < nn; k++, rows++) for (int i = 0; i < NF; i++) g[rows * NF + i] = 0.5f * (f[k * NF + i] + f[(k + 1) * NF + i]);
            memcpy(f, f + nn * NF, NF * sizeof(float)); if (a_out == T2) { memcpy(g + rows * NF, f, NF * sizeof(float)); rows++; }        /* conditioning row T = frame T-1 */
            lin(&g_wk, &kt_cin, g, rows, NF, xd, KT_DD);
        }
        d_in += rows; if (d_in >= J && rows < KT_F) { memset(xd + rows * KT_DD, 0, (size_t)((KT_F - rows) * KT_DD) * sizeof(float)); rows = KT_F; }
        if (!rows) continue;
        int nd = push(&kt_d, &rd, xd, rows, KT_DD, J); if (nd > J - d_out) nd = J - d_out;
        if (nd <= 0) continue;
        lin(&g_wk, &kt_out, xd, nd, KT_DD, C, KT_NC);
#ifdef KT_DUMP
        for (int k = 0; k < nd; k++) kt_dump("coef", d_out + k, C + k * KT_NC, KT_NC);
#endif
        /* the sound half of this tile: an even number of frames (an odd one waits for the next tile) */
        kt_job *q = job + jb; memcpy(q->C + q->n * KT_NC, C, (size_t)(nd * KT_NC) * sizeof(float)); q->n += nd; d_out += nd; q->last = d_out == J; const int keep = q->last ? 0 : q->n & 1;
        kt_job *nx = job + (jb ^ 1);
#ifdef KT_DUAL
        if (busy) kt_join();
#endif
        q->n -= keep; nx->j = q->j + q->n; nx->n = keep; if (keep) memcpy(nx->C, q->C + q->n * KT_NC, KT_NC * sizeof(float));
#ifdef KT_DUAL
        kt_fork(synth_job, q); busy = 1;
#else
        synth_job(q);
#endif
        jb ^= 1;
    }
#ifdef KT_DUAL
    if (busy) kt_join();
#endif
    (void)busy; return Q.done;
}

/* "What time is it?" ends low, like a statement; "Is it late?" ends high. The first kind gets a full stop in place of its question mark */
static COLD void questions(uint8_t *p, int n) {
    static const char T[] = "1\x1b\x2d\x18\0" "1\x1b\x25\x29\0" "1\x1b\x28\x18\x2b\0" "1\x1b\x09\x28\0" "1\x0e\x19\x32\0" "1\x0e\x09\x2c\0" "2\x1b\x25\x14\0" "3\x1d\x14\x0b\0" "3\x17\x15\x2c\0" "3\x0a\x2d\x18\0";   /* what where which why who how | when | and so but */
    int st = 1, wh = 0;
    for (int i = 0; i < n;) {
        const int v = p[i++];
        if (v == ESP_PH_DOT || v == ESP_PH_QUEST || v == ESP_PH_EXCL) { if (v == ESP_PH_QUEST && wh) p[i - 1] = ESP_PH_DOT; st = 1; wh = 0; }
        else if (v >= ESP_PH_COMMA && v < ESP_PH_QUEST) { st = 1; wh &= 1; }          /* "When you leave, will you call?" */
        else if (v > ESP_PH_QUEST) {
            char w[8]; int k = 0; for (i--; i < n && p[i] > ESP_PH_QUEST; i++) if (p[i] != 48 && p[i] != 49 && k < 7) w[k++] = (char)p[i];
            if (!st) continue;
            w[k] = 0; st = 0;
            for (const char *t = T; *t; t += strlen(t) + 1) {
                const int m = (int)strlen(t + 1), c = *t - '0';
                if (memcmp(w, t + 1, (size_t)m) || !(k == m || (c < 3 && k == m + 1 && w[m] == (w[m - 1] == 24 ? 23 : 28)))) continue;
                if (c == 3) st = 1; else wh = c;
            }
        }
    }
}

COLD int kt_say(const char *text, uint32_t seed, kt_sink out, void *user) {
    static uint8_t ids[1024]; int n = esp_g2p_text_to_ids(text, ids, (int)sizeof ids, NULL), a = 1, tot = 0; if (n < 3) return -1;
    n--;                                            /* ids[0] and ids[n] are the edge symbols */
    if (!mark(ids[n - 1])) ids[n++] = ESP_PH_DOT;   /* without a mark the last sound runs into noise, so the line gets a full stop */
#if KT_CTX
    questions(ids, n);
#endif
    while (a < n) {
        int e = n; uint8_t pc[KT_MAX_TOK];
        if (n - a > KT_MAX_TOK - 2) {               /* split: the last sentence end, else clause mark, else space, that fits */
            e = a + KT_MAX_TOK - 2; int f = 0, c = 0, s = 0;
            for (int i = a + 20; i < e; i++) { if (ids[i] == ESP_PH_DOT || ids[i] == ESP_PH_QUEST || ids[i] == ESP_PH_EXCL) f = i + 1; if (ids[i] >= ESP_PH_COMMA && ids[i] <= ESP_PH_QUEST) c = i + 1; if (ids[i] == ESP_PH_SPACE) s = i + 1; }
            e = f ? f : c ? c : s ? s : e;
        }
        pc[0] = 0; memcpy(pc + 1, ids + a, (size_t)(e - a)); pc[e - a + 1] = 0; const int r = kt_ids(pc, e - a + 2, seed + (uint32_t)a, out, user); if (r < 0) return tot ? tot : r;
        tot += r; a = e; while (a < n && ids[a] == ESP_PH_SPACE) a++;
    }
    return tot;
}
