"""Best-effort Windows icons for the server's live process inventory."""

import base64
from collections import OrderedDict
import ctypes
from ctypes import wintypes
from functools import lru_cache
from itertools import islice
import math
import os
import re
import struct
import threading
import time
import zlib

import psutil


_SIZE = 32
_MAX_PNG = 16 * 1024
_MAX_IMAGE = 512 * 1024
_MAX_PIDS = 4
_CACHE_SIZE = 128
_TTL = 120
_MISS_TTL = 20
_CACHE = OrderedDict()
_LOCK = threading.Lock()
_WINDOWS = os.name == "nt"
_PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
_INVALID_COMPONENT = re.compile(r'[<>:"/\\|?*\x00-\x1f]')
_DOS_DEVICE = re.compile(
    r"CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|(?:COM|LPT)[0-9¹²³]", re.IGNORECASE
)


def _plain_component(name):
    return (
        bool(name)
        and not name.endswith((" ", "."))
        and not _INVALID_COMPONENT.search(name)
        and not _DOS_DEVICE.fullmatch(name.split(".", 1)[0].rstrip(" "))
    )


def _executable_path(path, app):
    if not 4 <= len(path) < 260 or not re.match(r"^[A-Za-z]:\\", path):
        return False
    parts = path[3:].split("\\")
    return all(map(_plain_component, parts)) and parts[-1].lower() == app


def get_icon(app: str, pids: list[int]) -> str | None:
    """Return a base64 PNG for an app and candidate PIDs from the live inventory."""
    if not _WINDOWS or not isinstance(app, str) or not 5 <= len(app) <= 255:
        return None
    app = app.lower()
    if not app.endswith(".exe") or not _plain_component(app):
        return None

    seen = set()
    for pid in islice(pids, _MAX_PIDS):
        if type(pid) is not int or not 0 < pid <= 0xFFFFFFFF or pid in seen:
            continue
        seen.add(pid)
        try:
            # Serialize cache fills so concurrent panel requests share the same work.
            with _LOCK:
                process = psutil.Process(pid)
                created = process.create_time()
                if not math.isfinite(created) or created <= 0:
                    continue
                icon = _cached_icon(app, process, created)
        except (psutil.Error, OSError, ValueError):
            continue
        if icon is not None:
            return icon
    return None


def _cached_icon(app, process, created):
    key = (app, process.pid, created)
    entry = _CACHE.get(key)
    if entry is not None and time.monotonic() < entry[0]:
        _CACHE.move_to_end(key)
        return entry[1]

    icon = None
    try:
        if process.name().lower() == app:
            path = process.exe()
            if _executable_path(path, app):
                if psutil.Process(process.pid).create_time() != created:
                    return None
                png = _extract_png(path)
                if png and len(png) <= _MAX_PNG:
                    icon = base64.b64encode(png).decode("ascii")
    except (psutil.Error, OSError, ValueError, AttributeError):
        pass

    if psutil.Process(process.pid).create_time() != created:
        return None
    _CACHE[key] = (time.monotonic() + (_TTL if icon else _MISS_TTL), icon)
    _CACHE.move_to_end(key)
    if len(_CACHE) > _CACHE_SIZE:
        _CACHE.popitem(last=False)
    return icon


class _UnicodeString(ctypes.Structure):
    _fields_ = [
        ("length", wintypes.USHORT),
        ("max_length", wintypes.USHORT),
        ("buffer", wintypes.LPWSTR),
    ]


class _ObjectAttributes(ctypes.Structure):
    _fields_ = [
        ("length", wintypes.ULONG),
        ("root", wintypes.HANDLE),
        ("name", ctypes.POINTER(_UnicodeString)),
        ("attributes", wintypes.ULONG),
        ("security_descriptor", ctypes.c_void_p),
        ("security_quality_of_service", ctypes.c_void_p),
    ]


class _IoStatusBlock(ctypes.Structure):
    _fields_ = [("status_or_pointer", ctypes.c_void_p), ("information", ctypes.c_size_t)]


