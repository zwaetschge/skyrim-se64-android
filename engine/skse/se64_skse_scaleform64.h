/* SE64-SKSE64 Scaleform (_global.skse) Injection & UI::menuMap Wrapping
 *
 * Implements:
 *   - Guest MemoryManager::Allocate persistent slab + mock HOST bump arena
 *   - _global.skse creation with version = {major:2, minor:2, beta:6, releaseIdx:72}
 *     plus all 15 SkyUI/SKSE64 ActionScript 2 methods via GFxFunctionHandler thunk
 *   - UI::menuMap (UI + 0x128) entry creator wrapping + live IMenu::uiMovie injection
 *
 * Pure C11, zero external dependencies beyond se64_skse_offsets64.h & se64_skse_storage64.h.
 */
#ifndef SE64_SKSE_SCALEFORM64_H
#define SE64_SKSE_SCALEFORM64_H

#include "se64_skse_offsets64.h"
#include "se64_skse_storage64.h"
#include <stdio.h>
#include <string.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
    SE64_SKSE_GFX_ARENA_BLOCK_SZ = 524288u,
    SE64_SKSE_GFX_MAX_METHODS    = 16u
};

typedef enum Se64SkseGfxMethodId64 {
    SE64_SKSE_GFXM_LOG                      = 1,
    SE64_SKSE_GFXM_ALLOW_TEXT_INPUT         = 2,
    SE64_SKSE_GFXM_SEND_MOD_EVENT           = 3,
    SE64_SKSE_GFXM_REQ_ACTIVE_PLAYER_FX     = 4,
    SE64_SKSE_GFXM_EXTEND_DATA              = 5,
    SE64_SKSE_GFXM_EXTEND_FORM              = 6,
    SE64_SKSE_GFXM_FORCE_CONTAINER_CAT      = 7,
    SE64_SKSE_GFXM_ENABLE_MAP_WHEEL         = 8,
    SE64_SKSE_GFXM_SHOW_ON_MAP              = 9,
    SE64_SKSE_GFXM_STORE_INDICES            = 10,
    SE64_SKSE_GFXM_LOAD_INDICES             = 11,
    SE64_SKSE_GFXM_GET_MAPPED_KEY           = 12,
    SE64_SKSE_GFXM_START_REMAP_MODE         = 13,
    SE64_SKSE_GFXM_GET_LAST_CONTROL         = 14,
    SE64_SKSE_GFXM_GET_LAST_KEYCODE         = 15
} Se64SkseGfxMethodId64;

typedef struct Se64SkseMenuWrapSlot64 {
    uint8_t  used;
    char     name[64];
    uint64_t orig_create_fn;
    uint8_t  last_open;
    uint64_t injected_movie;
} Se64SkseMenuWrapSlot64;

#define SE64_SKSE_MAX_INTERN_FS 64u
typedef struct Se64SkseInternFs64 {
    char     name[64];
    uint64_t bs_va;
} Se64SkseInternFs64;

typedef struct Se64SkseScaleformCtx64 {
    /* Persistent guest bump arena (allocated via MemoryManager::Allocate) */
    uint64_t guest_arena_base;
    uint32_t guest_arena_cap;
    uint32_t guest_arena_pos;

    /* sksefast: reusable 16-byte NiUpdateData + interned BSFixedString cache (eliminates per-frame arena leak + ctor/dtor/_stricmp storm) */
    uint64_t           intern_arena_base;
    uint64_t           upd_ctx_va;
    Se64SkseInternFs64 intern_fs[SE64_SKSE_MAX_INTERN_FS];
    uint32_t           intern_fs_count;

    /* Guest GFxFunctionHandler vtable & object */
    uint64_t gfx_handler_vtbl_va;
    uint64_t gfx_handler_obj_va;

    /* Menu creator wrap slots & menuMap tracking */
    Se64SkseMenuWrapSlot64 menu_slots[SE64_SKSE_MAX_MENU_SLOTS];
    uint32_t               menu_slot_count;
    uint8_t                menumap_wrapped;

    /* Back-reference to shared storage (not owned) */
    Se64SkseStorageStore64 *storage;
} Se64SkseScaleformCtx64;

/* Allocate bytes in persistent guest arena (16-byte aligned). Zero-initialized. */
static inline uint64_t se64_skse_guest_arena_alloc64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c, size_t size
) {
    if (!sf || !c || c->error != SE_OK || size == 0u) return 0u;
    size_t aligned = (size + 15u) & ~(size_t)15u;
    if (sf->guest_arena_base == 0u ||
        sf->guest_arena_pos + aligned > sf->guest_arena_cap) {
        size_t blk_sz = aligned > SE64_SKSE_GFX_ARENA_BLOCK_SZ
            ? aligned : (size_t)SE64_SKSE_GFX_ARENA_BLOCK_SZ;
        Se64CoopWin64Call64 call;
        memset(&call, 0, sizeof(call));
        call.va        = SE64_SKSE_VA_MEMORY_ALLOCATE;
        call.arg_count = 4u;
        call.iargs[0]  = SE64_SKSE_VA_MEMORY_MANAGER;
        call.iargs[1]  = (uint64_t)blk_sz;
        call.iargs[2]  = 16u;
        call.iargs[3]  = 1u;
        uint64_t blk = 0u;
        int rc = se64_coop_guest_call64(c, &call, &blk);
        if (rc != SE64_WH_OK || blk == 0u) return 0u;
        /* Zero-fill block first 64 bytes lazily per alloc below */
        sf->guest_arena_base = blk;
        sf->guest_arena_cap  = (uint32_t)blk_sz;
        sf->guest_arena_pos  = 0u;
    }
    uint64_t out = sf->guest_arena_base + (uint64_t)sf->guest_arena_pos;
    sf->guest_arena_pos += (uint32_t)aligned;
    for (size_t i = 0u; i < aligned; i += 4u) {
        (void)se64_coop_try_store_u32(c, out + (uint64_t)i, 0u);
    }
    return out;
}

