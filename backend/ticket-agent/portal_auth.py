#!/usr/bin/env python3
"""Account approval and browser-assisted device linking for the TV Ticket Agent."""
import argparse, base64, fcntl, hashlib, hmac, ipaddress, json, logging, os, re, secrets, smtplib, ssl, sqlite3, tempfile, time, uuid
from datetime import datetime, timezone, timedelta
from http.cookies import SimpleCookie
from email.message import EmailMessage
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

DB = Path(os.environ.get("TV_TICKET_DB", "/var/lib/tv-ticket-agent/tickets.sqlite3"))
MAIL_CONFIG = DB.parent / "smtp-settings.json"
MAIL_KEY = DB.parent / "smtp-settings.key"
SMTP_BOOTSTRAP_FILE = DB.parent / "smtp-bootstrap.json"
MAIL_SENDER = "dinceryuksek@gmail.com"
MAIL_HOST = "smtp.gmail.com"
MAIL_PORT = 587
logger = logging.getLogger("tv-ticket-portal")
PORTAL_ORIGIN = "https://tickets.dinceryuksek.com"
SESSION_COOKIE = "tv_ticket_session"
CSRF_COOKIE = "tv_ticket_csrf"
SESSION_HOURS = 24 * 14
LINK_MINUTES = 30
PBKDF2_ITERATIONS = 500_000
DEVICE_SCOPES = ["tickets:read", "tickets:create", "tickets:reply", "tickets:cancel"]
EMAIL_RE = re.compile(r"^[^@\s]{1,64}@[^@\s.]+(?:\.[^@\s.]+)+$")

class PortalError(Exception):
    def __init__(self, status, code, message):
        self.status, self.code, self.message = status, code, message

def now_dt():
    return datetime.now(timezone.utc)

def stamp(value=None):
    value = value or now_dt()
    return value.isoformat(timespec="milliseconds").replace("+00:00", "Z")

def parse_stamp(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))

def db():
    c = sqlite3.connect(DB, timeout=8, isolation_level=None)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA foreign_keys=ON")
    c.execute("PRAGMA busy_timeout=8000")
    return c

def hash_token(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()

def _atomic_secret_write(path, payload):
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temp_name = tempfile.mkstemp(prefix=path.name + ".", dir=str(path.parent))
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "wb") as stream:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp_name, path)
        os.chmod(path, 0o600)
    finally:
        try:
            os.unlink(temp_name)
        except FileNotFoundError:
            pass

def _mail_encryption_key():
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(MAIL_KEY, flags)
    except FileNotFoundError:
        key = secrets.token_bytes(32)
        create_flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0)
        try:
            fd = os.open(MAIL_KEY, create_flags, 0o600)
        except FileExistsError:
            fd = os.open(MAIL_KEY, flags)
        else:
            with os.fdopen(fd, "wb") as stream:
                stream.write(key)
                stream.flush()
                os.fsync(stream.fileno())
            return key
    with os.fdopen(fd, "rb") as stream:
        key = stream.read(64)
    if len(key) != 32:
        raise RuntimeError("SMTP encryption key is invalid")
    return key

def _save_mail_settings(sender, app_password):
    nonce = secrets.token_bytes(12)
    encrypted = AESGCM(_mail_encryption_key()).encrypt(nonce, app_password.encode("utf-8"), sender.encode("utf-8"))
    payload = json.dumps({
        "sender": sender,
        "nonce": base64.urlsafe_b64encode(nonce).decode("ascii"),
        "ciphertext": base64.urlsafe_b64encode(encrypted).decode("ascii")
    }, separators=(",", ":")).encode("utf-8")
    _atomic_secret_write(MAIL_CONFIG, payload)

def _load_mail_settings():
    if not MAIL_CONFIG.is_file():
        return None
    try:
        data = json.loads(MAIL_CONFIG.read_text(encoding="utf-8"))
        sender = data["sender"]
        nonce = base64.urlsafe_b64decode(data["nonce"])
        ciphertext = base64.urlsafe_b64decode(data["ciphertext"])
        password = AESGCM(_mail_encryption_key()).decrypt(nonce, ciphertext, sender.encode("utf-8")).decode("utf-8")
        if sender != MAIL_SENDER or not password:
            raise ValueError("invalid SMTP settings")
        return sender, password
    except Exception as exc:
        logger.error("SMTP settings could not be read (%s)", type(exc).__name__)
        raise RuntimeError("SMTP settings are unreadable") from None

def _smtp_send(sender, app_password, recipient, subject, body):
    message = EmailMessage()
    message["From"] = sender
    message["To"] = recipient
    message["Subject"] = subject
    message.set_content(body)
    context = ssl.create_default_context()
    with smtplib.SMTP(MAIL_HOST, MAIL_PORT, timeout=18) as server:
        server.ehlo()
        server.starttls(context=context)
        server.ehlo()
        server.login(sender, app_password)
        server.send_message(message)

