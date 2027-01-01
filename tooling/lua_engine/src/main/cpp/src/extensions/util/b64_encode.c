
/**
 * `encode.c' - b64
 *
 * copyright (c) 2014 joseph werle
 */

#include <stdint.h>
#include <stdlib.h>
#include "b64.h"

#ifdef b64_USE_CUSTOM_MALLOC
extern void* b64_malloc(size_t);
#endif

#ifdef b64_USE_CUSTOM_REALLOC
extern void* b64_realloc(void*, size_t);
#endif

size_t
b64_encoded_size(size_t len) {
  if (len == 0) return 0;
  if (len > (SIZE_MAX - 2) / 4 * 3) return SIZE_MAX;
  return ((len + 2) / 3) * 4;
}

size_t
b64_encode_into(const unsigned char *src, size_t len, char *dst) {
  size_t i = 0;
  size_t out = 0;

  while (i + 3 <= len) {
    uint32_t v = ((uint32_t)src[i] << 16) |
                 ((uint32_t)src[i + 1] << 8) |
                 (uint32_t)src[i + 2];
    dst[out++] = b64_table[(v >> 18) & 0x3F];
    dst[out++] = b64_table[(v >> 12) & 0x3F];
    dst[out++] = b64_table[(v >> 6) & 0x3F];
    dst[out++] = b64_table[v & 0x3F];
    i += 3;
  }

  size_t rem = len - i;
  if (rem == 1) {
    uint32_t v = (uint32_t)src[i];
    dst[out++] = b64_table[(v >> 2) & 0x3F];
    dst[out++] = b64_table[(v & 0x03) << 4];
    dst[out++] = '=';
    dst[out++] = '=';
  } else if (rem == 2) {
    uint32_t v = ((uint32_t)src[i] << 8) | (uint32_t)src[i + 1];
    dst[out++] = b64_table[(v >> 10) & 0x3F];
    dst[out++] = b64_table[(v >> 4) & 0x3F];
    dst[out++] = b64_table[(v & 0x0F) << 2];
    dst[out++] = '=';
  }

  dst[out] = '\0';
  return out;
}

char *
b64_encode (const unsigned char *src, size_t len) {
  size_t out_len = b64_encoded_size(len);
  if (out_len == SIZE_MAX) return NULL;

  char *enc = (char *)b64_malloc(out_len + 1);
  if (!enc) return NULL;

  b64_encode_into(src, len, enc);
  return enc;
}
