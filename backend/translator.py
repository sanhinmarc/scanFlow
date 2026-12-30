import asyncio
import json
import re
from pathlib import Path
import httpx
from google import genai
from google.genai import types

from config import AppSettings, GLOSSARY_DIR


def _slugify(name: str) -> str:
    s = re.sub(r"[^a-zA-Z0-9_-]+", "_", name.lower()).strip("_")
    return s[:60] or "default"


def load_glossary(series_title: str) -> dict:
    path = GLOSSARY_DIR / f"{_slugify(series_title)}.json"
    if path.exists():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            pass
    return {
        "series_title": series_title,
        "tone": "naturel, fluide, style scantrad webtoon français",
        "terms": {},
        "notes": "",
    }


def save_glossary(series_title: str, glossary: dict) -> Path:
    path = GLOSSARY_DIR / f"{_slugify(series_title)}.json"
    glossary["series_title"] = series_title
    path.write_text(json.dumps(glossary, indent=2, ensure_ascii=False), encoding="utf-8")
    return path


def list_glossaries() -> list[dict]:
    items = []
    for p in sorted(GLOSSARY_DIR.glob("*.json")):
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
            data["slug"] = p.stem
            items.append(data)
        except Exception:
            continue
    return items


def _build_system_prompt(series_title: str, glossary: dict) -> str:
    terms_str = ""
    if glossary.get("terms"):
        pairs = [f"- {k} -> {v}" for k, v in glossary["terms"].items()]
        terms_str = "\nGlossaire obligatoire de la série :\n" + "\n".join(pairs)
    notes = glossary.get("notes", "")
    notes_str = f"\nNotes de style : {notes}" if notes else ""

    return (
        f"Tu es un traducteur professionnel de webtoons, manhwas et mangas (anglais -> français).\n"
        f"Série : {series_title}\n"
        f"Ton : {glossary.get('tone', 'naturel, dynamique, français courant de scantrad')}.{terms_str}{notes_str}\n\n"
        "RÈGLES STRICTES :\n"
        "1. Traduis chaque bulle dans un français naturel, fluide et percutant (évite le mot-à-mot scolaire).\n"
        "2. Respecte la continuité du dialogue entre les bulles (genre il/elle, tutoiement/vouvoiement cohérent, réactions).\n"
        "3. Garde les noms propres cohérents (ne traduis pas les prénoms sauf s'ils ont un sens clair ou sont dans le glossaire).\n"
        "4. Sois TRÈS CONCIS : la traduction française doit être courte (idéalement pas plus longue que l'anglais) pour tenir dans une petite bulle.\n"
        "5. Réponds UNIQUEMENT avec un objet JSON valide au format : "
        "{\"translations\": [{\"id\": 0, \"fr\": \"...\"}, ...]}."
    )


def _extract_json_translations(raw_text: str, expected_ids: list[int]) -> dict[int, str]:
    cleaned = raw_text.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    try:
        data = json.loads(cleaned)
        items = data.get("translations", []) if isinstance(data, dict) else data
        out: dict[int, str] = {}
        for item in items:
            if isinstance(item, dict) and "id" in item and "fr" in item:
                out[int(item["id"])] = str(item["fr"]).strip()
        if out:
            return out
    except Exception:
        pass

    # Fallback regex extraction if JSON was slightly malformed
    out = {}
    for idx in expected_ids:
        m = re.search(rf'"id"\s*:\s*{idx}\s*,\s*"fr"\s*:\s*"((?:\\.|[^"\\])*)"', cleaned)
        if m:
            out[idx] = bytes(m.group(1), "utf-8").decode("unicode_escape")
    return out


async def _translate_batch_gemini(
    items: list[dict],
    context_prev: list[dict],
    series_title: str,
    glossary: dict,
    settings: AppSettings,
) -> dict[int, str]:
    client = genai.Client(api_key=settings.gemini_api_key)
    sys_prompt = _build_system_prompt(series_title, glossary)
    payload = {
        "contexte_precedent": context_prev,
        "a_traduire": items,
    }
    resp = client.models.generate_content(
        model=settings.gemini_model,
        contents=json.dumps(payload, ensure_ascii=False),
        config=types.GenerateContentConfig(
            system_instruction=sys_prompt,
            response_mime_type="application/json",
            temperature=0.3,
        ),
    )
    return _extract_json_translations(resp.text or "", [x["id"] for x in items])


async def _translate_batch_ollama(
    items: list[dict],
    context_prev: list[dict],
    series_title: str,
    glossary: dict,
    settings: AppSettings,
) -> dict[int, str]:
    sys_prompt = _build_system_prompt(series_title, glossary)
    payload = {
        "contexte_precedent": context_prev,
        "a_traduire": items,
    }
    async with httpx.AsyncClient(timeout=120.0) as client:
        r = await client.post(
            f"{settings.ollama_url.rstrip('/')}/api/chat",
            json={
                "model": settings.ollama_model,
                "messages": [
                    {"role": "system", "content": sys_prompt},
                    {"role": "user", "content": json.dumps(payload, ensure_ascii=False)},
                ],
                "format": "json",
                "stream": False,
                "options": {"temperature": 0.3},
            },
        )
        r.raise_for_status()
        content = r.json()["message"]["content"]
        return _extract_json_translations(content, [x["id"] for x in items])