class _BitmapInfo(ctypes.Structure):
    _fields_ = [
        ("size", wintypes.DWORD),
        ("width", wintypes.LONG),
        ("height", wintypes.LONG),
        ("planes", wintypes.WORD),
        ("bits_per_pixel", wintypes.WORD),
        ("remaining", wintypes.DWORD * 6),
    ]


@lru_cache(maxsize=1)
def _windows_api():
    handle, dword, boolean = wintypes.HANDLE, wintypes.DWORD, wintypes.BOOL
    ptr, integer, string = ctypes.c_void_p, ctypes.c_int, wintypes.LPWSTR
    bindings = (
        ("kernel32", (
            ("QueryDosDeviceW", dword, (wintypes.LPCWSTR, string, dword)),
            ("GetFinalPathNameByHandleW", dword, (handle, string, dword, dword)),
            ("GetFileInformationByHandleEx", boolean, (handle, integer, ptr, dword)),
            ("GetFileType", dword, (handle,)),
            ("CloseHandle", boolean, (handle,)),
        )),
        ("ntdll", (
            ("NtOpenFile", wintypes.LONG, (
                ctypes.POINTER(handle), dword, ctypes.POINTER(_ObjectAttributes),
                ctypes.POINTER(_IoStatusBlock), dword, dword,
            )),
        )),
        ("user32", (
            ("CreateIconFromResourceEx", handle, (ptr, dword, boolean, dword, integer, integer, dword)),
            ("DrawIconEx", boolean, (handle, integer, integer, handle, integer, integer, wintypes.UINT, handle, wintypes.UINT)),
            ("DestroyIcon", boolean, (handle,)),
        )),
        ("gdi32", (
            ("CreateCompatibleDC", handle, (handle,)),
            ("CreateDIBSection", handle, (handle, ptr, wintypes.UINT, ctypes.POINTER(ptr), handle, dword)),
            ("SelectObject", handle, (handle, handle)),
            ("GdiFlush", boolean, ()),
            ("DeleteObject", boolean, (handle,)),
            ("DeleteDC", boolean, (handle,)),
        )),
    )
    functions = {}
    for library, signatures in bindings:
        dll = ctypes.WinDLL(library, winmode=0x800)  # LOAD_LIBRARY_SEARCH_SYSTEM32
        for name, result, args in signatures:
            function = getattr(dll, name)
            function.restype = result
            function.argtypes = args
            functions[name] = function
    return functions


def _open_local_exe(path, api):
    import msvcrt

    device = ctypes.create_unicode_buffer(512)
    if not api["QueryDosDeviceW"](path[:2], device, len(device)):
        return None
    # Drive aliases, network shares, and device paths from the inventory are
    # ineligible. Open the resolved local volume directly with OBJ_DONT_REPARSE.
    if not re.fullmatch(r"\\Device\\HarddiskVolume[0-9]+", device.value, re.ASCII | re.IGNORECASE):
        return None
    native_path = device.value + path[2:]
    buffer = ctypes.create_unicode_buffer(native_path)
    name = _UnicodeString(ctypes.sizeof(buffer) - 2, ctypes.sizeof(buffer),
                          ctypes.cast(buffer, wintypes.LPWSTR))
    attributes = _ObjectAttributes(ctypes.sizeof(_ObjectAttributes), None,
                                   ctypes.pointer(name), 0x1040, None, None)
    handle = wintypes.HANDLE()
    # SYNCHRONIZE | FILE_READ_ATTRIBUTES | FILE_READ_DATA, FILE_SHARE_READ,
    # FILE_SYNCHRONOUS_IO_NONALERT | FILE_NON_DIRECTORY_FILE.
    status = api["NtOpenFile"](ctypes.byref(handle), 0x100081, ctypes.byref(attributes),
                               ctypes.byref(_IoStatusBlock()), 1, 0x60)
    if status != 0 or not handle:
        return None
    try:
        if api["GetFileType"](handle) != 1:  # FILE_TYPE_DISK
            return None
        tag = (wintypes.DWORD * 2)()  # FILE_ATTRIBUTE_TAG_INFO
        if not api["GetFileInformationByHandleEx"](handle, 9, tag, ctypes.sizeof(tag)):
            return None
        # Reject directory, reparse point, offline, and recall-on-access files.
        if tag[0] & (0x10 | 0x400 | 0x1000 | 0x40000 | 0x400000):
            return None
        actual = ctypes.create_unicode_buffer(512)
        length = api["GetFinalPathNameByHandleW"](handle, actual, len(actual), 2)  # VOLUME_NAME_NT
        if not 0 < length < len(actual) or actual.value.lower() != native_path.lower():
            return None

        fd = msvcrt.open_osfhandle(handle.value, os.O_RDONLY | os.O_BINARY)
        handle = None  # The descriptor owns the handle now.
        try:
            return os.fdopen(fd, "rb")
        except BaseException:
            os.close(fd)
            raise
    finally:
        if handle:
            api["CloseHandle"](handle)


