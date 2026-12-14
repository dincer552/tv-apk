#!/usr/bin/env python3
"""Single shared-password AI gateway with device-bound, short-lived sessions."""
import argparse, base64, getpass, hashlib, hmac, json, os, re, secrets, sqlite3, tempfile, time, uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

DB = Path(os.environ.get("TV_TICKET_DB", "/var/lib/tv-ticket-agent/tickets.sqlite3"))
CONFIG_PATH = Path(os.environ.get("TV_AI_GATEWAY_CONFIG", "/etc/tv-ticket-agent/ai-gateway.json"))
SESSION_HOURS = 12
LOGIN_WINDOW_SECONDS = 900
LOGIN_FAILURE_LIMIT = 10
DEVICE_SCOPES = ["tickets:read", "tickets:create", "tickets:reply", "tickets:cancel"]
SCRYPT_N, SCRYPT_R, SCRYPT_P = 32768, 8, 1

class GatewayError(Exception):
    def __init__(self, status, code, message):
        self.status, self.code, self.message = status, code, message

def now_dt():
    return datetime.now(timezone.utc)

def stamp(value=None):
    return (value or now_dt()).isoformat(timespec="milliseconds").replace("+00:00", "Z")

def db():
    c = sqlite3.connect(DB, timeout=8, isolation_level=None)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA foreign_keys=ON")
    c.execute("PRAGMA busy_timeout=8000")
    return c

def _scrypt_hash(password, salt=None):
    salt = salt or secrets.token_bytes(16)
    digest = hashlib.scrypt(password.encode("utf-8"), salt=salt, n=SCRYPT_N, r=SCRYPT_R,
                            p=SCRYPT_P, dklen=32, maxmem=64 * 1024 * 1024)
    return "$".join(["scrypt", str(SCRYPT_N), str(SCRYPT_R), str(SCRYPT_P),
                     base64.urlsafe_b64encode(salt).decode("ascii").rstrip("="),
                     base64.urlsafe_b64encode(digest).decode("ascii").rstrip("=")])

def _verify_password(password, encoded):
    try:
        algorithm, n, r, p, salt_text, digest_text = encoded.split("$", 5)
        if algorithm != "scrypt":
            return False
        salt = base64.urlsafe_b64decode(salt_text + "=" * (-len(salt_text) % 4))
        expected = base64.urlsafe_b64decode(digest_text + "=" * (-len(digest_text) % 4))
        actual = hashlib.scrypt(password.encode("utf-8"), salt=salt, n=int(n), r=int(r), p=int(p),
                                dklen=len(expected), maxmem=64 * 1024 * 1024)
        return hmac.compare_digest(actual, expected)
    except (ValueError, TypeError, MemoryError):
        return False

def _atomic_write_config(password_hash):
    CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps({"version": 1, "password_hash": password_hash,
                          "updated_at": stamp()}, separators=(",", ":")).encode("utf-8")
    fd, tmp_name = tempfile.mkstemp(prefix=".ai-gateway-", dir=str(CONFIG_PATH.parent))
    try:
        os.fchmod(fd, 0o640)
        with os.fdopen(fd, "wb") as stream:
            stream.write(payload)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(tmp_name, CONFIG_PATH)
        os.chmod(CONFIG_PATH, 0o640)
        if os.geteuid() == 0:
            import grp
            os.chown(CONFIG_PATH, 0, grp.getgrnam("tv-ticket-agent").gr_gid)
    finally:
        try:
            os.unlink(tmp_name)
        except FileNotFoundError:
            pass

def write_password_config(password):
    if not isinstance(password, str) or len(password) < 14 or len(password) > 128:
        raise ValueError("AI erişim parolası 14-128 karakter olmalı.")
    _atomic_write_config(_scrypt_hash(password))
    # Changing the shared secret immediately invalidates every previously issued session.
    try:
        c = db()
        try:
            c.execute("UPDATE ai_gateway_sessions SET revoked_at=? WHERE revoked_at IS NULL", (stamp(),))
        finally:
            c.close()
    except sqlite3.OperationalError:
        # Initial first-time installation can create the config just before migration.
        pass

