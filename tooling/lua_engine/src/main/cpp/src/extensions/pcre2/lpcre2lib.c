#define lpcre2lib_c
#define LUA_LIB

#include "lprefix.h"
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>

#define PCRE2_CODE_UNIT_WIDTH 8
#include "pcre2.h"

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#define REGEX_CACHE_SIZE 128
#define PCRE2_EXEC_CTX_MT  "pcre2.exec_ctx"
#define PCRE2_EXEC_CTX_REG "__novela_pcre2_exec_ctx"

typedef struct regex_cache_entry {
    uint64_t hash;
    uint64_t last_used;
    char *pattern;
    size_t pat_len;
    pcre2_code *code;
    int refcount;
} regex_cache_entry_t;

typedef struct {
    pcre2_match_context *mcontext;
    pcre2_match_data *match_data;
    uint32_t ovec_cap;
} LuaPcre2ExecCtx;

static regex_cache_entry_t *s_regex_cache[REGEX_CACHE_SIZE] = {NULL};
static uint64_t s_lru_clock = 0;
static pthread_mutex_t s_cache_mutex = PTHREAD_MUTEX_INITIALIZER;

static uint64_t fnv1a_hash(const char *data, size_t len) {
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < len; i++) {
        h ^= (unsigned char)data[i];
        h *= 1099511628211ULL;
    }
    return h;
}

static void free_cache_entry(regex_cache_entry_t *entry) {
    if (!entry) return;
    if (entry->code) pcre2_code_free(entry->code);
    if (entry->pattern) free(entry->pattern);
    free(entry);
}

static regex_cache_entry_t *acquire_cached_regex(const char *pat, size_t pat_len) {
    if (!pat || pat_len == 0) return NULL;
    uint64_t h = fnv1a_hash(pat, pat_len);

    pthread_mutex_lock(&s_cache_mutex);
    for (int i = 0; i < REGEX_CACHE_SIZE; i++) {
        regex_cache_entry_t *e = s_regex_cache[i];
        if (e && e->hash == h && e->pat_len == pat_len &&
            memcmp(e->pattern, pat, pat_len) == 0) {
            e->last_used = ++s_lru_clock;
            e->refcount++;
            pthread_mutex_unlock(&s_cache_mutex);
            return e;
        }
    }
    pthread_mutex_unlock(&s_cache_mutex);

    /* Compile outside the global cache mutex so other VMs are never blocked */
    int errornumber = 0;
    PCRE2_SIZE erroroffset = 0;
    pcre2_code *re = pcre2_compile(
        (PCRE2_SPTR)pat,
        pat_len,
        PCRE2_UTF | PCRE2_UCP,
        &errornumber,
        &erroroffset,
        NULL
    );
    if (!re) {
        return NULL;
    }

    regex_cache_entry_t *new_entry = (regex_cache_entry_t *)malloc(sizeof(regex_cache_entry_t));
    if (!new_entry) {
        pcre2_code_free(re);
        return NULL;
    }
    new_entry->pattern = (char *)malloc(pat_len + 1);
    if (!new_entry->pattern) {
        free(new_entry);
        pcre2_code_free(re);
        return NULL;
    }
    memcpy(new_entry->pattern, pat, pat_len);
    new_entry->pattern[pat_len] = '\0';
    new_entry->pat_len = pat_len;
    new_entry->hash = h;
    new_entry->code = re;
    new_entry->refcount = 2; /* 1 for cache slot, 1 for caller */

    pthread_mutex_lock(&s_cache_mutex);
    int target_slot = -1;
    uint64_t oldest_tick = UINT64_MAX;
    for (int i = 0; i < REGEX_CACHE_SIZE; i++) {
        regex_cache_entry_t *e = s_regex_cache[i];
        if (e && e->hash == h && e->pat_len == pat_len &&
            memcmp(e->pattern, pat, pat_len) == 0) {
            /* Another thread compiled and inserted the same pattern concurrently */
            e->last_used = ++s_lru_clock;
            e->refcount++;
            pthread_mutex_unlock(&s_cache_mutex);
            free_cache_entry(new_entry);
            return e;
        }
        if (e == NULL) {
            if (target_slot == -1) target_slot = i;
        } else if (target_slot == -1 || s_regex_cache[target_slot] != NULL) {
            if (e->last_used < oldest_tick) {
                oldest_tick = e->last_used;
                target_slot = i;
            }
        }
    }

    new_entry->last_used = ++s_lru_clock;
    regex_cache_entry_t *old_entry = s_regex_cache[target_slot];
    s_regex_cache[target_slot] = new_entry;

    if (old_entry) {
        old_entry->refcount--;
        if (old_entry->refcount <= 0) {
            free_cache_entry(old_entry);
        }
    }

    pthread_mutex_unlock(&s_cache_mutex);
    return new_entry;
}

