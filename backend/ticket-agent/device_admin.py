import argparse, hashlib, json, os, secrets, sqlite3
from pathlib import Path
from datetime import datetime, timezone, timedelta
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
DB=Path(os.environ.get("TV_TICKET_DB","/var/lib/tv-ticket-agent/tickets.sqlite3"))
SCOPES=["tickets:read","tickets:create","tickets:reply","tickets:cancel"]
def now(): return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00","Z")
def main():
 p=argparse.ArgumentParser(); sub=p.add_subparsers(dest="cmd",required=True)
 a=sub.add_parser("add"); a.add_argument("--device-id",required=True); a.add_argument("--label",default=""); a.add_argument("--public-key",required=True); a.add_argument("--scope",action="append",choices=SCOPES)
 r=sub.add_parser("revoke"); r.add_argument("--device-id",required=True)
 q=sub.add_parser("set-scopes"); q.add_argument("--device-id",required=True); q.add_argument("--scope",action="append",required=True,choices=SCOPES)
 e=sub.add_parser("issue-code"); e.add_argument("--label",default="TV Kumanda Android"); e.add_argument("--expires-minutes",type=int,default=1440)
 x=p.parse_args(); c=sqlite3.connect(DB)
 try:
  if x.cmd=="issue-code":
   if not 5<=x.expires_minutes<=10080: raise SystemExit("expires-minutes must be 5..10080")
   t=datetime.now(timezone.utc); exp=t+timedelta(minutes=x.expires_minutes)
   created=t.isoformat(timespec="milliseconds").replace("+00:00","Z")
   expires=exp.isoformat(timespec="milliseconds").replace("+00:00","Z")
   code=None
   for _ in range(20):
    candidate=f"{secrets.randbelow(1_000_000):06d}"
    cur=c.execute("INSERT OR IGNORE INTO ticket_enrollment_codes(code_hash,label,created_at,expires_at) VALUES(?,?,?,?)",
     (hashlib.sha256(candidate.encode()).hexdigest(),x.label[:120],created,expires))
    if cur.rowcount==1:
     code=candidate
     break
   if code is None: raise SystemExit("could not allocate a unique PIN; try again")
   c.commit(); print(code); print("expires_at="+expires)
  elif x.cmd=="add":
   pem=Path(x.public_key).read_text(encoding="utf-8"); key=serialization.load_pem_public_key(pem.encode())
   if not isinstance(key,ec.EllipticCurvePublicKey) or not isinstance(key.curve,ec.SECP256R1): raise SystemExit("Device key must be ECDSA P-256 PEM")
   c.execute("INSERT INTO ticket_devices(device_id,public_key_pem,label,created_at,permissions_json) VALUES(?,?,?,?,?)",
    (x.device_id,pem,x.label[:120],now(),json.dumps(sorted(set(x.scope or SCOPES)))))
   c.commit(); print("device enrolled")
  elif x.cmd=="revoke":
   cur=c.execute("UPDATE ticket_devices SET revoked_at=? WHERE device_id=? AND revoked_at IS NULL",(now(),x.device_id)); c.commit()
   print("device revoked" if cur.rowcount else "device not active")
  else:
   cur=c.execute("UPDATE ticket_devices SET permissions_json=? WHERE device_id=? AND revoked_at IS NULL",(json.dumps(sorted(set(x.scope))),x.device_id)); c.commit()
   print("permissions updated" if cur.rowcount else "device not active")
 finally: c.close()
if __name__=="__main__": main()
