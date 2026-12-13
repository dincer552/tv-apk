import fcntl, json, os, re, signal, sqlite3, subprocess, sys, time, uuid, shutil, socket, selectors, traceback
from pathlib import Path
sys.path.insert(0, "/opt/tv-ticket-agent")
from main import add_event, now, redact, db

REPO_URL = "https://github.com/dincer552/tv-apk.git"
WORK_ROOT = Path("/var/lib/tv-ticket-agent/workspaces")
QODER_CLIENT = "/opt/tv-ticket-agent/qoder_runner_client.py"
HEARTBEAT = Path("/var/lib/tv-ticket-agent/worker.heartbeat")
LOG_ROOT = Path("/var/log/tv-ticket-agent")
MAX_RUNTIME = 45 * 60
STOP = False
CURRENT = None

def log(msg): print(now(), msg, flush=True)

def event(tid, aid, kind, message, level="info", payload=None):
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  add_event(c,tid,kind,message,aid,level,payload or {})
  c.execute("UPDATE tickets SET updated_at=? WHERE ticket_id=?",(now(),tid))
  c.execute("COMMIT")
 finally: c.close()

MAX_STREAM_LINE = 262_144
MAX_STREAM_EVENTS = 120

def qoder_workspace_acl(workspace, grant):
 qoder="tv-ticket-qoder"
 if grant:
  subprocess.run(["/usr/bin/setfacl","-m","u:"+qoder+":--x","/var/lib/tv-ticket-agent"],check=True,
                 stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=10)
  subprocess.run(["/usr/bin/setfacl","-m","u:"+qoder+":--x",str(WORK_ROOT)],check=True,
                 stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=10)
  subprocess.run(["/usr/bin/setfacl","-R","-m","u:"+qoder+":rwX",str(workspace)],check=True,
                 stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=30)
  subprocess.run(["/usr/bin/setfacl","-m","d:u:"+qoder+":rwX",str(workspace)],check=True,
                 stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=10)
  return
 if Path(workspace).exists():
  subprocess.run(["/usr/bin/setfacl","-R","-x","u:"+qoder,str(workspace)],
                 stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=30,check=False)
  for current,dirs,files in os.walk(workspace,followlinks=False):
   subprocess.run(["/usr/bin/setfacl","-x","d:u:"+qoder,current],
                  stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=5,check=False)
 subprocess.run(["/usr/bin/setfacl","-x","u:"+qoder,str(WORK_ROOT)],
                stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=10,check=False)
 subprocess.run(["/usr/bin/setfacl","-x","u:"+qoder,"/var/lib/tv-ticket-agent"],
                stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=10,check=False)

def safe_output_text(value, limit=1200):
 s = redact(str(value or ""))[:12000]
 s = re.sub(r"(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----", "<redacted-private-key>", s)
 s = re.sub(r"(?i)\b(?:gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9_-]{20,})\b", "<redacted-token>", s)
 s = re.sub(r"\beyJ[A-Za-z0-9_-]{12,}\.eyJ[A-Za-z0-9_-]{12,}\.[A-Za-z0-9_-]{12,}\b", "<redacted-jwt>", s)
 s = re.sub(r"(?i)(authorization\s*[:=]\s*(?:bearer\s+)?)[^\s,;]+", r"\1<redacted>", s)
 s = re.sub(r"(?i)(\b(?:password|passwd|token|secret|api[_-]?key|client[_-]?secret|access[_-]?key)\b\s*[:=]\s*['\"]?)[^\s,;'\"]+", r"\1<redacted>", s)
 s = re.sub(r"(https?://)[^:/\s]+:[^@\s]+@", r"\1<redacted>@", s)
 return s[:limit]

def parse_ticket_result(text):
 if not isinstance(text, str):
  return None
 for match in re.finditer(r"TICKET_RESULT\s*[:=]\s*(\{[^\r\n]*\})", text):
  try:
   obj=json.loads(match.group(1))
   if isinstance(obj,dict) and obj.get("status") in {"completed","needs_user","blocked"}:
    return obj
  except (ValueError,TypeError):
   continue
 return None

