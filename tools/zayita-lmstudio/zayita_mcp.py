"""Local, read-only source search for LM Studio on Windows."""

import argparse
from contextlib import closing
from html.parser import HTMLParser
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import sys
from tempfile import NamedTemporaryFile
import unicodedata


SERVER_NAME = "zayita"
TOOL_NAME = "zayita_search"
TITLE = "זיתא · תשובות ממקורות"
INSTRUCTIONS = """1. לפני המענה קרא ל־zayita_search. השתמש בשם ובמילים מרכזיות מהשאלה, בלי לנחש פרטים.
2. אם המקורות רק מזכירים את הנושא, חפש שוב במילים אחרות או בשם בלבד.
3. ענה בעברית, עד שלושה משפטים. לכל טענה מצא בטקסט המקור מילים שתומכות בה. שלב ציטוט קצר ומדויק שמראה את התמיכה. השמט טענה שאין לה תמיכה.
4. ייחס כל פרט לספר שממנו התקבל. אם ספר מפרש פסוק, כתוב ״לפי הפירוש״. אל תייחס את הפירוש לפסוק ואל תוסיף מראה מקום מהזיכרון.
5. אחרי כל טענה העתק את קישור המקור בשלמותו ובאותה שורה, בפורמט [שם המקור](קישור). בלי לוכסן לפני הסוגריים ובלי קישור בשורה נפרדת.
אם אין בטקסט תשובה לשאלה, כתוב: לא מצאתי בזיתא מקור שעונה על השאלה."""
TOOL = {
    "name": TOOL_NAME,
    "title": "חיפוש מקורות בזיתא",
    "description": (
        "מוצא קטעים מספרי זיתא עם קישור לציטוט. חפש בשם ובמילים מהשאלה. "
        "אם מצאת רק אזכור, נסה שוב בניסוח אחר. "
        "ענה רק לפי טקסט המקור והעתק את קישור ה־Markdown בדיוק."
    ),
    "inputSchema": {
        "type": "object",
        "properties": {
            "query": {
                "type": "string",
                "description": "כמה מילות חיפוש בעברית",
                "minLength": 1,
                "maxLength": 160,
            },
        },
        "required": ["query"],
        "additionalProperties": False,
    },
    "annotations": {"readOnlyHint": True, "openWorldHint": False},
}


class SearchError(Exception):
    pass


class SourceText(HTMLParser):
    def __init__(self):
        super().__init__()
        self.parts = []

    def handle_data(self, data):
        self.parts.append(data)

    def handle_starttag(self, tag, attrs):
        if tag in {"br", "div", "li", "p", "tr"}:
            self.parts.append(" ")


def zayita_paths():
    install = Path(os.environ["LOCALAPPDATA"]) / "Programs" / "zayita"
    config_path = install / "app" / "zayita.cfg"
    if not config_path.is_file():
        install = Path(os.environ["ProgramFiles"]) / "zayita"
        config_path = install / "app" / "zayita.cfg"
    if not config_path.is_file():
        raise SearchError("לא נמצאה התקנה של זיתא.")

    for line in config_path.read_text(encoding="utf-8-sig").splitlines():
        if line.startswith("app.runtime=$ROOTDIR"):
            relative_runtime = line.removeprefix("app.runtime=$ROOTDIR").lstrip("\\/")
            runtime = install / relative_runtime
            app = runtime.parent / "app"
            break
    else:
        runtime = install / "runtime"
        app = install / "app"

    java = runtime / "bin" / "java.exe"
    if not java.is_file() or not any(app.glob("cli-jvm-*.jar")):
        raise SearchError("בהתקנת זיתא לא נמצא רכיב החיפוש.")

    configured = os.environ.get("ZAYITA_DATABASE_PATH", "").strip()
    if not configured and sys.platform == "win32":
        import winreg
        try:
            with winreg.OpenKey(
                winreg.HKEY_CURRENT_USER, r"Software\JavaSoft\Prefs\io\github\arieldaniely\zayita"
            ) as key:
                configured, _ = winreg.QueryValueEx(key, "database_path")
                # Java Preferences escapes uppercase letters, backslashes and Unicode.
                configured = re.sub(
                    r"/u([0-9a-fA-F]{4})|/([A-Z])|//|\\",
                    lambda m: chr(int(m[1], 16)) if m[1] else (m[2] or ("\\" if m[0] == "//" else "/")),
                    str(configured),
                ).encode("utf-16", "surrogatepass").decode("utf-16").strip()
        except OSError:
            pass
    db = Path(configured).expanduser() if configured else (
        Path(os.environ["APPDATA"]) / "io.github.arieldaniely.zayita"
        / "databases" / "seforim.db"
    )
    if not db.is_file() or not Path(f"{db}.lucene").is_dir():
        raise SearchError("מסד הספרים או אינדקס החיפוש חסרים. פתח את זיתא והשלם את ההתקנה שלהם.")
    return java, app, db


