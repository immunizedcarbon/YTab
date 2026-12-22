#!/usr/bin/env python3
"""Read upstream metadata for the catalog and the last packaged runtime. No automatic upgrades."""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import re
import tomllib
from urllib.error import HTTPError
from urllib.request import urlopen
from xml.etree import ElementTree as xml
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
GOOGLE = "https://dl.google.com/dl/android/maven2"
CENTRAL = "https://repo.maven.apache.org/maven2"
SONATYPE = "https://central.sonatype.com/repository/maven-snapshots"
KOTLIN = "https://packages.jetbrains.team/maven/p/kt/dev"


def coordinates():
    catalog = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text())
    result = {}
    for entry in (*catalog["libraries"].values(), *catalog["plugins"].values()):
        version = entry["version"]
        if isinstance(version, dict):
            version = catalog["versions"][version["ref"]]
        key = entry.get("module") or "{id}:{id}.gradle.plugin".format(**entry)
        result[key] = version
    with ZipFile(ROOT / "release/YTab-arm64.apk") as apk:
        for line in apk.read("assets/about/modules.txt").decode().splitlines():
            group, name, version, _ = line.split(":")
            result.setdefault(f"{group}:{name}", version)
    return result


def read(url):
    with urlopen(url, timeout=15) as response:
        return response.read(4 << 20)


def latest(base, key):
    group, name = key.split(":")
    url = f"{base}/{group.replace('.', '/')}/{name}/maven-metadata.xml"
    try:
        index = xml.fromstring(read(url))
        versions = index.findall("versioning/versions/version")
        if key == "com.google.guava:guava":
            return next((item.text for item in reversed(versions) if item.text.endswith("-android")), "–")
        return index.findtext("versioning/latest") or versions[-1].text
    except HTTPError as error:
        return "–" if error.code == 404 else f"HTTP-{error.code}"
    except (OSError, xml.ParseError, IndexError) as error:
        return type(error).__name__


def inspect(row):
    key, current = row
    if key.startswith("androidx."):
        repos = [GOOGLE, "https://androidx.dev/snapshots/latest/artifacts/repository"]
    elif key.startswith("com.android."):
        repos = [GOOGLE, "https://androidx.dev/studio/latest/artifacts/artifacts/repository"]
    elif key.startswith("org.jetbrains.kotlin:") or key.startswith("org.jetbrains.kotlin."):
        repos = [CENTRAL, KOTLIN]
    else:
        repos = [CENTRAL, SONATYPE]
    return (key, current, *(latest(repo, key) for repo in repos))


if __name__ == "__main__":
    items = sorted(coordinates().items())
    print("Module\tCatalog or APK\tGoogle or Central\tDevelopment")
    with ThreadPoolExecutor(max_workers=6) as pool:
        for result in pool.map(inspect, items):
            print(*result, sep="\t", flush=True)
    for channel in ("snapshots", "studio"):
        page = read(f"https://androidx.dev/{channel}/builds").decode()
        build = re.search(rf"/{channel}/builds/(\d+)", page)
        print(channel, build[1] if build else "unknown")
    print("Gradle", json.loads(read("https://services.gradle.org/versions/nightly"))["version"])
    print("yt-dlp-ejs", json.loads(read("https://pypi.org/pypi/yt-dlp-ejs/json"))["info"]["version"])