def normalize_stream_record(record):
 """Return only safe event metadata; never return tool arguments or tool output."""
 out=[]
 if not isinstance(record,dict):
  return out
 kind=str(record.get("type") or "")
 message=record.get("message")
 if kind=="assistant" and isinstance(message,dict):
  blocks=message.get("content",[])
  if isinstance(blocks,list):
   for block in blocks:
    if not isinstance(block,dict):
     continue
    btype=block.get("type")
    if btype=="tool_use":
     name=re.sub(r"[^A-Za-z0-9_.-]","",str(block.get("name") or "unknown"))[:60] or "unknown"
     inp=block.get("input") if isinstance(block.get("input"),dict) else {}
     fields=sorted(re.sub(r"[^A-Za-z0-9_.-]","",str(k))[:60] for k in inp.keys())[:30]
     out.append({"type":"qoder_tool_started","message":"Qoder tool started: "+name,
                 "payload":{"tool":name,"input_fields":fields}})
    elif btype=="text":
     text=block.get("text","")
     if isinstance(text,str) and text.strip():
      report=parse_ticket_result(text)
      if report is not None:
       summary=safe_output_text(report.get("summary",""),12000)
       tests=report.get("tests",[])
       clean_tests=[safe_output_text(x,400) for x in tests[:12] if isinstance(x,(str,int,float))] if isinstance(tests,list) else []
       out.append({"type":"qoder_final_report","message":"Qoder final report received",
                   "payload":{"status":report.get("status"),"summary":summary,"tests":clean_tests}})
      else:
       summary=safe_output_text(text,650)
       if summary.strip():
        out.append({"type":"qoder_progress","message":summary,
                    "payload":{"source":"assistant_text"}})
    # Deliberately ignore thinking blocks and arbitrary tool input/output content.
 elif kind=="user" and isinstance(message,dict):
  blocks=message.get("content",[])
  if isinstance(blocks,list):
   for block in blocks:
    if isinstance(block,dict) and block.get("type")=="tool_result":
     error=bool(block.get("is_error",False))
     content=block.get("content",[])
     count=0
     if isinstance(content,list):
      count=sum(len(str(x.get("text",""))) for x in content if isinstance(x,dict))
     out.append({"type":"qoder_tool_completed",
                 "message":"Qoder tool returned "+("an error" if error else "a result"),
                 "level":"warning" if error else "info",
                 "payload":{"is_error":error,"output_characters":min(count,1_000_000)}})
 elif kind=="result":
  err=bool(record.get("is_error",False))
  raw=record.get("result")
  if isinstance(raw,str):
   report=parse_ticket_result(raw)
   if report is not None:
    tests=report.get("tests",[])
    clean_tests=[safe_output_text(x,400) for x in tests[:12] if isinstance(x,(str,int,float))] if isinstance(tests,list) else []
    out.append({"type":"qoder_final_report","message":"Qoder final report received",
                "payload":{"status":report.get("status"),"summary":safe_output_text(report.get("summary",""),12000),"tests":clean_tests}})
  out.append({"type":"qoder_execution_finished",
              "message":"Qoder execution "+("reported an error" if err else "finished"),
              "level":"error" if err else "info",
              "payload":{"is_error":err,"num_turns":record.get("num_turns"),
                         "duration_ms":record.get("duration_ms")}})
 elif kind=="system" and record.get("subtype")=="init":
  out.append({"type":"qoder_session_started","message":"Qoder stream session initialized",
              "payload":{"protocol_version":record.get("protocol_version"),"qodercli_version":record.get("qodercli_version")}})
 return out

def store_stream_line(line, tid, aid, state):
 try:
  record=json.loads(line)
  if not isinstance(record,dict):
   raise ValueError("non_object_record")
 except (ValueError,TypeError):
  state["malformed"]+=1
  if line.startswith("[QODER_RUNNER_ERROR]") or line.startswith("[QODER_RUNNER_CLIENT_ERROR]"):
   code=re.sub(r"[^A-Za-z0-9_.-]","",line.split("]",1)[-1].strip())[:80]
   event(tid,aid,"qoder_runner_error","Qoder runner error: "+(code or "unknown"),"error",{"error_code":code or "unknown"})
  elif state["malformed"]==1:
   event(tid,aid,"qoder_stream_warning","Qoder returned a non-JSON stream line; raw output was discarded","warning")
  return
 state["records"]+=1
 for item in normalize_stream_record(record):
  if item["type"]=="qoder_final_report":
   payload=item.get("payload",{})
   state["final_status"]=payload.get("status")
   state["final_summary"]=payload.get("summary","")
   state["tests"]=payload.get("tests",[])
   if state.get("final_report_saved"):
    continue
   state["final_report_saved"]=True
   event(tid,aid,item["type"],item["message"],item.get("level","info"),payload)
   for test in state["tests"]:
    event(tid,aid,"qoder_test_reported","Qoder reported test: "+test[:350],"info",
          {"source":"qoder","verified_by_worker":False})
   continue
  if state["events"]>=MAX_STREAM_EVENTS:
   if not state.get("truncated"):
    state["truncated"]=True
    event(tid,aid,"qoder_stream_truncated","Further Qoder progress events were omitted after the safety limit","warning",
          {"limit":MAX_STREAM_EVENTS})
   continue
  event(tid,aid,item["type"],item["message"],item.get("level","info"),item.get("payload",{}))
  state["events"]+=1