def send_password_reset_email(recipient, reset_url):
    settings = _load_mail_settings()
    if not settings:
        return False
    sender, app_password = settings
    body = (
        "TV Kumanda hesabınız için parola sıfırlama isteği alındı.\n\n"
        "Yeni parola belirlemek için aşağıdaki bağlantıyı açın (30 dakika geçerlidir):\n"
        + reset_url
        + "\n\nBu isteği siz yapmadıysanız bu e-postayı yok sayabilirsiniz."
    )
    _smtp_send(sender, app_password, recipient, "TV Kumanda hesap parolası sıfırlama", body)
    return True

def configure_mail(data):
    sender = str(data.get("sender", MAIL_SENDER)).strip().lower()
    raw_password = data.get("app_password")
    if sender != MAIL_SENDER:
        raise PortalError(400, "smtp_sender_invalid", "Gönderici adresi dinceryuksek@gmail.com olmalı.")
    if not isinstance(raw_password, str):
        raise PortalError(400, "smtp_app_password_invalid", "Gmail Uygulama Şifresi gerekli.")
    app_password = re.sub(r"\s+", "", raw_password)
    if not re.fullmatch(r"[A-Za-z0-9]{16}", app_password):
        raise PortalError(400, "smtp_app_password_invalid", "Gmail Uygulama Şifresi 16 karakter olmalı.")
    # Send a real test message before persisting the credential.
    try:
        _smtp_send(sender, app_password, sender, "TV Kumanda SMTP bağlantı testi",
                   "Gmail SMTP bağlantısı başarılı. Parola sıfırlama e-postaları etkinleştirildi.")
    except smtplib.SMTPAuthenticationError:
        raise PortalError(400, "smtp_auth_failed", "Gmail kimlik doğrulaması başarısız. Uygulama Şifresini kontrol edin.")
    except (OSError, smtplib.SMTPException, ssl.SSLError):
        logger.warning("SMTP setup test failed")
        raise PortalError(502, "smtp_connection_failed", "Gmail SMTP sunucusuna bağlanılamadı. Biraz sonra tekrar deneyin.")
    _save_mail_settings(sender, app_password)
    return {"configured": True, "sender": sender, "test_email_sent": True}

def mail_config_status():
    configured = MAIL_CONFIG.is_file() and MAIL_KEY.is_file()
    return {"configured": configured, "sender": MAIL_SENDER if configured else None}

def configure_mail_with_bootstrap(data):
    token = data.get("setup_token")
    if not isinstance(token, str) or len(token) < 40 or len(token) > 200:
        raise PortalError(401, "smtp_setup_token_invalid", "İlk Gmail kurulum bağlantısı geçersiz veya süresi dolmuş.")
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(SMTP_BOOTSTRAP_FILE, flags)
    except OSError:
        raise PortalError(401, "smtp_setup_token_invalid", "İlk Gmail kurulum bağlantısı geçersiz veya süresi dolmuş.")
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise PortalError(409, "smtp_setup_in_progress", "Gmail ilk kurulumu zaten devam ediyor.")
        with os.fdopen(fd, "r", encoding="utf-8", closefd=False) as stream:
            setup = json.load(stream)
        valid = (
            isinstance(setup, dict)
            and isinstance(setup.get("token_hash"), str)
            and isinstance(setup.get("expires_at"), str)
            and parse_stamp(setup["expires_at"]) > now_dt()
            and hmac.compare_digest(setup["token_hash"], hash_token(token))
        )
        if not valid:
            raise PortalError(401, "smtp_setup_token_invalid", "İlk Gmail kurulum bağlantısı geçersiz veya süresi dolmuş.")
        if mail_config_status()["configured"]:
            raise PortalError(409, "smtp_already_configured", "Gmail SMTP zaten yapılandırılmış.")
        result = configure_mail(data)
        os.unlink(SMTP_BOOTSTRAP_FILE)
        return result
    except PortalError:
        raise
    except Exception as exc:
        logger.warning("SMTP bootstrap failed (%s)", type(exc).__name__)
        raise PortalError(500, "smtp_setup_failed", "Gmail ilk kurulumu tamamlanamadı.")
    finally:
        os.close(fd)

def request_password_reset(email):
    email = str(email or "").strip().lower()
    if not EMAIL_RE.fullmatch(email) or len(email) > 254:
        # Keep the public response identical for malformed and unknown addresses.
        return
    c = db()
    try:
        account = c.execute(
            "SELECT user_id,email,status FROM portal_accounts WHERE email=?", (email,)
        ).fetchone()
    finally:
        c.close()
    if not account or account["status"] in ("rejected", "disabled") or not mail_config_status()["configured"]:
        return
    token = secrets.token_urlsafe(32)
    token_hash = hash_token(token)
    created = now_dt()
    expires = created + timedelta(minutes=30)
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        c.execute("UPDATE portal_password_reset_tokens SET consumed_at=? WHERE account_id=? AND consumed_at IS NULL",
                  (stamp(created), account["user_id"]))
        c.execute(
            "INSERT INTO portal_password_reset_tokens(token_hash,account_id,created_at,expires_at,consumed_at) VALUES(?,?,?,?,NULL)",
            (token_hash, account["user_id"], stamp(created), stamp(expires))
        )
        c.execute("COMMIT")
    except Exception:
        if c.in_transaction:
            c.execute("ROLLBACK")
        raise
    finally:
        c.close()
    reset_url = PORTAL_ORIGIN + "/ticket-portal.html#reset=" + token
    try:
        send_password_reset_email(account["email"], reset_url)
    except Exception as exc:
        logger.warning("Password reset email delivery failed (%s)", type(exc).__name__)
        c = db()
        try:
            c.execute("UPDATE portal_password_reset_tokens SET consumed_at=? WHERE token_hash=? AND consumed_at IS NULL",
                      (stamp(), token_hash))
        finally:
            c.close()

