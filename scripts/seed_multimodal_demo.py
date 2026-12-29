#!/usr/bin/env python3
"""Seed the checked-in multimodal catalog through the service API.

The catalog is the only content source. Dry-run validates every referenced asset and
time range without contacting the service. Live runs reuse existing records and fill
missing segments, danmaku, comments, and publication state. Use a dedicated
test account. A resume verifies the exact media and can count as a playback.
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

    def verify_existing(self, video: dict[str, Any], expected: Path) -> None:
        """Never publish or reclassify a user's unrelated draft just because a title matches."""
        status = video.get("status")
        if status not in {"DRAFT", "PUBLISHED"} or video.get("source_version") != 1:
            raise RuntimeError("refusing to seed a withdrawn or replaced video")
        path = f"/api/v1/videos/{quote(video['video_id'], safe='')}/play?sourceVersion=1"
        if status == "DRAFT":
            path += "&preview=true"
        request = Request(self.base + path, headers={"Authorization": f"Bearer {self.token}"})
        with urlopen(request, timeout=30) as response:
            if response.read(expected.stat().st_size + 1) != expected.read_bytes():
                raise RuntimeError("same title but different media; refusing to modify existing work")

    def login(self) -> None:
        if not self.username or not self.password:
            raise RuntimeError("--username and --password are required for a live seed")
        response = self.request("POST", "/api/v1/login", {"username": self.username, "password": self.password})
        token = response.get("token") or response.get("access_token")
        if not isinstance(token, str) or not token:
            raise RuntimeError("login response has no token")
        self.token = token


def multipart_body(field: str, filename: str, content: bytes) -> tuple[bytes, str]:
    boundary = "----PitayaFlowSeed-" + uuid.uuid4().hex
    head = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"{field}\"; "
            f"filename=\"{filename}\"\r\nContent-Type: application/octet-stream\r\n\r\n").encode("utf-8")
    return head + content + f"\r\n--{boundary}--\r\n".encode("utf-8"), f"multipart/form-data; boundary={boundary}"


def read_catalog(media_dir: Path) -> tuple[dict[str, Any], dict[str, Path], int]:
    catalog = json.loads((media_dir / "catalog.json").read_text(encoding="utf-8"))
    videos = catalog.get("videos")
    if not isinstance(videos, list) or len(videos) != 27 or catalog.get("works_count") != len(videos):
        raise RuntimeError("catalog.json must contain exactly 27 public works")
    manifest = json.loads((media_dir / "ATTRIBUTION.json").read_text(encoding="utf-8"))
    registered = {row["video_id"]: row for row in manifest["assets"]}
    paths: dict[str, Path] = {}
    total_bytes = 0
    for item in videos:
        if not isinstance(item, dict):
            raise RuntimeError("catalog video entry is invalid")
        source = registered.pop(item.get("video_id"), None)
        kind = item.get("media_kind", "MP4")
        if not source or source["file"] != item["file"] or source.get("media_kind", "MP4") != kind:
            raise RuntimeError("unregistered public work")
        if kind == "MP3" and (item.get("keyframes") or item.get("cover") or item.get("keyframe_sprite")):
            raise RuntimeError("audio-only work cannot contain video frames")
        for field in (("file",) if kind == "MP3" else ("file", "cover", "keyframe_sprite")):
            name = item.get(field)
            path = media_dir / str(name or "")
            if (not name or not path.is_file() or path.parent != media_dir or path.is_symlink()
                    or path.name != name or name in paths or path.stat().st_size > 1048576):
                raise RuntimeError(f"missing catalog asset: {name}")
            digest_key = "sha256" if field == "file" else f"{field}_sha256"
            if hashlib.sha256(path.read_bytes()).hexdigest() != source.get(digest_key):
                raise RuntimeError(f"unverified asset: {name}")
            paths[str(name)] = path
            total_bytes += path.stat().st_size
        validate_video(item)
    audio = catalog.get("interview_audio")
    audio_path = media_dir / str(audio.get("file", "")) if isinstance(audio, dict) else media_dir / ""
    if (registered or not isinstance(audio, dict) or not audio_path.is_file() or audio_path.is_symlink()
            or audio_path.name != audio.get("file") or audio_path.name in paths
            or audio_path.parent != media_dir or audio_path.stat().st_size > 1048576
            or audio_path.name != manifest["interview_audio"]["file"]
            or hashlib.sha256(audio_path.read_bytes()).hexdigest() != manifest["interview_audio"]["sha256"]):
        raise RuntimeError("catalog interview audio is missing")
    paths[audio_path.name] = audio_path
    total_bytes += audio_path.stat().st_size
    return catalog, paths, total_bytes


