#!/usr/bin/env python3
"""Stage only the L4D2 ARM64 CMake output, then lint and verify a signed APK."""
import argparse
import filecmp
import os
import re
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
ABI = "arm64-v8a"
RENDER = set("SDL2 shaderapidx9 shaderapidx9_vk dxvk_d3d9 togl".split())
MODULES = RENDER | set("""
launcher engine client server filesystem_stdio datacache gameui inputsystem
matchmaking materialsystem scenefilecache soundemittersystem soundsystem
stdshader_dbg stdshader_dx9 steam_api studiorender tier0 vaudio_minimp3
vgui2 vguimatsurface vphysics vscript vstdlib
""".split())
SYSTEM = set("""
libandroid.so libc.so libdl.so libEGL.so libGLESv1_CM.so libGLESv2.so
libGLESv3.so libjnigraphics.so liblog.so libm.so libOpenSLES.so libvulkan.so
libz.so libaaudio.so libmediandk.so libOpenMAXAL.so libnativewindow.so
""".split())


def check_lib(path, names):
    with path.open("rb") as stream:
        header = stream.read(20)
    # ELF64, little-endian, ET_DYN, EM_AARCH64
    if header[:6] != b"\x7fELF\x02\x01" or header[16:20] != b"\x03\x00\xb7\x00":
        raise SystemExit(f"{path}: expected an ARM64 shared object")
    dynamic = subprocess.check_output(["readelf", "-dW", path], text=True,
                                      env=dict(os.environ, LC_ALL="C"))
    if "(NEEDED)" not in dynamic:
        raise SystemExit(f"{path}: missing ELF dependencies")
    for dep in re.findall(r"\(NEEDED\).*?\[(.*?)\]", dynamic):
        if dep not in SYSTEM and dep not in names:
            raise SystemExit(f"{path.name}: unbundled or invalid dependency: {dep}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bin", type=Path, help="L4D2 CMake output game/bin")
    parser.add_argument("--ndk", type=Path, default=os.getenv("ANDROID_NDK_HOME",
                        Path.home() / "ndk/ndk/27.1.12297006"))
    parser.add_argument("--check-only", action="store_true")
    args = parser.parse_args()
    source = args.bin.resolve(strict=True)
    cache = source.parent.parent / "CMakeCache.txt"
    if not cache.is_file() or "CMAKE_PROJECT_NAME:STATIC=left4dead2" not in cache.read_text().splitlines():
        raise SystemExit("Expected game/bin from a left4dead2 CMake build")
    runtimes = list(args.ndk.glob("toolchains/llvm/prebuilt/*/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"))
    if len(runtimes) != 1:
        raise SystemExit("Set --ndk to a single Android NDK root with the ARM64 C++ runtime")
    names = {f"lib{mod}.so" for mod in MODULES}
    files = {name: source / name for name in names}
    files["libc++_shared.so"] = runtimes[0]
    missing = sorted(name for name, path in files.items() if not path.is_file())
    for mod in sorted(MODULES):
        path = source / f"lib{mod}.so"
        if not path.is_file():
            continue
        reference = ROOT / "lib" / ABI / path.name
        if path.is_symlink() or (mod not in RENDER and reference.is_file()
                                 and filecmp.cmp(path, reference, shallow=False)):
            raise SystemExit(f"Refusing linked or reference engine module: {path}")
    with tempfile.TemporaryDirectory(prefix="l4d2-jni-") as tmp:
        stage = Path(tmp) / ABI
        stage.mkdir()
        for name, path in sorted(files.items()):
            if name not in missing:
                shutil.copyfile(path, stage / name)
                check_lib(stage / name, files)
        if missing:
            raise SystemExit("Missing L4D2 modules: " + ", ".join(missing))
        symbols = subprocess.check_output(["readelf", "--dyn-syms", "-W", stage / "liblauncher.so"], text=True)
        for symbol in ("LauncherMainAndroid", "Java_com_valvesoftware_ValveActivity2_setArgs",
                       "Java_com_valvesoftware_ValveActivity2_setenv"):
            if not re.search(r"\bGLOBAL\s+DEFAULT\s+\d+\s+" + symbol + r"$", symbols, re.M):
                raise SystemExit(f"Missing launcher entry: {symbol}")
        print(f"Verified {len(files)} {ABI} libraries", flush=True)
        if args.check_only:
            return
        subprocess.run(["./build.sh", "release", f"-Pl4d2JniDir={tmp}"], cwd=ROOT,
                       check=True, env=dict(os.environ, L4D2_STAGE_ONLY="1"))
        apk = ROOT / "build/outputs/apk/release/srceng-launcher-release.apk"
        expected = {f"lib/{ABI}/{name}" for name in files}
        with zipfile.ZipFile(apk) as archive:
            actual = {name for name in archive.namelist() if name.startswith("lib/") and name.endswith(".so")}
            if actual != expected:
                raise SystemExit(f"Unexpected APK library set: {actual ^ expected}")
            for asset in ("assets/touch/l4d2.json", "assets/DroidSansFallback.ttf", "assets/extras_dir.vpk"):
                if not archive.getinfo(asset).file_size:
                    raise SystemExit(f"Empty asset: {asset}")
        output = Path.home() / "l4d2-launcher-release.apk"
        shutil.copyfile(apk, output)
        print(output)


if __name__ == "__main__":
    main()

