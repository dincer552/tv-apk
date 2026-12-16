import base64, hashlib, ipaddress, json, logging, os, re, sqlite3, time, uuid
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
MAX_TICKET_BODY=6*1024*1024
MAX_IMAGE_BYTES=2*1024*1024
MAX_IMAGES=4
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
  return {str(k)[:100]:("<redacted>" if re.search(r"(?i)(token|password|secret|api[_-]?key|authorization|cookie|pairing)",str(k)) else redact(v)) for k,v in list(x.items())[:200]}
 if isinstance(x,list): return [redact(v) for v in x[:1000]]
 if isinstance(x,str):
  s=x[:MAX_LOG]
  s=re.sub(r"(?i)(authorization\s*[:=]\s*)(?:bearer\s+)?[^\s,;]+",lambda m:m.group(1)+"<redacted>",s); s=re.sub(r"(?i)(bearer\s+)[^\s,;]+",lambda m:m.group(1)+"<redacted>",s); s=re.sub(r"(?i)(token|password|passwd|api[_-]?key|secret|pairing[_-]?(?:token|code))(\s*[=:]\s*)[^\s,;}]+",lambda m:m.group(1)+m.group(2)+"<redacted>",s); s=re.sub(r"(?i)([?&](?:token|api_key|key|pairing_code)=)[^&#\s]+",lambda m:m.group(1)+"<redacted>",s)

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
   b=self.body(); p=urlsplit(self.path)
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
   scope=("tickets:create" if p.path=="/v1/tickets" else "tickets:reply" if p.path.endswith("/reply") else "tickets:cancel" if p.path.endswith("/cancel") else "tickets:read")
   did=auth(self,b,scope)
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
 s=Server((HOST,PORT),Handler)
 logger.info("listening on %s:%d; qoder worker disabled",HOST,PORT)
 try: s.serve_forever(poll_interval=.5)
 finally: s.server_close()

if __name__=="__main__": main()
