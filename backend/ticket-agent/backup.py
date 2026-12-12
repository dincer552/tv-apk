import argparse, os, sqlite3
from datetime import datetime, timezone, timedelta
from pathlib import Path
DB=Path(os.environ.get("TV_TICKET_DB","/var/lib/tv-ticket-agent/tickets.sqlite3"))
BACKUPS=Path(os.environ.get("TV_TICKET_BACKUP_DIR","/var/backups/tv-ticket-agent"))
def make_backup(db=DB,destdir=BACKUPS):
 destdir.mkdir(parents=True,exist_ok=True)
 out=destdir/("tickets-"+datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")+".sqlite3")
 src=sqlite3.connect("file:"+str(db)+"?mode=ro",uri=True); dst=sqlite3.connect(out)
 try:
  src.backup(dst); result=dst.execute("PRAGMA integrity_check").fetchone()[0]; dst.commit(); dst.execute("PRAGMA journal_mode=DELETE").fetchone()
 finally: dst.close(); src.close()
 if result!="ok": out.unlink(missing_ok=True); raise RuntimeError("backup integrity check failed")
 ck=sqlite3.connect(db)
 try: ck.execute("PRAGMA wal_checkpoint(PASSIVE)")
 finally: ck.close()
 os.chmod(out,0o600)
 cutoff=datetime.now(timezone.utc)-timedelta(days=7)
 for f in destdir.glob("tickets-*.sqlite3"):
  if datetime.fromtimestamp(f.stat().st_mtime,timezone.utc)<cutoff: f.unlink()
 return out
def restore(source,target):
 source,target=Path(source),Path(target)
 if not source.is_file(): raise SystemExit("Backup source not found")
 if target.exists(): raise SystemExit("Refusing to overwrite target")
 target.parent.mkdir(parents=True,exist_ok=True)
 src=sqlite3.connect("file:"+str(source)+"?mode=ro",uri=True); dst=sqlite3.connect(target)
 try:
  src.backup(dst); result=dst.execute("PRAGMA integrity_check").fetchone()[0]
  if result!="ok": raise RuntimeError("restore integrity check failed")
 finally: dst.close(); src.close()
 os.chmod(target,0o600); print("restore verified without overwriting existing target")
def main():
 p=argparse.ArgumentParser(); sub=p.add_subparsers(dest="cmd",required=True)
 sub.add_parser("create")
 r=sub.add_parser("restore"); r.add_argument("--source",required=True); r.add_argument("--target",required=True)
 a=p.parse_args()
 if a.cmd=="create": print(make_backup())
 else: restore(a.source,a.target)
if __name__=="__main__": main()
