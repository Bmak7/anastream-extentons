#!/usr/bin/env python3
"""Compile provider-only DEX packages and an authoritative, reproducible HTTPS catalog."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from urllib.parse import urlparse
import zipfile

ROOT = Path(__file__).resolve().parent.parent


def build(download_base: str, sdk_root: Path, output: Path):
    parsed = urlparse(download_base)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.fragment:
        raise ValueError("download-base must be an absolute HTTPS URL")
    providers = sorted((ROOT / "providers").glob("*/manifest.json"))
    tasks = [":sdk:jar"] + [f":providers:{p.parent.name}:jar" for p in providers]
    subprocess.run([str(ROOT / "gradlew"), *tasks, "--console=plain"], cwd=ROOT, check=True)
    output.mkdir(parents=True, exist_ok=True)
    sdk = ROOT / "sdk/build/libs/anastream-extension-api-1.jar"
    shutil.copy2(sdk, output / sdk.name)
    previous = {entry["id"]: entry for entry in json.loads((ROOT / "repository.json").read_text())["extensions"]}
    catalog = []
    ids = set()
    for descriptor in providers:
        entry = json.loads(descriptor.read_text())
        provider_id = entry["id"]
        if not re.fullmatch(r"ext\.[a-z0-9_]+(?:\.[a-z0-9_]+)*", provider_id) or len(provider_id) > 96 or provider_id in ids:
            raise ValueError(f"Invalid or duplicate provider ID: {provider_id}")
        ids.add(provider_id)
        if type(entry["versionCode"]) is not int or entry["versionCode"] < 1 or entry["apiVersion"] != 1:
            raise ValueError(f"Invalid version/API for {provider_id}")
        if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+", entry["entryClass"]):
            raise ValueError(f"Invalid entry class for {provider_id}")
        allowed_categories = {"movies", "anime", "asian", "sports_live", "kids", "music", "global"}
        if not entry["name"].strip() or len(entry["name"]) > 120 or not set(entry["categories"]) <= allowed_categories:
            raise ValueError(f"Invalid name/categories for {provider_id}")
        jars = list((descriptor.parent / "build/libs").glob("*.jar"))
        if len(jars) != 1:
            raise ValueError(f"Expected one provider-only JAR in {descriptor.parent}")
        filename = f"{provider_id}-{entry['versionCode']}.jar"
        with tempfile.TemporaryDirectory() as scratch:
            dex = Path(scratch)
            subprocess.run([
                str(sdk_root / "build-tools/35.0.0/d8"), "--release", "--min-api", "24",
                "--lib", str(sdk_root / "platforms/android-35/android.jar"),
                "--classpath", str(sdk), "--output", str(dex), str(jars[0]),
            ], check=True)
            with zipfile.ZipFile(output / filename, "w", zipfile.ZIP_DEFLATED) as package:
                for dex_file in sorted(dex.glob("*.dex")):
                    package.writestr(zipfile.ZipInfo(dex_file.name, (1980, 1, 1, 0, 0, 0)), dex_file.read_bytes())
        entry["sha256"] = hashlib.sha256((output / filename).read_bytes()).hexdigest()
        entry["downloadUrl"] = f"{download_base.rstrip('/')}/{filename}"
        old = previous.get(provider_id)
        if old:
            if entry["versionCode"] < old["versionCode"]:
                raise ValueError(f"Provider downgrade: {provider_id}")
            if entry["versionCode"] == old["versionCode"]:
                if entry["sha256"] != old["sha256"]:
                    raise ValueError(f"Bump versionCode after changing {provider_id}")
                entry["downloadUrl"] = old["downloadUrl"]
        catalog.append(entry)
    (output / "repository.json").write_text(json.dumps({
        "schemaVersion": 1, "name": "AnaStream Official Extensions", "extensions": catalog
    }, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--download-base", required=True)
    parser.add_argument("--sdk-root", type=Path, default=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT"))
    parser.add_argument("--output", type=Path, default=ROOT / "dist")
    args = parser.parse_args()
    if args.sdk_root is None:
        parser.error("set ANDROID_HOME or pass --sdk-root")
    build(args.download_base, Path(args.sdk_root), args.output)
