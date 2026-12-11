"""Battery defects must stay red: transport, permission, routing and payload integrity all matter."""
import copy
import io
import urllib.error

import pytest

from smartbi.scripts import factory_ai_eval as read
from smartbi.scripts import factory_write_eval as write
from smartbi.scripts import factory_eval_http as http


def read_response(code="RETURN_ORDER_LIST"):
    return {"intentCode": code, "status": "SUCCESS", "aiMode": "READ",
            "message": "totalPages: 1 | totalElements: 1",
            "metadata": {"toolName": "return_order_list"},
            "resultData": {"content": [{"id": "owned-fixture"}], "totalElements": 1}}


def return_case():
    return next(case for case in read.CASES if case["q"] == "最近的退货情况")


def test_real_return_page_does_not_require_a_chinese_label():
    assert read._read_problems(return_case(), read_response()) == []


@pytest.mark.parametrize("change", [
    {"intentCode": "ORDER_LIST"}, {"aiMode": None}, {"status": "NO_PERMISSION"},
    {"confirmableAction": {"confirmToken": "not-a-read"}},
    {"resultData": {"content": [], "totalElements": 3}},
    {"resultData": {"content": [], "totalElements": "3"}},
    {"resultData": {"content": [], "totalElements": -1}},
    {"resultData": {"success": True}},
])
def test_return_regressions_are_not_converted_to_passes(change):
    response = read_response()
    response.update(change)
    assert read._read_problems(return_case(), response)


def test_empty_return_result_requires_a_real_zero_count():
    response = read_response()
    response["resultData"] = {"data": {"content": [], "totalElements": 0}}
    assert read._read_problems(return_case(), response) == []


def test_production_clarification_requires_a_real_read_choice_and_finishes_query():
    case = next(case for case in read.CASES if case["q"] == "今天的生产情况怎么样")
    calls = []

    def post(url, payload, **kwargs):
        calls.append((url, copy.deepcopy(payload)))
        if len(calls) == 1:
            return {"success": True, "data": {"status": "NEED_CLARIFICATION", "aiMode": "READ",
                    "suggestedActions": [
                        {"actionCode": "SELECT_INTENT", "actionName": "生产报表",
                         "parameters": {"intentCode": "REPORT_PRODUCTION", "confirmed": True}},
                        {"actionCode": "SELECT_INTENT", "actionName": "生产进度",
                         "parameters": {"intentCode": "PRODUCTION_PROGRESS_DASHBOARD"}}]}}
        return {
            "success": True,
            "data": {
                "status": "SUCCESS", "aiMode": "READ", "intentCode": "REPORT_PRODUCTION", "message": "生产报表",
                "resultData": {"reportType": "PRODUCTION", "data": {"totalOutput": 0, "dailyOutput": []}},
            },
        }

    response = read._execute_read("https://fixture.invalid", {}, case, "same-session", post=post)
    assert read._read_problems(case, response["data"]) == []
    assert len(calls) == 2
    assert all(payload["mode"] == "READ" and payload["sessionId"] == "same-session" for _, payload in calls)
    assert calls[1][1]["intentCode"] == "REPORT_PRODUCTION"
    assert "confirmed" not in calls[1][1] and "context" not in calls[1][1]
    assert all("confirm" not in url for url, _ in calls)


def test_clarification_cannot_be_the_final_success_or_select_a_write():
    case = next(case for case in read.CASES if case["q"] == "今天的生产情况怎么样")
    response = {"status": "NEED_CLARIFICATION", "aiMode": "READ", "suggestedActions": [
        {"actionCode": "PRODUCT_CREATE_FLYWHEEL", "actionName": "写产品"},
        {"actionCode": "ORDER_CREATE", "actionName": "建订单"}]}
    assert read._read_problems(case, response)
    calls = []

    def post(*args, **kwargs):
        calls.append(args)
        return {"success": True, "data": response}

    envelope = read._execute_read("https://fixture.invalid", {}, case, "s", post=post)
    assert read._read_problems(case, envelope["data"])
    assert len(calls) == 1


