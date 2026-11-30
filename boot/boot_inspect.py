import struct, sys, gzip, io, os

def parse_boot(path):
    with open(path, 'rb') as f:
        data = f.read()
    if data[:8] != b'ANDROID!':
        print('NOT a standard boot image, magic:', data[:8]); return None
    (kernel_size, kernel_addr, ramdisk_size, ramdisk_addr,
     second_size, second_addr, tags_addr, page_size,
     header_size, os_version) = struct.unpack('<10I', data[8:48])
    name = data[48:64].split(b'\0')[0].decode(errors='replace')
    cmdline = data[64:576].split(b'\0')[0].decode(errors='replace')
    print(f'file={path} size={len(data)}')
    print(f'kernel_size={kernel_size} ramdisk_size={ramdisk_size} second_size={second_size} page_size={page_size} header_size={header_size}')
    print(f'name={name!r} cmdline={cmdline!r}')
    off = page_size
    kernel = data[off:off+kernel_size]; off += ((kernel_size+page_size-1)//page_size)*page_size
    ramdisk = data[off:off+ramdisk_size]; off += ((ramdisk_size+page_size-1)//page_size)*page_size
    return dict(data=data, kernel_size=kernel_size, kernel_addr=kernel_addr,
                ramdisk_size=ramdisk_size, ramdisk_addr=ramdisk_addr,
                second_size=second_size, second_addr=second_addr,
                tags_addr=tags_addr, page_size=page_size, header_size=header_size,
                os_version=os_version, name=name, cmdline=cmdline,
                kernel=kernel, ramdisk=ramdisk, ramdisk_off=page_size + ((kernel_size+page_size-1)//page_size)*page_size)

def list_cpio(buf):
    # newc format
    entries = []
    pos = 0
    while pos + 110 <= len(buf):
        if buf[pos:pos+6] != b'070701':
            break
        hdr = buf[pos:pos+110]
        fields = [int(hdr[i:i+8], 16) for i in range(6, 110, 8)]
        (ino, mode, uid, gid, nlink, mtime, filesize, devmajor, devminor,
         rdevmajor, rdevminor, namesize, check) = fields
        name = buf[pos+110:pos+110+namesize-1].decode(errors='replace')
        start = (pos + 110 + namesize + 3) & ~3
        content = buf[start:start+filesize]
        entries.append((name, mode, filesize, content))
        pos = (start + filesize + 3) & ~3
        if name == 'TRAILER!!!':
            break
    return entries

if __name__ == '__main__':
    path = sys.argv[1]
    info = parse_boot(path)
    if not info: sys.exit(1)
    rd = info['ramdisk']
    try:
        raw = gzip.decompress(rd)
        print(f'ramdisk gzip OK, uncompressed={len(raw)}')
    except Exception as e:
        print('ramdisk not gzip:', e); raw = rd
    entries = list_cpio(raw)
    print(f'cpio entries: {len(entries)}')
    for name, mode, size, _ in entries:
        print(f'{oct(mode)} {size:>9} {name}')