def reset_account_password(token, new_password):
    if not isinstance(token, str) or len(token) < 40 or len(token) > 200:
        raise PortalError(400, "reset_link_invalid", "Parola sıfırlama bağlantısı geçersiz veya süresi dolmuş.")
    if not isinstance(new_password, str) or len(new_password) < 12 or len(new_password) > 200:
        raise PortalError(400, "weak_password", "Yeni parola en az 12 karakter olmalı.")
    token_hash = hash_token(token)
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        row = c.execute(
            "SELECT account_id,expires_at,consumed_at FROM portal_password_reset_tokens WHERE token_hash=?",
            (token_hash,)
        ).fetchone()
        if not row or row["consumed_at"] or parse_stamp(row["expires_at"]) <= now_dt():
            raise PortalError(400, "reset_link_invalid", "Parola sıfırlama bağlantısı geçersiz veya süresi dolmuş.")
        changed = stamp()
        c.execute(
            "UPDATE portal_accounts SET password_hash=?,must_change_password=0,updated_at=? WHERE user_id=?",
            (password_hash(new_password), changed, row["account_id"])
        )
        c.execute(
            "UPDATE portal_password_reset_tokens SET consumed_at=? WHERE account_id=? AND consumed_at IS NULL",
            (changed, row["account_id"])
        )
        # Revoke every existing browser session so the new password is required.
        c.execute("UPDATE portal_sessions SET revoked_at=? WHERE account_id=? AND revoked_at IS NULL",
                  (changed, row["account_id"]))
        c.execute("COMMIT")
    except Exception:
        if c.in_transaction:
            c.execute("ROLLBACK")
        raise
    finally:
        c.close()
    return {"ok": True}

def password_hash(password, salt=None):
    salt = salt or secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, PBKDF2_ITERATIONS)
    salt_text = base64.urlsafe_b64encode(salt).decode().rstrip("=")
    digest_text = base64.urlsafe_b64encode(digest).decode().rstrip("=")
    return "pbkdf2_sha256$" + str(PBKDF2_ITERATIONS) + "$" + salt_text + "$" + digest_text

def verify_password(password, encoded):
    try:
        scheme, iterations, salt_text, digest_text = encoded.split("$", 3)
        if scheme != "pbkdf2_sha256":
            return False
        iterations = int(iterations)
        if iterations < 200_000 or iterations > 1_000_000:
            return False
        salt = base64.urlsafe_b64decode(salt_text + "=" * (-len(salt_text) % 4))
        expected = base64.urlsafe_b64decode(digest_text + "=" * (-len(digest_text) % 4))
        actual = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, iterations)
        return hmac.compare_digest(actual, expected)
    except Exception:
        return False

def client_hash(handler):
    candidate = handler.headers.get("CF-Connecting-IP", "").strip()
    try:
        client = str(ipaddress.ip_address(candidate))
    except ValueError:
        client = str(handler.client_address[0])
    return hash_token(client)

def rate_limit(handler, action, limit=8, window_seconds=600):
    key = client_hash(handler)
    bucket = int(time.time()) // window_seconds
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        c.execute("DELETE FROM portal_rate_limits WHERE window_bucket < ?", (bucket - 3,))
        row = c.execute(
            "SELECT request_count FROM portal_rate_limits WHERE client_hash=? AND action=? AND window_bucket=?",
            (key, action, bucket)
        ).fetchone()
        if row and row[0] >= limit:
            c.execute("ROLLBACK")
            raise PortalError(429, "rate_limited", "Çok fazla deneme yapıldı. Bir süre sonra tekrar deneyin.")
        c.execute(
            "INSERT INTO portal_rate_limits(client_hash,action,window_bucket,request_count) VALUES(?,?,?,1) "
            "ON CONFLICT(client_hash,action,window_bucket) DO UPDATE SET request_count=request_count+1",
            (key, action, bucket)
        )
        c.execute("COMMIT")
    finally:
        c.close()

def cookies(handler):
    parsed = SimpleCookie()
    parsed.load(handler.headers.get("Cookie", ""))
    return {k: v.value for k, v in parsed.items()}

