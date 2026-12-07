"""Summarize Gradle's JUnit XML and emit GitHub Actions failure annotations."""
import sys
from pathlib import Path
from xml.etree import ElementTree as ET


def annotation(level, message):
    escaped = message.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')
    print(f'::{level}::{escaped}')


def report(directory):
    paths = sorted(directory.glob('TEST-*.xml'))
    if not paths:
        annotation('error', 'No release unit test reports were generated')
        return 1

    counts = dict.fromkeys(('tests', 'failures', 'errors', 'skipped'), 0)
    invalid = False
    failed_case = False
    for path in paths:
        try:
            suite = ET.parse(path).getroot()
            suite_counts = {key: int(suite.get(key, 0)) for key in counts}
        except (OSError, ET.ParseError, ValueError) as error:
            annotation('error', f'Cannot read {path.name}: {error}')
            invalid = True
            continue
        for key, value in suite_counts.items():
            counts[key] += value
        for case in suite.iter('testcase'):
            failure = case.find('failure')
            if failure is None:
                failure = case.find('error')
            if failure is not None:
                failed_case = True
                reason = (failure.get('message') or '').strip() or (failure.text or '').strip() or 'No failure details'
                details = ' | '.join(reason.splitlines()[:5])[:1000]
                name = '.'.join(filter(None, (case.get('classname'), case.get('name'))))
                annotation('error', f'{name}: {details}')

    annotation('notice', 'Release unit test results: ' + ', '.join(f'{key}={value}' for key, value in counts.items()))
    if counts['tests'] <= 0:
        annotation('error', 'No release unit tests were reported')
        return 1
    return int(invalid or failed_case or counts['failures'] > 0 or counts['errors'] > 0)


if __name__ == '__main__':
    sys.exit(report(Path(sys.argv[1])))