def validate_range(start: Any, end: Any, duration: int, label: str) -> None:
    start_ms = int(start)
    end_ms = int(end)
    if start_ms < 0 or end_ms <= start_ms or end_ms > duration:
        raise RuntimeError(f"invalid time range in {label}: {start_ms}..{end_ms}/{duration}")


def validate_video(video: dict[str, Any]) -> None:
    video_id = str(video.get("video_id", ""))
    duration = int(video.get("duration_ms", 0))
    if not video_id or duration <= 0:
        raise RuntimeError("catalog video has no valid id or duration")
    captions = video.get("captions", [])
    if not isinstance(captions, list) or (not captions and video.get("audio_source") != "ORIGINAL_AMBIENT"):
        raise RuntimeError(f"video {video_id} has no captions")
    for row in captions:
        validate_range(row.get("start_ms"), row.get("end_ms"), duration, video_id + ":caption")
    for field in ("chapters", "keyframes"):
        for row in video.get(field, []):
            point = int(row.get("start_ms", -1))
            if point < 0 or point >= duration:
                raise RuntimeError(f"{field} time exceeds duration for {video_id}")
    for row in video.get("danmaku", []):
        point = int(row.get("playback_ms", -1))
        if point < 0 or point >= duration:
            raise RuntimeError(f"danmaku time exceeds duration for {video_id}")


def rows_from_response(response: Any) -> list[dict[str, Any]]:
    if isinstance(response, list):
        return [row for row in response if isinstance(row, dict)]
    if isinstance(response, dict):
        value = response.get("items") or response.get("videos") or response.get("data")
        if isinstance(value, list):
            return [row for row in value if isinstance(row, dict)]
    return []


def comment_tree_count(comments: Any) -> int:
    if not isinstance(comments, list):
        return 0
    return sum(1 + comment_tree_count(row.get("replies", [])) for row in comments if isinstance(row, dict))


def flatten_comment_tree(comments: Any, parent_id: str | None = None) -> list[tuple[dict[str, Any], str | None]]:
    rows: list[tuple[dict[str, Any], str | None]] = []
    if not isinstance(comments, list):
        return rows
    for row in comments:
        if not isinstance(row, dict):
            continue
        rows.append((row, parent_id))
        rows.extend(flatten_comment_tree(row.get("replies", []), str(row.get("comment_id") or "")))
    return rows


def seed_danmu_id(video_id: str, danmu_id: Any) -> str:
    """Map catalog-local IDs to stable UUIDs accepted by the batch API."""
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"pitayaflow-seed:danmu:{video_id}:{danmu_id}"))


def upload_public_video(client: ApiClient, video: dict[str, Any], path: Path) -> dict[str, Any]:
    body, content_type = multipart_body("file", path.name, path.read_bytes())
    query = urlencode({"title": video["title"], "rightsConfirmed": "true"})
    response = client.request("POST", f"/api/v1/videos?{query}", binary=body, content_type=content_type)
    if not isinstance(response, dict):
        raise RuntimeError("public video upload response is invalid")
    return response


def post_optional(client: ApiClient, method: str, path: str, payload: Any = None,
                  *, binary: bytes | None = None, content_type: str = "application/json") -> bool:
    try:
        client.request(method, path, payload, binary=binary, content_type=content_type)
        return True
    except RuntimeError as error:
        if "HTTP 404" in str(error) or "HTTP 405" in str(error):
            return False
        raise


