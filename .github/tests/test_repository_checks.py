"""Ensure edits to repository checks and their tooling inputs trigger verification."""

from pathlib import Path
import re
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / ".github/scripts"))

from ci_paths import classify

WORKFLOW = Path(__file__).resolve().parents[1] / 'workflows/ci.yml'


class RepositoryChecksTest(unittest.TestCase):
    def test_packaging_entry_points_are_manual_only(self):
        for name in ('build-android.yml', 'build-desktop.yml'):
            workflow = (WORKFLOW.parent / name).read_text()
            events = workflow.split('on:\n', 1)[1].split('\nconcurrency:', 1)[0]
            self.assertIn('  workflow_dispatch:', events)
            self.assertNotRegex(events, r'(?m)^  (push|pull_request):')
            self.assertNotIn('uses: ./.github/actions/ci-changes', workflow)
        self.assertIn('python3 scripts/check_translation_mechanics.py', WORKFLOW.read_text())

    def test_android_generator_changes_trigger_its_check(self):
        workflow = WORKFLOW.read_text()
        for event in ('push', 'pull_request'):
            block = re.search(rf'(?ms)^  {event}:\n(.*?)(?=^  \w|^\w|\Z)', workflow)[1]
            self.assertNotIn("paths:", block)
            for path in ('androidApp/build.gradle.kts', 'scripts/test_generate_android_strings.py'):
                self.assertTrue(classify([path])["android"], path)
        reusable = (WORKFLOW.parent / 'reusable-android-build.yml').read_text()
        self.assertIn('run: python3 scripts/test_generate_android_strings.py', reusable)

    def test_dmg_packaging_changes_trigger_desktop_checks(self):
        workflow = WORKFLOW.read_text()
        for event in ('push', 'pull_request'):
            block = re.search(rf'(?ms)^  {event}:\n(.*?)(?=^  \w|^\w|\Z)', workflow)[1]
            self.assertNotIn("paths:", block)
            for path in ('desktopApp/packaging-integrity.gradle.kts', 'scripts/test_dmg_packaging.py'):
                self.assertTrue(classify([path])["desktop"], path)
        reusable = (WORKFLOW.parent / 'reusable-desktop-verify.yml').read_text()
        self.assertIn('python3 scripts/test_dmg_packaging.py', reusable)

    def test_checks_and_tooling_inputs_trigger_both_events(self):
        workflow = WORKFLOW.read_text()
        commands = set(re.findall(r'^          python3 (\S+)\s*$', workflow, re.MULTILINE))
        self.assertIn('scripts/check_translation_mechanics.py', commands)
        self.assertIn('scripts/test_translation_mechanics.py', commands)
        self.assertIn('scripts/test_metromem.py', commands)
        self.assertIn('python3 -m unittest discover -s .github/tests', workflow)
        inputs = commands | {
            'scripts/build_appimage.sh',
            'shared/src/commonMain/composeResources/values/strings.xml',
            'shared/src/commonMain/composeResources/values-b+hi+Latn/strings.xml',
            'scripts/metromem',
            'desktopApp/packaging-launchers.gradle.kts',
            '.github/actions/upload-desktop-sentry/verify_metadata.py',
        }
        for event in ('push', 'pull_request'):
            block = re.search(rf'(?ms)^  {event}:\n(.*?)(?=^  \w|^\w|\Z)', workflow)[1]
            self.assertNotIn("paths:", block)
            for path in inputs:
                with self.subTest(event=event, path=path):
                    self.assertTrue(classify([path])["repository"], path)


if __name__ == '__main__':
    unittest.main()
