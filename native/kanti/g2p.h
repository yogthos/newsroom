/*
 * English text to phonemes for the Kanti voices.
 *
 * Turns ASCII text into the 53 phoneme ids the acoustic models were trained on (an IPA alphabet), with no heap and tables
 * that can stay in flash. Words: CMUdict and hand-written readings.
 */

#ifndef ESP_G2P_H
#define ESP_G2P_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* -------------------------------------------------------------------------
 * PROGMEM Portability Macros (ESP8266 / AVR vs Host macOS/Linux)
 * ------------------------------------------------------------------------- */
#if defined(ESP8266) || defined(__AVR__)
  #include <pgmspace.h>
  #define ESP_G2P_PROGMEM      PROGMEM
  #define ESP_G2P_READ_U8(p)   pgm_read_byte(p)
  #define ESP_G2P_READ_U16(p)  pgm_read_word(p)
  #define ESP_G2P_READ_U32(p)  pgm_read_dword(p)
#else
  #define ESP_G2P_PROGMEM
  #define ESP_G2P_READ_U8(p)   (*(const uint8_t *)(p))
  #define ESP_G2P_READ_U16(p)  (*(const uint16_t *)(p))
  #define ESP_G2P_READ_U32(p)  (*(const uint32_t *)(p))
#endif

/* -------------------------------------------------------------------------
 * The 53 symbols of the acoustic models, in their order
 * ------------------------------------------------------------------------- */
enum {
    ESP_PH_PAD       = 0,  /* <pad> / BOS / EOS */
    ESP_PH_SPACE     = 1,  /* ' ' */
    ESP_PH_EXCL      = 2,  /* '!' */
    ESP_PH_QUOTE     = 3,  /* '"' */
    ESP_PH_COMMA     = 4,  /* ',' */
    ESP_PH_DOT       = 5,  /* '.' */
    ESP_PH_COLON     = 6,  /* ':' */
    ESP_PH_SEMI      = 7,  /* ';' */
    ESP_PH_QUEST     = 8,  /* '?' */
    ESP_PH_A         = 9,  /* 'a' */
    ESP_PH_B         = 10, /* 'b' */
    ESP_PH_D         = 11, /* 'd' */
    ESP_PH_E         = 12, /* 'e' */
    ESP_PH_F         = 13, /* 'f' */
    ESP_PH_H         = 14, /* 'h' */
    ESP_PH_I         = 15, /* 'i' */
    ESP_PH_J         = 16, /* 'j' */
    ESP_PH_K         = 17, /* 'k' */
    ESP_PH_L         = 18, /* 'l' */
    ESP_PH_M         = 19, /* 'm' */
    ESP_PH_N         = 20, /* 'n' */
    ESP_PH_O         = 21, /* 'o' */
    ESP_PH_P         = 22, /* 'p' */
    ESP_PH_S         = 23, /* 's' */
    ESP_PH_T         = 24, /* 't' */
    ESP_PH_U         = 25, /* 'u' */
    ESP_PH_V         = 26, /* 'v' */
    ESP_PH_W         = 27, /* 'w' */
    ESP_PH_Z         = 28, /* 'z' */
    ESP_PH_AE        = 29, /* 'æ' U+00E6 */
    ESP_PH_DH        = 30, /* 'ð' U+00F0 */
    ESP_PH_NG        = 31, /* 'ŋ' U+014B */
    ESP_PH_TURN_A    = 32, /* 'ɐ' U+0250 */
    ESP_PH_AA        = 33, /* 'ɑ' U+0251 */
    ESP_PH_AO        = 34, /* 'ɔ' U+0254 */
    ESP_PH_SCHWA     = 35, /* 'ə' U+0259 */
    ESP_PH_ER        = 36, /* 'ɚ' U+025A */
    ESP_PH_EH        = 37, /* 'ɛ' U+025B */
    ESP_PH_ER3       = 38, /* 'ɜ' U+025C */
    ESP_PH_G         = 39, /* 'ɡ' U+0261 */
    ESP_PH_IH        = 40, /* 'ɪ' U+026A */
    ESP_PH_R         = 41, /* 'ɹ' U+0279 */
    ESP_PH_FLAP      = 42, /* 'ɾ' U+027E */
    ESP_PH_SH        = 43, /* 'ʃ' U+0283 */
    ESP_PH_UH        = 44, /* 'ʊ' U+028A */
    ESP_PH_AH        = 45, /* 'ʌ' U+028C */
    ESP_PH_ZH        = 46, /* 'ʒ' U+0292 */
    ESP_PH_GLOT      = 47, /* 'ʔ' U+0294 */
    ESP_PH_STRESS1   = 48, /* 'ˈ' U+02C8 */
    ESP_PH_STRESS2   = 49, /* 'ˌ' U+02CC */
    ESP_PH_LONG      = 50, /* 'ː' U+02D0 */
    ESP_PH_TH        = 51, /* 'θ' U+03B8 */
    ESP_PH_IH_BAR    = 52, /* 'ᵻ' U+1D7B */
    ESP_PH_VOCAB_SIZE = 53
};

