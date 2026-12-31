#!/usr/bin/env python3
"""Compare the phone's TXT importer with a local Kindle host worker. No network or emulator."""
from base64 import b64decode
from hashlib import sha256
import json
from pathlib import Path
from subprocess import run
import sys
from tempfile import TemporaryDirectory

app = Path(__file__).resolve().parents[1] / "app/src"
src = app / "main/features/layout/org/legado/plus"
tests = app / "test/java/org/legado/plus"
worker = Path(sys.argv[1]).resolve()


def document(raw):
    h = 0xcbf29ce484222325
    for octet in raw:
        h = ((h ^ octet) * 0x100000001b3) & ((1 << 64) - 1)
    return f"{h:016x}"


def fixture():
    book = "第一章 纸船\r\n海🛶𠀀 海岸边有一张纸船。申时，它从画里驶向远方。\r\n第二章 远行\n哇。"
    yield b"\xef\xbb\xbf" + book.encode()
    yield book.encode("utf-16")
    yield book.encode("utf-16-be")
    yield book.encode("utf-16-le")
    yield ("第1章\n" + "𠀀檐下落雨，窗里还亮着灯。" * 5000 + "\n第二章 信封\n最后一行。").encode("gb18030")
    yield (" \t\n　序言\t\n一\r\n\r\n　 第 壹佰 章轉身 \n\n第３節\n後記\f尾声\nChapter 44\n").encode()
    yield ("\n前言\n" + "a" * 65524 + "\r\n" + "𠀀" * 97000 + "\n第○回 续\n完成\r").encode()
    yield ("🛶" * 70000 + "\n第一话\n" + "x" * 98304 + "第2章不能切\n第三话新的一行\n").encode()
    yield ("第1章" + "十" * 57 + "\n第2章" + "十" * 58 + "\n第3章  停泊\n").encode()
    yield ("序\n" + "甲" * 32766 + "\n第一章\n" + ("甲 乙\n" * 66000) + "后记\n尾页").encode()


with TemporaryDirectory() as tmp:
    root = Path(tmp)
    inbox = root / "inbox/books"
    inbox.mkdir(parents=True)
    run(["javac", "--release", "17", "-encoding", "UTF-8", "-d", root, src / "TxtIndex.java",
         src / "TxtPosition.java", tests / "TxtIndexTest.java"], check=True)

    def call(op, **fields):
        p = run([worker, root / "state"], input=json.dumps(dict(op=op, **fields)), capture_output=True,
                text=True, check=True, timeout=30)
        reply = json.loads(p.stdout)
        assert reply["ok"], reply
        return reply["result"]

    samples = list(fixture())
    for i, raw in enumerate(samples):
        (inbox / f"{i}.txt").write_bytes(raw)
    result = call("import_local_books", inbox=str(inbox.parent))
    assert result["added"] == len(samples), result
    shelf = {b["bookUrl"]: b for b in call("shelf")}
    chapters = 0
    for i, raw in enumerate(samples):
        url = "local://" + sha256(raw).hexdigest()
        assert shelf[url]["tocUrl"] == url
        toc = call("toc", source="local-book", url=url)
        phone = run(["java", "-cp", root, "org.legado.plus.TxtIndexTest", inbox / f"{i}.txt",
                     root / "raw", root / "index", url], capture_output=True, text=True, timeout=30)
        assert phone.returncode == 0, (i, phone.stderr)
        lines = phone.stdout.splitlines()
        assert len(toc) == len(lines), (i, len(toc), len(lines))
        for chapter, line in zip(toc, lines):
            key, title, body, fingerprint = line.split("\t")
            assert chapter["url"] == key and chapter["name"] == b64decode(title).decode(), (i, chapter)
            text = call("content", source="local-book", url=key)["body"].encode()
            assert text == b64decode(body) and chapter["readingBytes"] == len(text), (i, key)
            assert fingerprint == document(text), (i, key)
            chapters += 1
    print(f"Kindle worker and Android TXT matched: {len(samples)} originals, {chapters} sections")
