# OpenCV's own answers on small synthetic images, for the page pipeline's ports of its operations to be tested against.
# The pages it draws are made here, so the fixtures carry no one's art.
# usage: uv run --with opencv-python-headless==4.10.0.84 --with numpy python -I scripts/page_image_fixtures.py
import json, os
import cv2, numpy as np
cv2.ipp.setUseIPP(False)  # OpenCV's own code, which the app ports: IPP's closed routines differ from it and by CPU

OUT = os.path.join(os.path.dirname(__file__), "..", "app", "src", "test", "resources", "page-image")
W, H = 96, 80


def shapes():
    m = np.zeros((H, W), np.uint8)
    cv2.circle(m, (20, 20), 12, 1, 3)                      # a ring, its hole closed
    cv2.ellipse(m, (60, 22), (18, 10), 20, 0, 360, 1, -1)  # a filled blob
    cv2.ellipse(m, (25, 58), (14, 12), 0, 40, 320, 1, 2)   # an open ring, its inside reaching out
    cv2.rectangle(m, (50, 45), (85, 72), 1, -1)
    cv2.rectangle(m, (60, 52), (74, 64), 0, -1)            # a square hole
    m[5, 90] = m[75, 3] = 1                                 # specks
    m[0:12, 0:6] = 1                                        # a block on the page's edge, which erosion keeps
    diamond = np.array([[45, 30], [52, 37], [45, 44], [38, 37]], np.int32)
    cv2.polylines(m, [diamond], True, 1, 1, cv2.LINE_8)     # a hole walled only by diagonal steps
    return m


def page():
    rng = np.random.default_rng(1)
    g = rng.integers(150, 256, (H, W)).astype(np.uint8)
    g[shapes() > 0] = rng.integers(0, 90, int(shapes().sum())).astype(np.uint8)
    return g


def fill_holes(m):
    cs, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    out = np.zeros_like(m)
    cv2.drawContours(out, cs, -1, 1, -1)
    return out


m, g = shapes(), page()
# specks whose first row and column are odd, so a part's number turns on OpenCV's page-aligned 2x2 blocks
speck = np.zeros((H, W), np.uint8); speck[3:, 5:] = np.random.default_rng(7).random((H - 3, W - 5)) > 0.8
ell = lambda k: cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k))
out = {
    "width": W, "height": H, "mask": m.ravel().tolist(), "gray": g.ravel().tolist(),
    "dist3": cv2.distanceTransform(m, cv2.DIST_L2, 3).ravel().tolist(),
    "dist5": cv2.distanceTransform(m, cv2.DIST_L2, 5).ravel().tolist(),
    "erode7": cv2.erode(m, np.ones((7, 7), np.uint8)).ravel().tolist(),
    "dilateEllipse7": cv2.dilate(m, ell(7)).ravel().tolist(),
    "closeEllipse15": cv2.morphologyEx(m, cv2.MORPH_CLOSE, ell(15)).ravel().tolist(),
    "closeEllipse41": cv2.morphologyEx(m, cv2.MORPH_CLOSE, ell(41)).ravel().tolist(),
    "filled": fill_holes(m).ravel().tolist(),
    "speck": speck.ravel().tolist(),
    "labels8": cv2.connectedComponents(speck, connectivity=8)[1].ravel().tolist(),
    "labels4": cv2.connectedComponents(speck, connectivity=4)[1].ravel().tolist(),
    "median5": cv2.medianBlur(g, 5).ravel().tolist(),
    "median31": cv2.medianBlur(g, 31).ravel().tolist(),
    "percentile90": float(np.percentile(g, 90)),
    "percentile37": float(np.percentile(g[:7, :9], 37)),
}
os.makedirs(OUT, exist_ok=True)
json.dump(out, open(os.path.join(OUT, "morphology.json"), "w"), separators=(",", ":"))
print("cv2", cv2.__version__, "->", os.path.normpath(os.path.join(OUT, "morphology.json")))

# Outer contours as the erase reads them: their corner points, area and convex hull's area, and the largest filled
cs, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
largest = np.zeros_like(m)
cv2.drawContours(largest, [max(cs, key=cv2.contourArea)], -1, 1, -1)
contours = {
    "width": W, "height": H, "mask": m.ravel().tolist(), "largestFilled": largest.ravel().tolist(),
    "contours": [{"points": c[:, 0].tolist(), "area": float(cv2.contourArea(c)),
                  "hullArea": float(cv2.contourArea(cv2.convexHull(c)))} for c in cs],
}
json.dump(contours, open(os.path.join(OUT, "contours.json"), "w"), separators=(",", ":"))