def session_row(handler):
    token = cookies(handler).get(SESSION_COOKIE, "")
    if not token or len(token) > 256:
        return None
    c = db()
    try:
        row = c.execute(
            "SELECT s.session_hash,s.csrf_hash,s.expires_at,u.user_id,u.email,u.display_name,"
            "u.status,u.is_admin,u.must_change_password,u.password_hash "
            "FROM portal_sessions s JOIN portal_accounts u ON u.user_id=s.account_id "
            "WHERE s.session_hash=? AND s.revoked_at IS NULL",
            (hash_token(token),)
        ).fetchone()
        if not row or parse_stamp(row["expires_at"]) <= now_dt() or row["status"] in ("rejected", "disabled"):
            if row:
                c.execute("UPDATE portal_sessions SET revoked_at=? WHERE session_hash=?", (stamp(), row["session_hash"]))
            return None
        return dict(row)
    finally:
        c.close()

def send_json(handler, status, payload, set_cookies=None):
    raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    handler.send_response(status)
    handler.send_header("Content-Type", "application/json; charset=utf-8")
    handler.send_header("Content-Length", str(len(raw)))
    handler.send_header("Cache-Control", "no-store")
    handler.send_header("Pragma", "no-cache")
    handler.send_header("X-Content-Type-Options", "nosniff")
    handler.send_header("Referrer-Policy", "no-referrer")
    handler.send_header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
    for cookie in set_cookies or []:
        handler.send_header("Set-Cookie", cookie)
    handler.end_headers()
    handler.wfile.write(raw)

def session_cookies(session_token=None, csrf_token=None, clear=False):
    if clear:
        return [
            f"{SESSION_COOKIE}=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0",
            f"{CSRF_COOKIE}=; Path=/; Secure; SameSite=Lax; Max-Age=0",
        ]
    items = []
    if session_token:
        items.append(f"{SESSION_COOKIE}={session_token}; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age={SESSION_HOURS * 3600}")
    if csrf_token:
        items.append(f"{CSRF_COOKIE}={csrf_token}; Path=/; Secure; SameSite=Lax; Max-Age={SESSION_HOURS * 3600}")
    return items

def ensure_csrf(handler, row=None):
    token = cookies(handler).get(CSRF_COOKIE, "")
    if token and len(token) <= 256:
        digest = hash_token(token)
        if row is None or hmac.compare_digest(digest, row["csrf_hash"]):
            return token, []
    token = secrets.token_urlsafe(32)
    if row is not None:
        c = db()
        try:
            c.execute("UPDATE portal_sessions SET csrf_hash=? WHERE session_hash=?", (hash_token(token), row["session_hash"]))
        finally:
            c.close()
    return token, session_cookies(csrf_token=token)

def require_origin(handler):
    origin = handler.headers.get("Origin", "")
    if origin and origin.rstrip("/") != PORTAL_ORIGIN:
        raise PortalError(403, "origin_rejected", "Güvenlik nedeniyle bu isteğin kaynağı kabul edilmedi.")
    host = handler.headers.get("Host", "").split(":", 1)[0].lower()
    if host and host != "tickets.dinceryuksek.com":
        raise PortalError(403, "host_rejected", "Portal yalnızca tickets.dinceryuksek.com adresinde kullanılabilir.")

def require_csrf(handler, row=None):
    require_origin(handler)
    cookie_token = cookies(handler).get(CSRF_COOKIE, "")
    header_token = handler.headers.get("X-CSRF-Token", "")
    if not cookie_token or not header_token or not hmac.compare_digest(cookie_token, header_token):
        raise PortalError(403, "csrf_rejected", "Oturum doğrulaması yenilenemedi. Sayfayı yenileyin.")
    if row is not None and not hmac.compare_digest(hash_token(header_token), row["csrf_hash"]):
        raise PortalError(403, "csrf_rejected", "Oturum doğrulaması geçersiz. Sayfayı yenileyin.")

def require_user(handler, approved=False, admin=False):
    row = session_row(handler)
    if not row:
        raise PortalError(401, "login_required", "Devam etmek için giriş yapın.")
    require_csrf(handler, row)
    if row["must_change_password"]:
        raise PortalError(403, "password_change_required", "Devam etmeden önce geçici parolanızı değiştirin.")
    if approved and row["status"] != "approved":
        raise PortalError(403, "account_pending", "Hesabınız henüz yönetici tarafından onaylanmadı.")
    if admin and not row["is_admin"]:
        raise PortalError(403, "admin_required", "Bu işlem yönetici yetkisi gerektirir.")
    return row

def create_session(account_id):
    session_token = secrets.token_urlsafe(40)
    csrf_token = secrets.token_urlsafe(32)
    created = now_dt()
    expires = created + timedelta(hours=SESSION_HOURS)
    c = db()
    try:
        c.execute(
            "INSERT INTO portal_sessions(session_hash,account_id,csrf_hash,created_at,expires_at) VALUES(?,?,?,?,?)",
            (hash_token(session_token), account_id, hash_token(csrf_token), stamp(created), stamp(expires))
        )
        c.execute("UPDATE portal_accounts SET last_login_at=? WHERE user_id=?", (stamp(created), account_id))
    finally:
        c.close()
    return session_token, csrf_token

