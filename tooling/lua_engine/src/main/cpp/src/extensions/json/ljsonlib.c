#define ljsonlib_c
#define LUA_LIB

#include "lprefix.h"
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"
#include "cJSON.h"

#define MAX_JSON_DEPTH 128
#define JSON_STACK_BUF_SIZE 4096
#define JSON_STACK_OBJ_CAP 32

typedef struct {
    const void *ancestors[MAX_JSON_DEPTH];
    int strict;
    int pretty;
    const char *err;
} JsonEncodeCtx;

typedef struct {
    char *data;
    size_t len;
    size_t cap;
    int on_heap;
    char inline_buf[JSON_STACK_BUF_SIZE];
} JsonStrBuf;

typedef struct {
    const char *key;
    size_t klen;
    int ktype;
    int is_int;
    lua_Integer ikey;
    lua_Number dkey;
    int bkey;
    char numbuf[48];
} JsonObjEntry;

static void json_buf_init(JsonStrBuf *sb) {
    sb->data = sb->inline_buf;
    sb->len = 0;
    sb->cap = sizeof(sb->inline_buf);
    sb->on_heap = 0;
}

static void json_buf_free(JsonStrBuf *sb) {
    if (sb->on_heap && sb->data != NULL) {
        free(sb->data);
        sb->data = NULL;
    }
}

static int json_buf_reserve(JsonStrBuf *sb, size_t extra) {
    if (extra > SIZE_MAX - sb->len - 1) {
        return 0;
    }
    size_t needed = sb->len + extra + 1;
    if (needed <= sb->cap) {
        return 1;
    }
    size_t new_cap = sb->cap * 2;
    while (new_cap < needed) {
        if (new_cap > SIZE_MAX / 2) {
            new_cap = needed;
            break;
        }
        new_cap *= 2;
    }
    if (sb->on_heap) {
        char *grown = (char *)realloc(sb->data, new_cap);
        if (!grown) return 0;
        sb->data = grown;
    } else {
        char *heap = (char *)malloc(new_cap);
        if (!heap) return 0;
        if (sb->len > 0) {
            memcpy(heap, sb->inline_buf, sb->len);
        }
        sb->data = heap;
        sb->on_heap = 1;
    }
    sb->cap = new_cap;
    return 1;
}

static inline int json_buf_append(JsonStrBuf *sb, const char *s, size_t n) {
    if (n == 0) return 1;
    if (sb->len + n + 1 > sb->cap) {
        if (!json_buf_reserve(sb, n)) return 0;
    }
    memcpy(sb->data + sb->len, s, n);
    sb->len += n;
    return 1;
}

static inline int json_buf_putc(JsonStrBuf *sb, char c) {
    if (sb->len + 2 > sb->cap) {
        if (!json_buf_reserve(sb, 1)) return 0;
    }
    sb->data[sb->len++] = c;
    return 1;
}

static int json_buf_indent(JsonStrBuf *sb, int depth) {
    if (depth <= 0) return 1;
    if (!json_buf_reserve(sb, (size_t)depth)) return 0;
    memset(sb->data + sb->len, '\t', (size_t)depth);
    sb->len += (size_t)depth;
    return 1;
}

static void *json_ext_free(void *ud, void *ptr, size_t osize, size_t nsize) {
    (void)ud;
    (void)osize;
    if (nsize == 0) {
        free(ptr);
        return NULL;
    }
    return realloc(ptr, nsize);
}

static inline const char *entry_key_ptr(const JsonObjEntry *e) {
    return (e->ktype == LUA_TSTRING || e->ktype == LUA_TBOOLEAN) ? e->key : e->numbuf;
}

static int cmp_json_obj_entry(const void *a, const void *b) {
    const JsonObjEntry *ea = (const JsonObjEntry *)a;
    const JsonObjEntry *eb = (const JsonObjEntry *)b;
    const char *ka = entry_key_ptr(ea);
    const char *kb = entry_key_ptr(eb);
    size_t min_len = ea->klen < eb->klen ? ea->klen : eb->klen;
    int cmp = (min_len > 0) ? memcmp(ka, kb, min_len) : 0;
    if (cmp != 0) return cmp;
    if (ea->klen < eb->klen) return -1;
    if (ea->klen > eb->klen) return 1;
    return 0;
}

