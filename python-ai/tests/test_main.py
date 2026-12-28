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

    def test_enrich_resends_thinking_and_search_blocks_unchanged_after_pause_turn(self):
        """생각 블록을 고쳐 보내면 400이 난다. SDK가 모르는 블록도 받은 그대로 다시 보내는지 실제 HTTP로 확인한다."""
        import http.server
        import json
        import threading

        paused = [
            {"type": "thinking", "thinking": "", "signature": "c2lnbmF0dXJl"},
            {"type": "server_tool_use", "id": "srvtoolu_1", "name": "web_search", "input": {"query": "Kilchoman Sanaig"}},
            {"type": "web_search_tool_result", "tool_use_id": "srvtoolu_1", "content": [
                {"type": "web_search_result", "title": "Kilchoman", "url": "https://example.com", "encrypted_content": "ZW5j", "page_age": None},
            ]},
        ]
        finished = [{"type": "tool_use", "id": "toolu_1", "name": "emit_product", "input": {
            "found": True, "name": "Kilchoman Sanaig", "producer": "Kilchoman", "category": "위스키",
            "abv": 46.0, "age": None, "vintage": None, "confidence": 0.9,
        }}]
        requests = []

        class Upstream(http.server.BaseHTTPRequestHandler):
            def log_message(self, _fmt, *_args):
                pass

            def do_POST(self):
                requests.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
                first = len(requests) == 1
                body = json.dumps({
                    "id": "msg_1", "type": "message", "role": "assistant", "model": "test",
                    "content": paused if first else finished,
                    "stop_reason": "pause_turn" if first else "tool_use",
                    "stop_sequence": None,
                    "usage": {"input_tokens": 1, "output_tokens": 1},
                }).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
                 patch.object(ai_main, "WEB_ENRICH_ENABLED", True), \
                 patch.object(ai_main, "BIZROUTER_BASE_URL", f"http://127.0.0.1:{server.server_address[1]}"):
                resp = self.client.post(
                    "/internal/v1/enrich",
                    json={"producer": "Kilchoman", "expression": "Sanaig"},
                    headers=self.headers,
                )
        finally:
            server.shutdown()
            server.server_close()
        self.assertEqual(resp.json()["product"]["name"], "Kilchoman Sanaig")
        self.assertEqual(len(requests), 2)
        self.assertEqual(requests[1]["messages"], requests[0]["messages"] + [{"role": "assistant", "content": paused}])
        self.assertEqual(requests[1]["tools"], requests[0]["tools"])
        self.assertEqual(requests[0]["output_config"], {"effort": "low"})
        self.assertGreaterEqual(requests[0]["max_tokens"], 4096)

    def test_enrich_reports_504_when_a_search_already_paid_for_is_interrupted(self):
        """Java는 504일 때 사용자의 횟수를 돌려주지 않는다. 첫 호출부터 실패하면 비용이 들지 않았으므로 504가 아니어야 한다."""
        request = httpx.Request("POST", "https://api.bizrouter.ai/v1/messages")
        for finished_calls, expected_status in ((0, 502), (1, 504)):
            calls = []

            def fake_create(**kwargs):
                calls.append(kwargs)
                if len(calls) <= finished_calls:
                    return types.SimpleNamespace(stop_reason="pause_turn", content=[])
                raise anthropic.APIConnectionError(request=request)

            fake_client = types.SimpleNamespace(messages=types.SimpleNamespace(create=fake_create))
            with self.subTest(finished_calls=finished_calls), \
                 patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
                 patch.object(ai_main, "WEB_ENRICH_ENABLED", True), \
                 patch.object(ai_main, "_bizrouter_client", return_value=fake_client):
                resp = self.client.post("/internal/v1/enrich", json={"producer": "Kilchoman"}, headers=self.headers)
                self.assertEqual(resp.status_code, expected_status)

    def test_enrich_ignores_a_tool_call_cut_off_by_max_tokens(self):
        cut_off = types.SimpleNamespace(
            type="tool_use",
            name="emit_product",
            input={"found": True, "name": "Kilchoman Sanaig", "category": "위스키"},
        )
        fake_client = types.SimpleNamespace(
            messages=types.SimpleNamespace(
                create=lambda **kwargs: types.SimpleNamespace(stop_reason="max_tokens", content=[cut_off])
            )
        )
        with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
             patch.object(ai_main, "WEB_ENRICH_ENABLED", True), \
             patch.object(ai_main, "_bizrouter_client", return_value=fake_client), \
             self.assertLogs("python_ai", level="WARNING") as logs:
            resp = self.client.post(
                "/internal/v1/enrich",
                json={"producer": "Kilchoman", "expression": "Sanaig"},
                headers=self.headers,
            )
        self.assertEqual(resp.status_code, 200)
        self.assertIsNone(resp.json()["product"])
        self.assertIn("stop_reason=max_tokens", "\n".join(logs.output))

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
        self.assertEqual(ai_main.VISION_MAX_CONCURRENT, 10)
        # 5s connect timeout cap applies ONLY to vision async client, NOT general _bizrouter_client
        general_client = ai_main._bizrouter_client("bottle-universe-enrich", timeout=15.0)
        self.assertEqual(general_client.timeout, 15.0)
        vision_client = ai_main._bizrouter_vision_async_client(ai_main.VISION_TIMEOUT_SECONDS)
        self.assertEqual(vision_client.timeout.read, 20.0)
        self.assertEqual(vision_client.timeout.connect, 5.0)

        secret_raw = b"\xff\xd8\xff\xe0SENSITIVE_RAW_IMAGE_MARKER_BYTES_1234567890"
        secret_b64 = base64.b64encode(secret_raw).decode("ascii")
        secret_key = "sk-live-very-secret-bizrouter-key-999"
        req = httpx.Request("POST", "https://api.bizrouter.ai/v1/messages")

        class _FakeAsyncClient:
            def __init__(self, handler):
                self._handler = handler
                self.closed = False
                self.messages = types.SimpleNamespace(create=self._create)

            async def _create(self, **kwargs):
                return await self._handler(**kwargs)

            async def __aenter__(self):
                return self

            async def __aexit__(self, exc_type, exc, tb):
                self.closed = True
                return False

        # 1. Timeout -> 504 llm_timeout + structured warning log (no image content / no API key)
        captured_timeouts = []

        def make_timeout_client(timeout):
            captured_timeouts.append(timeout)

            async def _raise(**_kw):
                raise anthropic.APITimeoutError(request=req)

            return _FakeAsyncClient(_raise)

        with patch.object(ai_main, "BIZROUTER_API_KEY", secret_key), \
             patch.object(ai_main, "_bizrouter_vision_async_client", side_effect=make_timeout_client), \
             self.assertLogs("python_ai", level="WARNING") as cm:
            resp = self.client.post(
                "/internal/v1/vision/extract",
                json={"image_base64": secret_b64, "mime": "image/jpeg"},
                headers=self.headers,
            )
        self.assertEqual(resp.status_code, 504)
        self.assertEqual(resp.json()["error"]["code"], "llm_timeout")
        self.assertEqual(captured_timeouts, [20.0])
        self.assertEqual(ai_main._VISION_INFLIGHT, 0)
        joined_logs = "\n".join(cm.output)
        self.assertIn("vision_extract_failed", joined_logs)
        self.assertIn("reason=timeout", joined_logs)
        self.assertIn("upstream_status=none", joined_logs)
        self.assertIn("elapsed_ms=", joined_logs)
        self.assertIn(f"image_bytes={len(secret_raw)}", joined_logs)
        self.assertNotIn(secret_b64, joined_logs)
        self.assertNotIn("SENSITIVE_RAW_IMAGE_MARKER", joined_logs)
        self.assertNotIn(secret_key, joined_logs)

        # 2. Upstream 502 / connection error / invalid LLM output / unexpected error / image-400·413 vs non-image-400 -> clean JSONResponse without traceback
        cases = [
            (
                anthropic.APIStatusError("upstream failure body with sensitive token", response=_fake_response(502), body=None),
                502, "llm_upstream_error", "reason=upstream_error", "upstream_status=502",
            ),
            (
                anthropic.BadRequestError(
                    "Could not process image",
                    response=_fake_response(400),
                    body={"type": "error", "error": {"type": "invalid_request_error", "message": "Could not process image"}},
                ),
                422, "invalid_image", "reason=invalid_image", "upstream_status=400",
            ),
            (
                anthropic.APIStatusError(
                    "Request entity too large",
                    response=_fake_response(413),
                    body={"type": "error", "error": {"type": "request_too_large", "message": "Request too large"}},
                ),
                422, "invalid_image", "reason=invalid_image", "upstream_status=413",
            ),
            (
                anthropic.BadRequestError(
                    "max_tokens: Field required",
                    response=_fake_response(400),
                    body={"type": "error", "error": {"type": "invalid_request_error", "message": "max_tokens: Field required"}},
                ),
                400, "llm_upstream_error", "reason=upstream_error", "upstream_status=400",
            ),
            (
                anthropic.BadRequestError(
                    "media_type: Extra inputs are not permitted",
                    response=_fake_response(400),
                    body={"type": "error", "error": {"type": "invalid_request_error", "message": "media_type: Extra inputs are not permitted"}},
                ),
                400, "llm_upstream_error", "reason=upstream_error", "upstream_status=400",
            ),
            (
                anthropic.BadRequestError(
                    "source.data: Field required",
                    response=_fake_response(400),
                    body={"type": "error", "error": {"type": "invalid_request_error", "message": "source.data: Field required"}},
                ),
                400, "llm_upstream_error", "reason=upstream_error", "upstream_status=400",
            ),
            (
                anthropic.APIConnectionError(request=req),
                502, "llm_connection_error", "reason=llm_connection_error", "upstream_status=none",
            ),
            (
                RuntimeError("unexpected internal secret message"),
                502, "llm_upstream_error", "reason=unexpected_error", "upstream_status=none",
            ),
        ]
        for exc, expected_status, expected_code, expected_reason, expected_up in cases:
            with self.subTest(expected_code=expected_code, expected_reason=expected_reason):
                async def _raise_case(_exc=exc, **_kw):
                    raise _exc

                with patch.object(ai_main, "BIZROUTER_API_KEY", secret_key), \
                     patch.object(ai_main, "_bizrouter_vision_async_client", return_value=_FakeAsyncClient(_raise_case)), \
                     self.assertLogs("python_ai", level="WARNING") as cm_case:
                    r = self.client.post(
                        "/internal/v1/vision/extract",
                        json={"image_base64": secret_b64, "mime": "image/jpeg"},
                        headers=self.headers,
                    )
                self.assertEqual(r.status_code, expected_status)
                self.assertEqual(r.json()["error"]["code"], expected_code)
                self.assertEqual(ai_main._VISION_INFLIGHT, 0)
                logs_case = "\n".join(cm_case.output)
                self.assertIn(expected_reason, logs_case)
                self.assertIn(expected_up, logs_case)
                self.assertNotIn("sensitive token", logs_case)
                self.assertNotIn("unexpected internal secret message", logs_case)
                self.assertNotIn(secret_b64, logs_case)
                self.assertNotIn(secret_key, logs_case)

        # Non-JSON model text -> 502 invalid_llm_output
        async def _non_json(**_kw):
            return types.SimpleNamespace(content=[types.SimpleNamespace(type="text", text="not valid json")])

        with patch.object(ai_main, "BIZROUTER_API_KEY", secret_key), \
             patch.object(ai_main, "_bizrouter_vision_async_client", return_value=_FakeAsyncClient(_non_json)), \
             self.assertLogs("python_ai", level="WARNING") as cm_bad:
            r_bad = self.client.post(
                "/internal/v1/vision/extract",
                json={"image_base64": secret_b64, "mime": "image/jpeg"},
                headers=self.headers,
            )
        self.assertEqual(r_bad.status_code, 502)
        self.assertEqual(r_bad.json()["error"]["code"], "invalid_llm_output")
        self.assertIn("reason=invalid_llm_output", "\n".join(cm_bad.output))

        # 3. Normal 200 response where model couldn't read label (all nulls) -> 200 OK
        async def _null_ok(**_kw):
            return types.SimpleNamespace(
                content=[types.SimpleNamespace(
                    type="text",
                    text='{"producer":null,"brand":null,"expression":null,"age":null,"abv":null,"cask":null,"vintage":null,"category":null,"country":null,"confidence":0.0}',
                )]
            )

        with patch.object(ai_main, "BIZROUTER_API_KEY", secret_key), \
             patch.object(ai_main, "_bizrouter_vision_async_client", return_value=_FakeAsyncClient(_null_ok)):
            resp3 = self.client.post(
                "/internal/v1/vision/extract",
                json={"image_base64": secret_b64, "mime": "image/jpeg"},
                headers=self.headers,
            )
        self.assertEqual(resp3.status_code, 200)
        self.assertIsNone(resp3.json()["producer"])
        self.assertEqual(resp3.json()["confidence"], 0.0)

    def test_vision_request_leaves_room_for_thinking_and_reads_only_the_answer(self):
        import base64

        calls = []
        answers = [
            types.SimpleNamespace(stop_reason="end_turn", content=[
                types.SimpleNamespace(type="thinking", thinking='{"producer": "생각 속의 값"}', signature="s"),
                types.SimpleNamespace(type="text", text='{"producer": "Lagavulin", "age": 16, "confidence": 0.95}'),
            ]),
            types.SimpleNamespace(stop_reason="refusal", content=[]),
        ]

        async def create(**kwargs):
            calls.append(kwargs)
            return answers[len(calls) - 1]

        class _Client:
            messages = types.SimpleNamespace(create=create)

            async def __aenter__(self):
                return self

            async def __aexit__(self, *_exc):
                return False

        def scan():
            return self.client.post(
                "/internal/v1/vision/extract",
                json={"image_base64": base64.b64encode(b"\xff\xd8\xff\xe0").decode("ascii"), "mime": "image/jpeg"},
                headers=self.headers,
            )

        with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
             patch.object(ai_main, "_bizrouter_vision_async_client", return_value=_Client()):
            read = scan()
            with self.assertLogs("python_ai", level="WARNING") as logs:
                refused = scan()

        self.assertEqual(read.json()["producer"], "Lagavulin")
        self.assertEqual(read.json()["age"], "16")
        self.assertEqual(calls[0]["extra_body"], {"output_config": {"effort": "low"}})
        self.assertGreaterEqual(calls[0]["max_tokens"], 2048)
        self.assertEqual(refused.status_code, 502)
        self.assertEqual(refused.json()["error"]["code"], "invalid_llm_output")
        self.assertIn("stop_reason=refusal", "\n".join(logs.output))

    def test_vision_wall_clock_deadline_cancels_chunked_upstream_and_enforces_concurrency_cap(self):
        import base64
        import http.server
        import threading
        import time

        client_disconnected = threading.Event()
        chunks_sent = []

        class SlowChunkedHandler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, _fmt, *_args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                if length > 0:
                    self.rfile.read(length)
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Transfer-Encoding", "chunked")
                self.end_headers()
                try:
                    # 8 chunks x 0.12s = 0.96s total, while each chunk gap (0.12s) < 0.35s deadline
                    for i in range(8):
                        chunk = b'{"x":"' + (b"a" * 32) + b'"}'
                        self.wfile.write(f"{len(chunk):x}\r\n".encode("ascii") + chunk + b"\r\n")
                        self.wfile.flush()
                        chunks_sent.append(i)
                        time.sleep(0.12)
                    self.wfile.write(b"0\r\n\r\n")
                    self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, OSError):
                    client_disconnected.set()

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), SlowChunkedHandler)
        srv_thread = threading.Thread(target=server.serve_forever, daemon=True)
        srv_thread.start()
        try:
            port = server.server_address[1]
            jpeg_b64 = base64.b64encode(b"\xff\xd8\xff\xe0\x00\x10JFIF").decode("ascii")
            started = time.monotonic()
            with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
                 patch.object(ai_main, "BIZROUTER_BASE_URL", f"http://127.0.0.1:{port}"), \
                 patch.object(ai_main, "VISION_TIMEOUT_SECONDS", 0.35), \
                 self.assertLogs("python_ai", level="WARNING") as cm:
                resp = self.client.post(
                    "/internal/v1/vision/extract",
                    json={"image_base64": jpeg_b64, "mime": "image/jpeg"},
                    headers=self.headers,
                )
            elapsed = time.monotonic() - started
            self.assertEqual(resp.status_code, 504)
            self.assertEqual(resp.json()["error"]["code"], "llm_timeout")
            self.assertLess(elapsed, 0.70, f"Wall-clock deadline failed to abort chunked stream in time: {elapsed:.3f}s")
            self.assertIn("reason=timeout", "\n".join(cm.output))
            self.assertEqual(ai_main._VISION_INFLIGHT, 0)
            self.assertTrue(client_disconnected.wait(timeout=0.5), "Upstream connection should be closed on timeout cancellation")
            self.assertLess(len(chunks_sent), 8)

            # Concurrency cap saturation -> immediate 503 vision_overloaded without calling upstream
            with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
                 patch.object(ai_main, "VISION_MAX_CONCURRENT", 1), \
                 patch.object(ai_main, "_VISION_INFLIGHT", 1), \
                 self.assertLogs("python_ai", level="WARNING") as cm_cap:
                resp_cap = self.client.post(
                    "/internal/v1/vision/extract",
                    json={"image_base64": jpeg_b64, "mime": "image/jpeg"},
                    headers=self.headers,
                )
            self.assertEqual(resp_cap.status_code, 503)
            self.assertEqual(resp_cap.json()["error"]["code"], "vision_overloaded")
            self.assertIn("reason=concurrency_limit", "\n".join(cm_cap.output))
        finally:
            server.shutdown()
            server.server_close()

    def test_vision_slot_released_within_python_deadline_after_client_disconnect(self):
        import base64
        import http.server
        import json
        import socket
        import threading
        import time
        import uvicorn

        upstream_started = threading.Event()
        upstream_disconnected = threading.Event()

        class HangingUpstreamHandler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, _fmt, *_args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                if length > 0:
                    self.rfile.read(length)
                upstream_started.set()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Transfer-Encoding", "chunked")
                self.end_headers()
                try:
                    for _ in range(12):
                        self.wfile.write(b"1\r\n{\r\n")
                        self.wfile.flush()
                        time.sleep(0.1)
                except (BrokenPipeError, ConnectionResetError, OSError):
                    upstream_disconnected.set()

        upstream = http.server.ThreadingHTTPServer(("127.0.0.1", 0), HangingUpstreamHandler)
        upstream_thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        upstream_thread.start()

        # Bind an ephemeral port for real uvicorn running ai_main.app
        probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        probe.bind(("127.0.0.1", 0))
        app_port = probe.getsockname()[1]
        probe.close()

        config = uvicorn.Config(ai_main.app, host="127.0.0.1", port=app_port, log_level="error")
        uv_server = uvicorn.Server(config)
        uv_thread = threading.Thread(target=uv_server.run, daemon=True)
        uv_thread.start()

        try:
            # Wait for uvicorn to listen
            deadline_start = time.monotonic() + 3.0
            while not uv_server.started and time.monotonic() < deadline_start:
                time.sleep(0.02)
            self.assertTrue(uv_server.started, "uvicorn test server failed to start")

            jpeg_b64 = base64.b64encode(b"\xff\xd8\xff\xe0\x00\x10JFIF").decode("ascii")
            body = json.dumps({"image_base64": jpeg_b64, "mime": "image/jpeg"}).encode("utf-8")
            raw_http = (
                f"POST /internal/v1/vision/extract HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{app_port}\r\n"
                f"Content-Type: application/json\r\n"
                f"X-Internal-Token: {ai_main.INTERNAL_TOKEN}\r\n"
                f"Content-Length: {len(body)}\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("ascii") + body

            with patch.object(ai_main, "BIZROUTER_API_KEY", "test-key"), \
                 patch.object(ai_main, "BIZROUTER_BASE_URL", f"http://127.0.0.1:{upstream.server_address[1]}"), \
                 patch.object(ai_main, "VISION_TIMEOUT_SECONDS", 0.35):
                # Simulate Spring sending request and closing socket early
                sock = socket.create_connection(("127.0.0.1", app_port), timeout=2.0)
                sock.sendall(raw_http)
                self.assertTrue(upstream_started.wait(timeout=1.5), "Upstream should receive request")
                sock.close()

                # Even after client disconnect, Python MUST release the vision slot within its own deadline
                release_deadline = time.monotonic() + 1.0
                while ai_main._VISION_INFLIGHT != 0 and time.monotonic() < release_deadline:
                    time.sleep(0.02)
                self.assertEqual(ai_main._VISION_INFLIGHT, 0)
                self.assertTrue(upstream_disconnected.wait(timeout=0.5))
        finally:
            uv_server.should_exit = True
            uv_thread.join(timeout=2.0)
            upstream.shutdown()
            upstream.server_close()


if __name__ == "__main__":
    unittest.main()