static void release_cached_regex(regex_cache_entry_t *entry) {
    if (!entry) return;
    pthread_mutex_lock(&s_cache_mutex);
    entry->refcount--;
    if (entry->refcount <= 0) {
        free_cache_entry(entry);
    }
    pthread_mutex_unlock(&s_cache_mutex);
}

#define PCRE2_SAFE_MATCH_LIMIT 100000u
#define PCRE2_SAFE_DEPTH_LIMIT 1000u

static int pcre2_exec_ctx_gc(lua_State *L) {
    LuaPcre2ExecCtx *ctx = (LuaPcre2ExecCtx *)lua_touserdata(L, 1);
    if (ctx != NULL) {
        if (ctx->match_data != NULL) {
            pcre2_match_data_free(ctx->match_data);
            ctx->match_data = NULL;
        }
        if (ctx->mcontext != NULL) {
            pcre2_match_context_free(ctx->mcontext);
            ctx->mcontext = NULL;
        }
    }
    return 0;
}

static int acquire_exec_resources(
    lua_State *L,
    pcre2_code *re,
    pcre2_match_data **out_md,
    pcre2_match_context **out_mc
) {
    uint32_t capture_count = 0;
    pcre2_pattern_info(re, PCRE2_INFO_CAPTURECOUNT, &capture_count);
    uint32_t needed_ovec = capture_count + 1;
    if (needed_ovec < 16) needed_ovec = 16;

    lua_getfield(L, LUA_REGISTRYINDEX, PCRE2_EXEC_CTX_REG);
    LuaPcre2ExecCtx *ctx = (LuaPcre2ExecCtx *)luaL_testudata(L, -1, PCRE2_EXEC_CTX_MT);
    if (ctx == NULL) {
        lua_pop(L, 1);
        ctx = (LuaPcre2ExecCtx *)lua_newuserdata(L, sizeof(LuaPcre2ExecCtx));
        ctx->mcontext = pcre2_match_context_create(NULL);
        if (ctx->mcontext != NULL) {
            pcre2_set_match_limit(ctx->mcontext, PCRE2_SAFE_MATCH_LIMIT);
            pcre2_set_depth_limit(ctx->mcontext, PCRE2_SAFE_DEPTH_LIMIT);
        }
        ctx->match_data = pcre2_match_data_create(needed_ovec, NULL);
        ctx->ovec_cap = ctx->match_data ? needed_ovec : 0;

        if (luaL_newmetatable(L, PCRE2_EXEC_CTX_MT)) {
            lua_pushcfunction(L, pcre2_exec_ctx_gc);
            lua_setfield(L, -2, "__gc");
        }
        lua_setmetatable(L, -2);
        lua_setfield(L, LUA_REGISTRYINDEX, PCRE2_EXEC_CTX_REG);
    } else {
        lua_pop(L, 1);
    }

    if (ctx->match_data == NULL || ctx->ovec_cap < needed_ovec) {
        pcre2_match_data *new_md = pcre2_match_data_create(needed_ovec, NULL);
        if (new_md == NULL) {
            return 0;
        }
        if (ctx->match_data != NULL) {
            pcre2_match_data_free(ctx->match_data);
        }
        ctx->match_data = new_md;
        ctx->ovec_cap = needed_ovec;
    }

    *out_md = ctx->match_data;
    *out_mc = ctx->mcontext;
    return 1;
}

