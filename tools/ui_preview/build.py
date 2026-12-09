"""Rebuilds preview.html from the app's index.html: no CSP, a <base> into xmusic/ui, the mock bridge.

Run, then serve the project root (http.server on 8765) and open /tools/ui_preview/preview.html?theme=dark&signed=1.
"""
import re
from pathlib import Path

root = Path(__file__).resolve().parents[2]
html = (root / "xmusic" / "ui" / "index.html").read_text(encoding="utf-8")
html = re.sub(r'<meta http-equiv="Content-Security-Policy".*?>\s*', "", html, flags=re.S)
html = html.replace("<head>", '<head>\n  <base href="/xmusic/ui/">', 1)
html = html.replace('<script src="app.js"></script>', '<script src="app.js"></script>\n<script src="/tools/ui_preview/mock.js"></script>')
(Path(__file__).parent / "preview.html").write_text(html, encoding="utf-8")
print("preview.html rebuilt")

import json
import sys

sys.path.insert(0, str(root))
from xmusic.i18n import EN  # noqa: E402

(Path(__file__).parent / "i18n.json").write_text(json.dumps(EN, ensure_ascii=False), encoding="utf-8")
print("i18n.json written")
