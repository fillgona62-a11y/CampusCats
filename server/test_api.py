"""HTTP contract regressions: cold start, same-frame constraints and reviewer corrections."""
import base64
import io
import json
import tempfile
import time
import unittest
from unittest.mock import patch
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path
from zipfile import ZipFile

from PIL import Image, ImageDraw

from app import App
from backup import backup
from catalog import connect
from test_registration_fixture import call_with_registration_fixture


class CatalogFlow(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.app = App(Path(folder.name),None)
        self.member = self.register("member@example.edu")
        self.reviewer = self.register("review@example.edu")
        with closing(connect(self.app.db_path)) as db, db:
            db.execute("UPDATE users SET role='reviewer' WHERE email='review@example.edu'")

    def call(self, path, payload=None, cookie="", expected=200):
        raw = json.dumps(payload).encode() if payload is not None else b""
        env = {"REQUEST_METHOD":"POST" if payload is not None else "GET","PATH_INFO":path,
               "wsgi.input":io.BytesIO(raw),"CONTENT_LENGTH":str(len(raw)),"CONTENT_TYPE":"application/json",
               "HTTP_COOKIE":cookie,"REMOTE_ADDR":"127.0.0.1","HTTP_HOST":"localhost"}
        reply = {}
        def start(status, headers):
            reply.update(code=int(status[:3]),headers=dict(headers))
        result = b"".join(call_with_registration_fixture(self.app, env, start))
        self.assertIn(reply["code"], expected if isinstance(expected, tuple) else (expected,), (path,result[:500]))
        body = json.loads(result) if "json" in reply["headers"]["Content-Type"] else result
        return body,reply["headers"]

    def register(self, email):
        body,headers = self.call("/api/register",{"email":email,"password":"testpass-123","nickname":"观察者"})
        return headers["Set-Cookie"].split(";")[0]

    def photo(self, nonce=0):
        image = Image.new("RGB",(300,180),"#724f3e")
        draw = ImageDraw.Draw(image)
        for i in range(0,300,10):
            draw.ellipse((i,20+(i+nonce)%14,i+18,150),fill="#e3a85b",outline="#272521",width=3)
        data = io.BytesIO()
        image.save(data,"PNG")
        return base64.b64encode(data.getvalue()).decode()

    def submit(self, photo, key, boxes=None, days_ago=0):
        time = (datetime.now(timezone.utc)-timedelta(days=days_ago)).isoformat()
        return {"request_id":key,"photo":photo,"area":"教学区","note":"观察记录","boxes":boxes or [[0,0,1,1]],
                "observed_at":time}

    def test_journal_lists_confirmed_sightings_and_keeps_favorites_private(self):
        first = self.call("/api/sightings", self.submit(self.photo(), "journal-first", days_ago=1), self.member)[0]["sightings"][0]
        cat = self.call(f"/api/review/{first['id']}", {"action":"new","name":"元宝","reason":"测试归档"}, self.reviewer)[0]["cat_id"]
        pending = self.call("/api/sightings", self.submit(self.photo(1), "journal-pending"), self.member)[0]["sightings"][0]
        entries = self.call("/api/journal")[0]
        self.assertEqual([row["id"] for row in entries["recent"]], [first["id"]])
        self.assertNotIn("favorite_ids", entries)
        self.assertNotIn("latitude", entries["recent"][0])
        self.call(f"/media/thumb/{pending['id']}.jpg", expected=404)
        self.call(f"/media/thumb/{first['id']}.jpg")

        favorite = f"/api/cats/{cat}/favorite"
        self.call(favorite, {"saved":True}, expected=401)
        for _ in range(2):
            self.call(favorite, {"saved":True}, self.reviewer)
        self.assertEqual(self.call("/api/journal", cookie=self.reviewer)[0]["favorite_ids"], [cat])
        self.assertIsNone(self.call("/api/journal", cookie=self.member)[0]["favorite"])
        self.assertFalse(self.call(f"/api/cats/{cat}", cookie=self.member)[0]["cat"]["saved"])
        self.call("/api/account/delete", {"password":"testpass-123"}, self.reviewer)
        with closing(connect(self.app.db_path)) as db:
            self.assertIsNone(db.execute("SELECT 1 FROM cat_favorites").fetchone())

    def test_community_voting_cutoff_and_first_public_name(self):
        topic = self.call("/api/sightings", dict(self.submit(self.photo(), "forum-upload"), community=True), self.member)[0]["community"][0]
        sid = topic["sighting_id"]
        self.assertEqual(topic["state"], "poll")
        self.call("/api/community", expected=401)
        self.assertEqual(self.call("/api/me", cookie=self.reviewer)[0]["community_inbox"], 1)
        self.call(f"/media/crop/{sid}.jpg", expected=404)
        self.call(f"/media/crop/{sid}.jpg", cookie=self.reviewer)
        vote = f"/api/community/{sid}/vote"
        self.call(vote, {"choice":"new"}, self.member)
        self.call(vote, {"choice":"unclear"}, self.member, 409)
        self.call(vote, {"choice":"new"}, self.reviewer)
        third = self.register("third@example.edu")
        self.call(vote, {"choice":"unclear"}, third)
        with closing(connect(self.app.db_path)) as db, db:
            db.execute("UPDATE community_topics SET closes=0 WHERE sighting_id=?", (sid,))
        self.call(vote, {"choice":"new"}, self.reviewer, 409)
        result = self.call("/api/community", cookie=self.member)[0]["topics"][0]
        self.assertEqual((result["state"], result["result"]), ("public_name", "new"))
        self.assertEqual(sum(o["votes"] for o in result["options"]), 3)
        self.assertEqual(self.call("/api/me", cookie=self.reviewer)[0]["community_inbox"], 1)
        name = f"/api/community/{sid}/name"
        def claim(attempt):
            cookie, proposed = attempt
            return cookie, self.call(name, {"name":proposed}, cookie, (200, 409))[0]
        with ThreadPoolExecutor(2) as pool:
            attempts = list(pool.map(claim, [(self.reviewer,"春卷"),(self.member,"栗子")]))
        winners = [(cookie, body["name"]) for cookie, body in attempts if "name" in body]
        self.assertEqual(len(winners), 1)
        winner, chosen = winners[0]
        self.assertEqual(self.call("/api/home")[0]["cats"][0]["name"], chosen)
        self.assertIn("校园寻猫员", {b["title"] for b in self.call("/api/me", cookie=self.member)[0]["badges"]})
        self.assertIn("猫名题签", {b["title"] for b in self.call("/api/me", cookie=winner)[0]["badges"]})

    def test_model_new_cat_reserves_naming_for_discoverer(self):
        for i in range(3):
            payload = self.submit(self.photo(i), "seed-"+str(i))
            sid = self.call("/api/sightings", payload, self.member)[0]["sightings"][0]["id"]
            self.call(f"/api/review/{sid}", {"action":"new","name":f"旧猫{i}","reason":"测试种子"}, self.reviewer)
        def distant(analysis, refs, **options):
            return [{"cat_id":1,"distance":.82}] if options.get("limit") == 3 else []
        with patch("community.calibration", return_value=(.3, 20, .04)), patch("community.rank_candidates", side_effect=distant), patch("cat_face.has_frontal_face", return_value=True):
            topic = self.call("/api/sightings", dict(self.submit(self.photo(6), "discovery"), community=True), self.member)[0]["community"][0]
        self.assertEqual(topic["state"], "private_name")
        sid = topic["sighting_id"]
        self.assertFalse(self.call("/api/community", cookie=self.reviewer)[0]["topics"])
        self.call(f"/api/community/{sid}/name", {"name":"抢名"}, self.reviewer, 403)
        self.call(f"/api/community/{sid}/name", {"name":"琴园"}, self.member)
        self.assertIn("琴园", {c["name"] for c in self.call("/api/home")[0]["cats"]})

    def test_joint_discovery_names_and_tied_poll_notifies_only_author(self):
        box = [0, 0, 1, 1]
        scan = {"evaluated": True, "cats": [{"box": box}]}
        cloud = {"source": "vlm", "is_cat": True, "coat": "橘白"}
        with patch("ai_vision.has_cloud_vlm", return_value=True), \
             patch("detector.inspect_image_subjects", return_value=scan), \
             patch("ai_vision.classify_cat_crop", return_value=cloud) as examine:
            payload = dict(self.submit(self.photo(), "joint-new"), cloud_photo=True)
            first, _ = self.call("/api/sightings", payload, self.member)
            repeated, _ = self.call("/api/sightings", payload, self.member)
            self.assertEqual(first, repeated)
            self.assertEqual(first["sightings"][0]["status"], "confirmed")
            self.assertEqual(first["community"][0]["state"], "private_name")
            self.assertGreater(first["community"][0]["distribution"]["new"], .60)
            cat_sighting = first["sightings"][0]["id"]
            self.call(f"/api/community/{cat_sighting}/name", {"name":"抢名"}, self.reviewer, 403)
            self.call(f"/api/community/{cat_sighting}/name", {"name":"秋梨"}, self.member)
            remote_calls = [call for call in examine.call_args_list if call.kwargs.get("allow_remote")]
            self.assertEqual(len(remote_calls), 1)

            before = int(time.time())
            posted, _ = self.call("/api/sightings", dict(self.submit(self.photo(1), "joint-tie"), cloud_photo=False), self.member)
            self.assertEqual([call for call in examine.call_args_list if call.kwargs.get("allow_remote")], remote_calls)
        sid = posted["sightings"][0]["id"]
        self.assertEqual(posted["community"][0]["state"], "poll")
        self.assertEqual(self.call("/api/review", cookie=self.reviewer)[0]["sightings"], [])
        board, _ = self.call("/api/community", cookie=self.reviewer)
        self.assertIn(board["topics"][0]["closes"] - before, (86400, 86401))
        self.call(f"/api/community/{sid}/vote", {"choice":"new"}, self.reviewer)
        self.call(f"/api/community/{sid}/vote", {"choice":"unclear"}, self.member)
        with closing(connect(self.app.db_path)) as db, db:
            db.execute("UPDATE community_topics SET closes=0 WHERE sighting_id=?", (sid,))
        self.call(f"/api/community/{sid}/vote", {"choice":"new"}, self.member, 409)
        result, _ = self.call("/api/me", cookie=self.member)
        self.assertEqual(next(s for s in result["sightings"] if s["id"] == sid)["status"], "rejected")
        self.assertIn("重拍", result["community_notifications"][0]["message"])
        self.assertEqual(self.call("/api/me", cookie=self.reviewer)[0]["community_notifications"], [])

    def test_cold_start_review_repeat_and_reunion(self):
        photo = self.photo()
        two_boxes = [[0,0,.5,1],[.5,0,.5,1]]
        preview,_ = self.call("/api/identify",{"photo":photo,"boxes":two_boxes},self.member)
        self.assertEqual(preview["reference_count"],0)
        self.assertEqual([r["candidates"] for r in preview["results"]],[[],[]])
        self.assertFalse(list(self.app.media.iterdir()))
        self.assertEqual(self.call("/api/home")[0]["stats"],{"cats":0,"active":0,"pending":0})

        submission = self.submit(photo,"same-request",two_boxes,days_ago=3)
        def send(_):
            return self.call("/api/sightings",submission,self.member)[0]["sightings"]
        with ThreadPoolExecutor(2) as pool:
            a,b = pool.map(send,range(2))
        self.assertEqual([x["id"] for x in a],[x["id"] for x in b])
        s,t = a
        self.call("/api/sightings",dict(submission,note="其他内容"),self.member,409)
        self.call("/api/sightings",dict(submission,request_id="other"),self.reviewer,409)
        self.call(s["photo_url"],expected=404)
        self.call(s["frame_url"],expected=404)
        self.call(s["photo_url"],cookie=self.member)
        self.call("/api/review",cookie=self.member,expected=403)
        self.assertEqual(len(self.call("/api/review",cookie=self.reviewer)[0]["sightings"]),2)
        action = {"action":"new","name":"小橘","reason":"左耳尖有显著缺口"}
        self.call(f"/api/review/{s['id']}",action,self.member,403)
        profile = self.call(f"/api/review/{s['id']}",action,self.reviewer)[0]["cat_id"]
        match = {"action":"match","cat_id":profile,"reason":"复核耳尖与侧身花纹"}
        self.call(f"/api/review/{t['id']}",match,self.reviewer,409)
        self.call(s["photo_url"])
        self.call(s["frame_url"],expected=404)
        t_action = dict(action,name="小白")
        self.call(f"/api/review/{t['id']}",dict(t_action,catalog_revision=0),self.reviewer,409)
        other = self.call(f"/api/review/{t['id']}",t_action,self.reviewer)[0]["cat_id"]
        self.assertEqual(self.call("/api/home")[0]["stats"],{"cats":2,"active":2,"pending":0})

        result,_ = self.call("/api/identify",{"photo":photo,"boxes":[two_boxes[0]]},self.member)
        self.assertIn(profile,[c["id"] for c in result["results"][0]["candidates"]])
        self.assertIsNone(result["results"][0]["breed_hint"])
        reunion = self.submit(self.photo(1),"later",[two_boxes[0]])
        reunion["suggested_cat_ids"] = [profile]
        r = self.call("/api/sightings",reunion,self.member)[0]["sightings"][0]
        self.assertEqual(r["suggested_cat_id"],profile)
        self.call(f"/api/review/{r['id']}",match,self.reviewer)
        me = self.call("/api/me",cookie=self.member)[0]
        self.assertEqual(me["reunions"][0]["days"],3)
        self.assertEqual(me["reunions"][0]["first_photo_url"],s["photo_url"])
        cat = self.call(f"/api/cats/{profile}")[0]["cat"]
        self.assertEqual((cat["sightings"],cat["breed_status"]),(2,"unknown"))
        self.call(f"/api/cats/{profile}/aliases",{"name":"食堂大橘"},self.member)
        alias = self.call("/api/review",cookie=self.reviewer)[0]["aliases"][0]
        self.call(f"/api/aliases/{alias['id']}/review",{"approve":True},self.reviewer)
        self.assertIn("食堂大橘",self.call(f"/api/cats/{profile}")[0]["cat"]["aliases"])
        self.call(f"/api/cats/{profile}/breed",{"breed":"示例品种","evidence":""},self.reviewer,400)
        self.call(f"/api/cats/{profile}/breed",{"breed":"示例品种","evidence":"测试凭证编号"},self.reviewer)
        self.assertEqual(self.call(f"/api/cats/{profile}")[0]["cat"]["breed_status"],"verified")
        self.call(f"/api/cats/{other}/breed",{"breed":"示例品种","evidence":"测试凭证二"},self.reviewer)
        matched = self.call("/api/identify",{"photo":photo,"boxes":[two_boxes[0]]},self.member)[0]["results"][0]
        self.assertEqual(set(matched["breed_hint"]["cat_ids"]),{profile,other})
        self.assertEqual(matched["breed_hint"]["label"],"示例品种")
        self.call(f"/api/cats/{other}/breed",{"breed":"其他品种","evidence":"修订测试凭证二"},self.reviewer)
        conflicted = self.call("/api/identify",{"photo":photo,"boxes":[two_boxes[0]]},self.member)[0]["results"][0]
        self.assertIsNone(conflicted["breed_hint"])
        self.call(f"/api/cats/{other}/breed",{"breed":"","evidence":""},self.reviewer)
        revoked = self.call("/api/identify",{"photo":photo,"boxes":[two_boxes[0]]},self.member)[0]["results"][0]
        self.assertIsNone(revoked["breed_hint"])
        self.call(f"/api/review/{r['id']}",{"action":"reopen","reason":"撤回错误归档"},self.reviewer)
        self.assertEqual(self.call("/api/me",cookie=self.member)[0]["reunions"],[])
        self.call(r["photo_url"],expected=404)
        with closing(connect(self.app.db_path)) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM audit").fetchone()[0],9)
        thumb = self.call(f"/api/cats/{profile}")[0]["cat"]["thumbnail_url"]
        with Image.open(io.BytesIO(self.call(thumb)[0])) as image:
            self.assertLessEqual(max(image.size),320)
        with tempfile.TemporaryDirectory() as scratch:
            dest = Path(scratch)/"snapshot.zip"
            backup(self.app.data,self.app.media,dest)
            with ZipFile(dest) as archive:
                archive.extractall(Path(scratch)/"restore")
            restored = App(Path(scratch)/"restore",None)
            active_app,self.app=self.app,restored
            self.assertIsNone(self.call("/api/me",cookie=self.member)[0]["user"])
            self.assertEqual(self.call("/api/home")[0]["stats"]["cats"],2)
            self.call(thumb)
            self.app=active_app

    def test_personal_album_and_receipt_follow_review_changes(self):
        album = "/api/me/album"
        self.call(album, expected=401)
        self.assertEqual(self.call(album, cookie=self.member)[0], {"visits":[], "campus_total":0, "pending":0})
        def submit(n, area, days, boxes=None):
            payload = dict(self.submit(self.photo(n), str(n), boxes, days), area=area)
            return self.call("/api/sightings", payload, self.member)[0]["sightings"]

        first, second = submit(0, "图书馆", 3, [[0,0,.5,1],[.5,0,.5,1]])
        receipt = "/api/me/frames/" + str(first["frame_id"])
        self.call(receipt, expected=401)
        self.call(receipt, cookie=self.reviewer, expected=404)
        self.assertEqual(self.call(album, cookie=self.member)[0]["pending"], 2)
        cid = self.call(f"/api/review/{first['id']}", {"action":"new","name":"小橘","reason":"人工复核"},
                        self.reviewer)[0]["cat_id"]
        view = lambda: self.call(receipt, cookie=self.member)[0]["sightings"]
        self.assertEqual([(s["status"],s["encounter_number"]) for s in view()], [("confirmed",1),("pending",None)])
        latest = submit(1, "食堂", 0)[0]
        middle = submit(2, "图书馆", 2)[0]
        match = {"action":"match","cat_id":cid,"reason":"人工复核"}
        for item in (latest,middle):
            self.call(f"/api/review/{item['id']}", match, self.reviewer)
        current = self.call(album, cookie=self.member)[0]
        self.assertEqual((current["campus_total"], current["pending"]), (1,1))
        self.assertEqual([(v["area"],v["encounters"],v["sighting_id"],v["first_at"]) for v in current["visits"]],
                         [("食堂",1,latest["id"],latest["observed_at"]),("图书馆",2,middle["id"],first["observed_at"])])
        self.assertEqual(self.call(album, cookie=self.reviewer)[0], {"visits":[],"campus_total":1,"pending":0})
        latest_path = "/api/me/frames/" + str(latest["frame_id"])
        self.assertEqual(self.call(latest_path, cookie=self.member)[0]["sightings"][0]["encounter_number"], 3)
        self.call(f"/api/review/{first['id']}", {"action":"reopen","reason":"重新核对"}, self.reviewer)
        self.assertIsNone(view()[0]["encounter_number"])
        self.assertEqual(self.call(latest_path, cookie=self.member)[0]["sightings"][0]["encounter_number"], 2)
        self.call(f"/api/review/{second['id']}", {"action":"reject","reason":"无有效特征"}, self.reviewer)
        self.assertEqual(self.call(album, cookie=self.member)[0]["pending"], 1)
        self.assertEqual(view()[1]["status"], "rejected")

    @patch("surveys.time")
    def test_spot_checks_count_effort_and_zero_across_campus_weeks(self, clock):
        monday = int(datetime.fromisoformat("2025-03-03T00:00:00+08:00").timestamp())
        board = lambda cookie="": self.call("/api/surveys",cookie=cookie)[0]
        path = "/api/surveys/start"
        payload = {"area":"图书馆","request_id":"previous"}
        self.call(path,payload,expected=401)
        clock.time.return_value = monday-600
        sid = self.call(path,payload,self.member)[0]["id"]
        self.assertEqual(self.call(path,payload,self.member)[0]["id"],sid)
        self.call(path,dict(payload,request_id="parallel"),self.member,409)
        self.assertEqual(board(self.member)["active"]["id"],sid)
        self.assertIsNone(board()["active"])
        finish = f"/api/surveys/{sid}/finish"
        clock.time.return_value = monday-1
        self.call(finish,{"peak":0},self.member,409)
        clock.time.return_value = monday
        self.call(finish,{"peak":0},self.reviewer,404)
        self.call(finish,{"peak":0},self.member)
        self.call(finish,{"peak":0},self.member)
        self.call(finish,{"peak":1},self.member,409)
        self.assertEqual(board()["areas"],[{"area":"图书馆","visits":0,"seen":0,"peak":None,
                                            "previous_visits":1,"previous_seen":0}])

        for i,count in enumerate([0,3]):
            current = self.call(path,dict(payload,request_id=str(i)),self.member)[0]["id"]
            clock.time.return_value += 600
            endpoint = f"/api/surveys/{current}/finish"
            for invalid in [None,-1,False,1.2]:
                self.call(endpoint,{"peak":invalid},self.member,400)
            self.call(endpoint,{"peak":count},self.member)
        area = board()["areas"][0]
        self.assertEqual((area["visits"],area["seen"],area["peak"]),(2,1,3))
        self.assertEqual(board()["recent"],[])
        self.assertEqual(len(board(self.member)["recent"]),3)
        self.call(f"/api/surveys/{current}/withdraw",{},self.reviewer,404)
        self.call(f"/api/surveys/{current}/withdraw",{},self.member)
        area = board()["areas"][0]
        self.assertEqual((area["visits"],area["seen"],area["peak"]),(1,0,0))
        self.assertEqual(self.call("/api/home")[0]["stats"]["cats"],0)
        self.call("/api/account/delete",{"password":"testpass-123"},self.member)
        self.assertEqual(board()["areas"],[])

    def test_sessions_recover_and_validation(self):
        credentials = {"email":"lost@example.edu","password":"first-password","nickname":"小林"}
        registered,headers = self.call("/api/register",credentials)
        old_session = headers["Set-Cookie"].split(";")[0]
        reset = {"email":credentials["email"],"password":"second-password","recovery_code":registered["recovery_code"]}
        renewed,headers = self.call("/api/recover",reset)
        new_session = headers["Set-Cookie"].split(";")[0]
        self.assertNotEqual(renewed["recovery_code"],registered["recovery_code"])
        self.assertIsNone(self.call("/api/me",cookie=old_session)[0]["user"])
        self.call("/api/recover",reset,expected=401)
        self.call("/api/login",credentials,expected=401)
        self.call("/api/login",{"email":credentials["email"],"password":reset["password"]})
        self.call("/api/identify",{"photo":"bad","boxes":[[0,0,1,1]]},new_session,400)
        self.call("/api/identify",{"photo":self.photo(),"boxes":[[0,0,1,1]]*2},new_session,400)
        self.call("/api/account/delete",{"password":reset["password"]},new_session)
        self.assertIsNone(self.call("/api/me",cookie=new_session)[0]["user"])

    def test_returns_the_actual_matching_reference(self):
        def submit(payload):
            return self.call("/api/sightings",payload,self.member)[0]["sightings"][0]
        good = submit(self.submit(self.photo(),"clear-reference",days_ago=2))
        cid = self.call(f"/api/review/{good['id']}",{"action":"new","name":"测试猫","reason":"人工核实"},
                        self.reviewer)[0]["cat_id"]
        flat = io.BytesIO()
        Image.new("RGB",(300,180),"#777777").save(flat,"PNG")
        poor = submit(self.submit(base64.b64encode(flat.getvalue()).decode(),"weak-reference"))
        self.call(f"/api/review/{poor['id']}",{"action":"match","cat_id":cid,"reason":"另有线下身份记录"},self.reviewer)
        self.assertEqual(self.call(f"/api/cats/{cid}")[0]["cat"]["photo_url"],poor["photo_url"])
        query = {"photo":self.photo(1),"boxes":[[0,0,1,1]]}
        preview = self.call("/api/identify",query,self.member)[0]["results"][0]["candidates"][0]
        fresh = submit(self.submit(query["photo"],"pending-query"))
        reviewed = self.call("/api/review",cookie=self.reviewer)[0]["sightings"][0]["candidates"][0]
        for candidate in (preview,fresh["candidates"][0],reviewed):
            self.assertEqual(candidate["reference_id"],good["id"])
            self.assertEqual(candidate["photo_url"],good["photo_url"])
            self.assertEqual(candidate["thumbnail_url"],f"/media/thumb/{good['id']}.jpg")


if __name__ == "__main__":
    unittest.main()
