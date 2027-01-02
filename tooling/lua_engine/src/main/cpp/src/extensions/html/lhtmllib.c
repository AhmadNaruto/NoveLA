#define lhtmllib_c
#define LUA_LIB

#include "lprefix.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <stdbool.h>

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#include "lexbor.h"
#include "lhtmllib.h"

#define HTML_DOCUMENT_MT "html.document"
#define HTML_ELEMENT_MT  "html.element"
#define HTML_ELEMENTS_MT "html.elements"
#define HTML_CSS_CTX_MT  "html.css_ctx"
#define HTML_CSS_CTX_REG "__novela_html_css_ctx"

#define CSS_SELECTOR_CACHE_SIZE 64
#define CSS_ARENA_PARSE_RESET_LIMIT 128
#define SCRATCH_DOC_MAX_HTML_BYTES (512u * 1024u)

static inline int ascii_isspace(unsigned char c) {
    return c == ' ' || (unsigned)(c - '\t') <= 4;
}

static inline unsigned char ascii_tolower(unsigned char c) {
    return (c >= 'A' && c <= 'Z') ? (unsigned char)(c + ('a' - 'A')) : c;
}

static uint64_t fnv1a_css_hash(const char *s, size_t len) {
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < len; i++) {
        h ^= (unsigned char)s[i];
        h *= 1099511628211ULL;
    }
    return h;
}

typedef struct {
    uint64_t hash;
    uint64_t last_used;
    char *css;
    size_t css_len;
    lxb_css_selector_list_t *list;
} CachedCssSelector;

typedef struct {
    lxb_css_parser_t *parser;
    lxb_selectors_t *selectors;
    lxb_css_memory_t *selector_mem;
    lxb_css_memory_t *a_href_mem;
    lxb_css_selector_list_t *a_href_list;
    lxb_html_document_t *scratch_doc;
    CachedCssSelector sel_cache[CSS_SELECTOR_CACHE_SIZE];
    uint64_t lru_clock;
    uint32_t arena_parses;
    bool in_use;
} LuaHtmlCssCtx;

static void clear_selector_cache(LuaHtmlCssCtx *ctx) {
    for (int i = 0; i < CSS_SELECTOR_CACHE_SIZE; i++) {
        if (ctx->sel_cache[i].css != NULL) {
            free(ctx->sel_cache[i].css);
            ctx->sel_cache[i].css = NULL;
        }
        ctx->sel_cache[i].css_len = 0;
        ctx->sel_cache[i].hash = 0;
        ctx->sel_cache[i].last_used = 0;
        ctx->sel_cache[i].list = NULL;
    }
    if (ctx->selector_mem != NULL) {
        lxb_css_memory_clean(ctx->selector_mem);
    }
    ctx->arena_parses = 0;
}

static int html_css_ctx_gc(lua_State *L) {
    LuaHtmlCssCtx *ctx = (LuaHtmlCssCtx *)lua_touserdata(L, 1);
    if (ctx != NULL) {
        for (int i = 0; i < CSS_SELECTOR_CACHE_SIZE; i++) {
            if (ctx->sel_cache[i].css != NULL) {
                free(ctx->sel_cache[i].css);
                ctx->sel_cache[i].css = NULL;
            }
            ctx->sel_cache[i].list = NULL;
        }
        if (ctx->a_href_mem != NULL) {
            lxb_css_memory_destroy(ctx->a_href_mem, true);
            ctx->a_href_mem = NULL;
            ctx->a_href_list = NULL;
        }
        if (ctx->selector_mem != NULL) {
            lxb_css_memory_destroy(ctx->selector_mem, true);
            ctx->selector_mem = NULL;
        }
        if (ctx->scratch_doc != NULL) {
            lxb_html_document_destroy(ctx->scratch_doc);
            ctx->scratch_doc = NULL;
        }
        if (ctx->selectors != NULL) {
            lxb_selectors_destroy(ctx->selectors, true);
            ctx->selectors = NULL;
        }
        if (ctx->parser != NULL) {
            ctx->parser->memory = NULL;
            lxb_css_parser_selectors_destroy(ctx->parser);
            lxb_css_parser_destroy(ctx->parser, true);
            ctx->parser = NULL;
        }
    }
    return 0;
}

static LuaHtmlCssCtx *acquire_css_ctx(
    lua_State *L,
    lxb_css_parser_t **out_parser,
    lxb_selectors_t **out_selectors
) {
    lua_getfield(L, LUA_REGISTRYINDEX, HTML_CSS_CTX_REG);
    LuaHtmlCssCtx *cached = (LuaHtmlCssCtx *)luaL_testudata(L, -1, HTML_CSS_CTX_MT);
    if (cached == NULL) {
        lua_pop(L, 1);
        LuaHtmlCssCtx *ud = (LuaHtmlCssCtx *)lua_newuserdata(L, sizeof(LuaHtmlCssCtx));
        memset(ud, 0, sizeof(*ud));
        ud->parser = lxb_css_parser_create();
        ud->selectors = lxb_selectors_create();
        ud->selector_mem = lxb_css_memory_create();
        if (luaL_newmetatable(L, HTML_CSS_CTX_MT)) {
            lua_pushcfunction(L, html_css_ctx_gc);
            lua_setfield(L, -2, "__gc");
        }
        lua_setmetatable(L, -2);

        if (ud->parser != NULL && ud->selectors != NULL && ud->selector_mem != NULL &&
            lxb_css_parser_init(ud->parser, NULL) == LXB_STATUS_OK &&
            lxb_css_parser_selectors_init(ud->parser) == LXB_STATUS_OK &&
            lxb_selectors_init(ud->selectors) == LXB_STATUS_OK &&
            lxb_css_memory_init(ud->selector_mem, 256) == LXB_STATUS_OK) {
            lua_pushvalue(L, -1);
            lua_setfield(L, LUA_REGISTRYINDEX, HTML_CSS_CTX_REG);
            cached = ud;
        } else {
            if (ud->selector_mem) {
                lxb_css_memory_destroy(ud->selector_mem, true);
                ud->selector_mem = NULL;
            }
            if (ud->selectors) {
                lxb_selectors_destroy(ud->selectors, true);
                ud->selectors = NULL;
            }
            if (ud->parser) {
                lxb_css_parser_selectors_destroy(ud->parser);
                lxb_css_parser_destroy(ud->parser, true);
                ud->parser = NULL;
            }
        }
    }
    lua_pop(L, 1);

    if (cached != NULL && !cached->in_use && cached->parser != NULL && cached->selectors != NULL) {
        cached->in_use = true;
        *out_parser = cached->parser;
        *out_selectors = cached->selectors;
        return cached;
    }

    lxb_css_parser_t *p = lxb_css_parser_create();
    lxb_selectors_t *s = lxb_selectors_create();
    if (p != NULL && s != NULL &&
        lxb_css_parser_init(p, NULL) == LXB_STATUS_OK &&
        lxb_selectors_init(s) == LXB_STATUS_OK) {
        *out_parser = p;
        *out_selectors = s;
        return NULL;
    }
    if (s) lxb_selectors_destroy(s, true);
    if (p) lxb_css_parser_destroy(p, true);
    *out_parser = NULL;
    *out_selectors = NULL;
    return NULL;
}

static void release_css_ctx(
    LuaHtmlCssCtx *cached,
    lxb_css_parser_t *parser,
    lxb_selectors_t *selectors
) {
    if (cached != NULL) {
        if (cached->parser != NULL) {
            cached->parser->memory = NULL;
        }
        cached->in_use = false;
    } else {
        if (selectors) lxb_selectors_destroy(selectors, true);
        if (parser) lxb_css_parser_destroy(parser, true);
    }
}

/*
 * Parse or retrieve cached CSS selector list.
 * When `cached_ctx != NULL`, the returned list is owned by `cached_ctx->selector_mem`
 * and must NOT be destroyed by the caller (`*out_should_destroy = false`).
 */
static lxb_css_selector_list_t *get_or_parse_selector(
    LuaHtmlCssCtx *cached_ctx,
    lxb_css_parser_t *parser,
    const char *css,
    size_t css_len,
    bool *out_should_destroy
) {
    *out_should_destroy = false;
    if (!css || css_len == 0) {
        return NULL;
    }

    if (cached_ctx != NULL && cached_ctx->selector_mem != NULL) {
        uint64_t h = fnv1a_css_hash(css, css_len);
        int empty_slot = -1;
        for (int i = 0; i < CSS_SELECTOR_CACHE_SIZE; i++) {
            CachedCssSelector *e = &cached_ctx->sel_cache[i];
            if (e->list != NULL) {
                if (e->hash == h && e->css_len == css_len && memcmp(e->css, css, css_len) == 0) {
                    e->last_used = ++cached_ctx->lru_clock;
                    return e->list;
                }
            } else if (empty_slot == -1) {
                empty_slot = i;
            }
        }

        /* Cache miss: if full or too many failed/prior parses accumulated, reset shared arena */
        if (empty_slot == -1 || cached_ctx->arena_parses >= CSS_ARENA_PARSE_RESET_LIMIT) {
            clear_selector_cache(cached_ctx);
            empty_slot = 0;
        }

        cached_ctx->arena_parses++;
        parser->memory = cached_ctx->selector_mem;
        lxb_css_selector_list_t *list = lxb_css_selectors_parse(
            parser, (const lxb_char_t *)css, css_len
        );
        parser->memory = NULL;

        if (list == NULL || parser->status != LXB_STATUS_OK) {
            return NULL;
        }

        char *copy = (char *)malloc(css_len + 1);
        if (copy != NULL) {
            memcpy(copy, css, css_len);
            copy[css_len] = '\0';
            CachedCssSelector *slot = &cached_ctx->sel_cache[empty_slot];
            slot->hash = h;
            slot->last_used = ++cached_ctx->lru_clock;
            slot->css = copy;
            slot->css_len = css_len;
            slot->list = list;
        }
        return list;
    }

    /* Uncached fallback path (re-entrant call) */
    lxb_css_selector_list_t *list = lxb_css_selectors_parse(
        parser, (const lxb_char_t *)css, css_len
    );
    if (list == NULL || parser->status != LXB_STATUS_OK) {
        if (list != NULL) {
            lxb_css_selector_list_destroy_memory(list);
            parser->memory = NULL;
        }
        return NULL;
    }
    *out_should_destroy = true;
    return list;
}

