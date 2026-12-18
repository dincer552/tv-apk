import base64, gzip, hashlib, ipaddress, io, json, logging, os, re, sqlite3, time, uuid, shutil, threading
from datetime import datetime, timezone, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
import ai_gateway

ROOT=Path(__file__).resolve().parent
DB=Path(os.environ.get("TV_TICKET_DB","/var/lib/tv-ticket-agent/tickets.sqlite3"))
HOST=os.environ.get("TV_TICKET_HOST","127.0.0.1")
PORT=int(os.environ.get("TV_TICKET_PORT","8790"))
MAX_BODY=1_048_576
MAX_LOG=430_000
MAX_TICKET_BODY=10*1024*1024
MAX_IMAGE_BYTES=2*1024*1024
MAX_IMAGES=4
LOG_UPLOAD_ROOT=Path(os.environ.get("TV_TICKET_LOG_UPLOAD_ROOT","/var/lib/tv-ticket-agent/log-attachments"))
LOG_UPLOAD_CHUNK=256*1024
LOG_UPLOAD_MAX_COMPRESSED=11*1024*1024
LOG_UPLOAD_MAX_UNCOMPRESSED=10*1024*1024
LOG_UPLOAD_MAX_CHUNKS=64
LOG_UPLOAD_MAX_LINE=256*1024
IMAGE_CONTENT_TYPES=("image/jpeg","image/png","image/webp","image/gif","image/bmp")
ACTIVE={"queued","running","needs_user","validating"}
HISTORY={"resolved","unanswered","failed","cancelled"}
ALL=ACTIVE|HISTORY
logging.basicConfig(level=logging.INFO,format="%(asctime)s %(levelname)s %(message)s")
logger=logging.getLogger("ticket-agent")

class ApiError(Exception):
 def __init__(self,status,code,message): self.status,self.code,self.message=status,code,message

def now():
 return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00","Z")

