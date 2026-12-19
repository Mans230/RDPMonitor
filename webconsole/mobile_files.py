"""Private Windows transfer folder and process-local resumable uploads."""
from contextlib import ExitStack, contextmanager
import ctypes
from ctypes import wintypes
from dataclasses import dataclass
import hashlib
import heapq
import os
from pathlib import Path
import re
import secrets
import time
from threading import Lock


PREFIX = "/api/files/v1/"
ROOT_NAME = "mobile-transfers"
MAX_BYTES = 128 * 1024 * 1024
CHUNK_BYTES = 1024 * 1024
PAGE_SIZE = 100
UPLOAD_TTL = 30 * 60
MAX_UPLOADS = 16
MAX_RECORDS = 256
PART_PREFIX = ".rdp-upload-"
SEARCH_DEPTH = 8
SEARCH_ENTRIES = 4000
UNAVAILABLE = "File transfer is unavailable."
NOT_FOUND = "File or folder not found."
CONFLICT = "Upload conflicts with the current destination or offset."
DEVICE_NAME = re.compile(r"(?:CON|PRN|AUX|NUL|CLOCK\$|CONIN\$|CONOUT\$|(?:COM|LPT)[0-9¹²³])",
                         re.IGNORECASE)
UPLOAD_ID = re.compile(r"[A-Za-z0-9_-]{32}")
INVALID_HANDLE = ctypes.c_void_p(-1).value
DIRECTORY = 0x10
REPARSE_POINT = 0x400
READ_ATTRIBUTES = 0x80
GENERIC_READ = 0x80000000
GENERIC_WRITE = 0x40000000
DELETE = 0x10000
SHARE_READ = 1
SHARE_WRITE = 2
OPEN_EXISTING = 3
CREATE_NEW = 1
OPEN_REPARSE_POINT = 0x00200000
BACKUP_SEMANTICS = 0x02000000
FILE_RENAME_INFO = 3
FILE_DISPOSITION_INFO = 4
DRIVE_FIXED = 3


class FilesError(ValueError):
    def __init__(self, status, message):
        super().__init__(message)
        self.status = status


def component(name):
    if (not isinstance(name, str) or not name or len(name.encode("utf-16-le", "surrogatepass")) > 510
            or name in (".", "..") or name[-1] in ". "
            or any(c in '<>:"/\\|?*' or ord(c) < 32 or 0xD800 <= ord(c) <= 0xDFFF for c in name)
            or DEVICE_NAME.fullmatch(name.split(".", 1)[0].rstrip(" "))
            or name.lower().startswith(PART_PREFIX)):
        raise FilesError(400, "Invalid file or folder name.")
    return name


def relative(path):
    if not isinstance(path, str) or len(path) > 2048 or path.count("/") >= 32:
        raise FilesError(400, "Invalid relative path.")
    return tuple(map(component, path.split("/"))) if path else ()


def _search_rank(name, term):
    """Exact, then prefix, then substring; None when the name does not match."""
    value = name.lower()
    if value == term:
        return 0
    if value.startswith(term):
        return 1
    if term in value:
        return 2
    return None


def check_root(root):
    if root != "transfer":
        raise FilesError(404, UNAVAILABLE)


def access(session, allow_monitoring):
    if session.get("actor") != "owner":
        raise FilesError(403, "Owner passkey session required.")
    if not session.get("mobile") or session.get("mobile_scope") == "administration":
        return True
    if allow_monitoring and session.get("mobile_scope") == "monitoring:read":
        return False
    raise FilesError(403, "File transfer is not available for this session.")


class FileInfo(ctypes.Structure):
    _fields_ = [
        ("attributes", wintypes.DWORD), ("created", wintypes.FILETIME),
        ("accessed", wintypes.FILETIME), ("modified", wintypes.FILETIME),
        ("volume", wintypes.DWORD), ("size_high", wintypes.DWORD),
        ("size_low", wintypes.DWORD), ("links", wintypes.DWORD),
        ("index_high", wintypes.DWORD), ("index_low", wintypes.DWORD),
    ]

    @property
    def identity(self):
        return self.volume, self.index_high, self.index_low

    @property
    def size(self):
        return (self.size_high << 32) + self.size_low


class RenameInfo(ctypes.Structure):
    _fields_ = [
        ("flags", wintypes.DWORD), ("root_directory", wintypes.HANDLE),
        ("name_bytes", wintypes.DWORD), ("name", wintypes.WCHAR * 1),
    ]


def _win_function(name, result, *args):
    function = getattr(ctypes.WinDLL("kernel32", use_last_error=True), name)
    function.argtypes = args
    function.restype = result
    return function


