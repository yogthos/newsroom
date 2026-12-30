Kanti Tiny 1.0.1, a small English text-to-speech engine in C99, voice included.
Copied unmodified from https://github.com/kantiai/kanti-tts at v1.0.1
(885c4bd9a292bd1538ec7192a98d0431f23ce520): the files of its `engine/` that a
desktop build reads, and its licences. The microcontroller builds are left out.

`native/kanti.cpp` is newsroom's face on it, and `test/golden/kanti` holds
upstream's reference sentences and checksums. To update, copy the same files
from a newer tag and run `jolt kanti-test`.

Apache-2.0 (`LICENSE`, `NOTICE`). The pronunciation dictionary is made from
CMUdict, whose licence, `CMUDICT-LICENSE`, has to go with every copy.