static inline uint64_t se64_skse_guest_alloc_str64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c, const char *s
) {
    if (!s) s = "";
    size_t len = strlen(s) + 1u;
    uint64_t va = se64_skse_guest_arena_alloc64(sf, c, len);
    if (!va) return 0u;
    if (!se64_skse_write_bytes64(c, va, s, len)) return 0u;
    return va;
}

static inline int se64_skse_gfx_read_string64(
    SeCpu *c, uint64_t gfxval_va, char *out, size_t out_sz
) {
    if (!out || !out_sz) return -1;
    out[0] = '\0';
    uint32_t tp = 0u;
    uint64_t sptr = 0u;
    if (!se64_wh_try_load_u32(c, gfxval_va + SE64_SKSE_OFF_GFXV_TYPE, &tp) ||
        !se64_wh_try_load_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_VALUE, &sptr)) {
        return -1;
    }
    uint32_t base_tp = tp & 0x0fu;
    if (base_tp != SE64_SKSE_GFXV_VT_STRING || !sptr) return -1;
    if (tp & SE64_SKSE_GFXV_VT_MANAGED_BIT) {
        /* Managed string stores char** */
        uint64_t real_ptr = 0u;
        if (!se64_wh_try_load_u64(c, sptr, &real_ptr)) return -1;
        sptr = real_ptr;
    }
    return se64_skse_read_cstr64(c, sptr, out, out_sz);
}

static inline double se64_skse_gfx_read_number64(SeCpu *c, uint64_t gfxval_va, double def_val) {
    uint32_t tp = 0u;
    uint64_t raw = 0u;
    if (!se64_wh_try_load_u32(c, gfxval_va + SE64_SKSE_OFF_GFXV_TYPE, &tp) ||
        !se64_wh_try_load_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_VALUE, &raw)) {
        return def_val;
    }
    uint32_t base_tp = tp & 0x0fu;
    if (base_tp == SE64_SKSE_GFXV_VT_NUMBER) {
        double d = 0.0;
        memcpy(&d, &raw, 8u);
        return d;
    }
    if (base_tp == SE64_SKSE_GFXV_VT_BOOLEAN) {
        return (raw & 0xffu) ? 1.0 : 0.0;
    }
    return def_val;
}

static inline int se64_skse_gfx_write_number64(SeCpu *c, uint64_t gfxval_va, double val) {
    uint64_t bits = 0u;
    memcpy(&bits, &val, 8u);
    return se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_OBJ_IFACE, 0u) &&
           se64_coop_try_store_u32(c, gfxval_va + SE64_SKSE_OFF_GFXV_TYPE, SE64_SKSE_GFXV_VT_NUMBER) &&
           se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_VALUE, bits);
}

static inline int se64_skse_gfx_write_bool64(SeCpu *c, uint64_t gfxval_va, int b) {
    return se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_OBJ_IFACE, 0u) &&
           se64_coop_try_store_u32(c, gfxval_va + SE64_SKSE_OFF_GFXV_TYPE, SE64_SKSE_GFXV_VT_BOOLEAN) &&
           se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_VALUE, b ? 1u : 0u);
}

static inline int se64_skse_gfx_write_string64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c, uint64_t gfxval_va, const char *s
) {
    uint64_t sva = se64_skse_guest_alloc_str64(sf, c, s ? s : "");
    if (!sva) return 0;
    return se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_OBJ_IFACE, 0u) &&
           se64_coop_try_store_u32(c, gfxval_va + SE64_SKSE_OFF_GFXV_TYPE, SE64_SKSE_GFXV_VT_STRING) &&
           se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_VALUE, sva);
}

static inline void se64_skse_gfx_release_val64(SeCpu *c, uint64_t gfxval_va) {
    uint32_t tp = 0u;
    uint64_t iface = 0u, val = 0u;
    if (!se64_wh_try_load_u32(c, gfxval_va + SE64_SKSE_OFF_GFXV_TYPE, &tp)) return;
    if ((tp & SE64_SKSE_GFXV_VT_MANAGED_BIT) == 0u) return;
    if (!se64_wh_try_load_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_OBJ_IFACE, &iface) || !iface) return;
    if (!se64_wh_try_load_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_VALUE, &val)) return;
    Se64CoopWin64Call64 call;
    memset(&call, 0, sizeof(call));
    call.va        = SE64_SKSE_VA_GFX_OBJ_RELEASE;
    call.arg_count = 3u;
    call.iargs[0]  = iface;
    call.iargs[1]  = gfxval_va;
    call.iargs[2]  = val;
    (void)se64_coop_guest_call64(c, &call, NULL);
    (void)se64_coop_try_store_u32(c, gfxval_va + SE64_SKSE_OFF_GFXV_TYPE, 0u);
    (void)se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_OBJ_IFACE, 0u);
    (void)se64_coop_try_store_u64(c, gfxval_va + SE64_SKSE_OFF_GFXV_VALUE, 0u);
}