static void cjson_to_lua(lua_State *L, const cJSON *item) {
    if (item == NULL || cJSON_IsNull(item) || cJSON_IsInvalid(item)) {
        lua_pushnil(L);
    } else if (cJSON_IsBool(item)) {
        lua_pushboolean(L, cJSON_IsTrue(item));
    } else if (cJSON_IsNumber(item)) {
        double d = item->valuedouble;
        if ((double)(lua_Integer)d == d) {
            lua_pushinteger(L, (lua_Integer)d);
        } else {
            lua_pushnumber(L, (lua_Number)d);
        }
    } else if (cJSON_IsString(item)) {
        const char *s = item->valuestring ? item->valuestring : "";
        lua_pushlstring(L, s, strlen(s));
    } else if (cJSON_IsArray(item)) {
        if (!lua_checkstack(L, 4)) {
            lua_pushnil(L);
            return;
        }
        int count = cJSON_GetArraySize((cJSON *)item);
        lua_createtable(L, count, 0);
        int idx = 1;
        const cJSON *child = NULL;
        cJSON_ArrayForEach(child, item) {
            cjson_to_lua(L, child);
            lua_rawseti(L, -2, idx++);
        }
    } else if (cJSON_IsObject(item)) {
        if (!lua_checkstack(L, 4)) {
            lua_pushnil(L);
            return;
        }
        int count = cJSON_GetArraySize((cJSON *)item);
        lua_createtable(L, 0, count);
        const cJSON *child = NULL;
        cJSON_ArrayForEach(child, item) {
            if (child->string != NULL) {
                lua_pushlstring(L, child->string, strlen(child->string));
                cjson_to_lua(L, child);
                lua_rawset(L, -3);
            }
        }
    } else {
        lua_pushnil(L);
    }
}

static int is_lua_array(lua_State *L, int index, lua_Integer *out_len) {
    if (index < 0) index = lua_gettop(L) + index + 1;
    lua_Integer max_k = 0;
    lua_Integer count = 0;

    lua_pushnil(L);
    while (lua_next(L, index) != 0) {
        lua_pop(L, 1); // pop value, keep key
        if (!lua_isinteger(L, -1)) {
            lua_pop(L, 1); // pop key
            return 0;
        }
        lua_Integer k = lua_tointeger(L, -1);
        if (k < 1) {
            lua_pop(L, 1); // pop key
            return 0;
        }
        if (k > max_k) max_k = k;
        count++;
    }

    if (count == 0) {
        *out_len = 0;
        return 1;
    }
    if (count != max_k) {
        return 0; // sparse table with holes -> encode as object
    }
    *out_len = max_k;
    return 1;
}

static int json_write_escaped_string(JsonStrBuf *sb, const char *s, size_t len) {
    static const char hex[] = "0123456789abcdef";
    if (!json_buf_putc(sb, '"')) return 0;

    size_t i = 0;
    while (i < len) {
        size_t chunk_start = i;
        while (i < len) {
            unsigned char c = (unsigned char)s[i];
            if (c < 0x20 || c == '"' || c == '\\') {
                break;
            }
            i++;
        }
        if (i > chunk_start) {
            if (!json_buf_append(sb, s + chunk_start, i - chunk_start)) return 0;
        }
        if (i < len) {
            unsigned char c = (unsigned char)s[i++];
            switch (c) {
                case '"':  if (!json_buf_append(sb, "\\\"", 2)) return 0; break;
                case '\\': if (!json_buf_append(sb, "\\\\", 2)) return 0; break;
                case '\b': if (!json_buf_append(sb, "\\b", 2)) return 0; break;
                case '\f': if (!json_buf_append(sb, "\\f", 2)) return 0; break;
                case '\n': if (!json_buf_append(sb, "\\n", 2)) return 0; break;
                case '\r': if (!json_buf_append(sb, "\\r", 2)) return 0; break;
                case '\t': if (!json_buf_append(sb, "\\t", 2)) return 0; break;
                default: {
                    char esc[6] = { '\\', 'u', '0', '0', hex[(c >> 4) & 0x0F], hex[c & 0x0F] };
                    if (!json_buf_append(sb, esc, 6)) return 0;
                    break;
                }
            }
        }
    }

    return json_buf_putc(sb, '"');
}