def account_payload(row):
    return {
        "user_id": row["user_id"], "email": row["email"], "display_name": row["display_name"],
        "status": row["status"], "is_admin": bool(row["is_admin"]),
        "must_change_password": bool(row["must_change_password"]),
    }

def read_json(raw):
    if len(raw) > 32_768:
        raise PortalError(413, "request_too_large", "İstek çok büyük.")
    try:
        value = json.loads(raw.decode("utf-8"))
    except Exception:
        raise PortalError(400, "invalid_json", "Geçerli JSON gerekli.")
    if not isinstance(value, dict):
        raise PortalError(400, "invalid_json", "JSON nesnesi gerekli.")
    return value

def create_account(data):
    email = str(data.get("email", "")).strip().lower()
    display = str(data.get("display_name", "")).strip()
    password = data.get("password")
    if not EMAIL_RE.fullmatch(email) or len(email) > 254:
        raise PortalError(400, "invalid_email", "Geçerli bir e-posta adresi girin.")
    if len(display) < 2 or len(display) > 80:
        raise PortalError(400, "invalid_display_name", "Ad soyad 2-80 karakter olmalı.")
    if not isinstance(password, str) or len(password) < 12 or len(password) > 200:
        raise PortalError(400, "weak_password", "Parola en az 12 karakter olmalı.")
    uid, created = str(uuid.uuid4()), stamp()
    c = db()
    try:
        c.execute(
            "INSERT INTO portal_accounts(user_id,email,display_name,password_hash,status,is_admin,must_change_password,created_at,updated_at) "
            "VALUES(?,?,?,?, 'pending',0,0,?,?)",
            (uid, email, display, password_hash(password), created, created)
        )
    except sqlite3.IntegrityError:
        raise PortalError(409, "account_exists", "Bu e-posta ile daha önce hesap açılmış.")
    finally:
        c.close()
    return uid, email, display

def login_account(data):
    email = str(data.get("email", "")).strip().lower()
    password = data.get("password")
    if not isinstance(password, str) or len(password) > 200:
        raise PortalError(401, "login_failed", "E-posta veya parola hatalı.")
    c = db()
    try:
        row = c.execute("SELECT * FROM portal_accounts WHERE email=?", (email,)).fetchone()
    finally:
        c.close()
    if row is None:
        # Comparable work for unknown email addresses.
        hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), b"tv-ticket-dummy-salt", PBKDF2_ITERATIONS)
        raise PortalError(401, "login_failed", "E-posta veya parola hatalı.")
    if not verify_password(password, row["password_hash"]):
        raise PortalError(401, "login_failed", "E-posta veya parola hatalı.")
    if row["status"] in ("rejected", "disabled"):
        raise PortalError(403, "account_disabled", "Hesap erişimi etkin değil.")
    return dict(row)

def create_device_link(data):
    device_id, label, pem, poll_secret = data.get("device_id", ""), data.get("label", ""), data.get("public_key_pem", ""), data.get("poll_secret", "")
    try:
        if str(uuid.UUID(device_id)) != device_id.lower():
            raise ValueError()
    except Exception:
        raise PortalError(400, "invalid_device_id", "Geçerli cihaz kimliği gerekli.")
    if not isinstance(label, str) or not label or len(label) > 120:
        raise PortalError(400, "invalid_label", "Cihaz adı geçersiz.")
    if not isinstance(pem, str) or len(pem) > 4096:
        raise PortalError(400, "invalid_public_key", "Cihazın açık anahtarı geçersiz.")
    if not isinstance(poll_secret, str) or len(poll_secret) < 40 or len(poll_secret) > 200:
        raise PortalError(400, "invalid_poll_secret", "Cihaz doğrulama anahtarı geçersiz.")
    try:
        key = serialization.load_pem_public_key(pem.encode())
        if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
            raise ValueError()
    except Exception:
        raise PortalError(400, "invalid_public_key", "Açık anahtar ECDSA P-256 olmalı.")
    request_id, browser_token = str(uuid.uuid4()), secrets.token_urlsafe(40)
    created, expires = now_dt(), now_dt() + timedelta(minutes=LINK_MINUTES)
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        existing = c.execute("SELECT revoked_at FROM ticket_devices WHERE device_id=?", (device_id,)).fetchone()
        if existing and not existing["revoked_at"]:
            c.execute("ROLLBACK")
            raise PortalError(409, "device_already_registered", "Bu cihaz zaten bir hesaba bağlı.")
        c.execute("UPDATE portal_device_links SET status='expired' WHERE device_id=? AND status='pending'", (device_id,))
        c.execute(
            "INSERT INTO portal_device_links(request_id,device_id,label,public_key_pem,browser_token_hash,poll_secret_hash,status,created_at,expires_at) "
            "VALUES(?,?,?,?,?,?,'pending',?,?)",
            (request_id, device_id, label, pem, hash_token(browser_token), hash_token(poll_secret), stamp(created), stamp(expires))
        )
        c.execute("COMMIT")
    except Exception:
        if c.in_transaction: c.execute("ROLLBACK")
        raise
    finally:
        c.close()
    approval_url = PORTAL_ORIGIN + "/ticket-portal.html#device=" + request_id + "&grant=" + browser_token
    return {"request_id": request_id, "approval_url": approval_url, "expires_at": stamp(expires)}

