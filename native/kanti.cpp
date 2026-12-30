// kanti.cpp: newsroom's face on Kanti Tiny (native/kanti/); see kanti.h.

#include "kanti.h"

extern "C" {
#include "kanti/kt.h"
}

#include <mutex>
#include <new>
#include <vector>

struct nrttsk {
    std::vector<float> audio;
    bool out_of_memory = false;
};

// Kanti's tables and working memory are static
static std::mutex kanti_lock;

// called from C, which an exception can't cross
static void keep(const int16_t * pcm, int n, void * user) {
    auto * h = static_cast<nrttsk *>(user);
    if (h->out_of_memory) return;
    try {
        for (int i = 0; i < n; ++i) h->audio.push_back((float) pcm[i] / 32768.0f);
    } catch (const std::bad_alloc &) {
        h->out_of_memory = true;
    }
}

extern "C" {

const char * nrttsk_version(void) { return KT_VERSION; }

nrttsk * nrttsk_open(void) { return new (std::nothrow) nrttsk(); }

void nrttsk_free(nrttsk * h) { delete h; }

int nrttsk_speak(nrttsk * h, const char * text, uint32_t seed) {
    if (!h) return -1;
    h->audio.clear();
    h->out_of_memory = false;
    if (!text) return 0;
    std::lock_guard<std::mutex> lock(kanti_lock);
    const int n = kt_say(text, seed, keep, h);
    if (h->out_of_memory) {
        h->audio.clear();
        return -1;
    }
    if (n <= 0) h->audio.clear();
    return (int) h->audio.size();
}

const float * nrttsk_audio(nrttsk * h) { return h ? h->audio.data() : nullptr; }
int nrttsk_audio_length(nrttsk * h) { return h ? (int) h->audio.size() : 0; }

}  // extern "C"