static int json_write_value(lua_State *L, int index, int depth, JsonEncodeCtx *ctx, JsonStrBuf *sb);

static int json_write_table(lua_State *L, int index, int depth, JsonEncodeCtx *ctx, JsonStrBuf *sb) {
    const void *ptr = lua_topointer(L, index);
    for (int i = 0; i < depth; i++) {
        if (ctx->ancestors[i] == ptr) {
            ctx->err = "json_encode: cycle detected in table";
            return 0;
        }
    }
    ctx->ancestors[depth] = ptr;

    if (!lua_checkstack(L, 6)) {
        ctx->err = "json_encode: stack overflow";
        return 0;
    }

    lua_Integer len = 0;
    if (is_lua_array(L, index, &len)) {
        if (!json_buf_putc(sb, '[')) {
            ctx->err = "json_encode: out of memory";
            return 0;
        }
        for (lua_Integer i = 1; i <= len; i++) {
            if (i > 1) {
                if (ctx->pretty) {
                    if (!json_buf_append(sb, ", ", 2)) {
                        ctx->err = "json_encode: out of memory";
                        return 0;
                    }
                } else {
                    if (!json_buf_putc(sb, ',')) {
                        ctx->err = "json_encode: out of memory";
                        return 0;
                    }
                }
            }
            lua_rawgeti(L, index, i);
            int ok = json_write_value(L, -1, depth + 1, ctx, sb);
            lua_pop(L, 1);
            if (!ok) return 0;
        }
        if (!json_buf_putc(sb, ']')) {
            ctx->err = "json_encode: out of memory";
            return 0;
        }
        return 1;
    }

    JsonObjEntry stack_entries[JSON_STACK_OBJ_CAP];
    JsonObjEntry *entries = stack_entries;
    size_t cap = JSON_STACK_OBJ_CAP;
    size_t count = 0;
    int heap_entries = 0;

    lua_pushnil(L);
    while (lua_next(L, index) != 0) {
        int ktype = lua_type(L, -2);
        JsonObjEntry entry;
        entry.ktype = ktype;
        entry.is_int = 0;
        entry.key = NULL;
        entry.klen = 0;
        entry.ikey = 0;
        entry.dkey = 0.0;
        entry.bkey = 0;

        if (ktype == LUA_TSTRING) {
            entry.key = lua_tolstring(L, -2, &entry.klen);
        } else if (ktype == LUA_TNUMBER) {
            if (lua_isinteger(L, -2)) {
                entry.is_int = 1;
                entry.ikey = lua_tointeger(L, -2);
                entry.ikey = lua_tointeger(L, -2);
                int n = snprintf(entry.numbuf, sizeof(entry.numbuf), "%lld", (long long)entry.ikey);
                entry.key = entry.numbuf;
                entry.klen = n > 0 ? (size_t)n : 0;
            } else {
                entry.dkey = lua_tonumber(L, -2);
                if (!isfinite((double)entry.dkey)) {
                    lua_pop(L, 1);
                    if (ctx->strict) {
                        lua_pop(L, 1);
                        if (heap_entries) free(entries);
                        ctx->err = "json_encode: non-finite table key not allowed";
                        return 0;
                    }
                    continue;
                }
                int n = snprintf(entry.numbuf, sizeof(entry.numbuf), "%.17g", (double)entry.dkey);
                entry.key = entry.numbuf;
                entry.klen = n > 0 ? (size_t)n : 0;
            }
        } else if (ktype == LUA_TBOOLEAN) {
            entry.bkey = lua_toboolean(L, -2);
            entry.key = entry.bkey ? "true" : "false";
            entry.klen = entry.bkey ? 4 : 5;
        } else {
            lua_pop(L, 1);
            if (ctx->strict) {
                lua_pop(L, 1);
                if (heap_entries) free(entries);
                ctx->err = "json_encode: unsupported table key type";
                return 0;
            }
            continue;
        }

        if (count >= cap) {
            size_t new_cap = cap * 2;
            JsonObjEntry *grown = heap_entries
                ? (JsonObjEntry *)realloc(entries, new_cap * sizeof(JsonObjEntry))
                : (JsonObjEntry *)malloc(new_cap * sizeof(JsonObjEntry));
            if (!grown) {
                lua_pop(L, 2);
                if (heap_entries) free(entries);
                ctx->err = "json_encode: out of memory";
                return 0;
            }
            if (!heap_entries) {
                memcpy(grown, stack_entries, count * sizeof(JsonObjEntry));
                heap_entries = 1;
            }
            entries = grown;
            cap = new_cap;
        }
        entries[count++] = entry;
        lua_pop(L, 1); // pop value, keep key
    }

    if (count > 1) {
        qsort(entries, count, sizeof(JsonObjEntry), cmp_json_obj_entry);
    }

    if (ctx->pretty) {
        if (!json_buf_append(sb, "{\n", 2)) goto oom;
    } else {
        if (!json_buf_putc(sb, '{')) goto oom;
    }

    for (size_t i = 0; i < count; i++) {
        if (ctx->pretty && !json_buf_indent(sb, depth + 1)) goto oom;
        if (!json_write_escaped_string(sb, entry_key_ptr(&entries[i]), entries[i].klen)) goto oom;
        if (ctx->pretty) {
            if (!json_buf_append(sb, ":\t", 2)) goto oom;
        } else {
            if (!json_buf_putc(sb, ':')) goto oom;
        }

        switch (entries[i].ktype) {
            case LUA_TSTRING:
                lua_pushlstring(L, entries[i].key, entries[i].klen);
                break;
            case LUA_TNUMBER:
                if (entries[i].is_int) {
                    lua_pushinteger(L, entries[i].ikey);
                } else {
                    lua_pushnumber(L, entries[i].dkey);
                }
                break;
            case LUA_TBOOLEAN:
                lua_pushboolean(L, entries[i].bkey);
                break;
            default:
                lua_pushnil(L);
                break;
        }
        lua_rawget(L, index);
        int ok = json_write_value(L, -1, depth + 1, ctx, sb);
        lua_pop(L, 1);
        if (!ok) {
            if (heap_entries) free(entries);
            return 0;
        }

        if (i + 1 < count) {
            if (!json_buf_putc(sb, ',')) goto oom;
        }
        if (ctx->pretty) {
            if (!json_buf_putc(sb, '\n')) goto oom;
        }
    }

    if (ctx->pretty && depth > 0 && !json_buf_indent(sb, depth)) goto oom;
    if (!json_buf_putc(sb, '}')) goto oom;

    if (heap_entries) free(entries);
    return 1;

oom:
    if (heap_entries) free(entries);
    ctx->err = "json_encode: out of memory";
    return 0;
}

