"""Pack only test and production bytecode. Run in the Maven module directory."""
import hashlib
import os
import stat
from pathlib import Path
import re
import shutil
import sys
import tempfile
import zipfile

ROOTS = ('classes', 'test-classes')


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def collect(z, directory):
    # Reject links at each level. Do not resolve every ancestor for every file.
    info = directory.lstat()
    if not stat.S_ISDIR(info.st_mode) or getattr(info, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        raise ValueError('external directory')
    with os.scandir(directory) as entries:
        for e in sorted(entries, key=lambda item: item.name):
            if e.is_symlink() or (os.name == 'nt' and e.stat(follow_symlinks=False).st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT):
                raise ValueError('external file')
            if e.is_dir(follow_symlinks=False):
                collect(z, Path(e.path))
            elif e.name.endswith('.class'):
                if not e.is_file(follow_symlinks=False):
                    raise ValueError('not a regular file')
                f = Path(e.path)
                z.writestr(f.relative_to('target').as_posix(), f.read_bytes())


def pack(path):
    info = Path('target').lstat()
    if not stat.S_ISDIR(info.st_mode) or getattr(info, 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        raise ValueError('external target')
    with zipfile.ZipFile(path, 'x', zipfile.ZIP_DEFLATED, compresslevel=1) as z:
        for root in ROOTS:
            before = len(z.filelist)
            collect(z, Path('target') / root)
            if len(z.filelist) == before:
                raise ValueError('missing compiled ' + root)
    print(digest(path))


def restore(path, expected):
    if path.stat().st_size > 128 * 1024**2 or digest(path) != expected:
        raise ValueError('bundle size or digest mismatch')
    if Path('target').exists():
        raise ValueError('existing target')
    with tempfile.TemporaryDirectory(dir='.') as tmp, zipfile.ZipFile(path) as z:
        stage = Path(tmp) / 'target'
        size = 0
        created = set()
        for item in z.infolist():
            name = item.filename
            if not re.fullmatch(r'(classes|test-classes)/([\w$-]+/)*[\w$-]+\.class', name):
                raise ValueError('unexpected entry')
            size += item.file_size
            if size > 512 * 1024**2:
                raise ValueError('expanded limit')
            dst = stage / name
            if dst.parent not in created:
                dst.parent.mkdir(parents=True, exist_ok=True)
                created.add(dst.parent)
            with z.open(item) as src, dst.open('xb') as out:
                if src.read(4) != b'\xca\xfe\xba\xbe':
                    raise ValueError('invalid class')
                out.write(b'\xca\xfe\xba\xbe')
                shutil.copyfileobj(src, out)
        if not all((stage / root).is_dir() for root in ROOTS):
            raise ValueError('incomplete bundle')
        stage.rename('target')


if __name__ == '__main__':
    if sys.argv[1] == 'pack':
        pack(Path(sys.argv[2]))
    elif sys.argv[1] == 'restore':
        restore(Path(sys.argv[2]), sys.argv[3])
    else:
        raise SystemExit(2)