if os.name == "nt":
    import msvcrt

    _create = _win_function("CreateFileW", wintypes.HANDLE, wintypes.LPCWSTR, wintypes.DWORD,
                            wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD,
                            wintypes.DWORD, wintypes.HANDLE)
    _close = _win_function("CloseHandle", wintypes.BOOL, wintypes.HANDLE)
    _info = _win_function("GetFileInformationByHandle", wintypes.BOOL, wintypes.HANDLE,
                          ctypes.POINTER(FileInfo))
    _final_name = _win_function("GetFinalPathNameByHandleW", wintypes.DWORD, wintypes.HANDLE,
                                wintypes.LPWSTR, wintypes.DWORD, wintypes.DWORD)
    _set_info = _win_function("SetFileInformationByHandle", wintypes.BOOL, wintypes.HANDLE,
                              ctypes.c_int, ctypes.c_void_p, wintypes.DWORD)
    _drive_type = _win_function("GetDriveTypeW", wintypes.UINT, wintypes.LPCWSTR)
    _volume_info = _win_function("GetVolumeInformationW", wintypes.BOOL, wintypes.LPCWSTR,
                                 wintypes.LPWSTR, wintypes.DWORD, ctypes.c_void_p,
                                 ctypes.c_void_p, ctypes.c_void_p, wintypes.LPWSTR,
                                 wintypes.DWORD)


def _open(path, desired, share, creation=OPEN_EXISTING):
    handle = _create(str(path), desired, share, None, creation,
                     OPEN_REPARSE_POINT | BACKUP_SEMANTICS, None)
    if handle == INVALID_HANDLE:
        raise ctypes.WinError(ctypes.get_last_error())
    return handle


def _checked(handle, path, *, directory):
    info = FileInfo()
    if not _info(handle, ctypes.byref(info)):
        raise ctypes.WinError(ctypes.get_last_error())
    is_dir = bool(info.attributes & DIRECTORY)
    if (info.attributes & REPARSE_POINT or is_dir != directory
            or (not is_dir and info.links != 1)):
        raise FilesError(404, NOT_FOUND)
    name = ctypes.create_unicode_buffer(32768)
    count = _final_name(handle, name, len(name), 0)
    if not count or count >= len(name) or os.path.normcase(name.value) != os.path.normcase(str(path)):
        raise FilesError(404, NOT_FOUND)
    return info


@contextmanager
def _directory(path):
    handle = _open(path, READ_ATTRIBUTES, SHARE_READ | SHARE_WRITE)
    try:
        yield _checked(handle, path, directory=True)
    finally:
        _close(handle)


@contextmanager
def _entry(path, directory, read=False):
    handle = _open(path, GENERIC_READ if read else READ_ATTRIBUTES, SHARE_READ)
    try:
        info = _checked(handle, path, directory=directory)
        if not read:
            yield info, None
            return
        fd = msvcrt.open_osfhandle(handle, os.O_RDONLY | os.O_BINARY)
        handle = None  # The descriptor owns the handle now.
        with os.fdopen(fd, "rb") as stream:
            yield info, stream
    finally:
        if handle is not None:
            _close(handle)


def _delete_on_close(handle, enabled):
    delete_file = ctypes.c_ubyte(enabled)
    if not _set_info(handle, FILE_DISPOSITION_INFO, ctypes.byref(delete_file), ctypes.sizeof(delete_file)):
        raise ctypes.WinError(ctypes.get_last_error())


def _rename(handle, path):
    name = (str(path) + "\0").encode("utf-16-le")
    buffer = ctypes.create_string_buffer(ctypes.sizeof(RenameInfo) + len(name))
    info = RenameInfo.from_buffer(buffer)
    info.name_bytes = len(name) - 2
    ctypes.memmove(ctypes.addressof(buffer) + RenameInfo.name.offset, name, len(name))
    # FileRenameInfo with ReplaceIfExists left false.
    if not _set_info(handle, FILE_RENAME_INFO, buffer, RenameInfo.name.offset + len(name)):
        raise ctypes.WinError(ctypes.get_last_error())


@dataclass
class Upload:
    session: str
    parts: tuple
    name: str
    directory_id: tuple
    root_id: tuple
    size: int
    expires: float
    stream: object
    offset: int = 0
    complete: bool = False

    def status(self):
        return {"offset": self.offset, "complete": self.complete}