def password_configured():
    try:
        data = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
        return data.get("version") == 1 and isinstance(data.get("password_hash"), str)
    except (OSError, ValueError, TypeError):
        return False

def configure_password_interactive():
    print("TV Kumanda AI Gateway ilk parola kurulumu")
    print("Parola ekranda gösterilmeyecek; VM'de scrypt hash'i olarak saklanacak.")
    while True:
        first = getpass.getpass("Yeni AI erişim parolası (en az 14 karakter): ")
        if len(first) < 14 or len(first) > 128:
            print("Parola 14-128 karakter arasında olmalı.")
            continue
        second = getpass.getpass("Parolayı tekrar girin: ")
        if not hmac.compare_digest(first, second):
            print("Parolalar eşleşmiyor. Yeniden deneyin.")
            continue
        write_password_config(first)
        print("AI erişim parolası kaydedildi. Açık parola saklanmadı.")
        print("Android uygulamasında aynı parolayla AI'ye bağlanabilirsiniz.")
        return

def _load_password_hash():
    try:
        data = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
        if data.get("version") != 1 or not isinstance(data.get("password_hash"), str):
            raise ValueError("invalid config")
        return data["password_hash"]
    except FileNotFoundError:
        raise GatewayError(503, "gateway_not_configured",
                           "AI erişim parolası VM üzerinde henüz SSH ile kaydedilmedi.") from None
    except (OSError, ValueError, TypeError):
        raise GatewayError(503, "gateway_config_unavailable",
                           "AI erişim yapılandırması okunamadı. VM yöneticisi kontrol etmeli.") from None

def _check_login_rate(client_ip):
    ip_hash = hashlib.sha256(str(client_ip).encode("utf-8")).hexdigest()
    bucket = int(time.time()) // LOGIN_WINDOW_SECONDS
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        c.execute("DELETE FROM ai_gateway_login_attempts WHERE window_start < ?", (bucket - 2,))
        row = c.execute("SELECT failure_count FROM ai_gateway_login_attempts WHERE client_hash=? AND window_start=?",
                        (ip_hash, bucket)).fetchone()
        if row and row["failure_count"] >= LOGIN_FAILURE_LIMIT:
            c.execute("ROLLBACK")
            raise GatewayError(429, "login_rate_limited",
                               "Çok fazla hatalı parola denemesi. 15 dakika sonra tekrar deneyin.")
        c.execute("COMMIT")
    finally:
        c.close()
    return ip_hash, bucket

def _record_login_failure(ip_hash, bucket):
    c = db()
    try:
        c.execute("INSERT INTO ai_gateway_login_attempts(client_hash,window_start,failure_count) VALUES(?,?,1) "
                  "ON CONFLICT(client_hash,window_start) DO UPDATE SET failure_count=failure_count+1",
                  (ip_hash, bucket))
    finally:
        c.close()

def _valid_device(device_id, label, pem):
    try:
        if str(uuid.UUID(device_id)) != device_id.lower():
            raise ValueError()
    except Exception:
        raise GatewayError(400, "invalid_device_id", "Cihaz kimliği geçersiz.") from None
    if not isinstance(label, str) or not label.strip() or len(label) > 120:
        raise GatewayError(400, "invalid_device_label", "Cihaz adı geçersiz.")
    if not isinstance(pem, str) or len(pem) > 4096:
        raise GatewayError(400, "invalid_device_key", "Cihaz güvenlik anahtarı eksik.")
    try:
        public_key = serialization.load_pem_public_key(pem.encode("utf-8"))
        if not isinstance(public_key, ec.EllipticCurvePublicKey) or not isinstance(public_key.curve, ec.SECP256R1):
            raise ValueError()
    except Exception:
        raise GatewayError(400, "invalid_device_key", "Cihaz anahtarı ECDSA P-256 olmalı.") from None

