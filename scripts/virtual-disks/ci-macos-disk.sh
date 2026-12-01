#!/usr/bin/env bash
set -euo pipefail

ACTION="${1:-}"
BASE_DIR="${RUNNER_TEMP:-/tmp}"
IMG_PATH="${KUFUS_TEST_MACOS_IMAGE:-$BASE_DIR/kufus-ci-macos.img}"

case "$ACTION" in
    setup)
        if [[ -f "$IMG_PATH" ]]; then
            rm -f "$IMG_PATH"
        fi
        dd if=/dev/zero of="$IMG_PATH" bs=1048576 count=0 seek=128 2>/dev/null
        ATTACH_OUT="$(hdiutil attach -imagekey diskimage-class=CRawDiskImage -nomount "$IMG_PATH")"
        DISK_DEV="$(printf '%s\n' "$ATTACH_OUT" | awk 'NR==1 {print $1}')"
        if [[ ! "$DISK_DEV" =~ ^/dev/disk[0-9]+$ ]] || [[ "$DISK_DEV" == "/dev/disk0" ]] || [[ "$DISK_DEV" == "/dev/disk1" ]]; then
            echo "Unsafe or unexpected attached disk device: '$DISK_DEV'" >&2
            exit 1
        fi

        diskutil partitionDisk "$DISK_DEV" GPT FAT32 KUFUSCI 64M FAT32 KUFUSHID R
        diskutil unmount "${DISK_DEV}s2" || true
        diskutil info "$DISK_DEV"
        diskutil list "$DISK_DEV"

        echo "Prepared macOS virtual test disk: $DISK_DEV ($IMG_PATH)"
        if [[ -n "${GITHUB_ENV:-}" ]]; then
            {
                echo "KUFUS_TEST_MACOS_DISK=$DISK_DEV"
                echo "KUFUS_TEST_MACOS_IMAGE=$IMG_PATH"
                echo "KUFUS_REQUIRE_MACOS_DISK_TESTS=1"
            } >> "$GITHUB_ENV"
        fi
        ;;
    cleanup)
        if [[ -n "${KUFUS_TEST_MACOS_DISK:-}" ]]; then
            diskutil unmountDisk force "${KUFUS_TEST_MACOS_DISK}" >/dev/null 2>&1 || true
            hdiutil detach "${KUFUS_TEST_MACOS_DISK}" -force >/dev/null 2>&1 ||
                sudo hdiutil detach "${KUFUS_TEST_MACOS_DISK}" -force >/dev/null 2>&1 || true
        fi
        rm -f "$IMG_PATH"
        echo "Detached and removed macOS virtual test disk ($IMG_PATH)."
        ;;
    *)
        echo "Usage: $0 <setup|cleanup>" >&2
        exit 1
        ;;
esac
