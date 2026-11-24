from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from scripts.ci import check_no_sentence_rules as gate


class WebCallbackBindingsTest(unittest.TestCase):
    path = 'web-admin/src/aiQueryRoute.ts'

    def findings(self, callback):
        before = b'function looksLikeWriteAction(question: string) { return false; }'
        after = f'''
const clues = new Set(["库存", "入库"]);
function looksLikeWriteAction(question: string) {{
  return Array.from(clues).some({callback});
}}
'''.encode()
        files = {self.path: {'looksLikeWriteAction': 'web_question'}}
        return gate.compare_sources(files, lambda _: before, lambda _: after)

    def assert_set_rules_blocked(self, callback):
        findings = self.findings(callback)
        self.assertEqual(len(findings), 2, findings)
        for finding, word in zip(findings, ('库存', '入库')):
            self.assertIn(f'added ["includes","{word}"]', finding)

    def test_typed_arrow_and_parentheses(self):
        callback = '(word: string) => question.includes(word)'
        for form in (callback, f'(({callback}))'):
            with self.subTest(form=form):
                self.assert_set_rules_blocked(form)

    def test_typed_async_arrow_with_default(self):
        self.assert_set_rules_blocked('async (word: string = "") => question.includes(word)')

    def test_destructuring_and_defaults(self):
        for pattern in ('{word = ""} = {}', '{term: word = ""} = {}', '[word = ""] = []'):
            with self.subTest(pattern=pattern):
                self.assert_set_rules_blocked(f'({pattern}) => question.includes(word)')

    def test_function_expression(self):
        self.assert_set_rules_blocked('function matches(word: string) { return question.includes(word); }')

    def test_keys_default_expressions_and_second_parameter_are_not_item_bindings(self):
        for pattern in ('{word: term} = {}', '[term = word] = []', 'item, word'):
            with self.subTest(pattern=pattern):
                self.assertEqual(self.findings(f'({pattern}) => question.includes(word)'), [])


