"""Minimal pure-Python ISO/IEC 18004 QR code encoder (Byte mode, EC level M, versions 1..10).

Zero external dependencies so Windows cloud patch zips work without adding pip packages.
"""
from __future__ import annotations

# (total_codewords, ec_per_block, group1_blocks, group1_data, group2_blocks, group2_data, alignments)
_VERSIONS_M: dict[int, tuple[int, int, int, int, int, int, tuple[int, ...]]] = {
    1: (26, 10, 1, 16, 0, 0, ()),
    2: (44, 16, 1, 28, 0, 0, (6, 18)),
    3: (70, 26, 1, 44, 0, 0, (6, 22)),
    4: (100, 18, 2, 32, 0, 0, (6, 26)),
    5: (134, 24, 2, 43, 0, 0, (6, 30)),
    6: (172, 16, 4, 27, 0, 0, (6, 34)),
    7: (196, 18, 4, 31, 0, 0, (6, 22, 38)),
    8: (242, 22, 2, 38, 2, 39, (6, 24, 42)),
    9: (292, 22, 3, 36, 2, 37, (6, 26, 46)),
    10: (346, 26, 4, 43, 1, 44, (6, 28, 50)),
}


def _gf_tables() -> tuple[list[int], list[int]]:
    exp = [0] * 512
    log = [0] * 256
    x = 1
    for i in range(255):
        exp[i] = x
        log[x] = i
        x <<= 1
        if x & 0x100:
            x ^= 0x11D
    for i in range(255, 512):
        exp[i] = exp[i - 255]
    return exp, log


_GF_EXP, _GF_LOG = _gf_tables()


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]]


def _rs_gen(degree: int) -> list[int]:
    poly = [1]
    for i in range(degree):
        root = _GF_EXP[i]
        nxt = [0] * (len(poly) + 1)
        for j, c in enumerate(poly):
            nxt[j] ^= c
            nxt[j + 1] ^= _gf_mul(c, root)
        poly = nxt
    return poly


def _rs_remainder(data: list[int], degree: int) -> list[int]:
    gen = _rs_gen(degree)
    res = [0] * degree
    for b in data:
        factor = b ^ res[0]
        res = res[1:] + [0]
        if factor:
            for i in range(degree):
                res[i] ^= _gf_mul(gen[i + 1], factor)
    return res


def _pick_version(nbytes: int) -> int:
    for ver in range(1, 11):
        _, _, g1_b, g1_d, g2_b, g2_d, _ = _VERSIONS_M[ver]
        data_cw = g1_b * g1_d + g2_b * g2_d
        count_bits = 8 if ver < 10 else 16
        needed_bits = 4 + count_bits + nbytes * 8
        if needed_bits <= data_cw * 8:
            return ver
    raise ValueError(f"QR payload too large ({nbytes} bytes > v10-M capacity)")


def _encode_codewords(payload: bytes, ver: int) -> list[int]:
    _, ec_len, g1_b, g1_d, g2_b, g2_d, _ = _VERSIONS_M[ver]
    data_cw = g1_b * g1_d + g2_b * g2_d
    bits: list[int] = []

    def push(val: int, width: int) -> None:
        for shift in range(width - 1, -1, -1):
            bits.append((val >> shift) & 1)

    push(0b0100, 4)  # Byte mode
    push(len(payload), 8 if ver < 10 else 16)
    for byte in payload:
        push(byte, 8)
    cap_bits = data_cw * 8
    bits.extend([0] * min(4, cap_bits - len(bits)))
    while len(bits) % 8:
        bits.append(0)
    cw = [sum(bits[i + k] << (7 - k) for k in range(8)) for i in range(0, len(bits), 8)]
    pad_bytes = (0xEC, 0x11)
    idx = 0
    while len(cw) < data_cw:
        cw.append(pad_bytes[idx & 1])
        idx += 1

    blocks_data: list[list[int]] = []
    blocks_ec: list[list[int]] = []
    pos = 0
    for count, length in ((g1_b, g1_d), (g2_b, g2_d)):
        for _ in range(count):
            blk = cw[pos : pos + length]
            pos += length
            blocks_data.append(blk)
            blocks_ec.append(_rs_remainder(blk, ec_len))

    out: list[int] = []
    max_data = max(len(b) for b in blocks_data)
    for i in range(max_data):
        for blk in blocks_data:
            if i < len(blk):
                out.append(blk[i])
    for i in range(ec_len):
        for ec in blocks_ec:
            out.append(ec[i])
    return out


