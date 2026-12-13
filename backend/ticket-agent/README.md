# TV Ticket Agent backend

## Device pairing

The Android app creates an ECDSA P-256 key in Android Keystore. The private key stays on the phone; the public key is enrolled once and all later API calls are signed. Do not remove this device authentication or make `/v1/devices/enroll` public without approval.

For a new installation, use Azure Portal → VM `hattrick-ai-vm` → Run command → `RunShellScript`, and run:

```bash
sudo -u tv-ticket-agent -- /usr/bin/python3 /opt/tv-ticket-agent/device_admin.py issue-code --label "Redmi Note 12 Pro+ 5G" --expires-minutes 1440
```

The command prints a six-digit PIN and its expiry. Enter the six digits in the Android screen. Each PIN is stored as a SHA-256 hash, expires, and is consumed once. The unauthenticated enrollment endpoint permits at most eight attempts per client IP per ten-minute window. Cloudflare Tunnel supplies `CF-Connecting-IP`; the API stores only a hash of that address in the short-lived rate-limit table.

Cloudflare Access is not currently enabled on this account. Do not replace the PIN with an open self-service enrollment endpoint. An authenticated web pairing portal can be added after account login/access policy is enabled.

## Deploy API changes

The backup-first script below installs only `main.py`, `device_admin.py`, and the additive migration. It restarts only `tv-ticket-agent.service` and checks `/v1/ready`:

```bash
bash /home/azureuser/tv-apk/backend/ticket-agent/deploy.sh
```

Run it from Azure Run Command as root. The worker, Qoder isolation broker, signer, and signing keys are not changed.

## Tests

```bash
cd /home/azureuser/tv-apk/backend/ticket-agent
python3 -m pip install -r requirements.txt
python3 -m unittest -v tests.py
```


## Main-only Qoder publishing

Qoder is given a private, isolated checkout of the current main branch. It must not create/switch branches, commit, push, or open pull requests. The trusted Worker validates the single-main checkout, creates the commit, fetches/rebases against the latest origin/main, and pushes HEAD directly to main using a GitHub App token limited to contents:write.

Only one ticket may be in the validating state at a time. The next queued ticket is not started until the current main-push Android workflow has passed, the central OIDC signer has published tv-remote.apk, and My App Store's live GitHub Release lookup plus SHA-256 have been verified. The Android release workflow is triggered by pushes to main (and deliberate manual dispatch). The Qoder Worker never creates or updates pull requests.
