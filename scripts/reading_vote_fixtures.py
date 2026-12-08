# Check readings' fixtures: Python difflib's own opcodes on random strings, for the vote's port of SequenceMatcher, and
# the recogniser's input as OpenCV makes it on a page drawn here, so the fixtures carry no one's art.
# usage: uv run --with opencv-python-headless==4.10.0.84 --with numpy python -I scripts/reading_vote_fixtures.py
import difflib, json, os, random

OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "reading-vote")

random.seed(7)
letters = "アイウエオカキクケコ東京大"
cases = []
for _ in range(40):
    a = "".join(random.choice(letters) for _ in range(random.randint(0, 9)))
    b = "".join(random.choice(letters) for _ in range(random.randint(0, 9)))
    ops = difflib.SequenceMatcher(None, a, b, autojunk=False).get_opcodes()
    cases.append({"a": a, "b": b, "ops": [list(op) for op in ops]})
os.makedirs(OUT, exist_ok=True)
with open(os.path.join(OUT, "difflib-opcodes.json"), "w", encoding="utf-8") as f:
    json.dump(cases, f, ensure_ascii=False)


# The recogniser's input as the spike made it (ocr_spike.py pp_read) on a page drawn here: each line grown past the
# detector's core, a column turned on its side, scaled to 48 high by OpenCV, its blue, green and red planes to -1..1
def recogniser_inputs():
    import cv2, numpy as np
    rng = np.random.default_rng(3)
    h, w = 60, 90
    page = cv2.GaussianBlur(rng.integers(0, 256, (h, w, 3), dtype=np.uint8), (5, 5), 0)
    lines = [(10, 8, 40, 9), (70, 6, 8, 40)]  # x, y, w, h: a row, then a column
    out = []
    for X, Y, W, H in lines:
        pad = int(0.35 * min(W, H)) + 2
        c = page[max(0, Y - pad):Y + H + pad, max(0, X - pad):X + W + pad]
        if H > 1.5 * W:
            c = np.rot90(c)
        r = cv2.resize(c, (max(16, int(c.shape[1] * 48 / c.shape[0])), 48)).astype(np.float32) / 255
        r = ((r - 0.5) / 0.5).transpose(2, 0, 1)
        out.append({"line": [X, Y, X + W, Y + H], "width": int(r.shape[2]),
                    "planes": [round(float(v), 4) for v in r.ravel()]})
    argb = [int(0xFF000000 | (int(p[2]) << 16) | (int(p[1]) << 8) | int(p[0])) for p in page.reshape(-1, 3)]
    return {"width": w, "height": h, "argb": argb, "lines": out}


with open(os.path.join(OUT, "recogniser-inputs.json"), "w", encoding="utf-8") as f:
        json.dump(recogniser_inputs(), f)