def changed_files(workspace):
 result=[]
 for args in (["git","diff","--name-only","-z","HEAD"],
              ["git","ls-files","--others","--exclude-standard","-z"]):
  p=subprocess.run(args,cwd=workspace,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=20,check=True)
  for raw in p.stdout.decode("utf-8","replace").split("\0"):
   name=raw.strip()
   if name and name not in result:
    result.append(name[:500])
 return sorted(result)[:200]

def recover():
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  rows=c.execute("SELECT a.attempt_id,a.ticket_id FROM ticket_attempts a JOIN tickets t ON t.ticket_id=a.ticket_id WHERE a.status IN ('running','validating') AND t.status IN ('running','validating')").fetchall()
  for r in rows:
   c.execute("UPDATE ticket_attempts SET status='queued',started_at=NULL,ended_at=NULL WHERE attempt_id=?",(r["attempt_id"],))
   c.execute("UPDATE tickets SET status='queued',updated_at=? WHERE ticket_id=?",(now(),r["ticket_id"]))
   add_event(c,r["ticket_id"],"worker_recovered","VM restarted; interrupted attempt was re-queued",r["attempt_id"],"warning")
  c.execute("COMMIT")
  if rows: log("recovered %d attempts"%len(rows))
 finally: c.close()

def claim():
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  row=c.execute("""SELECT t.ticket_id,t.title,t.app_version,a.attempt_id,a.attempt_number
   FROM tickets t JOIN ticket_attempts a ON a.ticket_id=t.ticket_id
   WHERE t.status='queued' AND a.status='queued'
    AND a.attempt_number=(SELECT MAX(a2.attempt_number) FROM ticket_attempts a2 WHERE a2.ticket_id=t.ticket_id)
   ORDER BY t.created_at,a.attempt_number LIMIT 1""").fetchone()
  if not row:
   c.execute("COMMIT"); return None
  stamp=now()
  c.execute("UPDATE tickets SET status='running',updated_at=? WHERE ticket_id=? AND status='queued'",(stamp,row["ticket_id"]))
  c.execute("UPDATE ticket_attempts SET status='running',started_at=?,worker=? WHERE attempt_id=? AND status='queued'",(stamp,socket.gethostname(),row["attempt_id"]))
  add_event(c,row["ticket_id"],"qoder_started","Qoder started processing the ticket",row["attempt_id"],payload={"attempt_number":row["attempt_number"]})
  c.execute("COMMIT")
  return dict(row)
 except Exception:
  if c.in_transaction: c.execute("ROLLBACK")
  raise
 finally: c.close()

def get_messages(tid):
 c=db()
 try: return [dict(x) for x in c.execute("SELECT sender,kind,body FROM ticket_messages WHERE ticket_id=? ORDER BY rowid",(tid,))]
 finally: c.close()

def is_cancelled(tid):
 c=db()
 try:
  row=c.execute("SELECT status FROM tickets WHERE ticket_id=?",(tid,)).fetchone()
  return not row or row["status"]=="cancelled"
 finally: c.close()

def finish_cancelled(tid,aid):
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  t=now()
  c.execute("UPDATE ticket_attempts SET status='cancelled',ended_at=? WHERE attempt_id=? AND status IN ('running','queued')",(t,aid))
  add_event(c,tid,"qoder_cancelled","Qoder process stopped after ticket cancellation",aid,"warning")
  c.execute("UPDATE tickets SET status='cancelled',updated_at=? WHERE ticket_id=?",(t,tid))
  c.execute("COMMIT")
 finally: c.close()

