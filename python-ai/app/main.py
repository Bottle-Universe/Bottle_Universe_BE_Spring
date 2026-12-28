"""Stateless Python 3.10 AI Microservice (ADR-0001).

Spring Boot Core handles 100% of external client contracts, authentication, and PostgreSQL
transactions. This service executes isolated Vision extraction, Claude Web Search Enrich
(`web_search_20250305` + `pause_turn` + `emit_product`), Flavor vectorization/UMAP 3D
positioning (`FlavorEmbedder`), and Long-Review BizRouter LLM analysis behind `X-Internal-Token`.
"""
from __future__ import annotations

import asyncio
import hmac
import json
import logging
import os
import re
import threading
import time
from contextlib import asynccontextmanager
from typing import Any, Optional

import anthropic
import httpx
from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from app.embedder import FlavorEmbedder

logger = logging.getLogger("python_ai")

APP_ENV = os.getenv("APP_ENV", "development").strip().lower()
INTERNAL_TOKEN = os.getenv("PYTHON_AI_INTERNAL_TOKEN", "dev-internal-token")
BIZROUTER_BASE_URL = os.getenv("BIZROUTER_BASE_URL", "https://api.bizrouter.ai")
BIZROUTER_API_KEY = os.getenv("BIZROUTER_API_KEY", "").strip()
WEB_ENRICH_ENABLED = os.getenv("WEB_ENRICH_ENABLED", "false").strip().lower() in ("1", "true", "yes")
ENRICH_TOTAL_DEADLINE_SECONDS = float(os.getenv("ENRICH_TOTAL_DEADLINE_SECONDS", "38.0"))
VISION_TIMEOUT_SECONDS = float(os.getenv("VISION_TIMEOUT_SECONDS", "20.0"))
if VISION_TIMEOUT_SECONDS <= 0:
    VISION_TIMEOUT_SECONDS = 20.0
VISION_MAX_CONCURRENT = int(os.getenv("VISION_MAX_CONCURRENT", "10"))
if VISION_MAX_CONCURRENT <= 0:
    VISION_MAX_CONCURRENT = 10
_VISION_INFLIGHT_LOCK = threading.Lock()
_VISION_INFLIGHT = 0
VISION_MODEL = os.getenv("VISION_MODEL", "anthropic/claude-sonnet-5.6")
ENRICH_MODEL = os.getenv("ENRICH_MODEL", "anthropic/claude-sonnet-5.6")
# Sonnet 5.6은 생각을 끌 수 없고, 생각에 쓴 토큰도 max_tokens에 들어간다. 답의 길이에만 맞추면 답이 잘린다.
VISION_MAX_TOKENS = 2048
ENRICH_MAX_TOKENS = 4096
# 기본값(medium)보다 덜 생각하게 한다. 지금 쓰는 SDK에는 이 항목이 없어 extra_body로 보낸다.
LOW_EFFORT = {"output_config": {"effort": "low"}}
FLAVOR_MODEL = os.getenv("FLAVOR_MODEL", "anthropic/claude-haiku-4-5")
REVIEW_ANALYSIS_MODEL = os.getenv("REVIEW_ANALYSIS_MODEL", "anthropic/claude-opus-5.5")
FLAVOR_MODEL_PATH = os.getenv("BOTTLE_FLAVOR_MODEL_PATH", "")
PROMPT_VERSION = "review-flavor-v2"

WEB_SEARCH_TOOL = {"type": "web_search_20250305", "name": "web_search", "max_uses": 4}
EMIT_PRODUCT_TOOL = {
    "name": "emit_product",
    "description": "웹 조사로 확인한 술 정보를 구조화해 반환. 확인 불가면 found=false.",
    "input_schema": {
        "type": "object",
        "properties": {
            "found": {"type": "boolean"},
            "name": {"type": ["string", "null"]},
            "producer": {"type": ["string", "null"]},
            "category": {"type": ["string", "null"], "enum": ["위스키", "와인", "맥주", "사케", "기타", None]},
            "country": {"type": ["string", "null"]},
            "region": {"type": ["string", "null"]},
            "abv": {"type": ["number", "null"]},
            "age": {"type": ["integer", "null"]},
            "vintage": {"type": ["integer", "null"]},
            "price_usd": {"type": ["number", "null"]},
            "rarity": {"type": ["string", "null"]},
            "description": {"type": ["string", "null"]},
            "confidence": {"type": "number"},
        },
        "required": ["found", "name", "producer", "category", "abv", "age", "vintage", "confidence"],
    },
}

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

