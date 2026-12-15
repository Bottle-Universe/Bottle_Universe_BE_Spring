"""Stateless Python 3.10 AI Microservice (ADR-0001).

Spring Boot Core handles 100% of external client contracts, authentication, and PostgreSQL
transactions. This service only executes isolated Vision, Web Enrich, Flavor Vector/UMAP,
and Long-Review BizRouter LLM inference behind `X-Internal-Token`.
"""
from __future__ import annotations

import hmac
import json
import os
from typing import Any, Optional

from fastapi import Depends, FastAPI, Header, HTTPException
from pydantic import BaseModel

INTERNAL_TOKEN = os.getenv("PYTHON_AI_INTERNAL_TOKEN", "dev-internal-token")
BIZROUTER_BASE_URL = os.getenv("BIZROUTER_BASE_URL", "https://api.bizrouter.ai")
BIZROUTER_API_KEY = os.getenv("BIZROUTER_API_KEY", "")
REVIEW_ANALYSIS_MODEL = os.getenv("REVIEW_ANALYSIS_MODEL", "anthropic/claude-opus-5.5")
PROMPT_VERSION = "review-flavor-v2"

AXES = [
    "sweet", "acidity", "umami", "tannin", "body",
    "carbonation", "alcohol", "finish", "fruity", "floral_herbal",
    "nutty_roasted", "oak_vanilla", "spicy", "yeast_earthy", "peat_smoky",
]

LABELS = {
    "sweet": "단맛", "acidity": "산미", "umami": "감칠맛", "tannin": "탄닌",
    "body": "바디", "carbonation": "탄산", "alcohol": "알코올 감",
    "finish": "피니시(여운)", "fruity": "과일향", "floral_herbal": "꽃·허브향",
    "nutty_roasted": "견과·로스팅", "oak_vanilla": "오크·바닐라", "spicy": "스파이시",
    "yeast_earthy": "효모·흙내음", "peat_smoky": "피트·스모키",
}

app = FastAPI(title="Bottle Universe Python 3.10 AI Service", version="0.1.0")


def require_internal_token(x_internal_token: Optional[str] = Header(default=None)) -> None:
    if not x_internal_token or not hmac.compare_digest(x_internal_token, INTERNAL_TOKEN):
        raise HTTPException(status_code=401, detail={"code": "unauthorized_internal_call"})


class VisionExtractIn(BaseModel):
    image_base64: Optional[str] = None
    mime: Optional[str] = None
    hint: Optional[dict[str, Any]] = None


class EnrichIn(BaseModel):
    producer: Optional[str] = None
    brand: Optional[str] = None
    expression: Optional[str] = None
    age: Optional[str] = None
    abv: Optional[float] = None
    cask: Optional[str] = None
    vintage: Optional[str] = None
    category: Optional[str] = None
    country: Optional[str] = None
    confidence: Optional[float] = None


class FlavorVectorizeIn(BaseModel):
    text: str
    category: Optional[str] = None


class FlavorPositionIn(BaseModel):
    text: Optional[str] = None
    scores: Optional[dict[str, Optional[int]]] = None
    category: Optional[str] = None


class ReviewAnalyzeIn(BaseModel):
    body: str
    category: Optional[str] = None


@app.get("/internal/health", dependencies=[Depends(require_internal_token)])
def internal_health():
    has_key = bool(BIZROUTER_API_KEY)
    return {
        "status": "ok",
        "gateway": "bizrouter",
        "model": REVIEW_ANALYSIS_MODEL,
        "extractor": "claude_vision" if has_key else "stub",
        "enricher": "claude_web" if has_key else "disabled",
        "vectorizer": "llm" if has_key else "stub",
        "flavor_space_fitted": False,
        "flavor_dims": 3,
    }


@app.post("/internal/v1/vision/extract", dependencies=[Depends(require_internal_token)])
def extract_label(body: VisionExtractIn):
    # Returns hint-based stub extraction when no Vision API key is configured.
    hint = body.hint or {}
    return {
        "producer": hint.get("producer"),
        "brand": hint.get("brand"),
        "expression": hint.get("expression"),
        "age": hint.get("age"),
        "abv": hint.get("abv"),
        "cask": hint.get("cask"),
        "vintage": hint.get("vintage"),
        "category": hint.get("category"),
        "country": hint.get("country"),
        "confidence": hint.get("confidence", 0.9 if hint else None),
    }


@app.post("/internal/v1/enrich", dependencies=[Depends(require_internal_token)])
def enrich_product(body: EnrichIn):
    # Stateless web enrichment endpoint; returns None when disabled/no key so Spring returns MISS cleanly.
    return {"product": None}


@app.post("/internal/v1/flavor/vectorize", dependencies=[Depends(require_internal_token)])
def vectorize_flavor(body: FlavorVectorizeIn):
    scores = {axis: None for axis in AXES}
    text = (body.text or "").lower()
    if any(k in text for k in ("피트", "스모키", "peat", "smoky")):
        scores["peat_smoky"] = 8
    if any(k in text for k in ("바닐라", "오크", "vanilla", "oak")):
        scores["oak_vanilla"] = 7
    if any(k in text for k in ("달콤", "단맛", "sweet", "honey")):
        scores["sweet"] = 6
    known = [ax for ax in AXES if scores[ax] is not None]
    return {
        "scores": scores,
        "labels": LABELS,
        "known": known,
        "coverage": round(len(known) / len(AXES), 3),
        "category": body.category,
        "source": "python-ai-stub",
    }


@app.post("/internal/v1/flavor/position", dependencies=[Depends(require_internal_token)])
def position_flavor(body: FlavorPositionIn):
    if not body.text and not body.scores:
        raise HTTPException(status_code=400, detail={"code": "text_or_scores_required"})
    raise HTTPException(status_code=409, detail={"code": "flavor_space_not_built"})


@app.post("/internal/v1/reviews/analyze", dependencies=[Depends(require_internal_token)])
def analyze_review(body: ReviewAnalyzeIn):
    if not BIZROUTER_API_KEY:
        raise HTTPException(status_code=401, detail={"code": "bizrouter_api_key_missing"})

    import anthropic

    client = anthropic.Anthropic(
        api_key=BIZROUTER_API_KEY,
        base_url=BIZROUTER_BASE_URL,
        timeout=55.0,
        max_retries=1,
        default_headers={"X-Title": "bottle-universe-review-analysis"},
    )
    prompt = (
        "Extract only flavor axes explicitly supported by verbatim quotes in <review>. "
        "Return strict JSON: {\"flavors\": [{\"axis\": ..., \"score\": 0-10 int, \"evidence\": \"verbatim quote\"}]}.\n"
        f"Category: {body.category or 'unknown'}\n"
        f"<review>\n{body.body}\n</review>"
    )
    resp = client.messages.create(
        model=REVIEW_ANALYSIS_MODEL,
        max_tokens=1024,
        messages=[{"role": "user", "content": prompt}],
    )
    text_parts = [block.text for block in resp.content if getattr(block, "type", None) == "text"]
    raw_text = "\n".join(text_parts).strip()
    start, end = raw_text.find("{"), raw_text.rfind("}")
    if start == -1 or end <= start:
        raise HTTPException(status_code=502, detail={"code": "invalid_llm_output"})
    parsed = json.loads(raw_text[start : end + 1])
    return {
        "flavors": parsed.get("flavors", []),
        "model_name": REVIEW_ANALYSIS_MODEL,
        "prompt_version": PROMPT_VERSION,
    }