def seed_video(client: ApiClient, video: dict[str, Any], assets: dict[str, Path], existing: list[dict[str, Any]],
               dry_run: bool, comment_clients: list[ApiClient] | None = None) -> dict[str, Any]:
    video_id = str(video["video_id"])
    matching = [row for row in existing if row.get("title") == video["title"]]
    if len(matching) > 1:
        raise RuntimeError(f"ambiguous title in seed account for {video_id}")
    match = matching[0] if matching else None
    if dry_run:
        return {"video_id": video_id, "created": match is None, "segments": len(video["captions"]),
                "danmaku": len(video.get("danmaku", [])), "comments": comment_tree_count(video.get("comments", [])),
                "rate_limited_comments": 0}
    if match is not None:
        client.verify_existing(match, assets[video["file"]])
    created = match is None
    record = upload_public_video(client, video, assets[video["file"]]) if created else match
    actual_id = str(record.get("video_id") or record.get("id") or video_id)
    version = int(record.get("source_version") or video.get("source_version") or 1)
    actual_duration_ms = int(record.get("duration_ms") or video.get("duration_ms") or 0)
    status = str(record.get("status") or ("DRAFT" if created else ""))
    encoded = quote(actual_id, safe="")
    current_segments = []
    if status == "DRAFT":
        current_segments = rows_from_response(
            client.request("GET", f"/api/v1/videos/{encoded}/mine/segments?sourceVersion={version}")
        )
    existing_seg_keys = {
        (int(row.get("start_ms", -1)), int(row.get("end_ms", -1)), str(row.get("text") or "").strip())
        for row in current_segments
    }
    segment_count = 0
    if status != "PUBLISHED":
        for caption in video.get("captions", []):
            start_ms = max(0, int(caption["start_ms"]))
            raw_end = int(caption["end_ms"])
            end_ms = min(raw_end, actual_duration_ms) if actual_duration_ms > 0 else raw_end
            if end_ms <= start_ms:
                continue
            orig = str(caption.get("original_text") or "").strip()
            zh = str(caption.get("text") or "").strip()
            combined = f"{orig} | {zh}" if orig and zh and orig != zh else (zh or orig)
            text = combined[:590]
            if (start_ms, end_ms, text) in existing_seg_keys:
                continue
            client.request("POST", f"/api/v1/videos/{encoded}/segments", {
                "sourceVersion": version,
                "startMs": start_ms,
                "endMs": end_ms,
                "sourceType": "NARRATION",
                "text": text,
                "synthetic": True,
            })
            existing_seg_keys.add((start_ms, end_ms, text))
            segment_count += 1
        client.request("POST", f"/api/v1/videos/{encoded}/publish", {"sourceVersion": version})
    channel = video["channel_slug"]
    aliases = {"interview-prep": "interview-review", "ai-engineering": "ai-agent", "frontend-eng": "frontend-ui"}
    client.request("PUT", f"/api/v1/community/videos/{encoded}/channel",
                   {"channelSlug": aliases.get(channel, channel)})
    events = [{
        "sourceVersion": version,
        "clientEventId": seed_danmu_id(video_id, row["danmu_id"]),
        "playbackMs": min(int(row["playback_ms"]), max(0, actual_duration_ms - 100)) if actual_duration_ms > 0 else int(row["playback_ms"]),
        "text": row["text"],
        "color": row.get("color") or "#FFFFFF",
        "mode": row.get("mode") or "scroll",
    } for row in video.get("danmaku", [])]
    danmaku_count = 0
    if events:
        try:
            ack = client.request("POST", f"/api/v1/videos/{encoded}/danmu/batch-ingest", events)
            if isinstance(ack, list):
                danmaku_count = len({
                    item.get("ingest_id")
                    for item in ack
                    if isinstance(item, dict) and item.get("status") == "PENDING"
                })
            else:
                danmaku_count = len(events)
        except RuntimeError as error:
            if "HTTP 404" not in str(error) and "HTTP 405" not in str(error):
                raise
    comments_count = 0
    rate_limited_comments = 0
    pool = comment_clients if comment_clients else [client]
    cursor_idx = 0

    def post_comment_with_pool(payload: dict[str, Any]) -> dict[str, Any] | None:
        nonlocal cursor_idx, rate_limited_comments
        for attempt in range(len(pool)):
            actor = pool[(cursor_idx + attempt) % len(pool)]
            try:
                resp = actor.request("POST", f"/api/v1/community/videos/{encoded}/comments", payload)
                cursor_idx = (cursor_idx + attempt + 1) % len(pool)
                return resp if isinstance(resp, dict) else {}
            except RuntimeError as err:
                if "HTTP 429" in str(err):
                    continue
                raise
        rate_limited_comments += 1
        return None

    discussion = client.request("GET", f"/api/v1/community/videos/{encoded}/comments")
    current_comments = rows_from_response(discussion)
    if discussion.get("next_cursor") or any(row.get("next_reply_cursor") for row in current_comments):
        raise RuntimeError("refusing to seed an existing discussion with unloaded comments")
    existing_roots: dict[str, dict[str, Any]] = {}
    existing_replies: dict[tuple[str, str], dict[str, Any]] = {}
    for row, parent_id in flatten_comment_tree(current_comments):
        body = str(row.get("body") or "")
        if parent_id is None:
            existing_roots.setdefault(body, row)
        else:
            existing_replies.setdefault((parent_id, body), row)
    for root in video.get("comments", []):
        root_body = str(root.get("body") or "")
        root_match = existing_roots.get(root_body)
        root_id = str(root_match.get("comment_id")) if root_match and root_match.get("comment_id") else None
        if not root_id:
            root_response = post_comment_with_pool({"sourceVersion": version, "body": root_body})
            if root_response is None:
                continue
            comments_count += 1
            root_id = root_response.get("comment_id")
        if not root_id:
            continue
        for reply in root.get("replies", []):
            reply_body = str(reply.get("body") or "")
            if (root_id, reply_body) in existing_replies:
                continue
            rep_resp = post_comment_with_pool({"sourceVersion": version, "body": reply_body, "parentId": root_id})
            if rep_resp is not None:
                comments_count += 1
    return {"video_id": actual_id, "created": created, "segments": segment_count,
            "danmaku": danmaku_count, "comments": comments_count,
            "rate_limited_comments": rate_limited_comments}


