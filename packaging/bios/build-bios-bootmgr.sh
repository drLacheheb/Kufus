#!/usr/bin/env bash
set -euo pipefail

# Builds Kufus's self-contained Legacy BIOS (i386-pc) Windows BOOTMGR loader image
# from GNU GRUB 2 (GPLv3). Output layout:
#   - Bytes 0..511   (LBA 0): GRUB2 boot.img (bytes 0..439 installed into MBR)
#   - Bytes 512..end (LBA 1..N): GRUB2 core.img (written into the 1 MiB post-MBR gap)
#
# Usage:
#   ./packaging/bios/build-bios-bootmgr.sh [output_path]

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_PATH="${1:-${SCRIPT_DIR}/bios-bootmgr.img}"

GRUB_MOD_DIR="${GRUB_I386_PC_DIR:-/usr/lib/grub/i386-pc}"
MKIMAGE_BIN="$(command -v grub2-mkimage || command -v grub-mkimage || true)"
if [[ -z "${MKIMAGE_BIN}" ]]; then
    echo "Error: grub2-mkimage or grub-mkimage is required." >&2
    exit 1
fi
if [[ ! -f "${GRUB_MOD_DIR}/boot.img" ]]; then
    echo "Error: GRUB i386-pc modules not found at '${GRUB_MOD_DIR}'." >&2
    exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

cat << 'EOF' > "${TMP_DIR}/grub.cfg"
set pager=0
if [ -z "$root" ]; then
    set root=(hd0,msdos1)
fi
if [ -f /bootmgr ]; then
    ntldr /bootmgr
    boot
elif [ -f /BOOTMGR ]; then
    ntldr /BOOTMGR
    boot
elif [ -f /Bootmgr ]; then
    ntldr /Bootmgr
    boot
elif [ -f (hd0,msdos1)/bootmgr ]; then
    set root=(hd0,msdos1)
    ntldr /bootmgr
    boot
elif [ -f (hd0,msdos1)/BOOTMGR ]; then
    set root=(hd0,msdos1)
    ntldr /BOOTMGR
    boot
elif [ -f /ntldr ]; then
    ntldr /ntldr
    boot
elif [ -f /NTLDR ]; then
    ntldr /NTLDR
    boot
fi
echo "Kufus Legacy BIOS loader: Windows /bootmgr was not found on partition 1."
EOF

# Deterministic tar archive for memdisk (fixed mtime, numeric uid/gid 0)
tar --sort=name --mtime='UTC 2026-01-01' --owner=0 --group=0 --numeric-owner \
    -cf "${TMP_DIR}/memdisk.tar" -C "${TMP_DIR}" grub.cfg

printf 'normal (memdisk)/grub.cfg\n' > "${TMP_DIR}/early.cfg"

"${MKIMAGE_BIN}" \
    -O i386-pc \
    -d "${GRUB_MOD_DIR}" \
    -p '(,msdos1)/' \
    -m "${TMP_DIR}/memdisk.tar" \
    -c "${TMP_DIR}/early.cfg" \
    -o "${TMP_DIR}/core.img" \
    biosdisk part_msdos fat ntfs ntldr normal memdisk tar test echo

python3 - "${GRUB_MOD_DIR}/boot.img" "${TMP_DIR}/core.img" "${OUT_PATH}" << 'PYEOF'
import hashlib, struct, sys

boot_path, core_path, out_path = sys.argv[1], sys.argv[2], sys.argv[3]
boot = open(boot_path, "rb").read()
core = open(core_path, "rb").read()
assert len(boot) == 512, f"Expected 512-byte boot.img, got {len(boot)}"

# Verify boot.img reads LBA 1 with BIOS drive DL (0xFF)
boot_lba = struct.unpack_from("<Q", boot, 0x5C)[0]
boot_drive = boot[0x64]
assert boot_lba == 1, f"Unexpected boot.img kernel LBA: {boot_lba}"
assert boot_drive == 0xFF, f"Unexpected boot.img boot drive byte: {hex(boot_drive)}"

# Pad core.img to 512-byte sector boundary
pad = (-len(core)) % 512
core_padded = core + b"\x00" * pad
total_core_sectors = len(core_padded) // 512
assert total_core_sectors <= 2047, f"core.img ({total_core_sectors} sectors) exceeds 1 MiB post-MBR gap"

# Verify diskboot.img blocklist at core[0x1F4..0x1FF]
blk_start, blk_len, blk_seg = struct.unpack_from("<QHH", core_padded, 0x1F4)
assert blk_start == 2, f"Unexpected diskboot start LBA: {blk_start}"
assert blk_len == total_core_sectors - 1, f"Unexpected diskboot sector count: {blk_len} != {total_core_sectors - 1}"
assert blk_seg == 0x0820, f"Unexpected diskboot load segment: {hex(blk_seg)}"

combined = boot + core_padded
with open(out_path, "wb") as out:
    out.write(combined)

sha = hashlib.sha256(combined).hexdigest()
print(f"Wrote {out_path}: {len(combined)} bytes ({len(combined) // 512} sectors, core={total_core_sectors} sectors)")
print(f"SHA-256: {sha}")
PYEOF
