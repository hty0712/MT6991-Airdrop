import hashlib
from copy import copy
from pathlib import Path
from struct import pack_into, unpack_from
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

def restore_wifi_policy(daemon: bytes) -> bytes:
    old_digest = "51975d0a4eda2e4de878e98d417b6b64526b0d2edef17f05778c99787e504891"
    offsets = (0x64F90, 0xCF230, 0x11DF60)
    unconditional = bytes.fromhex("f6 00 00 14")
    conditional = bytes.fromhex("c0 1e 00 37")
    restored = bytearray(daemon)
    for offset in offsets:
        restored[offset : offset + 4] = conditional

    original = bytearray(restored)
    for offset in offsets:
        original[offset : offset + 4] = unconditional
    if hashlib.sha256(original).hexdigest() != old_digest:
        raise ValueError("Unexpected Pad 2 daemon build")
    if daemon not in (bytes(original), bytes(restored)):
        raise ValueError("Pad 2 daemon has inconsistent coexistence branches")
    return bytes(restored)

def stored_archives(daemon: bytes) -> bytes:
    # owly deflates the whole send archive into a spool file before it even
    # sends /Ask. Photos and videos don't compress, so that is CPU time spent
    # before the first byte goes out. Encoder::new(kind, level) keeps the level
    # in w20 (`mov w20, w1`); pinning it to 0 makes flate2 write stored blocks,
    # still valid gzip and DVZip, about twice as fast to prepare and no larger
    # for media.
    offset = 0x4B8644  # vaddr 0x8B8644 in Encoder::new
    keep_level = bytes.fromhex("f4 03 01 2a")  # mov w20, w1
    level_zero = bytes.fromhex("14 00 80 52")  # mov w20, #0
    site = daemon[offset : offset + 4]
    if site == level_zero:
        return daemon
    if site != keep_level:
        raise ValueError(f"Unexpected compression-level instruction at {offset:#x}")
    patched = bytearray(daemon)
    patched[offset : offset + 4] = level_zero
    return bytes(patched)

def unstored(daemon: bytes) -> bytes:
    """The daemon as built, so the checks below see the bytes they know."""
    offset = 0x4B8644
    if daemon[offset : offset + 4] != bytes.fromhex("14 00 80 52"):
        return daemon
    original = bytearray(daemon)
    original[offset : offset + 4] = bytes.fromhex("f4 03 01 2a")
    return bytes(original)

# The daemon names itself with `cmd settings get global device_name`. Reading a
# key of its own instead lets the app give AirDrop a name without renaming the
# whole device (Bluetooth, hotspot). The watchdog fills the key in from
# device_name whenever the app has not set one.
NAME_SITES = (0x65F86F, 0x6609ED, 0x661AF5)
NAME_KEY_OLD = b"getglobaldevice_namesystem"
NAME_KEY_NEW = b"getglobalowly_d_namesystem"

def own_name_key(daemon: bytes) -> bytes:
    patched = bytearray(daemon)
    for offset in NAME_SITES:
        start = offset - len(b"getglobal")
        site = daemon[start : start + len(NAME_KEY_OLD)]
        if site == NAME_KEY_NEW:
            continue
        if site != NAME_KEY_OLD:
            raise ValueError(f"Unexpected device-name key at {offset:#x}")
        patched[start : start + len(NAME_KEY_NEW)] = NAME_KEY_NEW
    return bytes(patched)

def system_name_key(daemon: bytes) -> bytes:
    """The daemon as built, before own_name_key."""
    original = bytearray(daemon)
    for offset in NAME_SITES:
        start = offset - len(b"getglobal")
        if daemon[start : start + len(NAME_KEY_NEW)] == NAME_KEY_NEW:
            original[start : start + len(NAME_KEY_OLD)] = NAME_KEY_OLD
    return bytes(original)

# Daemon::send canonicalizes every path (links resolved) and takes it only under
# /data/data/com.coloros.oshare/cache/owly-send or /data/user/0/com.coloros.oshare/cache/owly-send.
# The second root is the first one through its link, so it never matches a canonical path.
# Pointing it at the owner's shared storage instead (the "/data/media/0" prefix of
# "/data/media/0/Download/Owly", same page) and joining two empty parts lets a gallery file be
# sent through a link, in place, instead of being copied first. File offset = vaddr - 0x400000.
OUTBOX_SITES = (
    (0x20C1DC, "00 b0 24 91", "00 44 1d 91"),  # add x0, x0, #0x92c ("/data/user/0") -> #0x751 ("/data/media/0")
    (0x20C1E0, "81 01 80 52", "a1 01 80 52"),  # mov w1, #12 -> #13
    (0x20C1EC, "43 02 80 52", "03 00 80 52"),  # mov w3, #18 ("com.coloros.oshare") -> #0
    (0x20C208, "e3 01 80 52", "03 00 80 52"),  # mov w3, #15 ("cache/owly-send") -> #0
)