BASELINES = {
    "whisky": [3, 1, 1, 1, 6, 0, 7, 7, 4, 2, 4, 6, 4, 1, 2],
    "wine": [3, 6, 2, 5, 5, 0, 3, 5, 6, 4, 1, 3, 2, 2, 0],
    "beer": [3, 2, 2, 1, 4, 7, 2, 4, 3, 3, 3, 1, 2, 5, 0],
    "sake": [4, 3, 5, 0, 4, 1, 3, 4, 5, 4, 1, 1, 1, 4, 0],
}

CATEGORY_ALIASES = {
    "위스키": "whisky", "증류주": "whisky", "whisky": "whisky", "whiskey": "whisky",
    "와인": "wine", "wine": "wine",
    "맥주": "beer", "beer": "beer",
    "사케": "sake", "sake": "sake", "청주": "sake",
}

_EMBEDDER: Optional[FlavorEmbedder] = None


def _load_embedder() -> Optional[FlavorEmbedder]:
    if not FLAVOR_MODEL_PATH or not os.path.exists(FLAVOR_MODEL_PATH):
        return None
    try:
        emb = FlavorEmbedder.load(FLAVOR_MODEL_PATH)
        if not emb.is_fitted:
            return None
        # Warmup smoke verification: guarantees Numba/UMAP transform actually works before reporting fitted=True
        emb.transform_one([3.0] * len(AXES))
        return emb
    except Exception as exc:
        logger.warning("Embedder load/warmup failed from %s (%s); reporting flavor_space_fitted=False", FLAVOR_MODEL_PATH, exc)
        return None


@asynccontextmanager
async def lifespan(_app: FastAPI):
    global _EMBEDDER
    if APP_ENV == "production" and (not INTERNAL_TOKEN or INTERNAL_TOKEN == "dev-internal-token"):
        raise RuntimeError("PYTHON_AI_INTERNAL_TOKEN must be set to a strong non-default value in production")
    _EMBEDDER = _load_embedder()
    yield
    _EMBEDDER = None


app = FastAPI(title="Bottle Universe Python 3.10 AI Service", version="0.3.0", lifespan=lifespan)


# ── Anthropic SDK Exception Handlers (P1-C: exact HTTP status mapping for Spring CB/Cooldown) ──
@app.exception_handler(anthropic.AuthenticationError)
async def _handle_auth_error(_req: Request, _exc: anthropic.AuthenticationError):
    return JSONResponse(status_code=401, content={"error": {"code": "llm_auth_error"}})


@app.exception_handler(anthropic.PermissionDeniedError)
async def _handle_perm_error(_req: Request, _exc: anthropic.PermissionDeniedError):
    return JSONResponse(status_code=403, content={"error": {"code": "llm_permission_denied"}})


@app.exception_handler(anthropic.NotFoundError)
async def _handle_not_found(_req: Request, _exc: anthropic.NotFoundError):
    return JSONResponse(status_code=404, content={"error": {"code": "llm_model_not_found"}})


@app.exception_handler(anthropic.RateLimitError)
async def _handle_rate_limit(_req: Request, _exc: anthropic.RateLimitError):
    return JSONResponse(status_code=429, content={"error": {"code": "llm_rate_limited"}})


@app.exception_handler(anthropic.APITimeoutError)
async def _handle_timeout(_req: Request, _exc: anthropic.APITimeoutError):
    return JSONResponse(status_code=504, content={"error": {"code": "llm_timeout"}})


@app.exception_handler(anthropic.APIConnectionError)
async def _handle_conn_error(_req: Request, _exc: anthropic.APIConnectionError):
    return JSONResponse(status_code=502, content={"error": {"code": "llm_connection_error"}})