/* -------------------------------------------------------------------------
 * Per-Token Prosody Flag Bitfields (matches Neural TTS v2 4-dim prosody)
 *
 *   bit 7 (0x80): sentence contains '?' (is_question)
 *   bit 6 (0x40): sentence contains '!' (is_exclamation)
 *   bit 5 (0x20): token itself is clause punctuation (, . ! ? ; :)
 *   bits 4..0 (0x1F): clamped distance (0..20) to next clause punctuation/EOS
 * ------------------------------------------------------------------------- */
#define ESP_PROSODY_QUESTION   ((uint8_t)0x80u)
#define ESP_PROSODY_EXCL       ((uint8_t)0x40u)
#define ESP_PROSODY_IS_PUNCT   ((uint8_t)0x20u)
#define ESP_PROSODY_DIST_MASK  ((uint8_t)0x1Fu)
#define ESP_PROSODY_MAX_DIST   20u

/* -------------------------------------------------------------------------
 * Core API
 * ------------------------------------------------------------------------- */

/**
 * Convert raw English text into compact phoneme IDs [0 (BOS), ..., 0 (EOS)].
 *
 * @param text              Null-terminated UTF-8/ASCII English text.
 * @param out_ids           Output buffer for phoneme IDs (length >= 2).
 * @param max_ids           Capacity of out_ids (and out_prosody_flags if non-NULL).
 * @param out_prosody_flags Optional per-token prosody flags array (may be NULL).
 * @return Number of IDs written (including BOS and EOS), or -1 on invalid args.
 */
int esp_g2p_text_to_ids(const char *text,
                        uint8_t *out_ids,
                        int max_ids,
                        uint8_t *out_prosody_flags);

/**
 * Convert a single lowercase word using ONLY the compact LTS rule engine
 * (without the dictionary). Useful for differential mining
 * and debugging rule coverage.
 *
 * @param word      Null-terminated ASCII word.
 * @param out_ids   Output buffer for phoneme IDs (no BOS/EOS).
 * @param max_ids   Capacity of out_ids.
 * @return Number of phoneme IDs written.
 */
int esp_g2p_word_rules_only(const char *word, uint8_t *out_ids, int max_ids);

/**
 * Decode a phoneme ID array into a null-terminated UTF-8 IPA string for
 * human inspection / debugging. Skips ID 0 (<pad>/BOS/EOS).
 *
 * @param ids       Input phoneme IDs.
 * @param n_ids     Number of IDs.
 * @param out_utf8  Output UTF-8 buffer.
 * @param max_bytes Capacity of out_utf8 (including NUL).
 * @return Number of UTF-8 bytes written (excluding NUL), or -1 on error.
 */
int esp_g2p_ids_to_utf8(const uint8_t *ids,
                        int n_ids,
                        char *out_utf8,
                        int max_bytes);

/**
 * Return the exact Flash (PROGMEM) byte footprint of all G2P lookup tables.
 */
size_t esp_g2p_flash_bytes(void);

/**
 * Return the exact number of exception words stored in the Flash dictionary.
 */
size_t esp_g2p_dict_word_count(void);

/**
 * Return the exact peak runtime RAM (static + internal stack workspace) in bytes.
 */
size_t esp_g2p_ram_bytes(void);

#ifdef __cplusplus
}
#endif

#endif /* ESP_G2P_H */
