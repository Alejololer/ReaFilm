"""Minimal QR encoder: byte mode, version 4-L (33x33, up to 78 bytes, one Reed-Solomon block), mask 0. Enough for the
PC link's address, and no dependency.  matrix(text) -> list of rows of 0/1;  svg(text) -> str."""
N, DATA, EC = 33, 80, 20
EXP = [1]
for _ in range(254):
    v = EXP[-1] << 1
    EXP.append(v ^ 0x11D if v > 255 else v)
LOG = {v: i for i, v in enumerate(EXP)}


def mul(a, b):
    return 0 if 0 in (a, b) else EXP[(LOG[a] + LOG[b]) % 255]


def ecc(data):
    gen = [1]
    for i in range(EC):   # product of (x - 2^i)
        gen = [a ^ mul(b, EXP[i]) for a, b in zip(gen + [0], [0] + gen)]
    rem = list(data) + [0] * EC
    for i in range(len(data)):
        f = rem[i]
        for j, g in enumerate(gen):
            rem[i + j] ^= mul(g, f)
    return rem[-EC:]


def codewords(text):
    raw = text.encode()
    assert len(raw) <= DATA - 2, "texto demasiado largo para este QR"
    bits = "0100" + f"{len(raw):08b}" + "".join(f"{b:08b}" for b in raw) + "0000"
    data = [int(bits[i:i + 8], 2) for i in range(0, len(bits), 8)]
    data += [(0xEC, 0x11)[i % 2] for i in range(DATA - len(data))]
    return data + ecc(data)


def matrix(text):
    m = [[None] * N for _ in range(N)]
    for r0, c0 in ((0, 0), (0, N - 7), (N - 7, 0)):   # finders + separators
        for r in range(-1, 8):
            for c in range(-1, 8):
                if 0 <= r0 + r < N and 0 <= c0 + c < N:
                    d = max(abs(r - 3), abs(c - 3))
                    m[r0 + r][c0 + c] = int(d in (0, 1, 3))
    for r in range(-2, 3):   # alignment
        for c in range(-2, 3):
            m[26 + r][26 + c] = int(max(abs(r), abs(c)) != 1)
    for i in range(8, N - 8):   # timing
        m[6][i] = m[i][6] = 1 - i % 2
    fmt = [int(b) for b in "111011111000100"]   # level L, mask 0, with its BCH code
    a = [(8, 0), (8, 1), (8, 2), (8, 3), (8, 4), (8, 5), (8, 7), (8, 8), (7, 8), (5, 8), (4, 8), (3, 8), (2, 8), (1, 8), (0, 8)]
    b = [(N - 1 - i, 8) for i in range(7)] + [(8, N - 8 + i) for i in range(8)]
    for bit, p, q in zip(fmt, a, b):
        m[p[0]][p[1]] = m[q[0]][q[1]] = bit
    m[N - 8][8] = 1
    bits = iter("".join(f"{w:08b}" for w in codewords(text)))
    cols = [c for c in range(N - 1, 0, -2) if c > 6] + [5, 3, 1]
    for k, c in enumerate(cols):
        for r in (range(N) if k % 2 else range(N - 1, -1, -1)):
            for cc in (c, c - 1):
                if m[r][cc] is None:
                    m[r][cc] = int(next(bits, "0")) ^ int((r + cc) % 2 == 0)
    return m


def svg(text, px=12):
    m = matrix(text); s = (N + 8) * px
    cells = "".join(f"M{(c + 4) * px} {(r + 4) * px}h{px}v{px}h-{px}z" for r in range(N) for c in range(N) if m[r][c])
    return f'<svg xmlns="http://www.w3.org/2000/svg" width="{s}" height="{s}"><path fill="#fff" d="M0 0h{s}v{s}H0z"/><path d="{cells}"/></svg>'


if __name__ == "__main__":
    w = codewords("http://192.168.100.100:8765/#0123456789abcdefghijkl")
    for i in range(EC):   # a valid codeword evaluates to 0 at every root of the generator
        acc = 0
        for x in w:
            acc = mul(acc, EXP[i]) ^ x
        assert acc == 0, i
    assert all(v is not None for row in matrix("x") for v in row)
    print("ok")
