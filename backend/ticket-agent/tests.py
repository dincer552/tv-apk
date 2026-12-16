import base64, hashlib, json, sys, tempfile, threading, time, unittest, urllib.error, urllib.request, uuid
from pathlib import Path
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

sys.path.insert(0,str(Path(__file__).resolve().parent))
import main
import backup
import worker
import ai_gateway

class ApiTests(unittest.TestCase):
 def setUp(self):
  self.temp=tempfile.TemporaryDirectory()
  main.DB=Path(self.temp.name)/"tickets.sqlite3"
  ai_gateway.DB=main.DB
  ai_gateway.CONFIG_PATH=Path(self.temp.name)/"ai-gateway.json"
  main.migrate()
  self.ai_password="test-only-ai-gateway-passphrase"
  ai_gateway.write_password_config(self.ai_password)
  self.key=ec.generate_private_key(ec.SECP256R1())
  pub=self.key.public_key().public_bytes(serialization.Encoding.PEM,serialization.PublicFormat.SubjectPublicKeyInfo).decode()
  self.device_id=str(uuid.uuid4())
  issued=ai_gateway.authenticate({
   "password":self.ai_password,"device_id":self.device_id,
   "label":"test device","public_key_pem":pub
  },"127.0.0.1")
  self.access_token=issued["access_token"]
  self.srv=main.Server(("127.0.0.1",0),main.Handler)
  self.thread=threading.Thread(target=self.srv.serve_forever,daemon=True); self.thread.start()
  self.base="http://127.0.0.1:%d"%self.srv.server_address[1]
 def tearDown(self):
  self.srv.shutdown(); self.srv.server_close(); self.thread.join(timeout=2); self.temp.cleanup()
 def call(self,method,path,data=None,key=None,auth=True,nonce=None):
  body=b"" if data is None else json.dumps(data,separators=(",",":")).encode()
  req=urllib.request.Request(self.base+path,data=body if method=="POST" else None,method=method)
  req.add_header("Content-Length",str(len(body))) if method=="POST" else None
  if key: req.add_header("Idempotency-Key",key)
  if auth:
   ts=str(int(time.time())); n=nonce or str(uuid.uuid4())
   canonical=f"{method}\n{path}\n{ts}\n{n}\n{hashlib.sha256(body).hexdigest()}".encode()
   sig=self.key.sign(canonical,ec.ECDSA(hashes.SHA256()))
   req.add_header("X-Device-ID",self.device_id); req.add_header("X-Device-Timestamp",ts)
   req.add_header("X-Device-Nonce",n); req.add_header("X-Device-Signature",base64.urlsafe_b64encode(sig).decode().rstrip("="))
   req.add_header("Authorization","Bearer "+self.access_token)
  try:
   with urllib.request.urlopen(req,timeout=3) as r: return r.status,json.loads(r.read())
  except urllib.error.HTTPError as e: return e.code,json.loads(e.read())
 def create(self,key="create-key"):
  return self.call("POST","/v1/tickets",{"note":"Wi-Fi reconnect failure","app_version":"1.2.3","device":{"model":"Pixel","pairing_token":"should-not-store"},"log_snapshot":"Authorization: Bearer supersecret\nnormal log"},key)
 def test_multipart_ticket_image_is_persisted_and_downloadable(self):
  boundary="ticket-image-test-boundary"
  image=b"\x89PNG\r\n\x1a\nsmall-test-image"
  chunks=[
   f"--{boundary}\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\nScreenshot upload test".encode(),
   f"--{boundary}\r\nContent-Disposition: form-data; name=\"app_version\"\r\n\r\n1.2.3".encode(),
   f"--{boundary}\r\nContent-Disposition: form-data; name=\"device\"\r\n\r\n{{\"model\":\"Test\"}}".encode(),
   f"--{boundary}\r\nContent-Disposition: form-data; name=\"image[]\"; filename=\"screen.png\"\r\nContent-Type: image/png\r\n\r\n".encode()+image,
   f"--{boundary}--\r\n".encode()
  ]
  body=b"\r\n".join(chunks)
  req=urllib.request.Request(self.base+"/v1/tickets",data=body,method="POST")
  req.add_header("Content-Type","multipart/form-data; boundary="+boundary)
  req.add_header("Idempotency-Key","image-test-key")
  ts=str(int(time.time())); nonce=str(uuid.uuid4())
  canonical=f"POST\n/v1/tickets\n{ts}\n{nonce}\n{hashlib.sha256(body).hexdigest()}".encode()
  signature=self.key.sign(canonical,ec.ECDSA(hashes.SHA256()))
  req.add_header("X-Device-ID",self.device_id)
  req.add_header("X-Device-Timestamp",ts)
  req.add_header("X-Device-Nonce",nonce)
  req.add_header("X-Device-Signature",base64.urlsafe_b64encode(signature).decode().rstrip("="))
  req.add_header("Authorization","Bearer "+self.access_token)
  with urllib.request.urlopen(req,timeout=5) as response:
   self.assertEqual(response.status,201)
   created=json.loads(response.read())
  self.assertEqual(len(created["images"]),1)
  ticket_id=created["ticket"]["ticket_id"]; image_id=created["images"][0]["image_id"]
  c=main.db()
  row=c.execute("SELECT data,content_type,filename FROM ticket_images WHERE image_id=? AND ticket_id=?",(image_id,ticket_id)).fetchone()
  c.close()
  self.assertIsNotNone(row)
  self.assertEqual(bytes(row["data"]),image)
  self.assertEqual(row["content_type"],"image/png")
  self.assertEqual(row["filename"],"screen.png")
  status,detail=self.call("GET","/v1/tickets/"+ticket_id)
  self.assertEqual(status,200)
  self.assertTrue(any(item["kind"]=="image" for item in detail["artifacts"]))

 def test_create_idempotency_active_list_and_redaction(self):
  status,a=self.create(); self.assertEqual(status,201); tid=a["ticket"]["ticket_id"]
  status,b=self.create(); self.assertEqual(status,200); self.assertEqual(b["ticket"]["ticket_id"],tid)
  status,items=self.call("GET","/v1/tickets?status=active")
  self.assertEqual(status,200); self.assertEqual(items["total"],1)
  status,detail=self.call("GET","/v1/tickets/"+tid)
  self.assertEqual(status,200); self.assertEqual(len(detail["attempts"]),1)
  snapshot=[m["body"] for m in detail["messages"] if m["kind"]=="diagnostic_snapshot"][0]
  self.assertNotIn("supersecret",snapshot); self.assertIn("<redacted>",snapshot)
  self.assertEqual(json.loads(detail["ticket"]["device_json"]),{"model":"Pixel","pairing_token":"<redacted>"})
 def test_idempotency_key_conflict(self):
  self.create()
  status,_=self.call("POST","/v1/tickets",{"note":"different","app_version":"1"},"create-key")
  self.assertEqual(status,409)
 def test_reply_creates_message_and_attempt(self):
  _,created=self.create(); tid=created["ticket"]["ticket_id"]
  c=main.db(); c.execute("UPDATE tickets SET status='failed' WHERE ticket_id=?",(tid,)); c.close()
  status,r=self.call("POST",f"/v1/tickets/{tid}/reply",{"note":"Please retry with this clue"},"retry-1")
  self.assertEqual(status,202); self.assertEqual(r["attempt_number"],2)
  status,d=self.call("GET","/v1/tickets/"+tid)
  self.assertEqual(len(d["attempts"]),2); self.assertEqual(d["messages"][-1]["kind"],"reply")
 def test_incremental_events_and_cancel_history(self):
  _,created=self.create(); tid=created["ticket"]["ticket_id"]
  status,ev=self.call("GET",f"/v1/tickets/{tid}/events?after=0")
  self.assertEqual(status,200); self.assertEqual(len(ev["items"]),1)
  status,can=self.call("POST",f"/v1/tickets/{tid}/cancel",{})
  self.assertEqual(status,200); self.assertEqual(can["status"],"cancelled")
  status,history=self.call("GET","/v1/tickets?status=history")
  self.assertEqual(history["total"],1)
  status,ev2=self.call("GET",f"/v1/tickets/{tid}/events?after={ev['items'][0]['event_id']}")
  self.assertEqual(len(ev2["items"]),1)
 def test_legacy_pin_route_accepts_only_previously_issued_codes(self):
  pem=self.key.public_key().public_bytes(serialization.Encoding.PEM,serialization.PublicFormat.SubjectPublicKeyInfo).decode()
  status,result=self.call("POST","/v1/devices/enroll",{
   "device_id":str(uuid.uuid4()),"label":"legacy-transition","public_key_pem":pem,"enrollment_code":"123456"
  },auth=False)
  self.assertEqual(status,410)
  self.assertEqual(result["error"]["code"],"legacy_enrollment_disabled")
 def test_unauthorized_and_replay_rejected(self):
  status,_=self.call("GET","/v1/tickets",auth=False); self.assertEqual(status,401)
  nonce=str(uuid.uuid4())
  status,_=self.call("GET","/v1/tickets",nonce=nonce); self.assertEqual(status,200)
  status,_=self.call("GET","/v1/tickets",nonce=nonce); self.assertEqual(status,401)
 def test_device_scope_is_enforced(self):
  c=main.db(); c.execute("UPDATE ticket_devices SET permissions_json=? WHERE device_id=?",('["tickets:read"]',self.device_id)); c.close()
  self.assertEqual(self.call("GET","/v1/tickets")[0],200)
  status,_=self.call("POST","/v1/tickets",{"note":"scope test","app_version":"1"},"scope-key")
  self.assertEqual(status,403)
 def test_restart_keeps_records(self):
  _,created=self.create(); tid=created["ticket"]["ticket_id"]
  self.srv.shutdown(); self.srv.server_close(); self.thread.join(timeout=2)
  self.srv=main.Server(("127.0.0.1",0),main.Handler)
  self.thread=threading.Thread(target=self.srv.serve_forever,daemon=True); self.thread.start()
  self.base="http://127.0.0.1:%d"%self.srv.server_address[1]
  status,d=self.call("GET","/v1/tickets/"+tid)
  self.assertEqual(status,200); self.assertEqual(d["ticket"]["ticket_id"],tid)
 def test_ai_password_accepts_ten_characters_and_rejects_nine(self):
  ten="A1b2C3d4E5"
  ai_gateway.write_password_config(ten)
  self.assertTrue(ai_gateway.password_configured())
  stored=ai_gateway._load_password_hash()
  self.assertTrue(ai_gateway._verify_password(ten,stored))
  with self.assertRaises(ValueError):
   ai_gateway.write_password_config("A1b2C3d4")

 def test_ai_password_login_issues_device_bound_session(self):
  new_key=ec.generate_private_key(ec.SECP256R1())
  new_pem=new_key.public_key().public_bytes(serialization.Encoding.PEM,serialization.PublicFormat.SubjectPublicKeyInfo).decode()
  payload={"password":"wrong-password","device_id":str(uuid.uuid4()),"label":"second device","public_key_pem":new_pem}
  status,bad=self.call("POST","/v1/ai/auth",payload,auth=False)
  self.assertEqual(status,401); self.assertEqual(bad["error"]["code"],"ai_login_failed")
  payload["password"]=self.ai_password
  status,good=self.call("POST","/v1/ai/auth",payload,auth=False)
  self.assertEqual(status,200); self.assertIn("access_token",good)
  self.assertEqual(good["expires_in"],12*60*60)
  self.assertTrue(ai_gateway.validate_session(good["access_token"],payload["device_id"]))
  self.assertFalse(ai_gateway.validate_session(good["access_token"],self.device_id))
  c=main.db()
  device=c.execute("SELECT permissions_json,account_id FROM ticket_devices WHERE device_id=?",(payload["device_id"],)).fetchone()
  self.assertIsNotNone(device); self.assertIsNone(device["account_id"])
  self.assertIn("tickets:create",device["permissions_json"])
  c.close()

 def test_ai_logout_revokes_session(self):
  status,result=self.call("POST","/v1/ai/logout",{})
  self.assertEqual(status,200); self.assertTrue(result["ok"])
  self.assertFalse(ai_gateway.validate_session(self.access_token,self.device_id))
  status,_=self.call("GET","/v1/tickets")
  self.assertEqual(status,401)

 def test_changing_shared_password_revokes_all_existing_sessions(self):
  self.assertTrue(ai_gateway.validate_session(self.access_token,self.device_id))
  new_password="new-shared-ai-passphrase-for-tests"
  ai_gateway.write_password_config(new_password)
  self.assertFalse(ai_gateway.validate_session(self.access_token,self.device_id))
  status,_=self.call("GET","/v1/tickets")
  self.assertEqual(status,401)
  self.assertNotIn(new_password,ai_gateway.CONFIG_PATH.read_text(encoding="utf-8"))
  pub=self.key.public_key().public_bytes(serialization.Encoding.PEM,serialization.PublicFormat.SubjectPublicKeyInfo).decode()
  login=self.call("POST","/v1/ai/auth",{
   "password":new_password,"device_id":self.device_id,"label":"test device","public_key_pem":pub
  },auth=False)
  self.assertEqual(login[0],200)
  self.assertTrue(ai_gateway.validate_session(login[1]["access_token"],self.device_id))

 def test_old_portal_and_device_link_routes_are_disabled(self):
  status,body=self.call("GET","/v1/portal/session",auth=False)
  self.assertEqual(status,410); self.assertEqual(body["error"]["code"],"legacy_enrollment_disabled")
  status,body=self.call("POST","/v1/device-links",{},auth=False)
  self.assertEqual(status,410); self.assertEqual(body["error"]["code"],"legacy_enrollment_disabled")

 def test_backup_restore(self):
  self.create()
  dest=Path(self.temp.name)/"backups"
  b=backup.make_backup(main.DB,dest)
  self.assertFalse(Path(str(b)+"-wal").exists()); self.assertFalse(Path(str(b)+"-shm").exists())
  restored=Path(self.temp.name)/"restored.sqlite3"
  backup.restore(b,restored)
  c=__import__("sqlite3").connect(restored)
  self.assertEqual(c.execute("select count(*) from tickets").fetchone()[0],1)
  self.assertEqual(c.execute("pragma integrity_check").fetchone()[0],"ok"); c.close()
 def test_health_ready_openapi(self):
  self.assertEqual(self.call("GET","/v1/health",auth=False)[0],200)
  self.assertEqual(self.call("GET","/v1/ready",auth=False)[0],200)
  status,spec=self.call("GET","/openapi.json",auth=False)
  self.assertEqual(status,200); self.assertIn("/v1/tickets/{id}/events",spec["paths"])
  self.assertIn("/v1/ai/auth",spec["paths"])

 def test_ticket_detail_exposes_only_recorded_workflow_evidence(self):
  status,created=self.create("workflow-read-key")
  self.assertEqual(status,201)
  tid=created["ticket"]["ticket_id"]
  status,detail=self.call("GET","/v1/tickets/"+tid)
  self.assertEqual(status,200)
  self.assertEqual([x["status"] for x in detail["workflow"]],["pending"]*4)
  aid=detail["attempts"][0]["attempt_id"]
  self.assertTrue(worker.set_workflow_stage(tid,aid,"code","verified","Main commit verified",{"commit_sha":"a"*40}))
  self.assertFalse(worker.set_workflow_stage(tid,aid,"code","verified","Main commit verified",{"commit_sha":"a"*40}))
  status,detail=self.call("GET","/v1/tickets/"+tid)
  self.assertEqual(status,200)
  self.assertEqual(detail["workflow"][0]["status"],"verified")
  self.assertEqual(detail["workflow"][1]["status"],"pending")

 def test_no_code_change_fails_ticket_and_blocks_all_publication_stages(self):
  status,created=self.create("workflow-no-diff-key")
  self.assertEqual(status,201)
  tid=created["ticket"]["ticket_id"]
  status,detail=self.call("GET","/v1/tickets/"+tid)
  aid=detail["attempts"][0]["attempt_id"]
  worker.set_final(tid,aid,"failed","Qoder did not produce a tracked or untracked code change.",branch="main",exit_code=0)
  status,detail=self.call("GET","/v1/tickets/"+tid)
  self.assertEqual(status,200)
  self.assertEqual(detail["ticket"]["status"],"failed")
  self.assertEqual([x["status"] for x in detail["workflow"]],["failed","blocked","blocked","blocked"])
  self.assertNotEqual(detail["ticket"]["status"],"resolved")