class MobileFiles:
    def __init__(self, suite, clock=time.monotonic):
        self.root = Path(os.path.abspath(suite)) / ROOT_NAME
        self.clock = clock
        self._uploads = {}
        self._lock = Lock()

    @contextmanager
    def _folder(self, parts=()):
        # Pin every ancestor without FILE_SHARE_DELETE, opening each final
        # component without following reparse points. ACLs exclude local
        # untrusted writers from the suite and transfer hierarchy.
        drive = self.root.anchor
        if os.name != "nt" or not re.fullmatch(r"[a-zA-Z]:\\", drive) or _drive_type(drive) != DRIVE_FIXED:
            raise FilesError(404, UNAVAILABLE)
        fs = ctypes.create_unicode_buffer(32)
        if not _volume_info(drive, None, 0, None, None, None, fs, len(fs)) or fs.value != "NTFS":
            raise FilesError(404, UNAVAILABLE)
        path = Path("\\\\?\\" + drive)
        with ExitStack() as stack:
            try:
                stack.enter_context(_directory(path))
                for part in self.root.parts[1:]:
                    path = path / part
                    root_info = stack.enter_context(_directory(path))
            except (OSError, FilesError):
                raise FilesError(404, UNAVAILABLE) from None
            info = root_info
            try:
                for part in parts:
                    path = path / part
                    info = stack.enter_context(_directory(path))
            except (OSError, FilesError):
                raise FilesError(404, NOT_FOUND) from None
            yield path, info, root_info

    def roots(self, can_upload):
        with self._folder():
            return {"roots": [{"id": "transfer", "name": "Transfer folder", "can_upload": can_upload}],
                    "max_bytes": MAX_BYTES, "chunk_bytes": CHUNK_BYTES}

    def listing(self, root, path, cursor=None):
        check_root(root)
        parts = relative(path)
        if cursor is not None:
            component(cursor)
        with self._folder(parts) as (folder, _, _), os.scandir(folder) as children:
            def candidates():
                for child in children:
                    if cursor is not None and child.name <= cursor:
                        continue
                    try:
                        component(child.name)
                    except FilesError:
                        continue
                    yield child

            page = heapq.nsmallest(PAGE_SIZE + 1, candidates(), key=lambda child: child.name)
            entries = []
            for child in page[:PAGE_SIZE]:
                try:
                    directory = child.is_dir(follow_symlinks=False)
                    with _entry(folder / child.name, directory) as (info, _):
                        entries.append({"name": child.name, "path": "/".join((*parts, child.name)),
                                        "kind": "folder" if directory else "file",
                                        "size": None if directory else info.size, "etag": None})
                except (OSError, FilesError):
                    continue
            return {"entries": entries,
                    "next_cursor": page[PAGE_SIZE - 1].name if len(page) > PAGE_SIZE else None}

    def search(self, term, limit=20, deadline_seconds=2.0, max_entries=SEARCH_ENTRIES,
               max_depth=SEARCH_DEPTH):
        """Bounded filename search inside the dedicated transfer root.

        Only ordinary files and folders are visited; reparse points are skipped so a
        search can never leave the approved root. The walk stops at the entry cap or
        the deadline, and the caller is told that the result may be incomplete.
        """
        needle = " ".join(str(term).split()).lower()[:64]
        if len(needle) < 2 or limit < 1:
            return {"items": [], "total": 0, "truncated": False}
        limit = min(int(limit), 50)
        deadline = time.monotonic() + max(0.1, min(10.0, float(deadline_seconds)))
        matches = []
        scanned = 0
        stopped = False
        with self._folder() as (root, _, _):
            def walk(folder, parts, depth):
                nonlocal scanned, stopped
                try:
                    children = os.scandir(folder)
                except OSError:
                    return
                with children:
                    for child in children:
                        scanned += 1
                        if scanned > max_entries or time.monotonic() > deadline:
                            stopped = True
                            return
                        try:
                            component(child.name)
                            directory = child.is_dir(follow_symlinks=False)
                            info = child.stat(follow_symlinks=False)
                            if child.is_symlink() or getattr(info, "st_file_attributes", 0) & REPARSE_POINT:
                                continue
                        except (OSError, FilesError):
                            continue
                        path = "/".join((*parts, child.name))
                        rank = _search_rank(child.name, needle)
                        if rank is not None:
                            matches.append((rank, path.lower(), {
                                "name": child.name, "path": path, "folder": directory,
                                "size": None if directory else info.st_size}))
                        if directory and depth < max_depth:
                            walk(child.path, (*parts, child.name), depth + 1)
                            if stopped:
                                return
            walk(root, (), 0)
        matches.sort(key=lambda item: (item[0], item[1]))
        total = len(matches)
        return {"items": [item[2] for item in matches[:limit]], "total": total,
                "truncated": stopped or total > limit}

    @contextmanager
    def download(self, root, path):
        check_root(root)
        parts = relative(path)
        if not parts:
            raise FilesError(404, NOT_FOUND)
        with self._folder(parts[:-1]) as (folder, _, _), ExitStack() as stack:
            try:
                info, stream = stack.enter_context(_entry(folder / parts[-1], False, read=True))
            except OSError:
                raise FilesError(404, NOT_FOUND) from None
            if info.size > MAX_BYTES:
                raise FilesError(413, "File exceeds the transfer limit.")
            digest = hashlib.sha256()
            for data in iter(lambda: stream.read(CHUNK_BYTES), b""):
                digest.update(data)
            stream.seek(0)
            yield stream, info.size, '"' + digest.hexdigest() + '"'

    def _new_part(self, directory, upload_id):
        path = directory / (PART_PREFIX + upload_id)
        handle = _open(path, GENERIC_READ | GENERIC_WRITE | DELETE, 0, CREATE_NEW)
        try:
            _delete_on_close(handle, True)
            fd = msvcrt.open_osfhandle(handle, os.O_RDWR | os.O_BINARY)
        except BaseException:
            _close(handle)
            raise
        return os.fdopen(fd, "r+b", buffering=0)

    def start(self, session, body):
        check_root(body.get("root"))
        parts, name = relative(body.get("path")), component(body.get("name"))
        size = body.get("size")
        if type(size) is not int or size < 0:
            raise FilesError(400, "Invalid upload size.")
        if size > MAX_BYTES:
            raise FilesError(413, "Upload is too large.")
        with self._lock, self._folder(parts) as (folder, info, root):
            if os.path.lexists(folder / name):
                raise FilesError(409, CONFLICT)
            if (len(self._uploads) >= MAX_RECORDS
                    or sum(not row.complete for row in self._uploads.values()) >= MAX_UPLOADS):
                raise FilesError(429, "Too many uploads. Retry later.")
            upload_id = secrets.token_urlsafe(24)
            # Stage in the dedicated root, even for an upload to a subfolder.
            staging = Path("\\\\?\\" + str(self.root))
            stream = self._new_part(staging, upload_id)
            row = Upload(session, parts, name, info.identity, root.identity, size,
                         self.clock() + UPLOAD_TTL, stream)
            try:
                if size == 0:
                    self._commit(row, folder / name)
            except BaseException:
                stream.close()
                raise
            self._uploads[upload_id] = row
            return {"id": upload_id, **row.status()}

    def _get(self, session, upload_id):
        row = self._uploads.get(upload_id) if UPLOAD_ID.fullmatch(upload_id) else None
        if row is None or row.session != session or row.expires <= self.clock():
            raise FilesError(404, "Upload not found.")
        return row

    def status(self, session, upload_id):
        with self._lock:
            return self._get(session, upload_id).status()

    def _commit(self, row, target):
        stream = row.stream
        if os.fstat(stream.fileno()).st_size != row.size:
            raise FilesError(409, CONFLICT)
        os.fsync(stream.fileno())
        handle = msvcrt.get_osfhandle(stream.fileno())
        _delete_on_close(handle, False)
        try:
            _rename(handle, target)
        except OSError as exc:
            _delete_on_close(handle, True)
            if exc.winerror in (80, 183) or os.path.lexists(target):
                raise FilesError(409, CONFLICT) from None
            raise
        row.offset = row.size
        row.complete = True
        stream.close()
        row.stream = None

    def append(self, session, upload_id, offset, data):
        with self._lock:
            row = self._get(session, upload_id)
            if (row.complete or offset != row.offset or not data
                    or len(data) > CHUNK_BYTES or offset + len(data) > row.size):
                raise FilesError(409, CONFLICT)
            with self._folder(row.parts) as (folder, info, root):
                if info.identity != row.directory_id or root.identity != row.root_id:
                    raise FilesError(409, CONFLICT)
                stream = row.stream
                stream.seek(offset)
                try:
                    if stream.write(data) != len(data):
                        raise OSError("Incomplete upload write.")
                    if offset + len(data) == row.size:
                        self._commit(row, folder / row.name)
                    else:
                        row.offset += len(data)
                except (OSError, FilesError):
                    if not row.complete:
                        try:
                            stream.truncate(offset)
                        except OSError:
                            stream.close()
                            del self._uploads[upload_id]
                    raise
            row.expires = self.clock() + UPLOAD_TTL
            return row.status()

    def expire(self):
        # The HTTP accept loop can retry on its next poll while disk I/O runs.
        if not self._lock.acquire(blocking=False):
            return
        try:
            now = self.clock()
            for upload_id, row in list(self._uploads.items()):
                if row.expires <= now:
                    if row.stream is not None:
                        row.stream.close()
                    del self._uploads[upload_id]
        finally:
            self._lock.release()

    def close(self):
        with self._lock:
            for row in self._uploads.values():
                if row.stream is not None:
                    row.stream.close()
            self._uploads.clear()