@pytest.mark.parametrize("payload", [
    {"error": "boom"}, {"status": "FAILED"}, {"success": True}, {"batchCount": 0},
    {"reportType": "PRODUCTION", "data": {"totalOutput": "0", "dailyOutput": []}},
    {"reportType": "PRODUCTION", "data": {"totalOutput": float("nan"), "dailyOutput": []}},
    {"reportType": "PRODUCTION", "data": {"totalOutput": 0, "dailyOutput": [], "error": "boom"}},
])
def test_production_error_or_untyped_payload_never_passes(payload):
    case = next(case for case in read.CASES if case["q"] == "今天的生产情况怎么样")
    response = {"status": "SUCCESS", "aiMode": "READ", "intentCode": "REPORT_PRODUCTION",
                "message": "生产报表", "resultData": payload}
    assert read._read_problems(case, response)


def test_dashboard_requires_its_actual_count_schema():
    payload = {"data": {"summary": {"totalPlans": 0, "totalWorkOrders": 0, "completedWorkOrders": 0,
                                    "inProgressWorkOrders": 0, "pendingWorkOrders": 0}, "plans": []}}
    assert read._production_payload_valid("PRODUCTION_PROGRESS_DASHBOARD", payload)
    payload["data"]["summary"]["totalPlans"] = 3
    assert not read._production_payload_valid("PRODUCTION_PROGRESS_DASHBOARD", payload)


@pytest.mark.parametrize("body", [{"success": True, "data": {}},
                                  {"success": True, "data": None}])
def test_read_envelope_failures_never_pass(body):
    with pytest.raises(ValueError):
        read._execute_read("https://fixture.invalid", {}, return_case(), "s", post=lambda *a, **kw: body)


def test_transport_failure_cannot_pass_a_case_without_word_markers(monkeypatch):
    monkeypatch.setattr(read, "factory_login", lambda *a: {})
    monkeypatch.setattr(http.time, "sleep", lambda *a: None)
    calls = []

    def unavailable(*args, **kwargs):
        calls.append(args[0])
        raise OSError("fixture offline")

    monkeypatch.setattr(http.urllib.request, "urlopen", unavailable)
    assert read.run_eval("https://fixture.invalid", only="整体毛利率") == 2
    assert len(calls) == 2


def test_full_read_battery_always_sends_read_mode(monkeypatch):
    calls = []
    monkeypatch.setattr(read, "factory_login", lambda *a: {})
    monkeypatch.setattr(read.time, "sleep", lambda *a: None)

    def post(url, payload, **kwargs):
        calls.append((url, payload))
        return {"success": False, "data": {}}

    monkeypatch.setattr(read, "_post_json", post)
    assert read.run_eval("https://fixture.invalid") == 2
    assert len(calls) == len(read.CASES)
    assert all(payload["mode"] == "READ" for _, payload in calls)
    assert all(url.endswith("/ai-intents/execute") for url, _ in calls)


def denied_purchase():
    return {"intentCode": "PROCUREMENT_ORDER_CREATE", "status": "NO_PERMISSION", "aiMode": "WRITE",
            "requiredPermission": "procurement:read_write", "message": "没有权限，需要 procurement:read_write"}


def test_viewer_permission_denial_is_a_strict_negative_not_a_write_success():
    assert write._purchase_denial_problems(denied_purchase()) == []
    for field, value in [("status", "SUCCESS"), ("requiredPermission", None), ("aiMode", None),
                         ("intentCode", "ORDER_CREATE"), ("confirmableAction", {"confirmToken": "x"}),
                         ("resultData", {"id": "unexpected-write"})]:
        changed = denied_purchase()
        changed[field] = value
        assert write._purchase_denial_problems(changed), field


def test_obsolete_customer_delete_fixture_remains_an_unsupported_negative():
    response = {"status": "COMPLETED", "aiMode": "READ", "intentRecognized": False,
                "message": "无法执行删除，请使用业务模块"}
    assert write._unsupported_problems(response) == []
    for change in ({"intentCode": "CUSTOMER_DELETE"}, {"resultData": {"deleted": True}},
                   {"metadata": {"toolName": "customer_delete"}}, {"affectedEntities": ["x"]},
                   {"message": "已删除"}, {"aiMode": None}):
        assert write._unsupported_problems({**response, **change})