def _build_template(ver: int) -> tuple[list[list[bool]], list[list[bool]]]:
    n = 17 + 4 * ver
    grid = [[False] * n for _ in range(n)]
    func = [[False] * n for _ in range(n)]

    def put(r: int, c: int, dark: bool) -> None:
        if 0 <= r < n and 0 <= c < n:
            grid[r][c] = dark
            func[r][c] = True

    def finder(r0: int, c0: int) -> None:
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                r, c = r0 + dr, c0 + dc
                if not (0 <= r < n and 0 <= c < n):
                    continue
                if dr in (-1, 7) or dc in (-1, 7):
                    dark = False
                elif dr in (0, 6) or dc in (0, 6):
                    dark = True
                elif 2 <= dr <= 4 and 2 <= dc <= 4:
                    dark = True
                else:
                    dark = False
                put(r, c, dark)

    finder(0, 0)
    finder(0, n - 7)
    finder(n - 7, 0)

    centers = _VERSIONS_M[ver][6]
    for cr in centers:
        for cc in centers:
            if func[cr][cc]:
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    dark = max(abs(dr), abs(dc)) != 1
                    put(cr + dr, cc + dc, dark)

    for i in range(8, n - 8):
        put(6, i, (i & 1) == 0)
        put(i, 6, (i & 1) == 0)

    put(4 * ver + 9, 8, True)  # dark module

    # Reserve format info areas
    for r, c in _format_coords_1(n) + _format_coords_2(n):
        func[r][c] = True

    # Version info for v >= 7 (18-bit BCH(18, 6))
    if ver >= 7:
        vinfo = _version_bits(ver)
        for i in range(18):
            bit = ((vinfo >> i) & 1) == 1
            r_tr, c_tr = i // 3, n - 11 + (i % 3)
            r_bl, c_bl = n - 11 + (i % 3), i // 3
            put(r_tr, c_tr, bit)
            put(r_bl, c_bl, bit)

    return grid, func


def _format_coords_1(n: int) -> list[tuple[int, int]]:
    return [
        (8, 0), (8, 1), (8, 2), (8, 3), (8, 4), (8, 5), (8, 7), (8, 8),
        (7, 8), (5, 8), (4, 8), (3, 8), (2, 8), (1, 8), (0, 8),
    ]


def _format_coords_2(n: int) -> list[tuple[int, int]]:
    return [
        (n - 1, 8), (n - 2, 8), (n - 3, 8), (n - 4, 8), (n - 5, 8), (n - 6, 8), (n - 7, 8),
        (8, n - 8), (8, n - 7), (8, n - 6), (8, n - 5), (8, n - 4), (8, n - 3), (8, n - 2), (8, n - 1),
    ]


def _format_bits(mask: int) -> int:
    data = (0b00 << 3) | mask  # EC level M = 00
    rem = data << 10
    for shift in range(4, -1, -1):
        if rem & (1 << (shift + 10)):
            rem ^= 0x537 << shift
    return ((data << 10) | rem) ^ 0x5412


def _version_bits(ver: int) -> int:
    rem = ver << 12
    for shift in range(5, -1, -1):
        if rem & (1 << (shift + 12)):
            rem ^= 0x1F25 << shift
    return (ver << 12) | rem


def _place_data(grid: list[list[bool]], func: list[list[bool]], codewords: list[int]) -> None:
    n = len(grid)
    bit_idx = 0
    total_bits = len(codewords) * 8
    up = True
    col = n - 1
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(n - 1, -1, -1) if up else range(n)
        for row in rows:
            for c in (col, col - 1):
                if func[row][c]:
                    continue
                if bit_idx < total_bits:
                    b = (codewords[bit_idx >> 3] >> (7 - (bit_idx & 7))) & 1
                    grid[row][c] = b == 1
                bit_idx += 1
        up = not up
        col -= 2


