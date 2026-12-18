"""Contract tests for python-ai Anthropic exception mapping, WebEnricher tool loop, and FlavorEmbedder."""
from __future__ import annotations

import types
import unittest
from unittest.mock import patch

import anthropic
import httpx
from fastapi.testclient import TestClient

from app import main as ai_main


def _fake_response(status_code: int) -> httpx.Response:
    req = httpx.Request("POST", "https://api.bizrouter.ai/v1/messages")
    return httpx.Response(status_code=status_code, request=req)


class PythonAiContractTest(unittest.TestCase):
    def setUp(self):
        self.client = TestClient(ai_main.app, raise_server_exceptions=False)
        self.headers = {"X-Internal-Token": ai_main.INTERNAL_TOKEN}

    def test_anthropic_exception_mapping(self):
        req = httpx.Request("POST", "https://api.bizrouter.ai/v1/messages")
        cases = [
            (anthropic.AuthenticationError("bad key", response=_fake_response(401), body=None), 401, "llm_auth_error"),
            (anthropic.PermissionDeniedError("denied", response=_fake_response(403), body=None), 403, "llm_permission_denied"),
            (anthropic.NotFoundError("no model", response=_fake_response(404), body=None), 404, "llm_model_not_found"),
            (anthropic.RateLimitError("slow down", response=_fake_response(429), body=None), 429, "llm_rate_limited"),
            (anthropic.APITimeoutError(request=req), 504, "llm_timeout"),
            (anthropic.APIConnectionError(request=req), 502, "llm_connection_error"),
        ]
        for exc, expected_status, expected_code in cases:
            with self.subTest(expected_status=expected_status):
                fake_client = types.SimpleNamespace(
                    messages=types.SimpleNamespace(create=lambda **kwargs: (_ for _ in ()).throw(exc))
                )
                with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
                     patch.object(ai_main, "_bizrouter_client", return_value=fake_client):
                    resp = self.client.post(
                        "/internal/v1/reviews/analyze",
                        json={"body": "강렬한 피트와 바닐라 여운", "category": "위스키"},
                        headers=self.headers,
                    )
                    self.assertEqual(resp.status_code, expected_status)
                    self.assertEqual(resp.json()["error"]["code"], expected_code)

    def test_enrich_uses_web_search_tool_and_pause_turn_loop(self):
        calls = []

        def fake_create(**kwargs):
            calls.append(kwargs)
            if len(calls) == 1:
                return types.SimpleNamespace(stop_reason="pause_turn", content=[])
            tool_block = types.SimpleNamespace(
                type="tool_use",
                name="emit_product",
                input={
                    "found": True,
                    "name": "Kilchoman Sanaig",
                    "producer": "Kilchoman",
                    "category": "위스키",
                    "country": "스코틀랜드",
                    "region": "Islay",
                    "abv": 46.0,
                    "age": None,
                    "vintage": None,
                    "price_usd": 75.0,
                    "rarity": "일반유통",
                    "description": "Sherry matured Islay single malt",
                    "confidence": 0.9,
                },
            )
            return types.SimpleNamespace(stop_reason="tool_use", content=[tool_block])

        fake_client = types.SimpleNamespace(messages=types.SimpleNamespace(create=fake_create))
        with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
             patch.object(ai_main, "WEB_ENRICH_ENABLED", True), \
             patch.object(ai_main, "_bizrouter_client", return_value=fake_client):
            resp = self.client.post(
                "/internal/v1/enrich",
                json={"producer": "Kilchoman", "expression": "Sanaig"},
                headers=self.headers,
            )
            self.assertEqual(resp.status_code, 200)
            self.assertEqual(len(calls), 2)
            tool_types = [t.get("type") or t.get("name") for t in calls[0]["tools"]]
            self.assertIn("web_search_20250305", tool_types)
            self.assertIn("emit_product", tool_types)
            self.assertEqual(resp.json()["product"]["name"], "Kilchoman Sanaig")

    def test_load_embedder_warmup_rejects_broken_transform_and_reports_honest_health(self):
        broken_embedder = types.SimpleNamespace(
            is_fitted=True,
            n_components=3,
            transform_one=lambda _vec: (_ for _ in ()).throw(KeyError(78)),
        )
        with patch.object(ai_main, "FLAVOR_MODEL_PATH", "/tmp/fake_broken.pkl"), \
             patch("os.path.exists", return_value=True), \
             patch.object(ai_main.FlavorEmbedder, "load", return_value=broken_embedder):
            self.assertIsNone(ai_main._load_embedder())

        with patch.object(ai_main, "_EMBEDDER", None):
            resp = self.client.get("/internal/health", headers=self.headers)
            self.assertEqual(resp.status_code, 200)
            self.assertFalse(resp.json()["flavor_space_fitted"])


if __name__ == "__main__":
    unittest.main()