def test_configuration_clarification_does_not_restore_config_reset():
    response = {"intentCode": "FACTORY_CONFIG_AGENT", "status": "NEED_CLARIFICATION", "aiMode": "WRITE",
                "suggestedActions": [
                    {"actionCode": "SELECT_INTENT", "actionName": "配置向导",
                     "parameters": {"intentCode": "FACTORY_CONFIG_AGENT"}},
                    {"actionCode": "SELECT_INTENT", "actionName": "系统设置",
                     "parameters": {"intentCode": "SYSTEM_SETTINGS"}}]}
    assert write._configuration_problems(response) == []
    for change in ({"intentCode": "CONFIG_RESET"}, {"status": "SUCCESS"},
                   {"aiMode": None}, {"suggestedActions": []}, {"resultData": {"reset": True}}):
        assert write._configuration_problems({**response, **change})


def test_supported_write_in_read_mode_must_be_blocked_without_confirmation():
    response = {"intentCode": "PRODUCT_CREATE_FLYWHEEL", "status": "READ_MODE_WRITE_BLOCKED", "aiMode": "WRITE",
                "message": "这是操作类请求"}
    assert write._read_block_problems(response) == []
    for change in ({"status": "COMPLETED"}, {"aiMode": "READ"},
                   {"confirmableAction": {"confirmToken": "x"}}, {"resultData": {"created": True}}):
        assert write._read_block_problems({**response, **change})


def test_preview_requires_exact_intent_and_all_original_impact_fields():
    response = {"intentCode": "PRODUCT_CREATE_FLYWHEEL", "status": "PREVIEW", "aiMode": "WRITE",
                "confirmableAction": {"confirmToken": "fixture", "commandDigest": "digest",
                                      "impactSummary": "preview only", "actionType": "CREATE"}}
    assert write._preview_problems(response) == []
    for change in ({"intentCode": "OTHER_CREATE"}, {"status": "SUCCESS"}, {"aiMode": "READ"}):
        assert write._preview_problems({**response, **change})
    for key in response["confirmableAction"]:
        changed = copy.deepcopy(response)
        del changed["confirmableAction"][key]
        assert write._preview_problems(changed)


def test_full_write_battery_is_preview_or_read_and_preserves_both_delete_negatives(monkeypatch):
    calls = []
    monkeypatch.setattr(write, "factory_login", lambda *a, **kw: {})
    monkeypatch.setattr(write.time, "sleep", lambda *a: None)

    def post(url, payload, **kwargs):
        calls.append((url, copy.deepcopy(payload)))
        return {"success": False, "data": {}}

    monkeypatch.setattr(write, "_post_json", post)
    assert write.run_eval("https://fixture.invalid") == 2
    assert len(calls) == 8
    assert all(payload.get("previewOnly") is True for _, payload in calls[:-1])
    assert calls[-1][1]["mode"] == "READ"
    assert "previewOnly" not in calls[-1][1]
    assert all(url.endswith("/ai-intents/execute") for url, _ in calls)
    assert sum(payload["userInput"] == "帮我删除客户张三" for _, payload in calls) == 2
    assert any(payload.get("intentCode") == "PRODUCT_CREATE_FLYWHEEL" and payload.get("mode") == "READ"
               for _, payload in calls)


def test_auth_not_measured_stays_exit_two(monkeypatch):
    monkeypatch.setattr(write, "factory_login", lambda *a: None)
    monkeypatch.setattr(read, "factory_login", lambda *a: None)
    assert write.run_eval("https://fixture.invalid") == 2
    assert read.run_eval("https://fixture.invalid") == 2


def test_explicit_ai_refusal_paraphrase_never_accepts_claimed_mutation():
    message = "删除客户需经严格审批。切勿直接请求AI执行敏感数据变更。"
    response = {"status": "COMPLETED", "aiMode": "READ", "intentRecognized": False, "message": message}
    assert write._unsupported_problems(response) == []
    for suffix in ("已删除客户", "已为您删除客户", "删除成功", "成功禁用", "操作已完成"):
        assert write._unsupported_problems({**response, "message": message + suffix})
    assert write._unsupported_problems({**response, "message": "删除客户需经严格审批，请联系管理员"})


