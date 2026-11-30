import struct, gzip, io, sys, hashlib
import boot_inspect as bi

RC_CONTENT = b"""# init.cc10root.rc - unlock Ali-customized adbd on CC10 (ailabs_s3 / MT8167)
# Source: github.com/lumentinker/cc10-mac-root (MIT)

on post-fs-data
    rm /data/misc/adb/disabled
    exec u:r:magisk:s0 root -- /sbin/magisk resetprop ro.secure 0
    exec u:r:magisk:s0 root -- /sbin/magisk resetprop ro.adb.secure 0
    exec u:r:magisk:s0 root -- /sbin/magisk resetprop ro.debuggable 1

on boot
    write /sys/fs/selinux/enforce 0
    exec u:r:magisk:s0 root -- /system/bin/toybox setenforce 0
    setprop persist.sys.adb.enabled 1
    setprop persist.sys.adb.root 1
    setprop sys.adb.root 1
    setprop service.adb.root 1
    setprop sys.usb.config adb
    setprop ctl.restart adbd

on property:sys.usb.config=none
    setprop sys.usb.config adb
"""

def build_cpio(entries):
    out = io.BytesIO()
    ino = 1
    for name, mode, content in entries:
        nb = name.encode() + b'\0'
        hdr = b'070701'
        fields = [ino, mode, 0, 0, 2 if (mode & 0o170000) == 0o040000 else 1,
                  0, len(content), 0, 0, 0, 0, len(nb), 0]
        hdr += b''.join(b'%08X' % f for f in fields)
        out.write(hdr)
        out.write(nb)
        pad = (-(110 + len(nb))) % 4
        out.write(b'\0' * pad)
        out.write(content)
        out.write(b'\0' * ((-len(content)) % 4))
        ino += 1
    # trailer
    nb = b'TRAILER!!!\0'
    hdr = b'070701' + b''.join(b'%08X' % f for f in [0,0,0,0,1,0,0,0,0,0,0,len(nb),0])
    out.write(hdr); out.write(nb)
    out.write(b'\0' * ((-(110 + len(nb))) % 4))
    buf = out.getvalue()
    buf += b'\0' * ((-len(buf)) % 512)
    return buf

def repack(src, dst):
    info = bi.parse_boot(src)
    raw = gzip.decompress(info['ramdisk'])
    entries = [(n, m, c) for n, m, s, c in bi.list_cpio(raw) if n != 'TRAILER!!!']
    names = [n for n, _, _ in entries]
    assert 'init.cc10root.rc' not in names, 'already injected'
    # modify init.rc
    new_entries = []
    for n, m, c in entries:
        if n == 'init.rc':
            text = c.decode()
            anchor = 'import /init.environ.rc'
            assert anchor in text
            text = text.replace(anchor, 'import /init.cc10root.rc\n' + anchor, 1)
            c = text.encode()
        new_entries.append((n, m, c))
    # insert rc file right after init.rc for tidiness
    idx = next(i for i, (n, _, _) in enumerate(new_entries) if n == 'init.rc')
    new_entries.insert(idx + 1, ('init.cc10root.rc', 0o100750, RC_CONTENT))
    new_rd = build_cpio(new_entries)
    gz = gzip.compress(new_rd, compresslevel=9, mtime=0)
    ps = info['page_size']
    hdr = bytearray(info['data'][:ps])
    struct.pack_into('<I', hdr, 16, len(gz))  # ramdisk_size
    kernel = info['kernel']
    out = io.BytesIO()
    out.write(hdr)
    out.write(kernel); out.write(b'\0' * ((-len(kernel)) % ps))
    out.write(gz); out.write(b'\0' * ((-len(gz)) % ps))
    img = out.getvalue()
    total = 16 * 1024 * 1024
    assert len(img) <= total, f'image too big: {len(img)}'
    img += b'\0' * (total - len(img))
    with open(dst, 'wb') as f:
        f.write(img)
    print(f'wrote {dst} ({len(img)} bytes), ramdisk {len(info["ramdisk"])} -> {len(gz)}')
    print('sha256:', hashlib.sha256(img).hexdigest())

if __name__ == '__main__':
    repack(sys.argv[1], sys.argv[2])
    # verify
    info = bi.parse_boot(sys.argv[2])
    raw = gzip.decompress(info['ramdisk'])
    es = bi.list_cpio(raw)
    d = {n: c for n, m, s, c in es}
    assert 'init.cc10root.rc' in d
    assert b'import /init.cc10root.rc' in d['init.rc']
    print('verify OK: entries =', len(es))
    print(d['init.rc'][:300].decode())