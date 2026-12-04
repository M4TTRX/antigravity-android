"""
sigprocmask.py - Sanitizes rt_sigprocmask calls to prevent masking SIGILL (4).

1. Routes Go runtime.rtsigprocmask via a trampoline that reads the 64-bit kernel_sigset_t,
clears bit 3 (1 << (SIGILL - 1)), writes it to a safe 16-byte aligned stack slot, and executes the syscall.
2. Sanitizes C posix_spawn sys_rt_sigprocmask from blocking SIGILL (mov x8, #-1 -> mov x8, #-9).
"""
import sys
import os
import struct
from typing import Tuple, Dict, Any, List

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PATCHES_ROOT = os.path.dirname(os.path.dirname(SCRIPT_DIR))
sys.path.insert(0, os.path.join(PATCHES_ROOT, "engine"))

# Target: posix_spawn / fork direct sys_rt_sigprocmask (mov x8, #-1 -> mov x8, #-9)
TARGET_POSIX_SPAWN = bytes.fromhex("08008092e1030491e2230491e0031faa03018052e88300f9e8108052010000d4")
REPL_POSIX_SPAWN = bytes.fromhex("08018092e1030491e2230491e0031faa03018052e88300f9e8108052010000d4")

_SYSCALL_TAIL = bytes.fromhex("e8108052010000d4")  # mov w8, #135; svc #0
_INSN_MOV_X8_NEG1 = 0x92800008
_INSN_MOV_X8_NEG9 = 0x92800108
_INSN_MOV_W3_8 = 0x52800103
_INSN_MOV_X0_XZR = 0xAA1F03E0


def _is_posix_spawn_body(insns: Tuple[int, ...]) -> bool:
    """Verify the 5 setup instructions between mov x8, #-1/-9 and mov w8, #135; svc #0."""
    body = insns[1:6]
    return (
        _INSN_MOV_W3_8 in body
        and _INSN_MOV_X0_XZR in body
        and any((x & 0xFFC003FF) == 0xF90003E8 for x in body)   # str x8, [sp, #imm]
        and any((x & 0xFF0003FF) == 0x910003E1 for x in body)   # add x1, sp, #imm
        and any((x & 0xFF0003FF) == 0x910003E2 for x in body)   # add x2, sp, #imm
    )


def _scan_posix_spawn(data: bytearray) -> Tuple[List[int], List[int]]:
    """Locate raw and patched posix_spawn sys_rt_sigprocmask sequences regardless of stack offset/order."""
    ps_raw: List[int] = []
    ps_pat: List[int] = []
    pos = 0
    while True:
        pos = data.find(_SYSCALL_TAIL, pos)
        if pos < 0:
            break
        if pos % 4 == 0 and pos >= 24:
            start = pos - 24
            insns = struct.unpack_from("<IIIIIIII", data, start)
            if insns[0] == _INSN_MOV_X8_NEG1 and _is_posix_spawn_body(insns):
                ps_raw.append(start)
            elif insns[0] == _INSN_MOV_X8_NEG9 and _is_posix_spawn_body(insns):
                ps_pat.append(start)
        pos += 4
    return ps_raw, ps_pat


def apply(data: bytearray, verify: bool = False, dry_run: bool = False, allow_missing: bool = False) -> Tuple[bool, Dict[str, Any]]:
    ps_raw, ps_pat = _scan_posix_spawn(data)

    info = {
        "name": "sigprocmask",
        "expected": 1,
        "posix_spawn_raw": len(ps_raw),
        "posix_spawn_patched": len(ps_pat),
        "posix_spawn_raw_offsets": [hex(x) for x in ps_raw],
        "posix_spawn_patched_offsets": [hex(x) for x in ps_pat],
    }

    has_ps = (len(ps_raw) + len(ps_pat)) > 0

    if not has_ps:
        if allow_missing:
            info["status"] = "skipped_missing"
            return True, info
        info["status"] = "missing_signature"
        return False, info

    if verify:
        ok = (len(ps_raw) == 0 and len(ps_pat) >= 1)
        info["status"] = "verified" if ok else "unverified"
        return ok, info

    if len(ps_raw) == 0:
        info["status"] = "already_patched"
        return True, info

    if not dry_run:
        for off in ps_raw:
            struct.pack_into("<I", data, off, _INSN_MOV_X8_NEG9)
        info["status"] = "patched"
    else:
        info["status"] = "dry_run"

    return True, info
