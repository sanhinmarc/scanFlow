import asyncio
import hashlib
import json
import mimetypes
import socket
import time
import uuid
from pathlib import Path

mimetypes.add_type("application/javascript", ".js")
mimetypes.add_type("application/javascript", ".mjs")
mimetypes.add_type("text/css", ".css")
mimetypes.add_type("image/svg+xml", ".svg")
mimetypes.add_type("image/webp", ".webp")
import cv2
import numpy as np
from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from config import AppSettings, CACHE_DIR, load_settings, save_settings
from ocr_inpaint import (
    BubbleGroup,
    detect_text_boxes,
    group_boxes_into_bubbles,
    render_translated_page,
)
from scraper import (
    ChapterData,
    extract_images_from_upload,
    fetch_chapter_from_url,
    fetch_series_chapters,
)
from translator import list_glossaries, load_glossary, save_glossary, translate_chapter_bubbles

app = FastAPI(title="ScanFlow FR", version="1.0.0")

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

JOBS: dict[str, dict] = {}
BATCH_JOBS: dict[str, dict] = {}


class UrlTranslateRequest(BaseModel):
    url: str
    force_retranslate: bool = False


class SeriesInspectRequest(BaseModel):
    url: str


class BatchTranslateRequest(BaseModel):
    series_title: str
    chapter_urls: list[str]
    force_retranslate: bool = False


class GlossaryUpdateRequest(BaseModel):
    series_title: str
    tone: str = "naturel, fluide, style scantrad webtoon français"
    terms: dict[str, str] = {}
    notes: str = ""


def _chapter_id_from_key(key: str) -> str:
    return hashlib.sha1(key.encode("utf-8")).hexdigest()[:16]


def _save_chapter_to_cache(
    chapter_id: str,
    chapter: ChapterData,
    orig_pages: list[bytes],
    fr_pages: list[bytes],
    bubble_count: int,
) -> dict:
    ch_dir = CACHE_DIR / chapter_id
    ch_dir.mkdir(parents=True, exist_ok=True)

    for idx, (orig_b, fr_b) in enumerate(zip(orig_pages, fr_pages)):
        (ch_dir / f"orig_{idx:03d}.bin").write_bytes(orig_b)
        (ch_dir / f"fr_{idx:03d}.webp").write_bytes(fr_b)

    meta = {
        "id": chapter_id,
        "series_title": chapter.series_title,
        "chapter_title": chapter.chapter_title,
        "source_url": chapter.source_url,
        "next_chapter_url": chapter.next_chapter_url,
        "prev_chapter_url": chapter.prev_chapter_url,
        "page_count": len(fr_pages),
        "bubble_count": bubble_count,
        "created_at": int(time.time()),
    }
    (ch_dir / "meta.json").write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
    return meta


