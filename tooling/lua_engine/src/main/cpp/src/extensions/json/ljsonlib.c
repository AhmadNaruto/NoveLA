#define ljsonlib_c
#define LUA_LIB

#include "lprefix.h"
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"
#include "cJSON.h"

#define MAX_JSON_DEPTH 128

typedef struct {
    const void *ancestors[MAX_JSON_DEPTH];
    int strict;
    const char *err;
} JsonEncodeCtx;

typedef struct {
    char *key;
    cJSON *val;
} JsonObjEntry;

static int cmp_json_obj_entry(const void *a, const void *b) {
    const JsonObjEntry *ea = (const JsonObjEntry *)a;
    const JsonObjEntry *eb = (const JsonObjEntry *)b;
    return strcmp(ea->key, eb->key);
}

static void free_obj_entries(JsonObjEntry *entries, size_t count) {
    if (!entries) return;
    for (size_t i = 0; i < count; i++) {
        free(entries[i].key);
        if (entries[i].val) cJSON_Delete(entries[i].val);
    }
    free(entries);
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
        int count = cJSON_GetArraySize((cJSON *)item);
        lua_createtable(L, count, 0);
        int idx = 1;
        const cJSON *child = NULL;
        cJSON_ArrayForEach(child, item) {
            cjson_to_lua(L, child);
            lua_rawseti(L, -2, idx++);
        }
    } else if (cJSON_IsObject(item)) {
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

static char *dup_cstr(const char *s, size_t len) {
    char *copy = (char *)malloc(len + 1);
    if (!copy) return NULL;
    if (len > 0) memcpy(copy, s, len);
    copy[len] = '\0';
    return copy;
}

static cJSON *lua_to_cjson(lua_State *L, int index, int depth, JsonEncodeCtx *ctx) {
    if (depth >= MAX_JSON_DEPTH) {
        if (ctx->strict) {
            ctx->err = "json_encode: maximum nesting depth exceeded";
            return NULL;
        }
        return cJSON_CreateString("<max recursion depth>");
    }
    if (index < 0) index = lua_gettop(L) + index + 1;

    int type = lua_type(L, index);
    switch (type) {
        case LUA_TNIL:
            if (ctx->strict && depth == 0) {
                ctx->err = "json_encode: cannot encode top-level nil";
                return NULL;
            }
            return cJSON_CreateNull();
        case LUA_TBOOLEAN:
            return cJSON_CreateBool(lua_toboolean(L, index));
        case LUA_TNUMBER: {
            double d = lua_isinteger(L, index) ? (double)lua_tointeger(L, index) : (double)lua_tonumber(L, index);
            if (!isfinite(d)) {
                if (ctx->strict) {
                    ctx->err = "json_encode: non-finite number (NaN/Infinity) not allowed";
                    return NULL;
                }
                return cJSON_CreateNull();
            }
            return cJSON_CreateNumber(d);
        }
        case LUA_TSTRING: {
            const char *s = lua_tostring(L, index);
            return cJSON_CreateString(s ? s : "");
        }
        case LUA_TTABLE: {
            const void *ptr = lua_topointer(L, index);
            for (int i = 0; i < depth; i++) {
                if (ctx->ancestors[i] == ptr) {
                    ctx->err = "json_encode: cycle detected in table";
                    return NULL;
                }
            }
            ctx->ancestors[depth] = ptr;

            lua_Integer len = 0;
            if (is_lua_array(L, index, &len)) {
                cJSON *arr = cJSON_CreateArray();
                if (!arr) {
                    ctx->err = "json_encode: out of memory";
                    return NULL;
                }
                for (lua_Integer i = 1; i <= len; i++) {
                    lua_rawgeti(L, index, i);
                    cJSON *child = lua_to_cjson(L, -1, depth + 1, ctx);
                    lua_pop(L, 1);
                    if (child == NULL) {
                        cJSON_Delete(arr);
                        return NULL;
                    }
                    cJSON_AddItemToArray(arr, child);
                }
                return arr;
            }

            size_t cap = 16;
            size_t count = 0;
            JsonObjEntry *entries = (JsonObjEntry *)malloc(cap * sizeof(JsonObjEntry));
            if (!entries) {
                ctx->err = "json_encode: out of memory";
                return NULL;
            }

            lua_pushnil(L);
            while (lua_next(L, index) != 0) {
                char keybuf[64];
                const char *kstr = NULL;
                size_t klen = 0;
                int ktype = lua_type(L, -2);

                if (ktype == LUA_TSTRING) {
                    kstr = lua_tolstring(L, -2, &klen);
                } else if (ktype == LUA_TNUMBER) {
                    if (lua_isinteger(L, -2)) {
                        int n = snprintf(keybuf, sizeof(keybuf), "%lld", (long long)lua_tointeger(L, -2));
                        kstr = keybuf;
                        klen = n > 0 ? (size_t)n : 0;
                    } else {
                        double kd = (double)lua_tonumber(L, -2);
                        if (!isfinite(kd)) {
                            lua_pop(L, 2);
                            free_obj_entries(entries, count);
                            if (ctx->strict) {
                                ctx->err = "json_encode: non-finite table key not allowed";
                                return NULL;
                            }
                            continue;
                        }
                        int n = snprintf(keybuf, sizeof(keybuf), "%.17g", kd);
                        kstr = keybuf;
                        klen = n > 0 ? (size_t)n : 0;
                    }
                } else if (ktype == LUA_TBOOLEAN) {
                    kstr = lua_toboolean(L, -2) ? "true" : "false";
                    klen = strlen(kstr);
                } else if (ctx->strict) {
                    lua_pop(L, 2);
                    free_obj_entries(entries, count);
                    ctx->err = "json_encode: unsupported table key type";
                    return NULL;
                }

                if (kstr != NULL) {
                    cJSON *child = lua_to_cjson(L, -1, depth + 1, ctx);
                    if (child == NULL) {
                        lua_pop(L, 2);
                        free_obj_entries(entries, count);
                        return NULL;
                    }
                    if (count >= cap) {
                        size_t new_cap = cap * 2;
                        JsonObjEntry *grown = (JsonObjEntry *)realloc(entries, new_cap * sizeof(JsonObjEntry));
                        if (!grown) {
                            cJSON_Delete(child);
                            lua_pop(L, 2);
                            free_obj_entries(entries, count);
                            ctx->err = "json_encode: out of memory";
                            return NULL;
                        }
                        entries = grown;
                        cap = new_cap;
                    }
                    char *kdup = dup_cstr(kstr, klen);
                    if (!kdup) {
                        cJSON_Delete(child);
                        lua_pop(L, 2);
                        free_obj_entries(entries, count);
                        ctx->err = "json_encode: out of memory";
                        return NULL;
                    }
                    entries[count].key = kdup;
                    entries[count].val = child;
                    count++;
                }
                lua_pop(L, 1);
            }

            if (count > 1) {
                qsort(entries, count, sizeof(JsonObjEntry), cmp_json_obj_entry);
            }

            cJSON *obj = cJSON_CreateObject();
            if (!obj) {
                free_obj_entries(entries, count);
                ctx->err = "json_encode: out of memory";
                return NULL;
            }
            for (size_t i = 0; i < count; i++) {
                cJSON_AddItemToObject(obj, entries[i].key, entries[i].val);
                free(entries[i].key);
                entries[i].val = NULL;
            }
            free(entries);
            return obj;
        }
        default:
            if (ctx->strict) {
                ctx->err = "json_encode: unsupported value type (function/userdata/thread)";
                return NULL;
            }
            return cJSON_CreateNull();
    }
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
    JsonEncodeCtx ctx = { {0}, strict, NULL };
    cJSON *json = lua_to_cjson(L, 1, 0, &ctx);
    if (json == NULL) {
        const char *msg = ctx.err ? ctx.err : "Failed to encode value to JSON";
        if (strict) {
            return luaL_error(L, "%s", msg);
        }
        lua_pushnil(L);
        lua_pushstring(L, msg);
        return 2;
    }
    char *str = pretty ? cJSON_Print(json) : cJSON_PrintUnformatted(json);
    cJSON_Delete(json);
    if (str == NULL) {
        if (strict) {
            return luaL_error(L, "json_encode: failed to render JSON string");
        }
        lua_pushnil(L);
        lua_pushliteral(L, "Failed to render JSON string");
        return 2;
    }
    lua_pushlstring(L, str, strlen(str));
    free(str);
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