def redact(x):
 if isinstance(x,dict):
  return {str(k)[:100]:("<redacted>" if re.search(r"(?i)(token|password|secret|api[_-]?key|authorization|cookie|pairing|email|e-?mail|phone|mobile|msisdn|ip_address|ipaddress|mac_address|macaddress)",str(k)) else redact(v)) for k,v in list(x.items())[:200]}
 if isinstance(x,list): return [redact(v) for v in x[:1000]]
 if isinstance(x,str):
  s=x[:MAX_LOG]
  s=re.sub(r"(?i)(authorization\s*[:=]\s*)(?:bearer\s+)?[^\s,;]+",lambda m:m.group(1)+"<redacted>",s); s=re.sub(r"(?i)(bearer\s+)[^\s,;]+",lambda m:m.group(1)+"<redacted>",s); s=re.sub(r"(?i)(token|password|passwd|api[_-]?key|secret|pairing[_-]?(?:token|code))(\s*[=:]\s*)[^\s,;}]+",lambda m:m.group(1)+m.group(2)+"<redacted>",s); s=re.sub(r"(?i)([?&](?:token|api_key|key|pairing_code)=)[^&#\s]+",lambda m:m.group(1)+"<redacted>",s)
  s=re.sub(r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b","<redacted-email>",s)
  s=re.sub(r"(?<!\d)(?:\+?90[\s().-]?)?(?:0[\s().-]?)?5\d{2}[\s().-]?\d{3}[\s().-]?\d{2}[\s().-]?\d{2}(?!\d)","<redacted-phone>",s)
  s=re.sub(r"\b(?:\d{1,3}\.){3}\d{1,3}\b","<redacted-ip>",s)
  s=re.sub(r"(?i)\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b","<redacted-mac>",s)
  return s
 if x is None or isinstance(x,(int,float,bool)): return x
 return str(x)[:MAX_LOG]

def db():
 DB.parent.mkdir(parents=True,exist_ok=True)
 c=sqlite3.connect(DB,timeout=8,isolation_level=None)
 c.row_factory=sqlite3.Row
 c.execute("PRAGMA foreign_keys=ON"); c.execute("PRAGMA busy_timeout=8000"); c.execute("PRAGMA synchronous=NORMAL"); c.execute("PRAGMA wal_autocheckpoint=1000")
 return c

def migrate():
 os.umask(0o077); DB.parent.mkdir(parents=True,exist_ok=True)
 c=sqlite3.connect(DB,timeout=8,isolation_level=None)
 try:
  c.execute("PRAGMA journal_mode=WAL"); c.execute("PRAGMA synchronous=NORMAL"); c.execute("PRAGMA foreign_keys=ON"); c.execute("PRAGMA wal_autocheckpoint=1000")
  c.execute("CREATE TABLE IF NOT EXISTS schema_migrations(version INTEGER PRIMARY KEY,applied_at TEXT NOT NULL)")
  versions={r[0] for r in c.execute("SELECT version FROM schema_migrations")}
  for p in sorted((ROOT/"migrations").glob("[0-9]*.sql")):
   v=int(p.name.split("_",1)[0])
   if v in versions: continue
   c.execute("BEGIN IMMEDIATE")
   try:
    for stmt in p.read_text(encoding="utf-8-sig").split(";"):
     if stmt.strip(): c.execute(stmt)
    c.execute("INSERT INTO schema_migrations VALUES(?,?)",(v,now())); c.execute("COMMIT")
   except Exception: c.execute("ROLLBACK"); raise
  os.chmod(DB,0o600)
  for suffix in ("-wal","-shm"):
   f=Path(str(DB)+suffix)
   if f.exists(): os.chmod(f,0o600)
 finally: c.close()

def worker_alive():
 try:
  heartbeat=Path("/var/lib/tv-ticket-agent/worker.heartbeat")
  return heartbeat.exists() and time.time()-heartbeat.stat().st_mtime<90
 except OSError: return False

def ready():
 c=db()
 try: return c.execute("SELECT count(*) FROM schema_migrations").fetchone()[0]>=1
 finally: c.close()

def limit_enrollment_attempt(h):
 # Cloudflare Tunnel terminates requests locally and supplies the visitor IP.
 candidate=h.headers.get("CF-Connecting-IP", "").strip()
 try:
  client_ip=str(ipaddress.ip_address(candidate))
 except ValueError:
  client_ip=str(h.client_address[0])
 client_hash=hashlib.sha256(client_ip.encode("utf-8")).hexdigest()
 bucket=int(time.time())//600
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  c.execute("DELETE FROM ticket_enrollment_rate WHERE window_start<?",(bucket-2,))
  row=c.execute("SELECT attempt_count FROM ticket_enrollment_rate WHERE client_hash=? AND window_start=?",(client_hash,bucket)).fetchone()
  if row and row[0]>=8:
   c.execute("ROLLBACK")
   raise ApiError(429,"enrollment_rate_limited","Çok fazla deneme yapıldı. 10 dakika sonra tekrar deneyin.")
  c.execute("INSERT INTO ticket_enrollment_rate(client_hash,window_start,attempt_count) VALUES(?,?,1) ON CONFLICT(client_hash,window_start) DO UPDATE SET attempt_count=attempt_count+1",(client_hash,bucket))
  c.execute("COMMIT")
 finally:
  c.close()

def add_event(c,ticket,kind,msg,attempt=None,level="info",payload=None):
 c.execute("INSERT INTO ticket_events(event_id,ticket_id,attempt_id,type,level,message,payload_redacted,created_at) VALUES(?,?,?,?,?,?,?,?)",
  (str(uuid.uuid4()),ticket,attempt,kind,level,redact(msg),json.dumps(redact(payload or {}),ensure_ascii=False),now()))

WORKFLOW_STAGES = (
 {"key":"code","label":"Kod güncellendi","pending":"GitHub main commit kanıtı bekleniyor."},
 {"key":"build","label":"Build tamamlandı","pending":"GitHub Actions build kanıtı bekleniyor."},
 {"key":"signed","label":"İmzalandı","pending":"Merkezi imza ve apksigner doğrulaması bekleniyor."},
 {"key":"published","label":"Yayınlandı","pending":"GitHub Release ve APK asset doğrulaması bekleniyor."},
)

def workflow_snapshot(c,ticket_id,attempt_id):
 latest={}
 if attempt_id:
  rows=c.execute(
   "SELECT payload_redacted,message,created_at FROM ticket_events "
   "WHERE ticket_id=? AND attempt_id=? AND type='workflow_stage' ORDER BY rowid",
   (ticket_id,attempt_id)
  ).fetchall()
  for row in rows:
   try:
    payload=json.loads(row["payload_redacted"] or "{}")
    key=str(payload.get("stage") or "")
    if key in {x["key"] for x in WORKFLOW_STAGES}:
     latest[key]=(payload,row["message"],row["created_at"])
   except (ValueError,TypeError):
    continue
 result=[]
 for spec in WORKFLOW_STAGES:
  item={"key":spec["key"],"label":spec["label"],"status":"pending",
        "message":spec["pending"],"updated_at":None,"evidence":{}}
  saved=latest.get(spec["key"])
  if saved:
   payload,message,created=saved
   status=str(payload.get("status") or "pending")
   if status not in {"pending","running","verified","failed","blocked"}:
    status="pending"
   item.update({"status":status,"message":message or payload.get("message") or spec["pending"],
                "updated_at":created,"evidence":payload.get("evidence") or {}})
  result.append(item)
 return result

WORKFLOW_STAGES = (
 {"key":"code","label":"Kod güncellendi","pending":"GitHub main commit kanıtı bekleniyor."},
 {"key":"build","label":"Build tamamlandı","pending":"GitHub Actions build kanıtı bekleniyor."},
 {"key":"signed","label":"İmzalandı","pending":"Merkezi imza ve apksigner doğrulaması bekleniyor."},
 {"key":"published","label":"Yayınlandı","pending":"GitHub Release ve APK asset doğrulaması bekleniyor."},
)

def workflow_snapshot(c,ticket_id,attempt_id):
 latest={}
 if attempt_id:
  rows=c.execute(
   "SELECT payload_redacted,message,created_at FROM ticket_events "
   "WHERE ticket_id=? AND attempt_id=? AND type='workflow_stage' ORDER BY rowid",
   (ticket_id,attempt_id)
  ).fetchall()
  for row in rows:
   try:
    payload=json.loads(row["payload_redacted"] or "{}")
    key=str(payload.get("stage") or "")
    if key in {x["key"] for x in WORKFLOW_STAGES}:
     latest[key]=(payload,row["message"],row["created_at"])
   except (ValueError,TypeError):
    continue
 result=[]
 for spec in WORKFLOW_STAGES:
  item={"key":spec["key"],"label":spec["label"],"status":"pending",
        "message":spec["pending"],"updated_at":None,"evidence":{}}
  saved=latest.get(spec["key"])
  if saved:
   payload,message,created=saved
   status=str(payload.get("status") or "pending")
   if status not in {"pending","running","verified","failed","blocked"}:
    status="pending"
   item.update({"status":status,"message":message or payload.get("message") or spec["pending"],
                "updated_at":created,"evidence":payload.get("evidence") or {}})
  result.append(item)
 return result

def auth(h,body,required_scope):
 did=h.headers.get("X-Device-ID",""); ts=h.headers.get("X-Device-Timestamp",""); nonce=h.headers.get("X-Device-Nonce",""); sig=h.headers.get("X-Device-Signature","")
 bearer=h.headers.get("Authorization","")
 access_token=bearer[7:].strip() if bearer.lower().startswith("bearer ") else ""
 if not did or len(did)>100 or not ts.isdigit() or not nonce or len(nonce)>100 or not sig: raise ApiError(401,"device_auth_required","Cihaz imzası gerekli.")
 if not access_token or not ai_gateway.validate_session(access_token,did):
  raise ApiError(401,"ai_session_expired","AI oturumu geçersiz veya süresi dolmuş. AI erişim parolanızla yeniden bağlanın.")
 if abs(int(time.time())-int(ts))>300: raise ApiError(401,"signature_expired","Timestamp outside allowed window")
 c=db()
 try:
  r=c.execute("SELECT d.public_key_pem,d.revoked_at,d.permissions_json,d.account_id,a.status AS account_status "
               "FROM ticket_devices d LEFT JOIN portal_accounts a ON a.user_id=d.account_id WHERE d.device_id=?",(did,)).fetchone()
 finally: c.close()
 if not r or r["revoked_at"]: raise ApiError(401,"device_not_authorized","Device is not active")
 digest=hashlib.sha256(body).hexdigest()
 canonical_path=h.headers.get("X-Original-URI",h.path)
 canonical=f"{h.command.upper()}\n{canonical_path}\n{ts}\n{nonce}\n{digest}".encode()
 try:
  key=serialization.load_pem_public_key(r["public_key_pem"].encode())
  if not isinstance(key,ec.EllipticCurvePublicKey) or not isinstance(key.curve,ec.SECP256R1): raise ValueError()
  key.verify(base64.urlsafe_b64decode(sig+"="*(-len(sig)%4)),canonical,ec.ECDSA(hashes.SHA256()))
 except Exception: raise ApiError(401,"invalid_device_signature","Device signature is invalid")
 try: scopes=json.loads(r["permissions_json"])
 except Exception: scopes=[]
 if required_scope not in scopes: raise ApiError(403,"device_scope_denied","Device lacks the required permission")
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  c.execute("DELETE FROM ticket_device_nonces WHERE expires_at<?",(now(),))
  try: c.execute("INSERT INTO ticket_device_nonces VALUES(?,?,?)",(did,nonce,(datetime.now(timezone.utc)+timedelta(minutes=10)).isoformat(timespec="milliseconds").replace("+00:00","Z")))
  except sqlite3.IntegrityError: c.execute("ROLLBACK"); raise ApiError(401,"replayed_request","Nonce already used")
  bucket=int(time.time())//60
  row=c.execute("SELECT request_count FROM ticket_device_rate WHERE device_id=? AND minute_bucket=?",(did,bucket)).fetchone()
  if row and row[0]>=120: c.execute("ROLLBACK"); raise ApiError(429,"rate_limit_exceeded","Device rate limit exceeded")
  c.execute("INSERT INTO ticket_device_rate VALUES(?,?,1) ON CONFLICT(device_id,minute_bucket) DO UPDATE SET request_count=request_count+1",(did,bucket))
  c.execute("COMMIT")
 finally: c.close()
 return did

def _log_upload_missing(c,upload_id,chunk_count):
 received={r[0] for r in c.execute("SELECT chunk_index FROM ticket_log_upload_chunks WHERE upload_id=?",(upload_id,))}
 return [i for i in range(chunk_count) if i not in received]

def _log_upload_response(c,row):
 return {"upload_id":row["upload_id"],"local_date":row["local_date"],"status":row["status"],
         "chunk_size":row["chunk_size"],"chunk_count":row["chunk_count"],
         "received_chunks":row["chunk_count"]-len(_log_upload_missing(c,row["upload_id"],row["chunk_count"])),
         "missing_chunks":_log_upload_missing(c,row["upload_id"],row["chunk_count"]),
         "compressed_size":row["compressed_size"],"uncompressed_size":row["uncompressed_size"],
         "stored_uncompressed_size":row["stored_uncompressed_size"],
         "sha256":row["sha256"],"stored_sha256":row["stored_sha256"],"accepted_events":row["accepted_events"]}

def cleanup_expired_log_uploads():
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  stamp=now()
  c.execute("DELETE FROM ticket_drafts WHERE status IN ('draft','discarded') AND expires_at<=?",(stamp,))
  expired=c.execute(
   "SELECT u.upload_id,u.stored_path,u.status FROM ticket_log_uploads u "
   "WHERE u.expires_at<? AND (u.status='uploading' OR "
   "(u.status='verified' AND NOT EXISTS(SELECT 1 FROM ticket_drafts d WHERE d.log_upload_id=u.upload_id) "
   "AND NOT EXISTS(SELECT 1 FROM ticket_log_attachments a WHERE a.upload_id=u.upload_id)))",
   (stamp,)
  ).fetchall()
  ids=[row["upload_id"] for row in expired]
  paths=[row["stored_path"] for row in expired if row["stored_path"]]
  if ids:
   c.executemany("DELETE FROM ticket_log_uploads WHERE upload_id=?",[(upload_id,) for upload_id in ids])
  c.execute("COMMIT")
 finally:
  if c.in_transaction: c.execute("ROLLBACK")
  c.close()
 for upload_id in ids:
  shutil.rmtree(LOG_UPLOAD_ROOT/"tmp"/upload_id,ignore_errors=True)
 for stored_path in paths:
  try:
   original=Path(stored_path)
   if original.is_symlink():
    continue
   item=original.resolve(strict=True)
   if item.parent==(LOG_UPLOAD_ROOT/"pending").resolve() and item.is_file():
    item.unlink(missing_ok=True)
  except OSError:
   pass
 return len(ids)

def log_upload_cleanup_loop():
 while True:
  time.sleep(3600)
  try:
   removed=cleanup_expired_log_uploads()
   if removed: logger.info("expired incomplete log uploads cleaned: %d",removed)
  except Exception:
   logger.exception("expired log upload cleanup failed")

def create_log_upload(did,data):
 required=("upload_key","local_date","compressed_size","uncompressed_size","chunk_size","chunk_count","sha256")
 if any(k not in data for k in required): raise ApiError(400,"invalid_upload_manifest","Upload manifest is incomplete")
 key=data.get("upload_key"); date=data.get("local_date"); digest=data.get("sha256")
 if not isinstance(key,str) or not re.fullmatch(r"[0-9a-f]{64}",key) or key!=digest:
  raise ApiError(400,"invalid_upload_key","upload_key must equal the archive SHA-256")
 if not isinstance(digest,str) or not re.fullmatch(r"[0-9a-f]{64}",digest): raise ApiError(400,"invalid_upload_hash","SHA-256 must be lowercase hexadecimal")
 if not isinstance(date,str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}",date): raise ApiError(400,"invalid_upload_date","local_date must use YYYY-MM-DD")
 try: datetime.strptime(date,"%Y-%m-%d")
 except ValueError: raise ApiError(400,"invalid_upload_date","local_date is not a calendar date")
 def integer(name,minimum,maximum):
  value=data.get(name)
  if isinstance(value,bool) or not isinstance(value,int) or not minimum<=value<=maximum: raise ApiError(400,"invalid_upload_manifest",name+" is out of range")
  return value
 compressed=integer("compressed_size",1,LOG_UPLOAD_MAX_COMPRESSED)
 uncompressed=integer("uncompressed_size",1,LOG_UPLOAD_MAX_UNCOMPRESSED)
 chunk_size=integer("chunk_size",LOG_UPLOAD_CHUNK,LOG_UPLOAD_CHUNK)
 chunk_count=integer("chunk_count",1,LOG_UPLOAD_MAX_CHUNKS)
 expected=(compressed+chunk_size-1)//chunk_size
 if chunk_count!=expected: raise ApiError(400,"invalid_upload_manifest","chunk_count does not match compressed_size")
 created=now(); expires=(datetime.now(timezone.utc)+timedelta(hours=24)).isoformat(timespec="milliseconds").replace("+00:00","Z")
 cleanup_expired_log_uploads()
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  old=c.execute("SELECT * FROM ticket_log_uploads WHERE device_id=? AND upload_key=?",(did,key)).fetchone()
  if old:
   same=(old["local_date"]==date and old["compressed_size"]==compressed and old["uncompressed_size"]==uncompressed and old["chunk_size"]==chunk_size and old["chunk_count"]==chunk_count and old["sha256"]==digest)
   if not same: c.execute("ROLLBACK"); raise ApiError(409,"upload_key_conflict","upload_key was already used with different metadata")
   if old["status"]=="failed": c.execute("ROLLBACK"); raise ApiError(409,"upload_failed","This upload session failed validation; create a new archive")
   c.execute("COMMIT")
   return 200,_log_upload_response(c,old)
  upload_id=str(uuid.uuid4())
  filename="tvremote-"+date+".jsonl.gz"
  c.execute("INSERT INTO ticket_log_uploads(upload_id,device_id,upload_key,local_date,filename,content_type,compressed_size,uncompressed_size,chunk_size,chunk_count,sha256,status,created_at,updated_at,expires_at) VALUES(?,?,?,?,?,'application/gzip',?,?,?,?,?,'uploading',?,?,?)",
   (upload_id,did,key,date,filename,compressed,uncompressed,chunk_size,chunk_count,digest,created,created,expires))
  c.execute("COMMIT")
  directory=LOG_UPLOAD_ROOT/"tmp"/upload_id; directory.mkdir(parents=True,exist_ok=True); os.chmod(LOG_UPLOAD_ROOT,0o700); os.chmod(LOG_UPLOAD_ROOT/"tmp",0o700); os.chmod(directory,0o700)
  row=c.execute("SELECT * FROM ticket_log_uploads WHERE upload_id=?",(upload_id,)).fetchone()
  return 201,_log_upload_response(c,row)
 except Exception:
  if c.in_transaction: c.execute("ROLLBACK")
  raise
 finally: c.close()

def put_log_upload_chunk(did,upload_id,index,body,chunk_hash):
 if not re.fullmatch(r"[0-9a-f]{64}",chunk_hash or "") or hashlib.sha256(body).hexdigest()!=chunk_hash:
  raise ApiError(400,"chunk_hash_mismatch","Chunk SHA-256 does not match its body")
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  row=c.execute("SELECT * FROM ticket_log_uploads WHERE upload_id=? AND device_id=?",(upload_id,did)).fetchone()
  if not row: raise ApiError(404,"upload_not_found","Log upload session not found")
  if row["status"]!="uploading":
   if row["status"]=="verified": c.execute("COMMIT"); return {"accepted":True,"verified":True,"idempotent_replay":True}
   raise ApiError(409,"upload_not_writable","Upload session is not writable")
  if index<0 or index>=row["chunk_count"]: raise ApiError(400,"invalid_chunk_index","Chunk index is outside the manifest")
  expected=min(row["chunk_size"],row["compressed_size"]-index*row["chunk_size"])
  if len(body)!=expected: raise ApiError(400,"invalid_chunk_size","Chunk size does not match its manifest position")
  old=c.execute("SELECT sha256,size_bytes FROM ticket_log_upload_chunks WHERE upload_id=? AND chunk_index=?",(upload_id,index)).fetchone()
  if old:
   if old["sha256"]==chunk_hash and old["size_bytes"]==len(body): c.execute("COMMIT"); return {"accepted":True,"idempotent_replay":True,"chunk_index":index}
   raise ApiError(409,"chunk_conflict","This chunk index already contains different bytes")
  directory=LOG_UPLOAD_ROOT/"tmp"/upload_id
  directory.mkdir(parents=True,exist_ok=True); os.chmod(directory,0o700)
  target=directory/("chunk-%05d.bin"%index); temporary=directory/("chunk-%05d.tmp"%index)
  with open(temporary,"wb") as output:
   output.write(body); output.flush(); os.fsync(output.fileno())
  os.chmod(temporary,0o600); os.replace(temporary,target)
  stamp=now(); c.execute("INSERT INTO ticket_log_upload_chunks VALUES(?,?,?,?,?)",(upload_id,index,chunk_hash,len(body),stamp))
  expires=(datetime.now(timezone.utc)+timedelta(hours=24)).isoformat(timespec="milliseconds").replace("+00:00","Z")
  c.execute("UPDATE ticket_log_uploads SET updated_at=?,expires_at=? WHERE upload_id=?",(stamp,expires,upload_id))
  c.execute("COMMIT")
  return {"accepted":True,"chunk_index":index,"received_chunks":row["chunk_count"]-len(_log_upload_missing(c,upload_id,row["chunk_count"]))}
 except Exception:
  if c.in_transaction: c.execute("ROLLBACK")
  raise
 finally: c.close()

def complete_log_upload(did,upload_id):
 meta=db(); assembled=None; sanitized_tmp=None; directory=LOG_UPLOAD_ROOT/"tmp"/upload_id
 try:
  meta.execute("BEGIN IMMEDIATE")
  row=meta.execute("SELECT * FROM ticket_log_uploads WHERE upload_id=? AND device_id=?",(upload_id,did)).fetchone()
  if not row: raise ApiError(404,"upload_not_found","Log upload session not found")
  if row["status"]=="verified":
   meta.execute("COMMIT")
   return {"verified":True,"idempotent_replay":True,"upload_id":upload_id,"local_date":row["local_date"],"sha256":row["sha256"],"stored_sha256":row["stored_sha256"],"compressed_size":row["compressed_size"],"uncompressed_size":row["uncompressed_size"],"stored_uncompressed_size":row["stored_uncompressed_size"],"accepted_events":row["accepted_events"]}
  if row["status"]!="uploading": raise ApiError(409,"upload_not_completable","Upload session is not in uploading state")
  missing=_log_upload_missing(meta,upload_id,row["chunk_count"])
  if missing: raise ApiError(409,"upload_chunks_missing","Some chunks have not arrived: "+",".join(str(x) for x in missing[:20]))
  chunks=meta.execute("SELECT chunk_index FROM ticket_log_upload_chunks WHERE upload_id=? ORDER BY chunk_index",(upload_id,)).fetchall()
  meta.execute("COMMIT")
 finally:
  meta.close()
 try:
  assembled=directory/"assembled.tmp"; digest=hashlib.sha256(); size=0
  with open(assembled,"wb") as output:
   for item in chunks:
    part=directory/("chunk-%05d.bin"%item["chunk_index"])
    with open(part,"rb") as source:
     while True:
      block=source.read(64*1024)
      if not block: break
      size+=len(block); digest.update(block); output.write(block)
   output.flush(); os.fsync(output.fileno())
  if size!=row["compressed_size"] or digest.hexdigest()!=row["sha256"]:
   raise ApiError(400,"archive_hash_mismatch","Assembled archive size or SHA-256 does not match manifest")
  LOG_UPLOAD_ROOT.mkdir(parents=True,exist_ok=True); pending=LOG_UPLOAD_ROOT/"pending"; pending.mkdir(parents=True,exist_ok=True)
  os.chmod(LOG_UPLOAD_ROOT,0o700); os.chmod(pending,0o700)
  destination=pending/(upload_id+".jsonl.gz"); sanitized_tmp=pending/(upload_id+".tmp")
  event_count=0; uncompressed=0; stored_uncompressed=0; stored_hash=hashlib.sha256()
  try:
   with gzip.open(assembled,"rb") as source, open(sanitized_tmp,"wb") as raw_output:
    os.chmod(sanitized_tmp,0o600)
    with gzip.GzipFile(fileobj=raw_output,mode="wb",compresslevel=6,mtime=0) as zipped:
     text_output=io.TextIOWrapper(zipped,encoding="utf-8",newline="\n",write_through=True)
     while True:
      line=source.readline(LOG_UPLOAD_MAX_LINE+1)
      if not line: break
      if len(line)>LOG_UPLOAD_MAX_LINE: raise ApiError(413,"log_line_too_large","A JSONL event exceeds the server line limit")
      uncompressed+=len(line)
      if uncompressed>LOG_UPLOAD_MAX_UNCOMPRESSED: raise ApiError(413,"archive_expansion_too_large","Expanded log archive exceeds 10 MiB")
      try: item=json.loads(line.decode("utf-8"))
      except Exception: raise ApiError(400,"invalid_jsonl","Archive contains an invalid UTF-8 JSONL event")
      if not isinstance(item,dict): raise ApiError(400,"invalid_jsonl","Each JSONL event must be a JSON object")
      sanitized_line=json.dumps(redact(item),ensure_ascii=False,separators=(",",":"))+"\n"
      sanitized_bytes=len(sanitized_line.encode("utf-8"))
      if sanitized_bytes>LOG_UPLOAD_MAX_LINE:
       raise ApiError(413,"sanitized_log_line_too_large","A redacted JSONL event exceeds the server line limit")
      stored_uncompressed+=sanitized_bytes
      if stored_uncompressed>LOG_UPLOAD_MAX_UNCOMPRESSED:
       raise ApiError(413,"sanitized_archive_too_large","Redacted archive exceeds the 10 MiB expanded size limit")
      text_output.write(sanitized_line)
      event_count+=1
     text_output.flush(); text_output.detach()
   if event_count<1 or uncompressed!=row["uncompressed_size"]: raise ApiError(400,"archive_content_mismatch","Expanded size or event count is invalid")
   if sanitized_tmp.stat().st_size>LOG_UPLOAD_MAX_COMPRESSED:
    raise ApiError(413,"sanitized_archive_too_large","Redacted GZIP archive exceeds the compressed size limit")
   with open(sanitized_tmp,"rb") as final_file:
    while True:
     block=final_file.read(64*1024)
     if not block: break
     stored_hash.update(block)
   os.replace(sanitized_tmp,destination); os.chmod(destination,0o600)
  except ApiError:
   raise
  except Exception as error:
   raise ApiError(400,"invalid_gzip_archive","GZIP archive is corrupt or could not be decompressed safely") from error
  stamp=now(); update=db()
  try:
   update.execute("BEGIN IMMEDIATE")
   current=update.execute("SELECT status FROM ticket_log_uploads WHERE upload_id=? AND device_id=?",(upload_id,did)).fetchone()
   if not current: raise ApiError(404,"upload_not_found","Log upload session not found")
   if current["status"]=="verified": update.execute("COMMIT")
   else:
    update.execute("UPDATE ticket_log_uploads SET status='verified',stored_path=?,stored_sha256=?,stored_uncompressed_size=?,accepted_events=?,verified_at=?,updated_at=? WHERE upload_id=?",
     (str(destination),stored_hash.hexdigest(),stored_uncompressed,event_count,stamp,stamp,upload_id))
    update.execute("COMMIT")
  except Exception:
   if update.in_transaction: update.execute("ROLLBACK")
   raise
  finally: update.close()
  import shutil
  shutil.rmtree(directory,ignore_errors=True)
  return {"verified":True,"upload_id":upload_id,"local_date":row["local_date"],"sha256":row["sha256"],"stored_sha256":stored_hash.hexdigest(),"compressed_size":size,"uncompressed_size":uncompressed,"stored_uncompressed_size":stored_uncompressed,"accepted_events":event_count}
 finally:
  if assembled and assembled.exists(): assembled.unlink(missing_ok=True)
  if sanitized_tmp and sanitized_tmp.exists(): sanitized_tmp.unlink(missing_ok=True)

def log_upload_status(did,upload_id):
 c=db()
 try:
  row=c.execute("SELECT * FROM ticket_log_uploads WHERE upload_id=? AND device_id=?",(upload_id,did)).fetchone()
  if not row: raise ApiError(404,"upload_not_found","Log upload session not found")
  return _log_upload_response(c,row)
 finally: c.close()

def verified_log_upload(c,did,upload_id):
 if not isinstance(upload_id,str) or not re.fullmatch(r"[0-9a-fA-F-]{36}",upload_id):
  raise ApiError(400,"invalid_log_upload_id","log_upload_id must be a UUID")
 row=c.execute("SELECT * FROM ticket_log_uploads WHERE upload_id=? AND device_id=?",(upload_id,did)).fetchone()
 if not row: raise ApiError(404,"log_upload_not_found","Verified log upload was not found for this device")
 if row["status"]!="verified" or not row["stored_path"] or not row["stored_sha256"]:
  raise ApiError(409,"log_upload_not_verified","The selected daily log must be verified before saving the ticket draft")
 if row["expires_at"]<=now():
  raise ApiError(410,"log_upload_expired","Verified daily log upload has expired; upload the selected day again")
 pending=(LOG_UPLOAD_ROOT/"pending").resolve()
 path=Path(row["stored_path"])
 if path.is_symlink(): raise ApiError(409,"log_upload_path_invalid","Verified log archive cannot be a symbolic link")
 try: resolved=path.resolve(strict=True)
 except OSError: raise ApiError(409,"log_upload_file_missing","Verified log archive is no longer available")
 if resolved.parent!=pending or not resolved.is_file():
  raise ApiError(409,"log_upload_path_invalid","Verified log archive is outside the protected attachment directory")
 digest=hashlib.sha256()
 size=0
 with resolved.open("rb") as source:
  while True:
   block=source.read(64*1024)
   if not block: break
   size+=len(block)
   if size>12*1024*1024: raise ApiError(413,"log_upload_file_too_large","Stored log archive exceeds the permitted size")
   digest.update(block)
 if digest.hexdigest()!=row["stored_sha256"]:
  raise ApiError(409,"log_upload_integrity_failed","Stored log archive SHA-256 validation failed")
 return row,size

def owned_draft(c,draft_id,did):
 row=c.execute("SELECT * FROM ticket_drafts WHERE draft_id=? AND device_id=?",(draft_id,did)).fetchone()
 if not row: raise ApiError(404,"ticket_draft_not_found","Ticket draft not found")
 return row

def parse_body(b):
 try: x=json.loads(b.decode("utf-8"))
 except Exception: raise ApiError(400,"invalid_json","Expected UTF-8 JSON object")
 if not isinstance(x,dict): raise ApiError(400,"invalid_json","Expected JSON object")
 return x

def owned(c,tid,did):
 r=c.execute("SELECT * FROM tickets WHERE ticket_id=? AND device_id=?",(tid,did)).fetchone()
 if not r: raise ApiError(404,"ticket_not_found","Ticket not found")
 return r
def openapi():
 return {"openapi":"3.0.3","info":{"title":"TV Ticket Agent API","version":"1.0.0","description":"Persistent ticket API with a VM-side Qoder worker."},
  "servers":[{"url":"https://tickets.dinceryuksek.com","description":"HTTPS reverse proxy; device signature covers the full external request path"}],
  "components":{"securitySchemes":{"deviceId":{"type":"apiKey","in":"header","name":"X-Device-ID"},"timestamp":{"type":"apiKey","in":"header","name":"X-Device-Timestamp"},"nonce":{"type":"apiKey","in":"header","name":"X-Device-Nonce"},"signature":{"type":"apiKey","in":"header","name":"X-Device-Signature"}},
   "schemas":{"CreateTicket":{"type":"object","required":["note","app_version"],"properties":{"note":{"type":"string","maxLength":8000},"app_version":{"type":"string","maxLength":100},"device":{"type":"object"},"log_snapshot":{"type":"string","maxLength":430000},"created_at_client":{"type":"string","format":"date-time"},"images":{"type":"array","description":"Up to 4 images (PNG/JPEG/WebP/GIF, max 2 MiB each), attached as multipart form fields named image[]"}}}}},
  "security":[{"deviceId":[],"timestamp":[],"nonce":[],"signature":[]}],
  "paths":{
   "/v1/ai/status":{"get":{"security":[],"responses":{"200":{"description":"AI gateway configured status"}}}},
   "/v1/ai/auth":{"post":{"security":[],"requestBody":{"required":True,"content":{"application/json":{"schema":{"type":"object","required":["password","device_id","label","public_key_pem"],"properties":{"password":{"type":"string","minLength":14,"maxLength":128},"device_id":{"type":"string","format":"uuid"},"label":{"type":"string"},"public_key_pem":{"type":"string"}}}}}},"responses":{"200":{"description":"12-hour device-bound access token"},"401":{"description":"Wrong AI password"},"429":{"description":"Login rate limited"}}}},
   "/v1/ai/logout":{"post":{"responses":{"200":{"description":"AI session revoked"}}}},
   "/v1/health":{"get":{"security":[],"responses":{"200":{"description":"API and worker health"}}}},
   "/v1/ready":{"get":{"security":[],"responses":{"200":{"description":"Database ready"},"503":{"description":"Database unavailable"}}}},
   "/openapi.json":{"get":{"security":[],"responses":{"200":{"description":"OpenAPI 3.0.3"}}}},
   "/v1/log-uploads":{"post":{"description":"Start or resume a device-signed chunked GZIP JSONL upload. upload_key is the archive SHA-256.","responses":{"201":{"description":"Upload session created"},"200":{"description":"Existing session resumed"}}}},
   "/v1/log-uploads/{id}":{"get":{"responses":{"200":{"description":"Upload state and missing chunk indexes"}}}},
   "/v1/log-uploads/{id}/chunks/{index}":{"post":{"description":"Upload one 256 KiB binary chunk with X-Chunk-SHA256.","responses":{"200":{"description":"Chunk accepted or idempotently replayed"},"409":{"description":"Chunk conflict"}}}},
   "/v1/log-uploads/{id}/complete":{"post":{"description":"Verify assembled SHA-256 and JSONL/GZIP contents; store sanitized archive.","responses":{"200":{"description":"Archive verified"},"409":{"description":"Missing chunks"}}}},
   "/v1/tickets/drafts":{"get":{"responses":{"200":{"description":"Active drafts owned by this device"}}},
    "post":{"parameters":[{"in":"header","name":"Idempotency-Key","required":True,"schema":{"type":"string"}}],
     "requestBody":{"required":True,"content":{"application/json":{"schema":{"type":"object","required":["note","app_version"],"properties":{"note":{"type":"string","maxLength":8000},"app_version":{"type":"string","maxLength":100},"device":{"type":"object"},"log_upload_id":{"type":"string","format":"uuid"}}}},"multipart/form-data":{"schema":{"type":"object","required":["note","app_version"],"description":"Same fields plus up to four image[] files; log_upload_id must reference a verified daily archive."}}}},
     "responses":{"201":{"description":"Draft saved; worker is not queued"},"200":{"description":"Idempotent replay"},"409":{"description":"Selected daily archive is not verified"},"413":{"description":"Request too large"}}}},
   "/v1/tickets/drafts/{id}":{"get":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string","format":"uuid"}}],"responses":{"200":{"description":"Draft details"},"404":{"description":"Draft not found"}}}},
   "/v1/tickets/drafts/{id}/submit":{"post":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string","format":"uuid"}},{"in":"header","name":"Idempotency-Key","required":True,"schema":{"type":"string"}}],"responses":{"201":{"description":"Draft atomically converted to queued ticket"},"200":{"description":"Already-submitted replay"},"409":{"description":"Draft or log attachment is not valid"},"410":{"description":"Draft expired"}}}},
   "/v1/tickets/drafts/{id}/discard":{"post":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string","format":"uuid"}}],"responses":{"200":{"description":"Draft discarded"},"409":{"description":"Draft already submitted"}}}},
   "/v1/tickets":{"post":{"parameters":[{"in":"header","name":"Idempotency-Key","required":True,"schema":{"type":"string"}}],"requestBody":{"required":True,"content":{"application/json":{"schema":{"$ref":"#/components/schemas/CreateTicket"}},"multipart/form-data":{"schema":{"$ref":"#/components/schemas/CreateTicket"}}}}},"responses":{"201":{"description":"Created"},"200":{"description":"Idempotent replay"},"401":{"description":"Unauthorized"},"409":{"description":"Idempotency conflict"}}},"get":{"parameters":[{"in":"query","name":"status","schema":{"type":"string","enum":["active","history","queued","running","needs_user","validating","resolved","unanswered","failed","cancelled"]}},{"in":"query","name":"limit","schema":{"type":"integer","maximum":100}},{"in":"query","name":"offset","schema":{"type":"integer"}}],"responses":{"200":{"description":"Paginated own tickets"}}},
   "/v1/tickets/{id}":{"get":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string","format":"uuid"}}],"responses":{"200":{"description":"Ticket and histories"},"404":{"description":"Not found"}}}},
   "/v1/tickets/{id}/images/{image_id}":{"get":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string","format":"uuid"}},{"in":"path","name":"image_id","required":True,"schema":{"type":"string","format":"uuid"}}],"responses":{"200":{"description":"Image binary"},"404":{"description":"Not found"}}}},
   "/v1/tickets/{id}/reply":{"post":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string"}},{"in":"header","name":"Idempotency-Key","required":True,"schema":{"type":"string"}}],"requestBody":{"required":True,"content":{"application/json":{"schema":{"type":"object","required":["note"],"properties":{"note":{"type":"string","maxLength":8000}}}}}},"responses":{"202":{"description":"Reply saved and new attempt queued"}}}},
   "/v1/tickets/{id}/cancel":{"post":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string"}}],"responses":{"200":{"description":"Cancellation recorded"}}}},
   "/v1/tickets/{id}/events":{"get":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string"}},{"in":"query","name":"after","schema":{"type":"integer","default":0}},{"in":"query","name":"limit","schema":{"type":"integer","maximum":500}}],"responses":{"200":{"description":"Incremental ticket events"}}}}
  }}

class Handler(BaseHTTPRequestHandler):
 protocol_version="HTTP/1.1"
 server_version="tv-ticket-agent"
 def log_message(self,*args): logger.info("HTTP request completed")
 def out(self,status,obj):
  b=json.dumps(obj,ensure_ascii=False,separators=(",",":")).encode()
  self.send_response(status); self.send_header("Content-Type","application/json; charset=utf-8"); self.send_header("Content-Length",str(len(b))); self.send_header("Cache-Control","no-store"); self.send_header("X-Content-Type-Options","nosniff"); self.end_headers(); self.wfile.write(b)
 def body(self,max_bytes=MAX_BODY):
  n=self.headers.get("Content-Length","")
  if not n.isdigit(): raise ApiError(411,"content_length_required","Content-Length required")
  if int(n)>max_bytes: raise ApiError(413,"request_too_large","Maximum request size is %d bytes"%max_bytes)
  return self.rfile.read(int(n))
 @staticmethod
 def parse_multipart(content_type,raw):
  m=re.match(r"^multipart/form-data\s*;\s*boundary=([^\s;]+)",content_type or "",re.I)
  if not m: raise ApiError(400,"invalid_content_type","multipart/form-data boundary required")
  boundary=m.group(1)
  if boundary.startswith('"') and boundary.endswith('"') and len(boundary)>=2: boundary=boundary[1:-1]
  delimiter=b"--"+boundary.encode("utf-8")
  fields={}; files=[]
  for part in raw.split(b"\r\n"+delimiter):
   if not part.strip(): continue
   if part.startswith(delimiter+b"--"): continue
   if part.startswith(delimiter+b"\r\n"): part=part[len(delimiter)+2:]
   elif part.startswith(delimiter+b"\n"): part=part[len(delimiter)+1:]
   header_end=part.find(b"\r\n\r\n")
   if header_end<0: continue
   hdrs=part[:header_end].decode("utf-8","replace")
   payload=part[header_end+4:]
   if payload.endswith(b"\r\n"): payload=payload[:-2]
   disposition=""
   for line in hdrs.split("\r\n"):
    if line.lower().startswith("content-disposition:"): disposition=line[len("content-disposition:"):].strip()
   params={}
   for token in disposition.split(";"):
    token=token.strip()
    if "=" in token:
     k,v=token.split("=",1); params[k.lower()]=v.strip().strip('"')
   name=params.get("name",""); filename=params.get("filename","")
   if filename:
    ctype=""
    for line in hdrs.split("\r\n"):
     if line.lower().startswith("content-type:"): ctype=line[len("content-type:"):].strip()
    files.append({"name":name,"filename":filename,"content_type":ctype,"payload":payload})
   else: fields.setdefault(name,payload.decode("utf-8","replace"))
  return fields,files
 def do_GET(self):
  path=urlsplit(self.path)
  try:
   if path.path.startswith("/v1/portal/") or path.path.startswith("/v1/device-links/"):
    return self.out(410,{"error":{"code":"legacy_enrollment_disabled","message":"Eski hesap/PIN eşleştirmesi kaldırıldı. Android uygulamasında AI erişim parolasıyla bağlanın."}})
   if path.path=="/v1/ai/status":
    return self.out(200,{"configured":ai_gateway.password_configured(),"session_hours":ai_gateway.SESSION_HOURS})
   if path.path=="/v1/health": return self.out(200,{"ok":True,"service":"tv-ticket-agent","worker_enabled":worker_alive(),"ai_gateway_configured":ai_gateway.password_configured()})
   if path.path=="/v1/ready":
    try:
     ok=ready()
     return self.out(200 if ok else 503,{"ok":ok,"database":"ready" if ok else "not_ready",
      "ai_gateway_configured":ai_gateway.password_configured()})
    except Exception: return self.out(503,{"ok":False,"database":"unavailable","ai_gateway_configured":False})
   if path.path=="/openapi.json": return self.out(200,openapi())
   did=auth(self,b"","tickets:read")
   c=db()
   try:
    upload_match=re.fullmatch(r"/v1/log-uploads/([0-9a-fA-F-]{36})",path.path)
    if upload_match:
     row=c.execute("SELECT * FROM ticket_log_uploads WHERE upload_id=? AND device_id=?",(upload_match.group(1),did)).fetchone()
     if not row: raise ApiError(404,"upload_not_found","Log upload session not found")
     return self.out(200,_log_upload_response(c,row))
    if path.path=="/v1/tickets/drafts":
     c.execute("DELETE FROM ticket_drafts WHERE status='draft' AND expires_at<=?",(now(),))
     rows=c.execute(
      "SELECT d.draft_id,d.title,d.note,d.app_version,d.status,d.log_upload_id,d.log_local_date,d.log_sha256,"
      "d.log_source_sha256,d.log_stored_bytes,d.log_uncompressed_bytes,d.log_event_count,d.created_at,d.updated_at,d.expires_at,"
      "(SELECT count(*) FROM ticket_draft_images i WHERE i.draft_id=d.draft_id) AS image_count "
      "FROM ticket_drafts d WHERE d.device_id=? AND d.status='draft' ORDER BY d.updated_at DESC LIMIT 50",
      (did,)
     ).fetchall()
     return self.out(200,{"items":[dict(x) for x in rows],"total":len(rows)})
    draft_match=re.fullmatch(r"/v1/tickets/drafts/([0-9a-fA-F-]{36})",path.path)
    if draft_match:
     draft=owned_draft(c,draft_match.group(1),did)
     result={k:draft[k] for k in ("draft_id","title","note","app_version","status","log_upload_id","log_local_date",
      "log_sha256","log_source_sha256","log_stored_bytes","log_uncompressed_bytes","log_event_count","created_at","updated_at","expires_at")}
     result["log_verified"]=bool(draft["log_upload_id"] and draft["log_sha256"])
     result["images"]=[dict(x) for x in c.execute(
      "SELECT image_id,filename,content_type,sha256,size_bytes,created_at FROM ticket_draft_images WHERE draft_id=? ORDER BY created_at",
      (draft["draft_id"],))]
     return self.out(200,{"draft":result})
    m=re.fullmatch(r"/v1/tickets/([0-9a-fA-F-]{36})/images/([0-9a-fA-F-]{36})",path.path)
    if m:
     tid,iid=m.groups(); owned(c,tid,did)
     row=c.execute("SELECT content_type,size_bytes,data FROM ticket_images WHERE image_id=? AND ticket_id=?",(iid,tid)).fetchone()
     if not row: return self.out(404,{"error":{"code":"not_found","message":"Image not found"}})
     self.send_response(200); self.send_header("Content-Type",row["content_type"]); self.send_header("Content-Length",str(row["size_bytes"])); self.send_header("Cache-Control","no-store"); self.send_header("X-Content-Type-Options","nosniff"); self.end_headers(); self.wfile.write(row["data"]); return
    if path.path=="/v1/tickets":
     q=parse_qs(path.query); limit=min(max(int(q.get("limit",["50"])[0]),1),100); offset=max(0,int(q.get("offset",["0"])[0])); status=q.get("status",[""])[0]
     where=["device_id=?"]; args=[did]
     groups={"active":sorted(ACTIVE),"history":sorted(HISTORY)}
     if status in groups:
      states=groups[status]; where.append("status IN ("+",".join("?" for _ in states)+")"); args.extend(states)
     elif status:
      if status not in ALL: raise ApiError(400,"invalid_status","Unknown status")
      where.append("status=?"); args.append(status)
     clause=" AND ".join(where); total=c.execute("SELECT count(*) FROM tickets WHERE "+clause,args).fetchone()[0]
     rows=c.execute("SELECT ticket_id,title,status,app_version,created_at,updated_at FROM tickets WHERE "+clause+" ORDER BY updated_at DESC LIMIT ? OFFSET ?",[*args,limit,offset]).fetchall()
     return self.out(200,{"items":[dict(x) for x in rows],"limit":limit,"offset":offset,"total":total})
    m=re.fullmatch(r"/v1/tickets/([0-9a-fA-F-]{36})(?:/(events))?",path.path)
    if not m: return self.out(404,{"error":{"code":"not_found","message":"Route not found"}})
    tid,events=m.groups(); owned(c,tid,did)
    if events:
     q=parse_qs(path.query); after=q.get("after",["0"])[0]; limit=min(max(int(q.get("limit",["100"])[0]),1),500)
     if after.isdigit(): after_id=int(after)
     else:
      cursor_row=c.execute("SELECT rowid FROM ticket_events WHERE ticket_id=? AND event_id=?",(tid,after)).fetchone()
      if not cursor_row: raise ApiError(400,"invalid_cursor","after must be zero, a row ID, or this ticket event ID")
      after_id=cursor_row["rowid"]
     rows=c.execute("SELECT rowid,event_id,ticket_id,attempt_id,type,level,message,payload_redacted,created_at FROM ticket_events WHERE ticket_id=? AND rowid>? ORDER BY rowid LIMIT ?",(tid,after_id,limit)).fetchall()
     items=[]
     for r in rows:
      x=dict(r); x["payload_redacted"]=json.loads(x["payload_redacted"]); items.append(x)
     cursor=items[-1]["rowid"] if items else int(after)
     return self.out(200,{"items":items,"after":after,"next_after":cursor,"limit":limit})
    ticket=dict(owned(c,tid,did))
    messages=[dict(x) for x in c.execute("SELECT message_id,sender,kind,body,created_at FROM ticket_messages WHERE ticket_id=? ORDER BY rowid",(tid,))]
    attempts=[dict(x) for x in c.execute("SELECT attempt_id,attempt_number,status,worker,started_at,ended_at,result,branch,commit_sha,created_at FROM ticket_attempts WHERE ticket_id=? ORDER BY attempt_number",(tid,))]
    artifacts=[dict(x) for x in c.execute("SELECT artifact_id,kind,url,commit_sha,apk_sha256,metadata_json,created_at FROM ticket_artifacts WHERE ticket_id=? ORDER BY rowid",(tid,))]
    for x in artifacts: x["metadata"]=json.loads(x.pop("metadata_json"))
    latest_attempt=attempts[-1]["attempt_id"] if attempts else None
    workflow=workflow_snapshot(c,tid,latest_attempt)
    return self.out(200,{"ticket":ticket,"messages":messages,"attempts":attempts,"artifacts":artifacts,"workflow":workflow})
   finally: c.close()
  except ai_gateway.GatewayError as e: self.out(e.status,{"error":{"code":e.code,"message":e.message}})
  except ApiError as e: self.out(e.status,{"error":{"code":e.code,"message":e.message}})
  except (ValueError,sqlite3.Error): self.out(400,{"error":{"code":"invalid_request","message":"Invalid query or database request"}})
  except Exception: logger.exception("GET handler failure"); self.out(500,{"error":{"code":"internal_error","message":"Internal server error"}})
 def do_POST(self):
  try:
   p=urlsplit(self.path)
   draft_route=p.path=="/v1/tickets/drafts" or p.path.startswith("/v1/tickets/drafts/")
   b=self.body(MAX_TICKET_BODY if draft_route else MAX_BODY)
   if p.path.startswith("/v1/portal/") or p.path.startswith("/v1/device-links") or p.path=="/v1/devices/enroll":
    return self.out(410,{"error":{"code":"legacy_enrollment_disabled","message":"Eski hesap/PIN eşleştirmesi kaldırıldı. Android uygulamasında AI erişim parolasıyla bağlanın."}})
   if p.path=="/v1/ai/auth":
    data=parse_body(b)
    candidate=self.headers.get("CF-Connecting-IP","").strip()
    try: client_ip=str(ipaddress.ip_address(candidate))
    except ValueError: client_ip=str(self.client_address[0])
    return self.out(200,ai_gateway.authenticate(data,client_ip))
   if p.path=="/v1/ai/logout":
    did=auth(self,b,"tickets:read")
    bearer=self.headers.get("Authorization","")
    token=bearer[7:].strip() if bearer.lower().startswith("bearer ") else ""
    ai_gateway.revoke_session(token,did)
    return self.out(200,{"ok":True})
   is_log_upload=(p.path=="/v1/log-uploads" or p.path.startswith("/v1/log-uploads/"))
   scope=("tickets:create" if p.path=="/v1/tickets" or is_log_upload or draft_route else "tickets:reply" if p.path.endswith("/reply") else "tickets:cancel" if p.path.endswith("/cancel") else "tickets:read")
   did=auth(self,b,scope)
   if p.path=="/v1/log-uploads":
    status,result=create_log_upload(did,parse_body(b)); return self.out(status,result)
   if p.path=="/v1/tickets/drafts":
    if (self.headers.get("Content-Type") or "").lower().startswith("multipart/form-data"):
     fields,files=self.parse_multipart(self.headers.get("Content-Type"),b)
     return self.create_draft(did,b,{},fields,files)
    return self.create_draft(did,b,parse_body(b))
   draft_action=re.fullmatch(r"/v1/tickets/drafts/([0-9a-fA-F-]{36})/(submit|discard)",p.path)
   if draft_action:
    if parse_body(b) not in ({},): raise ApiError(400,"invalid_draft_action","Draft action body must be an empty JSON object")
    if draft_action.group(2)=="submit": return self.submit_draft(draft_action.group(1),did)
    return self.discard_draft(draft_action.group(1),did)
   chunk_match=re.fullmatch(r"/v1/log-uploads/([0-9a-fA-F-]{36})/chunks/(\d+)",p.path)
   if chunk_match:
    if (self.headers.get("Content-Type") or "").split(";",1)[0].strip().lower()!="application/octet-stream": raise ApiError(415,"invalid_chunk_content_type","Chunks must use application/octet-stream")
    result=put_log_upload_chunk(did,chunk_match.group(1),int(chunk_match.group(2)),b,self.headers.get("X-Chunk-SHA256","")); return self.out(200,result)
   complete_match=re.fullmatch(r"/v1/log-uploads/([0-9a-fA-F-]{36})/complete",p.path)
   if complete_match:
    if parse_body(b) not in ({},): raise ApiError(400,"invalid_complete_request","Completion body must be an empty JSON object")
    return self.out(200,complete_log_upload(did,complete_match.group(1)))
   if p.path=="/v1/tickets" and (self.headers.get("Content-Type") or "").lower().startswith("multipart/form-data"):
    fields,files=self.parse_multipart(self.headers.get("Content-Type"),b); return self.create(did,b,{},fields,files)
   data=parse_body(b)
   if p.path=="/v1/tickets": return self.create(did,b,data)
   m=re.fullmatch(r"/v1/tickets/([0-9a-fA-F-]{36})/(reply|cancel)",p.path)
   if not m: return self.out(404,{"error":{"code":"not_found","message":"Route not found"}})
   return self.reply(*m.groups(),did,data) if m.group(2)=="reply" else self.cancel(m.group(1),did)
  except ai_gateway.GatewayError as e: self.out(e.status,{"error":{"code":e.code,"message":e.message}})
  except ApiError as e: self.out(e.status,{"error":{"code":e.code,"message":e.message}})
  except (ValueError,sqlite3.Error): self.out(400,{"error":{"code":"invalid_request","message":"Invalid JSON or request"}})
  except Exception: logger.exception("POST handler failure"); self.out(500,{"error":{"code":"internal_error","message":"Internal server error"}})
 def create_draft(self,did,raw,data,fields=None,files=None):
  src=fields if fields is not None else data
  note=src.get("note"); app=src.get("app_version"); upload_id=src.get("log_upload_id")
  if not isinstance(note,str) or not note.strip() or len(note)>8000:
   raise ApiError(400,"invalid_note","note is required, max 8000 characters")
  if not isinstance(app,str) or not app or len(app)>100:
   raise ApiError(400,"invalid_app_version","app_version is required")
  if upload_id in ("",None): upload_id=None
  if src.get("log_snapshot"):
   raise ApiError(400,"use_verified_log_upload","Use a verified daily log upload instead of an inline log snapshot")
  dev=src.get("device",{})
  if isinstance(dev,str):
   try: dev=json.loads(dev)
   except Exception: dev={}
  dev=redact(dev)
  if not isinstance(dev,dict): raise ApiError(400,"invalid_device","device must be object")
  idem=self.headers.get("Idempotency-Key","")
  if not idem or len(idem)>200: raise ApiError(400,"idempotency_key_required","Idempotency-Key required")
  images_in=[f for f in (files or []) if f.get("name") in {"image[]","image"}]
  if len(images_in)>MAX_IMAGES: raise ApiError(413,"too_many_images","A ticket can contain at most four images")
  for item in images_in:
   if item.get("content_type") not in IMAGE_CONTENT_TYPES:
    raise ApiError(415,"unsupported_image_type","Unsupported ticket image type")
   blob=item.get("payload",item.get("data"))
   if not isinstance(blob,(bytes,bytearray)) or not blob or len(blob)>MAX_IMAGE_BYTES:
    raise ApiError(413,"image_too_large","Each image must be at most 2 MiB")
  digest=hashlib.sha256(raw).hexdigest()
  stamp=now()
  expires=(datetime.now(timezone.utc)+timedelta(days=7)).isoformat(timespec="milliseconds").replace("+00:00","Z")
  title=next((line.strip() for line in note.splitlines() if line.strip()),"TV Kumanda destek")[:160]
  draft_id=str(uuid.uuid4())
  c=db()
  try:
   c.execute("BEGIN IMMEDIATE")
   old=c.execute("SELECT draft_id,request_hash FROM ticket_drafts WHERE device_id=? AND idempotency_key=?",(did,idem)).fetchone()
   if old:
    c.execute("ROLLBACK")
    if old["request_hash"]!=digest: raise ApiError(409,"idempotency_conflict","Idempotency key reused with different body")
    row=owned_draft(c,old["draft_id"],did)
    return self.out(200,{"draft":{"draft_id":row["draft_id"],"title":row["title"],"status":row["status"],
     "log_verified":bool(row["log_upload_id"] and row["log_sha256"]),"log_upload_id":row["log_upload_id"]},
     "idempotent_replay":True})
   log=None; stored_size=0
   if upload_id:
    log,stored_size=verified_log_upload(c,did,upload_id)
   c.execute(
    "INSERT INTO ticket_drafts(draft_id,device_id,idempotency_key,request_hash,title,note,app_version,device_json,log_upload_id,"
    "log_local_date,log_sha256,log_source_sha256,log_stored_bytes,log_uncompressed_bytes,log_event_count,status,created_at,updated_at,expires_at) "
    "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'draft',?,?,?)",
    (draft_id,did,idem,digest,title,redact(note),app,json.dumps(dev,ensure_ascii=False),upload_id,
     log["local_date"] if log else None,log["stored_sha256"] if log else None,log["sha256"] if log else None,
     stored_size if log else 0,log["uncompressed_size"] if log else 0,log["accepted_events"] if log else 0,
     stamp,stamp,expires)
   )
   stored=[]
   for item in images_in:
    image_id=str(uuid.uuid4()); blob=bytes(item.get("payload",item.get("data"))); name=str(item.get("filename") or "ticket-image")
    sha=hashlib.sha256(blob).hexdigest()
    c.execute("INSERT INTO ticket_draft_images(image_id,draft_id,filename,content_type,sha256,size_bytes,data,created_at) VALUES(?,?,?,?,?,?,?,?)",
     (image_id,draft_id,name,item["content_type"],sha,len(blob),blob,stamp))
    stored.append({"image_id":image_id,"filename":name,"content_type":item["content_type"],"sha256":sha,"size_bytes":len(blob)})
   if log:
    extended=max(log["expires_at"],expires)
    c.execute("UPDATE ticket_log_uploads SET expires_at=?,updated_at=? WHERE upload_id=?",(extended,stamp,upload_id))
   c.execute("COMMIT")
   return self.out(201,{"draft":{"draft_id":draft_id,"title":title,"status":"draft","app_version":app,
    "created_at":stamp,"updated_at":stamp,"expires_at":expires,"log_verified":bool(log),
    "log_upload_id":upload_id,"log_local_date":log["local_date"] if log else None,
    "log_sha256":log["stored_sha256"] if log else None,"log_source_sha256":log["sha256"] if log else None,
    "log_stored_bytes":stored_size,"log_uncompressed_bytes":log["uncompressed_size"] if log else 0,
    "log_event_count":log["accepted_events"] if log else 0,"images":stored}})
  except Exception:
   if c.in_transaction: c.execute("ROLLBACK")
   raise
  finally: c.close()

 def submit_draft(self,draft_id,did):
  idem=self.headers.get("Idempotency-Key","")
  if not idem or len(idem)>200: raise ApiError(400,"idempotency_key_required","Idempotency-Key required")
  c=db()
  try:
   c.execute("BEGIN IMMEDIATE")
   draft=owned_draft(c,draft_id,did)
   if draft["status"]=="submitted" and draft["submitted_ticket_id"]:
    ticket=c.execute("SELECT ticket_id,title,status,created_at,app_version FROM tickets WHERE ticket_id=?",(draft["submitted_ticket_id"],)).fetchone()
    c.execute("COMMIT")
    if not ticket: raise ApiError(409,"submitted_ticket_missing","Submitted ticket is unavailable")
    return self.out(200,{"ticket":dict(ticket),"idempotent_replay":True,"draft_id":draft_id})
   if draft["status"]!="draft":
    c.execute("ROLLBACK"); raise ApiError(409,"draft_not_submittable","Only an active draft can be submitted")
   if draft["expires_at"]<=now():
    c.execute("UPDATE ticket_drafts SET status='discarded',updated_at=? WHERE draft_id=?",(now(),draft_id))
    c.execute("DELETE FROM ticket_draft_images WHERE draft_id=?",(draft_id,))
    c.execute("COMMIT"); raise ApiError(410,"draft_expired","Ticket draft expired; create a new ticket")
   log=None; stored_size=0
   if draft["log_upload_id"]:
    log,stored_size=verified_log_upload(c,did,draft["log_upload_id"])
    if log["stored_sha256"]!=draft["log_sha256"] or log["sha256"]!=draft["log_source_sha256"]:
     c.execute("ROLLBACK"); raise ApiError(409,"draft_log_changed","Verified log attachment metadata changed after the draft was saved")
   tid=str(uuid.uuid4()); aid=str(uuid.uuid4()); stamp=now()
   ticket_key="draft:"+draft_id
   request_hash=hashlib.sha256((draft_id+"|"+(draft["request_hash"] or "")).encode()).hexdigest()
   c.execute(
    "INSERT INTO tickets(ticket_id,device_id,idempotency_key,request_hash,title,status,app_version,device_json,created_at,updated_at) "
    "VALUES(?,?,?,?,?,'queued',?,?,?,?)",
    (tid,did,ticket_key,request_hash,draft["title"],draft["app_version"],draft["device_json"],stamp,stamp)
   )
   c.execute("INSERT INTO ticket_messages VALUES(?,?,?,?,?,?)",(str(uuid.uuid4()),tid,"user","note",redact(draft["note"]),stamp))
   c.execute("INSERT INTO ticket_attempts(attempt_id,ticket_id,attempt_number,status,created_at) VALUES(?,?,1,'queued',?)",(aid,tid,stamp))
   image_rows=c.execute("SELECT * FROM ticket_draft_images WHERE draft_id=? ORDER BY created_at",(draft_id,)).fetchall()
   image_results=[]
   for image in image_rows:
    c.execute("INSERT INTO ticket_images(image_id,ticket_id,attempt_id,filename,content_type,sha256,size_bytes,data,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
     (image["image_id"],tid,aid,image["filename"],image["content_type"],image["sha256"],image["size_bytes"],image["data"],stamp))
    meta=json.dumps({"image_id":image["image_id"],"filename":image["filename"],"content_type":image["content_type"],
     "size_bytes":image["size_bytes"],"sha256":image["sha256"]},ensure_ascii=False)
    c.execute("INSERT INTO ticket_artifacts(artifact_id,ticket_id,attempt_id,kind,url,metadata_json,created_at) VALUES(?,?,?,'image',NULL,?,?)",
     (str(uuid.uuid4()),tid,aid,meta,stamp))
    image_results.append({"image_id":image["image_id"],"filename":image["filename"],"content_type":image["content_type"],"size_bytes":image["size_bytes"]})
   if log:
    attachment_id=str(uuid.uuid4())
    c.execute("INSERT INTO ticket_log_attachments(attachment_id,ticket_id,upload_id,local_date,source_sha256,stored_sha256,stored_size_bytes,uncompressed_size_bytes,stored_uncompressed_size_bytes,accepted_events,attached_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
     (attachment_id,tid,log["upload_id"],log["local_date"],log["sha256"],log["stored_sha256"],stored_size,log["uncompressed_size"],log["stored_uncompressed_size"],log["accepted_events"],stamp))
    meta=json.dumps({"artifact_type":"diagnostic_log","attachment_id":attachment_id,"upload_id":log["upload_id"],"local_date":log["local_date"],
     "filename":log["filename"],"content_type":"application/gzip","sha256":log["stored_sha256"],
     "source_sha256":log["sha256"],"compressed_bytes":stored_size,
     "source_uncompressed_bytes":log["uncompressed_size"],
     "stored_uncompressed_bytes":log["stored_uncompressed_size"],
     "accepted_events":log["accepted_events"],"verified":True},ensure_ascii=False)
    c.execute("INSERT INTO ticket_artifacts(artifact_id,ticket_id,attempt_id,kind,url,metadata_json,created_at) VALUES(?,?,?,'other',NULL,?,?)",
     (str(uuid.uuid4()),tid,aid,meta,stamp))
   add_event(c,tid,"ticket_queued","Ticket submitted from a saved draft and queued for the VM worker",aid,
    payload={"source":"draft","draft_id":draft_id,"log_attached":bool(log),"log_verified":bool(log),
     "log_upload_id":log["upload_id"] if log else None,"local_date":log["local_date"] if log else None,
     "image_count":len(image_results)})
   c.execute("UPDATE ticket_drafts SET status='submitted',submitted_ticket_id=?,updated_at=? WHERE draft_id=? AND status='draft'",(tid,stamp,draft_id))
   c.execute("DELETE FROM ticket_draft_images WHERE draft_id=?",(draft_id,))
   c.execute("COMMIT")
   return self.out(201,{"ticket":{"ticket_id":tid,"title":draft["title"],"status":"queued","app_version":draft["app_version"],"created_at":stamp},
    "attempt_id":aid,"images":image_results,"draft_id":draft_id,"log_attachment":({
     "upload_id":log["upload_id"],"local_date":log["local_date"],"sha256":log["stored_sha256"],
     "compressed_bytes":stored_size,"accepted_events":log["accepted_events"],"verified":True} if log else None),
    "worker_enabled":worker_alive()})
  except Exception:
   if c.in_transaction: c.execute("ROLLBACK")
   raise
  finally: c.close()

 def discard_draft(self,draft_id,did):
  c=db()
  try:
   c.execute("BEGIN IMMEDIATE")
   draft=owned_draft(c,draft_id,did)
   if draft["status"]=="submitted":
    c.execute("ROLLBACK"); raise ApiError(409,"draft_already_submitted","A submitted draft cannot be discarded")
   stamp=now()
   c.execute("UPDATE ticket_drafts SET status='discarded',updated_at=? WHERE draft_id=?",(stamp,draft_id))
   c.execute("DELETE FROM ticket_draft_images WHERE draft_id=?",(draft_id,))
   c.execute("COMMIT")
   return self.out(200,{"draft_id":draft_id,"status":"discarded"})
  except Exception:
   if c.in_transaction: c.execute("ROLLBACK")
   raise
  finally: c.close()

 def create(self,did,raw,data,fields=None,files=None):
  src=fields if fields is not None else data
  note=src.get("note"); app=src.get("app_version"); snap=src.get("log_snapshot","")
  if not isinstance(note,str) or not note.strip() or len(note)>8000: raise ApiError(400,"invalid_note","note is required, max 8000 characters")
  if not isinstance(app,str) or not app or len(app)>100: raise ApiError(400,"invalid_app_version","app_version is required")
  if isinstance(snap,(dict,list)): snap=json.dumps(snap,ensure_ascii=False)
  if not isinstance(snap,str) or len(snap)>MAX_LOG: raise ApiError(413,"log_snapshot_too_large","log_snapshot max is 430000 characters")
  dev=src.get("device",{})
  if isinstance(dev,str):
   try: dev=json.loads(dev)
   except Exception: dev={}
  dev=redact(dev)
  if not isinstance(dev,dict): raise ApiError(400,"invalid_device","device must be object")
  idem=self.headers.get("Idempotency-Key","")
  if not idem or len(idem)>200: raise ApiError(400,"idempotency_key_required","Idempotency-Key required")
  digest=hashlib.sha256(raw).hexdigest(); created=now(); tid=str(uuid.uuid4()); aid=str(uuid.uuid4())
  title=next((x.strip() for x in note.splitlines() if x.strip()),"TV Kumanda destek")[:160]
  c=db()
  try:
   c.execute("BEGIN IMMEDIATE")
   old=c.execute("SELECT ticket_id,request_hash FROM tickets WHERE device_id=? AND idempotency_key=?",(did,idem)).fetchone()
   if old:
    c.execute("ROLLBACK")
    if old["request_hash"]!=digest: raise ApiError(409,"idempotency_conflict","Idempotency key reused with different body")
    row=c.execute("SELECT ticket_id,title,status,created_at FROM tickets WHERE ticket_id=?",(old["ticket_id"],)).fetchone()
    return self.out(200,{"ticket":dict(row),"idempotent_replay":True})
   c.execute("INSERT INTO tickets(ticket_id,device_id,idempotency_key,request_hash,title,status,app_version,device_json,created_at,updated_at) VALUES(?,?,?,?,?,'queued',?,?,?,?)",(tid,did,idem,digest,title,app,json.dumps(dev,ensure_ascii=False),created,created))
   c.execute("INSERT INTO ticket_messages VALUES(?,?,?,?,?,?)",(str(uuid.uuid4()),tid,"user","note",redact(note),created))
   if snap: c.execute("INSERT INTO ticket_messages VALUES(?,?,?,?,?,?)",(str(uuid.uuid4()),tid,"user","diagnostic_snapshot",redact(snap),created))
   c.execute("INSERT INTO ticket_attempts(attempt_id,ticket_id,attempt_number,status,created_at) VALUES(?,?,1,'queued',?)",(aid,tid,created))
   add_event(c,tid,"ticket_queued","Ticket accepted and queued for the VM worker",aid,payload={"app_version":app})
   images=[]
   for f in files or []:
    if len(images)>=MAX_IMAGES: break
    name=f.get("filename"); ctype=f.get("content_type"); blob=f.get("payload",f.get("data"))
    if not isinstance(name,str) or not name: continue
    if ctype not in IMAGE_CONTENT_TYPES: raise ApiError(415,"unsupported_image_type","Only PNG, JPEG, WebP and GIF images are accepted")
    if not isinstance(blob,(bytes,bytearray)) or len(blob)>MAX_IMAGE_BYTES: raise ApiError(413,"image_too_large","Image max size is 2 MiB")
    iid=str(uuid.uuid4())
    c.execute("INSERT INTO ticket_images(image_id,ticket_id,attempt_id,filename,content_type,sha256,size_bytes,data,created_at) VALUES(?,?,?,?,?,?,?,?,?)",(iid,tid,aid,name,ctype,hashlib.sha256(bytes(blob)).hexdigest(),len(blob),bytes(blob),created))
    c.execute("INSERT INTO ticket_artifacts(artifact_id,ticket_id,attempt_id,kind,url,metadata_json,created_at) VALUES(?,?,?,'image',NULL,?,?)",(str(uuid.uuid4()),tid,aid,json.dumps({"image_id":iid,"filename":name,"content_type":ctype,"size_bytes":len(blob)},ensure_ascii=False),created))
    images.append({"image_id":iid,"ticket_id":tid,"filename":name,"content_type":ctype,"size_bytes":len(blob),"created_at":created})
   c.execute("COMMIT")
   return self.out(201,{"ticket":{"ticket_id":tid,"title":title,"status":"queued","app_version":app,"created_at":created},"attempt_id":aid,"images":images,"worker_enabled":worker_alive()})
  except Exception:
   if c.in_transaction: c.execute("ROLLBACK")
   raise
  finally: c.close()
 def reply(self,tid,action,did,data):
  note=data.get("note"); idem=self.headers.get("Idempotency-Key","")
  if not isinstance(note,str) or not note.strip() or len(note)>8000 or not idem or len(idem)>200: raise ApiError(400,"invalid_reply","note and Idempotency-Key required")
  c=db()
  try:
   c.execute("BEGIN IMMEDIATE"); ticket=owned(c,tid,did)
   old=c.execute("SELECT attempt_id FROM ticket_attempts WHERE ticket_id=? AND request_key=?",(tid,idem)).fetchone()
   if old:
    c.execute("COMMIT"); return self.out(202,{"ticket_id":tid,"attempt_id":old["attempt_id"],"idempotent_replay":True})
   if ticket["status"] not in {"needs_user","unanswered","failed"}: raise ApiError(409,"ticket_not_retryable","Ticket must be needs_user, unanswered, or failed")
   num=c.execute("SELECT COALESCE(MAX(attempt_number),0)+1 FROM ticket_attempts WHERE ticket_id=?",(tid,)).fetchone()[0]
   aid=str(uuid.uuid4()); created=now()
   c.execute("INSERT INTO ticket_messages VALUES(?,?,?,?,?,?)",(str(uuid.uuid4()),tid,"user","reply",redact(note),created))
   c.execute("INSERT INTO ticket_attempts(attempt_id,ticket_id,attempt_number,status,request_key,created_at) VALUES(?,?,?,'queued',?,?)",(aid,tid,num,idem,created))
   c.execute("UPDATE tickets SET status='queued',updated_at=? WHERE ticket_id=?",(created,tid))
   add_event(c,tid,"attempt_queued","Reply saved and new attempt queued",aid,payload={"attempt_number":num})
   c.execute("COMMIT")
   return self.out(202,{"ticket_id":tid,"attempt_id":aid,"attempt_number":num,"status":"queued","worker_enabled":worker_alive()})
  except Exception:
   if c.in_transaction: c.execute("ROLLBACK")
   raise
  finally: c.close()
 def cancel(self,tid,did):
  c=db()
  try:
   c.execute("BEGIN IMMEDIATE"); ticket=owned(c,tid,did)
   if ticket["status"] in HISTORY:
    c.execute("COMMIT"); return self.out(200,{"ticket_id":tid,"status":ticket["status"],"already_terminal":True})
   stamp=now()
   c.execute("UPDATE tickets SET status='cancelled',updated_at=? WHERE ticket_id=?",(stamp,tid))
   c.execute("UPDATE ticket_attempts SET status='cancelled',ended_at=? WHERE ticket_id=? AND status='queued'",(stamp,tid))
   add_event(c,tid,"ticket_cancelled","Cancellation recorded")
   c.execute("COMMIT"); return self.out(200,{"ticket_id":tid,"status":"cancelled"})
  except Exception:
   if c.in_transaction: c.execute("ROLLBACK")
   raise
  finally: c.close()

class Server(ThreadingHTTPServer):
 daemon_threads=True
 allow_reuse_address=True

def main():
 migrate()
 try: cleanup_expired_log_uploads()
 except Exception: logger.exception("initial log upload cleanup failed")
 threading.Thread(target=log_upload_cleanup_loop,name="ticket-log-upload-cleanup",daemon=True).start()
 s=Server((HOST,PORT),Handler)
 logger.info("listening on %s:%d; qoder worker disabled",HOST,PORT)
 try: s.serve_forever(poll_interval=.5)
 finally: s.server_close()

if __name__=="__main__": main()
