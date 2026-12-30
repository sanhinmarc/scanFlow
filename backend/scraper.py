import base64
import io
import json
import re
import zipfile
from dataclasses import dataclass, field
from urllib.parse import urljoin, urlparse
import httpx
from bs4 import BeautifulSoup
from PIL import Image

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) "
        "AppleWebKit/537.36 (KHTML, like Gecko) "
        "Chrome/131.0.0.0 Mobile Safari/537.36"
    ),
    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
    "Accept-Language": "en-US,en;q=0.9,fr;q=0.8",
}

IMAGE_EXTS = (".jpg", ".jpeg", ".png", ".webp", ".bmp")
SKIP_IMG_KEYWORDS = (
    "logo", "avatar", "icon", "banner", "/ads/", "/ads.", "-ads.", "adsense",
    "discord", "patreon", "kofi", "ko-fi", "paypal", "spinner", "loading",
    "emoji", "badge", "button", "cover_thumb", "gravatar"
)


@dataclass
class ChapterData:
    series_title: str
    chapter_title: str
    source_url: str = ""
    next_chapter_url: str | None = None
    prev_chapter_url: str | None = None
    images: list[bytes] = field(default_factory=list)


def _natural_sort_key(s: str):
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", s)]


def _extract_mangadex_chapter_id(url: str) -> str | None:
    m = re.search(r"mangadex\.org/chapter/([0-9a-fA-F-]{36})", url)
    return m.group(1) if m else None


MD_HEADERS = {
    "User-Agent": "ScanFlowFR/1.0",
    "Accept": "application/json",
}


async def _fetch_mangadex_chapter(chapter_id: str, url: str) -> ChapterData:
    async with httpx.AsyncClient(timeout=30.0, headers=MD_HEADERS, follow_redirects=True) as client:
        # 1. Chapter metadata
        ch_resp = await client.get(
            f"https://api.mangadex.org/chapter/{chapter_id}",
            params={"includes[]": ["manga", "scanlation_group"]},
        )
        ch_resp.raise_for_status()
        ch_json = ch_resp.json()["data"]
        attrs = ch_json["attributes"]
        ch_num = attrs.get("chapter") or "?"
        ch_name = attrs.get("title") or ""
        chapter_title = f"Chapitre {ch_num}" + (f" - {ch_name}" if ch_name else "")

        manga_id = None
        series_title = "MangaDex Series"
        for rel in ch_json.get("relationships", []):
            if rel["type"] == "manga":
                manga_id = rel["id"]
                titles = rel.get("attributes", {}).get("title", {})
                series_title = (
                    titles.get("en")
                    or titles.get("ja-ro")
                    or next(iter(titles.values()), series_title)
                )
                break

        # 2. Next/prev chapter lookup
        next_url = None
        prev_url = None
        if manga_id:
            try:
                feed_resp = await client.get(
                    f"https://api.mangadex.org/manga/{manga_id}/feed",
                    params={
                        "translatedLanguage[]": ["en"],
                        "order[chapter]": "asc",
                        "limit": 500,
                    },
                )
                if feed_resp.status_code == 200:
                    chapters = feed_resp.json().get("data", [])
                    ids = [c["id"] for c in chapters]
                    if chapter_id in ids:
                        idx = ids.index(chapter_id)
                        if idx > 0:
                            prev_url = f"https://mangadex.org/chapter/{ids[idx - 1]}"
                        if idx + 1 < len(ids):
                            next_url = f"https://mangadex.org/chapter/{ids[idx + 1]}"
            except Exception:
                pass

        # 3. At-home image server
        srv_resp = await client.get(f"https://api.mangadex.org/at-home/server/{chapter_id}")
        srv_resp.raise_for_status()
        srv = srv_resp.json()
        base_url = srv["baseUrl"]
        ch_hash = srv["chapter"]["hash"]
        filenames = srv["chapter"].get("data") or srv["chapter"].get("dataSaver", [])
        quality = "data" if srv["chapter"].get("data") else "data-saver"

        images: list[bytes] = []
        for fname in filenames:
            img_url = f"{base_url}/{quality}/{ch_hash}/{fname}"
            r = await client.get(img_url)
            if r.status_code == 200 and len(r.content) > 2000:
                images.append(r.content)

        return ChapterData(
            series_title=series_title,
            chapter_title=chapter_title,
            source_url=url,
            next_chapter_url=next_url,
            prev_chapter_url=prev_url,
            images=images,
        )


