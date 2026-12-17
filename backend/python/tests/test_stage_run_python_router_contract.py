import importlib.util
import json
import logging
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

# Python Gate runs backend/python/tests; scripts/stage has no CI of its own, so this is the only
# place router drift can turn the local stage guard red.
PYTHON_ROOT = Path(__file__).resolve().parents[1]
HERE = PYTHON_ROOT.parents[1] / "scripts" / "stage"
SETTINGS = json.loads((HERE / "ask-models.json").read_text(encoding="utf-8"))

# Same import shape run-python.py uses on stage: backend/python on sys.path, `common.llm_router`.
if str(PYTHON_ROOT) not in sys.path:
    sys.path.insert(0, str(PYTHON_ROOT))
from common import llm_router as router  # noqa: E402

_spec = importlib.util.spec_from_file_location("stage_run_python", HERE / "run-python.py")
run_python = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(run_python)

CHOICE_ENV = {"LLM_EGRESS_PROXY": "socks5h://127.0.0.1:1080", "LLM_OPENAI_API_KEY": "test-key"}


class DummyApp:
    def __init__(self):
        self.middlewares = []

    def middleware(self, kind):
        def register(function):
            self.middlewares.append((kind, function))
            return function
        return register


class StageModelGuardTest(unittest.TestCase):
    def setUp(self):
        # The developer machine may have Luna configured; start every test with it off.
        patcher = mock.patch.dict(os.environ, {"LLM_ALIYUN_ENABLED": "1"})
        patcher.start()
        self.addCleanup(patcher.stop)
        for name in CHOICE_ENV:
            os.environ.pop(name, None)
        self.original_refusal = router._refuse_reason
        self.logger = logging.getLogger(router.__name__)
        self.handlers = list(self.logger.handlers)
        self.level = self.logger.level
        self.addCleanup(self.restore)

    def restore(self):
        router._refuse_reason = self.original_refusal
        self.logger.handlers[:] = self.handlers
        self.logger.setLevel(self.level)

    def configure(self):
        app = DummyApp()
        run_python.configure_stage_models(app, router)
        return app

    def router_accepts(self, pair):
        # Independent oracle: the router's own refusal, tried the ways the router really calls a pair.
        return any(self.original_refusal(*pair, **kw) is None
                   for kw in [{}, {"workspace": True}] + [{"fallback_slot": s.value} for s in router.SLOT])

    def stage_pairs(self):
        """A/C pairs in the router's free chains that the router does not refuse today."""
        return [p for p in router.stage_allowed_pairs() if p[0] in SETTINGS["accounts"] and self.router_accepts(p)]

    def test_configures_against_the_real_router_without_private_names(self):
        app = self.configure()
        self.assertEqual([kind for kind, _ in app.middlewares], ["http"])

    def test_router_free_set_is_non_empty_and_has_no_banned_or_paid_model(self):
        pairs = router.stage_allowed_pairs()
        self.assertTrue(self.stage_pairs(), "no A/C pair in the router's free chains")
        for account, model in pairs:
            self.assertNotIn(account, router._PAID_ACCOUNTS)
            self.assertFalse(router.is_paid_denied(model), model)
            for banned in SETTINGS["banned"]:
                self.assertFalse(model.lower().startswith(banned), model)
        self.assertTrue(set(router.ALIYUN_DECISION_PAIRS) <= set(pairs))

    def test_model_outside_the_router_chains_is_refused(self):
        self.configure()
        known = set(router.stage_allowed_pairs())
        outside = ("aliyun_a_vl", "model-not-in-any-router-chain")
        self.assertNotIn(outside, known)
        self.assertEqual(router._refuse_reason(*outside), "stage_model_not_approved")
        for banned in SETTINGS["banned"]:
            self.assertEqual(router._refuse_reason("aliyun_c_vl", banned), "stage_model_not_approved")
        self.assertEqual(router._refuse_reason("aliyun_c_vl", "qwen-max"), "stage_model_not_approved")

    def test_stage_glm_requires_cap_and_decision_slot(self):
        os.environ.update(STAGE_DECISION_PROVIDER='aliyun_c_vl/glm-5.4', STAGE_DECISION_CAP='60',
                          STAGE_DECISION_COUNTER='fixture', AI_DECISION_GLM_ENABLED='1')
        token = router._CHOICE_PAIR.set(('aliyun_c_vl', 'glm-5.4'))
        try:
            self.configure()
            self.assertIsNone(router._refuse_reason('aliyun_c_vl', 'glm-5.4', fallback_slot='decision'))
            self.assertEqual(router._refuse_reason('aliyun_c_vl', 'glm-5.4', fallback_slot='chat'), 'stage_model_not_approved')
            os.environ.pop('STAGE_DECISION_CAP')
            self.assertEqual(router._refuse_reason('aliyun_c_vl', 'glm-5.4', fallback_slot='decision'), 'stage_model_not_approved')
        finally:
            router._CHOICE_PAIR.reset(token)

    def test_model_the_router_routes_to_is_not_refused_by_the_guard(self):
        pair = self.stage_pairs()[0]
        expected = self.original_refusal(*pair)
        self.configure()
        self.assertNotEqual(router._refuse_reason(*pair), "stage_model_not_approved")
        self.assertEqual(router._refuse_reason(*pair), expected)
        # The router calls with keyword flags; the wrapper must pass them through.
        decision = ("aliyun_c_vl", "decision-model")
        self.assertEqual(router._refuse_reason(*decision, workspace=True),
                         self.original_refusal(*decision, workspace=True))

    def test_choice_pair_follows_router_enablement(self):
        choice = tuple(router.DECISION_CHOICE_PAIR)
        self.configure()
        self.assertEqual(router._refuse_reason(*choice), "stage_model_not_approved")
        router._refuse_reason = self.original_refusal
        with mock.patch.dict(os.environ, CHOICE_ENV):
            self.assertTrue(router.decision_choice_enabled())
            run_python.configure_stage_models(DummyApp(), router)
            self.assertNotEqual(router._refuse_reason(*choice), "stage_model_not_approved")

    def test_writes_the_allowed_set_for_smoke_when_a_models_file_is_configured(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "ask-allowed-models.json"
            with mock.patch.dict(os.environ, {"STAGE_ASK_MODELS_FILE": str(target)}):
                self.configure()
            rows = json.loads(target.read_text(encoding="utf-8"))
        written = {(row["account"], row["model"]) for row in rows}
        self.assertEqual(written, set(self.stage_pairs()))
        self.assertTrue(written)
        for _, model in written:
            self.assertFalse(router.is_paid_denied(model), model)

    def test_no_models_file_is_written_without_the_env_var(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.dict(os.environ):
            os.environ.pop("STAGE_ASK_MODELS_FILE", None)
            before = os.getcwd()
            os.chdir(directory)
            try:
                self.configure()
                self.assertEqual(list(Path(directory).iterdir()), [])
            finally:
                os.chdir(before)

    def test_launcher_and_smoke_agree_on_the_models_file(self):
        up = (HERE / "up.ps1").read_text(encoding="utf-8")
        smoke = (HERE / "smoke.ps1").read_text(encoding="utf-8")
        self.assertIn("STAGE_ASK_MODELS_FILE = Join-Path $run 'ask-allowed-models.json'", up)
        self.assertIn("Join-Path $run 'ask-allowed-models.json'", smoke)
        self.assertIn("$configuredModels.Count -gt 0", smoke)

    def test_recorded_set_is_stage_accounts_and_excludes_pairs_the_router_refuses_today(self):
        expired = ("aliyun_b_vl", "deepseek-v4.1-flash")
        live = self.stage_pairs()[0]
        pairs = router.stage_allowed_pairs()
        self.assertIn(expired, pairs, "fixture pair left the router chains; pick another expired registry pair")
        self.assertIsNotNone(self.original_refusal(*expired), "fixture pair is no longer refused by the router")
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "ask-allowed-models.json"
            with mock.patch.dict(os.environ, {"STAGE_ASK_MODELS_FILE": str(target)}):
                self.configure()
            rows = json.loads(target.read_text(encoding="utf-8"))
        recorded = {(row["account"], row["model"]) for row in rows}
        self.assertNotIn(expired, recorded)
        self.assertNotIn(("aliyun_a_vl", "qwen3.8-flash"), recorded)
        self.assertEqual({account for account, _ in recorded} - set(SETTINGS["accounts"]), set())
        self.assertNotIn(tuple(router.DECISION_CHOICE_PAIR), recorded)
        self.assertEqual(recorded, set(self.stage_pairs()))
        self.assertIn(live, recorded)

    def test_stage_defaults_separate_decision_and_base(self):
        os.environ.pop("LLM_ALIYUN_ENABLED")
        os.environ.pop("LLM_ALIYUN_DECISION_ENABLED", None)
        self.configure()
        for pair in router.ALIYUN_DECISION_PAIRS:
            self.assertIsNone(router._refuse_reason(*pair, workspace=True))
        first = router._build_chain(router.SLOT.DECISION)[0]
        self.assertIsNone(router._slot_refuse_reason(router.SLOT.DECISION, *first))
        self.assertEqual(router._slot_refuse_reason(router.SLOT.CHAT, *first), "provider_disabled")
        self.assertIsNone(router._refuse_reason("local_canada", "qwen3:8b"))

    def test_stage_off_excludes_all_three_accounts_and_accepts_local(self):
        os.environ["LLM_ALIYUN_DECISION_ENABLED"] = "0"
        os.environ.pop("LLM_ALIYUN_ENABLED")
        self.configure()
        for account in SETTINGS["accounts"]:
            self.assertEqual(router._refuse_reason(account, "decision-model", workspace=True),
                             "stage_model_not_approved")
        self.assertIsNone(router._refuse_reason("local_canada", "qwen3:8b"))

    def test_stage_includes_account_b_like_production(self):
        # Production's chains route to B first; a stage without B has no generative model for Ask
        # (ACC-ASK9 r5 on 12-12 measured 18/18 calls on C decision only). Steve approved B on stage 12-12.
        self.assertIn("aliyun_b_vl", SETTINGS["accounts"])
        self.assertIn("LLM_ALIYUN_B_API_KEY", SETTINGS["environment"])
        b_pairs = [pair for pair in self.stage_pairs() if pair[0] == "aliyun_b_vl"]
        self.assertTrue(b_pairs, "router accepts no account-B pair on stage today")

    def test_launcher_only_passes_choice_settings_with_explicit_opt_in(self):
        up = (HERE / "up.ps1").read_text(encoding="utf-8")
        self.assertIn("(Get-StageSetting CRETAS_STAGE_ALLOW_CHOICE_MODEL) -eq '1'", up)
        self.assertIn("if ($approved -and $allowChoice -and $choiceSettings.Count", up)

    def test_fails_loudly_when_the_router_accessor_is_missing(self):
        fake = mock.Mock(spec=[name for name in dir(router) if name != "stage_allowed_pairs"])
        with self.assertRaisesRegex(RuntimeError, "stage_allowed_pairs"):
            run_python.configure_stage_models(DummyApp(), fake)

    def test_fails_loudly_when_the_router_returns_no_pairs(self):
        with mock.patch.object(router, "stage_allowed_pairs", return_value=[]):
            with self.assertRaisesRegex(RuntimeError, "no free model pairs"):
                run_python.configure_stage_models(DummyApp(), router)

    def test_banned_model_in_router_output_is_still_refused(self):
        routed = self.stage_pairs()[0]
        leaked = [("aliyun_a_vl", "qwen3.8-flash"), routed]
        with mock.patch.object(router, "stage_allowed_pairs", return_value=leaked):
            run_python.configure_stage_models(DummyApp(), router)
        self.assertEqual(router._refuse_reason("aliyun_a_vl", "qwen3.8-flash"), "stage_model_not_approved")
        self.assertNotEqual(router._refuse_reason(*routed), "stage_model_not_approved")


class ModelEventTest(unittest.TestCase):
    def match(self, line):
        matched = run_python.model_event.fullmatch(line)
        if not matched:
            return None
        return matched.groups()[:2] if matched[1] else matched.groups()[2:]

    def test_matches_todays_router_log_lines(self):
        cases = {
            "[llm_router] slot=chat OK via aliyun_a_vl/qwen4-max elapsed_ms=812 chain_ms=900": ("aliyun_a_vl", "qwen4-max"),
            "[llm_router] slot=insights OK via aliyun_c_vl/kimi-k3.1-pro elapsed_ms=5 chain_ms=9 waited_ms=3":
                ("aliyun_c_vl", "kimi-k3.1-pro"),
            "[llm_router] aliyun decision OK via aliyun_c_vl/decision-model (123ms model)":
                ("aliyun_c_vl", "decision-model"),
            "[llm_router] aliyun decision OK via aliyun_c_vl/decision-model (Nonems model)":
                ("aliyun_c_vl", "decision-model"),
            "[llm_router] decision OK via openai/gpt-6-luna": ("openai", "gpt-6-luna"),
            "[llm_router_stream] slot=chat streaming via aliyun_a_vl/qwen4-max": ("aliyun_a_vl", "qwen4-max"),
            "[llm_router] slot=chat aliyun_a_vl/qwen4-max busy - trying next candidate": None,
        }
        for line, expected in cases.items():
            self.assertEqual(self.match(line), expected, line)

    def test_router_source_still_emits_the_formats_the_regex_reads(self):
        source = (PYTHON_ROOT / "common" / "llm_router.py").read_text(encoding="utf-8")
        for fragment in (
            'f"[llm_router] slot={slot.value} OK via {account}/{model} elapsed_ms=',
            'f"[llm_router] aliyun decision OK via {cb_key} (',
            'f"[llm_router] decision OK via {cb_key}"',
            'f"[llm_router_stream] slot={slot.value} streaming via {account}/{model}"',
        ):
            self.assertIn(fragment, source)

    def test_handler_records_allowed_models_for_an_ask_identity_only(self):
        logger = logging.getLogger(router.__name__)
        original, handlers, level = router._refuse_reason, list(logger.handlers), logger.level
        try:
            with tempfile.TemporaryDirectory() as directory:
                target = Path(directory) / "ask-models.jsonl"
                models = Path(directory) / "ask-allowed-models.json"
                with mock.patch.dict(os.environ, {"STAGE_ASK_OBSERVATIONS": str(target), "STAGE_ASK_MODELS_FILE": str(models)}):
                    run_python.configure_stage_models(DummyApp(), router)
                    logger.setLevel(logging.INFO)
                    row = json.loads(models.read_text(encoding="utf-8"))[0]
                    pair = (row["account"], row["model"])
                    line = "[llm_router] slot=chat OK via %s/%s elapsed_ms=1 chain_ms=2" % pair
                    logger.info(line)  # no ask identity: not recorded
                    self.assertFalse(target.exists())
                    token = run_python.ask_id.set("stage-ask-" + "a" * 36)
                    try:
                        logger.info(line)
                        logger.info("[llm_router] slot=chat OK via aliyun_a_vl/not-routed elapsed_ms=1 chain_ms=2")
                    finally:
                        run_python.ask_id.reset(token)
                    rows = [json.loads(row) for row in target.read_text(encoding="utf-8").splitlines()]
                self.assertEqual(rows, [{"identity": "stage-ask-" + "a" * 36, "account": pair[0], "model": pair[1]}])
        finally:
            router._refuse_reason = original
            logger.handlers[:] = handlers
            logger.setLevel(level)


if __name__ == "__main__":
    unittest.main()
