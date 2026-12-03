"""Loopback-only WSGI entry point for the Go service."""

import base64
import hmac
import json
import logging
import os
import time
from argparse import ArgumentParser
from contextlib import closing
from http import HTTPStatus
from pathlib import Path
from threading import BoundedSemaphore
from wsgiref.simple_server import make_server

import agent
import catalog
import diagnostics
import providers
from app import LocalServer, read_json
from media import Problem, prepare

LOG = logging.getLogger(__name__)
MAX_PHOTO_REQUEST = 9 * 1024 * 1024
IMAGE_OPERATIONS = {"detect", "identify", "prepare", "legacy-upload", "agent-chat"}
COMPUTE_OPERATIONS = IMAGE_OPERATIONS | {"agent-test", "me-candidates", "review-similar", "review-queue"}
OPERATIONS = COMPUTE_OPERATIONS | {"receipt", "agent-status", "agent-encrypt"}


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
    data_dir.mkdir(parents=True, exist_ok=True)
    media_dir.mkdir(parents=True, exist_ok=True)
    db_path = data_dir / "campus.sqlite3"
    compute_slots = BoundedSemaphore(3)

    def dispatch(env, operation):
        if env["REQUEST_METHOD"] != "POST":
            raise Problem("不支持该请求方式。", 405)
        limit = MAX_PHOTO_REQUEST + 8192 if operation in IMAGE_OPERATIONS else 8192
        body = read_json(env, limit)
        if operation == "detect":
            return catalog.detect_photo(body)
        if operation == "agent-encrypt":
            api_key = providers.text_field(body, "api_key", 2048)
            ciphertext = providers.cipher(data_dir, create=True).encrypt(api_key.encode())
            return {"token": base64.b64encode(ciphertext).decode("ascii")}
        with closing(catalog.connect(db_path)) as db, db:
            if operation == "prepare":
                return prepare_sighting(db, data_dir, media_dir, body)
            user_id = body.pop("_user_id", None)
            if user_id is not None:
                user_id = catalog.integer(user_id)
            if operation in {"identify", "legacy-upload", "agent-chat", "agent-status"}:
                provider_user = user_id if operation.startswith("agent-") else None
                token = providers.active.set(providers.effective(db, provider_user, data_dir))
                try:
                    if operation == "agent-chat":
                        return agent.chat(db, body, media_dir)
                    if operation == "agent-status":
                        return agent.status_info()
                    if operation == "legacy-upload":
                        return catalog.upload(db, media_dir, catalog.integer(user_id), body)
                    return catalog.identify(db, body, media_dir, reviewer_uid=user_id)
                finally:
                    providers.active.reset(token)
            if operation == "receipt":
                frame = catalog.integer(body.get("frame_id"))
                uid = catalog.integer(user_id)
                catalog.one(db, "SELECT 1 FROM frames WHERE id=? AND user_id=?", frame, uid)
                return catalog.upload_receipt(db, frame)
            if operation == "agent-test":
                owner = body.pop("owner", None)
                if type(owner) is not int or not 0 <= owner < 2**63:
                    raise Problem("编号无效。")
                body["action"] = "test"
                return providers.configure(db, owner, body, data_dir)
            if operation == "me-candidates":
                rows = db.execute(catalog.SIGHTING_QUERY + " WHERE f.user_id=? AND s.status='pending'",
                                  (catalog.integer(user_id),))
                return {s["id"]: s["candidates"] for s in catalog.serialize(db, rows, private=True)}
            if operation == "review-similar":
                return catalog.similar_pending(db, catalog.integer(body.get("sighting_id")))
            if operation == "review-queue":
                rows = db.execute(catalog.SIGHTING_QUERY + """
                    WHERE s.status='pending' AND NOT EXISTS (
                        SELECT 1 FROM community_topics t WHERE t.sighting_id=s.id AND t.state='poll'
                    ) ORDER BY s.id
                """)
                return catalog.serialize(db, rows, private=True)
        raise Problem("记录不存在或已撤回。", 404)

    def application(env, start_response):
        given = env.get("HTTP_AUTHORIZATION", "").encode("utf-8")
        status = 200
        token = None
        started = time.monotonic()
        try:
            if env.get("REMOTE_ADDR") not in {"127.0.0.1", "::1"} or not hmac.compare_digest(given, b"Bearer " + key):
                raise Problem("记录不存在或已撤回。", 404)
            path = env["PATH_INFO"]
            operation = path.removeprefix("/internal/v1/") if path.startswith("/internal/v1/") else ""
            if operation not in OPERATIONS:
                raise Problem("记录不存在或已撤回。", 404)
            if operation in IMAGE_OPERATIONS or operation == "agent-test":
                token = diagnostics.begin(env.get("HTTP_X_REQUEST_ID"))
            if operation in COMPUTE_OPERATIONS:
                if not compute_slots.acquire(blocking=False):
                    raise Problem("当前辨认请求较多，请稍后重试。", 503)
                try:
                    result = dispatch(env, operation)
                finally:
                    compute_slots.release()
            else:
                result = dispatch(env, operation)
            body = json.dumps(result, ensure_ascii=False, allow_nan=False).encode()
        except Problem as exc:
            status, body = exc.status, json.dumps({"error": str(exc)}, ensure_ascii=False).encode()
        except Exception as exc:
            LOG.error("Private vision request failed (%s)", type(exc).__name__)
            status, body = 500, '{"error":"视觉服务暂不可用，请稍后再试。"}'.encode()
        finally:
            if token is not None:
                diagnostics.event(operation, f"http_{status}", started)
                diagnostics.request_id.reset(token)
        start_response(f"{status} {HTTPStatus(status).phrase}", [
            ("Content-Type", "application/json; charset=utf-8"),
            ("Cache-Control", "no-store"), ("Content-Length", str(len(body))),
        ])
        return [body]

    return application


def main():
    logging.basicConfig(level=logging.INFO)
    parser = ArgumentParser(description="Run the private CampusCats vision worker on loopback.")
    parser.add_argument("--port", type=int, default=os.getenv("CAMPUS_VISION_DEV_PORT", "8765"))
    args = parser.parse_args()
    if not 0 < args.port <= 65535:
        parser.error("port must be between 1 and 65535")
    with make_server("127.0.0.1", args.port, create_app(), LocalServer) as service:
        service.serve_forever()


if __name__ == "__main__":
    main()


def create_gateway_app():
    """Share model memory between the temporary v0.6.8 compatibility API and vision."""
    from app import create_app as public_application

    compatible = public_application()
    vision = create_app()

    def application(env, start_response):
        handler = vision if env["PATH_INFO"].startswith("/internal/") else compatible
        return handler(env, start_response)

    return application