static lxb_html_document_t *parse_one_shot_html(
    LuaHtmlCssCtx *ctx,
    const char *html,
    size_t len,
    bool *out_owned_temp
) {
    *out_owned_temp = false;
    if (ctx != NULL && len <= SCRATCH_DOC_MAX_HTML_BYTES) {
        if (ctx->scratch_doc == NULL) {
            ctx->scratch_doc = lxb_html_document_create();
        }
        if (ctx->scratch_doc != NULL) {
            lxb_status_t st = lxb_html_document_parse(
                ctx->scratch_doc, (const lxb_char_t *)html, len
            );
            if (st == LXB_STATUS_OK) {
                return ctx->scratch_doc;
            }
            lxb_html_document_destroy(ctx->scratch_doc);
            ctx->scratch_doc = NULL;
            return NULL;
        }
    }

    lxb_html_document_t *doc = lxb_html_document_create();
    if (!doc) return NULL;
    if (lxb_html_document_parse(doc, (const lxb_char_t *)html, len) != LXB_STATUS_OK) {
        lxb_html_document_destroy(doc);
        return NULL;
    }
    *out_owned_temp = true;
    return doc;
}

typedef struct {
    lxb_html_document_t *doc;
    char *base_uri;
} LuaHtmlDocument;

typedef struct {
    lxb_dom_node_t *node;
} LuaHtmlElement;

/* Helper: extract LuaHtmlDocument or owner from stack */
static void push_owner_doc(lua_State *L, int idx) {
    if (luaL_testudata(L, idx, HTML_DOCUMENT_MT)) {
        lua_pushvalue(L, idx);
    } else if (luaL_testudata(L, idx, HTML_ELEMENT_MT)) {
        lua_getiuservalue(L, idx, 1);
    } else {
        lua_pushnil(L);
    }
}

/* Helper: push LuaHtmlElement wrapping a DOM node using cached metatable and doc uservalue */
static inline void push_html_element_fast(
    lua_State *L,
    lxb_dom_node_t *node,
    int doc_uv_idx,
    int el_mt_idx
) {
    LuaHtmlElement *el = (LuaHtmlElement *)lua_newuserdatauv(L, sizeof(LuaHtmlElement), 1);
    el->node = node;
    lua_pushvalue(L, el_mt_idx);
    lua_setmetatable(L, -2);
    lua_pushvalue(L, doc_uv_idx);
    lua_setiuservalue(L, -2, 1);
}

static void push_html_element_with_owner(lua_State *L, lxb_dom_node_t *node, int owner_idx) {
    if (node == NULL) {
        lua_pushnil(L);
        return;
    }
    int abs_owner_idx = lua_absindex(L, owner_idx);
    LuaHtmlElement *el = (LuaHtmlElement *)lua_newuserdatauv(L, sizeof(LuaHtmlElement), 1);
    el->node = node;
    luaL_setmetatable(L, HTML_ELEMENT_MT);
    push_owner_doc(L, abs_owner_idx);
    lua_setiuservalue(L, -2, 1);
}

