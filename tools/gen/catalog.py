"""Writes app/catalog/tables.blood: providers, models, languages and local models.

    python3 tools/gen/catalog.py           writes the file
    python3 tools/gen/catalog.py --check   ends with 1 if a new run would change it

The tables are those of the Rust app (tests/vectors/registry). What is fetched for a local model, with its size and
hash, is in tools/gen/local_models.json, taken from the files themselves; nothing here computes or guesses one.
"""
import json, pathlib, re, sys

root = pathlib.Path(__file__).resolve().parents[2]
target = root / "app/catalog/tables.blood"
# Where the Rust app's size was wrong by more than a tenth, the real one is shown
WRONG_SIZE = {"qwen3-asr-1.7b", "nemotron-3.5-asr-streaming-0.6b"}
# The cases of a vector file are not in the order of the app; these lists are, best first
STT = "openai groq xai mistral gemini deepgram assemblyai corti tinfoil openrouter custom".split()
LLM = "openai anthropic gemini groq openrouter custom azure-openai bedrock vertex".split()


def cases(name):
    file = root / f"tests/vectors/registry/registry.{name}.json"
    return {json.dumps(c["in"]).strip('"'): c["out"] for c in json.loads(file.read_text("utf-8"))["cases"]}


def text(s):
    assert s.isprintable() and "\\" not in s, s
    return '"' + s.replace('"', '\\"').replace("$", "$$") + '"'


def flag(b): return "true" if b else "false"
def variant(name): return "." + "".join(part.capitalize() for part in name.split("-"))


def function(name, kind, comment, items):
    return "\n".join([f"/// {comment}", f"priv fn {name}() -> Vec<{kind}> {{", "    [", *items, "    ]", "}"])


def stt_provider(id, p):
    # What a provider uses unless told otherwise is its first model; a custom server has a field of its own
    assert p["default_model"] == (p["models"][0]["id"] if p["models"] else "whisper-1")
    models = "".join(
        f'\n            SttModel {{ id: {text(m["id"])}, name: {text(m["name"])}, remark: {text(m["description"])}, '
        f'streams: {flag(m["streaming"])}, streams_only: {flag(m["streaming_only"])} }}' for m in p["models"])
    models = f"[{models}\n        ]" if models else "[]"
    return (f'        SttInfo {{ provider: {variant(id)}, id: {text(id)}, name: {text(p["name"])}, key_url: {text(p["key_url"])}, '
            f'secret: {text(p["secret"])}, note: {text(p["note"])}, models: {models} }}')


def llm_provider(id, p):
    models = ", ".join(map(text, p["models"]))
    return (f'        LlmInfo {{ provider: {variant(id)}, id: {text(id)}, name: {text(p["name"])}, base_url: {text(p["base_url"])}, '
            f'key_url: {text(p["key_url"])}, secret: {text(p["secret"])}, enterprise: {flag(p["enterprise"])}, models: [{models}] }}')


def checked(entry):
    """The hash and size of one thing that is fetched."""
    assert re.fullmatch("[0-9a-f]{64}", entry["sha256"]) and entry["size"] > 0, entry
    return f'sha256: {text(entry["sha256"])}, size: {entry["size"]}'


def local_model(m, rust):
    if "archive" in m:
        assert rust["source"] == {"release": {"archive": m["archive"], "dir": m["dir"]}}, m["id"]
        source = f'.Release {{ archive: {text(m["archive"])}, dir: {text(m["dir"])}, {checked(m)} }}'
        size = m["size"]
    else:
        assert rust["source"]["huggingface"]["repo"] == m["repo"] and re.fullmatch("[0-9a-f]{40}", m["revision"]), m["id"]
        files = "".join(f'\n                LocalFile {{ path: {text(f["path"])}, {checked(f)} }}' for f in m["files"])
        source = f'.HuggingFace {{ repo: {text(m["repo"])}, revision: {text(m["revision"])}, files: [{files}\n            ] }}'
        size = sum(f["size"] for f in m["files"])
    assert m["rust_download_mb"] == rust["download_mb"] and m["real_mib"] == round(size / 2**20), m["id"]
    assert (abs(rust["download_mb"] - m["real_mib"]) > m["real_mib"] / 10) == (m["id"] in WRONG_SIZE), m["id"]
    shown = m["real_mib"] if m["id"] in WRONG_SIZE else rust["download_mb"]
    tags = rust["tags"]
    return "\n".join([
        "        LocalModel {",
        f'            id: {text(m["id"])}, name: {text(rust["name"])}, kind: .{rust["kind"]}, languages: {text(rust["languages"])}',
        f'            size_mb: {shown}, tags: [{", ".join(text(t["label"]) for t in tags)}]',
        f'            recommended: {flag(any(t["recommendation"] for t in tags))}, community: {flag(any(t["tag"] == "Community" for t in tags))}',
        f"            source: {source}",
        "        }",
    ])


def tables():
    stt, llm, rust = cases("stt"), cases("llm"), cases("local_models")
    local = json.loads((root / "tools/gen/local_models.json").read_text("utf-8"))["models"]
    assert set(stt) == set(STT) and set(llm) == set(LLM)
    assert sorted(m["id"] for m in local) == sorted(rust), "a local model without hashes, or hashes without a model"
    languages = [f"        Language {{ code: {text(code)}, name: {text(name)} }}" for code, name in cases("languages")["{}"]]
    return "\n\n".join([
        "// Generated by tools/gen/catalog.py from tests/vectors/registry and tools/gen/local_models.json. Do not edit.\n"
        "namespace catalog",
        function("stt_table", "SttInfo", "Speech providers in the order of the list on screen.", [stt_provider(id, stt[id]) for id in STT]),
        function("llm_table", "LlmInfo", "AI providers in the order of the list on screen.", [llm_provider(id, llm[id]) for id in LLM]),
        function("language_table", "Language", "\"Auto-detect\" first, then by name.", languages),
        function("local_table", "LocalModel", "Local models, best first; tags as on Windows.", [local_model(m, rust[m["id"]]) for m in local]),
    ]) + "\n"


def main():
    if sys.argv[1:] not in ([], ["--check"]): sys.exit(__doc__)
    new = tables().encode()
    if sys.argv[1:]:
        if not target.exists() or target.read_bytes() != new: sys.exit(f"{target.relative_to(root)} is not what tools/gen/catalog.py writes")
    else: target.write_bytes(new)


main()