def _is_valid_comic_image(img_bytes: bytes) -> bool:
    if len(img_bytes) < 8000:
        return False
    try:
        with Image.open(io.BytesIO(img_bytes)) as im:
            w, h = im.size
            # Filter tiny icons/banners; keep manga pages and tall webtoon strips
            if w < 250 or h < 200:
                return False
            return True
    except Exception:
        return False


async def _fetch_generic_chapter(url: str) -> ChapterData:
    parsed = urlparse(url)
    referer = f"{parsed.scheme}://{parsed.netloc}/"
    req_headers = {**HEADERS, "Referer": referer}

    async with httpx.AsyncClient(timeout=30.0, headers=req_headers, follow_redirects=True) as client:
        resp = await client.get(url)
        resp.raise_for_status()
        soup = BeautifulSoup(resp.text, "html.parser")

        page_title = (soup.title.string or "Webtoon").strip() if soup.title else "Webtoon"
        base_title = re.split(r"\s*[|–]\s*", page_title)[0].strip()
        m_ch_prefix = re.match(r"^(?:chapter|chapitre|ch\.?|ep\.?|episode)\s*\d+(?:\.\d+)?\s*[-–:]\s*(.+)$", base_title, re.I)
        series_title = (m_ch_prefix.group(1) if m_ch_prefix else base_title.split("-")[0]).strip()[:60] or "Webtoon"
        chapter_title = page_title[:80]

        # Find next/prev links
        next_url = None
        prev_url = None
        for a in soup.find_all("a", href=True):
            txt = (a.get_text() or "").strip().lower()
            cls = " ".join(a.get("class") or []).lower()
            if not next_url and ("next" in txt or "next" in cls or "suivant" in txt):
                href = urljoin(url, a["href"])
                if href != url and href.startswith("http"):
                    next_url = href
            if not prev_url and ("prev" in txt or "prev" in cls or "précédent" in txt):
                href = urljoin(url, a["href"])
                if href != url and href.startswith("http"):
                    prev_url = href

        # Extract candidate image URLs
        candidates: list[str] = []
        seen: set[str] = set()

        def _add_candidate(raw_src: str):
            src = (raw_src or "").strip()
            if not src or src.startswith("data:"):
                return
            full_url = urljoin(url, src)
            low = full_url.lower()
            if any(k in low for k in SKIP_IMG_KEYWORDS):
                return
            if full_url not in seen:
                seen.add(full_url)
                candidates.append(full_url)

        # 1. ComicWorld theme (#cwPages base64 + 16-byte XOR JSON)
        cw_el = soup.find(id="cwPages")
        if cw_el:
            try:
                raw = base64.b64decode(cw_el.get_text().strip())
                if len(raw) > 16:
                    key, data = raw[:16], raw[16:]
                    decoded = bytes(b ^ key[i % 16] for i, b in enumerate(data))
                    for item in json.loads(decoded.decode("utf-8")):
                        if isinstance(item, str):
                            _add_candidate(item)
                        elif isinstance(item, dict) and item.get("url"):
                            _add_candidate(item["url"])
            except Exception:
                pass

        # 2. MangaStream / ts_reader.run(...) JSON
        if not candidates:
            m_ts = re.search(r"ts_reader\.run\(\s*(\{.*?\})\s*\)\s*;", resp.text, re.S)
            if m_ts:
                try:
                    ts_data = json.loads(m_ts.group(1))
                    for src_obj in ts_data.get("sources", []):
                        for img_u in src_obj.get("images", []):
                            _add_candidate(img_u)
                except Exception:
                    pass

        # 3. Standard <img> tags
        if not candidates:
            for img in soup.find_all("img"):
                _add_candidate(
                    img.get("data-src")
                    or img.get("data-lazy-src")
                    or img.get("data-original")
                    or img.get("src")
                    or ""
                )

        # 4. Fallback: image URLs embedded in inline scripts
        if not candidates:
            unescaped = resp.text.replace("\\/", "/")
            for u in re.findall(r'https?://[^\s"\'<>]+?\.(?:jpg|jpeg|png|webp)', unescaped, re.I):
                _add_candidate(u)

        images: list[bytes] = []
        for img_url in candidates:
            try:
                r = await client.get(img_url)
                if r.status_code == 200 and _is_valid_comic_image(r.content):
                    images.append(r.content)
            except Exception:
                continue

        if not images:
            raise ValueError(
                "Aucune planche détectée sur cette URL. Le site bloque peut-être le scraping "
                "(essaie MangaDex ou importe le chapitre en CBZ/ZIP/images)."
            )

        return ChapterData(
            series_title=series_title,
            chapter_title=chapter_title,
            source_url=url,
            next_chapter_url=next_url,
            prev_chapter_url=prev_url,
            images=images,
        )