def authenticate(data, client_ip):
    password = data.get("password")
    device_id, label, public_key_pem = data.get("device_id"), data.get("label"), data.get("public_key_pem")
    if not isinstance(password, str) or not password or len(password) > 128:
        raise GatewayError(401, "ai_login_failed", "AI erişim parolası hatalı.")
    _valid_device(device_id, label, public_key_pem)
    ip_hash, bucket = _check_login_rate(client_ip)
    if not _verify_password(password, _load_password_hash()):
        _record_login_failure(ip_hash, bucket)
        raise GatewayError(401, "ai_login_failed", "AI erişim parolası hatalı.")

    session_token = secrets.token_urlsafe(40)
    token_hash = hashlib.sha256(session_token.encode("utf-8")).hexdigest()
    created, expires = now_dt(), now_dt() + timedelta(hours=SESSION_HOURS)
    c = db()
    try:
        c.execute("BEGIN IMMEDIATE")
        existing = c.execute("SELECT device_id FROM ticket_devices WHERE device_id=?", (device_id,)).fetchone()
        permissions = json.dumps(DEVICE_SCOPES, separators=(",", ":"))
        if existing:
            c.execute("UPDATE ticket_devices SET public_key_pem=?,label=?,created_at=?,last_seen_at=?,"
                      "revoked_at=NULL,permissions_json=?,account_id=NULL WHERE device_id=?",
                      (public_key_pem, label.strip(), stamp(created), stamp(created), permissions, device_id))
        else:
            c.execute("INSERT INTO ticket_devices(device_id,public_key_pem,label,created_at,last_seen_at,permissions_json,account_id) "
                      "VALUES(?,?,?,?,?,?,NULL)",
                      (device_id, public_key_pem, label.strip(), stamp(created), stamp(created), permissions))
        c.execute("UPDATE ai_gateway_sessions SET revoked_at=? WHERE device_id=? AND revoked_at IS NULL",
                  (stamp(created), device_id))
        c.execute("INSERT INTO ai_gateway_sessions(session_id,device_id,token_hash,created_at,expires_at,last_seen_at,revoked_at) "
                  "VALUES(?,?,?,?,?,?,NULL)",
                  (str(uuid.uuid4()), device_id, token_hash, stamp(created), stamp(expires), stamp(created)))
        c.execute("DELETE FROM ai_gateway_login_attempts WHERE client_hash=? AND window_start=?", (ip_hash, bucket))
        c.execute("COMMIT")
    except Exception:
        if c.in_transaction:
            c.execute("ROLLBACK")
        raise
    finally:
        c.close()
    return {"ok": True, "access_token": session_token, "token_type": "Bearer",
            "expires_at": stamp(expires), "expires_in": SESSION_HOURS * 3600, "device_id": device_id}

def validate_session(access_token, device_id):
    if not isinstance(access_token, str) or not re.fullmatch(r"[A-Za-z0-9_-]{40,100}", access_token):
        return False
    token_hash = hashlib.sha256(access_token.encode("utf-8")).hexdigest()
    c = db()
    try:
        row = c.execute("SELECT session_id FROM ai_gateway_sessions WHERE token_hash=? AND device_id=? "
                        "AND revoked_at IS NULL AND expires_at>?", (token_hash, device_id, stamp())).fetchone()
        if not row:
            return False
        c.execute("UPDATE ai_gateway_sessions SET last_seen_at=? WHERE session_id=?", (stamp(), row["session_id"]))
        return True
    finally:
        c.close()

def revoke_session(access_token, device_id):
    if not isinstance(access_token, str):
        return False
    token_hash = hashlib.sha256(access_token.encode("utf-8")).hexdigest()
    c = db()
    try:
        cur = c.execute("UPDATE ai_gateway_sessions SET revoked_at=? WHERE token_hash=? AND device_id=? AND revoked_at IS NULL",
                        (stamp(), token_hash, device_id))
        return cur.rowcount == 1
    finally:
        c.close()

def cli():
    parser = argparse.ArgumentParser(description="TV Kumanda AI Gateway administration")
    parser.add_argument("command", choices=["set-password", "status"])
    args = parser.parse_args()
    if args.command == "set-password":
        configure_password_interactive()
    else:
        print("AI_GATEWAY_PASSWORD_CONFIGURED=" + ("yes" if password_configured() else "no"))

if __name__ == "__main__":
    cli()