static inline PCRE2_SIZE advance_utf8_offset(const char *text, PCRE2_SIZE text_len, PCRE2_SIZE offset) {
    offset++;
    while (offset < text_len && (((unsigned char)text[offset] & 0xC0) == 0x80)) {
        offset++;
    }
    return offset;
}

/*
 * regex_match(text, pattern) -> table of matched substrings
 * Compatible with NoveLA & Shosetsu Regex(pattern).findAll(text).
 */
static int l_regex_match(lua_State *L) {
    size_t text_len = 0, pat_len = 0;
    const char *text = luaL_checklstring(L, 1, &text_len);
    const char *pat = luaL_checklstring(L, 2, &pat_len);

    if (!text || !pat || pat_len == 0) {
        lua_newtable(L);
        return 1;
    }

    regex_cache_entry_t *entry = acquire_cached_regex(pat, pat_len);
    if (!entry) {
        lua_newtable(L);
        return 1; /* Return empty table on invalid regex */
    }
    pcre2_code *re = entry->code;

    pcre2_match_data *match_data = NULL;
    pcre2_match_context *mcontext = NULL;
    if (!acquire_exec_resources(L, re, &match_data, &mcontext)) {
        release_cached_regex(entry);
        lua_newtable(L);
        return 1;
    }

    lua_createtable(L, 8, 0);
    PCRE2_SIZE offset = 0;
    int count = 0;
    uint32_t match_opts = 0;

    while (offset <= text_len) {
        int rc = pcre2_match(re, (PCRE2_SPTR)text, text_len, offset, match_opts, match_data, mcontext);
        if (rc < 0) {
            break;
        }
        /* First match at offset 0 already validated UTF-8 across the full subject */
        match_opts = PCRE2_NO_UTF_CHECK;

        PCRE2_SIZE *ovector = pcre2_get_ovector_pointer(match_data);
        PCRE2_SIZE start = ovector[0];
        PCRE2_SIZE end = ovector[1];

        if (start != PCRE2_UNSET && end != PCRE2_UNSET && end >= start) {
            count++;
            lua_pushlstring(L, text + start, end - start);
            lua_rawseti(L, -2, count);
        }

        if (end > offset) {
            offset = end;
        } else {
            offset = advance_utf8_offset(text, text_len, offset);
        }
    }

    release_cached_regex(entry);
    return 1;
}

/*
 * regex_replace(text, pattern, replacement) -> replaced string
 * Compatible with NoveLA & Shosetsu text.replace(Regex(pattern), replacement).
 */