def get_link_status(request_id, poll_secret):
    c = db()
    try:
        row = c.execute("SELECT status,expires_at,poll_secret_hash FROM portal_device_links WHERE request_id=?", (request_id,)).fetchone()
        if not row or not hmac.compare_digest(row["poll_secret_hash"], hash_token(poll_secret)):
            raise PortalError(401, "link_secret_invalid", "Cihaz eşleştirme isteği bulunamadı.")
        state = row["status"]
        if state == "pending" and parse_stamp(row["expires_at"]) <= now_dt():
            c.execute("UPDATE portal_device_links SET status='expired' WHERE request_id=?", (request_id,))
            state = "expired"
        return {"status": state, "expires_at": row["expires_at"]}
    finally:
        c.close()

def get_link_details(request_id, grant):
    c = db()
    try:
        row = c.execute(
            "SELECT request_id,device_id,label,status,expires_at,browser_token_hash FROM portal_device_links WHERE request_id=?",
            (request_id,)
        ).fetchone()
        if not row or not hmac.compare_digest(row["browser_token_hash"], hash_token(grant)):
            raise PortalError(404, "link_not_found", "Cihaz isteği bulunamadı veya süresi doldu.")
        if row["status"] == "pending" and parse_stamp(row["expires_at"]) <= now_dt():
            c.execute("UPDATE portal_device_links SET status='expired' WHERE request_id=?", (request_id,))
            raise PortalError(410, "link_expired", "Cihaz eşleştirme bağlantısının süresi dolmuş. Uygulamadan yeniden deneyin.")
        return {k: row[k] for k in ("request_id", "device_id", "label", "status", "expires_at")}
    finally:
        c.close()

def approve_device_link(request_id, grant, account):
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        row = c.execute("SELECT * FROM portal_device_links WHERE request_id=?", (request_id,)).fetchone()
        if not row or not hmac.compare_digest(row["browser_token_hash"], hash_token(grant)):
            raise PortalError(404, "link_not_found", "Cihaz isteği bulunamadı veya süresi doldu.")
        if row["status"] != "pending":
            raise PortalError(409, "link_not_pending", "Bu cihaz isteği artık beklemede değil.")
        if parse_stamp(row["expires_at"]) <= now_dt():
            c.execute("UPDATE portal_device_links SET status='expired' WHERE request_id=?", (request_id,))
            raise PortalError(410, "link_expired", "Cihaz eşleştirme bağlantısının süresi dolmuş.")
        device = c.execute("SELECT revoked_at FROM ticket_devices WHERE device_id=?", (row["device_id"],)).fetchone()
        if device and not device["revoked_at"]:
            raise PortalError(409, "device_already_registered", "Bu cihaz başka bir hesapta kayıtlı.")
        if device:
            # Preserve ticket history and foreign keys when re-approving a revoked device.
            c.execute(
                "UPDATE ticket_devices SET public_key_pem=?,label=?,created_at=?,last_seen_at=NULL,"
                "revoked_at=NULL,permissions_json=?,account_id=? WHERE device_id=? AND revoked_at IS NOT NULL",
                (row["public_key_pem"], row["label"], stamp(), json.dumps(DEVICE_SCOPES),
                 account["user_id"], row["device_id"])
            )
        else:
            c.execute(
                "INSERT INTO ticket_devices(device_id,public_key_pem,label,created_at,permissions_json,account_id) VALUES(?,?,?,?,?,?)",
                (row["device_id"], row["public_key_pem"], row["label"], stamp(),
                 json.dumps(DEVICE_SCOPES), account["user_id"])
            )
        c.execute(
            "UPDATE portal_device_links SET status='approved',account_id=?,approved_at=?,approved_by=?,browser_token_hash='' WHERE request_id=?",
            (account["user_id"], stamp(), account["user_id"], request_id)
        )
        c.execute("COMMIT")
        return {"status": "approved", "device_id": row["device_id"], "label": row["label"]}
    except Exception:
        if c.in_transaction: c.execute("ROLLBACK")
        raise
    finally:
        c.close()

def account_payload(row):
    return {
        "user_id": row["user_id"], "email": row["email"], "display_name": row["display_name"],
        "status": row["status"], "is_admin": bool(row["is_admin"]),
        "must_change_password": bool(row["must_change_password"]),
    }