def run(args: argparse.Namespace) -> dict[str, Any]:
    started = time.monotonic()
    media_dir = Path(args.media_dir)
    catalog, assets, total_bytes = read_catalog(media_dir)
    audio_count = sum(item.get("media_kind") == "MP3" for item in catalog["videos"])
    client = ApiClient(args.api_base, args.username, args.password)
    if args.dry_run:
        results = [seed_video(client, video, assets, [], True) for video in catalog["videos"]]
        audio = catalog["interview_audio"]
        return {"status": "ok", "dry_run": True, "videos": len(results) - audio_count, "public_audio": audio_count,
                "captions": sum(item["segments"] for item in results),
                "danmaku_entries": sum(item["danmaku"] for item in results),
                "comments": sum(item["comments"] for item in results),
                "interview_audio": str(audio["file"]), "media_bytes": total_bytes,
                "elapsed_ms": round((time.monotonic() - started) * 1000, 2)}
    client.login()
    comment_clients: list[ApiClient] = [client]
    if args.comment_accounts:
        for pair in args.comment_accounts.split(","):
            pair = pair.strip()
            if ":" not in pair:
                continue
            c_user, c_pass = pair.split(":", 1)
            c_client = ApiClient(args.api_base, c_user.strip(), c_pass.strip())
            c_client.login()
            comment_clients.append(c_client)
    existing = rows_from_response(client.request("GET", "/api/v1/videos/mine?limit=100"))
    if len(existing) >= 100:
        raise RuntimeError("use a dedicated test account with fewer than 100 works")
    results = [seed_video(client, video, assets, existing, False, comment_clients) for video in catalog["videos"]]
    audio = catalog["interview_audio"]
    media_rows = rows_from_response(client.request("GET", "/api/v1/media?limit=100"))
    found_audio = next((row for row in media_rows if row.get("filename") == audio["file"]), None)
    audio_status = "existing" if found_audio else "uploaded"
    if not found_audio:
        body, content_type = multipart_body("file", audio["file"], assets[audio["file"]].read_bytes())
        client.request("POST", "/api/v1/media", binary=body, content_type=content_type)
    return {"status": "ok", "dry_run": False, "videos": len(results) - audio_count, "public_audio": audio_count,
            "created": sum(1 for item in results if item["created"]),
            "segments": sum(item["segments"] for item in results),
            "danmaku_entries": sum(item["danmaku"] for item in results),
            "comments": sum(item["comments"] for item in results),
            "rate_limited_comments": sum(item["rate_limited_comments"] for item in results),
            "interview_audio": audio_status, "media_bytes": total_bytes,
            "elapsed_ms": round((time.monotonic() - started) * 1000, 2)}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--api-base", default=DEFAULT_API_BASE)
    parser.add_argument("--media-dir", type=Path, default=DEFAULT_MEDIA_DIR)
    parser.add_argument("--username")
    parser.add_argument("--password")
    parser.add_argument("--comment-accounts", default="", help="Comma-separated user:pass list for multi-user community comment seeding")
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
