"""The rules `blood check` does not know, and the lint warnings, each compared with tools/dev/baseline.txt.

    python3 tools/dev/rules.py              problems that the baseline does not hold end it with 1
    python3 tools/dev/rules.py --baseline   writes the baseline anew
    python3 tools/dev/rules.py --stubs      lists the functions that are not written yet, by owner

The baseline holds what the first version had. It should only shrink: a new line needs a reason in the commit.
"""
import collections, json, pathlib, re, subprocess, sys

root = pathlib.Path(__file__).resolve().parents[2]
baseline = root / "tools/dev/baseline.txt"

# Outside ASCII these differ from Rust, whose results the app must keep. kit has the right ones.
NAMES = r"(?:lower|upper|trim|trim_start|trim_end|split_whitespace)(?:_view)?"
TEXT = re.compile(rf"(?<!\bkit)\.{NAMES}\(|\bstd\.text\.{NAMES}\b")
# Blood's own TLS, HTTP and ciphers are unaudited.
CRYPTO = re.compile(r'\bstd\.(?:tls|crypto|http)\b|\bname: "(?:tls|crypto|http)"')
# curl checks certificates only with PEER 1 and HOST 2. The other two lines of numbers are its option numbers.
CURL = re.compile(r"\bCURLOPT_(?:PROXY_)?SSL_VERIFY\w+|\w*SSL_VERIFY(?:PEER|HOST|STATUS)\b|\b(?:set_long|setopt)\(\w+, *(?:64|81|248|249)\b")
CURL_ON = re.compile(r"SSL_VERIFYPEER: i32 = 64\b|SSL_VERIFYHOST: i32 = 81\b|SSL_VERIFYPEER, *1L?\)|SSL_VERIFYHOST, *2L?\)")
UNCHECKED = re.compile(
    r"\bSSL_VERIFY_NONE\b|\bCERT_NONE\b|check_hostname *= *False|verify *= *False|danger_accept_invalid|"
    r"NODE_TLS_REJECT_UNAUTHORIZED|SkipCertificateCheck|ServerCertificateValidationCallback|"
    r"SECURITY_FLAG_IGNORE|MANUAL_CRED_VALIDATION|\bcurl\b.* (?:--insecure|--proxy-insecure|-\w*k\w*)(?= |$)|--no-check-certificate")


def files(folder, *endings):
    for path in sorted((root / folder).rglob("*")):
        parts = path.relative_to(root).parts
        if path.suffix in endings and path.is_file() and not {"vendor", "target", "vectors", "node_modules"} & set(parts):
            yield path


def code_lines(path):
    for number, line in enumerate(path.read_text("utf-8", "replace").splitlines(), 1):
        if not line.lstrip().startswith("//"):
            yield number, line.strip()


def unchecked(line):
    return UNCHECKED.search(line) or CURL.search(CURL_ON.sub("", line))


def search():
    """(rule, file, line number, line) of every hit."""
    for path in files("app", ".blood", ".c", ".h"):
        name = path.relative_to(root).as_posix()
        for number, line in code_lines(path):
            if path.suffix == ".blood":
                if not name.startswith("app/kit/") and not line.endswith("// ascii") and TEXT.search(line):
                    yield "text", name, number, line
                if CRYPTO.search(line): yield "crypto", name, number, line
            if unchecked(line): yield "certificate", name, number, line
    for folder in ("bridge", "tools", "tests/desktop"):
        for path in files(folder, ".rs", ".c", ".h", ".m", ".sh", ".ps1", ".py", ".mjs", ".toml"):
            if path == pathlib.Path(__file__).resolve(): continue
            for number, line in code_lines(path):
                if unchecked(line): yield "certificate", path.relative_to(root).as_posix(), number, line


def lint():
    """(rule, definition, place, message) of every warning. Advice is not counted."""
    run = subprocess.run(["blood", "lint", "--json"], cwd=root / "app", capture_output=True, text=True, encoding="utf-8")
    try: found = json.loads(run.stdout)["findings"]
    except (ValueError, KeyError): sys.exit(f"blood lint gave no result ({run.returncode}); does `blood check` pass?\n{run.stderr[-3000:]}")
    for f in found:
        if f["severity"] == "advice": continue
        span = f.get("span") or {}
        place = f'app/{span["file"]}:{span["line"]}' if span.get("file") else f["def_name"]
        yield f'lint {f["rule"]}', f["def_name"], place, f'{f["message"]}; {f.get("suggestion", "")}'


def stubs():
    by_owner = collections.defaultdict(list)
    for path in files("app", ".blood"):
        for number, line in enumerate(path.read_text("utf-8").splitlines(), 1):
            if "// STUB" in line:
                by_owner[line.split("// STUB", 1)[1].strip()].append(f"{path.relative_to(root / 'app').as_posix()}:{number}")
    for owner, places in sorted(by_owner.items()): print(f"  {owner} ({len(places)}): {' '.join(places)}")
    print(f"  {sum(map(len, by_owner.values()))} stubs")


def main():
    if sys.argv[1:] == ["--stubs"]: return stubs()
    if sys.argv[1:] not in ([], ["--baseline"]): sys.exit(__doc__)
    problems = [(f"{rule}\t{name}\t{line}", f"{name}:{number}: {rule}: {line}") for rule, name, number, line in search()]
    problems += [(f"{rule}\t{definition}", f"{place}: {rule} ({definition}): {text}") for rule, definition, place, text in lint()]
    if sys.argv[1:]:
        baseline.write_text("".join(sorted(key + "\n" for key, _ in problems)), encoding="utf-8", newline="\n")
        return print(f"{len(problems)} lines in {baseline.relative_to(root)}")
    left = collections.Counter(baseline.read_text("utf-8").splitlines())
    new = []
    for key, text in problems:
        if left[key] > 0: left[key] -= 1
        else: new.append(text)
    for text in new: print("  " + text)
    gone = sum(left.values())
    if gone: print(f"  {gone} lines of the baseline no longer occur; `rules.py --baseline` removes them")
    print(f"  {len(problems) - len(new)} known, {len(new)} new")
    if new: sys.exit(1)


main()