# Panel borders as the erase finds them: edges of the dark ink, long straight segments in them, drawn back 5 px wide
PW, PH = 240, 200
rng = np.random.default_rng(2)
panel = rng.integers(170, 256, (PH, PW)).astype(np.uint8)
cv2.rectangle(panel, (10, 12), (228, 186), 20, 3)              # a panel's frame
cv2.line(panel, (10, 100), (228, 96), 30, 2)                   # a gutter's edge, slightly tilted
cv2.line(panel, (40, 30), (200, 170), 60, 1)                   # a diagonal speed line
cv2.circle(panel, (70, 60), 22, 10, 2)                         # a bubble's outline, not straight
cv2.putText(panel, "ABC", (120, 60), cv2.FONT_HERSHEY_SIMPLEX, 1, 0, 2)
dark = (panel < 110).astype(np.uint8)
edges = cv2.Canny(dark * 255, 50, 150)
segs = cv2.HoughLinesP(edges, 1, np.pi / 360, 60, minLineLength=80, maxLineGap=4)
segs = segs.reshape(-1, 4).tolist() if segs is not None else []
thick = np.zeros((PH, PW), np.uint8)
for x_a, y_a, x_b, y_b in segs:
    cv2.line(thick, (x_a, y_a), (x_b, y_b), 1, 5)
lines = {"width": PW, "height": PH, "dark": (dark * 255).ravel().tolist(), "edges": (edges > 0).astype(int).ravel().tolist(),
         "panel": panel.ravel().tolist(), "panelEdges": (cv2.Canny(panel, 50, 150) > 0).astype(int).ravel().tolist(),
         "segments": segs, "thick": thick.ravel().tolist()}
json.dump(lines, open(os.path.join(OUT, "lines.json"), "w"), separators=(",", ":"))

# A mask model's logits scaled to the page as the erase scales them: float bilinear, no rounding
logits = np.random.default_rng(3).normal(0, 4, (12, 16)).astype(np.float32)
resized = {"width": 16, "height": 12, "logits": np.round(logits, 5).ravel().tolist(),
           "up": np.round(cv2.resize(np.round(logits, 5), (37, 29)), 4).ravel().tolist(),
           "down": np.round(cv2.resize(np.round(logits, 5), (7, 5)), 4).ravel().tolist()}
json.dump(resized, open(os.path.join(OUT, "resize.json"), "w"), separators=(",", ":"))
print("segments", segs)

# The fill's operations: a float Gaussian blur, classic (Telea) inpainting of a colour page, and the colour resizes
# LaMa's patches go through. Cubic is taken with Intel's IPP off, as OpenCV's own code computes it.
rng = np.random.default_rng(4)
FW, FH = 120, 100
yy, xx = np.mgrid[0:FH, 0:FW]
colour = np.stack([(xx * 2 + yy) % 256, (yy * 2 + 40) % 256, 200 - xx], -1).astype(np.uint8)
colour = cv2.add(colour, rng.integers(0, 30, (FH, FW, 3)).astype(np.uint8))
cv2.line(colour, (0, 30), (119, 60), (20, 20, 20), 2)
cv2.circle(colour, (60, 55), 25, (10, 10, 10), 3)
hole = np.zeros((FH, FW), np.uint8)
cv2.circle(hole, (60, 55), 22, 1, 2)                          # a thin strip inside an outline
cv2.rectangle(hole, (10, 70), (30, 90), 1, -1)                # a block
hole[1:4, 100:119] = 1                                        # a strip on the page's edge
hole[50:52, 0:3] = 1
planes = rng.random((FH, FW)).astype(np.float32) * 255
small = lambda a: a[:72, :88]
cv2.ipp.setUseIPP(False)
fill = {
    "width": FW, "height": FH, "colour": colour.ravel().tolist(), "hole": hole.ravel().tolist(),
    "telea": cv2.inpaint(colour, hole * 255, 3, cv2.INPAINT_TELEA).ravel().tolist(),
    "gray": cv2.cvtColor(colour, cv2.COLOR_BGR2GRAY).ravel().tolist(),
    "plane": np.round(planes, 3).ravel().tolist(),
    "blur25": np.round(cv2.GaussianBlur(np.round(planes, 3), (0, 0), 25), 3).ravel().tolist(),
    "blur4": np.round(cv2.GaussianBlur(np.round(planes, 3), (0, 0), 4), 3).ravel().tolist(),
    "resizes": [
        {"from": [w, h], "to": [tw, th], "how": how,
         "out": cv2.resize(np.ascontiguousarray(colour[:h, :w]), (tw, th), interpolation=it).ravel().tolist()}
        for (w, h, tw, th, how, it) in [
            (88, 72, 48, 40, "area", cv2.INTER_AREA), (80, 80, 40, 40, "area", cv2.INTER_AREA),
            (75, 63, 40, 32, "area", cv2.INTER_AREA), (66, 54, 22, 18, "area", cv2.INTER_AREA),
            (40, 32, 48, 40, "area", cv2.INTER_AREA), (80, 30, 40, 40, "area", cv2.INTER_AREA),
            (40, 32, 75, 63, "cubic", cv2.INTER_CUBIC), (48, 40, 88, 72, "cubic", cv2.INTER_CUBIC),
            (75, 63, 40, 32, "nearest", cv2.INTER_NEAREST), (88, 72, 48, 40, "nearest", cv2.INTER_NEAREST),
            (37, 29, 101, 77, "nearest", cv2.INTER_NEAREST), (22, 21, 18, 27, "nearest", cv2.INTER_NEAREST),
        ]
    ],
}
cv2.ipp.setUseIPP(True)
json.dump(fill, open(os.path.join(OUT, "fill.json"), "w"), separators=(",", ":"))