def unpoint(text):
    return "".join(char for char in text if unicodedata.category(char) != "Mn").casefold()


def excerpt(passage, query):
    limit = 600
    if len(passage) <= limit:
        return passage

    # Keep the matching text visible even when it appears late in a long line.
    matches = []
    for term in set(re.findall(r"[^\W_]+", unpoint(query))):
        if len(term) >= 3:
            match = re.search(rf"(?<!\w){re.escape(term)}(?!\w)", unpoint(passage))
            if match:
                matches.append((len(term), match.start()))
    offset = 0
    if matches:
        _, position = max(matches, key=lambda match: (match[0], -match[1]))
        # Convert the offset in the unpointed text back to the display text.
        for offset, char in enumerate(passage):
            if unicodedata.category(char) != "Mn":
                if position == 0:
                    break
                position -= 1
    start = max(0, min(offset - 180, len(passage) - limit))
    end = min(start + limit, len(passage))
    if start > 0 and passage[start - 1] != " ":
        next_space = passage.find(" ", start, offset + 1)
        if next_space >= 0:
            start = next_space + 1
    if end < len(passage) and passage[end] != " ":
        previous_space = passage.rfind(" ", start, end)
        if previous_space > start:
            end = previous_space
    return ("…" if start else "") + passage[start:end].strip() + ("…" if end < len(passage) else "")


def search(query):
    query = " ".join(query.split())
    if not 1 <= len(query) <= 160 or query.startswith("-") or not query.isprintable():
        raise SearchError("הזן כמה מילות מפתח לחיפוש.")

    java, app, db = zayita_paths()
    result = subprocess.run(
        [
            str(java), "--enable-native-access=ALL-UNNAMED", "-Dstdout.encoding=UTF-8",
            "-cp", str(app / "*"), "io.github.kdroidfilter.seforimlibrary.cli.MainKt",
            "search", query, "--limit", "20", "--json", "--no-snippets", "--db", str(db),
        ],
        capture_output=True,
        encoding="utf-8",
        errors="replace",
        timeout=25,
        creationflags=subprocess.CREATE_NO_WINDOW,
    )
    if result.returncode:
        print(result.stderr.strip(), file=sys.stderr)
        raise SearchError("החיפוש בזיתא נכשל. בדוק שמסד הספרים זמין.")

    ids = [hit["lineId"] for hit in json.loads(result.stdout)["results"]]
    if not ids:
        return "לא נמצאו תוצאות. נסה מילות מפתח אחרות."

    placeholders = ", ".join("?" for _ in ids)
    with closing(sqlite3.connect(db.as_uri() + "?mode=ro", uri=True)) as connection:
        rows = connection.execute(
            f"""
            SELECT line.id, line.bookId, book.title, line.heRef, line.content
            FROM line JOIN book ON book.id = line.bookId
            WHERE line.id IN ({placeholders})
            """,
            ids,
        )
        by_id = {row[0]: row[1:] for row in rows}

    sources = []
    books = set()
    for line_id in dict.fromkeys(ids):
        if line_id not in by_id:
            continue
        book_id, title, reference, content = by_id[line_id]
        if book_id in books:
            continue
        text = SourceText()
        text.feed(content)
        text.close()
        passage = " ".join("".join(text.parts).split())
        if len(passage.split()) < 3:
            continue
        passage = excerpt(passage, query)
        label = " ".join((reference or title).split())
        if title not in label:
            label = f"{title}, {label}"
        label = label.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
        sources.append(f"[{label}](zayita://book/{book_id}/line/{line_id})\n{passage}")
        books.add(book_id)
        if len(sources) == 5:
            break

    if not sources:
        return "התוצאות לא כללו קטע מקור מספיק. נסה חיפוש אחר."
    return (
        "ענה רק על מה שהקטעים מוכיחים. העתק קישור שלם לפי הדוגמה שמעל כל קטע.\n\n"
        + "\n\n".join(sources)
    )


