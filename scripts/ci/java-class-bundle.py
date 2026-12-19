"""Pack only test and production bytecode. Run in the Maven module directory."""
import hashlib
from pathlib import Path
import re
import shutil
import sys
import tempfile
import zipfile

ROOTS = ('classes', 'test-classes')


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def pack(path):
    with zipfile.ZipFile(path, 'x', zipfile.ZIP_DEFLATED, compresslevel=1) as z:
        for root in ROOTS:
            files = list((Path('target') / root).rglob('*.class'))
            if not files:
                raise ValueError('missing compiled ' + root)
            for f in files:
                if f.is_symlink() or not f.resolve().is_relative_to(Path('target').resolve()):
                    raise ValueError('external file')
                z.write(f, f.relative_to('target').as_posix())
    print(digest(path))


def restore(path, expected):
    if path.stat().st_size > 128 * 1024**2 or digest(path) != expected:
        raise ValueError('bundle size or digest mismatch')
    if Path('target').exists():
        raise ValueError('existing target')
    with tempfile.TemporaryDirectory(dir='.') as tmp, zipfile.ZipFile(path) as z:
        stage = Path(tmp) / 'target'
        size = 0
        for item in z.infolist():
            name = item.filename
            if not re.fullmatch(r'(classes|test-classes)/([\w$-]+/)*[\w$-]+\.class', name):
                raise ValueError('unexpected entry')
            size += item.file_size
            if size > 512 * 1024**2:
                raise ValueError('expanded limit')
            dst = stage / name
            dst.parent.mkdir(parents=True, exist_ok=True)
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
