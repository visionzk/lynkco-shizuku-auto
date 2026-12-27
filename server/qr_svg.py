# -*- coding: utf-8 -*-
"""
纯 Python 标准库 ISO/IEC 18004 二维码编码与极简 SVG 渲染器（零第三方依赖）：
- 字节模式（Byte Mode），纠错等级 M（约 15% 容错率），支持 Version 1–20（最多 666 UTF-8 字节）；
- 完整实现 GF(256) 本原多项式 0x11D 的 Reed-Solomon 纠错、交织、保留区掩膜、
  BCH(15,5) 格式信息、BCH(18,6) 版本信息与 8 种掩膜 ISO 罚分择优；
- 渲染含 4 模块白边静默区的单 `<path>` 矢量 SVG 与 `data:image/svg+xml;base64,...` URI。
"""
from __future__ import annotations

import base64

# (ec_per_block, g1_blocks, g1_data_cw, g2_blocks, g2_data_cw) for Error Correction Level M, Versions 1..20
_ECC_M_TABLE: tuple[tuple[int, int, int, int, int], ...] = (
    (0, 0, 0, 0, 0),  # dummy index 0
    (10, 1, 16, 0, 0),   # V1  (21x21)  total=26   data=16
    (16, 1, 28, 0, 0),   # V2  (25x25)  total=44   data=28
    (26, 1, 44, 0, 0),   # V3  (29x29)  total=70   data=44
    (18, 2, 32, 0, 0),   # V4  (33x33)  total=100  data=64
    (24, 2, 43, 0, 0),   # V5  (37x37)  total=134  data=86
    (16, 4, 27, 0, 0),   # V6  (41x41)  total=172  data=108
    (18, 4, 31, 0, 0),   # V7  (45x45)  total=196  data=124
    (22, 2, 38, 2, 39),  # V8  (49x49)  total=242  data=154
    (22, 3, 36, 2, 37),  # V9  (53x53)  total=292  data=182
    (26, 4, 43, 1, 44),  # V10 (57x57)  total=346  data=216
    (30, 1, 50, 4, 51),  # V11 (61x61)  total=404  data=254
    (22, 6, 36, 2, 37),  # V12 (65x65)  total=466  data=290
    (22, 8, 37, 1, 38),  # V13 (69x69)  total=532  data=334
    (24, 4, 40, 5, 41),  # V14 (73x73)  total=581  data=365
    (24, 5, 41, 5, 42),  # V15 (77x77)  total=655  data=415
    (28, 7, 45, 3, 46),  # V16 (81x81)  total=733  data=453
    (28, 10, 46, 1, 47), # V17 (85x85)  total=815  data=507
    (26, 9, 43, 4, 44),  # V18 (89x89)  total=901  data=563
    (26, 3, 44, 11, 45), # V19 (93x93)  total=991  data=627
    (26, 3, 41, 13, 42), # V20 (97x97)  total=1085 data=669
)

# Alignment pattern center coordinates for Versions 1..20 (ISO/IEC 18004 Table E.1)
_ALIGNMENT_CENTERS: tuple[tuple[int, ...], ...] = (
    (),
    (),
    (6, 18),
    (6, 22),
    (6, 26),
    (6, 30),
    (6, 34),
    (6, 22, 38),
    (6, 24, 42),
    (6, 26, 46),
    (6, 28, 50),
    (6, 30, 54),
    (6, 32, 58),
    (6, 34, 62),
    (6, 26, 46, 66),
    (6, 26, 48, 70),
    (6, 26, 50, 74),
    (6, 30, 54, 78),
    (6, 30, 56, 82),
    (6, 30, 58, 86),
    (6, 34, 62, 90),
)

_MAX_VERSION = 20
_QUIET_ZONE = 4

# Precompute GF(256) exp/log tables for primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D)
_GF_EXP = [0] * 512
_GF_LOG = [0] * 256
_x = 1
for _i in range(255):
    _GF_EXP[_i] = _x
    _GF_LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _GF_EXP[_i] = _GF_EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]]


def _rs_generator(degree: int) -> list[int]:
    poly = [1]
    for i in range(degree):
        root = _GF_EXP[i]
        nxt = [0] * (len(poly) + 1)
        for j, coef in enumerate(poly):
            nxt[j] ^= coef
            nxt[j + 1] ^= _gf_mul(coef, root)
        poly = nxt
    return poly


