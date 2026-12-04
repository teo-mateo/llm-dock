import base64
import json
import sys
import threading
import unittest
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

SKILL = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SKILL / "scripts"))
from server import FixtureServer

SMALL_DATA_URL = "data:image/jpeg;base64," + base64.b64encode(bytes(range(64))).decode()
OVERSIZED_DATA_URL = "data:image/jpeg;base64," + base64.b64encode(b"\x00" * (4 * 1024 * 1024 + 1)).decode()


class AttachmentTests(unittest.TestCase):
    def setUp(self):
        self.server = FixtureServer(("127.0.0.1", 0))
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base = f"http://127.0.0.1:{self.server.server_port}"

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(3)

    def get(self, path):
        with urlopen(self.base + path, timeout=3) as response:
            return json.load(response)

    def post(self, path, body):
        request = Request(self.base + path, data=json.dumps(body).encode(),
                          headers={"Content-Type": "application/json"})
        with urlopen(request, timeout=10) as response:
            return json.load(response)

    def post_error(self, path, body):
        request = Request(self.base + path, data=json.dumps(body).encode(),
                          headers={"Content-Type": "application/json"})
        try:
            with urlopen(request, timeout=10) as response:
                self.fail(f"expected an error, got {response.status}")
        except HTTPError as error:
            return error.code, json.load(error)

    def upload(self, session_id="fixture-live", data_url=SMALL_DATA_URL):
        return self.post(f"/api/pi/sessions/{session_id}/attachments", {"data_url": data_url})

    def test_upload_returns_the_id_and_is_recorded(self):
        result = self.upload()
        self.assertEqual(result["mime_type"], "image/jpeg")
        self.assertEqual(result["size_bytes"], 64)
        records = self.get("/__fixture/attachments")["attachments"]
        self.assertEqual(len(records), 1)
        self.assertEqual(records[0]["id"], result["id"])
        self.assertEqual(records[0]["session_id"], "fixture-live")

    def test_upload_to_an_unknown_session_is_unknown_session(self):
        code, body = self.post_error("/api/pi/sessions/fixture-nope/attachments",
                                     {"data_url": SMALL_DATA_URL})
        self.assertEqual((code, body["error"]), (404, "unknown_session"))

    def test_upload_rejects_bodies_the_dashboard_rejects(self):
        cases = [
            ({"no_data_url": 1}, "invalid_body"),
            ({"data_url": "not a data url"}, "invalid_attachment"),
            ({"data_url": "data:application/pdf;base64," + base64.b64encode(b"x").decode()},
             "invalid_attachment"),
            ({"data_url": OVERSIZED_DATA_URL}, "attachment_too_large"),
        ]
        for body, expected in cases:
            code, error = self.post_error("/api/pi/sessions/fixture-live/attachments", body)
            self.assertEqual((code, error["error"]), (400, expected), body)

    def test_a_message_with_refs_is_recorded_and_ok(self):
        attachment_id = self.upload()["id"]
        result = self.post("/api/pi/sessions/fixture-live/fixture-instance/messages",
                           {"text": "look at this", "attachments": [attachment_id]})
        self.assertTrue(result["ok"])
        messages = self.get("/__fixture/messages")["messages"]
        self.assertEqual(messages, [{"text": "look at this", "attachments": [attachment_id]}])

    def test_blank_text_with_refs_is_a_valid_image_only_message(self):
        attachment_id = self.upload()["id"]
        result = self.post("/api/pi/sessions/fixture-live/fixture-instance/messages",
                           {"text": "", "attachments": [attachment_id]})
        self.assertTrue(result["ok"])

    def test_blank_text_without_refs_is_invalid_text(self):
        code, body = self.post_error("/api/pi/sessions/fixture-live/fixture-instance/messages",
                                     {"text": "   "})
        self.assertEqual((code, body["error"]), (400, "invalid_text"))

    def test_an_unknown_ref_is_attachment_not_found(self):
        self.upload()
        code, body = self.post_error(
            "/api/pi/sessions/fixture-live/fixture-instance/messages",
            {"text": "look", "attachments": ["fixture-att-nope"]},
        )
        self.assertEqual((code, body["error"]), (400, "attachment_not_found"))

    def test_a_ref_from_another_session_is_not_found(self):
        self.upload("fixture-live")
        code, body = self.post_error(
            "/api/pi/sessions/fixture-ended/fixture-instance/messages",
            {"text": "look", "attachments": ["fixture-att-1"]},
        )
        self.assertEqual((code, body["error"]), (400, "attachment_not_found"))

    def test_more_refs_than_the_cap_is_invalid_attachments(self):
        code, body = self.post_error(
            "/api/pi/sessions/fixture-live/fixture-instance/messages",
            {"text": "look", "attachments": [f"fixture-att-{i}" for i in range(9)]},
        )
        self.assertEqual((code, body["error"]), (400, "invalid_attachments"))

    def test_a_message_to_an_unknown_session_is_pi_session_offline(self):
        code, body = self.post_error("/api/pi/sessions/fixture-nope/nope/messages",
                                     {"text": "hi"})
        self.assertEqual((code, body["error"]), (409, "pi_session_offline"))

    def read_frame(self, stream):
        while True:
            line = stream.readline()
            if not line:
                self.fail("stream ended before expected data")
            if line.startswith(b"data: "):
                return json.loads(line[6:])

    def test_a_listed_session_opens_a_summary_stream(self):
        with urlopen(self.base + "/api/pi/sessions/fixture-live/fixture-instance/stream",
                     timeout=3) as stream:
            frame = self.read_frame(stream)
            self.assertEqual(frame["type"], "session")
            self.assertEqual(frame["session_id"], "fixture-live")
            self.assertTrue(frame["live"])

    def test_the_session_stream_follows_scenario_changes(self):
        with urlopen(self.base + "/api/pi/sessions/fixture-live/fixture-instance/stream",
                     timeout=3) as stream:
            self.read_frame(stream)
            self.post("/__fixture/scenario", {"name": "stress"})
            removed = self.read_frame(stream)
            self.assertEqual(removed["type"], "session_removed")
            self.assertEqual(removed["session_id"], "fixture-live")

    def test_an_unlisted_session_stream_is_404(self):
        with self.assertRaises(HTTPError) as caught:
            urlopen(self.base + "/api/pi/sessions/fixture-nope/fixture-instance/stream",
                    timeout=3)
        self.assertEqual(caught.exception.code, 404)


if __name__ == "__main__":
    unittest.main()
