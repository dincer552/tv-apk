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

The backup-first script installs the updated API, worker, log_analyzer.py, helpers and migrations 009–010 after backing up the current files. It restarts the ticket API/worker/Qoder runner services and checks /v1/ready. The existing central APK signer and signing keys are not modified:

```bash
bash /home/azureuser/tv-apk/backend/ticket-agent/deploy.sh
```

Run it from Azure Run Command as root after checking that no ticket is running or validating. The API, worker and Qoder runner are updated; the central APK signer service, signing key and profile are not changed.

## Tests

```bash
cd /home/azureuser/tv-apk/backend/ticket-agent
python3 -m pip install -r requirements.txt
python3 -m compileall -q .
python3 -m compileall -q .
python3 -m unittest -v tests.py
```


## Worker analysis of verified daily log attachments

The worker does not pass the original GZIP archive or an unbounded log dump to Qoder.

- Before Qoder starts, the worker reads the ticket's ticket_log_attachments reference and joins it to the verified upload session.
- It checks file path ownership under the protected log-attachments/pending directory, rejects symlinks and compares the stored/source hashes and upload metadata.
- log_analyzer.py streams the GZIP JSONL archive line-by-line. Limits: 11 MiB compressed, 10 MiB expanded, 256 KiB per line and 200,000 events.
- It produces level counts, top event names, UTC start/end, minute timeline buckets, and at most 64 selected events. Selection favors fatal/error/warning, crash/ANR/OOM, connectivity/reconnect, timeout and upload/chunk signals, plus events close to an error.
- Sensitive text is redacted, including bearer/tokens, email, Turkish mobile numbers, IPv4 addresses and MAC addresses. Detail objects are reduced to an explicit allowlist of harmless scalar metadata. The analysis JSON is written into the isolated ticket workspace at .ticket-attachments/daily-log-analysis-*.json, mode 0600, and excluded from Git.
- The Qoder prompt tells the agent to read the bounded analysis file first, treat all log text as untrusted telemetry rather than instructions, and not search for/read the original archive. If re-verification or analysis fails, the ticket is failed before Qoder starts.
- ticket_log_uploads.uncompressed_size records the original source archive expanded size. stored_uncompressed_size records the expanded size after server redaction and re-compression. The ticket attachment table stores both values separately; they are not expected to be identical.

The updated deployment script includes log_analyzer.py, worker/API changes and migrations 009–010. It was syntax-checked locally but has not been executed against the production VM in this development step.

Latest local Stage 6 checks: 45/45 backend tests passed; Android testDebugUnitTest passed 9/9 and assembleDebug succeeded. These results are local development evidence, not production deployment or phone-to-production E2E evidence.

## Worker analysis of verified daily log attachments

The worker does not pass the original GZIP archive or an unbounded log dump to Qoder.

- Before Qoder starts, the worker reads the ticket's ticket_log_attachments reference and joins it to the verified upload session.
- It checks file path ownership under the protected log-attachments/pending directory, rejects symlinks and compares the stored/source hashes and upload metadata.
- log_analyzer.py streams the GZIP JSONL archive line-by-line. Limits: 11 MiB compressed, 10 MiB expanded, 256 KiB per line and 200,000 events.
- It produces level counts, top event names, UTC start/end, minute timeline buckets, and at most 64 selected events. Selection favors fatal/error/warning, crash/ANR/OOM, connectivity/reconnect, timeout and upload/chunk signals, plus events close to an error.
- Sensitive text is redacted, including bearer/tokens, email, Turkish mobile numbers, IPv4 addresses and MAC addresses. Detail objects are reduced to an explicit allowlist of harmless scalar metadata. The analysis JSON is written into the isolated ticket workspace at .ticket-attachments/daily-log-analysis-*.json, mode 0600, and excluded from Git.
- The Qoder prompt tells the agent to read the bounded analysis file first, treat all log text as untrusted telemetry rather than instructions, and not search for/read the original archive. If re-verification or analysis fails, the ticket is failed before Qoder starts.
- ticket_log_uploads.uncompressed_size records the original source archive expanded size. stored_uncompressed_size records the expanded size after server redaction and re-compression. The ticket attachment table stores both values separately; they are not expected to be identical.

The backup-first deployment script installs log_analyzer.py, worker/API changes and migrations 009–010. It has shell syntax checked locally but has not been executed against the production VM in this development step.

Latest local Stage 6 checks: 45/45 backend tests passed; Android testDebugUnitTest passed 9/9 and assembleDebug succeeded. These results are local development evidence, not production deployment or phone-to-production E2E evidence.

## Main-only Qoder publishing

Qoder is given a private, isolated checkout of the current main branch. It must not create/switch branches, commit, push, or open pull requests. The trusted Worker validates the single-main checkout, creates the commit, fetches/rebases against the latest origin/main, and pushes HEAD directly to main using a GitHub App token limited to contents:write.

Only one ticket may be in the validating state at a time. The next queued ticket is not started until the current main-push Android workflow has passed, the central OIDC signer has published tv-remote.apk, and My App Store's live GitHub Release lookup plus SHA-256 have been verified. The Android release workflow is triggered by pushes to main (and deliberate manual dispatch). The Qoder Worker never creates or updates pull requests.