static inline int se64_skse_gfx_set_member64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c,
    uint64_t obj_va, const char *member_name, uint64_t val_va
) {
    uint64_t iface = 0u, obj_data = 0u;
    uint32_t obj_type = 0u;
    if (!se64_wh_try_load_u64(c, obj_va + SE64_SKSE_OFF_GFXV_OBJ_IFACE, &iface) || !iface) return -1;
    if (!se64_wh_try_load_u32(c, obj_va + SE64_SKSE_OFF_GFXV_TYPE, &obj_type)) return -1;
    if (!se64_wh_try_load_u64(c, obj_va + SE64_SKSE_OFF_GFXV_VALUE, &obj_data)) return -1;
    uint64_t name_va = se64_skse_guest_alloc_str64(sf, c, member_name);
    if (!name_va) return -1;
    uint8_t is_do = ((obj_type & 0x8fu) == SE64_SKSE_GFXV_VT_DISPLAYOBJECT) ? 1u : 0u;

    Se64CoopWin64Call64 call;
    memset(&call, 0, sizeof(call));
    call.va        = SE64_SKSE_VA_GFX_SET_MEMBER;
    call.arg_count = 5u;
    call.iargs[0]  = iface;
    call.iargs[1]  = obj_data;
    call.iargs[2]  = name_va;
    call.iargs[3]  = val_va;
    call.iargs[4]  = (uint64_t)is_do;
    uint64_t ret = 0u;
    int rc = se64_coop_guest_call64(c, &call, &ret);
    return (rc == SE64_WH_OK && (ret & 0xffu)) ? 0 : -1;
}

static inline int se64_skse_scaleform_ensure_handler64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c
) {
    if (!sf || !c || c->error != SE_OK) return -1;
    if (sf->gfx_handler_vtbl_va && sf->gfx_handler_obj_va) return 0;

    /* GFxFunctionHandler vtable: slot[0] dtor, slot[1] Call(handler, Params*) */
    uint64_t vtbl = se64_skse_guest_arena_alloc64(sf, c, 16u);
    uint64_t obj  = se64_skse_guest_arena_alloc64(sf, c, 16u);
    if (!vtbl || !obj) return -1;

    if (!se64_coop_try_store_u64(c, vtbl + 0u, SE64_SKSE_THUNK_GFX_FN_DTOR) ||
        !se64_coop_try_store_u64(c, vtbl + 8u, SE64_SKSE_THUNK_GFX_FN_CALL) ||
        !se64_coop_try_store_u64(c, obj + 0u, vtbl) ||
        !se64_coop_try_store_u32(c, obj + 8u, 1000u)) {
        return -1;
    }
    sf->gfx_handler_vtbl_va = vtbl;
    sf->gfx_handler_obj_va  = obj;
    return 0;
}

static inline int se64_skse_gfx_bind_method64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c,
    uint64_t movie_va, uint64_t movie_vtbl, uint64_t skse_obj_va,
    const char *method_name, uint32_t method_id
) {
    uint64_t create_fn_va = 0u;
    if (!se64_wh_try_load_u64(c, movie_vtbl + SE64_SKSE_VT_GFX_CREATE_FUNCTION, &create_fn_va) ||
        !create_fn_va) {
        return -1;
    }
    uint64_t fn_val_va = se64_skse_guest_arena_alloc64(sf, c, SE64_SKSE_SIZE_GFXVALUE);
    if (!fn_val_va) return -1;

    Se64CoopWin64Call64 call;
    memset(&call, 0, sizeof(call));
    call.va        = create_fn_va;
    call.arg_count = 4u;
    call.iargs[0]  = movie_va;
    call.iargs[1]  = fn_val_va;
    call.iargs[2]  = sf->gfx_handler_obj_va;
    call.iargs[3]  = (uint64_t)method_id;
    int rc = se64_coop_guest_call64(c, &call, NULL);
    int s_rc = (rc == SE64_WH_OK)
        ? se64_skse_gfx_set_member64(sf, c, skse_obj_va, method_name, fn_val_va)
        : -1;
    se64_skse_gfx_release_val64(c, fn_val_va);
    return s_rc;
}

