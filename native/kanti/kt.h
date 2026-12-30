#ifndef KT_H
#define KT_H
#include <stdint.h>
/* Kanti Tiny voice engine 2 (24 kHz, text to PCM), pure C99, no malloc. Build with -DKT_WEIGHTS='"kt_weights.h"' -ffp-contract=off.
 * -DKT_PIE : ESP32-S3 vector unit.  -DKT_PIE_P4 : ESP32-P4 vector unit.  -DKT_DUAL : sound synthesis runs as jobs on a second core; the platform supplies kt_fork / kt_join. */
#define KT_VERSION "1.0.1"
#ifndef KT_MAX_TOK
#define KT_MAX_TOK 256          /* phonemes per piece; longer text is split at punctuation or a space */
#endif
#define KT_HOP 192
typedef void (*kt_sink)(const int16_t *pcm, int n, void *user);          /* up to 192 samples (8 ms) per call; with KT_DUAL it is called on the second core */
void kt_init(void);                                                        /* optional: unpack the tables at power-up, so that the first sentence does not wait for it */
int kt_say(const char *text, uint32_t seed, kt_sink out, void *user);      /* returns samples written, < 0 on error. A text without a mark at its end is read as if it had a full stop */
int kt_ids(const uint8_t *ids, int n, uint32_t seed, kt_sink out, void *user);
#ifdef KT_DUAL
void kt_fork(void (*job)(void *), void *arg);                              /* run job(arg) on the other core */
void kt_join(void);                                                        /* wait until it has finished */
#endif
#ifdef KT_DUMP
extern void kt_dump(const char *what, int row, const float *v, int n);
#endif
#ifdef KT_PROF
extern uint32_t kt_prof[16];
#endif
#endif