def _mask_bit(mask: int, r: int, c: int) -> bool:
    if mask == 0:
        return ((r + c) & 1) == 0
    if mask == 1:
        return (r & 1) == 0
    if mask == 2:
        return (c % 3) == 0
    if mask == 3:
        return ((r + c) % 3) == 0
    if mask == 4:
        return (((r // 2) + (c // 3)) & 1) == 0
    if mask == 5:
        return ((r * c) & 1) + ((r * c) % 3) == 0
    if mask == 6:
        return ((((r * c) & 1) + ((r * c) % 3)) & 1) == 0
    return ((((r + c) & 1) + ((r * c) % 3)) & 1) == 0


def _apply_format(grid: list[list[bool]], mask: int) -> None:
    n = len(grid)
    fmt = _format_bits(mask)
    c1 = _format_coords_1(n)
    c2 = _format_coords_2(n)
    for i in range(15):
        dark = ((fmt >> (14 - i)) & 1) == 1
        r1, x1 = c1[i]
        r2, x2 = c2[i]
        grid[r1][x1] = dark
        grid[r2][x2] = dark


def _penalty(grid: list[list[bool]]) -> int:
    n = len(grid)
    score = 0

    def line_score(seq: list[bool]) -> int:
        s = 0
        run = 1
        for i in range(1, n):
            if seq[i] == seq[i - 1]:
                run += 1
                if run == 5:
                    s += 3
                elif run > 5:
                    s += 1
            else:
                run = 1
        p1 = (True, False, True, True, True, False, True, False, False, False, False)
        p2 = (False, False, False, False, True, False, True, True, True, False, True)
        for i in range(n - 10):
            win = tuple(seq[i : i + 11])
            if win == p1 or win == p2:
                s += 40
        return s

    for r in range(n):
        score += line_score(grid[r])
    for c in range(n):
        score += line_score([grid[r][c] for r in range(n)])

    for r in range(n - 1):
        row0, row1 = grid[r], grid[r + 1]
        for c in range(n - 1):
            v = row0[c]
            if row0[c + 1] == v and row1[c] == v and row1[c + 1] == v:
                score += 3

    dark = sum(1 for row in grid for v in row if v)
    total = n * n
    k = abs(dark * 20 - total * 10) // total
    return score + k * 10


def qr_matrix(text: str) -> list[list[bool]]:
    """Encode UTF-8 text into a boolean matrix (True = dark module) using Byte mode + EC Level M."""
    payload = text.encode("utf-8")
    ver = _pick_version(len(payload))
    codewords = _encode_codewords(payload, ver)
    base, func = _build_template(ver)
    _place_data(base, func, codewords)
    n = len(base)

    best_grid: list[list[bool]] | None = None
    best_score = 1 << 30
    for mask in range(8):
        cand = [
            [base[r][c] ^ (False if func[r][c] else _mask_bit(mask, r, c)) for c in range(n)]
            for r in range(n)
        ]
        _apply_format(cand, mask)
        sc = _penalty(cand)
        if sc < best_score:
            best_score = sc
            best_grid = cand
    assert best_grid is not None
    return best_grid


def qr_svg(text: str, *, border: int = 4) -> str:
    """Return a crisp white-backed SVG string for ``text``."""
    mat = qr_matrix(text)
    size = len(mat) + border * 2
    parts: list[str] = []
    for r, row in enumerate(mat):
        c = 0
        while c < len(row):
            if not row[c]:
                c += 1
                continue
            start = c
            while c < len(row) and row[c]:
                c += 1
            parts.append(f"M{start + border},{r + border}h{c - start}v1h{start - c}z")
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {size} {size}" '
        f'shape-rendering="crispEdges">'
        f'<rect width="100%" height="100%" fill="#ffffff"/>'
        f'<path fill="#000000" d="{"".join(parts)}"/></svg>'
    )


def yt_sync_uri(device_id: str, sid: str, key: bytes) -> str:
    """Build the short-lived E2E session handoff URI encoded into the PC QR code."""
    import base64

    k = base64.urlsafe_b64encode(key).decode("ascii").rstrip("=")
    return f"xmusic://yt-sync?d={device_id}&s={sid}&k={k}"


def seal_yt_sync(
    key: bytes, sid: str, sender_device_id: str, receiver_device_id: str, challenge: str, cookie_header: str,
) -> tuple[str, str]:
    """AES-256-GCM encrypt YouTube Music session cookies for one sender/receiver pair, session ID and challenge."""
    import base64
    import os
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM

    nonce = os.urandom(12)
    aad = f"{sid}:{sender_device_id}:{receiver_device_id}:{challenge}".encode("utf-8")
    ct = AESGCM(key).encrypt(nonce, cookie_header.encode("utf-8"), aad)
    return (
        base64.urlsafe_b64encode(nonce).decode("ascii").rstrip("="),
        base64.urlsafe_b64encode(ct).decode("ascii").rstrip("="),
    )
