package com.local.ktv

import org.junit.Assert.*
import org.junit.Test

class MountInfoParserTest {
    @Test fun discoversAllMountedFilesystemFormats() {
        val formats = listOf("vfat", "ntfs", "exfat", "ntfs3", "fuseblk")
        val mounts = formats.mapIndexed { index, fs ->
            "${index + 10} 1 8:${index + 1} / /storage/disk$index rw shared:1 - $fs /dev/block/disk$index rw"
        }.joinToString("\n")
        assertEquals(formats.indices.map { "/storage/disk$it" }, MountInfoParser.candidates(mounts))
    }

    @Test fun rejectsInternalMountsAndPrefersPublicAlias() {
        val mounts = """
            10 1 8:1 / /mnt/media_rw/USB rw - exfat /dev/block/sda1 rw
            11 1 8:1 / /storage/USB rw - exfat /dev/block/sda1 rw
            12 1 0:2 / /storage/emulated rw - fuse /dev/fuse rw
            13 1 0:3 / /mnt/runtime/default/USB rw - sdcardfs /dev/fuse rw
            14 1 8:4 / /system rw - ext4 /dev/block/system rw
            15 1 0:5 / /mnt/usb_storage/My\040Disk rw - fuse vendor-service rw
        """.trimIndent()
        assertEquals(listOf("/storage/USB", "/mnt/usb_storage/My Disk"), MountInfoParser.candidates(mounts))
    }

    @Test fun discoversSdCardBindMountWithoutBlockDeviceSource() {
        val mounts = """
            10 1 8:1 / /storage/1234-ABCD rw - vfat /mnt/media_rw/1234-ABCD rw
            11 1 8:2 / /storage/1234-ABCD/Android rw - vfat /mnt/media_rw/1234-ABCD rw
            12 1 0:3 / /storage/emulated/0 rw - fuse /dev/fuse rw
        """.trimIndent()
        assertEquals(listOf("/storage/1234-ABCD"), MountInfoParser.candidates(mounts))
    }
}
