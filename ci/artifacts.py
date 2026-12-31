"""Keep one verified CodexRemote artifact per platform and Android channel."""
import re


PACKAGE = re.compile(r"CodexRemote-(\d+\.\d+\.\d+)(-Windows-x64\.zip|-macOS-arm64\.zip|-preview\.apk|\.apk)")


def install(package, out, *, executable=None):
    match = PACKAGE.fullmatch(package.name)
    if not match or not package.is_file() or package.is_symlink():
        raise ValueError(f"Invalid build artifact: {package}")
    version, suffix = match.groups()
    current = tuple(map(int, version.split(".")))
    older = []
    for path in out.glob(f"CodexRemote-*{suffix}"):
        other = PACKAGE.fullmatch(path.name)
        if not other or other[2] != suffix or path.name == package.name or path.is_symlink() or not path.is_file():
            continue
        if tuple(map(int, other[1].split("."))) > current:
            raise FileExistsError(f"A newer build already exists: {path.name}")
        older.append(path)
    if executable:
        executable.replace(out / executable.name)
    target = package.replace(out / package.name)
    for path in older:
        path.unlink()
    return target