/* Helper: check RFC 3986 URI scheme ([A-Za-z][A-Za-z0-9+.-]*:) */
static bool has_uri_scheme(const char *s, size_t len) {
    if (!s || len == 0) return false;
    unsigned char c0 = (unsigned char)s[0];
    if (!((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z'))) return false;
    for (size_t i = 1; i < len; i++) {
        unsigned char c = (unsigned char)s[i];
        if (c == ':') return true;
        if (c == '/' || c == '?' || c == '#') return false;
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.')) {
            return false;
        }
    }
    return false;
}

/* Helper: append normalized path (collapsing '.' and '..' segments) into luaL_Buffer */
static void add_normalized_path(luaL_Buffer *b, const char *path, size_t path_len) {
    if (!path || path_len == 0) {
        luaL_addchar(b, '/');
        return;
    }
    bool trailing_slash = (path[path_len - 1] == '/');
    size_t max_segs = path_len / 2 + 2;

    const char *stack_ptr[64];
    size_t stack_len[64];
    const char **seg_ptr = stack_ptr;
    size_t *seg_len = stack_len;
    bool heap_segs = false;

    if (max_segs > 64) {
        seg_ptr = (const char **)malloc(max_segs * sizeof(const char *));
        seg_len = (size_t *)malloc(max_segs * sizeof(size_t));
        if (!seg_ptr || !seg_len) {
            if (seg_ptr) free(seg_ptr);
            if (seg_len) free(seg_len);
            luaL_addlstring(b, path, path_len);
            return;
        }
        heap_segs = true;
    }

    size_t seg_count = 0;
    size_t i = 0;
    while (i < path_len) {
        while (i < path_len && path[i] == '/') i++;
        if (i >= path_len) break;
        size_t start = i;
        while (i < path_len && path[i] != '/') i++;
        size_t slen = i - start;
        if (slen == 1 && path[start] == '.') {
            if (i == path_len) trailing_slash = true;
            continue;
        }
        if (slen == 2 && path[start] == '.' && path[start + 1] == '.') {
            if (seg_count > 0) seg_count--;
            if (i == path_len) trailing_slash = true;
            continue;
        }
        seg_ptr[seg_count] = path + start;
        seg_len[seg_count] = slen;
        seg_count++;
    }

    if (seg_count == 0) {
        luaL_addchar(b, '/');
    } else {
        for (size_t s = 0; s < seg_count; s++) {
            luaL_addchar(b, '/');
            luaL_addlstring(b, seg_ptr[s], seg_len[s]);
        }
        if (trailing_slash) {
            luaL_addchar(b, '/');
        }
    }

    if (heap_segs) {
        free(seg_ptr);
        free(seg_len);
    }
}

/* Helper: resolve relative URL against base URI */
static void resolve_absolute_url(luaL_Buffer *b, const char *base, const char *rel, size_t rel_len) {
    if (!rel || rel_len == 0) return;
    if (has_uri_scheme(rel, rel_len)) {
        luaL_addlstring(b, rel, rel_len);
        return;
    }
    if (rel_len >= 2 && rel[0] == '/' && rel[1] == '/') {
        if (base && strncmp(base, "http://", 7) == 0) {
            luaL_addlstring(b, "http:", 5);
        } else {
            luaL_addlstring(b, "https:", 6);
        }
        luaL_addlstring(b, rel, rel_len);
        return;
    }
    if (!base || base[0] == '\0') {
        luaL_addlstring(b, rel, rel_len);
        return;
    }

    if (rel[0] == '#') {
        const char *hash = strchr(base, '#');
        size_t keep_len = hash ? (size_t)(hash - base) : strlen(base);
        luaL_addlstring(b, base, keep_len);
        luaL_addlstring(b, rel, rel_len);
        return;
    }

    if (rel[0] == '?') {
        const char *q = strchr(base, '?');
        const char *hash = strchr(base, '#');
        const char *cut = q;
        if (hash && (!cut || hash < cut)) cut = hash;
        size_t keep_len = cut ? (size_t)(cut - base) : strlen(base);
        luaL_addlstring(b, base, keep_len);
        luaL_addlstring(b, rel, rel_len);
        return;
    }

    /* Split rel into path part and ?query#frag suffix */
    size_t rel_path_len = rel_len;
    for (size_t i = 0; i < rel_len; i++) {
        if (rel[i] == '?' || rel[i] == '#') {
            rel_path_len = i;
            break;
        }
    }
    const char *rel_suffix = rel + rel_path_len;
    size_t rel_suffix_len = rel_len - rel_path_len;

    const char *scheme_end = strstr(base, "://");
    const char *auth_end = NULL;
    if (scheme_end != NULL) {
        const char *after_scheme = scheme_end + 3;
        auth_end = after_scheme;
        while (*auth_end != '\0' && *auth_end != '/' && *auth_end != '?' && *auth_end != '#') {
            auth_end++;
        }
        luaL_addlstring(b, base, (size_t)(auth_end - base));
    }

    if (rel[0] == '/') {
        add_normalized_path(b, rel, rel_path_len);
        if (rel_suffix_len > 0) luaL_addlstring(b, rel_suffix, rel_suffix_len);
        return;
    }

    /* Relative path: combine base directory path + rel path */
    const char *base_path_start = auth_end ? auth_end : base;
    size_t base_path_avail = 0;
    while (base_path_start[base_path_avail] != '\0' &&
           base_path_start[base_path_avail] != '?' &&
           base_path_start[base_path_avail] != '#') {
        base_path_avail++;
    }

    size_t dir_len = 0;
    for (size_t i = base_path_avail; i > 0; i--) {
        if (base_path_start[i - 1] == '/') {
            dir_len = i;
            break;
        }
    }

    size_t combined_len = (dir_len > 0 ? dir_len : 1) + rel_path_len;
    char stack_combined[512];
    char *combined = (combined_len < sizeof(stack_combined))
        ? stack_combined
        : (char *)malloc(combined_len + 1);
    if (combined == NULL) {
        if (dir_len > 0) luaL_addlstring(b, base_path_start, dir_len);
        else luaL_addchar(b, '/');
        luaL_addlstring(b, rel, rel_len);
        return;
    }
    if (dir_len > 0) {
        memcpy(combined, base_path_start, dir_len);
        memcpy(combined + dir_len, rel, rel_path_len);
    } else {
        combined[0] = '/';
        memcpy(combined + 1, rel, rel_path_len);
    }
    add_normalized_path(b, combined, combined_len);
    if (combined != stack_combined) free(combined);
    if (rel_suffix_len > 0) luaL_addlstring(b, rel_suffix, rel_suffix_len);
}

/* Helper: iterative single-pass text extraction into luaL_Buffer (zero temporary allocations) */
static void append_node_text_content(luaL_Buffer *b, lxb_dom_node_t *root) {
    if (root == NULL) return;
    switch (root->type) {
        case LXB_DOM_NODE_TYPE_TEXT:
        case LXB_DOM_NODE_TYPE_PROCESSING_INSTRUCTION:
        case LXB_DOM_NODE_TYPE_COMMENT: {
            lxb_dom_character_data_t *cd = lxb_dom_interface_character_data(root);
            if (cd->data.data != NULL && cd->data.length > 0) {
                luaL_addlstring(b, (const char *)cd->data.data, cd->data.length);
            }
            return;
        }
        case LXB_DOM_NODE_TYPE_ATTRIBUTE: {
            size_t len = 0;
            const lxb_char_t *val = lxb_dom_attr_value(lxb_dom_interface_attr(root), &len);
            if (val != NULL && len > 0) {
                luaL_addlstring(b, (const char *)val, len);
            }
            return;
        }
        case LXB_DOM_NODE_TYPE_ELEMENT:
        case LXB_DOM_NODE_TYPE_DOCUMENT_FRAGMENT: {
            lxb_dom_node_t *node = root->first_child;
            while (node != NULL) {
                if (node->type == LXB_DOM_NODE_TYPE_TEXT) {
                    lxb_dom_character_data_t *cd = lxb_dom_interface_character_data(node);
                    if (cd->data.data != NULL && cd->data.length > 0) {
                        luaL_addlstring(b, (const char *)cd->data.data, cd->data.length);
                    }
                }
                if (node->first_child != NULL) {
                    node = node->first_child;
                } else {
                    while (node != root && node->next == NULL) {
                        node = node->parent;
                    }
                    if (node == root) break;
                    node = node->next;
                }
            }
            return;
        }
        default:
            return;
    }
}

/* Helper: serialize callback into luaL_Buffer */
typedef struct {
    luaL_Buffer *b;
} SerializeCtx;

static lxb_status_t serialize_buffer_cb(const lxb_char_t *data, size_t len, void *ctx) {
    SerializeCtx *sctx = (SerializeCtx *)ctx;
    luaL_addlstring(sctx->b, (const char *)data, len);
    return LXB_STATUS_OK;
}

/* Helper: CSS Selectors matching context */
typedef struct {
    lua_State *L;
    int doc_uv_idx;
    int el_mt_idx;
    int table_idx;
    int count;
    bool first_only;
    lxb_dom_node_t *found_node;
} SelectCtx;

static lxb_status_t select_find_cb(lxb_dom_node_t *node, lxb_css_selector_specificity_t spec, void *ctx) {
    (void)spec;
    SelectCtx *sctx = (SelectCtx *)ctx;
    if (node->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        return LXB_STATUS_OK;
    }
    if (sctx->first_only) {
        sctx->found_node = node;
        return LXB_STATUS_STOP;
    }
    sctx->count++;
    push_html_element_fast(sctx->L, node, sctx->doc_uv_idx, sctx->el_mt_idx);
    lua_rawseti(sctx->L, sctx->table_idx, sctx->count);
    return LXB_STATUS_OK;
}

/* Helper: execute CSS query against root node */
static int run_css_selector(lua_State *L, lxb_dom_node_t *root_node, int owner_idx,
                            const char *css, size_t css_len, bool first_only) {
    if (!root_node || !css || css_len == 0) {
        if (first_only) {
            lua_pushnil(L);
        } else {
            lua_newtable(L);
            luaL_setmetatable(L, HTML_ELEMENTS_MT);
        }
        return 1;
    }

    int abs_owner_idx = lua_absindex(L, owner_idx);
    lxb_css_parser_t *css_parser = NULL;
    lxb_selectors_t *selectors = NULL;
    LuaHtmlCssCtx *cached_ctx = acquire_css_ctx(L, &css_parser, &selectors);
    if (css_parser == NULL || selectors == NULL) {
        release_css_ctx(cached_ctx, css_parser, selectors);
        return luaL_error(L, "html: failed to initialize css parser/selectors engine");
    }

    bool should_destroy = false;
    lxb_css_selector_list_t *list = get_or_parse_selector(
        cached_ctx, css_parser, css, css_len, &should_destroy
    );
    if (list == NULL) {
        release_css_ctx(cached_ctx, css_parser, selectors);
        if (first_only) {
            lua_pushnil(L);
        } else {
            lua_newtable(L);
            luaL_setmetatable(L, HTML_ELEMENTS_MT);
        }
        return 1;
    }

    lxb_selectors_opt_set(selectors, first_only ? LXB_SELECTORS_OPT_MATCH_FIRST : LXB_SELECTORS_OPT_DEFAULT);

    SelectCtx sctx;
    sctx.L = L;
    sctx.first_only = first_only;
    sctx.found_node = NULL;
    sctx.count = 0;

    if (!first_only) {
        lua_createtable(L, 8, 0);
        luaL_setmetatable(L, HTML_ELEMENTS_MT);
        sctx.table_idx = lua_gettop(L);
        push_owner_doc(L, abs_owner_idx);
        sctx.doc_uv_idx = lua_gettop(L);
        luaL_getmetatable(L, HTML_ELEMENT_MT);
        sctx.el_mt_idx = lua_gettop(L);
    } else {
        sctx.table_idx = 0;
        sctx.doc_uv_idx = 0;
        sctx.el_mt_idx = 0;
    }

    (void)lxb_selectors_find(selectors, root_node, list, select_find_cb, &sctx);

    if (should_destroy) {
        lxb_css_selector_list_destroy_memory(list);
        css_parser->memory = NULL;
    }
    release_css_ctx(cached_ctx, css_parser, selectors);

    if (first_only) {
        if (sctx.found_node != NULL) {
            push_html_element_with_owner(L, sctx.found_node, abs_owner_idx);
        } else {
            lua_pushnil(L);
        }
    } else {
        lua_pop(L, 2); /* pop el_mt and doc_uv, leaving result table */
    }
    return 1;
}

/* ========================================================================= */
/*                          Document Methods                                 */
/* ========================================================================= */

static LuaHtmlDocument *check_document(lua_State *L, int idx) {
    return (LuaHtmlDocument *)luaL_checkudata(L, idx, HTML_DOCUMENT_MT);
}

static int doc_gc(lua_State *L) {
    LuaHtmlDocument *doc = (LuaHtmlDocument *)luaL_checkudata(L, 1, HTML_DOCUMENT_MT);
    if (doc->doc != NULL) {
        lxb_html_document_destroy(doc->doc);
        doc->doc = NULL;
    }
    if (doc->base_uri != NULL) {
        free(doc->base_uri);
        doc->base_uri = NULL;
    }
    return 0;
}

static int doc_select(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    size_t len = 0;
    const char *css = luaL_checklstring(L, 2, &len);
    lxb_dom_node_t *root = lxb_dom_interface_node(doc->doc);
    return run_css_selector(L, root, 1, css, len, false);
}

static int doc_select_first(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    size_t len = 0;
    const char *css = luaL_checklstring(L, 2, &len);
    lxb_dom_node_t *root = lxb_dom_interface_node(doc->doc);
    return run_css_selector(L, root, 1, css, len, true);
}

static int doc_title(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    size_t len = 0;
    const lxb_char_t *title = lxb_html_document_title(doc->doc, &len);
    if (title && len > 0) {
        lua_pushlstring(L, (const char *)title, len);
    } else {
        lua_pushliteral(L, "");
    }
    return 1;
}

static int doc_body(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    lxb_html_body_element_t *body = lxb_html_document_body_element(doc->doc);
    if (body) {
        push_html_element_with_owner(L, lxb_dom_interface_node(body), 1);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

static int doc_head(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    lxb_html_head_element_t *head = lxb_html_document_head_element(doc->doc);
    if (head) {
        push_html_element_with_owner(L, lxb_dom_interface_node(head), 1);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

static int doc_root(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    lxb_dom_node_t *root = lxb_dom_interface_node(doc->doc);
    push_html_element_with_owner(L, root, 1);
    return 1;
}

static int doc_html(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    lxb_dom_node_t *root = lxb_dom_interface_node(doc->doc);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    SerializeCtx sctx = { &b };
    lxb_html_serialize_deep_cb(root, serialize_buffer_cb, &sctx);
    luaL_pushresult(&b);
    return 1;
}

static int doc_text(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    lxb_dom_node_t *root = lxb_dom_interface_node(doc->doc);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    append_node_text_content(&b, root);
    luaL_pushresult(&b);
    return 1;
}

static int doc_set_base_uri(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    const char *uri = luaL_checkstring(L, 2);
    if (doc->base_uri != NULL) {
        free(doc->base_uri);
    }
    doc->base_uri = strdup(uri);
    lua_pushvalue(L, 1);
    return 1;
}

static int doc_base_uri(lua_State *L) {
    LuaHtmlDocument *doc = check_document(L, 1);
    if (doc->base_uri != NULL) {
        lua_pushstring(L, doc->base_uri);
    } else {
        lua_pushliteral(L, "");
    }
    return 1;
}

static const luaL_Reg doc_methods[] = {
    {"select", doc_select},
    {"selectFirst", doc_select_first},
    {"select_first", doc_select_first},
    {"setBaseUri", doc_set_base_uri},
    {"set_base_uri", doc_set_base_uri},
    {"baseUri", doc_base_uri},
    {"base_uri", doc_base_uri},
    {"root", doc_root},
    {NULL, NULL}
};

static int doc_index(lua_State *L) {
    size_t key_len = 0;
    const char *key = luaL_checklstring(L, 2, &key_len);
    lua_getmetatable(L, 1);
    lua_pushvalue(L, 2);
    lua_rawget(L, -2);
    if (!lua_isnil(L, -1)) {
        return 1;
    }
    lua_pop(L, 2);

    switch (key_len) {
        case 4:
            if (memcmp(key, "body", 4) == 0) return doc_body(L);
            if (memcmp(key, "head", 4) == 0) return doc_head(L);
            if (memcmp(key, "html", 4) == 0) return doc_html(L);
            if (memcmp(key, "text", 4) == 0) return doc_text(L);
            break;
        case 5:
            if (memcmp(key, "title", 5) == 0) return doc_title(L);
            break;
        case 7:
            if (memcmp(key, "baseUri", 7) == 0) return doc_base_uri(L);
            break;
        case 8:
            if (memcmp(key, "base_uri", 8) == 0) return doc_base_uri(L);
            break;
        case 9:
            if (memcmp(key, "outerHtml", 9) == 0) return doc_html(L);
            break;
        case 10:
            if (memcmp(key, "outer_html", 10) == 0) return doc_html(L);
            break;
        default:
            break;
    }
    lua_pushnil(L);
    return 1;
}

/* ========================================================================= */
/*                           Element Methods                                 */
/* ========================================================================= */

static LuaHtmlElement *check_element(lua_State *L, int idx) {
    return (LuaHtmlElement *)luaL_checkudata(L, idx, HTML_ELEMENT_MT);
}

static int el_select(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    size_t len = 0;
    const char *css = luaL_checklstring(L, 2, &len);
    return run_css_selector(L, el->node, 1, css, len, false);
}

static int el_select_first(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    size_t len = 0;
    const char *css = luaL_checklstring(L, 2, &len);
    return run_css_selector(L, el->node, 1, css, len, true);
}

static int el_attr_impl(
    lua_State *L,
    LuaHtmlElement *el,
    int el_idx,
    const char *name,
    size_t name_len,
    bool force_abs
) {
    if (el->node->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        lua_pushliteral(L, "");
        return 1;
    }
    lxb_dom_element_t *element = lxb_dom_interface_element(el->node);

    bool resolve_abs = force_abs;
    const char *actual_name = name;
    size_t actual_name_len = name_len;

    if (!force_abs && name_len >= 4 && memcmp(name, "abs:", 4) == 0) {
        resolve_abs = true;
        actual_name = name + 4;
        actual_name_len = name_len - 4;
    }

    size_t val_len = 0;
    const lxb_char_t *val = lxb_dom_element_get_attribute(
        element, (const lxb_char_t *)actual_name, actual_name_len, &val_len
    );
    if (val == NULL) {
        lua_pushliteral(L, "");
        return 1;
    }

    if (resolve_abs) {
        const char *base = NULL;
        push_owner_doc(L, el_idx);
        if (luaL_testudata(L, -1, HTML_DOCUMENT_MT)) {
            LuaHtmlDocument *doc = (LuaHtmlDocument *)lua_touserdata(L, -1);
            base = doc->base_uri;
        }
        lua_pop(L, 1);

        luaL_Buffer b;
        luaL_buffinit(L, &b);
        resolve_absolute_url(&b, base, (const char *)val, val_len);
        luaL_pushresult(&b);
        return 1;
    }

    lua_pushlstring(L, (const char *)val, val_len);
    return 1;
}

static int el_attr(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    size_t name_len = 0;
    const char *name = luaL_checklstring(L, 2, &name_len);
    return el_attr_impl(L, el, 1, name, name_len, false);
}

static int el_has_attr(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    size_t name_len = 0;
    const char *name = luaL_checklstring(L, 2, &name_len);
    if (el->node->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        lua_pushboolean(L, false);
        return 1;
    }
    lxb_dom_element_t *element = lxb_dom_interface_element(el->node);
    if (name_len >= 4 && memcmp(name, "abs:", 4) == 0) {
        name += 4;
        name_len -= 4;
    }
    bool has = lxb_dom_element_has_attribute(element, (const lxb_char_t *)name, name_len);
    lua_pushboolean(L, has);
    return 1;
}

static int el_text(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    append_node_text_content(&b, el->node);
    luaL_pushresult(&b);
    return 1;
}

static int el_own_text(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    bool has_content = false;

    for (lxb_dom_node_t *ch = el->node->first_child; ch != NULL; ch = ch->next) {
        if (ch->type == LXB_DOM_NODE_TYPE_TEXT) {
            lxb_dom_character_data_t *cd = lxb_dom_interface_character_data(ch);
            size_t tlen = cd->data.length;
            const char *s = (const char *)cd->data.data;
            if (s != NULL && tlen > 0) {
                size_t start = 0;
                while (start < tlen && ascii_isspace((unsigned char)s[start])) start++;
                size_t end = tlen;
                while (end > start && ascii_isspace((unsigned char)s[end - 1])) end--;
                if (end > start) {
                    if (has_content) {
                        luaL_addchar(&b, ' ');
                    }
                    luaL_addlstring(&b, s + start, end - start);
                    has_content = true;
                }
            }
        }
    }
    luaL_pushresult(&b);
    return 1;
}

static int el_html(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    SerializeCtx sctx = { &b };
    lxb_html_serialize_deep_cb(el->node, serialize_buffer_cb, &sctx);
    luaL_pushresult(&b);
    return 1;
}

static int el_outer_html(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    SerializeCtx sctx = { &b };
    lxb_html_serialize_tree_cb(el->node, serialize_buffer_cb, &sctx);
    luaL_pushresult(&b);
    return 1;
}

static int el_tag_name(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    if (el->node->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        lua_pushliteral(L, "");
        return 1;
    }
    lxb_dom_element_t *element = lxb_dom_interface_element(el->node);
    size_t len = 0;
    const lxb_char_t *name = lxb_dom_element_qualified_name(element, &len);
    if (name && len > 0) {
        lua_pushlstring(L, (const char *)name, len);
    } else {
        lua_pushliteral(L, "");
    }
    return 1;
}

static int el_has_class(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    size_t target_len = 0;
    const char *target = luaL_checklstring(L, 2, &target_len);
    if (el->node->type != LXB_DOM_NODE_TYPE_ELEMENT || target_len == 0) {
        lua_pushboolean(L, false);
        return 1;
    }
    lxb_dom_element_t *element = lxb_dom_interface_element(el->node);
    size_t class_len = 0;
    const lxb_char_t *class_val = lxb_dom_element_get_attribute(
        element, (const lxb_char_t *)"class", 5, &class_len
    );
    if (!class_val || class_len == 0) {
        lua_pushboolean(L, false);
        return 1;
    }

    const char *p = (const char *)class_val;
    const char *end = p + class_len;
    bool found = false;

    while (p < end) {
        while (p < end && ascii_isspace((unsigned char)*p)) p++;
        const char *word_start = p;
        while (p < end && !ascii_isspace((unsigned char)*p)) p++;
        size_t word_len = (size_t)(p - word_start);
        if (word_len == target_len && memcmp(word_start, target, target_len) == 0) {
            found = true;
            break;
        }
    }
    lua_pushboolean(L, found);
    return 1;
}

static int el_parent(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    lxb_dom_node_t *p = el->node->parent;
    while (p && p->type != LXB_DOM_NODE_TYPE_ELEMENT && p->type != LXB_DOM_NODE_TYPE_DOCUMENT) {
        p = p->parent;
    }
    if (p && p->type == LXB_DOM_NODE_TYPE_ELEMENT) {
        push_html_element_with_owner(L, p, 1);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

static int el_children(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    int child_count = 0;
    for (lxb_dom_node_t *ch = el->node->first_child; ch != NULL; ch = ch->next) {
        if (ch->type == LXB_DOM_NODE_TYPE_ELEMENT) {
            child_count++;
        }
    }

    lua_createtable(L, child_count, 0);
    luaL_setmetatable(L, HTML_ELEMENTS_MT);
    if (child_count == 0) {
        return 1;
    }

    int table_idx = lua_gettop(L);
    push_owner_doc(L, 1);
    int doc_uv_idx = lua_gettop(L);
    luaL_getmetatable(L, HTML_ELEMENT_MT);
    int el_mt_idx = lua_gettop(L);

    int count = 0;
    for (lxb_dom_node_t *ch = el->node->first_child; ch != NULL; ch = ch->next) {
        if (ch->type == LXB_DOM_NODE_TYPE_ELEMENT) {
            count++;
            push_html_element_fast(L, ch, doc_uv_idx, el_mt_idx);
            lua_rawseti(L, table_idx, count);
        }
    }
    lua_pop(L, 2); /* pop el_mt and doc_uv */
    return 1;
}

static int el_child(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    lua_Integer target_idx = luaL_checkinteger(L, 2);
    if (target_idx < 1) {
        lua_pushnil(L);
        return 1;
    }
    lua_Integer current = 0;
    for (lxb_dom_node_t *ch = el->node->first_child; ch != NULL; ch = ch->next) {
        if (ch->type == LXB_DOM_NODE_TYPE_ELEMENT) {
            current++;
            if (current == target_idx) {
                push_html_element_with_owner(L, ch, 1);
                return 1;
            }
        }
    }
    lua_pushnil(L);
    return 1;
}

static int el_children_size(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    lua_Integer count = 0;
    for (lxb_dom_node_t *ch = el->node->first_child; ch != NULL; ch = ch->next) {
        if (ch->type == LXB_DOM_NODE_TYPE_ELEMENT) {
            count++;
        }
    }
    lua_pushinteger(L, count);
    return 1;
}

static int el_next_sibling(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    lxb_dom_node_t *curr = el->node->next;
    while (curr && curr->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        curr = curr->next;
    }
    if (curr) {
        push_html_element_with_owner(L, curr, 1);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

static int el_prev_sibling(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    lxb_dom_node_t *curr = el->node->prev;
    while (curr && curr->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        curr = curr->prev;
    }
    if (curr) {
        push_html_element_with_owner(L, curr, 1);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

static int el_remove(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    lxb_dom_node_remove(el->node);
    lua_pushvalue(L, 1);
    return 1;
}

static const luaL_Reg el_methods[] = {
    {"select", el_select},
    {"selectFirst", el_select_first},
    {"select_first", el_select_first},
    {"attr", el_attr},
    {"hasAttr", el_has_attr},
    {"has_attr", el_has_attr},
    {"hasClass", el_has_class},
    {"has_class", el_has_class},
    {"parent", el_parent},
    {"children", el_children},
    {"child", el_child},
    {"childrenSize", el_children_size},
    {"children_size", el_children_size},
    {"nextElementSibling", el_next_sibling},
    {"next_sibling", el_next_sibling},
    {"previousElementSibling", el_prev_sibling},
    {"prev_sibling", el_prev_sibling},
    {"remove", el_remove},
    {NULL, NULL}
};

static int el_index(lua_State *L) {
    LuaHtmlElement *el = check_element(L, 1);
    size_t key_len = 0;
    const char *key = luaL_checklstring(L, 2, &key_len);

    lua_getmetatable(L, 1);
    lua_pushvalue(L, 2);
    lua_rawget(L, -2);
    if (!lua_isnil(L, -1)) {
        return 1;
    }
    lua_pop(L, 2);

    switch (key_len) {
        case 2:
            if (memcmp(key, "id", 2) == 0) return el_attr_impl(L, el, 1, "id", 2, false);
            break;
        case 3:
            if (memcmp(key, "src", 3) == 0) return el_attr_impl(L, el, 1, "src", 3, true);
            if (memcmp(key, "tag", 3) == 0) return el_tag_name(L);
            break;
        case 4:
            if (memcmp(key, "text", 4) == 0) return el_text(L);
            if (memcmp(key, "href", 4) == 0) return el_attr_impl(L, el, 1, "href", 4, true);
            if (memcmp(key, "html", 4) == 0) return el_html(L);
            break;
        case 7:
            if (memcmp(key, "ownText", 7) == 0) return el_own_text(L);
            if (memcmp(key, "tagName", 7) == 0) return el_tag_name(L);
            break;
        case 8:
            if (memcmp(key, "own_text", 8) == 0) return el_own_text(L);
            if (memcmp(key, "tag_name", 8) == 0) return el_tag_name(L);
            break;
        case 9:
            if (memcmp(key, "outerHtml", 9) == 0) return el_outer_html(L);
            if (memcmp(key, "className", 9) == 0) return el_attr_impl(L, el, 1, "class", 5, false);
            break;
        case 10:
            if (memcmp(key, "outer_html", 10) == 0) return el_outer_html(L);
            if (memcmp(key, "class_name", 10) == 0) return el_attr_impl(L, el, 1, "class", 5, false);
            break;
        default:
            break;
    }

    return el_attr_impl(L, el, 1, key, key_len, false);
}

/* ========================================================================= */
/*                         Elements List Methods                             */
/* ========================================================================= */

static int elements_size(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_pushinteger(L, (lua_Integer)lua_rawlen(L, 1));
    return 1;
}

static int elements_is_empty(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_pushboolean(L, lua_rawlen(L, 1) == 0);
    return 1;
}

static int elements_get(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_Integer idx = luaL_checkinteger(L, 2);
    lua_rawgeti(L, 1, idx);
    return 1;
}

static int elements_first(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_rawgeti(L, 1, 1);
    return 1;
}

static int elements_last(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_Integer len = (lua_Integer)lua_rawlen(L, 1);
    if (len > 0) {
        lua_rawgeti(L, 1, len);
    } else {
        lua_pushnil(L);
    }
    return 1;
}

static int elements_attr(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    size_t name_len = 0;
    const char *attr_name = luaL_checklstring(L, 2, &name_len);
    lua_rawgeti(L, 1, 1);
    LuaHtmlElement *el = (LuaHtmlElement *)luaL_testudata(L, -1, HTML_ELEMENT_MT);
    if (el != NULL) {
        return el_attr_impl(L, el, lua_gettop(L), attr_name, name_len, false);
    }
    lua_pop(L, 1);
    lua_pushliteral(L, "");
    return 1;
}

static int elements_text(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_Integer len = (lua_Integer)lua_rawlen(L, 1);
    luaL_Buffer b;
    luaL_buffinit(L, &b);

    for (lua_Integer i = 1; i <= len; i++) {
        lua_rawgeti(L, 1, i);
        LuaHtmlElement *el = (LuaHtmlElement *)luaL_testudata(L, -1, HTML_ELEMENT_MT);
        if (el != NULL) {
            if (i > 1 && luaL_bufflen(&b) > 0) {
                luaL_addchar(&b, ' ');
            }
            append_node_text_content(&b, el->node);
        }
        lua_pop(L, 1);
    }
    luaL_pushresult(&b);
    return 1;
}

static int elements_html(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_Integer len = (lua_Integer)lua_rawlen(L, 1);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    SerializeCtx sctx = { &b };

    for (lua_Integer i = 1; i <= len; i++) {
        lua_rawgeti(L, 1, i);
        LuaHtmlElement *el = (LuaHtmlElement *)luaL_testudata(L, -1, HTML_ELEMENT_MT);
        if (el != NULL) {
            lxb_html_serialize_deep_cb(el->node, serialize_buffer_cb, &sctx);
        }
        lua_pop(L, 1);
    }
    luaL_pushresult(&b);
    return 1;
}

static int elements_outer_html(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    lua_Integer len = (lua_Integer)lua_rawlen(L, 1);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    SerializeCtx sctx = { &b };

    for (lua_Integer i = 1; i <= len; i++) {
        lua_rawgeti(L, 1, i);
        LuaHtmlElement *el = (LuaHtmlElement *)luaL_testudata(L, -1, HTML_ELEMENT_MT);
        if (el != NULL) {
            lxb_html_serialize_tree_cb(el->node, serialize_buffer_cb, &sctx);
        }
        lua_pop(L, 1);
    }
    luaL_pushresult(&b);
    return 1;
}

static int elements_select(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    size_t css_len = 0;
    const char *css = luaL_checklstring(L, 2, &css_len);
    lua_Integer len = (lua_Integer)lua_rawlen(L, 1);

    lua_createtable(L, len > 0 ? (int)len : 0, 0);
    luaL_setmetatable(L, HTML_ELEMENTS_MT);
    if (len == 0 || css_len == 0) {
        return 1;
    }

    lxb_css_parser_t *parser = NULL;
    lxb_selectors_t *selectors = NULL;
    LuaHtmlCssCtx *cached_ctx = acquire_css_ctx(L, &parser, &selectors);
    if (parser == NULL || selectors == NULL) {
        release_css_ctx(cached_ctx, parser, selectors);
        return luaL_error(L, "html: failed to initialize css parser/selectors engine");
    }

    bool should_destroy = false;
    lxb_css_selector_list_t *list = get_or_parse_selector(
        cached_ctx, parser, css, css_len, &should_destroy
    );
    if (list == NULL) {
        release_css_ctx(cached_ctx, parser, selectors);
        return 1;
    }

    lxb_selectors_opt_set(selectors, LXB_SELECTORS_OPT_DEFAULT);

    int res_table_idx = lua_gettop(L);
    luaL_getmetatable(L, HTML_ELEMENT_MT);
    int el_mt_idx = lua_gettop(L);

    SelectCtx sctx;
    sctx.L = L;
    sctx.table_idx = res_table_idx;
    sctx.el_mt_idx = el_mt_idx;
    sctx.count = 0;
    sctx.first_only = false;
    sctx.found_node = NULL;

    for (lua_Integer i = 1; i <= len; i++) {
        lua_rawgeti(L, 1, i);
        LuaHtmlElement *el = (LuaHtmlElement *)luaL_testudata(L, -1, HTML_ELEMENT_MT);
        if (el != NULL) {
            lua_getiuservalue(L, -1, 1);
            sctx.doc_uv_idx = lua_gettop(L);
            (void)lxb_selectors_find(selectors, el->node, list, select_find_cb, &sctx);
            lua_pop(L, 1); /* pop doc_uv */
        }
        lua_pop(L, 1); /* pop element */
    }

    lua_pop(L, 1); /* pop el_mt, leaving res_table on top */

    if (should_destroy) {
        lxb_css_selector_list_destroy_memory(list);
        parser->memory = NULL;
    }
    release_css_ctx(cached_ctx, parser, selectors);
    return 1;
}

static int elements_for_each(lua_State *L) {
    luaL_checktype(L, 1, LUA_TTABLE);
    luaL_checktype(L, 2, LUA_TFUNCTION);
    lua_Integer len = (lua_Integer)lua_rawlen(L, 1);

    for (lua_Integer i = 1; i <= len; i++) {
        lua_pushvalue(L, 2);
        lua_rawgeti(L, 1, i);
        lua_pushinteger(L, i);
        lua_call(L, 2, 0);
    }
    lua_pushvalue(L, 1);
    return 1;
}

static const luaL_Reg elements_methods[] = {
    {"size", elements_size},
    {"length", elements_size},
    {"isEmpty", elements_is_empty},
    {"is_empty", elements_is_empty},
    {"get", elements_get},
    {"first", elements_first},
    {"last", elements_last},
    {"attr", elements_attr},
    {"text", elements_text},
    {"html", elements_html},
    {"outerHtml", elements_outer_html},
    {"outer_html", elements_outer_html},
    {"select", elements_select},
    {"forEach", elements_for_each},
    {"each", elements_for_each},
    {NULL, NULL}
};

/* ========================================================================= */
/*                          Global Library Functions                         */
/* ========================================================================= */

static int push_parsed_document(lua_State *L, const char *html, size_t len, const char *base) {
    lxb_html_document_t *doc = lxb_html_document_create();
    if (!doc) {
        return luaL_error(L, "html: failed to allocate html document");
    }

    lxb_status_t status = lxb_html_document_parse(doc, (const lxb_char_t *)html, len);
    if (status != LXB_STATUS_OK) {
        lxb_html_document_destroy(doc);
        return luaL_error(L, "html: failed to parse html string");
    }

    LuaHtmlDocument *ud = (LuaHtmlDocument *)lua_newuserdatauv(L, sizeof(LuaHtmlDocument), 0);
    ud->doc = doc;
    ud->base_uri = (base != NULL) ? strdup(base) : NULL;

    luaL_setmetatable(L, HTML_DOCUMENT_MT);
    return 1;
}

static int html_parse(lua_State *L) {
    size_t len = 0;
    const char *html = luaL_checklstring(L, 1, &len);
    const char *base = luaL_optstring(L, 2, NULL);
    return push_parsed_document(L, html, len, base);
}

/* Legacy NoveLA helpers: html_select(target, css) & html_select_first(target, css) */
static int html_select_common(lua_State *L, bool first_only) {
    size_t css_len = 0;
    const char *css = luaL_checklstring(L, 2, &css_len);

    LuaHtmlElement *el = (LuaHtmlElement *)luaL_testudata(L, 1, HTML_ELEMENT_MT);
    if (el != NULL) {
        return run_css_selector(L, el->node, 1, css, css_len, first_only);
    }

    LuaHtmlDocument *doc = (LuaHtmlDocument *)luaL_testudata(L, 1, HTML_DOCUMENT_MT);
    if (doc != NULL) {
        lxb_dom_node_t *root = doc->doc ? lxb_dom_interface_node(doc->doc) : NULL;
        return run_css_selector(L, root, 1, css, css_len, first_only);
    }

    size_t hlen = 0;
    const char *html = luaL_checklstring(L, 1, &hlen);
    push_parsed_document(L, html, hlen, NULL);
    int doc_idx = lua_gettop(L);
    doc = (LuaHtmlDocument *)lua_touserdata(L, doc_idx);
    lxb_dom_node_t *root = (doc && doc->doc) ? lxb_dom_interface_node(doc->doc) : NULL;
    return run_css_selector(L, root, doc_idx, css, css_len, first_only);
}

static int html_select_global(lua_State *L) {
    return html_select_common(L, false);
}

static int html_select_first_global(lua_State *L) {
    return html_select_common(L, true);
}

/* One-shot C fast path: zero userdata allocation */
static int html_attr_global(lua_State *L) {
    size_t hlen = 0, clen = 0, alen = 0;
    const char *html = luaL_checklstring(L, 1, &hlen);
    const char *css = luaL_checklstring(L, 2, &clen);
    const char *attr = luaL_checklstring(L, 3, &alen);

    if (clen == 0 || alen == 0) {
        lua_pushliteral(L, "");
        return 1;
    }

    lxb_css_parser_t *parser = NULL;
    lxb_selectors_t *selectors = NULL;
    LuaHtmlCssCtx *cached_ctx = acquire_css_ctx(L, &parser, &selectors);
    if (parser == NULL || selectors == NULL) {
        release_css_ctx(cached_ctx, parser, selectors);
        lua_pushliteral(L, "");
        return 1;
    }

    bool owned_temp = false;
    lxb_html_document_t *doc = parse_one_shot_html(cached_ctx, html, hlen, &owned_temp);
    if (doc == NULL) {
        release_css_ctx(cached_ctx, parser, selectors);
        lua_pushliteral(L, "");
        return 1;
    }

    bool should_destroy = false;
    lxb_css_selector_list_t *list = get_or_parse_selector(
        cached_ctx, parser, css, clen, &should_destroy
    );
    if (list == NULL) {
        if (owned_temp) lxb_html_document_destroy(doc);
        release_css_ctx(cached_ctx, parser, selectors);
        lua_pushliteral(L, "");
        return 1;
    }

    lxb_selectors_opt_set(selectors, LXB_SELECTORS_OPT_MATCH_FIRST);
    SelectCtx sctx;
    sctx.L = L;
    sctx.doc_uv_idx = 0;
    sctx.el_mt_idx = 0;
    sctx.table_idx = 0;
    sctx.count = 0;
    sctx.first_only = true;
    sctx.found_node = NULL;

    lxb_dom_node_t *root = lxb_dom_interface_node(doc);
    (void)lxb_selectors_find(selectors, root, list, select_find_cb, &sctx);

    if (sctx.found_node != NULL && sctx.found_node->type == LXB_DOM_NODE_TYPE_ELEMENT) {
        const char *actual_name = attr;
        size_t actual_len = alen;
        if (alen >= 4 && memcmp(attr, "abs:", 4) == 0) {
            actual_name = attr + 4;
            actual_len = alen - 4;
        }
        size_t val_len = 0;
        const lxb_char_t *val = lxb_dom_element_get_attribute(
            lxb_dom_interface_element(sctx.found_node),
            (const lxb_char_t *)actual_name,
            actual_len,
            &val_len
        );
        if (val != NULL) {
            lua_pushlstring(L, (const char *)val, val_len);
        } else {
            lua_pushliteral(L, "");
        }
    } else {
        lua_pushliteral(L, "");
    }

    if (should_destroy) {
        lxb_css_selector_list_destroy_memory(list);
        parser->memory = NULL;
    }
    if (owned_temp) lxb_html_document_destroy(doc);
    release_css_ctx(cached_ctx, parser, selectors);
    return 1;
}

typedef struct {
    luaL_Buffer *b;
    int last_char;
} HtmlTextCtx;

static void html_text_traverse(lxb_dom_node_t *node, HtmlTextCtx *ctx) {
    if (node == NULL) return;

    if (node->type == LXB_DOM_NODE_TYPE_ELEMENT) {
        lxb_tag_id_t tag = node->local_name;
        if (tag == LXB_TAG_SCRIPT || tag == LXB_TAG_STYLE ||
            tag == LXB_TAG_IFRAME || tag == LXB_TAG_NOSCRIPT) {
            return;
        }

        if (tag == LXB_TAG_BR) {
            luaL_addchar(ctx->b, '\n');
            ctx->last_char = '\n';
            return;
        }

        int is_block = (tag == LXB_TAG_P || tag == LXB_TAG_DIV ||
                        tag == LXB_TAG_H1 || tag == LXB_TAG_H2 || tag == LXB_TAG_H3 ||
                        tag == LXB_TAG_H4 || tag == LXB_TAG_H5 || tag == LXB_TAG_H6 ||
                        tag == LXB_TAG_LI || tag == LXB_TAG_TR || tag == LXB_TAG_BLOCKQUOTE);

        if (is_block && ctx->last_char != '\n' && ctx->last_char != 0) {
            luaL_addchar(ctx->b, '\n');
            ctx->last_char = '\n';
        }

        for (lxb_dom_node_t *ch = node->first_child; ch != NULL; ch = ch->next) {
            html_text_traverse(ch, ctx);
        }

        if (is_block && ctx->last_char != '\n' && ctx->last_char != 0) {
            luaL_addchar(ctx->b, '\n');
            ctx->last_char = '\n';
        }
    } else if (node->type == LXB_DOM_NODE_TYPE_TEXT) {
        lxb_dom_character_data_t *cd = lxb_dom_interface_character_data(node);
        const char *s = (const char *)cd->data.data;
        size_t len = cd->data.length;
        if (s != NULL && len > 0) {
            size_t i = 0;
            while (i < len) {
                size_t span_start = i;
                while (i < len && (unsigned char)s[i] > ' ') {
                    i++;
                }
                if (i > span_start) {
                    luaL_addlstring(ctx->b, s + span_start, i - span_start);
                    ctx->last_char = (unsigned char)s[i - 1];
                }
                if (i < len) {
                    char c = s[i];
                    if (c == '\r') {
                        i++;
                        continue;
                    }
                    if (ascii_isspace((unsigned char)c)) {
                        if (ctx->last_char != ' ' && ctx->last_char != '\n' && ctx->last_char != 0) {
                            luaL_addchar(ctx->b, ' ');
                            ctx->last_char = ' ';
                        }
                        i++;
                        while (i < len && ascii_isspace((unsigned char)s[i])) {
                            i++;
                        }
                    } else {
                        /* Non-space control byte <= ' ' */
                        luaL_addchar(ctx->b, c);
                        ctx->last_char = (unsigned char)c;
                        i++;
                    }
                }
            }
        }
    }
}

static int html_text_global(lua_State *L) {
    size_t len = 0;
    const char *html = luaL_checklstring(L, 1, &len);

    lxb_css_parser_t *parser = NULL;
    lxb_selectors_t *selectors = NULL;
    LuaHtmlCssCtx *cached_ctx = acquire_css_ctx(L, &parser, &selectors);

    bool owned_temp = false;
    lxb_html_document_t *doc = parse_one_shot_html(cached_ctx, html, len, &owned_temp);
    if (!doc) {
        release_css_ctx(cached_ctx, parser, selectors);
        lua_pushliteral(L, "");
        return 1;
    }

    luaL_Buffer b;
    luaL_buffinit(L, &b);
    HtmlTextCtx ctx = { &b, 0 };

    lxb_dom_node_t *root = doc->body ? lxb_dom_interface_node(doc->body) : lxb_dom_interface_node(doc);
    html_text_traverse(root, &ctx);

    if (owned_temp) lxb_html_document_destroy(doc);
    release_css_ctx(cached_ctx, parser, selectors);

    luaL_pushresult(&b);

    size_t res_len = 0;
    const char *res = lua_tolstring(L, -1, &res_len);
    size_t start = 0;
    while (start < res_len && (res[start] == ' ' || res[start] == '\n' || res[start] == '\r' || res[start] == '\t')) start++;
    size_t end = res_len;
    while (end > start && (res[end - 1] == ' ' || res[end - 1] == '\n' || res[end - 1] == '\r' || res[end - 1] == '\t')) end--;

    if (start > 0 || end < res_len) {
        lua_pushlstring(L, res + start, end - start);
        lua_replace(L, -2);
    }
    return 1;
}

typedef struct {
    lxb_dom_node_t **nodes;
    size_t count;
    size_t cap;
} RemoveCollector;

static lxb_status_t remove_node_cb(lxb_dom_node_t *node, lxb_css_selector_specificity_t spec, void *ctx) {
    (void)spec;
    RemoveCollector *col = (RemoveCollector *)ctx;
    if (node->type != LXB_DOM_NODE_TYPE_ELEMENT) return LXB_STATUS_OK;
    if (col->count >= col->cap) {
        size_t new_cap = col->cap == 0 ? 32 : col->cap * 2;
        lxb_dom_node_t **new_nodes = (lxb_dom_node_t **)realloc(col->nodes, new_cap * sizeof(lxb_dom_node_t *));
        if (new_nodes == NULL) return LXB_STATUS_STOP;
        col->nodes = new_nodes;
        col->cap = new_cap;
    }
    col->nodes[col->count++] = node;
    return LXB_STATUS_OK;
}

static int html_remove_global(lua_State *L) {
    size_t hlen = 0;
    const char *html = luaL_checklstring(L, 1, &hlen);
    int nargs = lua_gettop(L);

    lxb_css_parser_t *parser = NULL;
    lxb_selectors_t *selectors = NULL;
    LuaHtmlCssCtx *cached_ctx = acquire_css_ctx(L, &parser, &selectors);

    bool owned_temp = false;
    lxb_html_document_t *doc = parse_one_shot_html(cached_ctx, html, hlen, &owned_temp);
    if (!doc) {
        release_css_ctx(cached_ctx, parser, selectors);
        lua_pushvalue(L, 1);
        return 1;
    }

    if (nargs >= 2 && parser != NULL && selectors != NULL) {
        lxb_selectors_opt_set(selectors, LXB_SELECTORS_OPT_DEFAULT);
        RemoveCollector col;
        col.cap = 32;
        col.count = 0;
        col.nodes = (lxb_dom_node_t **)malloc(col.cap * sizeof(lxb_dom_node_t *));
        if (col.nodes != NULL) {
            lxb_dom_node_t *root = doc->body ? lxb_dom_interface_node(doc->body) : lxb_dom_interface_node(doc);
            for (int arg = 2; arg <= nargs; arg++) {
                if (lua_type(L, arg) != LUA_TSTRING) continue;
                size_t clen = 0;
                const char *css = lua_tolstring(L, arg, &clen);
                if (!css || clen == 0) continue;

                bool has_non_ws = false;
                for (size_t i = 0; i < clen; i++) {
                    if (!ascii_isspace((unsigned char)css[i])) {
                        has_non_ws = true;
                        break;
                    }
                }
                if (!has_non_ws) continue;

                bool should_destroy = false;
                lxb_css_selector_list_t *list = get_or_parse_selector(
                    cached_ctx, parser, css, clen, &should_destroy
                );
                if (list != NULL) {
                    col.count = 0;
                    lxb_selectors_find(selectors, root, list, remove_node_cb, &col);
                    for (size_t i = 0; i < col.count; i++) {
                        lxb_dom_node_remove(col.nodes[i]);
                    }
                    if (should_destroy) {
                        lxb_css_selector_list_destroy_memory(list);
                        parser->memory = NULL;
                    }
                }
            }
            free(col.nodes);
        }
    }

    luaL_Buffer b;
    luaL_buffinit(L, &b);
    SerializeCtx sctx = { &b };
    lxb_dom_node_t *target = doc->body ? lxb_dom_interface_node(doc->body) : lxb_dom_interface_node(doc);
    lxb_html_serialize_deep_cb(target, serialize_buffer_cb, &sctx);

    if (owned_temp) lxb_html_document_destroy(doc);
    release_css_ctx(cached_ctx, parser, selectors);
    luaL_pushresult(&b);
    return 1;
}

static int url_resolve_global(lua_State *L) {
    const char *base = luaL_checkstring(L, 1);
    size_t rel_len = 0;
    const char *rel = luaL_checklstring(L, 2, &rel_len);
    luaL_Buffer b;
    luaL_buffinit(L, &b);
    resolve_absolute_url(&b, base, rel, rel_len);
    luaL_pushresult(&b);
    return 1;
}

static bool text_contains_ci_ascii(const char *hay, size_t hay_len, const char *needle_lower, size_t needle_len) {
    if (needle_len == 0) return true;
    if (hay_len < needle_len) return false;
    for (size_t i = 0; i <= hay_len - needle_len; i++) {
        size_t j = 0;
        while (j < needle_len) {
            unsigned char hc = (unsigned char)hay[i + j];
            unsigned char nc = (unsigned char)needle_lower[j];
            if (ascii_tolower(hc) != nc) break;
            j++;
        }
        if (j == needle_len) return true;
    }
    return false;
}

static bool text_contains_bytes(const char *hay, size_t hay_len, const char *needle, size_t needle_len) {
    if (needle_len == 0) return true;
    if (hay_len < needle_len) return false;
    for (size_t i = 0; i <= hay_len - needle_len; i++) {
        if (memcmp(hay + i, needle, needle_len) == 0) return true;
    }
    return false;
}

static bool is_next_pagination_text(const char *text, size_t len) {
    if (text == NULL || len == 0) return false;
    /* Match Jsoup :contains(next) (case-insensitive) plus › (U+203A) and » (U+00BB). */
    return text_contains_ci_ascii(text, len, "next", 4) ||
           text_contains_bytes(text, len, "\xE2\x80\xBA", 3) ||
           text_contains_bytes(text, len, "\xC2\xBB", 2);
}

typedef struct {
    lxb_dom_node_t *found_node;
} DetectPaginationCtx;

static lxb_status_t detect_pagination_cb(lxb_dom_node_t *node, lxb_css_selector_specificity_t spec, void *ctx) {
    (void)spec;
    DetectPaginationCtx *pctx = (DetectPaginationCtx *)ctx;
    if (node->type != LXB_DOM_NODE_TYPE_ELEMENT) {
        return LXB_STATUS_OK;
    }

    /* Fast path: single direct text child (avoids all allocation) */
    if (node->first_child != NULL && node->first_child == node->last_child &&
        node->first_child->type == LXB_DOM_NODE_TYPE_TEXT) {
        lxb_dom_character_data_t *cd = lxb_dom_interface_character_data(node->first_child);
        if (is_next_pagination_text((const char *)cd->data.data, cd->data.length)) {
            pctx->found_node = node;
            return LXB_STATUS_STOP;
        }
        return LXB_STATUS_OK;
    }

    /* Multi-child fallback using a stack buffer first */
    char stack_buf[512];
    size_t total = 0;
    lxb_dom_node_t *cur = node->first_child;
    while (cur != NULL) {
        if (cur->type == LXB_DOM_NODE_TYPE_TEXT) {
            lxb_dom_character_data_t *cd = lxb_dom_interface_character_data(cur);
            if (cd->data.data != NULL && cd->data.length > 0) {
                if (total + cd->data.length <= sizeof(stack_buf)) {
                    memcpy(stack_buf + total, cd->data.data, cd->data.length);
                    total += cd->data.length;
                } else {
                    total = SIZE_MAX;
                    break;
                }
            }
        }
        if (cur->first_child != NULL) {
            cur = cur->first_child;
        } else {
            while (cur != node && cur->next == NULL) cur = cur->parent;
            if (cur == node) break;
            cur = cur->next;
        }
    }

    bool matched = false;
    if (total != SIZE_MAX) {
        matched = is_next_pagination_text(stack_buf, total);
    } else {
        size_t tlen = 0;
        lxb_char_t *text = lxb_dom_node_text_content(node, &tlen);
        if (text != NULL) {
            matched = is_next_pagination_text((const char *)text, tlen);
            lxb_dom_document_destroy_text(node->owner_document, text);
        }
    }

    if (matched) {
        pctx->found_node = node;
        return LXB_STATUS_STOP;
    }
    return LXB_STATUS_OK;
}

static lxb_css_selector_list_t *get_a_href_selector(
    LuaHtmlCssCtx *cached_ctx,
    lxb_css_parser_t *parser,
    bool *out_should_destroy
) {
    static const char kSelector[] = "a[href]";
    *out_should_destroy = false;

    if (cached_ctx != NULL) {
        if (cached_ctx->a_href_list != NULL) {
            return cached_ctx->a_href_list;
        }
        if (cached_ctx->a_href_mem == NULL) {
            cached_ctx->a_href_mem = lxb_css_memory_create();
            if (cached_ctx->a_href_mem == NULL ||
                lxb_css_memory_init(cached_ctx->a_href_mem, 64) != LXB_STATUS_OK) {
                if (cached_ctx->a_href_mem) {
                    lxb_css_memory_destroy(cached_ctx->a_href_mem, true);
                    cached_ctx->a_href_mem = NULL;
                }
                return NULL;
            }
        }
        parser->memory = cached_ctx->a_href_mem;
        lxb_css_selector_list_t *list = lxb_css_selectors_parse(
            parser, (const lxb_char_t *)kSelector, sizeof(kSelector) - 1
        );
        parser->memory = NULL;
        if (list != NULL && parser->status == LXB_STATUS_OK) {
            cached_ctx->a_href_list = list;
            return list;
        }
        lxb_css_memory_clean(cached_ctx->a_href_mem);
        return NULL;
    }

    lxb_css_selector_list_t *list = lxb_css_selectors_parse(
        parser, (const lxb_char_t *)kSelector, sizeof(kSelector) - 1
    );
    if (list == NULL || parser->status != LXB_STATUS_OK) {
        if (list != NULL) {
            lxb_css_selector_list_destroy_memory(list);
            parser->memory = NULL;
        }
        return NULL;
    }
    *out_should_destroy = true;
    return list;
}

static int html_detect_pagination(lua_State *L) {
    int base_idx = 0;
    const char *doc_base_uri = NULL;
    if (lua_type(L, 2) == LUA_TSTRING) {
        const char *arg2 = lua_tostring(L, 2);
        if (arg2 != NULL && arg2[0] != '\0') {
            base_idx = 2;
        }
    }

    lxb_css_parser_t *parser = NULL;
    lxb_selectors_t *selectors = NULL;
    LuaHtmlCssCtx *cached_ctx = acquire_css_ctx(L, &parser, &selectors);

    lxb_html_document_t *owned_doc = NULL;
    bool owned_temp = false;
    lxb_dom_node_t *root = NULL;

    LuaHtmlDocument *ud = (LuaHtmlDocument *)luaL_testudata(L, 1, HTML_DOCUMENT_MT);
    if (ud != NULL) {
        if (ud->doc == NULL) {
            release_css_ctx(cached_ctx, parser, selectors);
            lua_pushnil(L);
            return 1;
        }
        root = lxb_dom_interface_node(ud->doc);
        if (base_idx == 0 && ud->base_uri != NULL && ud->base_uri[0] != '\0') {
            doc_base_uri = ud->base_uri;
        }
    } else {
        const char *html = NULL;
        size_t html_len = 0;
        if (lua_istable(L, 1)) {
            lua_getfield(L, 1, "html");
            if (lua_type(L, -1) != LUA_TSTRING) {
                lua_pop(L, 1);
                lua_getfield(L, 1, "body");
            }
            if (lua_type(L, -1) != LUA_TSTRING) {
                lua_pop(L, 1);
                release_css_ctx(cached_ctx, parser, selectors);
                lua_pushnil(L);
                return 1;
            }
            html = lua_tolstring(L, -1, &html_len);
            if (base_idx == 0) {
                lua_getfield(L, 1, "url");
                if (lua_type(L, -1) != LUA_TSTRING) {
                    lua_pop(L, 1);
                    lua_getfield(L, 1, "base_url");
                }
                if (lua_type(L, -1) == LUA_TSTRING) {
                    const char *turl = lua_tostring(L, -1);
                    if (turl != NULL && turl[0] != '\0') {
                        base_idx = lua_gettop(L);
                    }
                }
                if (base_idx == 0) {
                    lua_pop(L, 1);
                }
            }
        } else if (lua_type(L, 1) == LUA_TSTRING) {
            html = lua_tolstring(L, 1, &html_len);
        } else {
            release_css_ctx(cached_ctx, parser, selectors);
            lua_pushnil(L);
            return 1;
        }

        if (html == NULL) {
            release_css_ctx(cached_ctx, parser, selectors);
            lua_pushnil(L);
            return 1;
        }

        owned_doc = parse_one_shot_html(cached_ctx, html, html_len, &owned_temp);
        if (owned_doc == NULL) {
            release_css_ctx(cached_ctx, parser, selectors);
            lua_pushnil(L);
            return 1;
        }
        root = lxb_dom_interface_node(owned_doc);
    }

    DetectPaginationCtx pctx = { NULL };
    if (parser != NULL && selectors != NULL) {
        bool should_destroy = false;
        lxb_css_selector_list_t *list = get_a_href_selector(cached_ctx, parser, &should_destroy);
        if (list != NULL) {
            lxb_selectors_opt_set(selectors, LXB_SELECTORS_OPT_DEFAULT);
            (void)lxb_selectors_find(selectors, root, list, detect_pagination_cb, &pctx);
            if (should_destroy) {
                lxb_css_selector_list_destroy_memory(list);
                parser->memory = NULL;
            }
        }
    }

    lua_createtable(L, 0, 2);
    lua_pushboolean(L, pctx.found_node != NULL ? 1 : 0);
    lua_setfield(L, -2, "hasNext");

    if (pctx.found_node != NULL) {
        size_t href_len = 0;
        const lxb_char_t *href = lxb_dom_element_get_attribute(
            lxb_dom_interface_element(pctx.found_node),
            (const lxb_char_t *)"href",
            4,
            &href_len
        );
        if (href != NULL && href_len > 0) {
            const char *s = (const char *)href;
            size_t start = 0;
            while (start < href_len && ascii_isspace((unsigned char)s[start])) start++;
            size_t end = href_len;
            while (end > start && ascii_isspace((unsigned char)s[end - 1])) end--;
            size_t trimmed_len = end - start;
            if (trimmed_len > 0) {
                const char *base_url = (base_idx > 0) ? lua_tostring(L, base_idx) : doc_base_uri;
                if (base_url != NULL && base_url[0] != '\0') {
                    luaL_Buffer b;
                    luaL_buffinit(L, &b);
                    resolve_absolute_url(&b, base_url, s + start, trimmed_len);
                    luaL_pushresult(&b);
                    lua_setfield(L, -2, "next_url");
                } else {
                    lua_pushlstring(L, s + start, trimmed_len);
                    lua_setfield(L, -2, "next_url");
                }
            }
        }
    }

    if (owned_temp && owned_doc != NULL) {
        lxb_html_document_destroy(owned_doc);
    }
    release_css_ctx(cached_ctx, parser, selectors);
    return 1;
}

static int string_call_self(lua_State *L) {
    lua_pushvalue(L, 1);
    return 1;
}

static const luaL_Reg htmllib_funcs[] = {
    {"html_parse", html_parse},
    {"parse", html_parse},
    {"html_select", html_select_global},
    {"select", html_select_global},
    {"html_select_first", html_select_first_global},
    {"selectFirst", html_select_first_global},
    {"select_first", html_select_first_global},
    {"html_attr", html_attr_global},
    {"html_text", html_text_global},
    {"html_remove", html_remove_global},
    {"url_resolve", url_resolve_global},
    {"detect_pagination", html_detect_pagination},
    {NULL, NULL}
};

/* Registration */
LUAMOD_API int luaopen_html(lua_State *L) {
    if (luaL_newmetatable(L, HTML_DOCUMENT_MT)) {
        lua_pushcfunction(L, doc_gc);
        lua_setfield(L, -2, "__gc");
        lua_pushcfunction(L, doc_html);
        lua_setfield(L, -2, "__tostring");
        lua_pushcfunction(L, doc_index);
        lua_setfield(L, -2, "__index");
        luaL_setfuncs(L, doc_methods, 0);
    }
    lua_pop(L, 1);

    if (luaL_newmetatable(L, HTML_ELEMENT_MT)) {
        lua_pushcfunction(L, el_outer_html);
        lua_setfield(L, -2, "__tostring");
        lua_pushcfunction(L, el_index);
        lua_setfield(L, -2, "__index");
        luaL_setfuncs(L, el_methods, 0);
    }
    lua_pop(L, 1);

    if (luaL_newmetatable(L, HTML_ELEMENTS_MT)) {
        lua_pushcfunction(L, elements_outer_html);
        lua_setfield(L, -2, "__tostring");
        lua_pushcfunction(L, elements_size);
        lua_setfield(L, -2, "__len");
        lua_pushvalue(L, -1);
        lua_setfield(L, -2, "__index");
        luaL_setfuncs(L, elements_methods, 0);
    }
    lua_pop(L, 1);

    lua_pushliteral(L, "");
    if (lua_getmetatable(L, -1)) {
        lua_pushcfunction(L, string_call_self);
        lua_setfield(L, -2, "__call");
        lua_pop(L, 1);
    }
    lua_pop(L, 1);

    luaL_newlib(L, htmllib_funcs);
    return 1;
}