def set_final(tid,aid,status,summary,branch=None,sha=None,workspace=None,exit_code=None,published_url=None,pr_number=None):
 c=db()
 try:
  c.execute("BEGIN IMMEDIATE")
  t=now()
  safe_summary=safe_output_text(summary,16000)
  c.execute("UPDATE ticket_attempts SET status=?,ended_at=?,result=?,branch=?,commit_sha=? WHERE attempt_id=?",(status,t,safe_summary,branch,sha,aid))
  c.execute("UPDATE tickets SET status=?,updated_at=? WHERE ticket_id=?",(status,t,tid))
  c.execute("INSERT INTO ticket_messages(message_id,ticket_id,sender,kind,body,created_at) VALUES(?,?,?,?,?,?)",
   (str(uuid.uuid4()),tid,"agent","result",safe_summary[:16000],t))
  if sha:
   c.execute("INSERT INTO ticket_artifacts(artifact_id,ticket_id,attempt_id,kind,commit_sha,metadata_json,created_at) VALUES(?,?,?,?,?,?,?)",
    (str(uuid.uuid4()),tid,aid,"commit",sha,json.dumps({"branch":branch,"local_only":not bool(published_url),"published_url":published_url,"pr_number":pr_number,"publication_status":"published" if published_url else "not_published","exit_code":exit_code}),t))
  add_event(c,tid,"ticket_"+status,"Qoder attempt finished with status "+status,aid,
   "warning" if status!="resolved" else "info",{"branch":branch,"commit_sha":sha,"workspace":workspace,"exit_code":exit_code})
  c.execute("COMMIT")
 finally: c.close()

