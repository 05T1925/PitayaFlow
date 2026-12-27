import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading
import unittest
from pathlib import Path
from urllib.request import urlopen

import run_e2_live


class MockLlmHandler(BaseHTTPRequestHandler):
    reply_mode = "valid"

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        payload = json.loads(self.rfile.read(length))
        assert payload.get("response_format", {}).get("type") == "json_object"
        user = json.loads(payload["messages"][1]["content"])
        if "outline" in user:
            group = user["outline"]["groups"][0]
            q_ref = group["question_ids"][0] if self.reply_mode == "valid" else "forged-segment"
            draft = {
                "source_id": user["source_id"],
                "source_revision": user["source_revision"],
                "outline_revision": user["outline_revision"],
                "unassigned_refs": [],
                "questions": [{
                    "id": group["id"],
                    "question_refs": [{"segment_id": q_ref}],
                    "answer_refs": [{"segment_id": sid} for sid in group["answer_ids"]],
                    "covered_points": [],
                    "gaps": [],
                    "advice": "ok",
                    "reason": "",
                }],
            }
        else:
            unit_id = user["units"][0]["unit_id"] if self.reply_mode == "valid" else "forged-unit"
            if self.reply_mode == "no_evidence":
                draft = {"status": "NO_EVIDENCE", "sentences": [], "note": "视频未提及"}
            else:
                draft = {
                    "status": "ANSWERED",
                    "sentences": [{"text": "answer", "cites": [unit_id]}],
                }
        body = json.dumps({
            "choices": [{"message": {"content": "```json\n" + json.dumps(draft, ensure_ascii=False) + "\n```"}}],
            "usage": {"prompt_tokens": 10, "completion_tokens": 20, "total_tokens": 30},
        }).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        return


class RunE2LiveTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), MockLlmHandler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.cases = json.loads((Path(__file__).with_name("e2-cases.json")).read_text(encoding="utf-8"))["cases"]
        cls.by_id = {c["case_id"]: c for c in cls.cases}

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.thread.join()

    def test_direct_feed_grades_real_draft_deterministically_for_both_modes(self):
        self.assertEqual(len(self.cases), 24)
        MockLlmHandler.reply_mode = "valid"
        review_case = self.by_id["interview-short"]
        qa_case = self.by_id["video-answerable"]
        url = f"http://127.0.0.1:{self.server.server_port}"

        review = run_e2_live.run_direct_feed(url, "fixture", "model", review_case)
        qa = run_e2_live.run_direct_feed(url, "fixture", "model", qa_case)
        self.assertTrue(review["valid_report"])
        self.assertEqual(review["citation_error_count"], 0)
        self.assertEqual(review["turns"], 1)
        self.assertEqual(review["total_tokens"], 30)
        self.assertTrue(qa["valid_report"])
        self.assertEqual(qa["citation_error_count"], 0)

        MockLlmHandler.reply_mode = "no_evidence"
        unanswerable_case = self.by_id["video-unanswerable"]
        no_ev = run_e2_live.run_direct_feed(url, "fixture", "model", unanswerable_case)
        self.assertTrue(no_ev["valid_report"])
        self.assertEqual(no_ev["citation_error_count"], 0)

        MockLlmHandler.reply_mode = "forged"
        bad_review = run_e2_live.run_direct_feed(url, "fixture", "model", review_case)
        bad_qa = run_e2_live.run_direct_feed(url, "fixture", "model", qa_case)
        self.assertFalse(bad_review["valid_report"])
        self.assertGreaterEqual(bad_review["citation_error_count"], 1)
        self.assertFalse(bad_qa["valid_report"])
        self.assertGreaterEqual(bad_qa["citation_error_count"], 1)

    def test_bridge_handler_serves_structured_case_and_requires_dsh_source(self):
        handler = type("ReviewHandler", (run_e2_live._BridgeHandler,), {"case": self.by_id["interview-short"]})
        bridge = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        t = threading.Thread(target=bridge.serve_forever, daemon=True)
        t.start()
        try:
            with urlopen(f"http://127.0.0.1:{bridge.server_port}/internal/agent/review/grants/a1") as resp:
                data = json.loads(resp.read().decode("utf-8"))
            self.assertEqual(data["source_id"], "e2-src-short")
            self.assertEqual(len(data["segments"]), 2)
            self.assertEqual(len(data["outline"]["groups"]), 1)
        finally:
            bridge.shutdown()
            t.join(timeout=2)
            bridge.server_close()

        qa_handler = type("QaHandler", (run_e2_live._BridgeHandler,), {"case": self.by_id["video-answerable"]})
        qa_bridge = ThreadingHTTPServer(("127.0.0.1", 0), qa_handler)
        qt = threading.Thread(target=qa_bridge.serve_forever, daemon=True)
        qt.start()
        try:
            with urlopen(f"http://127.0.0.1:{qa_bridge.server_port}/internal/agent/video-qa/grants/a2") as resp:
                qa_data = json.loads(resp.read().decode("utf-8"))
            self.assertEqual(qa_data["context_envelope"]["schemaVersion"], "1.0")
            self.assertEqual(qa_data["context_envelope"]["phase"], "LOOP")
            self.assertEqual(qa_data["tool_call_limit"], 3)
            parts = {p["slot"]: p for p in qa_data["context_envelope"]["parts"]}
            self.assertIn("system_prompt", parts)
            self.assertIn("current_context", parts)
            self.assertEqual(parts["reference_context"]["payload"]["hits"], ["u1", "u2"])
        finally:
            qa_bridge.shutdown()
            qt.join(timeout=2)
            qa_bridge.server_close()

        spec = run_e2_live._bridge_payload(self.by_id["interview-short"], "review-live", "/tmp/dsh", "/tmp/home")
        self.assertEqual(spec["dsh_source"], "/tmp/dsh")
        self.assertEqual(spec["home_path"], "/tmp/home")
        self.assertEqual(len(spec["policy_hash"]), 64)
        self.assertEqual(run_e2_live.DSH_BASELINE, "ce7073d5")

    def test_bridge_handler_supports_paginated_transcript_and_symmetric_validation(self):
        paginated = self.by_id["interview-paginated-long-session"]
        handler = type("PagedReviewHandler", (run_e2_live._BridgeHandler,), {"case": paginated})
        bridge = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        t = threading.Thread(target=bridge.serve_forever, daemon=True)
        t.start()
        try:
            with urlopen(f"http://127.0.0.1:{bridge.server_port}/internal/agent/review/grants/p1") as resp:
                page1 = json.loads(resp.read().decode("utf-8"))
            self.assertEqual(len(page1["segments"]), 4)
            self.assertEqual(page1["next_cursor"], "4")
            with urlopen(f"http://127.0.0.1:{bridge.server_port}/internal/agent/review/grants/p1?cursor=4") as resp:
                page2 = json.loads(resp.read().decode("utf-8"))
            self.assertEqual(len(page2["segments"]), 4)
            self.assertIsNone(page2["next_cursor"])
        finally:
            bridge.shutdown()
            t.join(timeout=2)
            bridge.server_close()

        valid, errors = run_e2_live.validate_draft(
            self.by_id["video-unanswerable"],
            {"status": "NO_EVIDENCE", "sentences": [], "note": "视频未提及"},
        )
        self.assertTrue(valid)
        self.assertEqual(errors, 0)


if __name__ == "__main__":
    unittest.main()
