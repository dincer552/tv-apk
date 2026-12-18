"""Bounded, streaming analysis of a VM-verified GZIP JSONL daily log archive.

The output is diagnostic evidence for the ticket worker, not executable input.
Never place raw archive contents or arbitrary event detail objects in the result.
"""
import collections
import datetime as dt
import gzip
import hashlib
import json
import re
import zlib
from pathlib import Path

ANALYSIS_VERSION = "1.0"
MAX_COMPRESSED_BYTES = 11 * 1024 * 1024
MAX_UNCOMPRESSED_BYTES = 10 * 1024 * 1024
MAX_LINE_BYTES = 256 * 1024
MAX_EVENTS = 200_000
MAX_SAMPLES = 64
MAX_TIMELINE_BUCKETS = 72
CONTEXT_SECONDS = 30

_DETAIL_ALLOWLIST = {
    "component", "operation", "state", "previousstate", "newstate",
    "connectionstate", "networktype", "httpcode", "durationms",
    "retrycount", "chunkindex", "chunkcount", "bytes", "elapsedms",
    "exceptiontype", "errorcode", "screen", "service", "status",
    "eventsource", "transport", "result"
}
_SIGNAL_WORDS = (
    "wifi", "websocket", "disconnect", "reconnect", "socket", "timeout",
    "retry", "upload", "chunk", "crash", "exception", "fatal", "anr",
    "outofmemory", "oom", "memory", "permission", "tls", "ssl",
    "pairing", "connect", "http", "network", "handshake"
)


class LogAnalysisError(ValueError):
    pass


def _sha256(path: Path):
    digest = hashlib.sha256()
    size = 0
    with path.open("rb") as source:
        while True:
            block = source.read(64 * 1024)
            if not block:
                break
            size += len(block)
            if size > MAX_COMPRESSED_BYTES:
                raise LogAnalysisError("Compressed log archive exceeds the permitted size")
            digest.update(block)
    return digest.hexdigest(), size


def _timestamp_ms(item):
    epoch = item.get("epochMillis")
    if isinstance(epoch, (int, float)):
        return int(epoch)
    value = item.get("timestamp") or item.get("time") or item.get("created_at")
    if isinstance(value, (int, float)):
        value = int(value)
        return value if value > 10_000_000_000 else value * 1000
    if not isinstance(value, str) or not value:
        return None
    try:
        parsed = dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=dt.timezone.utc)
        return int(parsed.timestamp() * 1000)
    except (ValueError, OverflowError, OSError):
        return None


