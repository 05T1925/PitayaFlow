#!/usr/bin/env python3
"""Seed the controlled multimodal demonstration through explicit API calls.

The script is manual, validates the attribution manifest before network access, supports a
dry run, and uses stable idempotency keys for retries.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
import uuid
from pathlib import Path
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

DEFAULT_API_BASE = "http://127.0.0.1:18080"
DEFAULT_MEDIA_DIR = Path("apps/web/public/demo-media")


class ApiClient:
    def __init__(self, base: str, username: str | None, password: str | None) -> None:
        self.base = base.rstrip("/")
        self.username = username
        self.password = password
        self.cookie = ""
        self.token = ""

    def request(self, method: str, path: str, payload: Any = None, *, binary: bytes | None = None,
                content_type: str = "application/json") -> Any:
        body = binary
        headers = {"Accept": "application/json"}
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = content_type
        elif binary is not None:
            headers["Content-Type"] = content_type
        if self.cookie:
            headers["Cookie"] = self.cookie
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        request = Request(self.base + path, data=body, headers=headers, method=method)
        try:
            with urlopen(request, timeout=30) as response:
                set_cookie = response.headers.get("Set-Cookie")
                if set_cookie:
                    self.cookie = set_cookie.split(";", 1)[0]
                raw = response.read()
                return json.loads(raw.decode("utf-8")) if raw else {}
        except HTTPError as error:
            detail = error.read().decode("utf-8", errors="replace")[:500]
            raise RuntimeError(f"API {method} {path} returned HTTP {error.code}: {detail}") from error
        except URLError as error:
            raise RuntimeError(f"API {method} {path} failed: {error.reason}") from error

    def login(self) -> None:
        if not self.username or not self.password:
            raise RuntimeError("--username and --password are required for a live seed")
        response = self.request("POST", "/api/v1/login",
                                {"username": self.username, "password": self.password})
        token = response.get("token") or response.get("access_token")
        if isinstance(token, str) and token:
            self.token = token


def read_manifest(media_dir: Path) -> tuple[dict[str, Any], dict[str, Path], int]:
    data = json.loads((media_dir / "ATTRIBUTION.json").read_text(encoding="utf-8"))
    files = data.get("files")
    if not isinstance(files, dict):
        raise RuntimeError("ATTRIBUTION.json has no files object")
    paths: dict[str, Path] = {}
    total_bytes = 0
    for name, item in files.items():
        path = media_dir / name
        if not path.is_file() or path.parent != media_dir:
            raise RuntimeError(f"media file is missing: {name}")
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        if not isinstance(item, dict) or digest != item.get("sha256"):
            raise RuntimeError(f"media SHA-256 mismatch: {name}")
        paths[name] = path
        total_bytes += path.stat().st_size
    return data, paths, total_bytes


def multipart_body(field: str, filename: str, content: bytes) -> tuple[bytes, str]:
    boundary = "----PitayaFlowSeed-" + uuid.uuid4().hex
    head = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"{field}\"; "
            f"filename=\"{filename}\"\r\nContent-Type: application/octet-stream\r\n\r\n").encode()
    return head + content + f"\r\n--{boundary}--\r\n".encode(), f"multipart/form-data; boundary={boundary}"


def upload(client: ApiClient, path: Path) -> str:
    body, content_type = multipart_body("file", path.name, path.read_bytes())
    response = client.request("POST", "/api/v1/media", binary=body, content_type=content_type)
    value = response.get("id") or response.get("media_id") or response.get("asset_id")
    if not isinstance(value, str) or not value:
        raise RuntimeError("media upload response has no identifier")
    return value


def upload_public_video(client: ApiClient, path: Path, title: str) -> dict[str, Any]:
    body, content_type = multipart_body("file", path.name, path.read_bytes())
    query = urlencode({"title": title, "rightsConfirmed": "true"})
    response = client.request("POST", f"/api/v1/videos?{query}", binary=body, content_type=content_type)
    if not isinstance(response, dict):
        raise RuntimeError("public video upload response is invalid")
    return response


TIMELINE_TEXT = [
    "这里开始进入关键状态转移。", "时间轴和画面可以互相校验。", "这个参数变化很值得记录。",
    "注意音频流与画面节奏的对应关系。", "状态机的边界在这里出现。", "数据流向可以从证据卡回看。",
    "这一帧适合做复习卡片。", "观测指标和用户动作需要分开理解。", "这里的延迟来自真实媒体读取。",
    "用时间戳能快速定位原始片段。", "这一段展示了异常后的恢复。", "结尾处可以回顾整条链路。",
]


def seed_video(client: ApiClient, reply_client: ApiClient, stem: str, video: Path, cover: Path,
               duration_ms: int, cover_sha256: str, dry_run: bool,
               wait_rate_limit: bool) -> tuple[str, int, int, int, bool]:
    title = f"多模态演示：{stem}"
    if dry_run:
        return f"dry-run-{stem}", 12, 2, 0, True
    existing = client.request("GET", "/api/v1/videos/mine")
    rows = existing if isinstance(existing, list) else existing.get("items", []) if isinstance(existing, dict) else []
    match = next((row for row in rows if isinstance(row, dict) and row.get("title") == title), None)
    if match is not None:
        video_id = match.get("video_id") or match.get("id")
        if isinstance(video_id, str) and video_id:
            return video_id, 0, 0, 0, False
    created = upload_public_video(client, video, title)
    video_id = created.get("video_id") or created.get("id")
    source_version = int(created.get("source_version", 1))
    if not isinstance(video_id, str) or not video_id:
        raise RuntimeError("video creation response has no identifier")
    encoded = quote(video_id, safe="")
    client.request("POST", f"/api/v1/videos/{encoded}/segments", {
        "sourceVersion": source_version, "startMs": 0, "endMs": max(1, duration_ms),
        "sourceType": "NARRATION",
        "text": f"{title}，封面 {cover.name}，封面 SHA-256 {cover_sha256}",
        "synthetic": True,
    })
    client.request("POST", f"/api/v1/videos/{encoded}/publish", {"sourceVersion": source_version})
    events = [{"sourceVersion": source_version,
               "clientEventId": str(uuid.uuid5(uuid.NAMESPACE_URL, f"pitayaflow-seed:{stem}:danmu:{index}")),
               "playbackMs": min(max(0, duration_ms - 1), round(duration_ms * index / (len(TIMELINE_TEXT) + 1))),
               "text": text} for index, text in enumerate(TIMELINE_TEXT, 1)]
    client.request("POST", f"/api/v1/videos/{encoded}/danmu/batch-ingest", events)

    def post_comment(actor: ApiClient, body_payload: dict[str, Any]) -> dict[str, Any] | None:
        for attempt in range(2):
            try:
                return actor.request("POST", f"/api/v1/community/videos/{encoded}/comments", body_payload)
            except RuntimeError as err:
                if "HTTP 429" not in str(err):
                    raise
                if wait_rate_limit and attempt == 0:
                    time.sleep(61)
                    continue
                return None
        return None

    posted_comments = 0
    rate_limited = 0
    root = post_comment(reply_client, {"sourceVersion": source_version, "body": "这段时间轴证据很清晰，适合复习。"})
    if root is None:
        rate_limited += 1
    else:
        posted_comments += 1
        root_id = root.get("comment_id")
        if isinstance(root_id, str) and root_id:
            client.request("PUT", f"/api/v1/community/videos/{encoded}/comments/{quote(root_id, safe='')}/pin")
            reply = post_comment(client, {
                "sourceVersion": source_version,
                "body": "感谢反馈！已核对音画轨道连续，可直接按时间码回放原声。",
                "parentId": root_id,
            })
            if reply is None:
                rate_limited += 1
            else:
                posted_comments += 1
    return video_id, len(events), posted_comments, rate_limited, True


def run(args: argparse.Namespace) -> dict[str, Any]:
    started = time.monotonic()
    media_dir = Path(args.media_dir)
    attribution, paths, total_bytes = read_manifest(media_dir)
    videos = sorted(path for path in paths.values() if path.suffix.lower() == ".mp4")
    client = ApiClient(args.api_base, args.username, args.password)
    reply_clients: list[ApiClient] = []
    if not args.dry_run:
        client.login()
        if args.reply_username and args.reply_password:
            rc = ApiClient(args.api_base, args.reply_username, args.reply_password)
            rc.login()
            reply_clients.append(rc)
        if args.reply2_username and args.reply2_password:
            rc2 = ApiClient(args.api_base, args.reply2_username, args.reply2_password)
            rc2.login()
            reply_clients.append(rc2)
    created = skipped = danmu_count = comment_count = rate_limited_count = 0
    cover_metadata: list[dict[str, str]] = []
    for idx, video in enumerate(videos):
        cover = media_dir / f"{video.stem}.jpg"
        if not cover.is_file():
            raise RuntimeError(f"cover is missing for {video.name}")
        cover_sha256 = hashlib.sha256(cover.read_bytes()).hexdigest()
        attribution_item = attribution.get("files", {}).get(cover.name, {})
        if cover_sha256 != attribution_item.get("sha256"):
            raise RuntimeError(f"cover SHA-256 mismatch: {cover.name}")
        duration_ms = int(next((item.get("duration_ms", 16000) for item in attribution.get("assets", [])
                               if item.get("file") == video.name), 16000))
        reply_actor = reply_clients[idx % len(reply_clients)] if reply_clients else client
        video_id, danmu, comments, limited, was_created = seed_video(
            client, reply_actor, video.stem, video, cover, duration_ms, cover_sha256,
            args.dry_run, args.wait_rate_limit)
        cover_metadata.append({"video_id": video_id, "file": cover.name, "sha256": cover_sha256})
        if was_created:
            created += 1
        else:
            skipped += 1
        danmu_count += danmu
        comment_count += comments
        rate_limited_count += limited
    interview = paths.get("interview-cache-demo.mp3")
    interview_status = "missing"
    if interview is not None:
        if args.dry_run:
            interview_status = "would-upload"
        else:
            existing_media = client.request("GET", "/api/v1/media")
            media_items = existing_media if isinstance(existing_media, list) else existing_media.get("items", []) if isinstance(existing_media, dict) else []
            found_audio = next((m for m in media_items if isinstance(m, dict) and m.get("filename") == interview.name), None)
            if found_audio is not None:
                found_id = found_audio.get("id") or found_audio.get("media_id")
                interview_status = f"skipped_idempotent:{found_id}"
            else:
                interview_media_id = upload(client, interview)
                interview_status = f"uploaded:{interview_media_id}"
    return {"created": created, "skipped_idempotent": skipped, "videos": len(videos),
            "danmu_entries": danmu_count, "comment_entries": comment_count,
            "rate_limited_comments": rate_limited_count,
            "interview_audio": interview_status, "media_bytes": total_bytes,
            "cover_metadata": cover_metadata,
            "dry_run": bool(args.dry_run),
            "elapsed_ms": round((time.monotonic() - started) * 1000, 2)}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--api-base", default=DEFAULT_API_BASE)
    parser.add_argument("--media-dir", type=Path, default=DEFAULT_MEDIA_DIR)
    parser.add_argument("--username")
    parser.add_argument("--password")
    parser.add_argument("--reply-username")
    parser.add_argument("--reply-password")
    parser.add_argument("--reply2-username")
    parser.add_argument("--reply2-password")
    parser.add_argument("--wait-rate-limit", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    try:
        print(json.dumps(run(args), ensure_ascii=False, sort_keys=True))
        return 0
    except (OSError, RuntimeError, ValueError, json.JSONDecodeError) as error:
        print(json.dumps({"status": "failed", "error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
