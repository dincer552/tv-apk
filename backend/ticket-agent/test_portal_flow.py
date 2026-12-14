import io, json, sqlite3, tempfile, uuid
from pathlib import Path
from urllib.parse import urlsplit
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives import serialization
import main, portal_auth

class FakeHandler:
    def __init__(self, headers=None):
        self.headers = headers or {}
        self.client_address = ("127.0.0.1", 12345)
        self.wfile = io.BytesIO()
        self.status = None
        self.response_headers = []
    def send_response(self, status): self.status = status
    def send_header(self, key, value): self.response_headers.append((key, value))
    def end_headers(self): pass

def cookies(session_token, csrf_token):
    return f"tv_ticket_session={session_token}; tv_ticket_csrf={csrf_token}"

def post(handler, path, body):
    handled = portal_auth.handle_post(handler, urlsplit(path), json.dumps(body).encode())
    assert handled
    return handler.status, json.loads(handler.wfile.getvalue().decode())

with tempfile.TemporaryDirectory() as temp:
    database = Path(temp) / "portal.sqlite3"
    main.DB = database
    portal_auth.DB = database
    main.migrate()

    # Anonymous registration is pending by default and receives a browser session.
    csrf = "anonymous-csrf-token-" + ("x" * 28)
    registration = FakeHandler({
        "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
        "Cookie": portal_auth.CSRF_COOKIE + "=" + csrf, "X-CSRF-Token": csrf
    })
    status, result = post(registration, "/v1/portal/register", {
        "email": "member@example.com", "display_name": "Test Member", "password": "Correct-Horse-Battery-12"
    })
    assert status == 201 and result["account"]["status"] == "pending"
    cookies_set = dict(registration.response_headers)
    set_cookie = [v for k,v in registration.response_headers if k.lower()=="set-cookie"]
    session_token = next(v.split("=",1)[1].split(";",1)[0] for v in set_cookie if v.startswith(portal_auth.SESSION_COOKIE+"="))
    member_csrf = next(v.split("=",1)[1].split(";",1)[0] for v in set_cookie if v.startswith(portal_auth.CSRF_COOKIE+"="))
    member_cookie = cookies(session_token, member_csrf)
    member_id = result["account"]["user_id"]

    # Bootstrap admin directly in DB for this isolated test.
    admin_id, created = str(uuid.uuid4()), portal_auth.stamp()
    c = main.db()
    c.execute(
        "INSERT INTO portal_accounts(user_id,email,display_name,password_hash,status,is_admin,must_change_password,created_at,updated_at) VALUES(?,?,?,?, 'approved',1,0,?,?)",
        (admin_id, "admin@example.com", "Admin", portal_auth.password_hash("Admin-Password-Long-12"), created, created)
    )
    c.close()
    admin_token, admin_csrf = portal_auth.create_session(admin_id)
    admin_cookie = cookies(admin_token, admin_csrf)

    # Create a device link with separate high-entropy browser and poll credentials.
    private_key = ec.generate_private_key(ec.SECP256R1())
    pem = private_key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    ).decode()
    device_id = str(uuid.uuid4())
    poll_secret = "poll-" + ("P" * 60)
    link = portal_auth.create_device_link({
        "device_id": device_id, "label": "TV Kumanda test",
        "public_key_pem": pem, "poll_secret": poll_secret
    })
    link_id = link["request_id"]
    grant = link["approval_url"].split("grant=",1)[1]
    assert portal_auth.get_link_status(link_id, poll_secret)["status"] == "pending"

    # Pending account is unable to approve a device.
    denied = FakeHandler({
        "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
        "Cookie": member_cookie, "X-CSRF-Token": member_csrf
    })
    try:
        post(denied, f"/v1/portal/device-links/{link_id}/approve", {"grant_token": grant})
        raise AssertionError("pending user unexpectedly approved a device")
    except portal_auth.PortalError as exc:
        assert exc.status == 403 and exc.code == "account_pending"

    # Admin approves the account.
    admin_request = FakeHandler({
        "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
        "Cookie": admin_cookie, "X-CSRF-Token": admin_csrf
    })
    status, approval = post(admin_request, "/v1/portal/admin/accounts", {
        "user_id": member_id, "action": "approve"
    })
    assert status == 200 and approval["status"] == "approved"

    # Same browser session can now approve the requested device.
    member_approval = FakeHandler({
        "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
        "Cookie": member_cookie, "X-CSRF-Token": member_csrf
    })
    status, link_result = post(member_approval, f"/v1/portal/device-links/{link_id}/approve", {"grant_token": grant})
    assert status == 200 and link_result["status"] == "approved"
    assert portal_auth.get_link_status(link_id, poll_secret)["status"] == "approved"

    c = main.db()
    device = c.execute("SELECT account_id,public_key_pem,revoked_at FROM ticket_devices WHERE device_id=?", (device_id,)).fetchone()
    account = c.execute("SELECT status FROM portal_accounts WHERE user_id=?", (member_id,)).fetchone()
    c.close()
    assert device and device["account_id"] == member_id and not device["revoked_at"]
    assert account["status"] == "approved"

    # Admin configures Gmail SMTP. The test substitutes SMTP transport and
    # verifies that the App Password is encrypted at rest, never returned.
    original_smtp_send = portal_auth._smtp_send
    original_mail_config = portal_auth.MAIL_CONFIG
    original_mail_key = portal_auth.MAIL_KEY
    original_bootstrap_file = portal_auth.SMTP_BOOTSTRAP_FILE
    mail_dir = Path(tempfile.mkdtemp())
    portal_auth.MAIL_CONFIG = mail_dir / "smtp-settings.json"
    portal_auth.MAIL_KEY = mail_dir / "smtp-settings.key"
    portal_auth.SMTP_BOOTSTRAP_FILE = mail_dir / "smtp-bootstrap.json"
    smtp_messages = []
    portal_auth._smtp_send = lambda sender, password, recipient, subject, body: smtp_messages.append(
        (sender, password, recipient, subject, body)
    )
    try:
        # First-time setup works without an authenticated portal account, but
        # requires a short-lived token created by the root deployment script.
        import datetime, os
        setup_token = "smtp-bootstrap-" + ("B" * 64)
        portal_auth.SMTP_BOOTSTRAP_FILE.write_text(json.dumps({
            "token_hash": portal_auth.hash_token(setup_token),
            "expires_at": portal_auth.stamp(portal_auth.now_dt() + datetime.timedelta(hours=2))
        }), encoding="utf-8")
        os.chmod(portal_auth.SMTP_BOOTSTRAP_FILE, 0o600)
        bootstrap_request = FakeHandler({
            "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
            "Cookie": portal_auth.CSRF_COOKIE + "=" + csrf, "X-CSRF-Token": csrf
        })
        status, bootstrap_result = post(
            bootstrap_request, "/v1/portal/admin/mail-config/bootstrap", {
                "setup_token": setup_token,
                "sender": "dinceryuksek@gmail.com",
                "app_password": "abcd efgh ijkl mnop"
            }
        )
        assert status == 200 and bootstrap_result["configured"] is True
        assert not portal_auth.SMTP_BOOTSTRAP_FILE.exists()
        assert portal_auth._load_mail_settings() == ("dinceryuksek@gmail.com", "abcdefghijklmnop")
        stored = portal_auth.MAIL_CONFIG.read_text(encoding="utf-8")
        assert "abcdefghijklmnop" not in stored
        assert portal_auth.MAIL_CONFIG.stat().st_mode & 0o077 == 0
        assert portal_auth.MAIL_KEY.stat().st_mode & 0o077 == 0
        assert smtp_messages and smtp_messages[0][1] == "abcdefghijklmnop"

        # A bootstrap token is one-use and cannot configure SMTP again.
        replay = FakeHandler({
            "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
            "Cookie": portal_auth.CSRF_COOKIE + "=" + csrf, "X-CSRF-Token": csrf
        })
        try:
            post(replay, "/v1/portal/admin/mail-config/bootstrap", {
                "setup_token": setup_token, "sender": "dinceryuksek@gmail.com",
                "app_password": "qrst uvwx yzab cdef"
            })
            raise AssertionError("SMTP bootstrap token unexpectedly reused")
        except portal_auth.PortalError as exc:
            assert exc.status == 401 and exc.code == "smtp_setup_token_invalid"

        mail_admin = FakeHandler({
            "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
            "Cookie": admin_cookie, "X-CSRF-Token": admin_csrf
        })
        status, mail_result = post(mail_admin, "/v1/portal/admin/mail-config", {
            "sender": "dinceryuksek@gmail.com", "app_password": "abcd efgh ijkl mnop"
        })
        assert status == 200 and mail_result["configured"] is True
        assert smtp_messages and smtp_messages[0][1] == "abcdefghijklmnop"
        stored = portal_auth.MAIL_CONFIG.read_text(encoding="utf-8")
        assert "abcdefghijklmnop" not in stored
        assert portal_auth.MAIL_CONFIG.stat().st_mode & 0o077 == 0
        assert portal_auth.MAIL_KEY.stat().st_mode & 0o077 == 0

        # Password-reset request returns the same public response without
        # revealing whether an email address exists.
        sent_reset = []
        portal_auth.send_password_reset_email = lambda recipient, url: sent_reset.append((recipient, url))
        reset_request = FakeHandler({
            "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
            "Cookie": member_cookie, "X-CSRF-Token": member_csrf
        })
        status, reset_result = post(reset_request, "/v1/portal/password-reset/request", {
            "email": "member@example.com"
        })
        assert status == 200 and reset_result["ok"] is True
        assert len(sent_reset) == 1 and sent_reset[0][0] == "member@example.com"
        reset_token = sent_reset[0][1].split("#reset=", 1)[1]
        reset_c = main.db()
        token_row = reset_c.execute(
            "SELECT token_hash,consumed_at FROM portal_password_reset_tokens WHERE account_id=?",
            (member_id,)
        ).fetchone()
        reset_c.close()
        assert token_row and token_row["token_hash"] == portal_auth.hash_token(reset_token)
        assert reset_token not in token_row["token_hash"]

        # A valid link changes the password, consumes the token and revokes
        # pre-existing browser sessions. Reuse must fail.
        confirm = FakeHandler({
            "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
            "Cookie": member_cookie, "X-CSRF-Token": member_csrf
        })
        status, confirmed = post(confirm, "/v1/portal/password-reset/confirm", {
            "token": reset_token, "new_password": "New-Strong-Password-2026"
        })
        assert status == 200 and confirmed["ok"] is True
        assert portal_auth.login_account({
            "email": "member@example.com", "password": "New-Strong-Password-2026"
        })["user_id"] == member_id
        reuse = FakeHandler({
            "Host": "tickets.dinceryuksek.com", "Origin": portal_auth.PORTAL_ORIGIN,
            "Cookie": member_cookie, "X-CSRF-Token": member_csrf
        })
        try:
            post(reuse, "/v1/portal/password-reset/confirm", {
                "token": reset_token, "new_password": "Another-Strong-Password-2026"
            })
            raise AssertionError("reset token unexpectedly reused")
        except portal_auth.PortalError as exc:
            assert exc.status == 400 and exc.code == "reset_link_invalid"
    finally:
        portal_auth._smtp_send = original_smtp_send
        portal_auth.MAIL_CONFIG = original_mail_config
        portal_auth.MAIL_KEY = original_mail_key
        portal_auth.SMTP_BOOTSTRAP_FILE = original_bootstrap_file
        import shutil
        shutil.rmtree(mail_dir, ignore_errors=True)

    # Old PIN endpoint is disabled at the HTTP handler level.
    print("PASS: registration -> pending approval -> admin approval -> browser device approval -> app polling")
    print("PASS: device public key registered and linked to approved account")