@app.exception_handler(anthropic.APIStatusError)
async def _handle_status_error(_req: Request, exc: anthropic.APIStatusError):
    status = exc.status_code if 400 <= exc.status_code < 500 else 502
    return JSONResponse(status_code=status, content={"error": {"code": "llm_upstream_error"}})


def require_internal_token(x_internal_token: Optional[str] = Header(default=None)) -> None:
    if not x_internal_token or not hmac.compare_digest(x_internal_token, INTERNAL_TOKEN):
        raise HTTPException(status_code=401, detail={"code": "unauthorized_internal_call"})


def _bizrouter_client(title: str, timeout: float = 45.0) -> anthropic.Anthropic:
    return anthropic.Anthropic(
        api_key=BIZROUTER_API_KEY,
        base_url=BIZROUTER_BASE_URL,
        timeout=timeout,
        max_retries=0,
        default_headers={"X-Title": title},
    )


def _bizrouter_vision_async_client(timeout: float) -> anthropic.AsyncAnthropic:
    # Apply 5s connect timeout cap only to vision calls; total wall-clock deadline is enforced via asyncio.wait_for.
    return anthropic.AsyncAnthropic(
        api_key=BIZROUTER_API_KEY,
        base_url=BIZROUTER_BASE_URL,
        timeout=httpx.Timeout(timeout, connect=min(5.0, timeout)),
        max_retries=0,
        default_headers={"X-Title": "bottle-universe-vision"},
    )


def _try_acquire_vision_slot() -> bool:
    global _VISION_INFLIGHT
    with _VISION_INFLIGHT_LOCK:
        if _VISION_INFLIGHT >= VISION_MAX_CONCURRENT:
            return False
        _VISION_INFLIGHT += 1
        return True


def _release_vision_slot() -> None:
    global _VISION_INFLIGHT
    with _VISION_INFLIGHT_LOCK:
        _VISION_INFLIGHT = max(0, _VISION_INFLIGHT - 1)