def handle_get(handler, path):
    route = path.path
    if route == "/v1/portal/session":
        row = session_row(handler)
        csrf, set_cookies = ensure_csrf(handler, row)
        send_json(handler, 200, {"authenticated": bool(row), "account": account_payload(row) if row else None, "csrf_token": csrf}, set_cookies)
        return True
    if route == "/v1/portal/admin/mail-config":
        user = session_row(handler)
        if not user:
            raise PortalError(401, "login_required", "Giriş yapın.")
        require_csrf(handler, user)
        if not user["is_admin"] or user["status"] != "approved" or user["must_change_password"]:
            raise PortalError(403, "admin_required", "Yönetici yetkisi gerekli.")
        send_json(handler, 200, mail_config_status())
        return True
    if route == "/v1/portal/admin/accounts":
        user = session_row(handler)
        if not user: raise PortalError(401, "login_required", "Giriş yapın.")
        require_csrf(handler, user)
        if not user["is_admin"] or user["status"] != "approved" or user["must_change_password"]:
            raise PortalError(403, "admin_required", "Yönetici yetkisi gerekli.")
        c = db()
        try:
            rows = c.execute("SELECT user_id,email,display_name,status,created_at FROM portal_accounts WHERE status='pending' ORDER BY created_at").fetchall()
            send_json(handler, 200, {"items": [dict(x) for x in rows]})
        finally: c.close()
        return True
    if route == "/v1/portal/devices":
        user = session_row(handler)
        if not user: raise PortalError(401, "login_required", "Giriş yapın.")
        require_csrf(handler, user)
        c = db()
        try:
            rows = c.execute("SELECT device_id,label,created_at,last_seen_at FROM ticket_devices WHERE account_id=? AND revoked_at IS NULL ORDER BY created_at DESC", (user["user_id"],)).fetchall()
            send_json(handler, 200, {"items": [dict(x) for x in rows]})
        finally: c.close()
        return True
    match = re.fullmatch(r"/v1/device-links/([0-9a-fA-F-]{36})/status", route)
    if match:
        poll_secret = handler.headers.get("X-Device-Link-Secret", "")
        if not poll_secret: raise PortalError(401, "link_secret_required", "Cihaz eşleştirme anahtarı gerekli.")
        rate_limit(handler, "device-link-poll", limit=120, window_seconds=60)
        send_json(handler, 200, get_link_status(match.group(1), poll_secret))
        return True
    return False