def _rs_compute_remainder(data: bytes | list[int], ec_len: int) -> list[int]:
    gen = _rs_generator(ec_len)
    rem = [0] * ec_len
    for b in data:
        factor = b ^ rem[0]
        rem = rem[1:] + [0]
        if factor != 0:
            for i in range(ec_len):
                rem[i] ^= _gf_mul(gen[i + 1], factor)
    return rem


def _format_bits_level_m(mask: int) -> int:
    """计算 Level M（二进制 00）+ 掩膜编号（0..7）的 BCH(15,5) 格式信息并异或 0x5412。"""
    data = (0 << 3) | (mask & 0x07)  # Level M indicator = 0b00
    v = data << 10
    for i in range(4, -1, -1):
        if v & (1 << (i + 10)):
            v ^= 0x537 << i
    return ((data << 10) | (v & 0x3FF)) ^ 0x5412


def _version_bits(version: int) -> int:
    """计算 Version 7..40 的 BCH(18,6) 版本信息。"""
    v = version << 12
    for i in range(5, -1, -1):
        if v & (1 << (i + 12)):
            v ^= 0x1F25 << i
    return (version << 12) | (v & 0xFFF)


def _select_version(byte_len: int) -> int:
    for ver in range(1, _MAX_VERSION + 1):
        _, g1_b, g1_d, g2_b, g2_d = _ECC_M_TABLE[ver]
        total_data_cw = g1_b * g1_d + g2_b * g2_d
        cc_bits = 8 if ver <= 9 else 16
        header_bits = 4 + cc_bits
        max_bytes = (total_data_cw * 8 - header_bits) // 8
        if byte_len <= max_bytes:
            return ver
    raise ValueError(f"二维码数据过长（{byte_len} 字节，Level M Version 1–20 上限 666 字节）")


def _encode_data_codewords(payload: bytes, version: int) -> list[int]:
    _, g1_b, g1_d, g2_b, g2_d = _ECC_M_TABLE[version]
    total_data_cw = g1_b * g1_d + g2_b * g2_d
    cc_bits = 8 if version <= 9 else 16

    bits: list[int] = []

    def push_bits(val: int, length: int) -> None:
        for i in range(length - 1, -1, -1):
            bits.append((val >> i) & 1)

    push_bits(0b0100, 4)  # Byte mode indicator
    push_bits(len(payload), cc_bits)
    for b in payload:
        push_bits(b, 8)

    cap_bits = total_data_cw * 8
    term_len = min(4, cap_bits - len(bits))
    push_bits(0, term_len)
    while len(bits) % 8 != 0:
        bits.append(0)

    cw: list[int] = []
    for i in range(0, len(bits), 8):
        byte_val = 0
        for j in range(8):
            byte_val = (byte_val << 1) | bits[i + j]
        cw.append(byte_val)

    pad_bytes = (0xEC, 0x11)
    idx = 0
    while len(cw) < total_data_cw:
        cw.append(pad_bytes[idx & 1])
        idx += 1
    return cw


def _interleave_codewords(data_cw: list[int], version: int) -> list[int]:
    ec_len, g1_b, g1_d, g2_b, g2_d = _ECC_M_TABLE[version]
    data_blocks: list[list[int]] = []
    ec_blocks: list[list[int]] = []
    offset = 0
    for _ in range(g1_b):
        blk = data_cw[offset : offset + g1_d]
        data_blocks.append(blk)
        ec_blocks.append(_rs_compute_remainder(blk, ec_len))
        offset += g1_d
    for _ in range(g2_b):
        blk = data_cw[offset : offset + g2_d]
        data_blocks.append(blk)
        ec_blocks.append(_rs_compute_remainder(blk, ec_len))
        offset += g2_d

    out: list[int] = []
    max_data = max(len(b) for b in data_blocks)
    for i in range(max_data):
        for blk in data_blocks:
            if i < len(blk):
                out.append(blk[i])
    for i in range(ec_len):
        for ec in ec_blocks:
            out.append(ec[i])
    return out


