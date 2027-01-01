#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Check or refresh the reviewed Kindle rule files without linking the two repositories."""
import argparse
from pathlib import Path

FILES = (
    'reading_formats.rs', 'rules/LICENSE-MIT.txt', 'rules/html.rs', 'rules/jsonpath.rs',
    'rules/rule_analyzer.rs', 'rules/list.rs', 'rules/web_font.rs', 'rules/page_state.rs', 'rules/public_reading.rs', 'rules/script_value.rs', 'rules/script_library.rs', 'rules/web_auth.rs',
    'rules/script_prelude.js', 'script_selectors.rs', 'script_selectors.js', 'script_namespaces.js', 'script_utf8.js',
    'rules/login_form.rs', 'rules/login_response.rs', 'rules/legacy_script.rs', 'rules/url_script.rs', 'rules/script_store.rs',
    'script_request.rs', 'script_request.js', 'script_http.js', 'script_dates.rs',
    'jsoup.rs', 'java_regex.rs', 'review_rules.rs', 'android_chinese.rs',
    'data/android-s2t.txt', 'data/android-t2s.txt', 'data/android-t2s-exclude.txt',
    'data/README.md', 'data/quick-chinese-transfer-APACHE-2.0.txt',
)


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument('kindle', type=Path, help='Path to Legado plus for Kindle')
    args.add_argument('--update', action='store_true', help='Copy only the files listed above')
    options = args.parse_args()
    dest = Path(__file__).resolve().parent / 'shared/engine'
    data = {name: (options.kindle / 'engine' / name).read_bytes() for name in FILES}
    changed = []
    for name, content in data.items():
        path = dest / name
        if path.is_file() and path.read_bytes() == content:
            continue
        changed.append(name)
        if options.update:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
    if changed and not options.update:
        raise SystemExit('Shared source files differ: ' + ', '.join(changed))
    print(f'Checked {len(FILES)} shared files. Updated {len(changed)}.')


if __name__ == '__main__':
    main()