def _extract_mangadex_series_id(url: str) -> str | None:
    m = re.search(r"mangadex\.org/title/([0-9a-fA-F-]{36})", url)
    return m.group(1) if m else None


async def fetch_series_chapters(url: str) -> dict:
    """Extracts series title and ordered list of chapter {title, url} from a series OR chapter URL."""
    # If user pasted a MangaDex chapter URL, resolve its parent manga series automatically
    md_ch_id = _extract_mangadex_chapter_id(url)
    if md_ch_id:
        async with httpx.AsyncClient(timeout=30.0, headers=MD_HEADERS, follow_redirects=True) as client:
            ch_resp = await client.get(f"https://api.mangadex.org/chapter/{md_ch_id}")
            ch_resp.raise_for_status()
            for rel in ch_resp.json()["data"].get("relationships", []):
                if rel["type"] == "manga":
                    url = f"https://mangadex.org/title/{rel['id']}"
                    break

    md_series_id = _extract_mangadex_series_id(url)
    if md_series_id:
        async with httpx.AsyncClient(timeout=30.0, headers=MD_HEADERS, follow_redirects=True) as client:
            m_resp = await client.get(f"https://api.mangadex.org/manga/{md_series_id}")
            m_resp.raise_for_status()
            titles = m_resp.json()["data"]["attributes"].get("title", {})
            series_title = (
                titles.get("en")
                or titles.get("ja-ro")
                or next(iter(titles.values()), "MangaDex Series")
            )
            feed_resp = await client.get(
                f"https://api.mangadex.org/manga/{md_series_id}/feed",
                params={
                    "translatedLanguage[]": ["en"],
                    "order[chapter]": "asc",
                    "limit": 500,
                },
            )
            feed_resp.raise_for_status()
            chapters = []
            for c in feed_resp.json().get("data", []):
                attrs = c.get("attributes", {})
                if attrs.get("externalUrl"):
                    continue
                ch_num = attrs.get("chapter") or "?"
                ch_name = attrs.get("title") or ""
                title = f"Chapitre {ch_num}" + (f" - {ch_name}" if ch_name else "")
                chapters.append({
                    "title": title,
                    "url": f"https://mangadex.org/chapter/{c['id']}",
                })
            return {"series_title": series_title, "chapters": chapters}

    # Generic scan site: if user pasted a chapter URL, try to follow link back to series homepage
    parsed = urlparse(url)
    referer = f"{parsed.scheme}://{parsed.netloc}/"
    req_headers = {**HEADERS, "Referer": referer}
    async with httpx.AsyncClient(timeout=30.0, headers=req_headers, follow_redirects=True) as client:
        resp = await client.get(url)
        resp.raise_for_status()
        soup = BeautifulSoup(resp.text, "html.parser")

        if re.search(r"(?:/chapter/|chapter-\d+|chapitre-\d+)", url.lower()):
            for a in soup.find_all("a", href=True):
                href = urljoin(url, a["href"]).split("#")[0].split("?")[0]
                low_h = href.lower()
                txt = a.get_text(" ", strip=True).lower()
                if (
                    any(seg in low_h for seg in ("/comic/", "/manga/", "/series/", "/webtoon/", "/title/"))
                    and "chapter" not in low_h
                    and not low_h.rstrip("/").endswith(("/comic", "/manga", "/series", "/webtoon", "/title"))
                ) or any(k in txt for k in ("back to", "all chapters", "tous les chapitres")):
                    if href != url and href.startswith("http"):
                        url = href
                        resp = await client.get(url)
                        resp.raise_for_status()
                        soup = BeautifulSoup(resp.text, "html.parser")
                        break

        page_title = (soup.title.string or "Webtoon").strip() if soup.title else "Webtoon"
        series_title = re.split(r"\s*[|\-–]\s*", page_title)[0].strip()[:70] or "Webtoon"

        seen_urls: set[str] = set()
        found: list[tuple[float, str, str]] = []
        base_clean = url.split("#")[0].split("?")[0].rstrip("/")

        def _collect_links(doc: BeautifulSoup):
            for a in doc.find_all("a", href=True):
                href = urljoin(url, a["href"]).split("#")[0]
                clean_href = href.split("?")[0].rstrip("/")
                if clean_href == base_clean or "?order=" in href:
                    continue
                low = clean_href.lower()
                if not re.search(r"(?:/chapter/|chapter-\d+|chapitre-\d+|/ch-\d+|/ep-\d+|episode-\d+)", low):
                    continue
                if clean_href in seen_urls:
                    continue
                seen_urls.add(clean_href)

                raw_text = a.get_text(" ", strip=True)
                m_num = re.search(r"(?:chapter|chapitre|ch|ep|episode)[\s._-]*(\d+(?:\.\d+)?)", f"{low} {raw_text.lower()}")
                num = float(m_num.group(1)) if m_num else 999999.0
                label = f"Chapitre {m_num.group(1)}" if m_num else (raw_text[:50] or clean_href.rsplit("/", 1)[-1])
                if m_num and label.endswith(".0"):
                    label = f"Chapitre {int(num)}"
                found.append((num, label, href))

        _collect_links(soup)
        # Load all paginated chapters if site uses ComicWorld (#cwMoreChapters AJAX)
        more_btn = soup.find(id="cwMoreChapters")
        if more_btn and more_btn.get("data-comic-id"):
            try:
                m_nonce = re.search(r'comicworld_ajax\s*=\s*\{[^}]*"nonce"\s*:\s*"([^"]+)"', resp.text)
                nonce = m_nonce.group(1) if m_nonce else ""
                ajax_url = urljoin(url, "/wp-admin/admin-ajax.php")
                comic_id = more_btn["data-comic-id"]
                offset = int(more_btn.get("data-offset", 20))
                order = more_btn.get("data-order", "desc")
                for _ in range(30):
                    aj_resp = await client.post(
                        ajax_url,
                        data={
                            "action": "load_more_chapters",
                            "nonce": nonce,
                            "comic_id": comic_id,
                            "offset": str(offset),
                            "order": order,
                            "ui": "v2",
                        },
                    )
                    if aj_resp.status_code != 200:
                        break
                    aj_json = aj_resp.json()
                    if not isinstance(aj_json, dict) or not aj_json.get("success"):
                        break
                    chunk_html = aj_json.get("data", {}).get("html", "")
                    cnt = int(aj_json.get("data", {}).get("count", 0))
                    if not chunk_html or cnt <= 0:
                        break
                    _collect_links(BeautifulSoup(chunk_html, "html.parser"))
                    offset += cnt
            except Exception:
                pass

        found.sort(key=lambda x: x[0])
        chapters = [{"title": lbl, "url": u} for _, lbl, u in found]
        if not chapters:
            raise ValueError(
                "Aucun chapitre détecté sur cette page série. Vérifie que c'est bien la page d'accueil du webtoon."
            )
        return {"series_title": series_title, "chapters": chapters}


async def fetch_chapter_from_url(url: str) -> ChapterData:
    md_id = _extract_mangadex_chapter_id(url)
    if md_id:
        return await _fetch_mangadex_chapter(md_id, url)
    return await _fetch_generic_chapter(url)


def extract_images_from_upload(files: list[tuple[str, bytes]]) -> list[bytes]:
    """Accepts a list of (filename, bytes), supporting CBZ/ZIP archives and raw images."""
    extracted: list[tuple[str, bytes]] = []
    for fname, data in files:
        low = fname.lower()
        if low.endswith((".cbz", ".zip")):
            with zipfile.ZipFile(io.BytesIO(data)) as zf:
                for name in sorted(zf.namelist(), key=_natural_sort_key):
                    if name.lower().endswith(IMAGE_EXTS) and not name.startswith("__MACOSX"):
                        extracted.append((name, zf.read(name)))
        elif low.endswith(IMAGE_EXTS):
            extracted.append((fname, data))

    extracted.sort(key=lambda x: _natural_sort_key(x[0]))
    return [data for _, data in extracted]