/* Inject `_global.skse` into an active GFxMovieView instance. Returns 0 on success. */
static inline int se64_skse_scaleform_inject_movie64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c, uint64_t movie_va
) {
    if (!sf || !c || c->error != SE_OK || !movie_va) return -1;
    uint64_t movie_vtbl = 0u;
    if (!se64_wh_try_load_u64(c, movie_va, &movie_vtbl) || !movie_vtbl) return -1;
    if (se64_skse_scaleform_ensure_handler64(sf, c) != 0) return -1;

    uint64_t create_obj_fn = 0u, set_var_fn = 0u, get_var_fn = 0u;
    if (!se64_wh_try_load_u64(c, movie_vtbl + SE64_SKSE_VT_GFX_CREATE_OBJECT, &create_obj_fn) ||
        !se64_wh_try_load_u64(c, movie_vtbl + SE64_SKSE_VT_GFX_SET_VARIABLE, &set_var_fn) ||
        !se64_wh_try_load_u64(c, movie_vtbl + SE64_SKSE_VT_GFX_GET_VARIABLE, &get_var_fn) ||
        !create_obj_fn || !set_var_fn || !get_var_fn) {
        return -1;
    }

    uint64_t skse_obj_va = se64_skse_guest_arena_alloc64(sf, c, SE64_SKSE_SIZE_GFXVALUE);
    uint64_t ver_obj_va  = se64_skse_guest_arena_alloc64(sf, c, SE64_SKSE_SIZE_GFXVALUE);
    uint64_t tmp_val_va  = se64_skse_guest_arena_alloc64(sf, c, SE64_SKSE_SIZE_GFXVALUE);
    uint64_t g_skse_str  = se64_skse_guest_alloc_str64(sf, c, "_global.skse");
    if (!skse_obj_va || !ver_obj_va || !tmp_val_va || !g_skse_str) return -1;

    /* Create _global.skse & _global.skse.version objects */
    Se64CoopWin64Call64 call;
    memset(&call, 0, sizeof(call));
    call.va        = create_obj_fn;
    call.arg_count = 3u;
    call.iargs[0]  = movie_va;
    call.iargs[1]  = skse_obj_va;
    call.iargs[2]  = 0u;
    if (se64_coop_guest_call64(c, &call, NULL) != SE64_WH_OK) return -1;

    call.iargs[1]  = ver_obj_va;
    if (se64_coop_guest_call64(c, &call, NULL) != SE64_WH_OK) {
        se64_skse_gfx_release_val64(c, skse_obj_va);
        return -1;
    }

    /* Populate version: {major: 2, minor: 2, beta: 6, releaseIdx: 72} */
    (void)se64_skse_gfx_write_number64(c, tmp_val_va, 2.0);
    (void)se64_skse_gfx_set_member64(sf, c, ver_obj_va, "major", tmp_val_va);
    (void)se64_skse_gfx_set_member64(sf, c, ver_obj_va, "minor", tmp_val_va);
    (void)se64_skse_gfx_write_number64(c, tmp_val_va, 6.0);
    (void)se64_skse_gfx_set_member64(sf, c, ver_obj_va, "beta", tmp_val_va);
    (void)se64_skse_gfx_write_number64(c, tmp_val_va, 72.0);
    (void)se64_skse_gfx_set_member64(sf, c, ver_obj_va, "releaseIdx", tmp_val_va);
    (void)se64_skse_gfx_set_member64(sf, c, skse_obj_va, "version", ver_obj_va);

    /* Bind all 15 SkyUI / SKSE64 Scaleform functions */
    static const struct { const char *name; uint32_t id; } kMethods[15] = {
        { "Log",                        SE64_SKSE_GFXM_LOG },
        { "AllowTextInput",             SE64_SKSE_GFXM_ALLOW_TEXT_INPUT },
        { "SendModEvent",               SE64_SKSE_GFXM_SEND_MOD_EVENT },
        { "RequestActivePlayerEffects", SE64_SKSE_GFXM_REQ_ACTIVE_PLAYER_FX },
        { "ExtendData",                 SE64_SKSE_GFXM_EXTEND_DATA },
        { "ExtendForm",                 SE64_SKSE_GFXM_EXTEND_FORM },
        { "ForceContainerCategorization", SE64_SKSE_GFXM_FORCE_CONTAINER_CAT },
        { "EnableMapMenuMouseWheel",    SE64_SKSE_GFXM_ENABLE_MAP_WHEEL },
        { "ShowOnMap",                  SE64_SKSE_GFXM_SHOW_ON_MAP },
        { "StoreIndices",               SE64_SKSE_GFXM_STORE_INDICES },
        { "LoadIndices",                SE64_SKSE_GFXM_LOAD_INDICES },
        { "GetMappedKey",               SE64_SKSE_GFXM_GET_MAPPED_KEY },
        { "StartRemapMode",             SE64_SKSE_GFXM_START_REMAP_MODE },
        { "GetLastControl",             SE64_SKSE_GFXM_GET_LAST_CONTROL },
        { "GetLastKeycode",             SE64_SKSE_GFXM_GET_LAST_KEYCODE }
    };
    for (int i = 0; i < 15; ++i) {
        (void)se64_skse_gfx_bind_method64(sf, c, movie_va, movie_vtbl, skse_obj_va,
                                          kMethods[i].name, kMethods[i].id);
    }

    /* SetVariable(movie, "_global.skse", &skse_obj, SV_Normal=0) */
    memset(&call, 0, sizeof(call));
    call.va        = set_var_fn;
    call.arg_count = 4u;
    call.iargs[0]  = movie_va;
    call.iargs[1]  = g_skse_str;
    call.iargs[2]  = skse_obj_va;
    call.iargs[3]  = 0u;
    int set_rc = se64_coop_guest_call64(c, &call, NULL);

    se64_skse_gfx_release_val64(c, ver_obj_va);
    se64_skse_gfx_release_val64(c, skse_obj_va);
    return (set_rc == SE64_WH_OK) ? 0 : -1;
}

