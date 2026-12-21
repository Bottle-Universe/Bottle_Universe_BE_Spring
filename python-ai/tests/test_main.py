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

    def test_enrich_rejects_missing_or_placeholder_name_and_never_copies_user_input(self):
        # 1. Missing/blank/placeholder name with found=True MUST return product=None (never fallback to body.*)
        for bad_name in (None, "", "   ", "(미상)"):
            with self.subTest(bad_name=bad_name):
                tool_block = types.SimpleNamespace(
                    type="tool_use",
                    name="emit_product",
                    input={
                        "found": True,
                        "name": bad_name,
                        "producer": None,
                        "category": "위스키",
                        "abv": 46.0,
                        "age": None,
                        "vintage": None,
                        "confidence": 0.9,
                    },
                )
                fake_client = types.SimpleNamespace(
                    messages=types.SimpleNamespace(
                        create=lambda **kwargs: types.SimpleNamespace(stop_reason="tool_use", content=[tool_block])
                    )
                )
                with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
                     patch.object(ai_main, "WEB_ENRICH_ENABLED", True), \
                     patch.object(ai_main, "_bizrouter_client", return_value=fake_client):
                    resp = self.client.post(
                        "/internal/v1/enrich",
                        json={
                            "producer": "UserTypedProducer",
                            "expression": "UserTypedExpression",
                            "cask": "UserTypedCask",
                        },
                        headers=self.headers,
                    )
                    self.assertEqual(resp.status_code, 200)
                    self.assertIsNone(resp.json()["product"])

        # 2. Valid web-verified name but missing emit.producer MUST NOT copy body.producer or body.cask
        tool_block = types.SimpleNamespace(
            type="tool_use",
            name="emit_product",
            input={
                "found": True,
                "name": "Kilchoman Sanaig",
                "producer": None,
                "category": "위스키",
                "country": "스코틀랜드",
                "region": "Islay",
                "abv": 46.0,
                "age": None,
                "vintage": None,
                "description": None,
                "confidence": 0.85,
            },
        )
        fake_client = types.SimpleNamespace(
            messages=types.SimpleNamespace(
                create=lambda **kwargs: types.SimpleNamespace(stop_reason="tool_use", content=[tool_block])
            )
        )
        with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
             patch.object(ai_main, "WEB_ENRICH_ENABLED", True), \
             patch.object(ai_main, "_bizrouter_client", return_value=fake_client):
            resp = self.client.post(
                "/internal/v1/enrich",
                json={
                    "producer": "UserSpamProducer",
                    "expression": "UserSpamExpr",
                    "cask": "UserSpamCask",
                },
                headers=self.headers,
            )
            self.assertEqual(resp.status_code, 200)
            product = resp.json()["product"]
            self.assertEqual(product["name"], "Kilchoman Sanaig")
            self.assertEqual(product["brand"], "")
            self.assertIsNone(product["attributes"]["producer"])
            self.assertNotIn("cask", product["attributes"])
            self.assertNotIn("UserSpam", str(product))

        # 3. Blank request fields return product=None without invoking external LLM
        called = []
        with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
             patch.object(ai_main, "WEB_ENRICH_ENABLED", True), \
             patch.object(ai_main, "_bizrouter_client", side_effect=lambda *a, **kw: called.append(a)):
            resp = self.client.post(
                "/internal/v1/enrich",
                json={"producer": "   ", "expression": ""},
                headers=self.headers,
            )
            self.assertEqual(resp.status_code, 200)
            self.assertIsNone(resp.json()["product"])
            self.assertEqual(called, [])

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

    def test_vision_extract_timeout_config_and_safe_failure_logging(self):
        import base64

        self.assertEqual(ai_main.VISION_TIMEOUT_SECONDS, 20.0)
        real_client = ai_main._bizrouter_client("bottle-universe-vision", timeout=ai_main.VISION_TIMEOUT_SECONDS)
        self.assertEqual(real_client.timeout.read, 20.0)
        self.assertEqual(real_client.timeout.connect, 5.0)

        secret_raw = b"SENSITIVE_RAW_IMAGE_MARKER_BYTES_1234567890"
        secret_b64 = base64.b64encode(secret_raw).decode("ascii")
        secret_key = "sk-live-very-secret-bizrouter-key-999"
        req = httpx.Request("POST", "https://api.bizrouter.ai/v1/messages")

        # 1. Timeout -> 504 llm_timeout + structured warning log (no image content / no API key)
        captured_timeouts = []

        def make_timeout_client(_title, timeout=45.0):
            captured_timeouts.append(timeout)
            return types.SimpleNamespace(
                messages=types.SimpleNamespace(
                    create=lambda **kwargs: (_ for _ in ()).throw(anthropic.APITimeoutError(request=req))
                )
            )

        with patch.object(ai_main, "BIZROUTER_API_KEY", secret_key), \
             patch.object(ai_main, "_bizrouter_client", side_effect=make_timeout_client), \
             self.assertLogs("python_ai", level="WARNING") as cm:
            resp = self.client.post(
                "/internal/v1/vision/extract",
                json={"image_base64": secret_b64, "mime": "image/jpeg"},
                headers=self.headers,
            )
        self.assertEqual(resp.status_code, 504)
        self.assertEqual(resp.json()["error"]["code"], "llm_timeout")
        self.assertEqual(captured_timeouts, [20.0])
        joined_logs = "\n".join(cm.output)
        self.assertIn("vision_extract_failed", joined_logs)
        self.assertIn("reason=timeout", joined_logs)
        self.assertIn("upstream_status=none", joined_logs)
        self.assertIn("elapsed_ms=", joined_logs)
        self.assertIn(f"image_bytes={len(secret_raw)}", joined_logs)
        self.assertNotIn(secret_b64, joined_logs)
        self.assertNotIn("SENSITIVE_RAW_IMAGE_MARKER", joined_logs)
        self.assertNotIn(secret_key, joined_logs)

        # 2. Upstream 502 status error -> 502 llm_upstream_error + reason=upstream_error
        upstream_exc = anthropic.APIStatusError(
            "upstream failure body with sensitive token",
            response=_fake_response(502),
            body=None,
        )
        fake_upstream = types.SimpleNamespace(
            messages=types.SimpleNamespace(create=lambda **kwargs: (_ for _ in ()).throw(upstream_exc))
        )
        with patch.object(ai_main, "BIZROUTER_API_KEY", secret_key), \
             patch.object(ai_main, "_bizrouter_client", return_value=fake_upstream), \
             self.assertLogs("python_ai", level="WARNING") as cm2:
            resp2 = self.client.post(
                "/internal/v1/vision/extract",
                json={"image_base64": secret_b64, "mime": "image/jpeg"},
                headers=self.headers,
            )
        self.assertEqual(resp2.status_code, 502)
        self.assertEqual(resp2.json()["error"]["code"], "llm_upstream_error")
        joined_logs2 = "\n".join(cm2.output)
        self.assertIn("reason=upstream_error", joined_logs2)
        self.assertIn("upstream_status=502", joined_logs2)
        self.assertIn(f"image_bytes={len(secret_raw)}", joined_logs2)
        self.assertNotIn("sensitive token", joined_logs2)
        self.assertNotIn(secret_b64, joined_logs2)
        self.assertNotIn(secret_key, joined_logs2)

        # 3. Normal 200 response where model couldn't read label (all nulls) -> 200 OK
        null_resp = types.SimpleNamespace(
            content=[types.SimpleNamespace(
                type="text",
                text='{"producer":null,"brand":null,"expression":null,"age":null,"abv":null,"cask":null,"vintage":null,"category":null,"country":null,"confidence":0.0}',
            )]
        )
        fake_ok = types.SimpleNamespace(
            messages=types.SimpleNamespace(create=lambda **kwargs: null_resp)
        )
        with patch.object(ai_main, "BIZROUTER_API_KEY", secret_key), \
             patch.object(ai_main, "_bizrouter_client", return_value=fake_ok):
            resp3 = self.client.post(
                "/internal/v1/vision/extract",
                json={"image_base64": secret_b64, "mime": "image/jpeg"},
                headers=self.headers,
            )
        self.assertEqual(resp3.status_code, 200)
        self.assertIsNone(resp3.json()["producer"])
        self.assertEqual(resp3.json()["confidence"], 0.0)


if __name__ == "__main__":
    unittest.main()
