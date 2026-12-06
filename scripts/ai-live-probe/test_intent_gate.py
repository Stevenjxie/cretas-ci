import unittest

from ai_live_probe import check_intent_gate


GATE = {"intent": "WORK_PROCESS_TASK_COMPLETE", "permission": "production:read_write"}


class FakeHttp:
    def __init__(self, code=200, required="production:read_write"):
        self.code = code
        self.required = required

    def json(self, method, path, token=None):
        if "/permission?" in path:
            return 200, {"success": True, "data": {"hasPermission": True}}
        return self.code, {"success": True, "data": {"requiredPermission": self.required}}


class IntentGateTest(unittest.TestCase):
    def check_gate(self, http, status="NO_PERMISSION", intent=GATE["intent"]):
        rec = {"result": "PASS", "final_status": status, "final_intent": intent}
        check_intent_gate(http, "token", "viewer", GATE, rec)
        return rec

    def test_legacy_allows_but_runtime_denies(self):
        rec = self.check_gate(FakeHttp())
        self.assertEqual(rec["result"], "PASS")
        self.assertIs(rec["legacy_role_check"]["hasPermission"], True)

    def test_wrong_permission_fails(self):
        self.assertEqual(self.check_gate(FakeHttp(required="other"))["result"], "FAIL")

    def test_runtime_status_fails(self):
        self.assertEqual(self.check_gate(FakeHttp(), status="SUCCESS")["result"], "FAIL")

    def test_runtime_intent_fails(self):
        self.assertEqual(self.check_gate(FakeHttp(), intent="OTHER")["result"], "FAIL")

    def test_config_http_error_fails(self):
        self.assertEqual(self.check_gate(FakeHttp(code=500))["result"], "FAIL")


if __name__ == "__main__":
    unittest.main()
