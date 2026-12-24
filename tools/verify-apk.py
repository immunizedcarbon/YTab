#!/usr/bin/env python3
"""Verify the assembled binary, including version-qualified network policies."""
import hashlib
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tomllib
import zipfile

apk = Path(sys.argv[1] if len(sys.argv)>1 else 'app/build/outputs/apk/release/app-release.apk')
root = Path(__file__).resolve().parents[1]
versions = tomllib.loads((root / "gradle/libs.versions.toml").read_text())["versions"]
tools = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk")) / "build-tools" / versions["buildTools"]

def check(executable, *args):
    return subprocess.check_output([tools / executable, *args], text=True)

def require(condition, reason):
    if not condition:
        raise SystemExit("APK check failed · " + reason)

signer = check("apksigner", "verify", "--print-certs", apk)
expected = (root / "signing/private/ytab/certificate.sha256").read_text().strip()
fingerprints = re.findall(r'certificate SHA-256 digest:\s*([0-9a-f]{64})', signer)
require(set(fingerprints) == {expected}, "unexpected signing certificate")
check("zipalign", "-c", "-P", "16", "4", apk)
manifest = check("aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
for attr, val in dict(allowBackup='false', memtagMode='2', usesCleartextTraffic='false',
                      minSdkVersion='35', targetSdkVersion='37').items():
    require(re.search(rf':{attr}\(0x[0-9a-f]+\)={val}\b', manifest),attr)
require('package="de.ytab.app"' in manifest, "package name")
require(not re.search(r':(?:debuggable|testOnly)(?:\([^)]*\))?=true', manifest), "test APK")
require("de.ytab.playback.PlaybackService" in manifest, "playback service")
require('com.google.android.youtube' in manifest, "explicit YouTube app visibility")
for permission in ("QUERY_ALL_PACKAGES", "READ_CONTACTS", "MANAGE_EXTERNAL_STORAGE"):
    require("android.permission." + permission not in manifest, "unexpected access " + permission)
rid = re.search(r':networkSecurityConfig\([^)]+\)=@(0x[0-9a-f]+)', manifest).group(1)
table = check("aapt2", "dump", "resources", apk)
config = table.split('resource ' + rid + ' ',1)[1].split('resource ',1)[0]
paths = dict(re.findall(r'\((v\d+|)\) \(file\) (\S+) type=XML',config))
require(set(paths) == {"","v36","v37"}, "missing security configurations")
for v,path in paths.items():
    xml = check("aapt2","dump","xmltree",apk,"--file",path)
    require("cleartextTrafficPermitted=false" in xml and "cleartextTrafficPermitted=true" not in xml, "cleartext")
    if v:
        require("certificateTransparency" in xml and "enabled=true" in xml, "CT")
    if v == "v37":
        require("domainEncryption" in xml and 'mode="enabled"' in xml, "ECH")
with zipfile.ZipFile(apk) as archive:
    source = archive.read("assets/about/source.txt").decode()
    pinned = re.fullmatch(r"https://github\.com/[^/]+/[^/]+/tree/([0-9a-f]{40})/?", source)
    if pinned:
        # Compare the public source link with the revision recorded independently by AGP.
        vcs = "META-INF/version-control-info.textproto"
        require(vcs in archive.namelist(), "missing build revision")
        revisions = re.findall(r'^\s*revision: "([0-9a-f]{40})"', archive.read(vcs).decode(), re.M)
        require(revisions == [pinned[1]], "source link differs from build revision")
    require(not any(re.search(r"(?:\.p12|\.jks|\.zip|/password|/newpipe\.db)$", name, re.I) for name in archive.namelist()), "private input")
    require("assets/dexopt/baseline.prof" in archive.namelist(), "baseline profile")
    libs = [item for item in archive.infolist() if item.filename.endswith(".so")]
    require(any("quickjs" in lib.filename for lib in libs), "QuickJS")
    require(any("conscrypt" in lib.filename for lib in libs), "Conscrypt")
    for lib in libs:
        require(lib.filename.startswith('lib/arm64-v8a/') and lib.compress_type == zipfile.ZIP_STORED,lib.filename)
        data = archive.read(lib)
        require(data[:6] == b'\x7fELF\x02\x01' and struct.unpack_from('<H',data,18)[0] == 183, "AArch64 ELF")
        start = struct.unpack_from('<Q',data,32)[0]
        stride,num = struct.unpack_from('<HH',data,54)
        segments = [struct.unpack_from('<IIQQQQQQ',data,start + i*stride) for i in range(num)]
        alignments = [s[-1] for s in segments if s[0] == 1]
        require(alignments and min(alignments) >= 16384, lib.filename + " LOAD alignment")
        print(lib.filename, "ELF", min(alignments))

# Compare packaged notices with their reviewed sources, also when checking a copied APK.

legal = root / "docs/licenses"
for line in (legal / "sources.tsv").read_text().splitlines()[1:]:
    filename, digest, *_ = line.split("\t")
    require(hashlib.sha256((legal / filename).read_bytes()).hexdigest() == digest,
            f"review notice checksum for {filename}")

with zipfile.ZipFile(apk) as archive:
    for notice in legal.glob("*.txt"):
        require(archive.read("assets/about/" + notice.name) == notice.read_bytes(), notice.name)
    require(archive.read("assets/about/GPL-3.0.txt") == (root / "LICENSE").read_bytes(), "GPL")
    for path in ("about/EJS-NOTICE.txt", "ejs/LICENSE", "LuanRT-LICENSE.txt"):
        require(archive.read("assets/" + path).strip(), path)
    suffix_list = archive.read("assets/PublicSuffixDatabase.list")
    require(hashlib.sha256(suffix_list).hexdigest() ==
            "c75ab827afd7ffff59a51b14729c25dbfc3b45237eb40ccf02bec7b7d44304a4",
            "OkHttp suffix list changed. Match the corresponding source and NOTICE before release")
    notice = next(line.split("\t")[2] for line in (legal / "sources.tsv").read_text().splitlines()
                  if line.startswith("OkHttp-PSL-NOTICE.txt\t"))
    require(archive.read("assets/about/psl-source.txt").decode() ==
            notice.removesuffix("NOTICE") + "public_suffix_list.dat", "suffix list source")
    rows = archive.read("assets/about/modules.txt").decode().splitlines()
    require(rows and rows == sorted(set(rows)), "module list")
    modules = {}
    for row in rows:
        group, name, version, license_id = row.split(":")
        require(all((group, name, version, license_id)) and (group, name) not in modules, row)
        modules[group, name] = version
    for group, family in {"androidx.media3": "media3", "androidx.room3": "room",
                          "io.coil-kt.coil3": "coil", "org.jetbrains.kotlin": "kotlin"}.items():
        actual = {version for (owner, _), version in modules.items() if owner == group}
        require(actual == {versions[family]}, f"unexpected {group} versions {actual}")
    require(any(key[0] == "androidx.datastore" for key in modules), "missing DataStore")
    require(not any(key[0] == "androidx.room" for key in modules), "mixed Room generations")
    print("Runtime dependencies verified", len(rows))

configurations = set(check("aapt2", "dump", "configurations", apk).splitlines())
require({"de", "fr", "es"}.issubset(configurations), "localized resources missing")
print("Release verified", apk, hashlib.sha256(apk.read_bytes()).hexdigest())
