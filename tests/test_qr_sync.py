import base64
import os

import pytest
from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from xmusic.qr import (
    _GF_EXP,
    _VERSIONS_M,
    _apply_format,
    _build_template,
    _format_coords_1,
    _format_coords_2,
    _gf_mul,
    _mask_bit,
    _pick_version,
    qr_matrix,
    qr_svg,
    seal_yt_sync,
    yt_sync_uri,
)


def _format_syndrome(bits15: int) -> int:
    v = bits15 ^ 0x5412
    for shift in range(4, -1, -1):
        if v & (1 << (shift + 10)):
            v ^= 0x537 << shift
    return v


def _extract_codewords(mat: list[list[bool]]) -> list[int]:
    n = len(mat)
    ver = (n - 17) // 4
    _, func = _build_template(ver)
    f1 = _format_coords_1(n)
    fmt1 = 0
    for r, c in f1:
        fmt1 = (fmt1 << 1) | (1 if mat[r][c] else 0)
    assert _format_syndrome(fmt1) == 0

    f2 = _format_coords_2(n)
    fmt2 = 0
    for r, c in f2:
        fmt2 = (fmt2 << 1) | (1 if mat[r][c] else 0)
    assert fmt1 == fmt2

    mask = ((fmt1 ^ 0x5412) >> 10) & 0x7
    total_cw = _VERSIONS_M[ver][0]

    bits: list[int] = []
    up = True
    col = n - 1
    while col > 0 and len(bits) < total_cw * 8:
        if col == 6:
            col -= 1
        rows = range(n - 1, -1, -1) if up else range(n)
        for row in rows:
            for c in (col, col - 1):
                if func[row][c] or len(bits) >= total_cw * 8:
                    continue
                b = 1 if (mat[row][c] ^ _mask_bit(mask, row, c)) else 0
                bits.append(b)
        up = not up
        col -= 2
    return [sum(bits[i + k] << (7 - k) for k in range(8)) for i in range(0, len(bits), 8)]


def _rs_eval(block: list[int], alpha_pow: int) -> int:
    acc = 0
    x = _GF_EXP[alpha_pow]
    for coeff in block:
        acc = _gf_mul(acc, x) ^ coeff
    return acc


@pytest.mark.parametrize(
    "payload",
    [
        "hello",
        "xmusic://yt-sync?d=d_pc123456&s=sid_short&k=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        yt_sync_uri("d_1234567890abcdef", "sid_1234567890abcdef12", bytes(range(32))),
        "X" * 200,
    ],
)
def test_qr_structure_format_and_rs_blocks(payload: str):
    ver = _pick_version(len(payload.encode("utf-8")))
    mat = qr_matrix(payload)
    n = 17 + 4 * ver
    assert len(mat) == n and all(len(row) == n for row in mat)
    assert mat[4 * ver + 9][8] is True  # dark module
    # Top-left finder center
    assert all(mat[r][c] for r in range(2, 5) for c in range(2, 5))

    cw = _extract_codewords(mat)
    total_cw, ec_len, g1_b, g1_d, g2_b, g2_d, _ = _VERSIONS_M[ver]
    assert len(cw) == total_cw

    # De-interleave blocks and verify RS syndromes at alpha^0 .. alpha^(ec_len-1)
    blocks: list[list[int]] = [[] for _ in range(g1_b + g2_b)]
    idx = 0
    max_d = max(g1_d, g2_d)
    for col in range(max_d):
        for b_idx in range(g1_b + g2_b):
            d_len = g1_d if b_idx < g1_b else g2_d
            if col < d_len:
                blocks[b_idx].append(cw[idx])
                idx += 1
    for _ in range(ec_len):
        for b_idx in range(g1_b + g2_b):
            blocks[b_idx].append(cw[idx])
            idx += 1
    assert idx == total_cw

    for blk in blocks:
        for p in range(ec_len):
            assert _rs_eval(blk, p) == 0


def test_qr_svg_has_white_quiet_zone():
    svg = qr_svg(yt_sync_uri("d_abc", "s_xyz", b"\x01" * 32))
    assert svg.startswith("<svg ") and "#ffffff" in svg and "#000000" in svg and "viewBox=" in svg


def test_seal_yt_sync_aes_gcm_roundtrip():
    key = os.urandom(32)
    sid = "sess-42"
    sender_did = "d_pc1"
    did = "d_phone99"
    challenge = "ch_qr_1"
    cookies = "SAPISID=abc; __Secure-3PAPISID=def"
    nonce_b64, ct_b64 = seal_yt_sync(key, sid, sender_did, did, challenge, cookies)

    def b64d(s: str) -> bytes:
        return base64.urlsafe_b64decode(s + "=" * ((4 - len(s) % 4) % 4))

    aad = f"{sid}:{sender_did}:{did}:{challenge}".encode("utf-8")
    pt = AESGCM(key).decrypt(b64d(nonce_b64), b64d(ct_b64), aad)
    assert pt.decode("utf-8") == cookies

    with pytest.raises(InvalidTag):
        AESGCM(key).decrypt(b64d(nonce_b64), b64d(ct_b64), f"{sid}:{sender_did}:d_wrong:{challenge}".encode("utf-8"))
    with pytest.raises(InvalidTag):
        AESGCM(key).decrypt(b64d(nonce_b64), b64d(ct_b64), f"{sid}:{sender_did}:{did}:wrong".encode("utf-8"))
    with pytest.raises(InvalidTag):
        AESGCM(os.urandom(32)).decrypt(b64d(nonce_b64), b64d(ct_b64), aad)