/* Walk UI::menuMap, wrap entry->createFunc, and inject _global.skse into any active movies. */
static inline int se64_skse_scaleform_wrap_menumap64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c
) {
    if (!sf || !c || c->error != SE_OK) return -1;
    uint64_t ui_va = 0u;
    if (!se64_wh_try_load_u64(c, SE64_SKSE_VA_UI, &ui_va) || !ui_va) return 0;

    uint64_t map_va = ui_va + SE64_SKSE_OFF_UI_MENUMAP;
    uint32_t cap = 0u;
    uint64_t sentinel = 0u, entries = 0u;
    if (!se64_wh_try_load_u32(c, map_va + SE64_SKSE_OFF_HASHMAP_CAP, &cap) ||
        !se64_wh_try_load_u64(c, map_va + SE64_SKSE_OFF_HASHMAP_SENTINEL, &sentinel) ||
        !se64_wh_try_load_u64(c, map_va + SE64_SKSE_OFF_HASHMAP_ENTRIES, &entries)) {
        return -1;
    }
    if (!entries || cap == 0u || cap > 4096u) return 0;

    for (uint32_t i = 0u; i < cap; ++i) {
        uint64_t e_va = entries + (uint64_t)i * SE64_SKSE_STRIDE_MENUMAP_ENTRY;
        uint64_t next = 0u, key_cstr = 0u, inst_va = 0u, create_fn = 0u;
        if (!se64_wh_try_load_u64(c, e_va + 0x18u, &next) || next == 0u) continue;
        if (!se64_wh_try_load_u64(c, e_va + 0x00u, &key_cstr) || !key_cstr) continue;
        (void)se64_wh_try_load_u64(c, e_va + 0x08u, &inst_va);
        (void)se64_wh_try_load_u64(c, e_va + 0x10u, &create_fn);

        char mname[64];
        if (se64_skse_read_cstr64(c, key_cstr, mname, sizeof(mname)) <= 0) continue;

        /* Find or allocate slot for this menu */
        int slot_idx = -1;
        for (uint32_t s = 0u; s < sf->menu_slot_count; ++s) {
            if (se64_skse_strcasecmp64(sf->menu_slots[s].name, mname) == 0) {
                slot_idx = (int)s;
                break;
            }
        }
        if (slot_idx < 0 && sf->menu_slot_count < SE64_SKSE_MAX_MENU_SLOTS) {
            slot_idx = (int)sf->menu_slot_count++;
            Se64SkseMenuWrapSlot64 *slot = &sf->menu_slots[slot_idx];
            memset(slot, 0, sizeof(*slot));
            slot->used = 1u;
            snprintf(slot->name, sizeof(slot->name), "%s", mname);
        }

        if (slot_idx >= 0) {
            Se64SkseMenuWrapSlot64 *slot = &sf->menu_slots[slot_idx];
            uint64_t thunk_va = SE64_SKSE_THUNK_MENU_CREATE_BASE +
                                (uint64_t)slot_idx * SE64_SKSE_THUNK_MENU_CREATE_STEP;
            if (create_fn != 0u && create_fn != thunk_va && !SE64_SKSE_IS_THUNK(create_fn)) {
                slot->orig_create_fn = create_fn;
                (void)se64_coop_try_store_u64(c, e_va + 0x10u, thunk_va);
            }
            if (inst_va != 0u) {
                uint64_t movie_va = 0u;
                if (se64_wh_try_load_u64(c, inst_va + SE64_SKSE_OFF_IMENU_MOVIE, &movie_va) &&
                    movie_va != 0u && movie_va != slot->injected_movie) {
                    if (se64_skse_scaleform_inject_movie64(sf, c, movie_va) == 0) {
                        slot->injected_movie = movie_va;
                    }
                }
            }
        }
    }
    sf->menumap_wrapped = 1u;
    return 0;
}

/* SKSE64 InputManager::GetMappedKey + InputMap::GamepadMaskToKeycode parity (Odin 3 2026-11-25: the Scaleform and
 * Papyrus GetMappedKey returned -1, so SkyUI drew "???" / no button art). Layout verified on the live process:
 * ControlMap* @0x1430fee10 -> InputContext* [18] @+0x60 -> per device (0 kbd, 1 mouse, 2 gamepad, 3 virtual)
 * BSTArray<UserEventMapping> stride 0x18 {data@0, size@0x10} -> mapping stride 0x18 {BSFixedString eventID@0,
 * int32 inputKey@8}. Returns the raw inputKey or 0xFF. */
static inline uint32_t se64_skse_controlmap_lookup64(SeCpu *c, const char *name, uint32_t device, uint32_t context) {
    if (!name || !name[0] || device > 3u || context >= SE64_SKSE_CONTROLMAP_NUM_CONTEXTS) return 0xFFu;
    uint64_t cm = 0u, ctx = 0u, data = 0u; uint32_t size = 0u;
    if (!se64_wh_try_load_u64(c, SE64_SKSE_VA_CONTROL_MAP, &cm) || !cm) return 0xFFu;
    if (!se64_wh_try_load_u64(c, cm + SE64_SKSE_OFF_CONTROLMAP_CONTEXTS + 8u * context, &ctx) || !ctx) return 0xFFu;
    const uint64_t arr = ctx + 0x18u * device;
    if (!se64_wh_try_load_u64(c, arr, &data) || !data || !se64_wh_try_load_u32(c, arr + 0x10u, &size) || size > 512u) return 0xFFu;
    for (uint32_t k = 0u; k < size; ++k) {
        uint64_t ev = 0u; uint32_t key = 0u; char nm[64];
        const uint64_t e = data + 0x18u * (uint64_t)k;
        if (!se64_wh_try_load_u64(c, e, &ev) || !ev || se64_skse_read_cstr64(c, ev, nm, sizeof nm) <= 0) continue;
        { const char *x = nm, *y = name; while (*x && *y && (*x | 0x20) == (*y | 0x20)) { ++x; ++y; } if (*x || *y) continue; }
        if (!se64_wh_try_load_u32(c, e + 8u, &key)) return 0xFFu;
        return key;
    }
    return 0xFFu;
}
static inline int32_t se64_skse_mapped_keycode64(uint32_t key, uint32_t device) {
    if (key == 0xFFu) return -1;
    if (device == 1u) return (int32_t)key + 256;                       /* kMacro_MouseButtonOffset */
    if (device == 2u) {
        switch (key) {                                                  /* GamepadMaskToKeycode */
            case 0x0001u: return 266; case 0x0002u: return 267; case 0x0004u: return 268; case 0x0008u: return 269;
            case 0x0010u: return 270; case 0x0020u: return 271; case 0x0040u: return 272; case 0x0080u: return 273;
            case 0x0100u: return 274; case 0x0200u: return 275; case 0x1000u: return 276; case 0x2000u: return 277;
            case 0x4000u: return 278; case 0x8000u: return 279; case 0x0009u: return 280; case 0x000au: return 281;
            default: return -1;
        }
    }
    return (int32_t)key;
}
static inline uint32_t se64_skse_keycode_to_gamepad_mask64(int32_t kc) {
    switch (kc) {
        case 266: return 0x0001u; case 267: return 0x0002u; case 268: return 0x0004u; case 269: return 0x0008u;
        case 270: return 0x0010u; case 271: return 0x0020u; case 272: return 0x0040u; case 273: return 0x0080u;
        case 274: return 0x0100u; case 275: return 0x0200u; case 276: return 0x1000u; case 277: return 0x2000u;
        case 278: return 0x4000u; case 279: return 0x8000u; case 280: return 0x0009u; case 281: return 0x000au;
        default: return 0xFFu;
    }
}
static inline int se64_skse_controlmap_revlookup64(
    SeCpu *c, uint32_t key, uint32_t device, uint32_t context, char *out, size_t out_sz
) {
    if (!out || !out_sz || key == 0xFFu || device > 3u || context >= SE64_SKSE_CONTROLMAP_NUM_CONTEXTS) return 0;
    uint64_t cm = 0u, ctx = 0u, data = 0u; uint32_t size = 0u;
    if (!se64_wh_try_load_u64(c, SE64_SKSE_VA_CONTROL_MAP, &cm) || !cm) return 0;
    if (!se64_wh_try_load_u64(c, cm + SE64_SKSE_OFF_CONTROLMAP_CONTEXTS + 8u * context, &ctx) || !ctx) return 0;
    const uint64_t arr = ctx + 0x18u * device;
    if (!se64_wh_try_load_u64(c, arr, &data) || !data || !se64_wh_try_load_u32(c, arr + 0x10u, &size) || size > 512u) return 0;
    for (uint32_t k = 0u; k < size; ++k) {
        uint64_t ev = 0u; uint32_t ek = 0u;
        const uint64_t e = data + 0x18u * (uint64_t)k;
        if (!se64_wh_try_load_u32(c, e + 8u, &ek) || ek != key) continue;
        if (!se64_wh_try_load_u64(c, e, &ev) || !ev) continue;
        if (se64_skse_read_cstr64(c, ev, out, out_sz) > 0 && out[0]) return 1;
    }
    return 0;
}

