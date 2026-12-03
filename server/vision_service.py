"""Loopback-only WSGI entry point for the Go service."""

import base64
import hmac
import json
import logging
import os
from contextlib import closing
from http import HTTPStatus
from pathlib import Path
from threading import BoundedSemaphore

import catalog
import providers
from app import read_json
from media import Problem, prepare

LOG = logging.getLogger(__name__)
MAX_PHOTO_REQUEST = 9 * 1024 * 1024


def prepare_sighting(db, data_dir, media_dir, body):
    uid = catalog.integer(body.pop("_user_id", None))
    metadata = catalog.validate_upload(body)
    if not metadata["server_decision"]:
        raise Problem("缺少联合辨认授权选项。")
    previous = db.execute(
        "SELECT id,request_hash FROM frames WHERE user_id=? AND request_id=?",
        (uid, metadata["request_id"]),
    ).fetchone()
    if previous:
        if previous["request_hash"] != metadata["request_hash"]:
            raise Problem("此提交编号已被其他内容使用，请重新提交。", 409)
        return {"previous_frame_id": previous["id"], "metadata": metadata}
    for cat_id in metadata["selected"]:
        catalog.one(db, "SELECT 1 FROM sightings WHERE cat_id=? AND status='confirmed'", cat_id)

    boxes = metadata["boxes"]
    frame, targets, media = prepare(body.get("photo"), boxes)
    if db.execute("SELECT 1 FROM frames WHERE image=?", (frame,)).fetchone():
        return {"metadata": metadata, "image": frame, "duplicate_image": True}
    revision = db.execute("SELECT revision FROM campus_reference_state WHERE singleton").fetchone()[0]
    token = providers.active.set(providers.effective(db, None, data_dir) if metadata["cloud_allowed"] else None)
    try:
        decisions, _ = catalog._recognize_upload(
            db, media_dir, uid, body["photo"], boxes, metadata["area"], targets, metadata["cloud_allowed"]
        )
    finally:
        providers.active.reset(token)
    if any(item["record_status"]["status"] == "not_a_cat" for item in decisions):
        raise Problem("这张照片没有可确认的猫咪，请使用清晰的猫咪照片重新提交。", 422)
    metadata["suggestions"] = [
        catalog.integer(value) if value is not None else None for value in metadata["suggestions"]
    ]
    return {
        "metadata": metadata,
        "image": frame,
        "revision": revision,
        "targets": [
            {"box": box, "crop": crop, "thumb": thumb, "analysis": analysis, "decision": decision}
            for (box, crop, thumb, analysis, _), decision in zip(targets, decisions, strict=True)
        ],
        "media": {name: base64.b64encode(data).decode("ascii") for name, data in media.items()},
    }


def create_app():
    key = os.environ["CAMPUS_VISION_KEY"].encode("utf-8")
    if len(key) < 32 or not os.environ.get("CAMPUS_DATABASE_URL"):
        raise ValueError("Configure CAMPUS_VISION_KEY and CAMPUS_DATABASE_URL for the private vision service")
    data_dir = Path(os.environ["CAMPUS_DATA_DIR"]).resolve()
    media_dir = Path(os.getenv("CAMPUS_MEDIA_DIR") or data_dir / "media").resolve()
    db_path = data_dir / "campus.sqlite3"
    compute_slots = BoundedSemaphore(3)

    def dispatch(env):
        if env["REQUEST_METHOD"] != "POST":
            raise Problem("不支持该请求方式。", 405)
        path = env["PATH_INFO"]
        limit = 4096 if path == "/internal/v1/receipt" else MAX_PHOTO_REQUEST
        body = read_json(env, limit)
        if path == "/internal/v1/detect":
            return catalog.detect_photo(body)
        with closing(catalog.connect(db_path)) as db, db:
            if path == "/internal/v1/prepare":
                return prepare_sighting(db, data_dir, media_dir, body)
            if path == "/internal/v1/identify":
                user_id = body.pop("_user_id", None)
                token = providers.active.set(providers.effective(db, None, data_dir))
                try:
                    return catalog.identify(db, body, media_dir, reviewer_uid=user_id)
                finally:
                    providers.active.reset(token)
            if path == "/internal/v1/receipt":
                frame = catalog.integer(body.get("frame_id"))
                uid = catalog.integer(body.get("_user_id"))
                catalog.one(db, "SELECT 1 FROM frames WHERE id=? AND user_id=?", frame, uid)
                return catalog.upload_receipt(db, frame)
        raise Problem("记录不存在或已撤回。", 404)

    def application(env, start_response):
        given = env.get("HTTP_AUTHORIZATION", "").encode("utf-8")
        status = 200
        try:
            if env.get("REMOTE_ADDR") not in {"127.0.0.1", "::1"} or not hmac.compare_digest(given, b"Bearer " + key):
                raise Problem("记录不存在或已撤回。", 404)
            if env["PATH_INFO"] in {"/internal/v1/identify", "/internal/v1/detect", "/internal/v1/prepare"}:
                if not compute_slots.acquire(blocking=False):
                    raise Problem("当前辨认请求较多，请稍后重试。", 503)
                try:
                    result = dispatch(env)
                finally:
                    compute_slots.release()
            elif env["PATH_INFO"] == "/internal/v1/receipt":
                result = dispatch(env)
            else:
                raise Problem("记录不存在或已撤回。", 404)
            body = json.dumps(result, ensure_ascii=False, allow_nan=False).encode()
        except Problem as exc:
            status, body = exc.status, json.dumps({"error": str(exc)}, ensure_ascii=False).encode()
        except Exception as exc:
            LOG.error("Private vision request failed (%s)", type(exc).__name__)
            status, body = 500, '{"error":"视觉服务暂不可用，请稍后再试。"}'.encode()
        start_response(f"{status} {HTTPStatus(status).phrase}", [
            ("Content-Type", "application/json; charset=utf-8"),
            ("Cache-Control", "no-store"), ("Content-Length", str(len(body))),
        ])
        return [body]

    return application


def create_gateway_app():
    """Share model memory between the temporary v0.6.8 compatibility API and vision."""
    from app import create_app as public_application

    compatible = public_application()
    vision = create_app()

    def application(env, start_response):
        handler = vision if env["PATH_INFO"].startswith("/internal/") else compatible
        return handler(env, start_response)

    return application
