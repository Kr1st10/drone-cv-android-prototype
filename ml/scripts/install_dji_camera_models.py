#!/usr/bin/env python3
"""Install the exact 640 and 1152 ONNX files from the verified model ZIP or control APK."""

import argparse
import json
import shutil
import tempfile
from pathlib import Path
from zipfile import BadZipFile, ZipFile

from install_android_model import MANIFEST, ROOT, sha256


def install(archive: Path) -> None:
    dji = json.loads((ROOT / "ml/dji_camera_model.json").read_text())
    if archive.suffix.lower() == ".apk" and sha256(archive) != dji["control_apk_sha256"]:
        raise ValueError(f"{archive} is not the pinned control APK; use the model ZIP or {dji['control_apk']}")
    weights = ROOT / "ml/weights"
    assets = ROOT / "app/src/main/assets"
    base = MANIFEST["android"]
    with ZipFile(archive) as source, tempfile.TemporaryDirectory() as work:
        paths = []
        for model in (base, dji):
            asset = model["asset_path"]
            verified = Path(work) / Path(asset).name
            with source.open(f"assets/{asset}") as src, verified.open("wb") as dst:
                shutil.copyfileobj(src, dst)
            expected = model["onnx_sha256"]
            actual = sha256(verified)
            if actual != expected:
                raise ValueError(f"{asset}: expected SHA-256 {expected}, got {actual}")
            paths.append((verified, weights / verified.name, expected))
            if model is base:
                paths.append((verified, assets / asset, expected))

        for _, destination, expected in paths:
            if destination.exists() and sha256(destination) != expected:
                raise ValueError(f"Existing model differs: {destination}. Move it aside before installing.")
        for verified, destination, expected in paths:
            if not destination.exists():
                destination.parent.mkdir(parents=True, exist_ok=True)
                # Same-directory temporary file ensures the rename is atomic.
                with tempfile.TemporaryDirectory(dir=destination.parent) as staging:
                    staged = Path(staging) / destination.name
                    shutil.copyfile(verified, staged)
                    staged.replace(destination)
            print(f"{destination.relative_to(ROOT)}  {expected}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    try:
        install(parser.parse_args().archive)
    except (OSError, ValueError, BadZipFile, KeyError) as error:
        parser.exit(1, f"Model installation failed: {error}\n")


if __name__ == "__main__":
    main()