static int json_write_value(lua_State *L, int index, int depth, JsonEncodeCtx *ctx, JsonStrBuf *sb) {
    if (depth >= MAX_JSON_DEPTH) {
        if (ctx->strict) {
            ctx->err = "json_encode: maximum nesting depth exceeded";
            return 0;
        }
        if (!json_buf_append(sb, "\"<max recursion depth>\"", 23)) {
            ctx->err = "json_encode: out of memory";
            return 0;
        }
        return 1;
    }

    if (index < 0) index = lua_gettop(L) + index + 1;

    int type = lua_type(L, index);
    switch (type) {
        case LUA_TNIL:
            if (ctx->strict && depth == 0) {
                ctx->err = "json_encode: cannot encode top-level nil";
                return 0;
            }
            if (!json_buf_append(sb, "null", 4)) goto oom;
            return 1;

        case LUA_TBOOLEAN:
            if (lua_toboolean(L, index)) {
                if (!json_buf_append(sb, "true", 4)) goto oom;
            } else {
                if (!json_buf_append(sb, "false", 5)) goto oom;
            }
            return 1;

        case LUA_TNUMBER: {
            char nbuf[32];
            int n = 0;
            if (lua_isinteger(L, index)) {
                lua_Integer iv = lua_tointeger(L, index);
                n = snprintf(nbuf, sizeof(nbuf), "%lld", (long long)iv);
            } else {
                double d = (double)lua_tonumber(L, index);
                if (!isfinite(d)) {
                    if (ctx->strict) {
                        ctx->err = "json_encode: non-finite number (NaN/Infinity) not allowed";
                        return 0;
                    }
                    if (!json_buf_append(sb, "null", 4)) goto oom;
                    return 1;
                }
                if (d == 0.0) {
                    if (!json_buf_putc(sb, '0')) goto oom;
                    return 1;
                }
                n = snprintf(nbuf, sizeof(nbuf), "%.15g", d);
                if (n > 0 && strtod(nbuf, NULL) != d) {
                    n = snprintf(nbuf, sizeof(nbuf), "%.17g", d);
                }
            }
            if (n <= 0 || !json_buf_append(sb, nbuf, (size_t)n)) goto oom;
            return 1;
        }

        case LUA_TSTRING: {
            size_t slen = 0;
            const char *s = lua_tolstring(L, index, &slen);
            if (!json_write_escaped_string(sb, s ? s : "", slen)) goto oom;
            return 1;
        }

        case LUA_TTABLE:
            return json_write_table(L, index, depth, ctx, sb);

        default:
            if (ctx->strict) {
                ctx->err = "json_encode: unsupported value type (function/userdata/thread)";
                return 0;
            }
            if (!json_buf_append(sb, "null", 4)) goto oom;
            return 1;
    }

oom:
    ctx->err = "json_encode: out of memory";
    return 0;
}

