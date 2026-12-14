import base64, hashlib, ipaddress, json, logging, os, re, sqlite3, time, uuid
from datetime import datetime, timezone, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
import portal_auth

ROOT=Path(__file__).resolve().parent
DB=Path(os.environ.get("TV_TICKET_DB","/var/lib/tv-ticket-agent/tickets.sqlite3"))
HOST=os.environ.get("TV_TICKET_HOST","127.0.0.1")
PORT=int(os.environ.get("TV_TICKET_PORT","8790"))
MAX_BODY=1_048_576
MAX_LOG=430_000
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

def auth(h,body,required_scope):
 did=h.headers.get("X-Device-ID",""); ts=h.headers.get("X-Device-Timestamp",""); nonce=h.headers.get("X-Device-Nonce",""); sig=h.headers.get("X-Device-Signature","")
 if not did or len(did)>100 or not ts.isdigit() or not nonce or len(nonce)>100 or not sig: raise ApiError(401,"device_auth_required","Device signature headers are required")
 if abs(int(time.time())-int(ts))>300: raise ApiError(401,"signature_expired","Timestamp outside allowed window")
 c=db()
 try:
  r=c.execute("SELECT d.public_key_pem,d.revoked_at,d.permissions_json,d.account_id,a.status AS account_status "
               "FROM ticket_devices d LEFT JOIN portal_accounts a ON a.user_id=d.account_id WHERE d.device_id=?",(did,)).fetchone()
 finally: c.close()
 if not r or r["revoked_at"]: raise ApiError(401,"device_not_authorized","Device is not active")
 if r["account_id"] and r["account_status"]!="approved":
  raise ApiError(403,"account_not_approved","Device owner's account is not approved")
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
   "schemas":{"CreateTicket":{"type":"object","required":["note","app_version"],"properties":{"note":{"type":"string","maxLength":8000},"app_version":{"type":"string","maxLength":100},"device":{"type":"object"},"log_snapshot":{"type":"string","maxLength":430000},"created_at_client":{"type":"string","format":"date-time"}}}}},
  "security":[{"deviceId":[],"timestamp":[],"nonce":[],"signature":[]}],
  "paths":{
   "/v1/devices/enroll":{"post":{"deprecated":True,"description":"Legacy compatibility for already-issued, unexpired enrollment codes only. New enrollment uses browser account approval.","responses":{"201":{"description":"Legacy device enrolled"},"401":{"description":"No valid previously issued code"}}}},
   "/v1/device-links":{"post":{"security":[],"requestBody":{"required":True,"content":{"application/json":{"schema":{"type":"object","required":["device_id","label","public_key_pem","poll_secret"],"properties":{"device_id":{"type":"string","format":"uuid"},"label":{"type":"string"},"public_key_pem":{"type":"string"},"poll_secret":{"type":"string"}}}}}},"responses":{"201":{"description":"Browser approval URL created"}}}},
   "/v1/device-links/{id}/status":{"get":{"security":[],"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string","format":"uuid"}},{"in":"header","name":"X-Device-Link-Secret","required":True,"schema":{"type":"string"}}],"responses":{"200":{"description":"pending, approved, rejected or expired"}}}},
   "/v1/portal/session":{"get":{"security":[],"responses":{"200":{"description":"Current browser account session and CSRF token"}}}},
   "/v1/portal/register":{"post":{"security":[],"responses":{"201":{"description":"Account created; admin approval required"}}}},
   "/v1/portal/login":{"post":{"security":[],"responses":{"200":{"description":"Browser session created"}}}},
   "/v1/portal/logout":{"post":{"security":[],"responses":{"200":{"description":"Browser session revoked"}}}},
   "/v1/portal/password":{"post":{"security":[],"responses":{"200":{"description":"Password changed"}}}},
   "/v1/portal/password-reset/request":{"post":{"security":[],"responses":{"200":{"description":"Password reset email requested"}}}},
   "/v1/portal/password-reset/confirm":{"post":{"security":[],"responses":{"200":{"description":"Password reset completed"}}}},
   "/v1/portal/admin/mail-config":{"get":{"security":[],"responses":{"200":{"description":"SMTP configuration status"}}},"post":{"security":[],"responses":{"200":{"description":"SMTP credentials validated and stored"}}}},
   "/v1/portal/admin/mail-config/bootstrap":{"post":{"security":[],"responses":{"200":{"description":"One-time SMTP bootstrap completed"}}}},
   "/v1/portal/admin/accounts":{"get":{"security":[],"responses":{"200":{"description":"Pending account approvals"}}},"post":{"security":[],"responses":{"200":{"description":"Account approved or rejected"}}}},
   "/v1/portal/device-links/{id}/approve":{"post":{"security":[],"responses":{"200":{"description":"Device enrolled to approved account"}}}},
   "/v1/health":{"get":{"security":[],"responses":{"200":{"description":"API and worker health"}}}},
   "/v1/ready":{"get":{"security":[],"responses":{"200":{"description":"Database ready"},"503":{"description":"Database unavailable"}}}},
   "/openapi.json":{"get":{"security":[],"responses":{"200":{"description":"OpenAPI 3.0.3"}}}},
   "/v1/tickets":{"post":{"parameters":[{"in":"header","name":"Idempotency-Key","required":True,"schema":{"type":"string"}}],"requestBody":{"required":True,"content":{"application/json":{"schema":{"$ref":"#/components/schemas/CreateTicket"}}}},"responses":{"201":{"description":"Created"},"200":{"description":"Idempotent replay"},"401":{"description":"Unauthorized"},"409":{"description":"Idempotency conflict"}}},"get":{"parameters":[{"in":"query","name":"status","schema":{"type":"string","enum":["active","history","queued","running","needs_user","validating","resolved","unanswered","failed","cancelled"]}},{"in":"query","name":"limit","schema":{"type":"integer","maximum":100}},{"in":"query","name":"offset","schema":{"type":"integer"}}],"responses":{"200":{"description":"Paginated own tickets"}}}},
   "/v1/tickets/{id}":{"get":{"parameters":[{"in":"path","name":"id","required":True,"schema":{"type":"string","format":"uuid"}}],"responses":{"200":{"description":"Ticket and histories"},"404":{"description":"Not found"}}}},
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
 def body(self):
  n=self.headers.get("Content-Length","")
  if not n.isdigit(): raise ApiError(411,"content_length_required","Content-Length required")
  if int(n)>1_048_576: raise ApiError(413,"request_too_large","Maximum request size is 1 MiB")
  return self.rfile.read(int(n))
 def do_GET(self):
  path=urlsplit(self.path)
  try:
   if portal_auth.handle_get(self,path): return
   if path.path=="/v1/health": return self.out(200,{"ok":True,"service":"tv-ticket-agent","worker_enabled":worker_alive()})
   if path.path=="/v1/ready":
    try: ok=ready(); return self.out(200 if ok else 503,{"ok":ok,"database":"ready" if ok else "not_ready"})
    except Exception: return self.out(503,{"ok":False,"database":"unavailable"})
   if path.path=="/openapi.json": return self.out(200,openapi())
   did=auth(self,b"","tickets:read")
   c=db()
   try:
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
    return self.out(200,{"ticket":ticket,"messages":messages,"attempts":attempts,"artifacts":artifacts})
   finally: c.close()
  except portal_auth.PortalError as e: portal_auth.handle_error(self,e)
  except ApiError as e: self.out(e.status,{"error":{"code":e.code,"message":e.message}})
  except (ValueError,sqlite3.Error): self.out(400,{"error":{"code":"invalid_request","message":"Invalid query or database request"}})
  except Exception: logger.exception("GET handler failure"); self.out(500,{"error":{"code":"internal_error","message":"Internal server error"}})
 def do_POST(self):
  try:
   b=self.body(); p=urlsplit(self.path)
   if portal_auth.handle_post(self,p,b): return
   if p.path=="/v1/devices/enroll":
    # Temporary compatibility: accept only previously issued, unexpired codes.
    # The issue-code admin command is removed; new devices use account approval.
    limit_enrollment_attempt(self)
    data=parse_body(b)
    return self.enroll(data)
   scope=("tickets:create" if p.path=="/v1/tickets" else "tickets:reply" if p.path.endswith("/reply") else "tickets:cancel" if p.path.endswith("/cancel") else "tickets:read")
   did=auth(self,b,scope); data=parse_body(b)
   if p.path=="/v1/tickets": return self.create(did,b,data)
   m=re.fullmatch(r"/v1/tickets/([0-9a-fA-F-]{36})/(reply|cancel)",p.path)
   if not m: return self.out(404,{"error":{"code":"not_found","message":"Route not found"}})
   return self.reply(*m.groups(),did,data) if m.group(2)=="reply" else self.cancel(m.group(1),did)
  except portal_auth.PortalError as e: portal_auth.handle_error(self,e)
  except ApiError as e: self.out(e.status,{"error":{"code":e.code,"message":e.message}})
  except (ValueError,sqlite3.Error): self.out(400,{"error":{"code":"invalid_request","message":"Invalid JSON or request"}})
  except Exception: logger.exception("POST handler failure"); self.out(500,{"error":{"code":"internal_error","message":"Internal server error"}})
 def enroll(self,data):
  device_id=data.get("device_id",""); label=data.get("label",""); pem=data.get("public_key_pem",""); code=data.get("enrollment_code","")
  if not isinstance(device_id,str) or not re.fullmatch(r"[0-9a-fA-F-]{36}",device_id): raise ApiError(400,"invalid_device_id","A UUID device_id is required")
  if not isinstance(label,str) or len(label)>120: raise ApiError(400,"invalid_label","Invalid device label")
  if not isinstance(code,str) or not (re.fullmatch(r"[0-9]{6}",code) or re.fullmatch(r"[A-Za-z0-9_-]{20,128}",code)):
   raise ApiError(400,"invalid_enrollment_code","Eşleştirme PIN'i 6 rakam olmalı.")
  if not isinstance(pem,str) or len(pem)>4096: raise ApiError(400,"invalid_public_key","A P-256 public key PEM is required")
  try:
   key=serialization.load_pem_public_key(pem.encode())
   if not isinstance(key,ec.EllipticCurvePublicKey) or not isinstance(key.curve,ec.SECP256R1): raise ValueError()
  except Exception: raise ApiError(400,"invalid_public_key","Public key must be ECDSA P-256")
  stamp=now(); code_hash=hashlib.sha256(code.encode()).hexdigest()
  c=db()
  try:
   c.execute("BEGIN IMMEDIATE")
   row=c.execute("SELECT code_hash FROM ticket_enrollment_codes WHERE code_hash=? AND consumed_at IS NULL AND expires_at>?",(code_hash,stamp)).fetchone()
   if not row: raise ApiError(401,"enrollment_code_rejected","PIN yanlış, süresi dolmuş veya daha önce kullanılmış. Yeni PIN üretin.")
   if c.execute("SELECT 1 FROM ticket_devices WHERE device_id=?",(device_id,)).fetchone(): raise ApiError(409,"device_already_registered","Device ID already exists")
   c.execute("UPDATE ticket_enrollment_codes SET consumed_at=? WHERE code_hash=?",(stamp,code_hash))
   c.execute("INSERT INTO ticket_devices(device_id,public_key_pem,label,created_at,permissions_json) VALUES(?,?,?,?,?)",
             (device_id,pem,label,stamp,json.dumps(["tickets:read","tickets:create","tickets:reply","tickets:cancel"])))
   c.execute("COMMIT")
   return self.out(201,{"ok":True,"device_id":device_id,"permissions":["tickets:read","tickets:create","tickets:reply","tickets:cancel"]})
  except Exception:
   if c.in_transaction: c.execute("ROLLBACK")
   raise
  finally: c.close()

 def create(self,did,raw,data):
  note=data.get("note"); app=data.get("app_version"); snap=data.get("log_snapshot","")
  if not isinstance(note,str) or not note.strip() or len(note)>8000: raise ApiError(400,"invalid_note","note is required, max 8000 characters")
  if not isinstance(app,str) or not app or len(app)>100: raise ApiError(400,"invalid_app_version","app_version is required")
  if isinstance(snap,(dict,list)): snap=json.dumps(snap,ensure_ascii=False)
  if not isinstance(snap,str) or len(snap)>MAX_LOG: raise ApiError(413,"log_snapshot_too_large","log_snapshot max is 430000 characters")
  dev=redact(data.get("device",{}))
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
   c.execute("COMMIT")
   return self.out(201,{"ticket":{"ticket_id":tid,"title":title,"status":"queued","app_version":app,"created_at":created},"attempt_id":aid,"worker_enabled":worker_alive()})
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
