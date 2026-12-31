#define lutilib_c
#define LUA_LIB

#include "lprefix.h"
#include <stdlib.h>
#include <string.h>

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#include "b64.h"
#include "aes.h"

static inline int is_ascii_space(unsigned char c) {
    return c == ' ' || (unsigned)(c - '\t') <= 4;
}

static const unsigned char *find_bytes(
    const unsigned char *hay,
    size_t hay_len,
    const unsigned char *needle,
    size_t needle_len
) {
    if (needle_len == 0) return hay;
    if (hay_len < needle_len) return NULL;
    if (needle_len == 1) {
        return (const unsigned char *)memchr(hay, needle[0], hay_len);
    }

    const unsigned char first = needle[0];
    const unsigned char *p = hay;
    const unsigned char *last = hay + (hay_len - needle_len);
    while (p <= last) {
        const unsigned char *hit = (const unsigned char *)memchr(p, first, (size_t)(last - p + 1));
        if (!hit) return NULL;
        if (memcmp(hit, needle, needle_len) == 0) {
            return hit;
        }
        p = hit + 1;
    }
    return NULL;
}

static int l_base64_encode(lua_State *L) {
    size_t len = 0;
    const char *str = luaL_checklstring(L, 1, &len);
    size_t out_len = b64_encoded_size(len);
    if (out_len == SIZE_MAX) {
        lua_pushnil(L);
        return 1;
    }
    luaL_Buffer b;
    char *dst = luaL_buffinitsize(L, &b, out_len + 1);
    size_t written = b64_encode_into((const unsigned char *)str, len, dst);
    luaL_pushresultsize(&b, written);
    return 1;
}

static int l_base64_decode_raw(lua_State *L, int strict_type) {
    if (strict_type && lua_type(L, 1) != LUA_TSTRING) {
        return luaL_argerror(L, 1, "expected string");
    }
    size_t len = 0;
    const char *str = luaL_checklstring(L, 1, &len);
    size_t max_out = b64_decoded_max_size(len);
    luaL_Buffer b;
    unsigned char *dst = (unsigned char *)luaL_buffinitsize(L, &b, max_out + 1);
    size_t out_len = 0;
    if (b64_decode_into(str, len, dst, &out_len) != 0) {
        lua_pushnil(L);
        return 1;
    }
    luaL_pushresultsize(&b, out_len);
    return 1;
}

static int l_base64_decode(lua_State *L) {
    return l_base64_decode_raw(L, 0);
}

static int l_base64_decode_bytes(lua_State *L) {
    return l_base64_decode_raw(L, 1);
}