class _PEResources:
    """Read bounded numeric PE resource entries from an already open file."""

    def __init__(self, file):
        self.file = file
        self.file_size = os.fstat(file.fileno()).st_size
        if self.read(0, 2) != b"MZ":
            raise ValueError("Missing DOS signature")
        pe, = struct.unpack("<I", self.read(60, 4))
        if self.read(pe, 4) != b"PE\0\0":
            raise ValueError("Missing PE signature")
        section_count, = struct.unpack("<H", self.read(pe + 6, 2))
        optional_size, = struct.unpack("<H", self.read(pe + 20, 2))
        if not (1 <= section_count <= 96 and 2 <= optional_size <= 4096):
            raise ValueError("Invalid PE headers")
        optional = self.read(pe + 24, optional_size)
        magic, = struct.unpack_from("<H", optional)
        data_directories = {0x10B: 96, 0x20B: 112}.get(magic)
        if data_directories is None or optional_size < data_directories + 24:
            raise ValueError("Missing PE resource directory")
        count, = struct.unpack_from("<I", optional, data_directories - 4)
        self.rva, self.size = struct.unpack_from("<II", optional, data_directories + 16)
        if count < 3 or not self.rva or not 16 <= self.size <= 16 * 1024 * 1024:
            raise ValueError("Invalid PE resource directory")
        sections = self.read(pe + 24 + optional_size, section_count * 40)
        for offset in range(0, len(sections), 40):
            virtual_size, address, raw_size, file_offset = struct.unpack_from("<IIII", sections, offset + 8)
            delta = self.rva - address
            if 0 <= delta and delta + self.size <= min(virtual_size, raw_size):
                self.offset = file_offset + delta
                if self.offset + self.size <= self.file_size:
                    return
        raise ValueError("Unmapped PE resource directory")

    def read(self, offset, size):
        if not 0 <= offset <= self.file_size - size:
            raise ValueError("PE read outside the file")
        self.file.seek(offset)
        data = self.file.read(size)
        if len(data) != size:
            raise ValueError("Truncated PE")
        return data

    def resource(self, offset, size):
        if not 0 <= offset <= self.size - size:
            raise ValueError("PE read outside the resource directory")
        return self.read(self.offset + offset, size)

    def children(self, directory, *, subdirectories):
        """Return this directory's entries keyed by resource ID or resource name.

        Icon groups are frequently stored under a string name (IDI_APPICON,
        MAINICON) instead of a numeric ID, so a name is a first-class key. A
        named entry that cannot be read is skipped rather than discarding a
        file that still holds usable icons.
        """
        named, numeric = struct.unpack("<HH", self.resource(directory + 12, 4))
        if named + numeric > 512:
            raise ValueError("Too many PE resource entries")
        entries = self.resource(directory + 16, (named + numeric) * 8)
        found = {}
        for entry, target in struct.iter_unpack("<II", entries):
            if bool(target & 0x80000000) != subdirectories:
                continue
            if entry & 0x80000000:
                name = self.name(entry & 0x7FFFFFFF)
                if name is not None:
                    found[name] = target & 0x7FFFFFFF
            elif entry <= 0xFFFF:
                found[entry] = target & 0x7FFFFFFF
        return found

    def name(self, offset):
        """Read a length-prefixed UTF-16 resource name, or None when unusable."""
        try:
            length, = struct.unpack("<H", self.resource(offset, 2))
            if not 1 <= length <= 128:
                return None
            return self.resource(offset + 2, length * 2).decode("utf-16-le", "replace")
        except (ValueError, UnicodeDecodeError):
            return None

    def payload(self, directory, max_size, language=None):
        entries = self.children(directory, subdirectories=False)
        if not entries:
            return None, language
        language = language if language in entries else next(iter(entries))
        rva, size = struct.unpack("<II", self.resource(entries[language], 8))
        if not 0 < size <= max_size:
            return None, language
        return self.resource(rva - self.rva, size), language

    def icon_images(self):
        types = self.children(0, subdirectories=True)
        if 3 not in types or 14 not in types:  # RT_ICON and RT_GROUP_ICON
            return
        icons = self.children(types[3], subdirectories=True)
        groups = self.children(types[14], subdirectories=True)
        for directory in islice(groups.values(), 4):
            group, language = self.payload(directory, 6 + 14 * 64)
            if not group or len(group) < 6:
                continue
            reserved, kind, count = struct.unpack_from("<HHH", group)
            if reserved or kind != 1 or not 1 <= count <= 64 or len(group) != 6 + 14 * count:
                continue
            choices = []
            for width, height, _, _, _, depth, _, icon_id in struct.iter_unpack("<BBBBHHIH", group[6:]):
                size = max(width or 256, height or 256)
                if icon_id in icons:
                    choices.append((abs(size - _SIZE), size < _SIZE, -depth, icon_id))
            for _, _, _, icon_id in sorted(choices)[:4]:
                image, _ = self.payload(icons[icon_id], _MAX_IMAGE, language)
                if image and (_bounded_image(image) or _bounded_png(image)):
                    yield image


