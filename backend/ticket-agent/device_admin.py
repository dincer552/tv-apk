import argparse, json, os, sqlite3
from pathlib import Path
from datetime import datetime, timezone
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
 x=p.parse_args(); c=sqlite3.connect(DB)
 try:
  if x.cmd=="add":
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
