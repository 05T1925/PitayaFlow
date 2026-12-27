#!/usr/bin/env python3
"""Run the fixed-denominator E2 direct-feed versus pinned DSH comparison.

Both Arm A (direct_feed) and Arm B (tool_loop via pinned DSH ce7073d5 bridge.mjs)
execute against the same OpenAI-compatible endpoint and are graded by the same
deterministic structural & citation validator (never LLM self-grading).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
from urllib.request import Request, urlopen

from e2_agent_necessity import evaluate

ROOT = Path(__file__).resolve().parents[2]
DSH_BASELINE = "ce7073d5"
DSH_BRIDGE = "services/agent-runtime/bridge.mjs"
REVIEW_PROMPT_PATH = ROOT / "packages" / "contracts" / "prompts" / "review-draft-v1.txt"
VIDEO_QA_PROMPT_PATH = ROOT / "packages" / "contracts" / "prompts" / "video-qa-v1.txt"


def strip_json_fence(content: str) -> str:
    text = (content or "").strip()
    if not text.startswith("```"):
        return text
    first, end = text.find("\n"), text.rfind("```")
    return text[first + 1:end].strip() if first >= 0 and end > first else text


def canonical_policy_hash(policy: dict) -> str:
    encoded = json.dumps(policy, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def build_direct_evidence(case: dict, cursor: int = 0) -> dict:
    mode = str(case.get("mode", "interview-review"))
    page_size = int(case.get("page_size", 0) or 0)
    if mode == "interview-review":
        segments = case.get("segments", [])
        if page_size > 0:
            sliced = segments[cursor:cursor + page_size]
            next_idx = cursor + len(sliced)
            truncated = next_idx < len(segments)
            next_cursor = str(next_idx) if truncated else None
        else:
            sliced = segments
            truncated = False
            next_cursor = None
        return {
            "source_id": case.get("source_id", "e2-source"),
            "source_revision": int(case.get("source_revision", 1)),
            "outline_revision": int(case.get("outline_revision", 1)),
            "segments": sliced,
            "total_segments": len(segments),
            "returned_segments": len(sliced),
            "next_cursor": next_cursor,
            "truncated": truncated,
            "materials": case.get("materials", []),
            "practice_answers": [],
            "outline": case.get("outline", {"groups": []}),
        }
    units = case.get("units", [])
    if page_size > 0:
        sliced_units = units[cursor:cursor + page_size]
        next_idx = cursor + len(sliced_units)
        truncated = next_idx < len(units)
        next_cursor = str(next_idx) if truncated else None
    else:
        sliced_units = units
        truncated = False
        next_cursor = None
    return {
        "video_id": case.get("video_id", case["case_id"]),
        "source_version": int(case.get("source_version", 1)),
        "question": case.get("question", ""),
        "history": [],
        "units": sliced_units,
        "next_cursor": next_cursor,
        "truncated": truncated,
    }


def validate_draft(case: dict, draft: object) -> tuple[bool, int]:
    """Deterministically grade a draft produced by either Arm A or Arm B."""
    if not isinstance(draft, dict):
        return False, 1
    mode = str(case.get("mode", "interview-review"))
    citation_errors = 0
    if mode == "interview-review":
        groups = case.get("outline", {}).get("groups", [])
        questions = draft.get("questions")
        if not isinstance(questions, list) or len(questions) != len(groups):
            return False, max(1, len(groups))
        if draft.get("source_id") != case.get("source_id", "e2-source"):
            return False, 1
        unassigned = draft.get("unassigned_refs")
        if not isinstance(unassigned, list):
            return False, 1
        for group, item in zip(groups, questions):
            if not isinstance(item, dict) or item.get("id") != group.get("id"):
                return False, citation_errors + 1
            if "status" in item:
                return False, citation_errors + 1
            allowed_q = set(group.get("question_ids", []))
            allowed_a = set(group.get("answer_ids", []))
            q_refs = item.get("question_refs")
            a_refs = item.get("answer_refs")
            if not isinstance(q_refs, list) or not isinstance(a_refs, list):
                return False, citation_errors + 1
            if not q_refs and allowed_q:
                citation_errors += 1
            for ref in q_refs:
                sid = ref.get("segment_id") if isinstance(ref, dict) else None
                if not isinstance(sid, str) or sid not in allowed_q:
                    citation_errors += 1
            for ref in a_refs:
                sid = ref.get("segment_id") if isinstance(ref, dict) else None
                if not isinstance(sid, str) or sid not in allowed_a:
                    citation_errors += 1
        return citation_errors == 0, citation_errors

    # video-qa deterministic validation (aligned with VideoQaDraft.java & packages/contracts/video-qa-draft.json)
    allowed_units = {str(u.get("unit_id")) for u in case.get("units", []) if u.get("unit_id")}
    status = str(draft.get("status", "")).strip().upper()
    if status not in {"ANSWERED", "NO_EVIDENCE"}:
        return False, 1
    sentences = draft.get("sentences")
    if not isinstance(sentences, list):
        return False, 1
    cited_sentences = 0
    for sentence in sentences:
        if not isinstance(sentence, dict):
            citation_errors += 1
            continue
        cites = sentence.get("cites")
        if not isinstance(cites, list) or not cites:
            citation_errors += 1
            continue
        sentence_valid = True
        for cite in cites:
            uid = cite.get("unit_id") if isinstance(cite, dict) else (cite if isinstance(cite, str) else None)
            if not isinstance(uid, str) or uid not in allowed_units:
                citation_errors += 1
                sentence_valid = False
        if sentence_valid:
            cited_sentences += 1
    if case.get("expected_unanswerable"):
        if status != "NO_EVIDENCE":
            return False, max(1, citation_errors)
        return citation_errors == 0, citation_errors
    if status == "ANSWERED" and cited_sentences == 0:
        return False, max(1, citation_errors)
    return citation_errors == 0 and status == "ANSWERED", citation_errors


def _system_prompt(mode: str) -> str:
    path = REVIEW_PROMPT_PATH if mode == "interview-review" else VIDEO_QA_PROMPT_PATH
    if path.is_file():
        return path.read_text(encoding="utf-8")
    return "Return a strict JSON object matching the PitayaFlow contract."


def run_direct_feed(base_url: str, api_key: str, model: str, case: dict, timeout: float = 120.0) -> dict:
    endpoint = base_url.rstrip("/")
    if not endpoint.endswith("/chat/completions"):
        endpoint += "/chat/completions" if endpoint.endswith("/v1") else "/v1/chat/completions"
    mode = str(case.get("mode", "interview-review"))
    evidence = build_direct_evidence(case)
    system = (
        _system_prompt(mode)
        + "\n\nDirect-feed mode: all authorized evidence is provided below in one JSON message. "
        + "Do not call any tool; return ONLY the final JSON object."
    )
    user = json.dumps(evidence, ensure_ascii=False)
    max_tokens = 4096 if mode == "interview-review" else 1200
    payload = json.dumps({
        "model": model,
        "temperature": 0,
        "max_tokens": max_tokens,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
        ],
    }, ensure_ascii=False).encode("utf-8")
    started = time.monotonic()
    request = Request(endpoint, data=payload, method="POST", headers={
        "Authorization": "Bearer " + api_key,
        "Content-Type": "application/json",
    })
    with urlopen(request, timeout=timeout) as response:
        ttft_ms = round((time.monotonic() - started) * 1000, 2)
        envelope = json.loads(response.read().decode("utf-8"))
    total_ms = round((time.monotonic() - started) * 1000, 2)
    content = envelope.get("choices", [{}])[0].get("message", {}).get("content", "")
    usage = envelope.get("usage") or {}
    try:
        draft = json.loads(strip_json_fence(content))
        valid, citation_errors = validate_draft(case, draft)
    except json.JSONDecodeError:
        valid, citation_errors = False, 1
    return {
        "valid_report": valid,
        "citation_error_count": citation_errors,
        "turns": 1,
        "ttft_ms": ttft_ms,
        "total_tokens": int(usage.get("total_tokens", 0) or 0),
        "total_ms": total_ms,
    }


def _bridge_payload(case: dict, mode: str, dsh_source: str, home_path: str) -> dict:
    review = mode == "review-live"
    policy: dict = {
        "version": "review-execution-1" if review else "video-qa-execution-1",
        "request_scope": "agent/request",
        "max_model_requests": 4,
        "max_tool_calls": 12,
        "output_limit_bytes": 262144,
        "deadline_ms": 120000,
    }
    if not review:
        policy.update({"max_query_calls": 3, "max_output_tokens": 1200})
    return {
        "task_id": f"e2-{case['case_id']}-{uuid.uuid4()}",
        "run_id": str(uuid.uuid4()),
        "attempt_id": str(uuid.uuid4()),
        "execution_epoch": 1,
        "claim_token": "e2-claim",
        "owner_id": "e2-owner",
        "case_id": case["case_id"],
        "source_id": case.get("source_id", "e2-source"),
        "source_revision": int(case.get("source_revision", 1)),
        "source_sha256": "0" * 64,
        "speaker_revision": 1,
        "rule_version": "question-review-18" if review else "video-qa-1",
        "tool_version": "read-review-transcript-3" if review else "read-video-units-1",
        "deadline_ms": 120000,
        "dsh_source": dsh_source,
        "home_path": home_path,
        "grant_token": "e2-grant-" + "0" * 40,
        "mode": mode,
        "scenario": "success",
        "execution_policy": policy,
        "policy_hash": canonical_policy_hash(policy),
    }


class _BridgeHandler(BaseHTTPRequestHandler):
    case: dict = {}

    def _write(self, value: dict, status: int = 200) -> None:
        body = json.dumps(value, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)
        raw_cursor = qs.get("cursor", ["0"])[0]
        try:
            cursor = max(0, int(raw_cursor))
        except ValueError:
            cursor = 0
        if "/video-qa/" in parsed.path:
            all_units = list(self.case.get("units", []))
            query = qs.get("query", [""])[0].strip().lower()
            page_size = int(self.case.get("page_size", 0) or 0)
            if query:
                matched = [u for u in all_units if query in str(u.get("text", "")).lower()]
                units = matched if matched else all_units[:page_size or len(all_units)]
                truncated = False
                next_cursor = None
            elif page_size > 0:
                units = all_units[cursor:cursor + page_size]
                next_idx = cursor + len(units)
                truncated = next_idx < len(all_units)
                next_cursor = str(next_idx) if truncated else None
            else:
                units = all_units
                truncated = False
                next_cursor = None
            video_id = str(self.case.get("video_id", self.case.get("case_id", "e2-video")))
            source_version = int(self.case.get("source_version", 1))
            self._write({
                "context_envelope": {
                    "schemaVersion": "1.0",
                    "phase": "LOOP",
                    "policyVersion": "video-qa-1",
                    "parts": [
                        {
                            "slot": "system_prompt",
                            "revision": "video-qa-v1",
                            "payload": {"prompt": "prompts/video-qa-v1.txt", "protocol": "video-qa-1"},
                        },
                        {
                            "slot": "reference_context",
                            "revision": f"video-{video_id}-v{source_version}-question-p1",
                            "payload": {"query": query or None, "hits": [u.get("unit_id") for u in units if u.get("unit_id")], "units": units},
                        },
                        {
                            "slot": "current_context",
                            "revision": "turn-1",
                            "payload": {"question": self.case.get("question", "")},
                        },
                    ],
                },
                "page": (cursor // page_size) + 1 if page_size > 0 else 1,
                "pages": max(1, (len(all_units) + page_size - 1) // page_size) if page_size > 0 else 1,
                "units": units,
                "returned_units": len(units),
                "total_units": len(all_units),
                "char_budget": 16000,
                "tool_call_limit": 3,
                "query_calls_remaining": 2,
                "next_cursor": next_cursor,
                "truncated": truncated,
                "served_unit_ids": [u.get("unit_id") for u in units],
            })
            return
        evidence = build_direct_evidence(self.case, cursor=cursor)
        evidence["char_budget"] = 200000
        self._write(evidence)

    def do_POST(self) -> None:
        self._write({"status": "ok"})

    def log_message(self, *_args: object) -> None:
        return


def run_tool_loop(case: dict, dsh_source: str, base_url: str = "", api_key: str = "",
                  model: str = "", timeout: float = 180.0) -> dict:
    raw_mode = str(case.get("mode", "interview-review"))
    mode = "review-live" if raw_mode == "interview-review" else "video-qa-live"
    handler = type("CaseBridgeHandler", (_BridgeHandler,), {"case": case})
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        with tempfile.TemporaryDirectory(prefix="pf-e2-home-") as home_dir:
            spec = _bridge_payload(case, mode, dsh_source, home_dir)
            spec["bridge_url"] = f"http://127.0.0.1:{server.server_port}"
            env = os.environ.copy()
            env["PF_DSH_SOURCE"] = dsh_source
            if base_url:
                env["PF_MODEL_BASE_URL"] = base_url
                env["PF_AGENT_MODEL_BASE_URL"] = base_url
            if api_key:
                env["PF_MODEL_API_KEY"] = api_key
                env["PF_AGENT_MODEL_API_KEY"] = api_key
            if model:
                env["PF_MODEL_NAME"] = model
                env["PF_AGENT_MODEL_NAME"] = model
            started = time.monotonic()
            process = subprocess.Popen(
                ["node", DSH_BRIDGE],
                cwd=ROOT,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                env=env,
            )
            stdout, stderr = process.communicate(json.dumps(spec) + "\n", timeout=timeout)
            elapsed = round((time.monotonic() - started) * 1000, 2)
            if process.returncode != 0:
                detail = " ".join(stderr.split())[:240]
                raise RuntimeError(f"pinned DSH failed for {case['case_id']}: {detail}")
            frame = json.loads(stdout)
            metrics = frame.get("runtime_metrics") or {}
            usage = frame.get("usage") or {}
            # Fair symmetric grading: BOTH Arm A and Arm B are evaluated by the exact same
            # deterministic validate_draft() validator; record wall_total_ms honestly alongside in-process ms.
            draft_ok, citation_errors = validate_draft(case, frame.get("draft"))
            return {
                "valid_report": draft_ok,
                "citation_error_count": citation_errors,
                "turns": max(1, int(frame.get("execution", {}).get("requests_admitted") or 1)),
                "ttft_ms": float(metrics.get("ttft_ms", elapsed)),
                "total_tokens": int(usage.get("total", 0) or 0),
                "total_ms": elapsed,
                "in_process_ms": float(metrics.get("total_ms", elapsed)),
                "bridge_delivery_usable": bool(frame.get("delivery_usable")),
            }
    finally:
        server.shutdown()
        thread.join(timeout=2)
        server.server_close()


def run_live(cases_path: Path, base_url: str, api_key: str, model: str, output: Path | None = None,
             dsh_source: str | None = None) -> dict:
    if not dsh_source:
        raise RuntimeError("PF_DSH_SOURCE is required for the pinned DSH tool-loop arm")
    payload = json.loads(cases_path.read_text(encoding="utf-8"))
    cases = payload.get("cases", payload)
    paired = []
    for case in cases:
        paired.append({
            "case_id": case["case_id"],
            "direct_feed": run_direct_feed(base_url, api_key, model, case),
            "tool_loop": run_tool_loop(case, dsh_source, base_url=base_url, api_key=api_key, model=model),
        })
    report = evaluate({"data_origin": "live_provider", "cases": paired})
    report["dsh_baseline"] = DSH_BASELINE
    report["dsh_bridge"] = DSH_BRIDGE
    report["dsh_source"] = dsh_source
    report["raw_pairs"] = paired
    if output is not None:
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return report


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--cases", type=Path, default=Path(__file__).with_name("e2-cases.json"))
    parser.add_argument("--base-url", default=os.environ.get("PF_MODEL_BASE_URL", ""))
    parser.add_argument("--api-key", default=os.environ.get("PF_MODEL_API_KEY", ""))
    parser.add_argument("--model", default=os.environ.get("PF_MODEL_NAME", "deepseek-flash"))
    parser.add_argument("--output", type=Path, default=Path("evals/reports/e2-live.json"))
    parser.add_argument("--dsh-source", default=os.environ.get("PF_DSH_SOURCE", ""))
    args = parser.parse_args()
    if not args.base_url or not args.api_key:
        print(json.dumps({"experiment": "E2_AGENT_NECESSITY", "status": "SKIP", "reason": "provider configuration missing", "dsh_baseline": DSH_BASELINE}))
        return 0
    try:
        report = run_live(args.cases, args.base_url, args.api_key, args.model, args.output, args.dsh_source)
    except RuntimeError as error:
        print(json.dumps({"experiment": "E2_AGENT_NECESSITY", "status": "ERROR", "reason": str(error),
                          "dsh_baseline": DSH_BASELINE}, ensure_ascii=False))
        return 2
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