static inline int is_url_unreserved(unsigned char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
           (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~';
}

static int l_url_encode(lua_State *L) {
    size_t len = 0;
    const char *str = luaL_checklstring(L, 1, &len);
    // Ignore optional charset argument 2 for standard RFC 3986 / x-www-form-urlencoded
    luaL_Buffer b;
    luaL_buffinit(L, &b);

    static const char hex[] = "0123456789ABCDEF";
    size_t i = 0;

    while (i < len) {
        size_t start = i;
        while (i < len && is_url_unreserved((unsigned char)str[i])) {
            i++;
        }
        if (i > start) {
            luaL_addlstring(&b, str + start, i - start);
        }
        if (i < len) {
            unsigned char c = (unsigned char)str[i++];
            if (c == ' ') {
                luaL_addchar(&b, '+');
            } else {
                char enc[3] = { '%', hex[(c >> 4) & 0x0F], hex[c & 0x0F] };
                luaL_addlstring(&b, enc, 3);
            }
        }
    }

    luaL_pushresult(&b);
    return 1;
}

static int l_aes_decrypt(lua_State *L) {
    size_t cipher_b64_len = 0, key_len = 0, iv_len = 0;
    const char *cipher_b64 = luaL_checklstring(L, 1, &cipher_b64_len);
    const char *key = luaL_checklstring(L, 2, &key_len);
    const char *iv = luaL_checklstring(L, 3, &iv_len);

    if (key_len != 16 || iv_len != 16) {
        lua_pushnil(L);
        return 1;
    }

    size_t raw_len = 0;
    unsigned char *raw_buf = b64_decode_ex(cipher_b64, cipher_b64_len, &raw_len);
    if (raw_buf == NULL || raw_len == 0 || (raw_len % 16) != 0) {
        if (raw_buf) free(raw_buf);
        lua_pushnil(L);
        lua_pushliteral(L, "aes_decrypt: Invalid Base64 ciphertext or length not multiple of 16");
        return 2;
    }

    struct AES_ctx ctx;
    AES_init_ctx_iv(&ctx, (const uint8_t *)key, (const uint8_t *)iv);
    AES_CBC_decrypt_buffer(&ctx, raw_buf, raw_len);

    // PKCS#7 / PKCS#5 Unpadding
    uint8_t pad = raw_buf[raw_len - 1];
    size_t plain_len = raw_len;
    if (pad >= 1 && pad <= 16) {
        int valid_pad = 1;
        for (size_t i = raw_len - pad; i < raw_len; i++) {
            if (raw_buf[i] != pad) {
                valid_pad = 0;
                break;
            }
        }
        if (valid_pad) {
            plain_len = raw_len - pad;
        }
    }

    lua_pushlstring(L, (const char *)raw_buf, plain_len);
    free(raw_buf);
    return 1;
}

static int l_string_trim(lua_State *L) {
    size_t len = 0;
    const char *str = luaL_checklstring(L, 1, &len);
    size_t start = 0;
    while (start < len && is_ascii_space((unsigned char)str[start])) start++;
    size_t end = len;
    while (end > start && is_ascii_space((unsigned char)str[end - 1])) end--;
    lua_pushlstring(L, str + start, end - start);
    return 1;
}

static int l_string_normalize(lua_State *L) {
    size_t len = 0;
    const char *str = luaL_checklstring(L, 1, &len);
    luaL_Buffer b;
    luaL_buffinit(L, &b);

    size_t start = 0;
    while (start < len && is_ascii_space((unsigned char)str[start])) start++;
    size_t end = len;
    while (end > start && is_ascii_space((unsigned char)str[end - 1])) end--;

    size_t i = start;
    while (i < end) {
        size_t chunk_start = i;
        while (i < end && !is_ascii_space((unsigned char)str[i])) {
            i++;
        }
        if (i > chunk_start) {
            luaL_addlstring(&b, str + chunk_start, i - chunk_start);
        }
        if (i < end) {
            while (i < end && is_ascii_space((unsigned char)str[i])) {
                i++;
            }
            if (i < end) {
                luaL_addchar(&b, ' ');
            }
        }
    }
    luaL_pushresult(&b);
    return 1;
}

static int l_string_starts_with(lua_State *L) {
    size_t slen = 0, plen = 0;
    const char *s = luaL_checklstring(L, 1, &slen);
    const char *p = luaL_checklstring(L, 2, &plen);
    if (plen > slen) {
        lua_pushboolean(L, 0);
    } else {
        lua_pushboolean(L, memcmp(s, p, plen) == 0);
    }
    return 1;
}

static int l_string_ends_with(lua_State *L) {
    size_t slen = 0, elen = 0;
    const char *s = luaL_checklstring(L, 1, &slen);
    const char *e = luaL_checklstring(L, 2, &elen);
    if (elen > slen) {
        lua_pushboolean(L, 0);
    } else {
        lua_pushboolean(L, memcmp(s + (slen - elen), e, elen) == 0);
    }
    return 1;
}

static int l_string_split(lua_State *L) {
    size_t slen = 0, seplen = 0;
    const char *s = luaL_checklstring(L, 1, &slen);
    const char *sep = luaL_optlstring(L, 2, " ", &seplen);

    lua_createtable(L, 8, 0);
    int idx = 1;

    if (seplen == 0) {
        for (size_t i = 0; i < slen; i++) {
            lua_pushlstring(L, s + i, 1);
            lua_rawseti(L, -2, idx++);
        }
        return 1;
    }

    const unsigned char *curr = (const unsigned char *)s;
    const unsigned char *end = (const unsigned char *)s + slen;
    const unsigned char *sep_bytes = (const unsigned char *)sep;

    while (curr < end) {
        const unsigned char *next = find_bytes(curr, (size_t)(end - curr), sep_bytes, seplen);
        if (next == NULL) {
            lua_pushlstring(L, (const char *)curr, (size_t)(end - curr));
            lua_rawseti(L, -2, idx++);
            break;
        }
        lua_pushlstring(L, (const char *)curr, (size_t)(next - curr));
        lua_rawseti(L, -2, idx++);
        curr = next + seplen;
        if (curr == end) {
            lua_pushliteral(L, "");
            lua_rawseti(L, -2, idx++);
            break;
        }
    }
    return 1;
}

static void append_utf8_codepoint(luaL_Buffer *b, unsigned int cp) {
    if (cp <= 0x7F) {
        luaL_addchar(b, (char)cp);
    } else if (cp <= 0x7FF) {
        char buf[2] = {
            (char)(0xC0 | ((cp >> 6) & 0x1F)),
            (char)(0x80 | (cp & 0x3F))
        };
        luaL_addlstring(b, buf, 2);
    } else if (cp <= 0xFFFF) {
        char buf[3] = {
            (char)(0xE0 | ((cp >> 12) & 0x0F)),
            (char)(0x80 | ((cp >> 6) & 0x3F)),
            (char)(0x80 | (cp & 0x3F))
        };
        luaL_addlstring(b, buf, 3);
    } else if (cp <= 0x10FFFF) {
        char buf[4] = {
            (char)(0xF0 | ((cp >> 18) & 0x07)),
            (char)(0x80 | ((cp >> 12) & 0x3F)),
            (char)(0x80 | ((cp >> 6) & 0x3F)),
            (char)(0x80 | (cp & 0x3F))
        };
        luaL_addlstring(b, buf, 4);
    }
}

static int l_unescape_unicode(lua_State *L) {
    size_t len = 0;
    const char *str = luaL_checklstring(L, 1, &len);
    luaL_Buffer b;
    luaL_buffinit(L, &b);

    size_t i = 0;
    while (i < len) {
        const char *slash = (const char *)memchr(str + i, '\\', len - i);
        if (!slash) {
            luaL_addlstring(&b, str + i, len - i);
            break;
        }
        size_t slash_idx = (size_t)(slash - str);
        if (slash_idx > i) {
            luaL_addlstring(&b, str + i, slash_idx - i);
        }
        i = slash_idx;

        if (i + 5 < len && (str[i + 1] == 'u' || str[i + 1] == 'U')) {
            unsigned int cp = 0;
            int valid = 1;
            for (int k = 2; k < 6; k++) {
                char c = str[i + k];
                cp <<= 4;
                if (c >= '0' && c <= '9') cp |= (unsigned int)(c - '0');
                else if (c >= 'a' && c <= 'f') cp |= (unsigned int)(c - 'a' + 10);
                else if (c >= 'A' && c <= 'F') cp |= (unsigned int)(c - 'A' + 10);
                else { valid = 0; break; }
            }
            if (valid) {
                if (cp >= 0xD800 && cp <= 0xDBFF && i + 11 < len &&
                    str[i + 6] == '\\' && (str[i + 7] == 'u' || str[i + 7] == 'U')) {
                    unsigned int lo = 0;
                    int lo_valid = 1;
                    for (int k = 8; k < 12; k++) {
                        char c = str[i + k];
                        lo <<= 4;
                        if (c >= '0' && c <= '9') lo |= (unsigned int)(c - '0');
                        else if (c >= 'a' && c <= 'f') lo |= (unsigned int)(c - 'a' + 10);
                        else if (c >= 'A' && c <= 'F') lo |= (unsigned int)(c - 'A' + 10);
                        else { lo_valid = 0; break; }
                    }
                    if (lo_valid && lo >= 0xDC00 && lo <= 0xDFFF) {
                        unsigned int full_cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                        append_utf8_codepoint(&b, full_cp);
                        i += 12;
                        continue;
                    }
                }
                append_utf8_codepoint(&b, cp);
                i += 6;
                continue;
            }
        }
        luaL_addchar(&b, str[i]);
        i++;
    }

    luaL_pushresult(&b);
    return 1;
}

static const struct luaL_Reg utillib[] = {
    {"base64_encode", l_base64_encode},
    {"base64_decode", l_base64_decode},
    {"base64_decode_bytes", l_base64_decode_bytes},
    {"url_encode", l_url_encode},
    {"url_encode_charset", l_url_encode},
    {"aes_decrypt", l_aes_decrypt},
    {"string_trim", l_string_trim},
    {"string_clean", l_string_normalize},
    {"string_normalize", l_string_normalize},
    {"string_starts_with", l_string_starts_with},
    {"string_ends_with", l_string_ends_with},
    {"string_split", l_string_split},
    {"unescape_unicode", l_unescape_unicode},
    {NULL, NULL}
};

LUAMOD_API int luaopen_util(lua_State *L) {
    luaL_newlib(L, utillib);
    return 1;
}
