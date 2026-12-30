"""
Pure-Python AES-256-GCM (encrypt + decrypt), zero dependencies.

Python's standard library has no AES, and the desktop app must run on
Windows/macOS with nothing but the stdlib, so the sync-file encryption
(AES-256-GCM + PBKDF2-HMAC-SHA256, same as the Android app) is implemented
here. Verified against the Java implementation with cross-language samples
(see tests/test_sync.py).

Note: pure-Python crypto is not constant-time. That is acceptable for
encrypting a local export file with a user password; do not reuse this
module for network protocols.
"""

# ---------------------------------------------------------------- AES tables
def _gf_mul8(a, b):
    p = 0
    for _ in range(8):
        if b & 1:
            p ^= a
        hi = a & 0x80
        a = (a << 1) & 0xFF
        if hi:
            a ^= 0x1B
        b >>= 1
    return p


def _gf_pow8(a, e):
    r = 1
    while e:
        if e & 1:
            r = _gf_mul8(r, a)
        a = _gf_mul8(a, a)
        e >>= 1
    return r


def _make_sbox():
    sbox = []
    for i in range(256):
        inv = 0 if i == 0 else _gf_pow8(i, 254)
        s = inv
        for shift in (1, 2, 3, 4):
            s ^= ((inv << shift) | (inv >> (8 - shift))) & 0xFF
        sbox.append((s ^ 0x63) & 0xFF)
    return sbox


_SBOX = _make_sbox()


def _word(b0, b1, b2, b3):
    return (b0 << 24) | (b1 << 16) | (b2 << 8) | b3


# Te0[x] = [2*S(x), S(x), S(x), 3*S(x)] as a big-endian word; Te1..Te3 rotations.
_TE = []
for _rot in range(4):
    _table = []
    for _x in range(256):
        _s = _SBOX[_x]
        _col = [_gf_mul8(_s, 2), _s, _s, _gf_mul8(_s, 3)]
        _col = _col[-_rot:] + _col[:-_rot] if _rot else _col
        _table.append(_word(*_col))
    _TE.append(_table)
_TE0, _TE1, _TE2, _TE3 = _TE

_RCON = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40]