async def _process_chapter_job(job_id: str, chapter_id: str, chapter: ChapterData):
    settings = load_settings()
    try:
        total = len(chapter.images)
        if total == 0:
            raise ValueError("Aucune image trouvée dans ce chapitre.")

        JOBS[job_id].update({
            "status": "ocr",
            "step": f"Analyse des bulles (0/{total} pages)...",
            "progress": 15,
            "series_title": chapter.series_title,
            "chapter_title": chapter.chapter_title,
        })

        # Run OCR + bubble grouping per page in threadpool to keep event loop responsive
        loop = asyncio.get_running_loop()
        pages_bubbles: list[list[BubbleGroup]] = []

        def _ocr_page(idx: int, raw: bytes) -> list[BubbleGroup]:
            arr = np.frombuffer(raw, dtype=np.uint8)
            img_bgr = cv2.imdecode(arr, cv2.IMREAD_COLOR)
            if img_bgr is None:
                return []
            boxes = detect_text_boxes(img_bgr, slice_tall=settings.slice_tall_images)
            return group_boxes_into_bubbles(idx, boxes)

        for idx, raw in enumerate(chapter.images):
            bubbles = await loop.run_in_executor(None, _ocr_page, idx, raw)
            pages_bubbles.append(bubbles)
            pct = 15 + int(((idx + 1) / total) * 35)
            JOBS[job_id].update({
                "step": f"Analyse des bulles ({idx + 1}/{total} pages)...",
                "progress": pct,
            })

        # Flatten all bubbles for contextual chapter-wide translation
        flat_bubbles: list[BubbleGroup] = [b for pb in pages_bubbles for b in pb]
        JOBS[job_id].update({
            "status": "translating",
            "step": f"Traduction contextuelle de {len(flat_bubbles)} bulles en français...",
            "progress": 55,
        })

        if flat_bubbles:
            source_texts = [b.source_text for b in flat_bubbles]
            translated_texts = await translate_chapter_bubbles(
                source_texts, chapter.series_title, settings
            )
            for b, fr in zip(flat_bubbles, translated_texts):
                b.translated_text = fr

        JOBS[job_id].update({
            "status": "rendering",
            "step": f"Nettoyage et rendu BD (0/{total} pages)...",
            "progress": 72,
        })

        fr_pages: list[bytes] = []
        for idx, (raw, pb) in enumerate(zip(chapter.images, pages_bubbles)):
            fr_bytes = await loop.run_in_executor(
                None, render_translated_page, raw, pb, settings.font_scale
            )
            fr_pages.append(fr_bytes)
            pct = 72 + int(((idx + 1) / total) * 25)
            JOBS[job_id].update({
                "step": f"Nettoyage et rendu BD ({idx + 1}/{total} pages)...",
                "progress": pct,
            })

        meta = _save_chapter_to_cache(
            chapter_id, chapter, chapter.images, fr_pages, len(flat_bubbles)
        )
        JOBS[job_id].update({
            "status": "done",
            "step": "Chapitre prêt !",
            "progress": 100,
            "chapter_id": chapter_id,
            "meta": meta,
        })
    except Exception as e:
        JOBS[job_id].update({
            "status": "error",
            "step": str(e),
            "error": str(e),
        })


@app.get("/api/health")
def health():
    return {"status": "ok"}


@app.get("/api/network-info")
def network_info():
    ip = "127.0.0.1"
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
    except Exception:
        pass
    return {"local_ip": ip}


@app.get("/api/settings")
def get_settings():
    return load_settings().model_dump()


@app.put("/api/settings")
def update_settings(payload: AppSettings):
    save_settings(payload)
    return {"status": "saved", "settings": payload.model_dump()}


@app.get("/api/glossaries")
def api_list_glossaries():
    return {"glossaries": list_glossaries()}


@app.get("/api/glossaries/{series_title}")
def api_get_glossary(series_title: str):
    return load_glossary(series_title)


@app.put("/api/glossaries")
def api_save_glossary(payload: GlossaryUpdateRequest):
    save_glossary(payload.series_title, payload.model_dump())
    return {"status": "saved"}


@app.post("/api/translate/url")
async def translate_url(req: UrlTranslateRequest):
    url = req.url.strip()
    if not url.startswith("http"):
        raise HTTPException(status_code=400, detail="URL invalide.")

    chapter_id = _chapter_id_from_key(url)
    meta_file = CACHE_DIR / chapter_id / "meta.json"
    if meta_file.exists() and not req.force_retranslate:
        meta = json.loads(meta_file.read_text(encoding="utf-8"))
        job_id = str(uuid.uuid4())[:12]
        JOBS[job_id] = {
            "job_id": job_id,
            "status": "done",
            "step": "Chargé depuis le cache local !",
            "progress": 100,
            "chapter_id": chapter_id,
            "meta": meta,
        }
        return {"job_id": job_id, "cached": True, "chapter_id": chapter_id}

    job_id = str(uuid.uuid4())[:12]
    JOBS[job_id] = {
        "job_id": job_id,
        "status": "fetching",
        "step": "Récupération des planches du chapitre...",
        "progress": 5,
    }

    async def _run():
        try:
            chapter = await fetch_chapter_from_url(url)
            await _process_chapter_job(job_id, chapter_id, chapter)
        except Exception as e:
            JOBS[job_id].update({"status": "error", "step": str(e), "error": str(e)})

    asyncio.create_task(_run())
    return {"job_id": job_id, "cached": False, "chapter_id": chapter_id}