/* Process-wide last gamepad/keyboard SKSE keycode edges (no _Thread_local: Gate G2 compliant). */
static int32_t  se64_skse_last_down_kc64 = 0;
static int32_t  se64_skse_last_up_kc64   = 0;
static uint32_t se64_skse_last_xpad_bits64 = 0u;

static inline int32_t se64_skse_xpad_bit_to_kc64(uint32_t mask) {
    /* Bits 0..15: XINPUT wButtons; 16=LT, 17=RT.
     * Prioritize BACK (0x0020=271) & START (0x0010=270) ahead of stick/dpad so
     * SkyUI ContainerMenu/InventoryMenu switchTab (271) is never masked. */
    static const struct { uint32_t bit; int32_t kc; } kMap[16] = {
        { 0x0020u, 271 }, { 0x0010u, 270 },                                      /* BACK START */
        { 0x1000u, 276 }, { 0x2000u, 277 }, { 0x4000u, 278 }, { 0x8000u, 279 }, /* A B X Y */
        { 0x0100u, 274 }, { 0x0200u, 275 }, { 0x0040u, 272 }, { 0x0080u, 273 }, /* LB RB L3 R3 */
        { 0x0001u, 266 }, { 0x0002u, 267 }, { 0x0004u, 268 }, { 0x0008u, 269 }, /* DPAD U D L R */
        { (1u << 16), 280 }, { (1u << 17), 281 }                                 /* LT RT */
    };
    for (unsigned i = 0u; i < 16u; ++i) {
        if (mask & kMap[i].bit) return kMap[i].kc;
    }
    return -1;
}

static inline void se64_skse_note_xinput_bytes64(const uint8_t out[16]) {
    if (!out) return;
    /* Track digital XInput buttons + analog triggers only (never analog stick noise,
     * which otherwise overwrites last_down_kc64 with 266..269 when releasing a stick
     * before pressing Select/Back 271 in SkyUI containers). */
    uint32_t bits = (uint32_t)out[4] | ((uint32_t)out[5] << 8);
    if (out[6] >= 30u) bits |= (1u << 16);
    if (out[7] >= 30u) bits |= (1u << 17);
    uint32_t prev = __atomic_exchange_n(&se64_skse_last_xpad_bits64, bits, __ATOMIC_ACQ_REL);
    uint32_t pressed  = bits & ~prev;
    uint32_t released = prev & ~bits;
    if (pressed) {
        int32_t kc = se64_skse_xpad_bit_to_kc64(pressed);
        if (kc > 0) __atomic_store_n(&se64_skse_last_down_kc64, kc, __ATOMIC_RELEASE);
    }
    if (released) {
        int32_t kc = se64_skse_xpad_bit_to_kc64(released);
        if (kc > 0) __atomic_store_n(&se64_skse_last_up_kc64, kc, __ATOMIC_RELEASE);
    }
}