class WorkerStreamTests(unittest.TestCase):
 def setUp(self):
  self.temp=tempfile.TemporaryDirectory()
  main.DB=Path(self.temp.name)/"tickets.sqlite3"
  main.migrate()
  self.tid=str(uuid.uuid4()); self.aid=str(uuid.uuid4())
  c=main.db()
  c.execute("INSERT INTO ticket_devices(device_id,public_key_pem,label,created_at) VALUES(?,?,?,?)",
            ("stream-test-device","test-key","stream-test",main.now()))
  c.execute("INSERT INTO tickets(ticket_id,device_id,idempotency_key,request_hash,title,status,app_version,device_json,created_at,updated_at) VALUES(?,?,?,?,?,'running',?,'{}',?,?)",
            (self.tid,"stream-test-device","stream-key","hash","stream test","test",main.now(),main.now()))
  c.execute("INSERT INTO ticket_attempts(attempt_id,ticket_id,attempt_number,status,created_at) VALUES(?,?,1,'running',?)",
            (self.aid,self.tid,main.now()))
  c.close()
  self.state={"records":0,"malformed":0,"events":0,"tests":[],"final_status":None,"final_summary":"","final_report_saved":False}
 def tearDown(self):
  self.temp.cleanup()

 def test_ticket_images_are_materialized_for_qoder_and_git_ignored(self):
  image=b"\x89PNG\r\n\x1a\nworker-image-test"
  c=main.db()
  c.execute("INSERT INTO ticket_images(image_id,ticket_id,attempt_id,filename,content_type,sha256,size_bytes,data,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
            (str(uuid.uuid4()),self.tid,self.aid,"screen.png","image/png",__import__("hashlib").sha256(image).hexdigest(),len(image),image,main.now()))
  c.close()
  workspace=Path(self.temp.name)/"workspace"
  (workspace/".git"/"info").mkdir(parents=True)
  (workspace/".git"/"info"/"exclude").write_text("# ignore local files\n",encoding="utf-8")
  written=worker.materialize_ticket_images(workspace,self.tid)
  self.assertEqual(len(written),1)
  image_path=workspace/written[0]["path"]
  self.assertEqual(image_path.read_bytes(),image)
  self.assertIn(".ticket-attachments/",(workspace/".git"/"info"/"exclude").read_text(encoding="utf-8"))
  self.assertEqual(worker.get_ticket_images(self.tid)[0]["filename"],"screen.png")

 def test_tool_arguments_and_results_are_not_persisted(self):
  record={"type":"assistant","message":{"content":[{"type":"tool_use","name":"Bash","input":{"command":"echo GITHUB_PAT_EXAMPLE_SUPER_SECRET","timeout":30}}]}}
  worker.store_stream_line(json.dumps(record),self.tid,self.aid,self.state)
  record={"type":"user","message":{"content":[{"type":"tool_result","is_error":False,"content":[{"type":"text","text":"raw tool output that must not be stored"}]}]}}
  worker.store_stream_line(json.dumps(record),self.tid,self.aid,self.state)
  c=main.db()
  rows=[dict(x) for x in c.execute("SELECT type,message,payload_redacted FROM ticket_events WHERE ticket_id=?",(self.tid,))]
  c.close()
  joined=json.dumps(rows)
  self.assertIn("Bash",joined)
  self.assertNotIn("GITHUB_PAT_EXAMPLE_SUPER_SECRET",joined)
  self.assertNotIn("raw tool output",joined)
  payload=json.loads(rows[0]["payload_redacted"])
  self.assertEqual(payload["input_fields"],["command","timeout"])
  self.assertFalse(json.loads(rows[1]["payload_redacted"])["is_error"])

 def test_assistant_progress_redacts_tokens(self):
  record={"type":"assistant","message":{"content":[{"type":"text","text":"Updated module. Authorization: Bearer ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 and token=exampleSecretValue"}]}}
  worker.store_stream_line(json.dumps(record),self.tid,self.aid,self.state)
  c=main.db(); row=c.execute("SELECT message FROM ticket_events WHERE ticket_id=?",(self.tid,)).fetchone(); c.close()
  self.assertNotIn("ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789",row["message"])
  self.assertNotIn("exampleSecretValue",row["message"])
  self.assertIn("<redacted>",row["message"])

 def test_final_report_and_test_claims_are_persisted_as_unverified(self):
  report={"status":"completed","summary":"Dosya güncellendi","tests":["unit tests: passed"]}
  text="TICKET_RESULT="+json.dumps(report,ensure_ascii=False)
  record={"type":"assistant","message":{"content":[{"type":"text","text":text}]}}
  worker.store_stream_line(json.dumps(record),self.tid,self.aid,self.state)
  self.assertEqual(self.state["final_status"],"completed")
  self.assertEqual(self.state["tests"],["unit tests: passed"])
  c=main.db(); row=c.execute("SELECT payload_redacted FROM ticket_events WHERE ticket_id=? AND type='qoder_test_reported'",(self.tid,)).fetchone(); c.close()
  self.assertIsNotNone(row)
  payload=json.loads(row["payload_redacted"])
  self.assertEqual(payload["source"],"qoder")
  self.assertFalse(payload["verified_by_worker"])

 def test_result_record_and_malformed_stream_are_bounded(self):
  record={"type":"result","subtype":"success","is_error":False,"num_turns":2,"duration_ms":1200,"result":"FINISHED"}
  worker.store_stream_line(json.dumps(record),self.tid,self.aid,self.state)
  worker.store_stream_line("[not-json raw secret must be discarded]",self.tid,self.aid,self.state)
  self.assertEqual(self.state["records"],1)
  self.assertEqual(self.state["malformed"],1)
  c=main.db(); rows=[dict(x) for x in c.execute("SELECT type,message,payload_redacted FROM ticket_events WHERE ticket_id=?",(self.tid,))]; c.close()
  self.assertIn("qoder_execution_finished",[x["type"] for x in rows])
  self.assertNotIn("raw secret",json.dumps(rows))

 def test_worker_recovery_requeues_interrupted_attempt_once(self):
  c=main.db()
  c.execute("UPDATE tickets SET status='running' WHERE ticket_id=?",(self.tid,))
  c.execute("UPDATE ticket_attempts SET status='running',started_at=? WHERE attempt_id=?",(main.now(),self.aid))
  c.close()
  worker.recover()
  worker.recover()
  c=main.db()
  ticket=c.execute("SELECT status FROM tickets WHERE ticket_id=?",(self.tid,)).fetchone()[0]
  attempt=c.execute("SELECT status FROM ticket_attempts WHERE attempt_id=?",(self.aid,)).fetchone()[0]
  count=c.execute("SELECT count(*) FROM ticket_events WHERE ticket_id=? AND type='worker_recovered'",(self.tid,)).fetchone()[0]
  c.close()
  self.assertEqual(ticket,"queued"); self.assertEqual(attempt,"queued"); self.assertEqual(count,1)

 def test_finish_cancelled_marks_running_ticket_and_attempt(self):
  worker.finish_cancelled(self.tid,self.aid)
  c=main.db()
  ticket=c.execute("SELECT status FROM tickets WHERE ticket_id=?",(self.tid,)).fetchone()[0]
  attempt=c.execute("SELECT status FROM ticket_attempts WHERE attempt_id=?",(self.aid,)).fetchone()[0]
  count=c.execute("SELECT count(*) FROM ticket_events WHERE ticket_id=? AND type='qoder_cancelled'",(self.tid,)).fetchone()[0]
  c.close()
  self.assertEqual(ticket,"cancelled")
  self.assertEqual(attempt,"cancelled")
  self.assertEqual(count,1)