def _bounded_image(image):
    # Accept only uncompressed icon bitmaps whose header accounts for the whole
    # payload. The color plane and palette must be complete; what follows is the
    # transparency plane. Windows consumes the geometry rather than the trailing
    # length, so the plane may be one bit per pixel (the usual layout), a full
    # byte per pixel (Firefox and other authoring tools), or carry a short pad.
    # Embedding a payload larger than the plane's own bound leaves room to treat
    # unrelated bytes as pixels, so the window is closed there.
    if len(image) < 40:
        return False
    header_size, width, height, planes, depth, compression = struct.unpack_from("<IiiHHI", image)
    if (header_size != 40 or not 0 < width <= 256 or not 0 < height <= 512 or height % 2
            or planes != 1 or depth not in (1, 4, 8, 24, 32) or compression != 0):
        return False
    image_size, = struct.unpack_from("<I", image, 20)
    colors, important_colors = struct.unpack_from("<II", image, 32)
    max_colors = 1 << depth if depth <= 8 else 0
    if colors not in (0, max_colors) or important_colors > max_colors:
        return False
    rows = height // 2
    pixel_bytes = ((width * depth + 31) // 32) * 4 * rows
    masks = (((width + 31) // 32) * 4 * rows, width * rows)
    total = 40 + 4 * (colors or max_colors) + pixel_bytes
    return (image_size in (0, pixel_bytes, *(pixel_bytes + mask for mask in masks))
            and total + min(masks) <= len(image) <= total + max(masks))


_PNG_FORMATS = frozenset({(1, 0), (2, 0), (4, 0), (8, 0), (16, 0), (8, 2), (16, 2),
                          (1, 3), (2, 3), (4, 3), (8, 3), (8, 4), (16, 4), (8, 6), (16, 6)})


def _bounded_png(image):
    # Vista and later store large icon frames as PNG inside RT_ICON, and the
    # shell renders them. Validate the container without decompressing it: a
    # complete PNG with verified chunk checksums has no room for the truncated
    # or spliced bytes a renderer would have to guess about.
    if not 8 + 33 <= len(image) <= _MAX_IMAGE or image[:8] != _PNG_SIGNATURE:
        return False
    offset, data_chunks = 8, 0
    for index in range(32):
        if offset > len(image) - 12:
            return False
        size, = struct.unpack_from(">I", image, offset)
        kind = image[offset + 4:offset + 8]
        if size > len(image) - offset - 12:
            return False
        body = image[offset + 8:offset + 8 + size]
        crc, = struct.unpack_from(">I", image, offset + 8 + size)
        if crc != zlib.crc32(kind + body) & 0xFFFFFFFF:
            return False
        if index == 0:
            if kind != b"IHDR" or size != 13:
                return False
            width, height, depth, color, compression, filtering = struct.unpack_from(">IIBBBB", body)
            if (not 1 <= width <= 256 or not 1 <= height <= 256 or (depth, color) not in _PNG_FORMATS
                    or compression or filtering):
                return False
        elif kind == b"IDAT":
            data_chunks += 1
        elif kind == b"IEND":
            return size == 0 and data_chunks > 0 and offset + 12 == len(image)
        offset += 12 + size
    return False


def _extract_png(path):
    api = _windows_api()
    file = _open_local_exe(path, api)
    if file is None:
        return None
    with file:
        for image in _PEResources(file).icon_images():
            resource = ctypes.create_string_buffer(image)
            icon = api["CreateIconFromResourceEx"](resource, len(image), True, 0x00030000, _SIZE, _SIZE, 0)
            if icon:
                try:
                    png = _render_png(icon, api)
                    if png:
                        return png
                finally:
                    api["DestroyIcon"](icon)
    return None


def _render_png(icon, api):
    dc = api["CreateCompatibleDC"](None)
    if not dc:
        return None
    bitmap = original = None
    try:
        pixels = ctypes.c_void_p()
        info = _BitmapInfo(ctypes.sizeof(_BitmapInfo), _SIZE, -_SIZE, 1, 32)
        bitmap = api["CreateDIBSection"](dc, ctypes.byref(info), 0, ctypes.byref(pixels), None, 0)
        if not bitmap or not pixels:
            return None
        original = api["SelectObject"](dc, bitmap)
        if not original:
            return None

        # Rendering on black and white recovers opacity for modern alpha icons
        # and icons that use the legacy transparency mask.
        length = _SIZE * _SIZE * 4
        layers = []
        for background in (0, 255):
            ctypes.memset(pixels, background, length)
            if not api["DrawIconEx"](dc, 0, 0, icon, _SIZE, _SIZE, 0, None, 3):
                return None
            if not api["GdiFlush"]():
                return None
            layers.append(ctypes.string_at(pixels, length))
        return _encode_png(*layers)
    finally:
        if original:
            api["SelectObject"](dc, original)
        api["DeleteDC"](dc)
        if bitmap:
            api["DeleteObject"](bitmap)


def _encode_png(black, white):
    rows = bytearray()
    visible = False
    for offset in range(0, len(black), 4):
        if offset % (_SIZE * 4) == 0:
            rows.append(0)  # PNG filter type None
        rgb = (offset + 2, offset + 1, offset)
        transparency = max(0, min(white[i] - black[i] for i in rgb))
        alpha = 255 - transparency
        visible |= alpha != 0
        rows.extend(min(255, (black[i] * 255 + alpha // 2) // alpha) if alpha else 0 for i in rgb)
        rows.append(alpha)
    if not visible:
        return None

    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", _SIZE, _SIZE, 8, 6, 0, 0, 0)
    return _PNG_SIGNATURE + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")
