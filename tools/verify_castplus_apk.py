"""Verify the bundled SDK inputs and the universal Cast+ APK before release."""
import hashlib
import json
from pathlib import Path
import sys
import zipfile


APP = Path(__file__).resolve().parents[1] / "MiracastReceiver" / "app"
EXPECTED_JAR = "27359bfa0d5cced357cc317e411e33e8bd33c0018fd1623ed73acdc977feee3f"


def verify(apk: Path) -> None:
    binaries = json.loads((APP / "libs/CASTPLUS-SDK-SHA256.json").read_text())
    inputs = {APP / "src/main/jniLibs" / name: digest for name, digest in binaries.items()}
    inputs[APP / "libs/HuaweiCastPlusEngine.jar"] = EXPECTED_JAR
    for path, digest in inputs.items():
        if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise ValueError(f"Unexpected SDK input: {path.name}")

    # AGP strips debugging symbols. Compare checksums before packaging, library names after.
    expected = {"lib/" + name for name in binaries}
    for abi in ("arm64-v8a", "armeabi-v7a"):
        expected.add(f"lib/{abi}/libcastplus_network_compat.so")
    with zipfile.ZipFile(apk) as archive:
        actual = {name for name in archive.namelist() if name.startswith("lib/") and name.endswith(".so")}
        if actual != expected:
            raise ValueError(f"Missing {expected - actual}, unexpected {actual - expected}")
    print(f"Verified {len(inputs)} SDK inputs and {len(expected)} packaged native libraries")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
