"""Delivery and single-use verification for signup email codes."""
import hashlib
import hmac
import os
import re
import secrets
import smtplib
import ssl
from email.message import EmailMessage

from database import clock_seconds
from media import Problem


VALID_SECONDS = 600
RESEND_SECONDS = 60
MAX_ATTEMPTS = 5


def _mailbox(value):
    return (value.isascii() and re.fullmatch(r"[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-zA-Z0-9.-]+\.[a-zA-Z0-9-]+", value)
            and not re.search(r"\.\.|\.@|@\.", value))


def code_key():
    key = os.environ.get("CAMPUS_REGISTRATION_CODE_KEY", "").encode()
    if len(key) < 32:
        raise Problem("邮箱验证暂不可用，请稍后再试。", 503)
    return key


def code_digest(key, email, request_id, code):
    message = "\0".join(("register", email, request_id, code)).encode()
    return hmac.new(key, message, hashlib.sha256).hexdigest()


def _smtp_settings():
    host = os.environ.get("CAMPUS_SMTP_HOST", "smtp.qq.com").strip()
    security = os.environ.get("CAMPUS_SMTP_SECURITY", "tls").strip().lower()
    user = os.environ.get("CAMPUS_SMTP_USER", "").strip()
    password = os.environ.get("CAMPUS_SMTP_PASSWORD", "")
    sender = os.environ.get("CAMPUS_SMTP_FROM", "").strip() or user
    try:
        port = int(os.environ.get("CAMPUS_SMTP_PORT", "465" if security == "tls" else "587"))
    except ValueError:
        port = 0
    if not (host and 1 <= port <= 65535 and security in ("tls", "starttls")
            and user and password and _mailbox(sender)):
        raise Problem("邮件发送服务暂不可用，请稍后再试。", 503)
    return host, port, security, user, password, sender


def send_code(settings, email, code):
    host, port, security, user, password, sender = settings
    message = EmailMessage()
    message["From"] = sender
    message["To"] = email
    message["Subject"] = "琴园有猫注册验证码"
    message.set_content(f"你的注册验证码是 {code}，10 分钟内有效。请妥善保管验证码。")
    tls = ssl.create_default_context()
    smtp = (smtplib.SMTP_SSL(host, port, timeout=8, context=tls) if security == "tls"
            else smtplib.SMTP(host, port, timeout=8))
    try:
        if security == "starttls":
            smtp.starttls(context=tls)
        smtp.login(user, password)
        smtp.send_message(message, from_addr=sender, to_addrs=[email])
    finally:
        smtp.close()


def request_code(db, email, peer):
    from accounts import throttle

    if not _mailbox(email):
        raise Problem("请输入有效的邮箱地址。")
    key = code_key()
    settings = _smtp_settings()
    throttle(db, f"register-code-ip:{peer}", 90, 3600)
    throttle(db, f"register-code-email:{email}", 5, 3600)
    request_id = secrets.token_hex(16)
    code = f"{secrets.randbelow(1_000_000):06d}"
    db.execute("BEGIN IMMEDIATE")
    now = clock_seconds(db)
    db.execute("DELETE FROM registration_codes WHERE expires_at<=?", (now,))
    db.execute("DELETE FROM registration_code_requests WHERE requested_at<=?", (now - 3600,))
    previous = db.execute("SELECT requested_at FROM registration_code_requests WHERE email=?", (email,)).fetchone()
    if previous and previous[0] > now - RESEND_SECONDS:
        raise Problem("验证码发送过于频繁，请稍后再试。", 429)
    db.execute("""INSERT INTO registration_code_requests(email,requested_at,request_id) VALUES(?,?,?)
                  ON CONFLICT(email) DO UPDATE SET requested_at=excluded.requested_at,request_id=excluded.request_id""",
               (email, now, request_id))
    exists = db.execute("SELECT 1 FROM users WHERE lower(email)=?", (email,)).fetchone()
    db.commit()
    if exists:
        return {"ok": True, "retry_after": RESEND_SECONDS}

    try:
        send_code(settings, email, code)
    except (OSError, smtplib.SMTPException, ValueError):
        db.execute("BEGIN IMMEDIATE")
        db.execute("DELETE FROM registration_code_requests WHERE email=? AND request_id=?", (email, request_id))
        db.commit()
        raise Problem("暂时无法发送验证码，请稍后再试。", 503) from None

    db.execute("BEGIN IMMEDIATE")
    request = db.execute("SELECT request_id FROM registration_code_requests WHERE email=?", (email,)).fetchone()
    exists = db.execute("SELECT 1 FROM users WHERE lower(email)=?", (email,)).fetchone()
    if request and request[0] == request_id and not exists:
        db.execute("""INSERT INTO registration_codes(email,code_digest,expires_at,attempts,request_id) VALUES(?,?,?,0,?)
                      ON CONFLICT(email) DO UPDATE SET code_digest=excluded.code_digest,
                          expires_at=excluded.expires_at,attempts=0,request_id=excluded.request_id""",
                   (email, code_digest(key, email, request_id, code), clock_seconds(db) + VALID_SECONDS, request_id))
    return {"ok": True, "retry_after": RESEND_SECONDS}


def consume_code(db, email, code, key):
    """Check a code inside the registration transaction."""
    row = db.execute("SELECT code_digest,expires_at,attempts,request_id FROM registration_codes WHERE email=?",
                     (email,)).fetchone()
    if not row or row["attempts"] >= MAX_ATTEMPTS or row["expires_at"] <= clock_seconds(db):
        raise Problem("验证码无效或已过期，请重新获取。")
    actual = code_digest(key, email, row["request_id"], code)
    if not hmac.compare_digest(row["code_digest"], actual):
        db.execute("UPDATE registration_codes SET attempts=attempts+1 WHERE email=?", (email,))
        db.commit()
        raise Problem("验证码无效或已过期，请重新获取。")
    db.execute("DELETE FROM registration_codes WHERE email=?", (email,))
    db.execute("DELETE FROM registration_code_requests WHERE email=?", (email,))