def shared_storage_outbox(daemon: bytes) -> bytes:
    if daemon[0x665751 : 0x665751 + 13] != b"/data/media/0":
        raise ValueError("Unexpected shared-storage string in the daemon")
    patched = bytearray(daemon)
    for offset, old, new in OUTBOX_SITES:
        site = daemon[offset : offset + 4]
        if site == bytes.fromhex(new):
            continue
        if site != bytes.fromhex(old):
            raise ValueError(f"Unexpected outbox instruction at {offset:#x}")
        patched[offset : offset + 4] = bytes.fromhex(new)
    return bytes(patched)

def private_outbox(daemon: bytes) -> bytes:
    """The daemon as built, before shared_storage_outbox."""
    original = bytearray(daemon)
    for offset, old, new in OUTBOX_SITES:
        if daemon[offset : offset + 4] == bytes.fromhex(new):
            original[offset : offset + 4] = bytes.fromhex(old)
    return bytes(original)

# The sender gives the receiver 20 s to answer /Ask (proto::sender::Config::new
# loads Duration { secs: 20 } from this constant; nothing else reads it). An
# iPhone answers /Ask only once its owner taps Accept, and its prompt shows up a
# few seconds late, so a send the owner accepts at a normal pace fails with
# "timed out". 120 s is what Apple's own sender allows.
ASK_TIMEOUT = 0x648488  # vaddr 0xA48488, the secs half of the Duration

def patient_ask(daemon: bytes) -> bytes:
    secs = unpack_from("<Q", daemon, ASK_TIMEOUT)[0]
    if secs == 120:
        return daemon
    if secs != 20 or unpack_from("<Q", daemon, ASK_TIMEOUT - 8)[0] != 16:
        raise ValueError("Unexpected /Ask timeout in the daemon")
    patched = bytearray(daemon)
    pack_into("<Q", patched, ASK_TIMEOUT, 120)
    return bytes(patched)

# Receiving, archive::extract::Rules::check takes a file only with a link count
# below 2 ("cmp w9, #2" before the mode test). iOS gives a shared folder's
# AppleDouble sidecar ("._Folder") the folder's own link count, so every folder
# from an iPhone failed with "isn't a plain file or directory". The archive is
# odc cpio, where each link carries its own data, so a linked file is simply
# written as a file of its own: the bound becomes 0xfff.
LINK_SITE = 0x49968C  # vaddr 0x89968C
LINK_OLD, LINK_NEW = "3f 09 00 71", "3f fd 3f 71"  # cmp w9, #0x2 -> cmp w9, #0xfff

def linked_entries(daemon: bytes) -> bytes:
    site = daemon[LINK_SITE : LINK_SITE + 4]
    if site == bytes.fromhex(LINK_NEW):
        return daemon
    if site != bytes.fromhex(LINK_OLD):
        raise ValueError("Unexpected link-count test in the daemon")
    patched = bytearray(daemon)
    patched[LINK_SITE : LINK_SITE + 4] = bytes.fromhex(LINK_NEW)
    return bytes(patched)

def single_links(daemon: bytes) -> bytes:
    """The daemon as built, before linked_entries."""
    if daemon[LINK_SITE : LINK_SITE + 4] != bytes.fromhex(LINK_NEW):
        return daemon
    original = bytearray(daemon)
    original[LINK_SITE : LINK_SITE + 4] = bytes.fromhex(LINK_OLD)
    return bytes(original)

def hasty_ask(daemon: bytes) -> bytes:
    """The daemon as built, before patient_ask."""
    if unpack_from("<Q", daemon, ASK_TIMEOUT)[0] != 120:
        return daemon
    original = bytearray(daemon)
    pack_into("<Q", original, ASK_TIMEOUT, 20)
    return bytes(original)

# Channels a profile is built for besides the daemon's own 149: AWDL lives on 6, 44 and 149 only.
# 44 shares Wi-Fi's 5 GHz block when Wi-Fi is on 36-48; 6 is the 2.4 GHz fallback (see channel.sh).
PROFILE_CHANNELS = (6, 44)

