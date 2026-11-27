"""Run the checked-out FastAPI app with a native Windows file lock."""

import os
import sys


def register_windows_flock():
    import msvcrt
    from types import ModuleType

    lock = ModuleType("fcntl")
    lock.LOCK_EX = 2
    lock.LOCK_NB = 4
    lock.LOCK_UN = 8
    operations = {lock.LOCK_EX | lock.LOCK_NB: msvcrt.LK_NBLCK, lock.LOCK_UN: msvcrt.LK_UNLCK}

    def flock(fd, operation):
        if hasattr(fd, "fileno"):
            fd = fd.fileno()
        if operation not in operations:
            raise ValueError("Stage supports only the app's exclusive nonblocking lock")
        previous = os.lseek(fd, 0, os.SEEK_CUR)
        try:
            os.lseek(fd, 0, os.SEEK_SET)
            msvcrt.locking(fd, operations[operation], 1)
        finally:
            os.lseek(fd, previous, os.SEEK_SET)

    lock.flock = flock
    sys.modules["fcntl"] = lock


if __name__ == "__main__":
    if os.name == "nt":
        register_windows_flock()
    sys.path.insert(0, os.getcwd())
    import uvicorn

    uvicorn.run("main:app", host="127.0.0.1", port=18083, workers=1)