async def _translate_batch_openai(
    items: list[dict],
    context_prev: list[dict],
    series_title: str,
    glossary: dict,
    settings: AppSettings,
) -> dict[int, str]:
    sys_prompt = _build_system_prompt(series_title, glossary)
    payload = {
        "contexte_precedent": context_prev,
        "a_traduire": items,
    }
    headers = {"Authorization": f"Bearer {settings.openai_api_key}"}
    async with httpx.AsyncClient(timeout=90.0, headers=headers) as client:
        r = await client.post(
            f"{settings.openai_base_url.rstrip('/')}/chat/completions",
            json={
                "model": settings.openai_model,
                "messages": [
                    {"role": "system", "content": sys_prompt},
                    {"role": "user", "content": json.dumps(payload, ensure_ascii=False)},
                ],
                "response_format": {"type": "json_object"},
                "temperature": 0.3,
            },
        )
        r.raise_for_status()
        content = r.json()["choices"][0]["message"]["content"]
        return _extract_json_translations(content, [x["id"] for x in items])


async def _translate_batch_free(items: list[dict]) -> dict[int, str]:
    """Grouped Google Translate fallback to avoid rate-limits and partial translations."""
    out: dict[int, str] = {}
    sep = "\n@@\n"
    chunk_size = 10
    async with httpx.AsyncClient(timeout=25.0) as client:
        for i in range(0, len(items), chunk_size):
            chunk = items[i : i + chunk_size]
            joined = sep.join(it["en"].replace("\n", " ") for it in chunk)
            ok_chunk = False
            try:
                r = await client.post(
                    "https://translate.googleapis.com/translate_a/single",
                    params={"client": "gtx", "sl": "en", "tl": "fr", "dt": "t"},
                    data={"q": joined},
                )
                if r.status_code == 200:
                    data = r.json()
                    full_fr = "".join(seg[0] for seg in data[0] if seg and seg[0])
                    parts = [p.strip() for p in re.split(r"\s*@@\s*", full_fr)]
                    if len(parts) == len(chunk):
                        for it, fr in zip(chunk, parts):
                            out[it["id"]] = fr
                        ok_chunk = True
            except Exception:
                pass

            if not ok_chunk:
                for it in chunk:
                    try:
                        r = await client.get(
                            "https://translate.googleapis.com/translate_a/single",
                            params={"client": "gtx", "sl": "en", "tl": "fr", "dt": "t", "q": it["en"]},
                        )
                        if r.status_code == 200:
                            data = r.json()
                            out[it["id"]] = "".join(seg[0] for seg in data[0] if seg and seg[0]).strip()
                    except Exception:
                        out[it["id"]] = it["en"]
                    await asyncio.sleep(0.15)
    return out


async def translate_chapter_bubbles(
    bubbles_text: list[str],
    series_title: str,
    settings: AppSettings,
) -> list[str]:
    """Translates all bubbles of a chapter in contextual batches with retries."""
    if not bubbles_text:
        return []

    glossary = load_glossary(series_title)
    results = list(bubbles_text)
    batch_size = 25

    provider = settings.provider
    if provider == "gemini" and not settings.gemini_api_key:
        provider = "free"
    elif provider == "openai" and not settings.openai_api_key:
        provider = "free"

    for start in range(0, len(bubbles_text), batch_size):
        end = min(len(bubbles_text), start + batch_size)
        batch_items = [
            {"id": idx, "en": bubbles_text[idx]}
            for idx in range(start, end)
        ]
        prev_ctx = [
            {"en": bubbles_text[idx], "fr": results[idx]}
            for idx in range(max(0, start - 5), start)
        ]

        translated_map: dict[int, str] = {}
        if provider != "free":
            for attempt in range(3):
                try:
                    if provider == "gemini":
                        translated_map = await _translate_batch_gemini(
                            batch_items, prev_ctx, series_title, glossary, settings
                        )
                    elif provider == "ollama":
                        translated_map = await _translate_batch_ollama(
                            batch_items, prev_ctx, series_title, glossary, settings
                        )
                    elif provider == "openai":
                        translated_map = await _translate_batch_openai(
                            batch_items, prev_ctx, series_title, glossary, settings
                        )
                    if translated_map:
                        break
                except Exception:
                    await asyncio.sleep(2 * (attempt + 1))

        # Fill any missing bubbles in this batch via free grouped fallback
        missing_items = [it for it in batch_items if not translated_map.get(it["id"])]
        if missing_items:
            fallback_map = await _translate_batch_free(missing_items)
            translated_map.update(fallback_map)

        for idx in range(start, end):
            if idx in translated_map and translated_map[idx]:
                results[idx] = translated_map[idx]

        if end < len(bubbles_text) and provider == "gemini":
            await asyncio.sleep(0.8)

    return results