def _iso(ms):
    if ms is None:
        return None
    return dt.datetime.fromtimestamp(ms / 1000, tz=dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _clean_text(value, limit):
    text = str(value or "").replace("\r", " ").replace("\n", " ").strip()
    text = re.sub(r"(?i)(authorization\s*[:=]\s*)(?:bearer\s+)?[^\s,;]+", r"\1<redacted>", text)
    text = re.sub(r"(?i)(bearer\s+)[^\s,;]+", r"\1<redacted>", text)
    text = re.sub(r"(?i)\b(?:gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9_-]{20,})\b", "<redacted-token>", text)
    text = re.sub(r"\beyJ[A-Za-z0-9_-]{12,}\.eyJ[A-Za-z0-9_-]{12,}\.[A-Za-z0-9_-]{12,}\b", "<redacted-jwt>", text)
    text = re.sub(r"(?i)(password|passwd|token|secret|api[_-]?key|pairing[_-]?(?:token|code))\s*[:=]\s*[^\s,;]+", r"\1=<redacted>", text)
    text = re.sub(r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b", "<redacted-email>", text)
    text = re.sub(r"(?<!\d)(?:\+?90[\s().-]?)?(?:0[\s().-]?)?5\d{2}[\s().-]?\d{3}[\s().-]?\d{2}[\s().-]?\d{2}(?!\d)", "<redacted-phone>", text)
    text = re.sub(r"\b(?:\d{1,3}\.){3}\d{1,3}\b", "<redacted-ip>", text)
    text = re.sub(r"(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b", "<redacted-mac>", text)
    return text[:limit]


def _event_fields(item):
    level = str(item.get("level") or item.get("severity") or "INFO").upper()
    if level in {"WARNING"}:
        level = "WARN"
    if level not in {"TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "CRITICAL"}:
        level = "INFO"
    name = _clean_text(item.get("event") or item.get("eventName") or item.get("type") or "unknown", 100)
    message = _clean_text(item.get("message") or item.get("error") or item.get("description") or "", 420)
    details = item.get("details")
    safe_details = {}
    if isinstance(details, dict):
        for key, value in list(details.items())[:30]:
            normalized = re.sub(r"[^a-z0-9]", "", str(key).lower())
            if normalized not in _DETAIL_ALLOWLIST:
                continue
            if isinstance(value, (str, int, float, bool)) or value is None:
                safe_details[_clean_text(key, 40)] = _clean_text(value, 100) if isinstance(value, str) else value
    return level, name, message, safe_details


def _score(level, name, message, near_error):
    text = (name + " " + message).lower()
    score = {
        "FATAL": 120, "CRITICAL": 115, "ERROR": 105,
        "WARN": 70, "INFO": 0, "DEBUG": 0, "TRACE": 0
    }.get(level, 0)
    if any(word in text for word in ("crash", "exception", "fatal", "anr", "outofmemory", "oom")):
        score = max(score, 110)
    elif any(word in text for word in ("disconnect", "timeout", "failed", "failure", "error")):
        score = max(score, 85)
    elif any(word in text for word in _SIGNAL_WORDS):
        score = max(score, 55)
    if near_error:
        score = max(score, 45)
    return score


def analyze_gzip_jsonl(path, expected_sha256, expected_event_count=None):
    """Verify and analyze one archive using bounded line-by-line reads.

    Returns a compact object suitable for a private worker attachment and SQLite
    event metadata. Raises LogAnalysisError when integrity or format checks fail.
    """
    archive = Path(path)
    if archive.is_symlink() or not archive.is_file():
        raise LogAnalysisError("Log archive must be a regular non-symlink file")
    actual_sha, compressed_bytes = _sha256(archive)
    if not re.fullmatch(r"[0-9a-fA-F]{64}", str(expected_sha256 or "")) or actual_sha.lower() != expected_sha256.lower():
        raise LogAnalysisError("Stored archive SHA-256 does not match the verified upload")

    level_counts = collections.Counter()
    event_counts = collections.Counter()
    timeline = {}
    error_times = []
    total_uncompressed = 0
    first_time = None
    last_time = None
    count = 0

    try:
        with gzip.open(archive, "rb") as source:
            while True:
                line = source.readline(MAX_LINE_BYTES + 1)
                if not line:
                    break
                if len(line) > MAX_LINE_BYTES:
                    raise LogAnalysisError("A JSONL event exceeds the 256 KiB line limit")
                total_uncompressed += len(line)
                if total_uncompressed > MAX_UNCOMPRESSED_BYTES:
                    raise LogAnalysisError("Expanded log archive exceeds the 10 MiB limit")
                try:
                    item = json.loads(line.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                    raise LogAnalysisError("Archive contains invalid UTF-8 JSONL") from exc
                if not isinstance(item, dict):
                    raise LogAnalysisError("Each JSONL event must be a JSON object")
                count += 1
                if count > MAX_EVENTS:
                    raise LogAnalysisError("Archive contains more than 200,000 events")

                level, name, message, _ = _event_fields(item)
                level_counts[level] += 1
                event_counts[name] += 1
                stamp = _timestamp_ms(item)
                if stamp is not None:
                    first_time = stamp if first_time is None else min(first_time, stamp)
                    last_time = stamp if last_time is None else max(last_time, stamp)
                    minute = stamp // 60_000
                    bucket = timeline.setdefault(minute, {"events": 0, "errors": 0, "warnings": 0, "names": collections.Counter()})
                    bucket["events"] += 1
                    if level in {"ERROR", "FATAL", "CRITICAL"}:
                        bucket["errors"] += 1
                    elif level == "WARN":
                        bucket["warnings"] += 1
                    bucket["names"][name] += 1
                    if level in {"ERROR", "FATAL", "CRITICAL"} and len(error_times) < 128:
                        error_times.append(stamp)
    except LogAnalysisError:
        raise
    except (OSError, EOFError, gzip.BadGzipFile, zlib.error) as exc:
        raise LogAnalysisError("GZIP archive is corrupt or cannot be decoded") from exc

    if count < 1:
        raise LogAnalysisError("Daily log archive contains no events")
    if expected_event_count is not None and count != int(expected_event_count):
        raise LogAnalysisError("Event count does not match the VM-verified upload metadata")

    samples = []
    try:
        with gzip.open(archive, "rb") as source:
            index = 0
            while True:
                line = source.readline(MAX_LINE_BYTES + 1)
                if not line:
                    break
                index += 1
                item = json.loads(line.decode("utf-8"))
                level, name, message, details = _event_fields(item)
                stamp = _timestamp_ms(item)
                near_error = stamp is not None and any(abs(stamp - error_stamp) <= CONTEXT_SECONDS * 1000 for error_stamp in error_times)
                score = _score(level, name, message, near_error)
                if score < 40:
                    continue
                sample = {
                    "timestamp": _iso(stamp),
                    "level": level,
                    "event": name,
                    "message": message,
                    "details": details
                }
                candidate = (score, index, sample)
                if len(samples) < MAX_SAMPLES:
                    samples.append(candidate)
                else:
                    worst_index = min(range(len(samples)), key=lambda i: (samples[i][0], -samples[i][1]))
                    if (score, -index) > (samples[worst_index][0], -samples[worst_index][1]):
                        samples[worst_index] = candidate
    except LogAnalysisError:
        raise
    except (OSError, EOFError, gzip.BadGzipFile, zlib.error, UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise LogAnalysisError("Archive could not be re-read for bounded event selection") from exc

    samples.sort(key=lambda item: item[1])
    timeline_items = []
    for minute, bucket in timeline.items():
        timeline_items.append({
            "time": _iso(minute * 60_000),
            "events": bucket["events"],
            "errors": bucket["errors"],
            "warnings": bucket["warnings"],
            "top_events": [name for name, _ in bucket["names"].most_common(3)]
        })
    timeline_items.sort(key=lambda item: (-item["errors"], -item["warnings"], item["time"] or ""))
    timeline_items = timeline_items[:MAX_TIMELINE_BUCKETS]
    timeline_items.sort(key=lambda item: item["time"] or "")

    return {
        "analysis_version": ANALYSIS_VERSION,
        "archive_sha256": actual_sha,
        "compressed_bytes": compressed_bytes,
        "uncompressed_bytes": total_uncompressed,
        "event_count": count,
        "time_range_utc": {"start": _iso(first_time), "end": _iso(last_time)},
        "levels": dict(sorted(level_counts.items())),
        "top_events": [{"event": name, "count": amount} for name, amount in event_counts.most_common(20)],
        "timeline": timeline_items,
        "selected_events": [entry[2] for entry in samples],
        "selection": {
            "max_events": MAX_SAMPLES,
            "error_context_seconds": CONTEXT_SECONDS,
            "reason": "errors, warnings, crashes, connection/upload signals, and events near errors"
        }
    }