def handle_post(handler, path, raw):
    route = path.path
    if route.startswith("/v1/portal/"): require_origin(handler)
    if route == "/v1/device-links":
        rate_limit(handler, "device-link-create", limit=12)
        data = read_json(raw)
        send_json(handler, 201, create_device_link(data))
        return True
    if route == "/v1/portal/password-reset/request":
        require_csrf(handler)
        rate_limit(handler, "password-reset-request", limit=5, window_seconds=3600)
        data = read_json(raw)
        request_password_reset(data.get("email", ""))
        send_json(handler, 200, {"ok": True, "message": "Adres kayıtlıysa parola sıfırlama bağlantısı e-postaya gönderildi."})
        return True
    if route == "/v1/portal/password-reset/confirm":
        require_csrf(handler)
        rate_limit(handler, "password-reset-confirm", limit=10, window_seconds=3600)
        data = read_json(raw)
        result = reset_account_password(data.get("token"), data.get("new_password"))
        send_json(handler, 200, result)
        return True
    if route == "/v1/portal/admin/mail-config/bootstrap":
        require_csrf(handler)
        rate_limit(handler, "smtp-bootstrap", limit=5, window_seconds=3600)
        data = read_json(raw)
        result = configure_mail_with_bootstrap(data)
        send_json(handler, 200, result)
        return True
    if route == "/v1/portal/admin/mail-config":
        user = require_user(handler, approved=True, admin=True)
        data = read_json(raw)
        result = configure_mail(data)
        send_json(handler, 200, result)
        return True
    if route == "/v1/portal/register":
        require_csrf(handler); rate_limit(handler, "register", limit=6)
        data = read_json(raw)
        uid, email, display = create_account(data)
        session_token, csrf = create_session(uid)
        send_json(handler, 201, {"ok": True, "account": {"user_id": uid, "email": email, "display_name": display, "status": "pending", "is_admin": False, "must_change_password": False}},
                  session_cookies(session_token, csrf))
        return True
    if route == "/v1/portal/login":
        require_csrf(handler); rate_limit(handler, "login", limit=10)
        account = login_account(read_json(raw))
        session_token, csrf = create_session(account["user_id"])
        send_json(handler, 200, {"ok": True, "account": account_payload(account)}, session_cookies(session_token, csrf))
        return True
    if route == "/v1/portal/logout":
        user = session_row(handler)
        if user:
            require_csrf(handler, user)
            c = db()
            try: c.execute("UPDATE portal_sessions SET revoked_at=? WHERE session_hash=?", (stamp(), user["session_hash"]))
            finally: c.close()
        send_json(handler, 200, {"ok": True}, session_cookies(clear=True))
        return True
    if route == "/v1/portal/password":
        user = session_row(handler)
        if not user: raise PortalError(401, "login_required", "Giriş yapın.")
        require_csrf(handler, user)
        data = read_json(raw)
        current, new = data.get("current_password"), data.get("new_password")
        if not isinstance(current, str) or not isinstance(new, str) or len(new) < 12 or len(new) > 200:
            raise PortalError(400, "invalid_password", "Yeni parola en az 12 karakter olmalı.")
        if not verify_password(current, user["password_hash"]):
            raise PortalError(401, "current_password_invalid", "Mevcut parola hatalı.")
        c = db()
        try: c.execute("UPDATE portal_accounts SET password_hash=?,must_change_password=0,updated_at=? WHERE user_id=?",
                       (password_hash(new), stamp(), user["user_id"]))
        finally: c.close()
        send_json(handler, 200, {"ok": True})
        return True
    if route == "/v1/portal/admin/accounts":
        user = require_user(handler, approved=True, admin=True)
        data = read_json(raw)
        uid, action = str(data.get("user_id", "")), data.get("action")
        if action not in ("approve", "reject") or not re.fullmatch(r"[0-9a-fA-F-]{36}", uid):
            raise PortalError(400, "invalid_admin_action", "Geçersiz yönetici işlemi.")
        c = db()
        try:
            c.execute("BEGIN IMMEDIATE")
            row = c.execute("SELECT status FROM portal_accounts WHERE user_id=?", (uid,)).fetchone()
            if not row or row["status"] != "pending": raise PortalError(409, "account_not_pending", "Hesap artık onay beklemiyor.")
            status = "approved" if action == "approve" else "rejected"
            c.execute("UPDATE portal_accounts SET status=?,approved_at=?,approved_by=?,updated_at=? WHERE user_id=?",
                      (status, stamp() if action == "approve" else None, user["user_id"], stamp(), uid))
            c.execute("COMMIT")
        except Exception:
            if c.in_transaction: c.execute("ROLLBACK")
            raise
        finally: c.close()
        send_json(handler, 200, {"ok": True, "status": status})
        return True
    match = re.fullmatch(r"/v1/portal/device-links/([0-9a-fA-F-]{36})/(details|approve|deny)", route)
    if match:
        user = session_row(handler)
        if not user: raise PortalError(401, "login_required", "Cihazı onaylamak için giriş yapın.")
        require_csrf(handler, user)
        request_id, action = match.groups()
        grant = read_json(raw).get("grant_token", "")
        if not isinstance(grant, str) or len(grant) < 40 or len(grant) > 200:
            raise PortalError(400, "grant_invalid", "Cihaz onay bağlantısı geçersiz.")
        if action == "details":
            send_json(handler, 200, get_link_details(request_id, grant)); return True
        if user["status"] != "approved" or user["must_change_password"]:
            raise PortalError(403, "account_pending", "Cihaz bağlamak için onaylı hesap gerekli.")
        if action == "approve":
            send_json(handler, 200, approve_device_link(request_id, grant, user)); return True
        c = db()
        try:
            c.execute("UPDATE portal_device_links SET status='rejected',browser_token_hash='' WHERE request_id=? AND browser_token_hash=? AND status='pending' AND expires_at>?",
                      (request_id, hash_token(grant), stamp()))
        finally: c.close()
        send_json(handler, 200, {"status": "rejected"}); return True
    match = re.fullmatch(r"/v1/portal/devices/([0-9a-fA-F-]{36})/revoke", route)
    if match:
        user = require_user(handler, approved=True)
        c = db()
        try:
            cur = c.execute("UPDATE ticket_devices SET revoked_at=? WHERE device_id=? AND account_id=? AND revoked_at IS NULL",
                            (stamp(), match.group(1), user["user_id"]))
            if not cur.rowcount: raise PortalError(404, "device_not_found", "Cihaz bulunamadı.")
        finally: c.close()
        send_json(handler, 200, {"ok": True}); return True
    return False

def handle_error(handler, error):
    send_json(handler, error.status, {"error": {"code": error.code, "message": error.message}})

def create_admin(email, display_name):
    email = email.strip().lower()
    if not EMAIL_RE.fullmatch(email): raise SystemExit("Geçerli e-posta gerekli.")
    password = secrets.token_urlsafe(28)
    uid, created = str(uuid.uuid4()), stamp()
    c = db()
    try:
        existing = c.execute("SELECT user_id FROM portal_accounts WHERE email=?", (email,)).fetchone()
        if existing: raise SystemExit("Bu hesap zaten var; otomatik olarak yöneticiye yükseltilmedi.")
        c.execute(
            "INSERT INTO portal_accounts(user_id,email,display_name,password_hash,status,is_admin,must_change_password,created_at,updated_at) "
            "VALUES(?,?,?,?, 'approved',1,1,?,?)",
            (uid, email, display_name[:80], password_hash(password), created, created)
        )
    finally: c.close()
    print("ADMIN_EMAIL=" + email)
    print("TEMPORARY_PASSWORD=" + password)
    print("ACTION=Giriş yaptıktan sonra geçici parolayı değiştirin.")

def cli():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("create-admin")
    p.add_argument("--email", required=True)
    p.add_argument("--name", default="Site yöneticisi")
    args = parser.parse_args()
    if args.command == "create-admin": create_admin(args.email, args.name)

if __name__ == "__main__":
    cli()
