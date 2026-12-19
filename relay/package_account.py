"""Build the Windows account installer from an installed Python distribution. No VM secrets included."""
from pathlib import Path
import importlib.metadata
import json
import shutil
import sys
from tempfile import TemporaryDirectory
import zipfile

HERE = Path(__file__).resolve().parent
DATA = HERE / ".local"
LOCAL_WATCH_FILES = {"app-watch.json", "watch-recovery.json", "watch-recovery.state.json"}


def copy_tree(source, dest):
    shutil.copytree(source, dest, dirs_exist_ok=True, ignore=shutil.ignore_patterns(
        "__pycache__", "*.pyc", "*.pyo", "site-packages", "test", "tests", "ensurepip", "idlelib", "venv"))


def stage(dest):
    config = DATA/"google-assets"/"endpoint.json"
    if not config.is_file():
        raise FileNotFoundError("Provision .local/google-assets/endpoint.json with the public HTTPS origin and certificate before packaging (see GOOGLE.md).")
    endpoint = json.loads(config.read_text())
    if set(endpoint) != {"origin", "cert"} or not endpoint["origin"].startswith("https://") or not endpoint["cert"]:
        raise ValueError("Expected only the HTTPS origin and public certificate")
    source = Path(sys.base_prefix)
    runtime = dest / "runtime"
    runtime.mkdir(parents=True, exist_ok=True)
    for name in ("python.exe", "LICENSE.txt", *[f.name for f in source.glob("*.dll")]):
        shutil.copyfile(source/name, runtime/name)
    for name in ("DLLs", "Lib"):
        copy_tree(source/name, runtime/name)
    for name in ("psutil",):
        dist = importlib.metadata.distribution(name)
        copy_tree(Path(dist.locate_file(name)), runtime/"Lib"/name)
        for file in dist.files:
            if "license" in file.name.lower():
                shutil.copyfile(dist.locate_file(file), runtime/(name + "-" + file.name))
    (runtime/f"python{sys.version_info.major}{sys.version_info.minor}._pth").write_text("Lib\nDLLs\n..\n")
    # The installer stages and swaps the whole runtime during repair.
    for module in ("app_watch.py", "extra_readings.py", "watch_recovery.py",
                   "vm_inventory.py", "vm_history.py", "backup_evidence.py"):
        shutil.copyfile(HERE/module, runtime/"Lib"/module)
    for name in ("install-account.ps1", "windows_account.py"):
        shutil.copyfile(HERE/name, dest/name)
    (dest/"endpoint.json").write_text(json.dumps(endpoint))


def package(target):
    # Keep both the staging tree and partial ZIP off the live download path.
    with TemporaryDirectory(prefix="account-", dir=target.parent) as tmp:
        dest = Path(tmp) / "app"
        stage(dest)
        archive = Path(tmp) / "windows.zip"
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED, compresslevel=4) as output:
            for path in dest.rglob("*"):
                if path.is_file():
                    if (path.name.casefold() in LOCAL_WATCH_FILES or
                            path.suffix.lower() in (".key", ".db", ".dat", ".bin", ".pem", ".pfx", ".pending", ".sqlite")):
                        raise ValueError("Private file in package directory")
                    output.write(path, path.relative_to(dest))
        archive.replace(target)
    print(target)


if __name__ == "__main__":
    package(Path(sys.argv[1]))