class SentenceRulesTest(unittest.TestCase):
    java = 'backend/java/IntentKnowledgeBase.java'
    business = 'backend/java/BusinessQueryPhrases.java'
    python = 'backend/python/upload_daily_ask.py'
    web = 'web-admin/src/AIQuery.vue'
    phrase = 'phraseToIntentMapping.put("这个月业绩如何", "MONTHLY_FINANCIAL_CLOSE");'

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.git('init', '-q')
        self.write(self.java, f'class IntentKnowledgeBase {{ void initPhrases() {{\n    {self.phrase}\n}} }}\n')
        self.write(self.business, '''class BusinessQueryPhrases {
  static final Pattern STOCK = Pattern.compile("查库存");
  static final String FIRST = "查";
  static final String SECOND = "入库";
  String intentCode(String question) { return "NONE"; }
}\n''')
        self.write(self.python, 'import re\n_FORMS = {"daily": (r"日均", r"平均每天")}\n')
        self.write(self.web, '<script setup lang="ts">\nfunction looksLikeWriteAction(question: string) { return false; }\n</script>\n')
        self.registry = {self.java: {'initPhrases': 'java_map'}, self.business: {'STOCK': 'java_regex', 'intentCode': 'java_question'},
                         self.python: {'_FORMS': 'python_regex'}, self.web: {'looksLikeWriteAction': 'web_question'}}
        self.counts = {self.java: {'initPhrases': 1}, self.business: {'STOCK': 1, 'intentCode': 0},
                       self.python: {'_FORMS': 2}, self.web: {'looksLikeWriteAction': 0}}
        self.write_policy()
        self.commit()

    def git(self, *args):
        subprocess.run(['git', '-C', str(self.root), *args], check=True, capture_output=True)

    def commit(self):
        self.git('add', '.')
        self.git('-c', 'user.email=ci@example.invalid', '-c', 'user.name=CI', '-c', 'commit.gpgsign=false',
                 '-c', 'core.hooksPath=.git/no-hooks', 'commit', '-qm', 'fixture')

    def write(self, path, content):
        dest = self.root / path
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(content, encoding='utf-8')

    def replace(self, path, old, new):
        original = (self.root / path).read_text(encoding='utf-8')
        self.assertIn(old, original)
        self.write(path, original.replace(old, new, 1))

    def write_policy(self, **extra):
        self.write(gate.REGISTRY, json.dumps({'files': self.registry}))
        self.write(gate.BASELINE, json.dumps({'counts': self.counts, **extra}))

    def check_rc(self, expected, message, base='HEAD'):
        output_stream = StringIO()
        argv = ['check_no_sentence_rules.py', '--root', str(self.root), '--base-ref', base]
        with patch.object(sys, 'argv', argv), redirect_stdout(output_stream), redirect_stderr(output_stream):
            result = gate.main()
        output = output_stream.getvalue()
        self.assertEqual(expected, result, output)
        self.assertIn(message, output)

    def test_01_phrase_insertion_is_blocked(self):
        self.replace(self.java, self.phrase, self.phrase + ' phraseToIntentMapping.put("库存", "REPORT_KPI");')
        self.check_rc(1, 'added ["库存","REPORT_KPI"]')

    def test_02_multiline_pattern_edit_is_blocked(self):
        self.replace(self.business, 'Pattern.compile("查库存")', 'Pattern.compile(\n "查库存" + "|入库"\n)')
        self.check_rc(1, '查库存|入库')

    def test_05_registered_web_set_and_includes_is_blocked(self):
        self.replace(self.web, 'function looksLikeWriteAction(question: string) { return false; }', '''
const clues = new Set(["库存", "入库"]);
function looksLikeWriteAction(question: string) {
  return Array.from(clues).some((word) => question.includes(word));
}
''')
        self.check_rc(1, 'added ["includes","库存"]')

    def test_06_registered_java_multiline_matches_is_blocked(self):
        self.replace(self.business, 'return "NONE";', 'return question.matches(\n FIRST +\n SECOND\n) ? "STOCK" : "NONE";')
        self.check_rc(1, 'added ["matches","查入库"]')

    def test_unregistered_java_is_advisory_only(self):
        path = 'backend/java/Outside.java'
        self.write(path, 'class Outside { boolean match(String question) { return question.matches("查库存"); } }')
        self.git('add', path)
        self.check_rc(0, 'advisory: backend/java/Outside.java')

    def test_10_candidate_exception_cannot_override(self):
        self.write_policy(allowlist=[{'path': self.java, 'reason': 'self approved'}])
        self.check_rc(1, 'unknown policy keys')

    def test_11_ceiling_only_increase_is_blocked(self):
        self.counts[self.java]['initPhrases'] += 1
        self.write_policy()
        self.check_rc(1, 'ceiling raised 1 -> 2')

    def test_registry_removal_is_blocked(self):
        self.registry.pop(self.python)
        self.counts.pop(self.python)
        self.write_policy()
        self.check_rc(1, 'removed or changed backend/python/upload_daily_ask.py:_FORMS')

    def test_12_equal_count_replacement_is_blocked(self):
        self.replace(self.java, self.phrase, 'phraseToIntentMapping.put("库存", "REPORT_KPI");')
        self.check_rc(1, 'added ["库存","REPORT_KPI"]')

    def test_same_phrase_with_new_intent_is_blocked(self):
        self.replace(self.java, 'MONTHLY_FINANCIAL_CLOSE', 'REPORT_KPI')
        self.check_rc(1, 'added ["这个月业绩如何","REPORT_KPI"]')

    def test_python_table_equal_count_replacement_is_blocked(self):
        self.replace(self.python, '平均每天', '每日平均')
        self.check_rc(1, '每日平均')

    def test_13_entity_and_answer_cleaning_regexes_are_advisory_only(self):
        with (self.root / self.python).open('a', encoding='utf-8') as out:
            out.write(r'''ISO = re.compile(r"\d{4}-\d{2}-\d{2}")
JOIN = re.compile(r"介于|between|tra|fra")
UNIT = re.compile(r"kg|公斤")
ANSWER = re.compile(r"样本统计|sample")
''')
        self.check_rc(0, 'sentence rules: PASS')

    def test_14_comment_is_ignored(self):
        self.replace(self.java, self.phrase, f'// {self.phrase}\n{self.phrase}')
        self.replace(self.business, 'Pattern.compile("查库存")', 'Pattern.compile(/* note */ "查库存")')
        self.check_rc(0, 'sentence rules: PASS')

    def test_reordering_a_table_is_allowed(self):
        self.replace(self.python, '(r"日均", r"平均每天")', '(r"平均每天", r"日均")')
        self.check_rc(0, 'sentence rules: PASS')

    def test_15_17_delete_then_regrow(self):
        self.replace(self.java, self.phrase, '// deleted')
        self.check_rc(0, 'sentence rules: PASS')
        self.commit()
        self.replace(self.java, '// deleted', self.phrase)
        self.check_rc(1, 'added ["这个月业绩如何","MONTHLY_FINANCIAL_CLOSE"]')

    def test_16_missing_target_is_instrument_error(self):
        self.check_rc(2, 'sentence rules: ERROR', base='absent-base')

    def test_parse_error_is_instrument_error(self):
        self.write(self.python, 'def unfinished(\n')
        self.check_rc(2, 'sentence rules: ERROR')


if __name__ == '__main__':
    unittest.main()
