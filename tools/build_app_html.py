#!/usr/bin/env python3
"""Fabrique app/src/main/assets/app.html à partir de la page web (web/index.html) et du pont (web/shim.js)."""
import pathlib
root = pathlib.Path(__file__).resolve().parent.parent
page = (root / "web" / "index.html").read_text(encoding="utf-8")
shim = (root / "web" / "shim.js").read_text(encoding="utf-8")
head = ('<!doctype html><html lang="fr"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">'
        '<style>:root{padding-top:env(safe-area-inset-top,0px);padding-bottom:env(safe-area-inset-bottom,0px)}'
        'body{margin:0;font:14px system-ui,sans-serif}img{max-width:100%}[hidden]{display:none!important}</style>'
        '</head><body>')
out = head + "<script>" + shim.replace("</script", "<\\/script") + "</script>" + page + "</body></html>"
dest = root / "app" / "src" / "main" / "assets" / "app.html"
dest.parent.mkdir(parents=True, exist_ok=True)
dest.write_text(out, encoding="utf-8")
print("Écrit :", dest, len(out), "caractères")