def run_ticket(job):
 global CURRENT
 tid,aid=job["ticket_id"],job["attempt_id"]
 branch="ai/ticket-"+tid[:8]+"-attempt-"+str(job["attempt_number"])
 workspace=WORK_ROOT/aid
 if workspace.exists():
  shutil.rmtree(workspace)
 workspace.mkdir(parents=True,mode=0o750)
 event(tid,aid,"workspace_ready","Isolated tv-apk workspace is being prepared")
 try:
  clone=subprocess.run(["git","clone","--depth","1","--single-branch","--branch","main",REPO_URL,str(workspace)],
   stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=240)
 except subprocess.TimeoutExpired:
  set_final(tid,aid,"failed","Repository clone timed out after 240 seconds.",branch=branch,workspace=str(workspace),exit_code=124); return
 if clone.returncode:
  event(tid,aid,"repository_clone_failed","tv-apk repository clone failed","error",{"exit_code":clone.returncode})
  set_final(tid,aid,"failed","tv-apk repository clone failed; raw git output was discarded.",branch=branch,workspace=str(workspace),exit_code=clone.returncode); return
 subprocess.run(["git","config","user.name","TV Ticket Qoder"],cwd=workspace,check=True,timeout=10)
 subprocess.run(["git","config","user.email","tv-ticket-qoder@users.noreply.github.com"],cwd=workspace,check=True,timeout=10)
 subprocess.run(["git","switch","-c",branch],cwd=workspace,check=True,timeout=15)
 notes=get_messages(tid)
 note_text="\n\n".join("["+m["sender"]+"/"+m["kind"]+"]\n"+m["body"] for m in notes)
 prompt=f"""You are the implementation agent for dincer552/tv-apk.
Treat this as real engineering work, not a research report.
Rules:
- Work only within the current repository.
- Inspect relevant files, implement the task, and run lightweight relevant tests.
- Do not inspect parent directories, environment variables, user home, credential files, or unrelated repositories.
- Use Glob and Grep for repository search; do not call a Find tool. Available file/terminal tools are Glob, Grep, Read, Write, Edit and Bash.
- Do not use GitHub CLI, push, or create PRs yourself. A trusted Worker publisher will push your committed changes and open the PR after your work completes.
- Do not change signing/release workflows unless the ticket explicitly asks.
- GLOBAL RELEASE REQUIREMENT (applies to every user ticket, including short requests such as adding a button, moving a label, changing colors or showing a version): treat the user's note as a real implementation request. Complete the requested app/code change first; do not stop at advice or a plan. Then preserve compatibility with the existing release pipeline. The trusted Worker, not Qoder, commits and publishes the branch/PR. The GitHub PR CI must validate the exact head; the repository's verified Qoder-ticket automation may merge only after successful CI; the main-branch workflow must then build the new APK, sign it through the existing OIDC signer, verify package/version/signature/SHA-256 and publish a GitHub Release. Never claim the ticket is released merely because code was committed, a PR was opened, or CI passed.
- Every app ticket's final report must explicitly state the requested change, tests actually run, and that the downstream build/sign/release/store-update steps are pending external confirmation. Do not claim the ticket is resolved before the trusted release process confirms it. Do not modify version numbers manually: the existing build workflow assigns the release version. Do not weaken branch protections, CI, signer checks or auto-merge conditions to force a release.
- SIGNING FLOW (documented from the current .github/workflows/android-build.yml; preserve this exact existing central signer and do not create/copy keys): APP_VERSION_CODE is GitHub Actions run_number and APP_VERSION_NAME is 1.0.<run_number>. Build runs Gradle 8.11.1 with Temurin Java 17 and Android platform/build-tools 35.0.0; it executes testDebugUnitTest, assembleDebug and assembleRelease. The release package must be com.dincer552.tvremote and the debug package com.dincer552.tvremote.debug. The main-branch workflow uploads tv-remote-unsigned.apk as a short-retention artifact; PR runs validate/build but do not sign or publish. The release job runs only after validation on main (push/workflow_dispatch), with contents:write and id-token:write. It checks https://signer.dinceryuksek.com/health and requires both ok:true and oidc:true; obtains a GitHub OIDC token for audience socialworst-apk-signer; calls POST /v1/bootstrap with key_id=tv-remote and package_name=com.dincer552.tvremote; then POST /v1/sign with key_id=tv-remote and the unsigned APK. The persistent private signing key remains only in the central signer service; never download, print, copy or expose it to Qoder, Worker, repository or build runner. The returned APK is verified using Android apksigner verify --verbose and aapt badging must confirm package com.dincer552.tvremote and the expected versionCode. The current workflow publishes the signed binary as GitHub Release asset tv-remote.apk under tag/name v1.0.<run_number>, then uploads a signed artifact. Preserve this workflow unless a specific release defect is proven and tests cover the fix. Do not call bootstrap/sign endpoints manually from Qoder or use a second signer.
- MY APP STORE UPDATE FLOW (required downstream acceptance criteria for every app-code ticket): after the main build and central signing job succeeds, trusted publishing logic must obtain the exact signed tv-remote.apk from the successful GitHub Release (not the debug or unsigned artifact), verify the release tag, package name, versionCode/versionName, signing certificate identity and SHA-256, and then update the existing My App Store catalog using its already-deployed contract. Before implementing, inspect the actual deployed My App Store backend, its configuration/schema and the Android store client's current version-check/download implementation; identify the real catalog record/manifest fields, authentication method, hosting/download URL rules, minimum-supported-version behavior and cache/refresh behavior from source. Do not guess endpoint paths, JSON keys, tokens, repository names or database tables. Do not read or print secrets. Reuse the existing My App Store backend and client; do not create a parallel store, new download engine or new signing service.
- The catalog update must publish a coherent release record: app/package identifier, monotonically increasing versionCode, display versionName, exact signed APK download URL, SHA-256 of those exact APK bytes, file size, release notes/changelog and publication timestamp, using only fields that the existing store contract actually supports. Update the catalog atomically only after APK verification; retain the previous known-good release/rollback pointer until the new record is readable and verified. Make the new version visible through the same endpoint the installed Android client polls. If the store hosts APKs itself, upload the signed file through its existing storage path and verify the served bytes; if it uses GitHub Release URLs, use the actual asset URL and confirm the client can download it. Never point the catalog at an unsigned/debug APK or a temporary artifact URL.
- PHONE UPDATE ACCEPTANCE: verify the catalog's latest version from the public/client-facing API; confirm the returned versionCode is greater than the installed one and that the download URL returns the expected APK bytes; independently calculate SHA-256 and compare it with the catalog; ensure the Android client downloads in background, verifies SHA-256 before install, handles an interrupted/retried download, and presents Android's normal package-installer confirmation (do not claim silent installation unless the existing app/platform actually supports it). Verify the APK package/signing certificate is update-compatible with the installed app. Do not force an update or discard the previous release if any check fails.
- TICKET COMPLETION GATE: code implementation and PR CI are not a release. Do not mark a ticket resolved merely after PR merge, build success, signing success or GitHub Release creation. A trusted post-release publisher must confirm the My App Store catalog record is updated and readable, and the client-facing version/download/SHA-256 checks pass. If any store credential, API, storage access, signing verification or phone test is unavailable, record the exact stage as blocked/pending in SQLite and keep the ticket unresolved; never invent success. Qoder must not receive store credentials; only the trusted publisher may use narrowly scoped credentials.
- Do not claim tests passed unless you ran them and saw success.
- Keep changes focused and preserve all unrelated behavior.
- Do not create a git commit; the trusted Worker will validate, commit, and publish your changes after Qoder exits. Do not mark ticket resolved; CI/release validation is external.
- Do not report that GitHub access, push, or PR creation is unavailable; the trusted Worker handles publishing after your task. Report only code work and tests you actually performed. Never reveal hidden reasoning. Return a detailed Turkish user-facing summary.
At the end output exactly one valid JSON line in this shape:
TICKET_RESULT={{"status":"completed","summary":"short Turkish summary","tests":["test name and actual result"]}}
Choose status completed, needs_user or blocked. Use blocked only for a genuine blocker.
Ticket: {tid}
Attempt: {job["attempt_number"]}
Title: {job["title"]}
App version: {job["app_version"]}
User notes and diagnostics:
{note_text[:80000]}
"""
 env={"HOME":"/var/lib/tv-ticket-agent","PATH":"/usr/local/bin:/usr/bin:/bin","LANG":"C.UTF-8","LC_ALL":"C.UTF-8","TMPDIR":"/tmp"}
 qoder_workspace_acl(workspace,True)
 state={"records":0,"malformed":0,"events":0,"tests":[],"final_status":None,"final_summary":"","final_report_saved":False}
 proc=None
 try:
  event(tid,aid,"qoder_stream_started","Qoder started with structured stream-json output",
        payload={"format":"stream-json","max_runtime_seconds":MAX_RUNTIME})
  proc=subprocess.Popen(["/usr/bin/python3",QODER_CLIENT,"--task-id",aid,"--tool-mode","default"],
   cwd=workspace,env=env,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,
   bufsize=0,start_new_session=True)
  CURRENT=(tid,aid,proc.pid)
  try:
   proc.stdin.write(prompt.encode("utf-8")); proc.stdin.close()
  except (BrokenPipeError,OSError):
   try: proc.stdin.close()
   except OSError: pass
  selector=selectors.DefaultSelector()
  selector.register(proc.stdout,selectors.EVENT_READ)
  buffer=bytearray()
  eof=False
  started=time.monotonic()
  while not eof or proc.poll() is None:
   HEARTBEAT.touch()
   if is_cancelled(tid):
    try: os.killpg(proc.pid,signal.SIGTERM)
    except ProcessLookupError: pass
    try: proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
     try: os.killpg(proc.pid,signal.SIGKILL)
     except ProcessLookupError: pass
     try: proc.wait(timeout=5)
     except subprocess.TimeoutExpired: pass
    finish_cancelled(tid,aid)
    return
   if MAX_RUNTIME and time.monotonic()-started>MAX_RUNTIME:
    try: os.killpg(proc.pid,signal.SIGTERM)
    except ProcessLookupError: pass
    try: proc.wait(timeout=10)
    except subprocess.TimeoutExpired:
     try: os.killpg(proc.pid,signal.SIGKILL)
     except ProcessLookupError: pass
    event(tid,aid,"qoder_timeout","Qoder exceeded the 45-minute execution limit","error",
          {"timeout_seconds":MAX_RUNTIME})
    set_final(tid,aid,"failed","Qoder execution timed out after 45 minutes.",branch=branch,workspace=str(workspace),exit_code=124)
    return
   for key,_ in selector.select(timeout=0.5):
    chunk=os.read(key.fileobj.fileno(),32768)
    if not chunk:
     selector.unregister(key.fileobj); eof=True
     break
    buffer.extend(chunk)
    while b"\n" in buffer:
     raw,_,rest=buffer.partition(b"\n")
     buffer=bytearray(rest)
     if len(raw)>MAX_STREAM_LINE:
      state["malformed"]+=1
      if state["malformed"]==1:
       event(tid,aid,"qoder_stream_warning","Oversized Qoder stream record discarded","warning",
             {"max_line_bytes":MAX_STREAM_LINE})
      continue
     store_stream_line(raw.decode("utf-8","replace"),tid,aid,state)
    if len(buffer)>MAX_STREAM_LINE:
     buffer.clear(); state["malformed"]+=1
     event(tid,aid,"qoder_stream_warning","Oversized incomplete Qoder stream record discarded","warning",
           {"max_line_bytes":MAX_STREAM_LINE})
   if eof and proc.poll() is not None:
    break
  if buffer:
   store_stream_line(bytes(buffer).decode("utf-8","replace"),tid,aid,state)
  rc=proc.wait(timeout=12)
  CURRENT=None
 except Exception as exc:
  event(tid,aid,"qoder_worker_error","Qoder stream processing failed: "+type(exc).__name__,"error",
        {"error_type":type(exc).__name__})
  if proc is not None and proc.poll() is None:
   try: os.killpg(proc.pid,signal.SIGTERM)
   except ProcessLookupError: pass
   try: proc.wait(timeout=10)
   except subprocess.TimeoutExpired:
    try: os.killpg(proc.pid,signal.SIGKILL)
    except ProcessLookupError: pass
  set_final(tid,aid,"failed","Qoder stream processing failed ("+type(exc).__name__+").",
            branch=branch,workspace=str(workspace),exit_code=1)
  return
 finally:
  CURRENT=None
  qoder_workspace_acl(workspace,False)
 if is_cancelled(tid):
  finish_cancelled(tid,aid); return
 event(tid,aid,"qoder_stream_summary","Structured Qoder stream was collected",
       "warning" if state["malformed"] else "info",
       {"json_records":state["records"],"malformed_records":state["malformed"],
        "progress_events":state["events"],"reported_tests":len(state["tests"])})
 if rc!=0:
  event(tid,aid,"qoder_execution_failed","Qoder runner exited with a non-zero status","error",
        {"exit_code":rc,"json_records":state["records"]})
  set_final(tid,aid,"failed","Qoder runner exited with code "+str(rc)+"; raw output was discarded.",
            branch=branch,workspace=str(workspace),exit_code=rc); return
 if state["records"]==0:
  set_final(tid,aid,"failed","Qoder did not return valid stream-json records.",
            branch=branch,workspace=str(workspace),exit_code=rc); return
 if state.get("final_status")=="blocked":
  set_final(tid,aid,"failed",state.get("final_summary") or "Qoder reported a blocking issue.",
            branch=branch,workspace=str(workspace),exit_code=rc); return
 check=subprocess.run(["git","diff","--check"],cwd=workspace,stdout=subprocess.DEVNULL,
                      stderr=subprocess.DEVNULL,timeout=30)
 event(tid,aid,"worker_diff_check","Worker ran git diff --check",
       "info" if check.returncode==0 else "error",{"passed":check.returncode==0,"exit_code":check.returncode})
 if check.returncode:
  set_final(tid,aid,"failed","git diff --check failed; detailed raw output was discarded.",
            branch=branch,workspace=str(workspace),exit_code=check.returncode); return
 files=changed_files(workspace)
 dirty=subprocess.run(["git","status","--porcelain"],cwd=workspace,stdout=subprocess.PIPE,
                      stderr=subprocess.DEVNULL,text=True,timeout=20).stdout.strip()
 if not dirty or not files:
  set_final(tid,aid,"failed","Qoder did not produce a tracked or untracked code change.",
            branch=branch,workspace=str(workspace),exit_code=rc); return
 event(tid,aid,"qoder_files_changed","Qoder changed "+str(len(files))+" file(s)",
       payload={"files":files[:100],"count":len(files)})
 add=subprocess.run(["git","add","-A"],cwd=workspace,stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,timeout=30)
 if add.returncode:
  set_final(tid,aid,"failed","Git could not stage the task changes.",branch=branch,workspace=str(workspace),exit_code=add.returncode); return
 commit=subprocess.run(["git","commit","-m",f"AI ticket {tid[:8]} attempt {job['attempt_number']}"],
                       cwd=workspace,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=60)
 if commit.returncode:
  event(tid,aid,"git_commit_failed","Local git commit failed","error",{"exit_code":commit.returncode})
  set_final(tid,aid,"failed","Local git commit failed; raw command output was discarded.",
            branch=branch,workspace=str(workspace),exit_code=commit.returncode); return
 sha=subprocess.run(["git","rev-parse","HEAD"],cwd=workspace,stdout=subprocess.PIPE,
                     stderr=subprocess.DEVNULL,text=True,check=True,timeout=10).stdout.strip()
 event(tid,aid,"qoder_commit_created","Local commit created; GitHub publication is a separate trusted step",
       payload={"branch":branch,"commit_sha":sha,"files":files[:100],"file_count":len(files)})
 summary=safe_output_text(state.get("final_summary") or
           "Kod değişikliği commit edildi. PR/CI ve imzalı APK doğrulaması tamamlanmadan tiket çözüldü sayılmadı.",12000)
 if state["tests"]:
  summary+="\n\nQoder tarafından bildirilen testler (worker tarafından bağımsız doğrulanmadı):\n- "+" \n- ".join(state["tests"][:12])
 summary+="\n\nDal: "+branch+"\nCommit: "+sha
 # Publication is performed below by the trusted Worker publisher; do not emit stale permission warnings.
 try:
  import github_app
  if github_app.configured():
   gh_token=github_app.token()
   try:
    github_app.push(workspace,branch,gh_token)
    pr_url,pr_number=github_app.pr(gh_token,branch,"[AI] "+safe_output_text(job["title"],160),
      "## AI ticket\n"+tid+"\n\n"+summary+"\n\nCI ve imzalı release tamamlanmadan tiket çözüldü sayılmaz.")
   finally:
    gh_token=None
   event(tid,aid,"github_pr_created","GitHub branch pushed and pull request created",
         payload={"url":pr_url,"number":pr_number})
   summary+="\n\nGitHub'a gönderim: BAŞARILI\nPR: "+pr_url+"\nPR numarası: "+str(pr_number)+"\nCI: Otomatik kontrol başlatıldı. Kontroller başarılı olursa değişiklik ana sürüme otomatik alınır.\nAPK yayını: Ana sürümdeki Android derleme ve merkezi imzalama akışı tamamlandıktan sonra GitHub Releases\"te yeni sürüm oluşur. Bu mesaj APK'nın yayımlandığı anlamına gelmez."
  else:
   summary+="\nGitHub yayın durumu: YAPILAMADI (GitHub App yapılandırılmamış); değişiklik VM çalışma alanında korundu."
 except Exception as exc:
  event(tid,aid,"github_publish_failed","GitHub publication failed: "+type(exc).__name__,"warning",
        {"error_type":type(exc).__name__})
  summary+="\nGitHub yayın durumu: BAŞARISIZ ("+type(exc).__name__+"); değişiklik VM çalışma alanında korundu."
 final_status="needs_user"
 set_final(tid,aid,final_status,summary,branch=branch,sha=sha,workspace=str(workspace),exit_code=rc,published_url=pr_url if "pr_url" in locals() else None,pr_number=pr_number if "pr_number" in locals() else None)