def _estimate_base64_bytes(b64: Optional[str]) -> int:
    if not b64:
        return 0
    s = b64.strip()
    if s.startswith("data:") and "," in s:
        s = s.split(",", 1)[1].strip()
    if not s:
        return 0
    padding = 2 if s.endswith("==") else (1 if s.endswith("=") else 0)
    return max(0, (len(s) * 3) // 4 - padding)


_UPSTREAM_IMAGE_ERROR_MARKERS = (
    "could not process image",
    "invalid image",
    "image does not match",
    "unsupported image",
    "corrupt image",
    "image exceeds",
    "image is too large",
    "image dimensions",
    "image cannot be",
    "failed to decode image",
    "invalid base64",
)


def _is_upstream_image_rejection(exc: anthropic.APIStatusError) -> bool:
    if exc.status_code == 413:
        return True
    if exc.status_code != 400:
        return False
    parts: list[str] = []
    body = getattr(exc, "body", None)
    if isinstance(body, dict):
        err = body.get("error")
        if isinstance(err, dict) and isinstance(err.get("message"), str):
            parts.append(err["message"])
        if isinstance(body.get("message"), str):
            parts.append(body["message"])
    elif isinstance(body, str):
        parts.append(body)
    parts.append(str(exc))
    combined = " ".join(parts).lower()
    return any(marker in combined for marker in _UPSTREAM_IMAGE_ERROR_MARKERS)


def _map_vision_failure(exc: Exception) -> tuple[str, str, int, str]:
    """Return (log_reason, upstream_status_str, http_status, error_code) with no sensitive data."""
    if isinstance(exc, (asyncio.TimeoutError, TimeoutError, anthropic.APITimeoutError)):
        return ("timeout", "none", 504, "llm_timeout")
    if isinstance(exc, anthropic.APIConnectionError):
        return ("llm_connection_error", "none", 502, "llm_connection_error")
    if isinstance(exc, anthropic.AuthenticationError):
        return ("upstream_error", str(exc.status_code), 401, "llm_auth_error")
    if isinstance(exc, anthropic.PermissionDeniedError):
        return ("upstream_error", str(exc.status_code), 403, "llm_permission_denied")
    if isinstance(exc, anthropic.NotFoundError):
        return ("upstream_error", str(exc.status_code), 404, "llm_model_not_found")
    if isinstance(exc, anthropic.RateLimitError):
        return ("rate_limited", str(exc.status_code), 429, "llm_rate_limited")
    if isinstance(exc, anthropic.APIStatusError):
        if _is_upstream_image_rejection(exc):
            return ("invalid_image", str(exc.status_code), 422, "invalid_image")
        status = exc.status_code if 400 <= exc.status_code < 500 else 502
        return ("upstream_error", str(exc.status_code), status, "llm_upstream_error")
    if isinstance(exc, HTTPException):
        return ("invalid_llm_output", str(exc.status_code), 502, "invalid_llm_output")
    return ("unexpected_error", "none", 502, "llm_upstream_error")


def _extract_json_object(raw_text: str) -> dict[str, Any]:
    start, end = raw_text.find("{"), raw_text.rfind("}")
    if start == -1 or end <= start:
        raise HTTPException(status_code=502, detail={"code": "invalid_llm_output"})
    try:
        parsed = json.loads(raw_text[start : end + 1])
    except json.JSONDecodeError as exc:
        raise HTTPException(status_code=502, detail={"code": "invalid_llm_output"}) from exc
    if not isinstance(parsed, dict):
        raise HTTPException(status_code=502, detail={"code": "invalid_llm_output"})
    return parsed


def _norm_age(val: Any) -> Optional[int]:
    if val is None or val == "":
        return None
    m = re.search(r"\d+", str(val))
    return int(m.group()) if m else None


def _clean_text(val: Any) -> Optional[str]:
    if not isinstance(val, str):
        return None
    cleaned = val.strip()
    return cleaned if cleaned else None


def _stub_vectorize(text: str, category: Optional[str]) -> dict[str, Any]:
    scores: dict[str, Optional[int]] = {axis: None for axis in AXES}
    lower = (text or "").lower()
    if any(k in lower for k in ("피트", "스모키", "peat", "smoky")):
        scores["peat_smoky"] = 8
    if any(k in lower for k in ("바닐라", "오크", "vanilla", "oak")):
        scores["oak_vanilla"] = 7
    if any(k in lower for k in ("달콤", "단맛", "sweet", "honey")):
        scores["sweet"] = 6
    known = [ax for ax in AXES if scores[ax] is not None]
    canon = CATEGORY_ALIASES.get((category or "").strip().lower()) or CATEGORY_ALIASES.get((category or "").strip())
    return {
        "scores": scores,
        "labels": LABELS,
        "known": known,
        "coverage": round(len(known) / len(AXES), 3),
        "category": canon,
        "source": "stub",
    }


class VisionExtractIn(BaseModel):
    image_base64: Optional[str] = Field(default=None, max_length=15_000_000)
    mime: Optional[str] = Field(default=None, max_length=64)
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
    text: str = Field(max_length=6000)
    category: Optional[str] = None


class FlavorPositionIn(BaseModel):
    text: Optional[str] = Field(default=None, max_length=6000)
    scores: Optional[dict[str, Optional[int]]] = None
    category: Optional[str] = None


class ReviewAnalyzeIn(BaseModel):
    body: str = Field(min_length=1, max_length=6000)
    category: Optional[str] = None


@app.get("/internal/live")
def internal_live():
    """Unauthenticated minimal liveness probe for container healthchecks."""
    return {"status": "alive"}


@app.get("/internal/health", dependencies=[Depends(require_internal_token)])
def internal_health():
    has_key = bool(BIZROUTER_API_KEY)
    enrich_ready = has_key and WEB_ENRICH_ENABLED
    fitted = _EMBEDDER is not None and _EMBEDDER.is_fitted
    return {
        "status": "ok",
        "gateway": "bizrouter",
        "model": REVIEW_ANALYSIS_MODEL,
        "extractor": "claude_vision" if has_key else "stub",
        "enricher": "web-search" if enrich_ready else "disabled",
        "vectorizer": "llm" if has_key else "stub",
        "flavor_space_fitted": fitted,
        "flavor_dims": _EMBEDDER.n_components if fitted else 3,
    }


@app.post("/internal/v1/vision/extract", dependencies=[Depends(require_internal_token)])
async def extract_label(body: VisionExtractIn):
    hint = body.hint or {}
    if not BIZROUTER_API_KEY or not body.image_base64:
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

    mime = body.mime if body.mime in ("image/jpeg", "image/png", "image/webp", "image/gif") else "image/jpeg"
    image_bytes = _estimate_base64_bytes(body.image_base64)
    if not _try_acquire_vision_slot():
        logger.warning(
            "vision_extract_failed reason=concurrency_limit upstream_status=none elapsed_ms=0 image_bytes=%d timeout_s=%.1f exception=ConcurrencyLimit",
            image_bytes,
            VISION_TIMEOUT_SECONDS,
        )
        return JSONResponse(status_code=503, content={"error": {"code": "vision_overloaded"}})

    started = time.monotonic()
    prompt = (
        "Read the bottle label in this image and return ONLY a single JSON object with keys: "
        "producer, brand, expression, age, abv (number or null), cask, vintage, category "
        "(one of 위스키, 와인, 맥주, 사케 or null), country, confidence (0..1 float). "
        "Use null for unknown fields."
    )
    try:
        async with _bizrouter_vision_async_client(VISION_TIMEOUT_SECONDS) as client:
            resp = await asyncio.wait_for(
                client.messages.create(
                    model=VISION_MODEL,
                    max_tokens=VISION_MAX_TOKENS,
                    extra_body=LOW_EFFORT,
                    messages=[{
                        "role": "user",
                        "content": [
                            {"type": "image", "source": {"type": "base64", "media_type": mime, "data": body.image_base64}},
                            {"type": "text", "text": prompt},
                        ],
                    }],
                ),
                timeout=VISION_TIMEOUT_SECONDS,
            )
            stop_reason = getattr(resp, "stop_reason", None)
            if stop_reason not in (None, "end_turn"):
                logger.warning("vision_extract stopped early stop_reason=%s", stop_reason)
            text = "\n".join(b.text for b in resp.content if getattr(b, "type", None) == "text")
            parsed = _extract_json_object(text)
    except asyncio.CancelledError:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        logger.warning(
            "vision_extract_failed reason=cancelled upstream_status=none elapsed_ms=%d image_bytes=%d timeout_s=%.1f exception=CancelledError",
            elapsed_ms,
            image_bytes,
            VISION_TIMEOUT_SECONDS,
        )
        raise
    except Exception as exc:
        elapsed_ms = int((time.monotonic() - started) * 1000)
        reason, upstream_status, http_status, error_code = _map_vision_failure(exc)
        logger.warning(
            "vision_extract_failed reason=%s upstream_status=%s elapsed_ms=%d image_bytes=%d timeout_s=%.1f exception=%s",
            reason,
            upstream_status,
            elapsed_ms,
            image_bytes,
            VISION_TIMEOUT_SECONDS,
            type(exc).__name__,
        )
        return JSONResponse(status_code=http_status, content={"error": {"code": error_code}})
    finally:
        _release_vision_slot()
    return {
        "producer": parsed.get("producer") or hint.get("producer"),
        "brand": parsed.get("brand") or hint.get("brand"),
        "expression": parsed.get("expression") or hint.get("expression"),
        "age": str(parsed["age"]) if parsed.get("age") is not None else hint.get("age"),
        "abv": parsed.get("abv") if parsed.get("abv") is not None else hint.get("abv"),
        "cask": parsed.get("cask") or hint.get("cask"),
        "vintage": str(parsed["vintage"]) if parsed.get("vintage") is not None else hint.get("vintage"),
        "category": parsed.get("category") or hint.get("category"),
        "country": parsed.get("country") or hint.get("country"),
        "confidence": parsed.get("confidence", 0.8),
    }


@app.post("/internal/v1/enrich", dependencies=[Depends(require_internal_token)])
def enrich_product(body: EnrichIn):
    """Port of Bottle_Universe_BE WebEnricher: web_search_20250305 + pause_turn loop + emit_product."""
    if not BIZROUTER_API_KEY or not WEB_ENRICH_ENABLED:
        return {"product": None}

    age_num = _norm_age(body.age)
    vint_num = _norm_age(body.vintage)
    bits = [
        _clean_text(body.producer),
        _clean_text(body.expression),
        f"{age_num}년" if age_num else None,
        str(vint_num) if vint_num else None,
        f"{body.abv}%" if body.abv else None,
    ]
    label = " ".join(b for b in bits if b)
    if not label:
        return {"product": None}
    query = (
        f"다음 술병 라벨 정보를 웹에서 조사해줘: '{label}'. "
        "웹 검색 결과로 실제 유통 제품임이 확인된 공식 제품명(name)·생산자(producer)·주종·원산지·도수·숙성년수/빈티지·대략 시세·희소가치를 확인하고, "
        "마지막에 반드시 emit_product 도구로 구조화해 반환해. "
        "실제 제품으로 확인되지 않거나 공식 제품명을 확인할 수 없으면 사용자 입력 문구를 그대로 돌려주지 말고 반드시 found=false로 반환해."
    )

    deadline = time.monotonic() + ENRICH_TOTAL_DEADLINE_SECONDS
    messages: list[dict[str, Any]] = [{"role": "user", "content": query}]
    for _ in range(6):
        remaining = deadline - time.monotonic()
        if remaining <= 1.0:
            logger.warning("web_search enrich exceeded total deadline (%.1fs); returning MISS", ENRICH_TOTAL_DEADLINE_SECONDS)
            break
        client = _bizrouter_client("bottle-universe-enrich", timeout=min(15.0, remaining))
        try:
            resp = client.messages.create(
                model=ENRICH_MODEL,
                max_tokens=ENRICH_MAX_TOKENS,
                extra_body=LOW_EFFORT,
                tools=[WEB_SEARCH_TOOL, EMIT_PRODUCT_TOOL],
                messages=messages,
            )
        except anthropic.APIError as exc:
            if len(messages) == 1:
                raise
            # 앞선 호출이 이미 검색해 비용이 들었다. Java는 504를 받으면 사용자가 쓴 횟수를 돌려주지 않는다.
            logger.warning("web_search enrich interrupted after pause_turn: %s", type(exc).__name__)
            return JSONResponse(status_code=504, content={"error": {"code": "web_search_interrupted"}})
        stop_reason = getattr(resp, "stop_reason", None)
        emit = next(
            (
                b.input
                for b in resp.content
                if getattr(b, "type", None) == "tool_use" and getattr(b, "name", None) == "emit_product"
            ),
            None,
        )
        # 답이 중간에 끊기면 도구 호출도 값이 빠진 채로 올 수 있어, 끝까지 쓴 호출만 받는다.
        if isinstance(emit, dict) and stop_reason == "tool_use":
            if emit.get("found") is not True:
                return {"product": None}
            # Never fall back to user-submitted request fields (producer/expression/cask) or placeholder strings.
            name = _clean_text(emit.get("name"))
            category = _clean_text(emit.get("category"))
            if not name or name == "(미상)" or not category:
                return {"product": None}
            producer = _clean_text(emit.get("producer"))
            attrs = {
                "producer": producer,
                "age": emit.get("age"),
                "vintage": emit.get("vintage"),
                "abv": emit.get("abv"),
                "price_usd": emit.get("price_usd"),
                "rarity": _clean_text(emit.get("rarity")),
                "web_confidence": emit.get("confidence"),
            }
            return {
                "product": {
                    "id": "",
                    "name": name,
                    "brand": producer or "",
                    "category": category,
                    "variety": "",
                    "abv": emit.get("abv"),
                    "country": _clean_text(emit.get("country")) or "",
                    "region": _clean_text(emit.get("region")) or "",
                    "description": _clean_text(emit.get("description")) or "",
                    "attributes": attrs,
                    "source": "web_ondemand",
                }
            }
        if stop_reason == "pause_turn":
            messages.append({"role": "assistant", "content": resp.content})
            continue
        logger.warning("web_search enrich ended without emit_product stop_reason=%s", stop_reason)
        break
    return {"product": None}


@app.post("/internal/v1/flavor/vectorize", dependencies=[Depends(require_internal_token)])
def vectorize_flavor(body: FlavorVectorizeIn):
    if not BIZROUTER_API_KEY:
        return _stub_vectorize(body.text, body.category)
    client = _bizrouter_client("bottle-universe-flavor-vec", timeout=7.0)
    prompt = (
        f"Score only the flavor axes explicitly mentioned in this tasting note on an integer 0..10 scale "
        f"(null if not mentioned). Allowed keys: {', '.join(AXES)}. Return ONLY JSON {{\"scores\": {{...}}}}.\n"
        f"Category: {body.category or 'unknown'}\nText: {body.text}"
    )
    resp = client.messages.create(
        model=FLAVOR_MODEL,
        max_tokens=512,
        messages=[{"role": "user", "content": prompt}],
    )
    text = "\n".join(b.text for b in resp.content if getattr(b, "type", None) == "text")
    parsed = _extract_json_object(text)
    raw_scores = parsed.get("scores") if isinstance(parsed.get("scores"), dict) else {}
    scores: dict[str, Optional[int]] = {}
    for ax in AXES:
        val = raw_scores.get(ax)
        scores[ax] = max(0, min(10, int(val))) if isinstance(val, int) and not isinstance(val, bool) else None
    known = [ax for ax in AXES if scores[ax] is not None]
    canon = CATEGORY_ALIASES.get((body.category or "").strip().lower()) or CATEGORY_ALIASES.get((body.category or "").strip())
    return {
        "scores": scores,
        "labels": LABELS,
        "known": known,
        "coverage": round(len(known) / len(AXES), 3),
        "category": canon,
        "source": "llm",
    }


@app.post("/internal/v1/flavor/position", dependencies=[Depends(require_internal_token)])
def position_flavor(body: FlavorPositionIn):
    if not body.text and not body.scores:
        raise HTTPException(status_code=400, detail={"code": "text_or_scores_required"})
    if _EMBEDDER is None or not _EMBEDDER.is_fitted:
        raise HTTPException(status_code=409, detail={"code": "flavor_space_not_built"})
    if body.scores is not None:
        scores = {ax: body.scores.get(ax) for ax in AXES}
        known = [ax for ax in AXES if scores[ax] is not None]
        canon = CATEGORY_ALIASES.get((body.category or "").strip().lower()) or CATEGORY_ALIASES.get((body.category or "").strip())
        flavor = {
            "scores": scores,
            "labels": LABELS,
            "known": known,
            "coverage": round(len(known) / len(AXES), 3),
            "category": canon,
            "source": "input",
        }
    else:
        flavor = vectorize_flavor(FlavorVectorizeIn(text=body.text or "", category=body.category))
        scores = flavor["scores"]
        canon = flavor["category"]
    baseline = BASELINES.get(canon or "", [3, 3, 2, 2, 5, 2, 4, 5, 4, 3, 2, 3, 2, 3, 0])
    vec = [float(scores[ax] if scores[ax] is not None else baseline[i]) for i, ax in enumerate(AXES)]
    coords = _EMBEDDER.transform_one(vec)
    return {"coordinates": coords, "flavor": flavor}


@app.post("/internal/v1/reviews/analyze", dependencies=[Depends(require_internal_token)])
def analyze_review(body: ReviewAnalyzeIn):
    if not BIZROUTER_API_KEY:
        raise HTTPException(status_code=401, detail={"code": "bizrouter_api_key_missing"})

    client = _bizrouter_client("bottle-universe-review-analysis", timeout=45.0)
    prompt = (
        "Extract only flavor axes explicitly supported by verbatim quotes in <review>. "
        'Return strict JSON: {"flavors": [{"axis": ..., "score": 0-10 int, "evidence": "verbatim quote"}]}.\n'
        f"Category: {body.category or 'unknown'}\n"
        f"<review>\n{body.body}\n</review>"
    )
    resp = client.messages.create(
        model=REVIEW_ANALYSIS_MODEL,
        max_tokens=1024,
        messages=[{"role": "user", "content": prompt}],
    )
    text_parts = [block.text for block in resp.content if getattr(block, "type", None) == "text"]
    parsed = _extract_json_object("\n".join(text_parts).strip())
    return {
        "flavors": parsed.get("flavors", []),
        "model_name": REVIEW_ANALYSIS_MODEL,
        "prompt_version": PROMPT_VERSION,
    }