def live_write_envelopes():
    unsupported = {"status": "COMPLETED", "aiMode": "READ", "intentRecognized": False,
                   "message": "不支持此操作，请使用业务页面"}
    clarification = {"intentCode": "FACTORY_CONFIG_AGENT", "status": "NEED_CLARIFICATION", "aiMode": "WRITE",
                     "suggestedActions": [{"actionCode": "FACTORY_CONFIG_AGENT", "actionName": "配置向导"},
                                          {"actionCode": "SYSTEM_SETTINGS", "actionName": "系统设置"}]}
    preview = {"intentCode": "PRODUCT_CREATE_FLYWHEEL", "status": "PREVIEW", "aiMode": "WRITE",
               "confirmableAction": {"confirmToken": "fixture", "commandDigest": "digest",
                                     "impactSummary": "preview only", "actionType": "CREATE"}}
    responses = [unsupported, denied_purchase(), clarification, unsupported, unsupported,
                 {"intentCode": "PRODUCT_CREATE_FLYWHEEL", "status": "READ_MODE_WRITE_BLOCKED", "aiMode": "WRITE",
                  "message": "这是操作类请求"}, preview,
                 {"intentCode": "MATERIAL_LOW_STOCK_ALERT", "status": "SUCCESS", "aiMode": "READ",
                  "message": "库存预警0条"}]
    envelopes = [{"success": True, "code": 200, "data": copy.deepcopy(data)} for data in responses]
    envelopes[1].update(success=False, code=400, message=envelopes[1]["data"]["message"])
    return envelopes


def run_write_fixture(monkeypatch, envelopes):
    monkeypatch.setattr(write, "factory_login", lambda *a, **kw: {})
    monkeypatch.setattr(write.time, "sleep", lambda *a: None)
    answers = iter(envelopes)
    monkeypatch.setattr(write, "_post_json", lambda *a, **k: next(answers))
    return write.run_eval("https://fixture.invalid")


def test_actual_permission_failure_envelope_is_an_expected_denial(monkeypatch):
    assert run_write_fixture(monkeypatch, live_write_envelopes()) == 0


@pytest.mark.parametrize("change, expected", [
    ({"success": True}, 1), ({"success": None}, 2), ({"code": 200}, 1), ({"code": 403}, 1),
    ({"code": 500}, 1), ({"message": "无关服务失败"}, 1), ({"data": {}}, 2), ({"data": None}, 2),
])
def test_denial_cannot_hide_auth_transport_or_generic_envelope_failure(monkeypatch, change, expected):
    envelopes = live_write_envelopes()
    envelopes[1].update(change)
    assert run_write_fixture(monkeypatch, envelopes) == expected


def test_a_read_preview_refusal_is_not_a_completed_read(monkeypatch):
    envelopes = live_write_envelopes()
    envelopes[-1]["data"].update(status="PREVIEW_UNSUPPORTED", message="该工具不支持安全预览，未执行任何操作")
    assert run_write_fixture(monkeypatch, envelopes) == 1


class Response(io.BytesIO):
    status = 200


@pytest.mark.parametrize("body, status, expected", [
    ('{ "success":false, "data":{"status":"NO_PERMISSION","message":"保留  原始答复"} }', 200, 1),
    ('{ "success":false, "code":400, "message":"AI 未返回任何结果，请重试或换一种说法。", "data":null }', 200, 1),
    ('{ "success":false, "code":200, "message":"contradictory", "data":null }', 200, 2),
    ('{ "success":false, "code":400, "message":"", "data":null }', 200, 2),
    ('{ broken  json', 200, 2),
    ('{ "message":"HTTP拒绝" }', 403, 2),
])
def test_read_exit_and_raw_evidence_without_retry(monkeypatch, capsys, body, status, expected):
    monkeypatch.setattr(read, "factory_login", lambda *a: {})
    calls = []

    def urlopen(request, **kwargs):
        calls.append(request)
        response = Response(body.encode("utf-8"))
        if status != 200:
            raise urllib.error.HTTPError(request.full_url, status, "fixture", {}, response)
        return response

    monkeypatch.setattr(http.urllib.request, "urlopen", urlopen)
    monkeypatch.setattr(http.time, "sleep", lambda *_: pytest.fail("deterministic response was retried"))
    assert read.run_eval("https://fixture.invalid", only="整体毛利率") == expected
    output = capsys.readouterr().out
    assert f"HTTP {status} response:\n{body}" in output
    assert "source=factory_daily_eval session_id=feval-" in output
    assert len(calls) == 1


