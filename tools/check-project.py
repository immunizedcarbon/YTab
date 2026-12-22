#!/usr/bin/env python3
"""Fast source checks. Run without Android tools or access to private inputs."""
import os
from pathlib import Path
import re
from xml.etree import ElementTree as xml

ROOT = Path(__file__).resolve().parents[1]


def verify_docs():
    docs = set()
    for folder, dirs, names in os.walk(ROOT):
        dirs[:] = [d for d in dirs if not d.startswith(".") and
                   d not in {"build", "release", "signing"}]
        docs.update(Path(folder) / name for name in names if name.endswith(".md"))
    visited = set()
    pending = [ROOT / "README.md"]
    while pending:
        source = pending.pop()
        if source in visited:
            continue
        visited.add(source)
        for link in re.findall(r"\]\(([^)\s]+)\)", source.read_text()):
            path = link.split("#", 1)[0]
            if not path or re.match(r"[a-z]+:", path):
                continue
            target = (source.parent / path).resolve()
            if not target.is_relative_to(ROOT) or not target.exists():
                raise SystemExit(f"{source.name} links to missing project path {path}")
            if target in docs:
                pending.append(target)
    if docs - visited:
        raise SystemExit(f"Unlinked documentation: {sorted(docs - visited)}")
    print("Linked project documents", len(visited))


def arguments(item):
    return sorted(re.findall(r"%(?:%|(?:\d+\$)?[a-zA-Z])", "".join(item.itertext())))


def resources(folder):
    result = {}
    for file in folder.glob("*.xml"):
        for node in xml.parse(file).getroot():
            if node.tag not in {"string", "plurals"} or node.get("translatable") == "false":
                continue
            key = node.tag, node.attrib["name"]
            if key in result:
                raise SystemExit(f"Duplicate resource {file} {key}")
            if node.tag == "plurals":
                quantities = {item.attrib["quantity"]: arguments(item) for item in node}
                # French and Spanish also use the CLDR category for exact millions.
                if folder.name in {"values-fr", "values-es"}:
                    if quantities.pop("many", None) != quantities.get("other"):
                        raise SystemExit(f"{file} {key}: check the many plural and its arguments")
                result[key] = quantities
            else:
                result[key] = arguments(node)
    return result


def verify_languages():
    app = ROOT / "app/src/main/res"
    config = xml.parse(app / "xml/locales.xml")
    locales = {node.attrib["{http://schemas.android.com/apk/res/android}name"] for node in config.getroot()}
    gradle = (ROOT / "app/build.gradle.kts").read_text()
    filters = re.search(r"localeFilters\s*\+=\s*listOf\(([^)]*)\)", gradle)
    if not filters or locales != set(re.findall(r'"([^"]+)"', filters[1])) or "en" not in locales:
        raise SystemExit("Locale filters must match the app language menu and English default")
    for folder in (app, ROOT / "engine-playback/src/main/res"):
        expected = resources(folder / "values")
        for code in sorted(locales - {"en"}):
            actual = resources(folder / ("values-" + code))
            differing = [k for k in expected.keys() | actual.keys() if expected.get(k) != actual.get(k)]
            if differing:
                raise SystemExit(f"{folder} {code}: check keys, plural forms and arguments {differing}")
        print(folder.relative_to(ROOT), len(expected), "texts", sorted(locales))


if __name__ == "__main__":
    verify_docs()
    verify_languages()
