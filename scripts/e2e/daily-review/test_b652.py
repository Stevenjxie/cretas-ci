import importlib.util
import tempfile
import unittest
from pathlib import Path

_path = Path(__file__).resolve().parents[1] / "answer_sources" / "check_b652.py"
_spec = importlib.util.spec_from_file_location("check_b652", _path)
check = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(check)


STOCK = "已设置安全库存的原材料暂无低库存预警项。\n来源：当前可见原料库存与安全库存设置，快照 2026-12-15T16:44:04Z"
DASH = "来源：生产仪表盘，当前快照 2026-12-15T16:47:32Z（不含销售收入和订单）\n今日新建生产批次：0，全部进行中批次：48\n今日产量：0 kg"


class AnswerSources(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.answers = {
            "feature-warehouse": STOCK,
            "feature-purchaser": STOCK,
            "business-purchaser": DASH,
            "business-sales": DASH,
        }
        for case, answer in self.answers.items():
            self.write(case, answer)

    def write(self, case, answer):
        path = self.root / f"c5b-{case}.answer.txt"
        path.write_text(answer, encoding="utf-8-sig")
        return path

    def test_each_original_entry_requires_its_own_source(self):
        self.assertEqual(check.audit(self.root), (0, dict.fromkeys(self.answers, "match")))
        for case, answer in self.answers.items():
            with self.subTest(case=case):
                self.write(case, "\n".join(line for line in answer.splitlines()
                                           if not line.startswith("来源")))
                expected = dict.fromkeys(self.answers, "match")
                expected[case] = "source_mismatch"
                self.assertEqual(check.audit(self.root), (1, expected))
                self.write(case, answer)

    def test_wrong_scope_or_invalid_snapshot(self):
        for answer in (DASH.replace("不含", "包含"), DASH.replace("订单", ""),
                       DASH.replace("2026-12-15", "2026-02-30"), STOCK):
            with self.subTest(answer=answer):
                self.write("business-sales", answer)
                self.assertEqual(check.audit(self.root)[0], 1)
        self.write("business-sales", DASH)
        self.write("feature-purchaser", STOCK.replace("可见", "全部"))
        self.assertEqual(check.audit(self.root)[0], 1)

    def test_missing_empty_clarification_and_source_only_are_inconclusive(self):
        for text in ("", "请选择您实际想做的操作：仪表盘总览", DASH.splitlines()[0]):
            self.write("business-sales", text)
            self.assertEqual(check.audit(self.root)[0], 2)
        self.write("business-sales", DASH).unlink()
        self.write("business-warehouse", DASH)
        self.assertEqual(check.audit(self.root)[0], 2)
        self.write("feature-warehouse", "有 1 种原料低于安全库存：")
        self.assertEqual(check.audit(self.root)[0], 1)


if __name__ == "__main__":
    unittest.main()
