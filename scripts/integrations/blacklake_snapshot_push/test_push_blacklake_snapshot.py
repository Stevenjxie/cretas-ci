"""push_blacklake_snapshot 的投影与采集库读取（合成数据，不碰真实采集库）。

python -I -m unittest discover -s scripts/integrations/blacklake_snapshot_push -p "test_*.py"
"""
import io
import json
import sqlite3
import sys
import tempfile
import unittest
import urllib.error
from contextlib import redirect_stdout
from decimal import Decimal
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import push_blacklake_snapshot as p  # noqa: E402

PAYLOAD = {
    "data": {
        "process": [{"id": 1, "name": "腌制", "outputUsers": ["张三"]}, {"id": 2, "name": "烟熏"}],
        "output": [
            {"endtimeofReport": "2026-11-14 10:00:00", "productCode": "CP1", "productName": "牛肉", "processId": 1,
             "stockUnit": "KG", "numberofgoodProducts": "10.5", "numberofDefectives": "0.5",
             "productionWorkerKey": "W-1", "estimatedSalary": "88", "effectiveTime": 3600},
            {"endtimeofReport": "2026-11-14 15:00:00", "productCode": "CP1", "productName": "牛肉", "processId": 1,
             "stockUnit": "KG", "numberofgoodProducts": "4.5", "numberofDefectives": "0",
             "productionWorkerKey": "W-2", "estimatedSalary": "12"},
            {"endtimeofReport": "2026-11-14 16:00:00", "productCode": "CP1", "productName": "牛肉", "processId": 2,
             "stockUnit": "KG", "numberofgoodProducts": "7", "numberofDefectives": "1"},
            {"endtimeofReport": "", "productCode": "CP9", "productName": "坏行", "processId": 2,
             "numberofgoodProducts": "1"},
        ],
    }
}


class PushRetryTest(unittest.TestCase):
    def run_push(self, outcomes):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "config.json"
            db = Path(directory) / "monitor.sqlite3"
            db.touch()
            config.write_text(json.dumps({"db": str(db), "source_factory_id": "F006"}), encoding="utf-8")
            cycle = {"id": "QA-retry", "finished": "2026-11-15T00:01:00+00:00"}
            output = io.StringIO()
            with (
                patch.object(p, "latest_success_cycle", return_value=(cycle, PAYLOAD)),
                patch.object(p, "load_token", return_value="cxs_test_only"),
                patch.object(p.urllib.request, "urlopen", side_effect=outcomes) as send,
                patch("time.sleep") as sleep,
                patch.object(p.logger, "error") as alert,
                redirect_stdout(output),
            ):
                status = p.main(["push", "--config", str(config), "--endpoint", "http://localhost"])
            return status, json.loads(output.getvalue()), send, sleep, alert

    def test_network_error_recovers_with_identical_snapshot(self):
        reply = unittest.mock.MagicMock()
        reply.__enter__.return_value.status = 200
        reply.__enter__.return_value.read.return_value = b'{"success":true}'
        status, result, send, sleep, alert = self.run_push([
            urllib.error.URLError("temporary"), TimeoutError(), reply,
        ])
        self.assertEqual((status, result["status"]), (0, "pushed"))
        self.assertEqual([call.args for call in sleep.call_args_list], [(1,), (2,)])
        self.assertEqual(send.call_count, 3)
        self.assertEqual(len({call.args[0].data for call in send.call_args_list}), 1)
        alert.assert_not_called()

    def test_exhausted_network_retries_alert_and_return_failure(self):
        status, result, send, sleep, alert = self.run_push([
            urllib.error.URLError("private details"),
            urllib.error.URLError("private details"),
            urllib.error.URLError("private details"),
        ])
        self.assertEqual((status, result["status"]), (1, "failed"))
        self.assertEqual(send.call_count, 3)
        self.assertEqual(sleep.call_count, 2)
        alert.assert_called_once()
        self.assertNotIn("private details", str(alert.call_args))

    def test_http_rejection_is_not_retried(self):
        error = urllib.error.HTTPError("http://localhost", 403, "Forbidden", {}, io.BytesIO(b"{}"))
        status, result, send, sleep, _ = self.run_push([error])
        self.assertEqual((status, result["status"], result["http"]), (1, "rejected", 403))
        send.assert_called_once()
        sleep.assert_not_called()