def call_tool(params):
    arguments = params.get("arguments")
    try:
        if params.get("name") != TOOL_NAME:
            raise SearchError("כלי לא מוכר. השתמש ב־zayita_search.")
        if not isinstance(arguments, dict) or not isinstance(arguments.get("query"), str):
            raise SearchError("השדה query צריך להכיל מילות חיפוש.")
        return {"content": [{"type": "text", "text": search(arguments["query"])}]}
    except SearchError as error:
        message = str(error)
    except subprocess.TimeoutExpired:
        message = "החיפוש בזיתא לא הסתיים בזמן. נסה שוב."
    except (OSError, sqlite3.Error, ValueError, KeyError) as error:
        print(str(error), file=sys.stderr)
        message = "לא ניתן לקרוא את תוצאות החיפוש בזיתא."
    return {"isError": True, "content": [{"type": "text", "text": message}]}


def serve():
    versions = {"2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"}
    for line in sys.stdin:
        try:
            request = json.loads(line)
        except ValueError:
            print("Invalid JSON-RPC message", file=sys.stderr)
            continue
        if not isinstance(request, dict) or "id" not in request:
            continue
        response = {"jsonrpc": "2.0", "id": request["id"]}
        params = request.get("params") or {}
        if not isinstance(params, dict):
            response["error"] = {"code": -32602, "message": "Invalid params"}
        else:
            match request.get("method"):
                case "initialize":
                    version = params.get("protocolVersion")
                    response["result"] = {
                        "protocolVersion": version if version in versions else "2025-11-25",
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "zayita", "version": "1.0.0"},
                        "instructions": INSTRUCTIONS,
                    }
                case "ping":
                    response["result"] = {}
                case "tools/list":
                    response["result"] = {"tools": [TOOL]}
                case "tools/call":
                    response["result"] = call_tool(params)
                case _:
                    response["error"] = {"code": -32601, "message": "Method not found"}
        print(json.dumps(response, ensure_ascii=False), flush=True)


def write_atomic(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=path.parent, delete=False) as temporary:
        temporary_path = Path(temporary.name)
    try:
        temporary_path.write_bytes(content)
        temporary_path.replace(path)
    finally:
        temporary_path.unlink(missing_ok=True)


def install(studio, database_path=None):
    if not studio.is_dir():
        raise SearchError("פתח את LM Studio פעם אחת לפני ההתקנה.")
    zayita_paths()

    config_path = studio / "mcp.json"
    original = config_path.read_bytes() if config_path.exists() else None
    config = json.loads(original.decode("utf-8-sig")) if original is not None else {}
    if not isinstance(config, dict) or not isinstance(config.setdefault("mcpServers", {}), dict):
        raise SearchError("קובץ ההגדרות של MCP אינו תקין.")

    server_path = studio / "zayita-search" / "zayita_mcp.py"
    config["mcpServers"][SERVER_NAME] = {
        "command": sys.executable,
        "args": ["-I", "-X", "utf8", str(server_path)],
    }
    if database_path is not None:
        config["mcpServers"][SERVER_NAME]["args"] += ["--database-path", database_path]
    preset = {
        "identifier": "@local:zayita-sources",
        "name": TITLE,
        "changed": True,
        "operation": {
            "fields": [
                {"key": "llm.prediction.systemPrompt", "value": INSTRUCTIONS},
                {"key": "llm.prediction.temperature", "value": 0.1},
            ],
        },
        "load": {"fields": []},
    }
    preset_path = studio / "config-presets" / "Zayita Sources.preset.json"
    write_atomic(server_path, Path(__file__).read_bytes())
    write_atomic(preset_path, (json.dumps(preset, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))
    if original is not None:
        backup = studio / "mcp.json.before-zayita.bak"
        if not backup.exists():
            write_atomic(backup, original)
    write_atomic(config_path, (json.dumps(config, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--install", action="store_true")
    parser.add_argument("--database-path", type=Path)
    options = parser.parse_args()
    explicit_path = str(options.database_path.expanduser().resolve()) if options.database_path else None
    if explicit_path is not None:
        os.environ["ZAYITA_DATABASE_PATH"] = explicit_path
    if options.install:
        try:
            install(Path.home() / ".lmstudio", explicit_path)
        except (SearchError, OSError, ValueError) as error:
            sys.exit(str(error))
        print(f"ההתקנה הצליחה. פתח מחדש את LM Studio ובחר בפרופיל ״{TITLE}״.")
    else:
        serve()
