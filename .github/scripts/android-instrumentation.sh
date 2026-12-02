#!/usr/bin/env bash
set -euo pipefail
log="$RUNNER_TEMP/connected-android-test.log"
if ./gradlew --no-daemon :app:connectedDebugAndroidTest 2>&1 | tee "$log"; then
    exit 0
fi
python3 - "$log" <<'PY'
import re
import sys
from pathlib import Path
lines = Path(sys.argv[1]).read_text(errors='replace').splitlines()
if '* What went wrong:' in lines:
    i = lines.index('* What went wrong:')
    details = lines[i + 1:i + 10]
else:
    details = []
errors = [line for line in lines if re.search(r'^e: |INSTALL_FAILED|Caused by:|INSTRUMENTATION_FAILED|^> Task .* FAILED', line)]
for line in (errors[:10] + details)[:16]:
    if line.strip():
        print('::error::' + line.replace('%', '%25')[:1000])
PY
exit 1
