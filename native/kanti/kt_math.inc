/* Deterministic float math and a 1024-point radix-4 FFT (adds and multiplies only, so every target gives the same bits). */
static float f_abs(float x) { return x < 0 ? -x : x; }
static float f_rsqrt(float x) { union { float f; uint32_t u; } v; v.f = x; v.u = 0x5F3759DFu - (v.u >> 1); float y = v.f, h = 0.5f * x; for (int i = 0; i < 3; i++) y = y * (1.5f - h * y * y); return y; }
static float f_recip(float x) { union { float f; uint32_t u; } v; v.f = x; v.u = 0x7EF311C7u - v.u; float y = v.f; for (int i = 0; i < 3; i++) y = y * (2.0f - x * y); return y; }
static int f_round(float x) { union { float f; int32_t i; } v; v.f = x + 12582912.0f; return v.i - 0x4B400000; }      /* |x| < 2^22, ties to even */
static inline float f_exp(float x) {              /* relative error 4e-6 */
    const float kf = x * 1.44269504f; const int k = f_round(kf); const float r = (kf - (float)k) * 0.693147182f;
    const float p = 1.0f + r * (1.0f + r * (0.5f + r * (0.166666672f + r * (0.0416666679f + r * 0.00833333377f)))); union { float f; uint32_t u; } v; v.u = (uint32_t)(k + 127) << 23; return p * v.f;
}
static float f_log(float x) {
    union { float f; uint32_t u; } v; v.f = x; int e = (int)((v.u >> 23) & 0xFF) - 127; v.u = (v.u & 0x007FFFFFu) | 0x3F800000u; float m = v.f; if (m > 1.41421356f) { m *= 0.5f; e++; }
    float t = (m - 1.0f) * f_recip(m + 1.0f), t2 = t * t; return 2.0f * t * (1.0f + t2 * (0.333333343f + t2 * (0.2f + t2 * (0.142857149f + t2 * 0.111111112f)))) + (float)e * 0.693147182f;
}
/* one sine table (1024 steps a cycle, a quarter more for the cosine); s32: a cycle is 2^32 */
static float g_sin[1024 + 257];
static inline float s32(uint32_t p) { const float *t = g_sin + (p >> 22); const float a = t[0]; return a + (t[1] - a) * ((float)(p & 0x3FFFFFu) * 2.38418579e-7f); }
static void f_sincos(float x, float *s, float *c) { const int32_t p = f_round(x * 10430.3784f); *s = s32((uint32_t)p << 16); *c = s32(((uint32_t)p << 16) + 0x40000000u); }   /* angle in steps of 1/65536 cycle, |x| < 400 */
#define GELU_N 768      /* GELU (tanh form) on [-6, 6], steps of 1/64, linear between */
static float g_gelu[GELU_N + 1], g_win[WIN];
static inline float f_gelu(float u) { if (u >= 6.0f) return u; if (u <= -6.0f) return 0.0f; const float t = (u + 6.0f) * 64.0f; const int i = (int)t; const float a = g_gelu[i]; return a + (t - (float)i) * (g_gelu[i + 1] - a); }
static void tables(void) {
    for (int i = 0; i <= 256; i++) { const float x = (float)i * 0.00613592315f, y = x * x; const float s = x * (1.0f + y * (-0.166666672f + y * (0.00833333377f + y * (-0.000198412701f + y * 2.75573188e-6f)))); g_sin[i] = g_sin[1024 + i] = s; g_sin[512 - i] = s; g_sin[512 + i] = -s; if (i) g_sin[1024 - i] = -s; }
    g_sin[1024] = 0.0f;
    for (int i = 0; i < WIN; i++) g_win[i] = 0.5f - 0.5f * s32((uint32_t)((uint64_t)i * 4294967296ull / WIN) + 0x40000000u);
    for (int i = 0; i <= GELU_N; i++) { const float u = -6.0f + (float)i * 0.015625f, z = 0.797884561f * (u + 0.044715f * u * u * u); float e = z > 9.0f ? 1.0f : 0.0f; if (z <= 9.0f && z > -30.0f) { const float q = f_exp(2.0f * z); e = q * f_recip(q + 1.0f); } g_gelu[i] = u * e; }
}
static float g_fr[NFFT], g_fi[NFFT];
/* forward transform in place, base-4 digit-reversed input; inverse = forward with real and imaginary parts swapped by the caller */
static void fftn(float *re, float *im) {
    static uint16_t rv[NFFT]; if (!rv[1]) for (int i = 0; i < NFFT; i++) { int j = 0, v = i; for (int d = 0; d < 5; d++) { j = j << 2 | (v & 3); v >>= 2; } rv[i] = (uint16_t)j; }
    for (int i = 0; i < NFFT; i++) { const int j = rv[i]; if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; } }
    for (float *pr = re, *pi = im; pr < re + NFFT; pr += 4, pi += 4) {
        const float a0r = pr[0], a0i = pi[0], b1r = pr[1], b1i = pi[1], b2r = pr[2], b2i = pi[2], b3r = pr[3], b3i = pi[3], t0r = a0r + b2r, t0i = a0i + b2i, t1r = a0r - b2r, t1i = a0i - b2i, t2r = b1r + b3r, t2i = b1i + b3i, t3r = b1r - b3r, t3i = b1i - b3i;
        pr[0] = t0r + t2r; pi[0] = t0i + t2i; pr[2] = t0r - t2r; pi[2] = t0i - t2i; pr[1] = t1r + t3i; pi[1] = t1i - t3r; pr[3] = t1r - t3i; pi[3] = t1i + t3r;
    }
    for (int len = 16; len <= NFFT; len <<= 2) {
        const int q = len >> 2, st = NFFT / len;
        for (int k = 0; k < q; k++) {
            const float w1r = g_sin[k * st + 256], w1i = -g_sin[k * st], w2r = g_sin[2 * k * st + 256], w2i = -g_sin[2 * k * st], w3r = g_sin[3 * k * st + 256], w3i = -g_sin[3 * k * st];
            for (float *pr = re + k, *pi = im + k; pr < re + NFFT; pr += len, pi += len) {
                const float a0r = pr[0], a0i = pi[0], x1r = pr[q], x1i = pi[q], x2r = pr[2 * q], x2i = pi[2 * q], x3r = pr[3 * q], x3i = pi[3 * q];
                const float b1r = x1r * w1r - x1i * w1i, b1i = x1r * w1i + x1i * w1r, b2r = x2r * w2r - x2i * w2i, b2i = x2r * w2i + x2i * w2r, b3r = x3r * w3r - x3i * w3i, b3i = x3r * w3i + x3i * w3r;
                const float t0r = a0r + b2r, t0i = a0i + b2i, t1r = a0r - b2r, t1i = a0i - b2i, t2r = b1r + b3r, t2i = b1i + b3i, t3r = b1r - b3r, t3i = b1i - b3i;
                pr[0] = t0r + t2r; pi[0] = t0i + t2i; pr[2 * q] = t0r - t2r; pi[2 * q] = t0i - t2i; pr[q] = t1r + t3i; pi[q] = t1i - t3r; pr[3 * q] = t1r - t3i; pi[3 * q] = t1i + t3r;
            }
        }
    }
}
/* two real frames in one complex FFT (g_fr = a, g_fi = b) -> one-sided spectra A, B; any of the outputs may be NULL */
static void split2(float *Ar, float *Ai, float *Br, float *Bi) {
    for (int k = 0; k < NB; k++) { const int m = (NFFT - k) & (NFFT - 1); const float zr = g_fr[k], zi = g_fi[k], cr = g_fr[m], ci = -g_fi[m]; if (Ar) { Ar[k] = 0.5f * (zr + cr); Br[k] = 0.5f * (zi - ci); } Ai[k] = 0.5f * (zi + ci); Bi[k] = -0.5f * (zr - cr); }
}
/* two one-sided spectra -> two real frames times NFFT: g_fr <- a, g_fi <- b (Ai = Bi = NULL: real, even spectra) */
static void join2(const float *Ar, const float *Ai, const float *Br, const float *Bi) {
    for (int k = 0; k < NFFT; k++) { const int m = k < NB ? k : NFFT - k; float ai = 0.0f, bi = 0.0f; if (Ai && m && m < NB - 1) { ai = k < NB ? Ai[m] : -Ai[m]; bi = k < NB ? Bi[m] : -Bi[m]; } g_fr[k] = Ar[m] - bi; g_fi[k] = ai + Br[m]; }
    fftn(g_fi, g_fr);
}