class ProjectionTest(unittest.TestCase):
    def test_report_snapshot_excludes_order_amounts_and_financial_documents(self):
        cycle = {"id": "fixture", "finished": "2026-11-15T00:01:00+00:00"}

        def serialized(payload):
            body = p.build_request({"source_factory_id": "local"}, cycle, payload)
            return json.loads(p.encode_body(body))

        expected = serialized(PAYLOAD)
        self.assertEqual(len(expected["datasets"]["report_output"]), 2)
        # Only report output is projected here. Exercise both source and row metadata.
        for key, record in (
            ("sales_order", {"orderNo": "SO-1", "orderDate": "2026-11-14",
                             "productName": "牛肉", "quantity": "15", "amount": "9182.37"}),
            ("invoice", {"invoiceNo": "INV-PRIVATE", "totalAmount": "3921.06"}),
        ):
            with self.subTest(source=key):
                payload = json.loads(json.dumps(PAYLOAD))
                payload["data"][key] = [record]
                payload["data"]["output"][0].update(record)
                self.assertEqual(serialized(payload), expected)

    def test_push_skips_all_rows_with_duplicate_cost_keys_and_still_posts_reports(self):
        payload = json.loads(json.dumps(PAYLOAD))
        cost = {"productCode": "CP1", "createdAt": "2026-11-14", "totalActualCost": "12.25"}
        payload["data"]["project_cost"] = [
            {**cost, "projectCode": "WO-unique"},
            {**cost, "projectCode": "WO-dupe"},
            {**cost, "projectCode": " WO-dupe ", "totalActualCost": "different amount"},
            {**cost, "projectCode": "WO-unique", "deleted": True},
        ]
        cycle = {"id": "fixture", "finished": "2026-11-15T00:01:00+00:00"}
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "config.json"
            db = Path(directory) / "monitor.sqlite3"
            db.touch()
            config.write_text(json.dumps({"db": str(db), "source_factory_id": "local"}), encoding="utf-8")
            output = io.StringIO()
            with (
                patch.object(p, "latest_success_cycle", return_value=(cycle, payload)),
                patch.object(p, "load_token", return_value="cxs_fixture"),
                patch.object(p, "post", return_value=(200, {"success": True})) as post,
                self.assertLogs(p.logger, "WARNING") as logs,
                redirect_stdout(output),
            ):
                self.assertEqual(p.main(["push", "--config", str(config), "--endpoint", "http://127.0.0.1"]), 0)

        post.assert_called_once()
        datasets = post.call_args.args[2]["datasets"]
        self.assertEqual(datasets["report_output"], p.project_report_output(PAYLOAD))
        self.assertEqual([row["workOrderCode"] for row in datasets["project_cost"]], ["WO-unique"])
        self.assertEqual(datasets["project_cost"][0]["totalCost"], "12.25")
        self.assertEqual(json.loads(output.getvalue())["datasetRows"], {"report_output": 2, "project_cost": 1})
        self.assertIn("跳过 1 个重复工单键（共 2 行）", logs.output[0])
        self.assertNotIn("WO-dupe", logs.output[0])

    def test_cost_and_production_issue_project_only_business_fields_in_push_request(self):
        private = {"workerName": "PERSON-PRIVATE", "wages": "WAGE-PRIVATE",
                   "workerHours": "HOURS-PRIVATE", "actualLaborCostDetails": {"id": "W-1"}}
        payload = {"data": {
            "project": [{"id": 100, "projectCode": "WO1", "actualEndTime": "2026-11-18 14:00:00",
                         "projectUnit": "KG", "numberofGoodProducts": Decimal("7.0123"), **private}],
            "project_cost": [
                {"projectId": 100, "projectCode": "WO1", "productCode": "CP1", "productName": "成品", "unitName": "KG",
                 "createdAt": "2026-11-06T00:00:00+08:00", "realAmount": Decimal("6.3"),
                 "actualMaterialCost": "31.123456", "actualLaborCost": "8.13", "actualOtherCost": 0,
                 "actualOutsourceCost": 1, "totalActualCost": Decimal("40.253456"), "actualUnitCost": "5.740406",
                 **private},
            ],
            "stock_order": [
                {"id": 1000, "bizType": "32", "orderStatus": 1, "bizAt": "2026-11-17 12:11:00",
                 "originCodeList": [{"code": "WO1"}],
                 "orderDetails": [
                     {"id": 123, "associatedBizOrderType": 10, "associatedBizOrderId": "100",
                      "associatedBizOrderCode": "WO1",
                      "productCode": "RM01", "productName": "原料", "unitName": "克", "qty": "8123",
                      "costUnitPrice": "0", "changedCostAmountSigned": "0",
                      "movingWeightedAverageCost": "0.0041234", **private},
                     {"id": 124, "associatedBizOrderType": 10, "associatedBizOrderId": 101,
                      "associatedBizOrderCode": "WO1",
                      "productCode": "RM01", "qty": 1, **private},
                 ], **private},
                {"id": 1001, "bizType": 32, "orderStatus": 1, "bizAt": "2026-11-18 13:00:00",
                 "orderDetails": [{"id": 123, "productCode": "RM01", "qty": 2, **private}]},
                {"bizType": 31, "orderStatus": 1, "orderDetails": [{"id": "not-issue", **private}]},
                {"bizType": 32, "orderStatus": 0, "orderDetails": [{"id": "pending", **private}]},
                {"bizType": 32, "orderStatus": 2, "orderDetails": [{"id": "cancelled", **private}]},
            ],
            "project_cost_detail": [{**private}],
        }}
        body = p.build_request({"source_factory_id": "local"}, {
            "id": "fixture", "finished": "2026-11-20T00:01:11+00:00",
        }, payload)
        serialized = p.encode_body(body).decode("utf-8")
        for leaked in (*private, "PERSON-PRIVATE", "WAGE-PRIVATE", "HOURS-PRIVATE", "actualOutsourceCost",
                       "project_cost_detail", "not-issue", "pending", "cancelled"):
            self.assertNotIn(leaked, serialized)
        self.assertEqual(body["datasets"]["project_cost"], [{
            "workOrderCode": "WO1", "costDate": "2026-11-18", "productCode": "CP1", "productName": "成品",
            "outputUnit": "KG", "outputQty": "7.0123", "materialCost": "31.123456", "laborCost": "8.13",
            "otherCost": "0", "totalCost": "40.253456", "unitCost": "5.740406",
        }])
        self.assertEqual(body["datasets"]["production_issue"], [
            {"lineId": "1000:123", "issueDate": "2026-11-17", "workOrderCode": "WO1", "materialCode": "RM01",
             "materialName": "原料", "unit": "克", "quantity": "8123", "costUnitPrice": "0",
             "signedCostAmount": "0", "movingAveragePrice": "0.0041234"},
            {"lineId": "1000:124", "issueDate": "2026-11-17", "workOrderCode": None, "materialCode": "RM01",
             "materialName": None, "unit": None, "quantity": "1", "costUnitPrice": None,
             "signedCostAmount": None, "movingAveragePrice": None},
            {"lineId": "1001:123", "issueDate": "2026-11-18", "workOrderCode": None, "materialCode": "RM01",
             "materialName": None, "unit": None, "quantity": "2", "costUnitPrice": None,
             "signedCostAmount": None, "movingAveragePrice": None},
        ])

        payload["data"]["project"].append({"projectCode": "WO1", "id": 101})
        with self.assertRaisesRegex(ValueError, "工单编码或 ID 重复"):
            p.build_request({"source_factory_id": "local"}, {
                "id": "fixture", "finished": "2026-11-20T00:01:11+00:00",
            }, payload)

    def test_process_labor_projects_only_labor_rows_of_pushed_work_orders_without_people(self):
        private = {"workerName": "PERSON-PRIVATE", "userId": "U-PRIVATE", "wages": "WAGE-PRIVATE"}
        payload = {"data": {
            "project": [{"id": 100, "projectCode": "WO1", "actualEndTime": "2026-11-18 14:00:00"}],
            "project_cost": [
                {"projectCostId": 7, "projectId": 100, "projectCode": "WO1", "productCode": "CP1",
                 "createdAt": "2026-11-06", "actualLaborCost": "10.00"},
                {"projectCostId": 8, "projectCode": "WO-DEL", "productCode": "CP1", "createdAt": "2026-11-06",
                 "deleted": True},
            ],
            "project_cost_detail": [
                {"id": 12, "projectCostId": 7, "costType": 2, "processName": "腌制", "amount": "3.335",
                 "outputDuration": 0, **private},
                {"id": 9, "projectCostId": 7, "costType": "2", "processName": "烟熏", "amount": "3.335",
                 "outputDuration": 5400, **private},
                {"id": 13, "projectCostId": 7, "costType": 2, "processName": "包装", "amount": "3.33", **private},
                {"id": 14, "projectCostId": 7, "costType": 1, "amount": "99", "materialName": "原料", **private},
                {"id": 15, "projectCostId": 8, "costType": 2, "processName": "腌制", "amount": "5", **private},
            ],
        }}
        body = p.build_request({"source_factory_id": "local"}, {
            "id": "fixture", "finished": "2026-11-20T00:01:11+00:00",
        }, payload)
        self.assertEqual(body["datasets"]["project_cost_process"], [
            {"detailId": "9", "costDate": "2026-11-18", "workOrderCode": "WO1", "processName": "烟熏",
             "laborAmount": "3.335", "durationSeconds": "5400"},
            {"detailId": "12", "costDate": "2026-11-18", "workOrderCode": "WO1", "processName": "腌制",
             "laborAmount": "3.335", "durationSeconds": "0"},
            {"detailId": "13", "costDate": "2026-11-18", "workOrderCode": "WO1", "processName": "包装",
             "laborAmount": "3.33", "durationSeconds": None},
        ])
        serialized = p.encode_body(body).decode("utf-8")
        for leaked in (*private, "PERSON-PRIVATE", "U-PRIVATE", "WAGE-PRIVATE", "原料", "WO-DEL"):
            self.assertNotIn(leaked, serialized)

        payload["data"]["project_cost_detail"][0]["amount"] = None
        with self.assertRaisesRegex(ValueError, "amount 缺失"):
            p.build_request({"source_factory_id": "local"}, {
                "id": "fixture", "finished": "2026-11-20T00:01:11+00:00",
            }, payload)

    def test_aggregates_by_date_product_process_unit_and_drops_people_and_pay(self):
        rows = p.project_report_output(PAYLOAD)
        self.assertEqual(len(rows), 2)
        first = next(r for r in rows if r["processName"] == "腌制")
        self.assertEqual(first, {"reportDate": "2026-11-14", "productCode": "CP1", "productName": "牛肉",
                                 "processName": "腌制", "unit": "KG", "goodQty": "15.000", "defectQty": "0.500",
                                 "reportCount": 2})
        dumped = json.dumps(rows, ensure_ascii=False)
        for leaked in ("W-1", "W-2", "张三", "88", "Salary", "Worker", "effectiveTime"):
            self.assertNotIn(leaked, dumped)
        for row in rows:
            self.assertTrue(set(row) <= set(p.ALLOWED_FIELDS))

    def test_reads_latest_success_cycle_read_only_and_builds_utc_request(self):
        with tempfile.TemporaryDirectory() as d:
            db = Path(d) / "monitor.sqlite3"
            conn = sqlite3.connect(db)
            conn.execute("CREATE TABLE content (hash TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            conn.execute("CREATE TABLE cycle (id TEXT PRIMARY KEY, started TEXT, finished TEXT, status TEXT, hash TEXT)")
            conn.execute("INSERT INTO content VALUES ('h1', ?)", (json.dumps(PAYLOAD),))
            conn.execute("INSERT INTO cycle VALUES ('old', 'x', '2026-11-13T00:01:00+00:00', 'success', 'h1')")
            conn.execute("INSERT INTO cycle VALUES ('new', 'x', '2026-11-15T00:01:11+00:00', 'success', 'h1')")
            conn.execute("INSERT INTO cycle VALUES ('bad', 'x', '2026-11-16T00:01:00+00:00', 'failed', NULL)")
            conn.commit()
            conn.close()
            cycle, payload = p.latest_success_cycle(db)
            self.assertEqual(cycle["id"], "new")
            body = p.build_request({"source_factory_id": 1662664}, cycle, payload)
            self.assertEqual(body["collectedAt"], "2026-11-15T00:01:11+00:00")
            self.assertEqual(body["sourceOrgId"], "1662664")
            self.assertEqual(body["system"], "blacklake")
            self.assertEqual(list(body["datasets"]), ["report_output"])

    def test_unreadable_quantity_is_not_counted_as_zero(self):
        for bad in ("12kg", "", None, "NaN", True):
            payload = json.loads(json.dumps(PAYLOAD))
            payload["data"]["output"][1]["numberofgoodProducts"] = bad
            with self.assertRaises(p.UnreadableQuantity) as ctx:
                p.project_report_output(payload)
            self.assertIn("numberofgoodProducts 1 行", str(ctx.exception), repr(bad))
        payload = json.loads(json.dumps(PAYLOAD))
        del payload["data"]["output"][0]["numberofDefectives"]
        with self.assertRaises(p.UnreadableQuantity) as ctx:
            p.project_report_output(payload)
        self.assertIn("numberofDefectives 1 行", str(ctx.exception))

    def test_unreadable_quantity_exits_unmeasured_rc2(self):
        with tempfile.TemporaryDirectory() as d:
            payload = json.loads(json.dumps(PAYLOAD))
            payload["data"]["output"][0]["numberofgoodProducts"] = "坏数"
            db = Path(d) / "monitor.sqlite3"
            conn = sqlite3.connect(db)
            conn.execute("CREATE TABLE content (hash TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            conn.execute("CREATE TABLE cycle (id TEXT PRIMARY KEY, started TEXT, finished TEXT, status TEXT, hash TEXT)")
            conn.execute("INSERT INTO content VALUES ('h1', ?)", (json.dumps(payload),))
            conn.execute("INSERT INTO cycle VALUES ('c1', 'x', '2026-11-15T00:01:11+00:00', 'success', 'h1')")
            conn.commit()
            conn.close()
            cfg = Path(d) / "config.json"
            cfg.write_text(json.dumps({"db": str(db), "source_factory_id": 1}), encoding="utf-8")
            self.assertEqual(p.main(["push", "--config", str(cfg), "--dry-run"]), 2)

    def test_body_over_the_server_byte_limit_is_refused_locally(self):
        output = [{"endtimeofReport": f"2026-11-14 10:00:{i % 60:02d}", "productCode": f"CP{i}",
                   "productName": "很长的产品名" * 8, "processId": 1, "stockUnit": "KG",
                   "numberofgoodProducts": "1", "numberofDefectives": "0"} for i in range(4000)]
        payload = {"data": {"process": [{"id": 1, "name": "腌制"}], "output": output}}
        rows = p.project_report_output(payload)
        self.assertLessEqual(len(rows), p.MAX_ROWS)
        with self.assertRaises(SystemExit) as ctx:
            p.build_request({"source_factory_id": 1}, {"id": "c", "finished": "2026-11-15T00:01:11+00:00"}, payload)
        self.assertIn("字节", str(ctx.exception.code))

    def test_refuses_plain_http_to_remote_hosts(self):
        with self.assertRaises(SystemExit):
            p.post("http://example.invalid", "cxs_x", {})


if __name__ == "__main__":
    unittest.main()
