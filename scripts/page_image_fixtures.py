# OpenCV's own answers on small synthetic images, for the page pipeline's ports of its operations to be tested against.
# The pages it draws are made here, so the fixtures carry no one's art.
# usage: uv run --with opencv-python-headless==4.10.0.84 --with numpy python -I scripts/page_image_fixtures.py
import json, os
import cv2, numpy as np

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
ell = lambda k: cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k))
out = {
    "width": W, "height": H, "mask": m.ravel().tolist(), "gray": g.ravel().tolist(),
    "dist3": np.round(cv2.distanceTransform(m, cv2.DIST_L2, 3), 4).ravel().tolist(),
    "dist5": np.round(cv2.distanceTransform(m, cv2.DIST_L2, 5), 4).ravel().tolist(),
    "erode7": cv2.erode(m, np.ones((7, 7), np.uint8)).ravel().tolist(),
    "dilateEllipse7": cv2.dilate(m, ell(7)).ravel().tolist(),
    "closeEllipse15": cv2.morphologyEx(m, cv2.MORPH_CLOSE, ell(15)).ravel().tolist(),
    "closeEllipse41": cv2.morphologyEx(m, cv2.MORPH_CLOSE, ell(41)).ravel().tolist(),
    "filled": fill_holes(m).ravel().tolist(),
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
