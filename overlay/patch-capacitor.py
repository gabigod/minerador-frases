#!/usr/bin/env python3
"""Conserta o servidor local do Capacitor: pedido de trecho (Range) de arquivo do celular
passa a devolver so o trecho pedido (antes devolvia o arquivo inteiro desde o byte 0).
Roda no GitHub Actions depois do npm ci. Falha de proposito se o codigo do Capacitor mudou."""
import pathlib
import shutil
import sys

root = pathlib.Path("node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor")
ws = root / "WebViewLocalServer.java"
src = ws.read_text()

old = """        if (rangeString != null) {
            InputStream responseStream = new LollipopLazyInputStream(handler, request);"""
new = """        if (rangeString != null) {
            if (path != null && path.startsWith(capacitorFileStart)) {
                WebResourceResponse partial = RangeFile.respond(path, rangeString, handler.buildDefaultResponseHeaders(), handler.getEncoding());
                if (partial != null) {
                    return partial;
                }
            }
            InputStream responseStream = new LollipopLazyInputStream(handler, request);"""

if "RangeFile.respond" not in src:
    if src.count(old) != 1:
        sys.exit("ERRO: trecho esperado nao encontrado em WebViewLocalServer.java (versao do Capacitor mudou?)")
    ws.write_text(src.replace(old, new))
shutil.copy("overlay/RangeFile.java", root / "RangeFile.java")
assert "RangeFile.respond" in ws.read_text()
print("Capacitor: Range de arquivos locais corrigido")