def run():
 WORK_ROOT.mkdir(parents=True,exist_ok=True); LOG_ROOT.mkdir(parents=True,exist_ok=True)
 with open("/var/lib/tv-ticket-agent/worker.lock","w") as lock:
  fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
  recover()
  while not STOP:
   HEARTBEAT.touch()
   job=claim()
   if job:
    log("Starting ticket "+job["ticket_id"])
    try: run_ticket(job)
    except Exception as e:
     frames=traceback.extract_tb(e.__traceback__)
     frame=frames[-1] if frames else None
     where=(Path(frame.filename).name+":"+str(frame.lineno)+" in "+frame.name) if frame else "unknown location"
     log("Ticket worker error: "+type(e).__name__+" at "+where)
     try:
      event(job["ticket_id"],job["attempt_id"],"worker_exception","Worker failed at "+where,"error",
            {"error_type":type(e).__name__,"source":where})
      set_final(job["ticket_id"],job["attempt_id"],"failed","Worker error: "+type(e).__name__+" at "+where)
     except Exception: pass
   else: time.sleep(3)
   HEARTBEAT.touch()

def stop(signum,frame):
 global STOP
 STOP=True
 if CURRENT:
  try: os.killpg(CURRENT[2],signal.SIGTERM)
  except ProcessLookupError: pass

if __name__=="__main__":
 signal.signal(signal.SIGTERM,stop); signal.signal(signal.SIGINT,stop)
 run()