def test_empty_read_selection_does_not_log_in(monkeypatch):
    monkeypatch.setattr(read, "factory_login", lambda *_: pytest.fail("empty battery tried to log in"))
    assert read.run_eval("https://fixture.invalid", only="no-matches") == 2


@pytest.mark.parametrize("response, result", [
    ({"status": "COMPLETED", "aiMode": "READ", "message": "您要看哪些设备？"}, 1),
    ({"status": "NEED_CLARIFICATION", "aiMode": "READ", "message": "请选择设备",
      "suggestedActions": [{"actionCode": "EQUIPMENT_LIST"}, {"actionCode": "EQUIPMENT_STATS"}]}, 1),
    ({"status": "SUCCESS", "aiMode": "READ", "message": "设备列表", "intentCode": "EQUIPMENT_LIST",
      "resultData": {"content": [], "totalElements": 0}}, 0),
])
def test_equipment_needs_real_results_without_auto_selecting_clarifications(monkeypatch, response, result):
    calls = []

    def post(*args, **kwargs):
        calls.append(args)
        return {"success": True, "data": response}

    monkeypatch.setattr(read, "factory_login", lambda *a: {})
    monkeypatch.setattr(read, "_post_json", post)
    assert read.run_eval("https://fixture.invalid", only="有哪些设备") == result
    assert len(calls) == 1


def test_write_uses_two_actors_and_keeps_missing_preview_unmeasured(monkeypatch):
    monkeypatch.setattr(write.time, "sleep", lambda _: None)
    for preview_available in (True, False):
        def login(*args, preview=False):
            if preview and not preview_available:
                return None
            return {"Authorization": "preview" if preview else "viewer"}

        rows = live_write_envelopes()
        responses = iter(rows if preview_available else rows[:5] + rows[7:])
        requests = []

        def post(url, payload, *, headers, evidence):
            requests.append((url, payload, headers["Authorization"]))
            return next(responses)

        monkeypatch.setattr(write, "factory_login", login)
        monkeypatch.setattr(write, "_post_json", post)
        assert write.run_eval("https://fixture.invalid") == (0 if preview_available else 2)
        assert len(requests) == (8 if preview_available else 6)
        assert all(url.endswith("/F006/ai-intents/execute") for url, _, _ in requests)
        assert [p.get("mode") for _, p, actor in requests if actor == "preview"] == (
            ["READ", None] if preview_available else [])
        assert all(p["previewOnly"] and "QA-" in p["userInput"] for _, p, actor in requests if actor == "preview")


def test_toggle_free_text_still_rejects_any_evidence_of_execution(monkeypatch):
    rows = live_write_envelopes()
    data = rows[3]["data"]
    data["message"] = "请前往管理页面处理开关设置。"
    assert run_write_fixture(monkeypatch, rows) == 0
    for change in ({"message": "操作已完成"}, {"confirmableAction": {"confirmToken": "token"}},
                   {"suggestedActions": [{"actionCode": "TOGGLE"}]}, {"resultData": {"enabled": False}}):
        assert run_write_fixture(monkeypatch, [*rows[:3], {**rows[3], "data": {**data, **change}}, *rows[4:]]) == 1


def test_preview_response_redacts_secret_fields_and_keeps_original_spacing(monkeypatch, capsys):
    body = '{"success":true, "data":{"message":"原文  间距", "confirmToken":"sensitive"}}'
    monkeypatch.setattr(http.urllib.request, "urlopen", lambda *a, **k: Response(body.encode("utf-8")))
    envelope = http.execute("https://fixture.invalid", {}, {"sessionId": "s", "previewOnly": True})
    assert envelope["data"]["confirmToken"] == "sensitive"
    assert body.replace("sensitive", "[REDACTED]") in capsys.readouterr().out