def _build_base_matrix(version: int) -> tuple[list[list[bool]], list[list[bool]]]:
    size = 17 + 4 * version
    modules = [[False] * size for _ in range(size)]
    is_func = [[False] * size for _ in range(size)]

    def set_func(r: int, c: int, dark: bool) -> None:
        if 0 <= r < size and 0 <= c < size:
            modules[r][c] = dark
            is_func[r][c] = True

    def place_finder(top: int, left: int) -> None:
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                r, c = top + dr, left + dc
                if not (0 <= r < size and 0 <= c < size):
                    continue
                in_box = 0 <= dr <= 6 and 0 <= dc <= 6
                if in_box:
                    dark = (
                        dr in (0, 6)
                        or dc in (0, 6)
                        or (2 <= dr <= 4 and 2 <= dc <= 4)
                    )
                else:
                    dark = False
                set_func(r, c, dark)

    place_finder(0, 0)
    place_finder(0, size - 7)
    place_finder(size - 7, 0)

    # Timing patterns
    for i in range(8, size - 8):
        dark = (i % 2) == 0
        set_func(6, i, dark)
        set_func(i, 6, dark)

    # Alignment patterns
    centers = _ALIGNMENT_CENTERS[version]
    for cy in centers:
        for cx in centers:
            if (
                (cy <= 8 and cx <= 8)
                or (cy <= 8 and cx >= size - 9)
                or (cy >= size - 9 and cx <= 8)
            ):
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    dark = max(abs(dr), abs(dc)) in (0, 2)
                    set_func(cy + dr, cx + dc, dark)

    # Dark module
    set_func(size - 8, 8, True)

    # Reserve format info areas
    for i in range(9):
        if i != 6:
            set_func(8, i, False)
            set_func(i, 8, False)
    for i in range(8):
        set_func(8, size - 1 - i, False)
    for i in range(7):
        set_func(size - 1 - i, 8, False)

    # Place version info for Version >= 7
    if version >= 7:
        vbits = _version_bits(version)
        for i in range(18):
            dark = bool((vbits >> i) & 1)
            r = i // 3
            c = size - 11 + (i % 3)
            set_func(r, c, dark)
            set_func(c, r, dark)

    return modules, is_func


def _place_codewords(
    modules: list[list[bool]],
    is_func: list[list[bool]],
    all_cw: list[int],
) -> None:
    size = len(modules)
    bit_stream: list[bool] = []
    for byte_val in all_cw:
        for i in range(7, -1, -1):
            bit_stream.append(bool((byte_val >> i) & 1))

    idx = 0
    total_bits = len(bit_stream)
    upward = True
    col = size - 1
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for r in rows:
            for dc in (0, -1):
                c = col + dc
                if not is_func[r][c]:
                    if idx < total_bits:
                        modules[r][c] = bit_stream[idx]
                        idx += 1
                    else:
                        modules[r][c] = False
        upward = not upward
        col -= 2


def _apply_format_bits(modules: list[list[bool]], mask: int) -> None:
    size = len(modules)
    fmt = _format_bits_level_m(mask)
    for i in range(15):
        dark = bool((fmt >> i) & 1)
        # Copy 1: top-left around finder
        if i <= 5:
            modules[i][8] = dark
        elif i == 6:
            modules[7][8] = dark
        elif i == 7:
            modules[8][8] = dark
        elif i == 8:
            modules[8][7] = dark
        else:
            modules[8][14 - i] = dark

        # Copy 2: bottom-left vertical & top-right horizontal
        if i <= 6:
            modules[size - 1 - i][8] = dark
        else:
            modules[8][size - 15 + i] = dark