class _AES256:
    """AES-256 block encryption only (GCM never needs block decryption)."""

    def __init__(self, key: bytes):
        if len(key) != 32:
            raise ValueError("AES-256 key must be 32 bytes")
        w = [int.from_bytes(key[i:i + 4], "big") for i in range(0, 32, 4)]
        for i in range(8, 60):
            temp = w[i - 1]
            if i % 8 == 0:
                rot = ((temp << 8) | (temp >> 24)) & 0xFFFFFFFF
                temp = _word(_SBOX[(rot >> 24) & 0xFF], _SBOX[(rot >> 16) & 0xFF],
                             _SBOX[(rot >> 8) & 0xFF], _SBOX[rot & 0xFF])
                temp ^= _RCON[i // 8 - 1] << 24
            elif i % 8 == 4:
                temp = _word(_SBOX[(temp >> 24) & 0xFF], _SBOX[(temp >> 16) & 0xFF],
                             _SBOX[(temp >> 8) & 0xFF], _SBOX[temp & 0xFF])
            w.append(w[i - 8] ^ temp)
        self.round_keys = [w[i * 4:(i + 1) * 4] for i in range(15)]

    def encrypt_block(self, block: bytes) -> bytes:
        rk = self.round_keys
        s0, s1, s2, s3 = (int.from_bytes(block[i:i + 4], "big") ^ rk[0][i // 4]
                          for i in range(0, 16, 4))
        for rnd in range(1, 14):
            k = rk[rnd]
            s0, s1, s2, s3 = (
                _TE0[(s0 >> 24) & 0xFF] ^ _TE1[(s1 >> 16) & 0xFF]
                ^ _TE2[(s2 >> 8) & 0xFF] ^ _TE3[s3 & 0xFF] ^ k[0],
                _TE0[(s1 >> 24) & 0xFF] ^ _TE1[(s2 >> 16) & 0xFF]
                ^ _TE2[(s3 >> 8) & 0xFF] ^ _TE3[s0 & 0xFF] ^ k[1],
                _TE0[(s2 >> 24) & 0xFF] ^ _TE1[(s3 >> 16) & 0xFF]
                ^ _TE2[(s0 >> 8) & 0xFF] ^ _TE3[s1 & 0xFF] ^ k[2],
                _TE0[(s3 >> 24) & 0xFF] ^ _TE1[(s0 >> 16) & 0xFF]
                ^ _TE2[(s1 >> 8) & 0xFF] ^ _TE3[s2 & 0xFF] ^ k[3],
            )
        k = rk[14]
        out = []
        for i, s in enumerate((s0, s1, s2, s3)):
            nxt = (s0, s1, s2, s3)
            word = _word(
                _SBOX[(nxt[i] >> 24) & 0xFF],
                _SBOX[(nxt[(i + 1) % 4] >> 16) & 0xFF],
                _SBOX[(nxt[(i + 2) % 4] >> 8) & 0xFF],
                _SBOX[nxt[(i + 3) % 4] & 0xFF],
            ) ^ k[i]
            out.append(word.to_bytes(4, "big"))
        return b"".join(out)


# ------------------------------------------------------------------- GHASH
_R = 0xE1000000000000000000000000000000


def _gf128_mul(x: int, y: int) -> int:
    z = 0
    v = y
    for i in range(128):
        if (x >> (127 - i)) & 1:
            z ^= v
        if v & 1:
            v = (v >> 1) ^ _R
        else:
            v >>= 1
    return z


def _ghash(h: int, ciphertext: bytes) -> int:
    y = 0
    for i in range(0, len(ciphertext), 16):
        block = ciphertext[i:i + 16]
        block = block + b"\x00" * (16 - len(block))
        y = _gf128_mul(y ^ int.from_bytes(block, "big"), h)
    len_block = (0).to_bytes(8, "big") + (len(ciphertext) * 8).to_bytes(8, "big")
    y = _gf128_mul(y ^ int.from_bytes(len_block, "big"), h)
    return y


def _ctr_crypt(aes: _AES256, j0: bytes, data: bytes) -> bytes:
    out = bytearray()
    counter = int.from_bytes(j0, "big")
    for i in range(0, len(data), 16):
        counter = (counter & ~0xFFFFFFFF) | ((counter + 1) & 0xFFFFFFFF)
        keystream = aes.encrypt_block(counter.to_bytes(16, "big"))
        chunk = data[i:i + 16]
        out.extend(c ^ k for c, k in zip(chunk, keystream))
    return bytes(out)


# ---------------------------------------------------------------- public API
def aes_gcm_encrypt(key: bytes, iv: bytes, plaintext: bytes) -> bytes:
    """Returns ciphertext || 16-byte tag (same layout as Java Cipher.doFinal)."""
    if len(iv) != 12:
        raise ValueError("GCM IV must be 12 bytes")
    aes = _AES256(key)
    h = int.from_bytes(aes.encrypt_block(b"\x00" * 16), "big")
    j0 = iv + b"\x00\x00\x00\x01"
    ciphertext = _ctr_crypt(aes, j0, plaintext)
    tag = _ghash(h, ciphertext) ^ int.from_bytes(aes.encrypt_block(j0), "big")
    return ciphertext + tag.to_bytes(16, "big")


def aes_gcm_decrypt(key: bytes, iv: bytes, data: bytes) -> bytes:
    """data = ciphertext || tag. Raises ValueError on tag mismatch."""
    if len(iv) != 12:
        raise ValueError("GCM IV must be 12 bytes")
    if len(data) < 16:
        raise ValueError("data too short")
    ciphertext, tag = data[:-16], data[-16:]
    aes = _AES256(key)
    h = int.from_bytes(aes.encrypt_block(b"\x00" * 16), "big")
    j0 = iv + b"\x00\x00\x00\x01"
    expected = (_ghash(h, ciphertext)
                ^ int.from_bytes(aes.encrypt_block(j0), "big")).to_bytes(16, "big")
    # constant-ish compare
    diff = 0
    for a, b in zip(expected, tag):
        diff |= a ^ b
    if diff != 0:
        raise ValueError("GCM tag mismatch (wrong password or corrupted file)")
    return _ctr_crypt(aes, j0, ciphertext)