def channel_daemon(daemon: bytes, channel: int) -> bytes:
    sites = (
        (0x66068, 0), (0x66238, 4),
        (0xD0308, 0), (0xD04D8, 4),
        (0x11F038, 0), (0x11F208, 4),
    )
    profile = bytearray(daemon)
    for offset, register in sites:
        mov = 0x52800000 | register
        if unpack_from("<I", daemon, offset)[0] != mov | (149 << 5):
            raise ValueError(f"Unexpected channel instruction at {offset:#x}")
        pack_into("<I", profile, offset, mov | (channel << 5))
    return bytes(profile)

MODULE_PROP = "\n".join(
    [
        "id=owly",
        "name=AirDrop (MT6991)",
        "version=1.0.37-mt6991",
        "versionCode=137",
        "author=happybear; kernel stack ported from OPAirDrop (TimelessU/Weverses)",
        "description=AirDrop for MediaTek MT6991 devices: OnePlus Pad 2, OnePlus Ace 5 Ultra, OPPO Find X8s and X8s+.",
        "",
    ]
).encode()

def read_unix(path: Path) -> bytes:
    """Reads a script or config with LF endings even on a CRLF checkout."""
    return path.read_bytes().replace(b"\r\n", b"\n")

def strip_hash_comments(data: bytes) -> bytes:
    out = []
    sq = dq = False
    for number, line in enumerate(data.decode().split("\n")):
        if number == 0 and line.startswith("#!"):
            out.append(line)
            continue
        kept = []
        cut = False
        i = 0
        while i < len(line):
            c = line[i]
            if sq:
                sq = c != "'"
            elif dq:
                if c == "\\" and i + 1 < len(line):
                    kept.append(line[i : i + 2])
                    i += 2
                    continue
                dq = c != '"'
            elif c == "\\" and i + 1 < len(line):
                kept.append(line[i : i + 2])
                i += 2
                continue
            elif c == "'":
                sq = True
            elif c == '"':
                dq = True
            elif c == "#" and (i == 0 or line[i - 1] in " \t;&|("):
                cut = True
                break
            kept.append(c)
            i += 1
        text = "".join(kept)
        if cut:
            text = text.rstrip()
            if not text.strip():
                continue
        out.append(text)
    return ("\n".join(out).rstrip("\n") + "\n").encode()


def main() -> None:
    source = Path(__file__).resolve().parent
    # radio-install.sh / radio-remove.sh are generated into the APK by Gradle (syncRadioScripts).
    asset = source.parent / "assets" / "radio-mt6991.zip"
    staged = asset.with_suffix(".zip.new")
    try:
        with ZipFile(asset) as old, ZipFile(staged, "w") as new:
            daemon = linked_entries(patient_ask(shared_storage_outbox(own_name_key(stored_archives(restore_wifi_policy(unstored(private_outbox(system_name_key(hasty_ask(single_links(old.read("owly"))))))))))))
            for entry in old.infolist():
                if entry.filename.startswith("profiles/"):
                    continue
                if entry.filename in {"bin/remove.sh", "bin/channel.sh"}:
                    continue
                data = old.read(entry)
                if entry.filename == "owly":
                    data = daemon
                elif entry.filename == "bin/speed-vcmd":
                    # Static, so it needs no NDK to rebuild:
                    #   pip install ziglang
                    #   python -m ziglang cc -target aarch64-linux-musl -static -O2 -s -o speed-vcmd.bin speed-vcmd.c
                    data = (source / "speed-vcmd.bin").read_bytes()
                elif entry.filename == "service.sh":
                    data = read_unix(source / "service.sh")
                elif entry.filename in {"bin/owly-watch.sh", "bin/stack.sh", "bin/speed-watch.sh"}:
                    data = read_unix(source / Path(entry.filename).name)
                elif entry.filename == "module.prop":
                    data = MODULE_PROP
                elif entry.filename.endswith((".sh", ".toml")):
                    data = strip_hash_comments(data)
                new.writestr(copy(entry), data)
            for script in ("remove.sh", "channel.sh"):
                info = ZipInfo("bin/" + script)
                info.external_attr = 0o755 << 16
                new.writestr(info, read_unix(source / script), compress_type=ZIP_DEFLATED)
            for channel in PROFILE_CHANNELS:
                new.writestr(ZipInfo(f"profiles/{channel}/owly"), channel_daemon(daemon, channel), compress_type=ZIP_DEFLATED)
                new.writestr(ZipInfo(f"profiles/{channel}/owly_coex.ko"), old.read("owly_coex.ko"), compress_type=ZIP_DEFLATED)
        with ZipFile(staged) as check:
            damaged = check.testzip()
            if damaged:
                raise ValueError(f"Damaged ZIP member {damaged}")
        staged.replace(asset)
    finally:
        staged.unlink(missing_ok=True)

if __name__ == "__main__":
    main()
