import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import re
import threading
import unittest

import run_l2_live


class MockHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        payload = json.loads(self.rfile.read(length))
        assert payload.get("response_format", {}).get("type") == "json_object"
        user_text = payload["messages"][1]["content"]
        claims = [json.loads(block) for block in re.findall(r"<claim_assertion>(.*?)</claim_assertion>", user_text)]
        verdicts = [{"claim_id": item["claim_id"], "verdict": "SUPPORTED",
                     "supporting_segment_id": item["segment_id"],
                     "minimal_quote": item["quote"], "rationale": "mock"} for item in claims]
        body = json.dumps({"model": "mock", "choices": [{"message": {"content":
            "```json\n" + json.dumps({"verdicts": verdicts}, ensure_ascii=False) + "\n```"}}],
            "usage": {"prompt_tokens": 5, "completion_tokens": 7, "total_tokens": 12}}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        return


class RunL2LiveTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), MockHandler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.thread.join()

    def test_local_http_batch_xml_tags_fence_and_proportional_tokens(self):
        rows = [
            {"sample_id": "s1", "segment_text": "系统使用 MySQL。", "quote": "系统使用 MySQL。",
             "assertion": "系统使用 MySQL。", "source_type": "ASR", "start_ms": "0"},
            {"sample_id": "s2", "segment_text": "缓存使用 Redis。", "quote": "缓存使用 Redis。",
             "assertion": "缓存使用 Redis。", "source_type": "ASR", "start_ms": "1000"},
        ]
        result = run_l2_live.call_batch(
            f"http://127.0.0.1:{self.server.server_port}", "fixture-key", "fixture-model", rows)
        self.assertEqual(result["s1"]["verdict"], "SUPPORTED")
        self.assertEqual(result["s2"]["verdict"], "SUPPORTED")
        self.assertEqual(result["s1"]["total_tokens"] + result["s2"]["total_tokens"], 12)
        self.assertGreaterEqual(result["s1"]["latency_ms"], 0)

    def test_normalized_quote_ignores_punctuation(self):
        self.assertTrue(run_l2_live.normalized_contains("系统使用 MySQL。", "系统使用 MySQL"))


if __name__ == "__main__":
    unittest.main()
