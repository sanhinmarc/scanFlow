import json
from pathlib import Path
from pydantic import BaseModel

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = BASE_DIR / "data"
CACHE_DIR = DATA_DIR / "cache"
GLOSSARY_DIR = DATA_DIR / "glossaries"
SETTINGS_FILE = DATA_DIR / "settings.json"

for d in (DATA_DIR, CACHE_DIR, GLOSSARY_DIR):
    d.mkdir(parents=True, exist_ok=True)


class AppSettings(BaseModel):
    provider: str = "gemini"  # "gemini" | "ollama" | "openai" | "free"
    gemini_api_key: str = ""
    gemini_model: str = "gemini-2.5-flash"
    ollama_url: str = "http://localhost:11434"
    ollama_model: str = "qwen2.5:7b"
    openai_api_key: str = ""
    openai_base_url: str = "https://api.openai.com/v1"
    openai_model: str = "gpt-4o-mini"
    target_lang: str = "fr"
    font_scale: float = 1.0
    slice_tall_images: bool = True


def load_settings() -> AppSettings:
    if SETTINGS_FILE.exists():
        try:
            data = json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
            return AppSettings(**data)
        except Exception:
            pass
    return AppSettings()


def save_settings(settings: AppSettings) -> None:
    SETTINGS_FILE.write_text(
        settings.model_dump_json(indent=2), encoding="utf-8"
    )
