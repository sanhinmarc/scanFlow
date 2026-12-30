import io
import math
from dataclasses import dataclass
from pathlib import Path
import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont
from rapidocr_onnxruntime import RapidOCR

_OCR_ENGINE: RapidOCR | None = None


def get_ocr_engine() -> RapidOCR:
    global _OCR_ENGINE
    if _OCR_ENGINE is None:
        _OCR_ENGINE = RapidOCR()
    return _OCR_ENGINE


def _find_comic_font() -> str | None:
    candidates = [
        r"C:\Windows\Fonts\comicbd.ttf",
        r"C:\Windows\Fonts\comic.ttf",
        r"C:\Windows\Fonts\segoeuib.ttf",
        r"C:\Windows\Fonts\arialbd.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
    ]
    for path in candidates:
        if Path(path).exists():
            return path
    return None


FONT_PATH = _find_comic_font()


@dataclass
class TextBox:
    x1: int
    y1: int
    x2: int
    y2: int
    text: str
    score: float


@dataclass
class BubbleGroup:
    page_idx: int
    x1: int
    y1: int
    x2: int
    y2: int
    lines: list[TextBox]
    source_text: str
    translated_text: str = ""


def _run_ocr_on_array(img_bgr: np.ndarray, y_offset: int = 0) -> list[TextBox]:
    engine = get_ocr_engine()
    result, _ = engine(img_bgr)
    boxes: list[TextBox] = []
    if not result:
        return boxes

    for item in result:
        poly, text, score = item[0], item[1], float(item[2])
        if score < 0.45 or not text or not text.strip():
            continue
        # Skip single stray punctuation/noise
        cleaned = text.strip()
        if len(cleaned) == 1 and not cleaned.isalnum():
            continue
        xs = [p[0] for p in poly]
        ys = [p[1] for p in poly]
        x1, y1, x2, y2 = int(min(xs)), int(min(ys)) + y_offset, int(max(xs)), int(max(ys)) + y_offset
        if x2 - x1 < 8 or y2 - y1 < 8:
            continue
        boxes.append(TextBox(x1=x1, y1=y1, x2=x2, y2=y2, text=cleaned, score=score))
    return boxes


def _iou(a: TextBox, b: TextBox) -> float:
    ix1, iy1 = max(a.x1, b.x1), max(a.y1, b.y1)
    ix2, iy2 = min(a.x2, b.x2), min(a.y2, b.y2)
    if ix2 <= ix1 or iy2 <= iy1:
        return 0.0
    inter = (ix2 - ix1) * (iy2 - iy1)
    area_a = (a.x2 - a.x1) * (a.y2 - a.y1)
    area_b = (b.x2 - b.x1) * (b.y2 - b.y1)
    return inter / max(1, area_a + area_b - inter)


def detect_text_boxes(img_bgr: np.ndarray, slice_tall: bool = True) -> list[TextBox]:
    h, w = img_bgr.shape[:2]
    if not slice_tall or h <= 2400:
        return _run_ocr_on_array(img_bgr, 0)

    slice_h = 1600
    overlap = 220
    all_boxes: list[TextBox] = []
    y = 0
    while y < h:
        y_end = min(h, y + slice_h)
        strip = img_bgr[y:y_end, :]
        strip_boxes = _run_ocr_on_array(strip, y_offset=y)
        for nb in strip_boxes:
            if not any(_iou(nb, eb) > 0.35 for eb in all_boxes):
                all_boxes.append(nb)
        if y_end >= h:
            break
        y += slice_h - overlap
    return all_boxes


def _should_merge(a: TextBox, b: TextBox) -> bool:
    """Determine if two OCR lines belong to the same speech bubble."""
    h_a = max(12, a.y2 - a.y1)
    h_b = max(12, b.y2 - b.y1)
    avg_h = (h_a + h_b) / 2.0

    # Vertical gap
    v_gap = max(0, max(a.y1, b.y1) - min(a.y2, b.y2))
    # Horizontal overlap or small gap
    h_overlap = min(a.x2, b.x2) - max(a.x1, b.x1)
    h_gap = max(0, -h_overlap)

    cx_a = (a.x1 + a.x2) / 2.0
    cx_b = (b.x1 + b.x2) / 2.0
    max_w = max(a.x2 - a.x1, b.x2 - b.x1)

    # Stacked lines inside a speech bubble (centered or close horizontally)
    if v_gap <= avg_h * 0.75 and (h_overlap > 0 or abs(cx_a - cx_b) < max(max_w * 0.5, avg_h * 1.6)):
        return True
    # Side-by-side words on the same line
    if v_gap == 0 and h_gap <= avg_h * 0.9:
        return True
    return False