@app.post("/api/translate/upload")
async def translate_upload(
    series_title: str = Form("Webtoon Local"),
    chapter_title: str = Form("Chapitre Importé"),
    files: list[UploadFile] = File(...),
):
    raw_files: list[tuple[str, bytes]] = []
    for f in files:
        raw_files.append((f.filename or "page.png", await f.read()))

    images = extract_images_from_upload(raw_files)
    if not images:
        raise HTTPException(status_code=400, detail="Aucune image valide trouvée (CBZ, ZIP, PNG, JPG, WEBP).")

    chapter = ChapterData(
        series_title=series_title.strip() or "Webtoon Local",
        chapter_title=chapter_title.strip() or "Chapitre Importé",
        images=images,
    )
    key = f"upload:{series_title}:{chapter_title}:{len(images)}:{hashlib.md5(images[0]).hexdigest()}"
    chapter_id = _chapter_id_from_key(key)
    job_id = str(uuid.uuid4())[:12]
    JOBS[job_id] = {
        "job_id": job_id,
        "status": "ocr",
        "step": "Préparation des planches...",
        "progress": 10,
    }
    asyncio.create_task(_process_chapter_job(job_id, chapter_id, chapter))
    return {"job_id": job_id, "chapter_id": chapter_id}


@app.get("/api/jobs/{job_id}")
def get_job(job_id: str):
    if job_id not in JOBS:
        raise HTTPException(status_code=404, detail="Job introuvable.")
    return JOBS[job_id]


@app.post("/api/series/inspect")
async def inspect_series(req: SeriesInspectRequest):
    url = req.url.strip()
    if not url.startswith("http"):
        raise HTTPException(status_code=400, detail="URL invalide.")
    try:
        info = await fetch_series_chapters(url)
    except Exception as e:
        raise HTTPException(status_code=400, detail=str(e))

    enriched = []
    for ch in info["chapters"]:
        cid = _chapter_id_from_key(ch["url"])
        cached = (CACHE_DIR / cid / "meta.json").exists()
        enriched.append({
            "title": ch["title"],
            "url": ch["url"],
            "chapter_id": cid,
            "cached": cached,
        })
    return {"series_title": info["series_title"], "chapters": enriched}