static inline int se64_skse_scaleform_handle_gfx_call64(Se64SkseScaleformCtx64 *sf, SeCpu *c) {
    /* Win64: RCX = this (GFxFunctionHandler*), RDX = Params* */
    uint64_t params_va = c->r[2];
    uint64_t retval_va = 0u, args_va = 0u, udata = 0u;
    uint32_t argc = 0u;
    (void)se64_wh_try_load_u64(c, params_va + SE64_SKSE_OFF_GFXP_RETVAL, &retval_va);
    (void)se64_wh_try_load_u64(c, params_va + SE64_SKSE_OFF_GFXP_ARGS, &args_va);
    (void)se64_wh_try_load_u32(c, params_va + SE64_SKSE_OFF_GFXP_ARG_COUNT, &argc);
    (void)se64_wh_try_load_u64(c, params_va + SE64_SKSE_OFF_GFXP_USER_DATA, &udata);

    Se64SkseStorageStore64 *st = sf ? sf->storage : NULL;
    uint32_t mid = (uint32_t)udata;

    switch (mid) {
        case SE64_SKSE_GFXM_LOG: {
            char msg[512];
            if (argc >= 1u && args_va &&
                se64_skse_gfx_read_string64(c, args_va, msg, sizeof(msg)) >= 0) {
                fprintf(stderr, "[SE64-SKSE Scaleform] %s\n", msg);
            }
            break;
        }
        case SE64_SKSE_GFXM_ALLOW_TEXT_INPUT: {
            /* Update UI text input or accept gracefully */
            if (retval_va) (void)se64_skse_gfx_write_bool64(c, retval_va, 1);
            break;
        }
        case SE64_SKSE_GFXM_SEND_MOD_EVENT: {
            if (st && argc >= 1u && args_va) {
                char ev_name[SE64_SKSE_STOR_MAX_KEY] = {0};
                char str_arg[256] = {0};
                double num_arg = 0.0;
                uint32_t fid_arg = 0u;
                (void)se64_skse_gfx_read_string64(c, args_va + 0u * SE64_SKSE_SIZE_GFXVALUE, ev_name, sizeof(ev_name));
                if (argc >= 2u) {
                    (void)se64_skse_gfx_read_string64(c, args_va + 1u * SE64_SKSE_SIZE_GFXVALUE, str_arg, sizeof(str_arg));
                }
                if (argc >= 3u) {
                    num_arg = se64_skse_gfx_read_number64(c, args_va + 2u * SE64_SKSE_SIZE_GFXVALUE, 0.0);
                }
                if (argc >= 4u) {
                    fid_arg = (uint32_t)se64_skse_gfx_read_number64(c, args_va + 3u * SE64_SKSE_SIZE_GFXVALUE, 0.0);
                }
                if (ev_name[0]) {
                    Se64SkseEventArg64 a[4];
                    memset(a, 0, sizeof(a));
                    a[0].type = 3u; a[0].s_val = ev_name;
                    a[1].type = 3u; a[1].s_val = str_arg;
                    a[2].type = 2u; a[2].f_val = (float)num_arg;
                    a[3].type = 4u; a[3].form_val = fid_arg;
                    pthread_mutex_lock(&st->mu);
                    for (uint32_t i = 0u; i < SE64_SKSE_STOR_MAX_LISTENERS; ++i) {
                        const Se64SkseListener64 *l = &st->listeners[i];
                        if (!l->used) continue;
                        if (l->kind != SE64_SKSE_LISTEN_MODEV && l->kind != SE64_SKSE_LISTEN_MODEV_FORM) continue;
                        if (se64_skse_strcasecmp64(l->filter, ev_name) != 0) continue;
                        const char *cb = l->callback[0] ? l->callback : ev_name;
                        if (l->kind == SE64_SKSE_LISTEN_MODEV) {
                            se64_skse_queue_push_unlocked64(st, l->vm_handle, 0u, 0, l->script_name, cb, a, 4u);
                        } else {
                            se64_skse_queue_push_unlocked64(st, 0u, l->form_id, 1, l->script_name, cb, a, 4u);
                        }
                    }
                    pthread_mutex_unlock(&st->mu);
                }
            }
            break;
        }
        case SE64_SKSE_GFXM_STORE_INDICES: {
            if (st && argc >= 2u && args_va) {
                char key[SE64_SKSE_STOR_MAX_KEY] = {0};
                if (se64_skse_gfx_read_string64(c, args_va, key, sizeof(key)) >= 0) {
                    /* Store numeric scalar marker for SkyUI saved column state */
                    int32_t v = (int32_t)se64_skse_gfx_read_number64(c, args_va + SE64_SKSE_SIZE_GFXVALUE, 0.0);
                    (void)se64_skse_stor_set_int64(st, NULL, 0u, key, v);
                }
            }
            break;
        }
        case SE64_SKSE_GFXM_LOAD_INDICES: {
            if (retval_va) (void)se64_skse_gfx_write_bool64(c, retval_va, 1);
            break;
        }
        case SE64_SKSE_GFXM_GET_LAST_CONTROL: {
            if (retval_va) {
                int is_down = (argc >= 1u && args_va) ? (se64_skse_gfx_read_number64(c, args_va, 1.0) != 0.0) : 1;
                int32_t kc = __atomic_load_n(is_down ? &se64_skse_last_down_kc64 : &se64_skse_last_up_kc64, __ATOMIC_ACQUIRE);
                char ctrl_buf[64] = {0};
                if (kc >= 266 && kc <= 281) {
                    uint32_t mask = se64_skse_keycode_to_gamepad_mask64(kc);
                    static const uint32_t kCtxs[4] = { 3u, 4u, 1u, 0u }; /* ItemMenu, Inventory, MenuMode, Gameplay */
                    for (unsigned ci = 0u; ci < 4u && !ctrl_buf[0]; ++ci) {
                        (void)se64_skse_controlmap_revlookup64(c, mask, 2u, kCtxs[ci], ctrl_buf, sizeof(ctrl_buf));
                    }
                } else if (kc >= 1 && kc <= 255) {
                    static const uint32_t kCtxs[4] = { 3u, 4u, 1u, 0u };
                    for (unsigned ci = 0u; ci < 4u && !ctrl_buf[0]; ++ci) {
                        (void)se64_skse_controlmap_revlookup64(c, (uint32_t)kc, 0u, kCtxs[ci], ctrl_buf, sizeof(ctrl_buf));
                    }
                }
                const char *ctrl = ctrl_buf[0] ? ctrl_buf : ((st && st->last_control[0]) ? st->last_control : "");
                (void)se64_skse_gfx_write_string64(sf, c, retval_va, ctrl);
            }
            break;
        }
        case SE64_SKSE_GFXM_GET_LAST_KEYCODE: {
            if (retval_va) {
                int is_down = (argc >= 1u && args_va) ? (se64_skse_gfx_read_number64(c, args_va, 1.0) != 0.0) : 1;
                uint32_t cur_bits = __atomic_load_n(&se64_skse_last_xpad_bits64, __ATOMIC_ACQUIRE);
                int32_t kc = __atomic_load_n(is_down ? &se64_skse_last_down_kc64 : &se64_skse_last_up_kc64, __ATOMIC_ACQUIRE);
                if (is_down && cur_bits) {
                    /* If a digital button is actively held right now (especially BACK=0x0020 -> 271),
                     * prefer its live keycode when single-pressed or if edge tracking was empty/stale. */
                    int32_t live_kc = se64_skse_xpad_bit_to_kc64(cur_bits);
                    if (live_kc > 0 && (kc <= 0 || (cur_bits & (cur_bits - 1u)) == 0u || (cur_bits & 0x0020u))) {
                        kc = live_kc;
                    }
                }
                if (kc <= 0 && st && st->last_keycode > 0u) kc = (int32_t)st->last_keycode;
                if (kc <= 0) kc = 0; /* Never return -1: collides with SkyUI unbound key sentinel (-1) */
                {
                    static unsigned gfx_kc_logs;
                    if (gfx_kc_logs < 16u) {
                        uint32_t atp = 0u;
                        if (argc >= 1u && args_va) (void)se64_wh_try_load_u32(c, args_va + SE64_SKSE_OFF_GFXV_TYPE, &atp);
                        fprintf(stderr, "skse_gfx_lastkc idx=%u is_down=%d kc=%d cur_bits=0x%x arg_tp=0x%x argc=%u\n",
                                gfx_kc_logs, is_down, (int)kc, (unsigned)cur_bits, (unsigned)atp, (unsigned)argc);
                        ++gfx_kc_logs;
                    }
                }
                (void)se64_skse_gfx_write_number64(c, retval_va, (double)kc);
            }
            break;
        }
        case SE64_SKSE_GFXM_GET_MAPPED_KEY: {
            /* skse.GetMappedKey(name, deviceType, contextIdx) */
            int32_t out = -1;
            char nm[64];
            if (argc >= 3u && args_va && se64_skse_gfx_read_string64(c, args_va, nm, sizeof nm) >= 0) {
                const uint32_t dev = (uint32_t)se64_skse_gfx_read_number64(c, args_va + SE64_SKSE_SIZE_GFXVALUE, 0.0);
                const uint32_t ctx = (uint32_t)se64_skse_gfx_read_number64(c, args_va + 2u * SE64_SKSE_SIZE_GFXVALUE, 0.0);
                out = se64_skse_mapped_keycode64(se64_skse_controlmap_lookup64(c, nm, dev, ctx), dev);
            }
            if (retval_va) (void)se64_skse_gfx_write_number64(c, retval_va, (double)out);
            break;
        }
        default: {
            if (retval_va) (void)se64_skse_gfx_write_bool64(c, retval_va, 0);
            break;
        }
    }

    /* Pop return address */
    uint64_t ret_rip = 0u;
    if (!se64_wh_try_load_u64(c, c->r[4], &ret_rip)) return -1;
    c->r[4] += 8u;
    c->r[0] = 0u;
    c->rip = ret_rip;
    return 0;
}

