from contextlib import contextmanager
import fcntl
import os
from pathlib import Path
from tempfile import NamedTemporaryFile

from cryptography.fernet import Fernet

from .catalog import data_file


API_KEYS = {"fred": "FRED_API_KEY", "bls": "BLS_API_KEY", "eia": "EIA_API_KEY"}


def key_path(source):
    return Path(data_file(f"marketedge-{source}.secret"))


@contextmanager
def vault():
    path = Path(data_file("marketedge-vault.key"))
    fd = os.open(path, os.O_RDWR | os.O_CREAT, 0o600)
    with os.fdopen(fd, "r+b") as file:
        fcntl.flock(file, fcntl.LOCK_EX)
        master = file.read()
        if not master:
            master = Fernet.generate_key()
            file.write(master)
            file.flush()
            os.fsync(file.fileno())
        yield Fernet(master)


def key_status(source):
    if key_path(source).is_file():
        return "saved"
    return "environment" if os.getenv(API_KEYS[source]) else "missing"


def source_key(source):
    try:
        encrypted = key_path(source).read_bytes()
    except FileNotFoundError:
        return os.getenv(API_KEYS[source])
    with vault() as cipher:
        return cipher.decrypt(encrypted).decode()


def save_source_key(source, value):
    path = key_path(source)
    if value is None:
        path.unlink(missing_ok=True)
        return
    with vault() as cipher:
        with NamedTemporaryFile(dir=path.parent, delete=False) as temporary:
            name = temporary.name
            try:
                temporary.write(cipher.encrypt(value.encode()))
                temporary.flush()
                os.fsync(temporary.fileno())
                os.replace(name, path)
            finally:
                Path(name).unlink(missing_ok=True)