def _mask_condition(mask: int, r: int, c: int) -> bool:
    if mask == 0:
        return (r + c) % 2 == 0
    if mask == 1:
        return r % 2 == 0
    if mask == 2:
        return c % 3 == 0
    if mask == 3:
        return (r + c) % 3 == 0
    if mask == 4:
        return ((r // 2) + (c // 3)) % 2 == 0
    if mask == 5:
        return ((r * c) % 2 + (r * c) % 3) == 0
    if mask == 6:
        return (((r * c) % 2 + (r * c) % 3) % 2) == 0
    return (((r + c) % 2 + (r * c) % 3) % 2) == 0


def _penalty_score(modules: list[list[bool]]) -> int:
    size = len(modules)
    score = 0

    # Rule 1: runs of 5+ identical modules in rows/cols
    for is_row in (True, False):
        for i in range(size):
            run_color = modules[i][0] if is_row else modules[0][i]
            run_len = 1
            for j in range(1, size):
                val = modules[i][j] if is_row else modules[j][i]
                if val == run_color:
                    run_len += 1
                else:
                    if run_len >= 5:
                        score += 3 + (run_len - 5)
                    run_color = val
                    run_len = 1
            if run_len >= 5:
                score += 3 + (run_len - 5)

    # Rule 2: 2x2 blocks of identical color
    for r in range(size - 1):
        row0 = modules[r]
        row1 = modules[r + 1]
        for c in range(size - 1):
            v = row0[c]
            if v == row0[c + 1] and v == row1[c] and v == row1[c + 1]:
                score += 3

    # Rule 3: finder-like 1:1:3:1:1 patterns
    pat1 = (True, False, True, True, True, False, True, False, False, False, False)
    pat2 = (False, False, False, False, True, False, True, True, True, False, True)
    for r in range(size):
        row = modules[r]
        for c in range(size - 10):
            seg = tuple(row[c : c + 11])
            if seg == pat1 or seg == pat2:
                score += 40
    for c in range(size):
        for r in range(size - 10):
            seg = tuple(modules[r + k][c] for k in range(11))
            if seg == pat1 or seg == pat2:
                score += 40

    # Rule 4: dark/light module balance
    dark_count = sum(1 for row in modules for cell in row if cell)
    total = size * size
    pct = (dark_count * 100) / total
    steps = abs(int(pct) - 50) // 5
    score += steps * 10
    return score


def encode_qr_matrix(text: str) -> list[list[bool]]:
    """将 UTF-8 字符串编码为 ISO/IEC 18004 QR 布尔矩阵（True=黑块）。"""
    if not isinstance(text, str) or not text:
        raise ValueError("二维码内容不能为空")
    payload = text.encode("utf-8")
    version = _select_version(len(payload))
    data_cw = _encode_data_codewords(payload, version)
    all_cw = _interleave_codewords(data_cw, version)

    base_modules, is_func = _build_base_matrix(version)
    _place_codewords(base_modules, is_func, all_cw)

    size = len(base_modules)
    best_score: int | None = None
    best_matrix: list[list[bool]] = base_modules

    for mask in range(8):
        cand = [row[:] for row in base_modules]
        for r in range(size):
            for c in range(size):
                if not is_func[r][c] and _mask_condition(mask, r, c):
                    cand[r][c] = not cand[r][c]
        _apply_format_bits(cand, mask)
        sc = _penalty_score(cand)
        if best_score is None or sc < best_score:
            best_score = sc
            best_matrix = cand
    return best_matrix


def render_qr_svg(text: str, *, scale: int = 4) -> str:
    """将文本编码为含 4 模块白边静默区的单路径矢量 `<svg>` 字符串。"""
    matrix = encode_qr_matrix(text)
    mod_size = len(matrix)
    dim = mod_size + _QUIET_ZONE * 2
    px = max(1, int(scale)) * dim

    path_parts: list[str] = []
    for r, row in enumerate(matrix):
        y = r + _QUIET_ZONE
        c = 0
        while c < mod_size:
            if row[c]:
                start = c
                while c < mod_size and row[c]:
                    c += 1
                width = c - start
                path_parts.append(f"M{start + _QUIET_ZONE},{y}h{width}v1h-{width}z")
            else:
                c += 1
    d = "".join(path_parts)
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {dim} {dim}" '
        f'width="{px}" height="{px}" shape-rendering="crispEdges">'
        f'<rect width="100%" height="100%" fill="#ffffff"/>'
        f'<path d="{d}" fill="#000000"/></svg>'
    )


def render_qr_data_uri(text: str, *, scale: int = 4) -> str:
    """返回可直接绑定 `<img src="...">` 的 Base64 SVG Data URI（CSP `img-src data:` 兼容）。"""
    svg = render_qr_svg(text, scale=scale)
    encoded = base64.b64encode(svg.encode("utf-8")).decode("ascii")
    return f"data:image/svg+xml;base64,{encoded}"
