// test_kanti.cpp: Kanti against upstream's reference results, through
// newsroom's face on it. Each of the 50 sentences has to come out with the
// sample count and checksum upstream publishes, on every platform.
//
//   native/build/test-kanti GOLDEN_DIR

#include "kanti.h"

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <string>

int main(int argc, char ** argv) {
    if (argc != 2) {
        std::fprintf(stderr, "usage: test-kanti GOLDEN_DIR\n");
        return 2;
    }
    const std::string dir(argv[1]);
    std::ifstream sentences(dir + "/sentences.txt"), expected(dir + "/expected.txt");
    nrttsk * h = nrttsk_open();
    if (!sentences || !expected || !h) {
        std::fprintf(stderr, "cannot read the references in %s\n", argv[1]);
        return 2;
    }
    int count = 0, failures = 0;
    std::string line;
    while (std::getline(sentences, line)) {
        ++count;
        long want_i = 0, want_samples = 0;
        unsigned long want_sum = 0;
        if (!(expected >> want_i >> want_samples >> want_sum) || want_i != count) {
            std::printf("FAIL   no reference for line %d\n", count);
            ++failures;
            break;
        }
        const int samples = nrttsk_speak(h, line.c_str(), 0x5EED1234u);
        const float * pcm = nrttsk_audio(h);
        uint32_t sum = 2166136261u;
        for (int i = 0; i < samples; ++i) {
            const uint16_t v = (uint16_t) (int16_t) std::lrintf(pcm[i] * 32768.0f);
            sum = (sum ^ (v & 255u)) * 16777619u;
            sum = (sum ^ (uint32_t) (v >> 8)) * 16777619u;
        }
        if (samples != want_samples || sum != (uint32_t) want_sum || samples != nrttsk_audio_length(h)) {
            std::printf("FAIL   %s\n       %d samples, checksum %u; expected %ld, %lu\n", line.c_str(), samples, sum,
                        want_samples, want_sum);
            ++failures;
        }
    }
    if (nrttsk_speak(h, "", 1) != 0 || nrttsk_speak(h, "\"\"", 1) != 0 || nrttsk_audio_length(h) != 0) {
        std::printf("FAIL   a text with nothing to say should make no samples\n");
        ++failures;
    }
    nrttsk_free(h);
    if (count != 50) {
        std::printf("FAIL   %d sentences, expected 50\n", count);
        ++failures;
    }
    std::printf("Kanti %s: %d sentences, %d failures\n", nrttsk_version(), count, failures);
    return failures ? 1 : 0;
}
