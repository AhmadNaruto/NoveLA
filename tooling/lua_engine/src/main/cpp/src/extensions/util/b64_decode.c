
/**
 * `decode.c' - b64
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

/*
 * 256-entry O(1) lookup table for standard + URL-safe Base64:
 *   0..63 : valid sextet
 *  -1     : invalid character
 *  -2     : ASCII whitespace (\t, \n, \v, \f, \r, ' ')
 *  -3     : padding '='
 */
static const int8_t b64_decode_lut[256] = {
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-2,-2,-2,-2,-2,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -2,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,62,-1,62,-1,63,
    52,53,54,55,56,57,58,59,60,61,-1,-1,-1,-3,-1,-1,
    -1, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9,10,11,12,13,14,
    15,16,17,18,19,20,21,22,23,24,25,-1,-1,-1,-1,63,
    -1,26,27,28,29,30,31,32,33,34,35,36,37,38,39,40,
    41,42,43,44,45,46,47,48,49,50,51,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1
};

size_t
b64_decoded_max_size(size_t len) {
  return (len / 4) * 3 + 3;
}

int
b64_decode_into(const char *src, size_t len, unsigned char *dst, size_t *decsize) {
  uint32_t acc = 0;
  int sextet_count = 0;
  int pad_count = 0;
  int saw_pad = 0;
  size_t out = 0;

  for (size_t j = 0; j < len; j++) {
    int8_t v = b64_decode_lut[(unsigned char)src[j]];
    if (v >= 0) {
      if (saw_pad) {
        return -1;
      }
      acc = (acc << 6) | (uint32_t)v;
      sextet_count++;
      if (sextet_count == 4) {
        dst[out++] = (unsigned char)((acc >> 16) & 0xFF);
        dst[out++] = (unsigned char)((acc >> 8) & 0xFF);
        dst[out++] = (unsigned char)(acc & 0xFF);
        acc = 0;
        sextet_count = 0;
      }
    } else if (v == -2) {
      continue;
    } else if (v == -3) {
      saw_pad = 1;
      pad_count++;
      if (pad_count > 2) {
        return -1;
      }
    } else {
      return -1;
    }
  }

  if (sextet_count == 1 || (saw_pad && (sextet_count + pad_count != 4))) {
    return -1;
  }

  if (sextet_count == 2) {
    dst[out++] = (unsigned char)((acc >> 4) & 0xFF);
  } else if (sextet_count == 3) {
    dst[out++] = (unsigned char)((acc >> 10) & 0xFF);
    dst[out++] = (unsigned char)((acc >> 2) & 0xFF);
  }

  dst[out] = '\0';
  if (decsize != NULL) {
    *decsize = out;
  }
  return 0;
}

unsigned char *
b64_decode (const char *src, size_t len) {
  return b64_decode_ex(src, len, NULL);
}

unsigned char *
b64_decode_ex (const char *src, size_t len, size_t *decsize) {
  size_t max_out = b64_decoded_max_size(len);
  unsigned char *dst = (unsigned char *)b64_malloc(max_out + 1);
  if (!dst) {
    return NULL;
  }

  if (b64_decode_into(src, len, dst, decsize) != 0) {
    free(dst);
    return NULL;
  }

  return dst;
}
