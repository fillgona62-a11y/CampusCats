"""Account profiles and limited, revocable sharing."""
import base64
import binascii
import io
import re
import secrets

from PIL import Image, ImageOps, UnidentifiedImageError

from media import Problem


PRESETS = frozenset(f"avatar-{index:02d}" for index in range(1, 19))
AVATAR_JSON_LIMIT = 6 * 1024 * 1024


def _get_profile(db, uid):
    return db.execute(
        "SELECT bio,share_token,avatar_preset,avatar_version FROM user_profiles WHERE user_id=?", (uid,)
    ).fetchone()


def own_profile(db, uid):
    row = _get_profile(db, uid)
    if row is None:
        return {"bio": "", "share_token": None, "avatar_preset": None, "avatar_url": None}
    return {
        "bio": row["bio"],
        "share_token": row["share_token"],
        "avatar_preset": row["avatar_preset"],
        "avatar_url": f"/api/me/avatar?v={row['avatar_version']}" if row["avatar_version"] else None,
    }


def _ensure_profile(db, uid):
    db.execute("BEGIN IMMEDIATE")
    active = db.execute("SELECT 1 FROM users WHERE id=? AND recovery_hash<>''", (uid,)).fetchone()
    if active is None:
        raise Problem("请先登录。", 401)
    db.execute("INSERT INTO user_profiles(user_id) VALUES(?) ON CONFLICT(user_id) DO NOTHING", (uid,))


def update_profile(db, uid, body):
    if not body or set(body) - {"bio", "share"}:
        raise Problem("请检查个人主页设置。")
    bio = body.get("bio")
    if "bio" in body and (not isinstance(bio, str) or len(bio.strip()) > 80
                           or any(ord(char) < 32 or 127 <= ord(char) <= 159 for char in bio.strip())):
        raise Problem("简介最多 80 个字符，请输入一行文字。")
    if "share" in body and type(body["share"]) is not bool:
        raise Problem("请检查主页分享设置。")
    _ensure_profile(db, uid)
    if "bio" in body:
        db.execute("UPDATE user_profiles SET bio=? WHERE user_id=?", (bio.strip(), uid))
    if "share" in body:
        if body["share"]:
            db.execute("UPDATE user_profiles SET share_token=? WHERE user_id=? AND share_token IS NULL",
                       (secrets.token_hex(16), uid))
        else:
            db.execute("UPDATE user_profiles SET share_token=NULL WHERE user_id=?", (uid,))
    return {"profile": own_profile(db, uid)}


def _avatar_image(value):
    if not isinstance(value, str):
        raise Problem("请上传 JPG 或 PNG 头像。")
    marker, sep, payload = value.partition(",")
    if not sep or marker not in ("data:image/jpeg;base64", "data:image/png;base64"):
        raise Problem("请上传 JPG 或 PNG 头像。")
    try:
        raw = base64.b64decode(payload, validate=True)
    except (ValueError, binascii.Error):
        raise Problem("头像编码无效，请重新选择。") from None
    if len(raw) > 4 * 1024 * 1024:
        raise Problem("头像超过 4 MiB，请缩小后再上传。", 413)
    try:
        with Image.open(io.BytesIO(raw), formats=["JPEG", "PNG"]) as source:
            if source.width * source.height > 16_000_000:
                raise Problem("头像像素过高，请缩小后再上传。", 413)
            if source.format.lower() not in marker:
                raise Problem("头像格式与文件内容不匹配。")
            image = ImageOps.exif_transpose(source).convert("RGB")
            image = ImageOps.fit(image, (256, 256), Image.Resampling.LANCZOS)
            output = io.BytesIO()
            image.save(output, format="JPEG", quality=85, optimize=True)
            return output.getvalue()
    except (OSError, UnidentifiedImageError, Image.DecompressionBombError, ValueError):
        raise Problem("无法读取头像，请重新选择。") from None


def update_avatar(db, uid, body):
    preset, image, version = None, None, None
    if set(body) == {"preset"} and isinstance(body["preset"], str) and body["preset"] in PRESETS:
        preset = body["preset"]
    elif set(body) == {"image"}:
        image = _avatar_image(body["image"])
        version = secrets.token_hex(16)
    elif set(body) != {"remove"} or body["remove"] is not True:
        raise Problem("请选择预设头像、上传图片或恢复默认头像。")
    _ensure_profile(db, uid)
    db.execute("UPDATE user_profiles SET avatar_preset=?,avatar_image=?,avatar_version=? WHERE user_id=?",
               (preset, image, version, uid))
    return {"profile": own_profile(db, uid)}


def avatar(db, uid):
    row = db.execute("SELECT avatar_image FROM user_profiles WHERE user_id=?", (uid,)).fetchone()
    if not row or row[0] is None:
        raise Problem("头像不存在。", 404)
    return bytes(row[0])


def shared_profile(db, token):
    row = db.execute("""SELECT p.user_id,p.bio,p.avatar_preset,p.avatar_version,u.nickname FROM user_profiles p
                       JOIN users u ON u.id=p.user_id WHERE p.share_token=?""", (token,)).fetchone()
    if row is None:
        raise Problem("该个人主页已关闭分享或链接无效。", 404)
    return row["user_id"], {
        "nickname": row["nickname"],
        "bio": row["bio"],
        "avatar_preset": row["avatar_preset"],
        "avatar_url": f"/api/profiles/{token}/avatar?v={row['avatar_version']}" if row["avatar_version"] else None,
    }