static int l_regex_replace(lua_State *L) {
    size_t text_len = 0, pat_len = 0, repl_len = 0;
    const char *text = luaL_checklstring(L, 1, &text_len);
    const char *pat = luaL_checklstring(L, 2, &pat_len);
    const char *repl = luaL_checklstring(L, 3, &repl_len);

    if (!text || !pat || pat_len == 0) {
        lua_pushvalue(L, 1);
        return 1;
    }

    regex_cache_entry_t *entry = acquire_cached_regex(pat, pat_len);
    if (!entry) {
        /* On invalid regex pattern, safely return original string unchanged */
        lua_pushvalue(L, 1);
        return 1;
    }
    pcre2_code *re = entry->code;

    pcre2_match_data *match_data = NULL;
    pcre2_match_context *mcontext = NULL;
    if (!acquire_exec_resources(L, re, &match_data, &mcontext)) {
        release_cached_regex(entry);
        lua_pushvalue(L, 1);
        return 1;
    }

    char stack_buf[4096];
    size_t out_cap = text_len + repl_len + 256;
    char *out_buf = (out_cap <= sizeof(stack_buf)) ? stack_buf : (char *)malloc(out_cap);
    if (!out_buf) {
        release_cached_regex(entry);
        lua_pushvalue(L, 1);
        return 1;
    }

    PCRE2_SIZE out_len = (out_buf == stack_buf) ? sizeof(stack_buf) : out_cap;
    uint32_t sub_options = PCRE2_SUBSTITUTE_GLOBAL | PCRE2_SUBSTITUTE_EXTENDED |
                           PCRE2_SUBSTITUTE_UNSET_EMPTY | PCRE2_SUBSTITUTE_OVERFLOW_LENGTH;
    int rc = pcre2_substitute(
        re,
        (PCRE2_SPTR)text,
        text_len,
        0,
        sub_options,
        match_data,
        mcontext,
        (PCRE2_SPTR)repl,
        repl_len,
        (PCRE2_UCHAR *)out_buf,
        &out_len
    );

    if (rc == PCRE2_ERROR_NOMEMORY) {
        if (out_buf != stack_buf) free(out_buf);
        out_cap = out_len;
        out_buf = (char *)malloc(out_cap);
        if (out_buf) {
            out_len = out_cap;
            rc = pcre2_substitute(
                re,
                (PCRE2_SPTR)text,
                text_len,
                0,
                sub_options,
                match_data,
                mcontext,
                (PCRE2_SPTR)repl,
                repl_len,
                (PCRE2_UCHAR *)out_buf,
                &out_len
            );
        }
    }

    if (rc >= 0 && out_buf) {
        lua_pushlstring(L, out_buf, out_len);
    } else {
        /* On replacement error, safely return original string */
        lua_pushvalue(L, 1);
    }

    if (out_buf && out_buf != stack_buf) free(out_buf);
    release_cached_regex(entry);
    return 1;
}

/*
 * regex.test(text, pattern) -> boolean
 */
static int l_regex_test(lua_State *L) {
    size_t text_len = 0, pat_len = 0;
    const char *text = luaL_checklstring(L, 1, &text_len);
    const char *pat = luaL_checklstring(L, 2, &pat_len);

    if (!text || !pat || pat_len == 0) {
        lua_pushboolean(L, 0);
        return 1;
    }

    regex_cache_entry_t *entry = acquire_cached_regex(pat, pat_len);
    if (!entry) {
        lua_pushboolean(L, 0);
        return 1;
    }
    pcre2_code *re = entry->code;

    pcre2_match_data *match_data = NULL;
    pcre2_match_context *mcontext = NULL;
    if (!acquire_exec_resources(L, re, &match_data, &mcontext)) {
        release_cached_regex(entry);
        lua_pushboolean(L, 0);
        return 1;
    }

    int rc = pcre2_match(re, (PCRE2_SPTR)text, text_len, 0, 0, match_data, mcontext);
    release_cached_regex(entry);

    lua_pushboolean(L, rc >= 0);
    return 1;
}

/*
 * regex.find(text, pattern, [init]) -> start, end (1-based) or nil
 */
static int l_regex_find(lua_State *L) {
    size_t text_len = 0, pat_len = 0;
    const char *text = luaL_checklstring(L, 1, &text_len);
    const char *pat = luaL_checklstring(L, 2, &pat_len);
    lua_Integer init = luaL_optinteger(L, 3, 1);

    if (!text || !pat || pat_len == 0) {
        lua_pushnil(L);
        return 1;
    }

    if (init < 1) init = 1;
    if ((size_t)init > text_len + 1) {
        lua_pushnil(L);
        return 1;
    }

    regex_cache_entry_t *entry = acquire_cached_regex(pat, pat_len);
    if (!entry) {
        lua_pushnil(L);
        return 1;
    }
    pcre2_code *re = entry->code;

    pcre2_match_data *match_data = NULL;
    pcre2_match_context *mcontext = NULL;
    if (!acquire_exec_resources(L, re, &match_data, &mcontext)) {
        release_cached_regex(entry);
        lua_pushnil(L);
        return 1;
    }

    PCRE2_SIZE start_offset = (PCRE2_SIZE)(init - 1);
    int rc = pcre2_match(re, (PCRE2_SPTR)text, text_len, start_offset, 0, match_data, mcontext);
    if (rc >= 0) {
        PCRE2_SIZE *ovector = pcre2_get_ovector_pointer(match_data);
        lua_pushinteger(L, (lua_Integer)(ovector[0] + 1));
        lua_pushinteger(L, (lua_Integer)ovector[1]);
        release_cached_regex(entry);
        return 2;
    }

    release_cached_regex(entry);
    lua_pushnil(L);
    return 1;
}

