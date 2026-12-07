import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


class UnitReportTests(unittest.TestCase):
    def run_report(self, *reports):
        with tempfile.TemporaryDirectory() as directory:
            for index, report in enumerate(reports):
                (Path(directory) / f'TEST-{index}.xml').write_text(report, encoding='utf-8')
            return subprocess.run(
                [sys.executable, str(Path(__file__).with_name('report-unit-tests.py')), directory],
                capture_output=True, text=True,
            )

    def test_failure_message_and_error_stack_are_reported_and_fail(self):
        result = self.run_report('''<testsuite tests="3" failures="1" errors="1" skipped="1">
          <testcase classname="WorkspaceTest" name="keepsCache">
            <failure message="Expected 100%&#10;Got 0%"/>
          </testcase>
          <testcase classname="WorkspaceTest" name="opensDatabase">
            <error>java.lang.IllegalStateException: Database unavailable
            at dev.repositorytracker.WorkspaceTest</error>
          </testcase>
          <testcase name="optional"><skipped/></testcase>
        </testsuite>''')
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn('::error::WorkspaceTest.keepsCache: Expected 100%25 | Got 0%25', result.stdout)
        self.assertIn('::error::WorkspaceTest.opensDatabase: java.lang.IllegalStateException: Database unavailable', result.stdout)
        self.assertIn('tests=3, failures=1, errors=1, skipped=1', result.stdout)

    def test_passing_reports_are_summarized(self):
        result = self.run_report('<testsuite tests="1" failures="0" errors="0" skipped="0"><testcase name="ok"/></testsuite>')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('tests=1, failures=0, errors=0, skipped=0', result.stdout)

    def test_missing_empty_and_malformed_reports_do_not_pass(self):
        for reports in [(), ('<testsuite tests="0"/>',), ('<testsuite',)]:
            with self.subTest(reports=reports):
                result = self.run_report(*reports)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn('::error::', result.stdout)