@app.post("/api/series/translate-batch")
async def translate_series_batch(req: BatchTranslateRequest):
    if not req.chapter_urls:
        raise HTTPException(status_code=400, detail="Aucun chapitre sélectionné.")

    batch_id = str(uuid.uuid4())[:12]
    total = len(req.chapter_urls)
    BATCH_JOBS[batch_id] = {
        "batch_id": batch_id,
        "series_title": req.series_title,
        "status": "running",
        "total": total,
        "completed": 0,
        "current_title": "Démarrage...",
        "current_progress": 0,
        "errors": [],
    }

    async def _run_batch():
        for idx, ch_url in enumerate(req.chapter_urls):
            cid = _chapter_id_from_key(ch_url)
            meta_file = CACHE_DIR / cid / "meta.json"
            if meta_file.exists() and not req.force_retranslate:
                BATCH_JOBS[batch_id]["completed"] = idx + 1
                BATCH_JOBS[batch_id]["current_title"] = f"Déjà en cache ({idx + 1}/{total})"
                BATCH_JOBS[batch_id]["current_progress"] = 100
                continue

            sub_job_id = f"{batch_id}_{idx}"
            JOBS[sub_job_id] = {
                "job_id": sub_job_id,
                "status": "fetching",
                "step": f"Téléchargement chapitre {idx + 1}/{total}...",
                "progress": 5,
            }
            BATCH_JOBS[batch_id]["current_title"] = f"Chapitre {idx + 1}/{total}"
            BATCH_JOBS[batch_id]["current_progress"] = 5

            try:
                chapter = await fetch_chapter_from_url(ch_url)
                if req.series_title and chapter.series_title in ("Webtoon", "Chapter"):
                    chapter.series_title = req.series_title

                # Run chapter translation and mirror progress to batch job
                task = asyncio.create_task(_process_chapter_job(sub_job_id, cid, chapter))
                while not task.done():
                    await asyncio.sleep(0.5)
                    st = JOBS.get(sub_job_id, {})
                    BATCH_JOBS[batch_id]["current_title"] = f"({idx + 1}/{total}) {st.get('step', '')}"
                    BATCH_JOBS[batch_id]["current_progress"] = st.get("progress", 0)
                await task
                if JOBS[sub_job_id].get("status") == "error":
                    BATCH_JOBS[batch_id]["errors"].append(
                        f"{ch_url}: {JOBS[sub_job_id].get('error', 'Erreur')}"
                    )
            except Exception as e:
                BATCH_JOBS[batch_id]["errors"].append(f"{ch_url}: {str(e)}")

            BATCH_JOBS[batch_id]["completed"] = idx + 1

        BATCH_JOBS[batch_id]["status"] = "done"
        BATCH_JOBS[batch_id]["current_title"] = "Tous les chapitres demandés sont prêts !"
        BATCH_JOBS[batch_id]["current_progress"] = 100

    asyncio.create_task(_run_batch())
    return {"batch_id": batch_id, "total": total}


@app.get("/api/batch/{batch_id}")
def get_batch(batch_id: str):
    if batch_id not in BATCH_JOBS:
        raise HTTPException(status_code=404, detail="Batch introuvable.")
    return BATCH_JOBS[batch_id]


@app.get("/api/chapters")
def list_chapters():
    items = []
    for d in CACHE_DIR.iterdir():
        meta_file = d / "meta.json"
        if d.is_dir() and meta_file.exists():
            try:
                items.append(json.loads(meta_file.read_text(encoding="utf-8")))
            except Exception:
                continue
    items.sort(key=lambda x: x.get("created_at", 0), reverse=True)
    return {"chapters": items}


@app.get("/api/chapters/{chapter_id}")
def get_chapter(chapter_id: str):
    meta_file = CACHE_DIR / chapter_id / "meta.json"
    if not meta_file.exists():
        raise HTTPException(status_code=404, detail="Chapitre introuvable.")
    return json.loads(meta_file.read_text(encoding="utf-8"))


@app.delete("/api/chapters/{chapter_id}")
def delete_chapter(chapter_id: str):
    ch_dir = CACHE_DIR / chapter_id
    if ch_dir.exists():
        for f in ch_dir.iterdir():
            f.unlink(missing_ok=True)
        ch_dir.rmdir()
    return {"status": "deleted"}


@app.get("/api/chapters/{chapter_id}/page/{side}/{idx}")
def get_chapter_page(chapter_id: str, side: str, idx: int):
    ch_dir = CACHE_DIR / chapter_id
    if side == "fr":
        path = ch_dir / f"fr_{idx:03d}.webp"
        if path.exists():
            return FileResponse(path, media_type="image/webp")
    elif side == "orig":
        path = ch_dir / f"orig_{idx:03d}.bin"
        if path.exists():
            return FileResponse(path, media_type="image/jpeg")
    raise HTTPException(status_code=404, detail="Page introuvable.")


# Serve built PWA frontend if present
FRONTEND_DIST = Path(__file__).resolve().parent.parent / "frontend" / "dist"
if FRONTEND_DIST.exists():
    app.mount("/", StaticFiles(directory=str(FRONTEND_DIST), html=True), name="frontend")