/*
 * regex.split(text, pattern, [limit]) -> table of string parts
 */
static int l_regex_split(lua_State *L) {
    size_t text_len = 0, pat_len = 0;
    const char *text = luaL_checklstring(L, 1, &text_len);
    const char *pat = luaL_checklstring(L, 2, &pat_len);
    lua_Integer limit = luaL_optinteger(L, 3, 0);

    if (!text || text_len == 0) {
        lua_createtable(L, 1, 0);
        lua_pushliteral(L, "");
        lua_rawseti(L, -2, 1);
        return 1;
    }
    if (!pat || pat_len == 0) {
        lua_createtable(L, 1, 0);
        lua_pushlstring(L, text, text_len);
        lua_rawseti(L, -2, 1);
        return 1;
    }

    regex_cache_entry_t *entry = acquire_cached_regex(pat, pat_len);
    if (!entry) {
        lua_createtable(L, 1, 0);
        lua_pushlstring(L, text, text_len);
        lua_rawseti(L, -2, 1);
        return 1;
    }
    pcre2_code *re = entry->code;

    pcre2_match_data *match_data = NULL;
    pcre2_match_context *mcontext = NULL;
    if (!acquire_exec_resources(L, re, &match_data, &mcontext)) {
        release_cached_regex(entry);
        lua_createtable(L, 1, 0);
        lua_pushlstring(L, text, text_len);
        lua_rawseti(L, -2, 1);
        return 1;
    }

    lua_createtable(L, 8, 0);
    PCRE2_SIZE offset = 0;
    PCRE2_SIZE last_offset = 0;
    int part_idx = 1;
    uint32_t match_opts = 0;

    while (offset <= text_len && (limit <= 0 || part_idx < limit)) {
        int rc = pcre2_match(re, (PCRE2_SPTR)text, text_len, offset, match_opts, match_data, mcontext);
        if (rc < 0) {
            break;
        }
        match_opts = PCRE2_NO_UTF_CHECK;

        PCRE2_SIZE *ovector = pcre2_get_ovector_pointer(match_data);
        PCRE2_SIZE start = ovector[0];
        PCRE2_SIZE end = ovector[1];

        if (start != PCRE2_UNSET && end != PCRE2_UNSET) {
            lua_pushlstring(L, text + last_offset, start - last_offset);
            lua_rawseti(L, -2, part_idx++);
            last_offset = end;
        }

        if (end > offset) {
            offset = end;
        } else {
            offset = advance_utf8_offset(text, text_len, offset);
        }
    }

    /* Append remainder */
    lua_pushlstring(L, text + last_offset, text_len - last_offset);
    lua_rawseti(L, -2, part_idx);

    release_cached_regex(entry);
    return 1;
}

static const struct luaL_Reg regexlib[] = {
    {"match", l_regex_match},
    {"replace", l_regex_replace},
    {"test", l_regex_test},
    {"find", l_regex_find},
    {"find_all", l_regex_match},
    {"split", l_regex_split},
    {NULL, NULL}
};

LUAMOD_API int luaopen_regex(lua_State *L) {
    luaL_newlib(L, regexlib);

    /* Export regex_match and regex_replace globally for NoveLA / Shosetsu scripts */
    lua_pushcfunction(L, l_regex_match);
    lua_setglobal(L, "regex_match");

    lua_pushcfunction(L, l_regex_replace);
    lua_setglobal(L, "regex_replace");

    return 1;
}