static inline int se64_skse_scaleform_handle_thunk64(
    Se64SkseScaleformCtx64 *sf, SeCpu *c, uint64_t target
) {
    if (!sf || !c) return -1;
    if (target == SE64_SKSE_THUNK_GFX_FN_CALL) {
        return se64_skse_scaleform_handle_gfx_call64(sf, c);
    }
    if (target == SE64_SKSE_THUNK_GFX_FN_DTOR) {
        uint64_t ret_rip = 0u;
        if (!se64_wh_try_load_u64(c, c->r[4], &ret_rip)) return -1;
        c->r[4] += 8u;
        c->r[0] = c->r[1];
        c->rip = ret_rip;
        return 0;
    }
    if (target >= SE64_SKSE_THUNK_MENU_CREATE_BASE &&
        target < SE64_SKSE_THUNK_MENU_CREATE_END) {
        uint64_t idx = (target - SE64_SKSE_THUNK_MENU_CREATE_BASE) / SE64_SKSE_THUNK_MENU_CREATE_STEP;
        if (idx >= sf->menu_slot_count || !sf->menu_slots[idx].used ||
            !sf->menu_slots[idx].orig_create_fn) {
            return -1;
        }
        /* Pop guest caller return address first; call original createFunc -> IMENU* in RAX */
        uint64_t caller_rip = 0u;
        if (!se64_wh_try_load_u64(c, c->r[4], &caller_rip)) return -1;
        c->r[4] += 8u;

        Se64CoopWin64Call64 call;
        memset(&call, 0, sizeof(call));
        call.va        = sf->menu_slots[idx].orig_create_fn;
        call.arg_count = 0u;
        uint64_t imenu_va = 0u;
        int rc = se64_coop_guest_call64(c, &call, &imenu_va);
        if (rc == SE64_WH_OK && imenu_va != 0u) {
            uint64_t movie_va = 0u;
            /* Always inject on fresh menu creation: MemoryManager often reuses a closed
             * menu's GFxMovieView address, so skipping when movie_va == injected_movie
             * leaves reopened menus (chests/inventory) without _global.skse. */
            if (se64_wh_try_load_u64(c, imenu_va + SE64_SKSE_OFF_IMENU_MOVIE, &movie_va) &&
                movie_va != 0u) {
                if (se64_skse_scaleform_inject_movie64(sf, c, movie_va) == 0) {
                    sf->menu_slots[idx].injected_movie = movie_va;
                }
            }
        }
        c->r[0] = imenu_va;
        c->rip = caller_rip;
        return 0;
    }
    return -1;
}

#ifdef __cplusplus
}
#endif

#endif /* SE64_SKSE_SCALEFORM64_H */
