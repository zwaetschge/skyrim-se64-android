#!/usr/bin/env python3
"""Idempotently wires SE64-SKSE64 (src/skse/se64_skse64.h) into child-locale-driver-coop.c.

Anchors in child-locale-driver-coop.c:
  1. #include "coop/coop_client_loop64.h" -> adds #include "skse/se64_skse64.h" + static Se64SkseRuntime64 se64_skse_rt64;
  2. Both se64_coop_client_driver_on_present64(c, ...) hooks -> adds se64_skse_on_present64(&se64_skse_rt64, c, ...);
  3. dispatch_impl -> adds fast range check SE64_SKSE_IS_THUNK(target)
  4. Both se64_coop_client_driver_destroy64(...) hooks -> adds se64_skse_destroy64(&se64_skse_rt64);
"""
import argparse
import pathlib
import sys


def patch_driver(src_text: str) -> str:
    if 'se64_skse_rt64' in src_text and 'se64_skse64.h' in src_text:
        return src_text

    out = src_text

    # 1. Header + static runtime state
    inc_anchor = (
        '#include "coop/coop_client_loop64.h"\n'
        'static Se64CoopClientLoop64 se64_coop_client_loop64;'
    )
    inc_rep = (
        inc_anchor + '\n'
        '/* SE64-SKSE64 native ARM64 Papyrus/Scaleform/Plugin runtime (runtime toggle SE64_SKSE=1/0). */\n'
        '#include "skse/se64_skse64.h"\n'
        'static Se64SkseRuntime64 se64_skse_rt64;\n'
        'static void se64_skse_driver_on_present64(SeCpu*c,uint64_t now_ns){\n'
        ' if(!c||c->error!=SE_OK)return;\n'
        ' if(se64_skse_rt64.init_attempted&&!se64_skse_rt64.enabled)return;\n'
        ' SeExecutionTurn*sk_t=(SeExecutionTurn*)c->execution_context;\n'
        ' if(sk_t&&!sk_t->held&&se64_bridge_burst64){\n'
        '  if(se64_bridge_tf_burst_retake64(c))return;\n'
        ' }\n'
        ' if(sk_t&&!sk_t->held)return;\n'
        ' if(!c->dispatch)return;\n'
        ' if(sk_t&&sk_t->space){\n'
        '  c->regions=sk_t->space->regions;\n'
        '  size_t nreg=__atomic_load_n(&sk_t->space->count,__ATOMIC_ACQUIRE);\n'
        '  if(nreg>c->region_count)c->region_count=nreg;\n'
        ' }\n'
        ' se64_skse_on_present64(&se64_skse_rt64,c,now_ns);\n'
        '}'
    )
    if inc_anchor not in out:
        raise RuntimeError('Missing coop_client_loop64.h include anchor')
    out = out.replace(inc_anchor, inc_rep, 1)

    # 2. Both Present hooks (turn-bound and turn-free)
    pres_anchor = (
        'if(!rc&&!c->error&&child_after_strict_prefix){'
        'se64_coop_client_driver_on_present64(c,(uint64_t)t1.tv_sec*UINT64_C(1000000000)+(uint64_t)t1.tv_nsec);}'
    )
    pres_rep = (
        'if(!rc&&!c->error&&child_after_strict_prefix){'
        'uint64_t _skse_now_ns=(uint64_t)t1.tv_sec*UINT64_C(1000000000)+(uint64_t)t1.tv_nsec;'
        'se64_coop_client_driver_on_present64(c,_skse_now_ns);'
        'se64_skse_driver_on_present64(c,_skse_now_ns);}'
    )
    cnt_pres = out.count(pres_anchor)
    if cnt_pres < 2:
        raise RuntimeError(f'Expected >=2 Present anchors, found {cnt_pres}')
    out = out.replace(pres_anchor, pres_rep)

    # 3. dispatch_impl thunk range check
    disp_anchor = (
        'static int dispatch_impl(SeCpu *c,uint64_t target){\n'
        '    if(!child_dispatch_armed)return child_eh_dispatch_inner64(c,target);'
    )
    disp_rep = (
        'static int dispatch_impl(SeCpu *c,uint64_t target){\n'
        '    if(SE64_SKSE_IS_THUNK(target))return se64_skse_dispatch64(&se64_skse_rt64,c,target);\n'
        '    if(!child_dispatch_armed)return child_eh_dispatch_inner64(c,target);'
    )
    if disp_anchor not in out:
        raise RuntimeError('Missing dispatch_impl anchor')
    out = out.replace(disp_anchor, disp_rep, 1)

    # 4. Shutdown cleanup hooks
    d1 = 'se64_coop_client_driver_destroy64(main_guest_turn.held?&c:NULL);'
    d1_rep = 'se64_coop_client_driver_destroy64(main_guest_turn.held?&c:NULL);se64_skse_destroy64(&se64_skse_rt64);'
    if d1 not in out:
        raise RuntimeError('Missing first destroy64 anchor')
    out = out.replace(d1, d1_rep, 1)

    d2 = 'se64_coop_client_driver_destroy64(NULL);'
    d2_rep = 'se64_coop_client_driver_destroy64(NULL);\n    se64_skse_destroy64(&se64_skse_rt64);'
    if d2 not in out:
        raise RuntimeError('Missing second destroy64 anchor')
    out = out.replace(d2, d2_rep, 1)

    # 5. Wire XInput gamepad edges into SKSE Scaleform GetLastKeycode/GetLastControl
    xp_decl_anchor = 'static int child_xinput_state(void*context,uint32_t user,uint8_t out[16]){'
    if xp_decl_anchor in out:
        out = out.replace(
            xp_decl_anchor,
            'static inline void se64_skse_note_xinput_bytes64(const uint8_t out[16]);\n' + xp_decl_anchor,
            1,
        )
    xp_ret_anchor = 'se_xinput_shm_state_bytes(&state,out);return 1;'
    if xp_ret_anchor in out:
        out = out.replace(
            xp_ret_anchor,
            'se_xinput_shm_state_bytes(&state,out);se64_skse_note_xinput_bytes64(out);return 1;',
            1,
        )
    xp_di_anchor = 'if(!context)return se_dinput8_controller_state(child_input,user,out);'
    if xp_di_anchor in out:
        out = out.replace(
            xp_di_anchor,
            'if(!context){int _dr=se_dinput8_controller_state(child_input,user,out);if(_dr>0&&user==0)se64_skse_note_xinput_bytes64(out);return _dr;}',
            1,
        )

    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument('driver_c', type=pathlib.Path)
    ap.add_argument('--output', type=pathlib.Path, default=None)
    args = ap.parse_args()

    src = args.driver_c.read_text(encoding='utf-8')
    patched = patch_driver(src)
    dst = args.output if args.output is not None else args.driver_c
    dst.write_text(patched, encoding='utf-8')
    print(f'skse_driver_patch64: patched {dst} ({len(patched)} bytes)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
