/* kanti.h: Kanti Tiny in-process, the flat C face newsroom.tts reads through
 * jolt.ffi. Its engine and its one voice are C source, in native/kanti/, so
 * there are no files to load and nothing to download. It runs on the CPU.
 *
 * Its audio goes to the MP3 through nrtts_mp3_add_pcm. */
#ifndef NEWSROOM_KANTI_H
#define NEWSROOM_KANTI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct nrttsk nrttsk;

const char *nrttsk_version(void);

/* NULL only when out of memory */
nrttsk *nrttsk_open(void);
void nrttsk_free(nrttsk *h);

/* Speaks one chunk of text, at most a few sentences, and keeps the 24 kHz
 * audio. Answers the samples made, or -1 when there was nothing it could
 * say. Kanti works in memory of its own, one text at a time, so calls on
 * different threads take turns. */
int nrttsk_speak(nrttsk *h, const char *text, uint32_t seed);
/* the audio of the last nrttsk_speak, valid until the next call */
const float *nrttsk_audio(nrttsk *h);
int nrttsk_audio_length(nrttsk *h);

#ifdef __cplusplus
}
#endif

#endif