static int json_decode(lua_State *L) {
    size_t len = 0;
    const char *str = luaL_checklstring(L, 1, &len);
    cJSON *json = cJSON_ParseWithLength(str, len);
    if (json == NULL) {
        const char *err = cJSON_GetErrorPtr();
        lua_pushnil(L);
        if (err != NULL) {
            lua_pushfstring(L, "JSON parse error near: %.30s", err);
        } else {
            lua_pushliteral(L, "JSON parse error: invalid syntax");
        }
        return 2;
    }
    cjson_to_lua(L, json);
    cJSON_Delete(json);
    return 1;
}

static int json_encode_impl(lua_State *L, int strict) {
    luaL_checkany(L, 1);
    int pretty = lua_toboolean(L, 2);
    JsonEncodeCtx ctx = { {0}, strict, pretty, NULL };
    JsonStrBuf sb;
    json_buf_init(&sb);

    if (!json_write_value(L, 1, 0, &ctx, &sb)) {
        json_buf_free(&sb);
        const char *msg = ctx.err ? ctx.err : "Failed to encode value to JSON";
        if (strict) {
            return luaL_error(L, "%s", msg);
        }
        lua_pushnil(L);
        lua_pushstring(L, msg);
        return 2;
    }

    if (sb.on_heap) {
        char *trimmed = (char *)realloc(sb.data, sb.len + 1);
        if (trimmed) sb.data = trimmed;
        sb.data[sb.len] = '\0';
        lua_pushexternalstring(L, sb.data, sb.len, json_ext_free, NULL);
    } else {
        lua_pushlstring(L, sb.data, sb.len);
    }
    return 1;
}

static int json_encode(lua_State *L) {
    return json_encode_impl(L, 1);
}

static int json_stringify(lua_State *L) {
    return json_encode_impl(L, 0);
}

static const struct luaL_Reg jsonlib[] = {
    {"decode", json_decode},
    {"encode", json_encode},
    {"stringify", json_stringify},
    {NULL, NULL}
};

LUAMOD_API int luaopen_json(lua_State *L) {
    luaL_newlib(L, jsonlib);
    return 1;
}