def group_boxes_into_bubbles(page_idx: int, boxes: list[TextBox]) -> list[BubbleGroup]:
    if not boxes:
        return []

    n = len(boxes)
    parent = list(range(n))

    def find(i: int) -> int:
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    def union(i: int, j: int):
        ri, rj = find(i), find(j)
        if ri != rj:
            parent[rj] = ri

    for i in range(n):
        for j in range(i + 1, n):
            if _should_merge(boxes[i], boxes[j]):
                union(i, j)

    clusters: dict[int, list[TextBox]] = {}
    for i, b in enumerate(boxes):
        clusters.setdefault(find(i), []).append(b)

    groups: list[BubbleGroup] = []
    for cl in clusters.values():
        # Sort lines top-to-bottom, left-to-right
        cl.sort(key=lambda b: (round(b.y1 / 12), b.x1))
        x1 = min(b.x1 for b in cl)
        y1 = min(b.y1 for b in cl)
        x2 = max(b.x2 for b in cl)
        y2 = max(b.y2 for b in cl)
        text = " ".join(b.text for b in cl)
        groups.append(
            BubbleGroup(
                page_idx=page_idx,
                x1=x1,
                y1=y1,
                x2=x2,
                y2=y2,
                lines=cl,
                source_text=text,
            )
        )

    # Sort bubbles in natural webtoon reading order (top-to-bottom, left-to-right)
    groups.sort(key=lambda g: (g.y1 // 40, g.x1))
    return groups


def _sample_bubble_bg(img_bgr: np.ndarray, x1: int, y1: int, x2: int, y2: int) -> tuple[np.ndarray, bool]:
    """Sample border ring around the text box; returns (median_bgr, is_uniform)."""
    h, w = img_bgr.shape[:2]
    pad = 6
    ox1, oy1 = max(0, x1 - pad), max(0, y1 - pad)
    ox2, oy2 = min(w, x2 + pad), min(h, y2 + pad)

    patch = img_bgr[oy1:oy2, ox1:ox2]
    if patch.size == 0:
        return np.array([255, 255, 255], dtype=np.uint8), True

    # Border pixels only
    top = patch[:min(4, patch.shape[0]), :, :].reshape(-1, 3)
    bot = patch[max(0, patch.shape[0] - 4):, :, :].reshape(-1, 3)
    left = patch[:, :min(4, patch.shape[1]), :].reshape(-1, 3)
    right = patch[:, max(0, patch.shape[1] - 4):, :].reshape(-1, 3)
    border = np.vstack([top, bot, left, right])

    median_color = np.median(border, axis=0).astype(np.uint8)
    std_val = float(np.mean(np.std(border, axis=0)))
    is_uniform = std_val < 22.0
    return median_color, is_uniform


def _load_font(size: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    if FONT_PATH:
        try:
            return ImageFont.truetype(FONT_PATH, size=size)
        except Exception:
            pass
    return ImageFont.load_default()


def _wrap_text(draw: ImageDraw.ImageDraw, text: str, font, max_w: int) -> list[str]:
    words = text.split()
    if not words:
        return [""]
    lines: list[str] = []
    cur = words[0]
    for w in words[1:]:
        test = f"{cur} {w}"
        bbox = draw.textbbox((0, 0), test, font=font)
        if (bbox[2] - bbox[0]) <= max_w:
            cur = test
        else:
            lines.append(cur)
            cur = w
    lines.append(cur)
    return lines


def _fit_text_in_box(
    draw: ImageDraw.ImageDraw,
    text: str,
    box_w: int,
    box_h: int,
    font_scale: float = 1.0,
) -> tuple[ImageFont.FreeTypeFont | ImageFont.ImageFont, list[str], int]:
    max_size = max(9, int(min(30, box_h * 0.40) * font_scale))
    min_size = 6

    best_font = _load_font(min_size)
    best_lines = _wrap_text(draw, text, best_font, box_w)
    best_lh = min_size + 2

    for size in range(max_size, min_size - 1, -1):
        font = _load_font(size)
        lines = _wrap_text(draw, text, font, box_w)
        line_h = int(size * 1.12)
        total_h = len(lines) * line_h
        # Check widest line
        max_line_w = 0
        for ln in lines:
            bb = draw.textbbox((0, 0), ln, font=font)
            max_line_w = max(max_line_w, bb[2] - bb[0])
        if total_h <= box_h and max_line_w <= box_w:
            return font, lines, line_h

    return best_font, best_lines, best_lh


def render_translated_page(
    img_bytes: bytes,
    bubbles: list[BubbleGroup],
    font_scale: float = 1.0,
) -> bytes:
    arr = np.frombuffer(img_bytes, dtype=np.uint8)
    img_bgr = cv2.imdecode(arr, cv2.IMREAD_COLOR)
    if img_bgr is None:
        return img_bytes

    h, w = img_bgr.shape[:2]

    # Step 1: Clean original English text (adaptive inpainting)
    inpaint_mask = np.zeros((h, w), dtype=np.uint8)
    bubble_styles: list[tuple[BubbleGroup, tuple[int, int, int], bool]] = []

    for b in bubbles:
        if not b.translated_text.strip():
            continue
        bg_bgr, is_uniform = _sample_bubble_bg(img_bgr, b.x1, b.y1, b.x2, b.y2)
        bg_rgb = (int(bg_bgr[2]), int(bg_bgr[1]), int(bg_bgr[0]))
        bubble_styles.append((b, bg_rgb, is_uniform))

        if is_uniform:
            for ln in b.lines:
                lx1 = max(0, ln.x1 - 8)
                ly1 = max(0, ln.y1 - 7)
                lx2 = min(w, ln.x2 + 8)
                ly2 = min(h, ln.y2 + 7)
                img_bgr[ly1:ly2, lx1:lx2] = bg_bgr
            if len(b.lines) > 1:
                cx = (b.x1 + b.x2) // 2
                cy = (b.y1 + b.y2) // 2
                ax = max(4, (b.x2 - b.x1) // 2)
                ay = max(4, (b.y2 - b.y1) // 2)
                cv2.ellipse(img_bgr, (cx, cy), (ax, ay), 0, 0, 360, tuple(int(c) for c in bg_bgr), -1)
        else:
            for ln in b.lines:
                lx1 = max(0, ln.x1 - 7)
                ly1 = max(0, ln.y1 - 6)
                lx2 = min(w, ln.x2 + 7)
                ly2 = min(h, ln.y2 + 6)
                cv2.rectangle(inpaint_mask, (lx1, ly1), (lx2, ly2), 255, -1)

    if np.any(inpaint_mask):
        img_bgr = cv2.inpaint(img_bgr, inpaint_mask, 5, cv2.INPAINT_TELEA)

    # Step 2: Typeset French text with Pillow
    img_rgb = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2RGB)
    pil_img = Image.fromarray(img_rgb)
    draw = ImageDraw.Draw(pil_img)

    for b, bg_rgb, is_uniform in bubble_styles:
        text = b.translated_text.strip()
        raw_w = max(24, b.x2 - b.x1)
        raw_h = max(20, b.y2 - b.y1)
        inset_x = max(4, int(raw_w * 0.09))
        inset_y = max(2, int(raw_h * 0.04))
        tx1 = max(2, b.x1 + inset_x)
        ty1 = max(2, b.y1 + inset_y)
        tx2 = min(w - 2, b.x2 - inset_x)
        ty2 = min(h - 2, b.y2 - inset_y)

        box_w = max(24, tx2 - tx1)
        box_h = max(18, ty2 - ty1)

        font, lines, line_h = _fit_text_in_box(draw, text, box_w, box_h, font_scale=font_scale)
        total_h = len(lines) * line_h
        start_y = ty1 + max(0, (box_h - total_h) // 2)

        # Pick contrasting text color from background luminance
        lum = 0.299 * bg_rgb[0] + 0.587 * bg_rgb[1] + 0.114 * bg_rgb[2]
        text_color = (18, 18, 22) if lum > 140 else (248, 248, 250)
        if is_uniform and (lum > 195 or lum < 55):
            stroke_w = 0
        else:
            font_sz = getattr(font, "size", 12)
            stroke_w = max(1, font_sz // 8)
        stroke_color = (255, 255, 255) if lum > 140 else (15, 15, 20)

        for idx, ln in enumerate(lines):
            bb = draw.textbbox((0, 0), ln, font=font)
            lw = bb[2] - bb[0]
            lx = tx1 + max(0, (box_w - lw) // 2)
            ly = start_y + idx * line_h
            draw.text(
                (lx, ly),
                ln,
                font=font,
                fill=text_color,
                stroke_width=stroke_w,
                stroke_fill=stroke_color,
            )

    out = io.BytesIO()
    pil_img.save(out, format="WEBP", quality=90, method=4)
    return out.getvalue()