class ReleaseMonitorTests(unittest.TestCase):
 def setUp(self):
  self.temp=tempfile.TemporaryDirectory()
  main.DB=Path(self.temp.name)/"tickets.sqlite3"
  main.migrate()
  self.tid=str(uuid.uuid4()); self.aid=str(uuid.uuid4())
  c=main.db()
  c.execute("INSERT INTO ticket_devices(device_id,public_key_pem,label,created_at) VALUES(?,?,?,?)",
            ("release-test-device","test-key","release-test",main.now()))
  c.execute("INSERT INTO tickets(ticket_id,device_id,idempotency_key,request_hash,title,status,app_version,device_json,created_at,updated_at) VALUES(?,?,?,?,?,'validating',?,'{}',?,?)",
            (self.tid,"release-test-device","release-key","hash","release monitor test","1.0.157",main.now(),main.now()))
  c.execute("INSERT INTO ticket_attempts(attempt_id,ticket_id,attempt_number,status,created_at) VALUES(?,?,1,'needs_user',?)",
            (self.aid,self.tid,main.now()))
  c.execute("INSERT INTO ticket_artifacts(artifact_id,ticket_id,attempt_id,kind,commit_sha,metadata_json,created_at) VALUES(?,?,?,?,?,?,?)",
            (str(uuid.uuid4()),self.tid,self.aid,"commit","a"*40,
             json.dumps({"branch":"main","publish_mode":"direct_main","published_url":"https://github.com/dincer552/tv-apk/commit/"+"a"*40}),
             main.now()))
  c.close()

 def tearDown(self):
  self.temp.cleanup()

 def catalog(self):
  return [{"id":"tv-remote","packageName":"com.dincer552.tvremote",
           "repository":"dincer552/tv-apk","assetName":"tv-remote.apk"}]

 def release(self,tag="v1.0.160",digest="a"*64):
  return {"tag_name":tag,"draft":False,"prerelease":False,
          "html_url":"https://github.com/dincer552/tv-apk/releases/tag/"+tag,
          "published_at":"2026-12-13T18:00:00Z",
          "assets":[{"name":"tv-remote.apk",
                     "browser_download_url":"https://github.com/dincer552/tv-apk/releases/download/"+tag+"/tv-remote.apk",
                     "digest":"sha256:"+digest}]}

 def test_store_release_uses_real_catalog_repository_asset_tag_and_digest(self):
  info=worker.validate_store_release(self.catalog(),self.release(),160)
  self.assertIsNotNone(info)
  self.assertEqual(info["version_code"],160)
  self.assertEqual(info["version_name"],"1.0.160")
  self.assertEqual(info["asset_name"],"tv-remote.apk")
  self.assertEqual(info["sha256"],"a"*64)

 def test_store_release_rejects_wrong_asset_or_mapping_or_missing_digest(self):
  wrong=self.catalog(); wrong[0]["repository"]="someone/else"
  self.assertIsNone(worker.validate_store_release(wrong,self.release(),160))
  release=self.release(); release["assets"][0]["name"]="tv-remote-debug.apk"
  self.assertIsNone(worker.validate_store_release(self.catalog(),release,160))
  release=self.release(digest="")
  self.assertIsNone(worker.validate_store_release(self.catalog(),release,160))
  self.assertIsNone(worker.validate_store_release(self.catalog(),self.release("v1.0.159"),160))

 def test_claim_waits_until_current_main_release_is_verified(self):
  c=main.db()
  queued_tid=str(uuid.uuid4()); queued_aid=str(uuid.uuid4())
  c.execute("INSERT INTO tickets(ticket_id,device_id,idempotency_key,request_hash,title,status,app_version,device_json,created_at,updated_at) VALUES(?,?,?,?,?,'queued',?,'{}',?,?)",
            (queued_tid,"release-test-device","queued-key","queued-hash","next ticket","1.0.165",main.now(),main.now()))
  c.execute("INSERT INTO ticket_attempts(attempt_id,ticket_id,attempt_number,status,created_at) VALUES(?,?,1,'queued',?)",
            (queued_aid,queued_tid,main.now()))
  c.close()
  self.assertIsNone(worker.claim())

 def add_verified_stages(self):
  for key in worker.WORKFLOW_STAGE_KEYS:
   worker.set_workflow_stage(self.tid,self.aid,key,"verified",key+" verified",{"test_evidence":True})

 def test_resolve_ticket_rejects_release_without_all_stage_evidence(self):
  info=worker.validate_store_release(self.catalog(),self.release(),160)
  run={"id":1234,"run_number":160,"event":"push","head_branch":"main",
       "head_sha":"a"*40,"html_url":"https://github.com/dincer552/tv-apk/actions/runs/1234"}
  self.assertFalse(worker.resolve_ticket_from_release(self.tid,self.aid,"main","a"*40,run,info))
  c=main.db()
  ticket=c.execute("SELECT status FROM tickets WHERE ticket_id=?",(self.tid,)).fetchone()
  c.close()
  self.assertEqual(ticket["status"],"validating")

 def test_workflow_step_status_requires_completed_success_job_and_step(self):
  jobs=[{"name":"Build and validate TV Remote","status":"completed","conclusion":"success",
         "steps":[{"name":"Unit tests and APK builds","status":"completed","conclusion":"success"}]}]
  self.assertEqual(worker.workflow_step_status("completed",jobs,"Build and validate TV Remote","Unit tests and APK builds"),"verified")
  jobs[0]["steps"][0]["conclusion"]="failure"
  self.assertEqual(worker.workflow_step_status("completed",jobs,"Build and validate TV Remote","Unit tests and APK builds"),"failed")
  jobs[0]["steps"][0]["conclusion"]="skipped"
  self.assertEqual(worker.workflow_step_status("completed",jobs,"Build and validate TV Remote","Unit tests and APK builds"),"blocked")
  self.assertEqual(worker.workflow_step_status("in_progress",[], "Build and validate TV Remote","Unit tests and APK builds"),"pending")

 def test_resolve_ticket_only_after_store_release_is_verified(self):
  info=worker.validate_store_release(self.catalog(),self.release(),160)
  run={"id":1234,"run_number":160,"event":"push","head_branch":"main",
       "head_sha":"a"*40,"html_url":"https://github.com/dincer552/tv-apk/actions/runs/1234"}
  self.add_verified_stages()
  changed=worker.resolve_ticket_from_release(self.tid,self.aid,"main","a"*40,run,info)
  self.assertTrue(changed)
  c=main.db()
  ticket=c.execute("SELECT status FROM tickets WHERE ticket_id=?",(self.tid,)).fetchone()
  attempt=c.execute("SELECT status FROM ticket_attempts WHERE attempt_id=?",(self.aid,)).fetchone()
  artifact=c.execute("SELECT url,apk_sha256,metadata_json FROM ticket_artifacts WHERE ticket_id=? AND kind='release'",(self.tid,)).fetchone()
  event=c.execute("SELECT count(*) FROM ticket_events WHERE ticket_id=? AND type='store_release_verified'",(self.tid,)).fetchone()[0]
  c.close()
  self.assertEqual(ticket["status"],"resolved")
  self.assertEqual(attempt["status"],"resolved")
  self.assertEqual(artifact["apk_sha256"],"a"*64)
  self.assertIn("tv-remote.apk",artifact["url"])
  self.assertEqual(event,1)

if __name__=="__main__": unittest.main(verbosity=2)
