# PcDisks ("Disks")

Disks and partitions for LineageOS for PCs (`lineage_pc_x86_64`): every disk with its partitions, mount and
unmount so the files show in Files, format, change labels, create and delete partitions, new partition tables,
and disk health (SMART and NVMe). Kotlin + Jetpack Compose + Material 3 (wallpaper colors), package
`org.lineageos.pcdisks`, a privileged platform-signed app in `system_ext` running as `android.uid.system`.
The privileged work is done by its own root service, `pc-disksd`.

| Part | Where | What |
|---|---|---|
| `PcDisks` | `src/`, `res/`, `etc/` | the Compose app (`android_app`, `platform_apis`, `certificate: "platform"`, `privileged`) |
| `PcDisksCore` | `core/` | the app's logic in plain Kotlin (no Android): protocol client, model, rules, partition map, shortcuts |
| `pc-disksd` | `daemon/` | the root service (C), its init `.rc` and SELinux policy |

GNOME Disks was the reference for behavior and layout. No code, icons or other assets were taken from it; the
launcher icon is our own vector and the UI icons come from the Material icons library in the tree.

## What it does

- **Sidebar**: every disk (NVMe, SATA, USB, memory card, virtual), with its model, size and bus, a dot with its
  health and a lock on the disk that holds the running system. Right click: refresh, health, new table.
- **Partition map**: one bar per disk, each partition as wide as its share (small ones still clickable), colored
  by family (Linux, Windows, other), free gaps striped. Click selects, double click opens (or creates a partition
  in free space), right click opens the menu.
- **Details** of the selected partition: label, file system, size, used and free, mount point, type (GPT type or
  MBR id, by name), GPT name, UUID, device, start. Actions: Open in Files, Mount or Unmount, Change label, Format,
  Delete. Free space: Create partition. A disk without a table: New partition table.
- **Health**: overall status (healthy, needs attention, failing, unknown) with one line of advice, tiles for
  temperature, hours on, life used, spare, reallocated, pending and unreadable sectors, cable errors, media and
  logged errors, unsafe shutdowns, power cycles, data read and written, the model, serial and firmware, and the
  SMART attribute table (failing rows in red).
- **Confirmations**: Format, Delete and New partition table open a dialog that names the partition (label, device,
  size) and the disk (model, device) and says what will be erased, with extra lines for an EFI partition, the
  system's disk and a mounted partition; the confirm button is red.
- **Progress** of a running change in a bar over the pane (writing the table, clearing old data, creating the
  file system, finishing); every other change waits. Errors are short texts by error code.
- **Refresh**: on F5, on USB attach and detach, on vold volume changes, and every 10 s while the window is in
  front.

### The running system is protected

pc-disksd reads all of `/proc/self/mountinfo` and finds the partition the system starts from the way
pc-installd does (`find_install_partition`): the device of `/`; when `/` is an overlay (patches, add-ons), the
device of `/data`, which lives in the same install folder; through a loop device to its backing partition
(`LOOP_GET_STATUS64`). That partition, and every partition mounted at one of Android's own mount points (`/`,
`/data`, `/metadata`, `/system*`, `/vendor`, `/product`, `/odm`, `/apex`, `/mnt/vendor`...), is never
formatted, relabeled, deleted or unmounted: the daemon answers `protected` whatever the app asks, and the app
greys those actions out with a lock. A new table is refused on the disk that holds the system; new partitions
in its free space are allowed.

### Mounts and Files

- Partitions **vold** manages (USB sticks and drives, memory cards: vold's `public:MAJ,MIN` volumes) are mounted
  and unmounted through `StorageManager` (`VolumeInfo`), so vold stays consistent and Files lists them as
  usual. Before a change on such a partition Disks unmounts it through vold, and mounts it again after a format
  or a label change.
- Every other partition (internal SATA and NVMe disks) is mounted by pc-disksd at `/mnt/pcdisks/<label>` (the
  partition's name when it has no label; ` 2`, ` 3` when taken), `nosuid,nodev,noatime`, read-only on read-only
  disks. ext4, F2FS, Btrfs, NTFS (ntfs3), exFAT and FAT are mounted.
  - FAT, exFAT and NTFS have no owners: the files belong to Files' uid of the caller's user (`uid=,gid=` from
    `/data/system/packages.list`, `umask=0007`).
  - ext4, F2FS and Btrfs keep their owners. pc-disksd mounts them on a staging folder and moves an **id-mapped**
    copy (`open_tree`, `mount_setattr(MOUNT_ATTR_IDMAP)`, `move_mount`) to the final folder: the disk's owner
    (the owner of its root folder, else uid 1000, the first user of a Linux system) shows as Files' uid. Without
    kernel support it falls back to a plain mount. ext4 formatted by Disks gets its root folder owned by 1000.
  - pc-disksd tries the SELinux `context=u:object_r:pc_disks_media_file:s0` option first and mounts without it
    when the kernel or the policy refuses.
- **Files** (PcFiles) reads its own `/proc/self/mountinfo`: mounts under `/mnt/pcdisks/` reach the app's mount
  namespace by propagation and show as volumes in its sidebar (a thread polls the file for mount changes).
  Their eject button sends `org.lineageos.pcdisks.action.UNMOUNT` (extra `path`) to Disks' `UnmountReceiver`,
  which only senders holding `MOUNT_UNMOUNT_FILESYSTEMS` can reach; pc-disksd then unmounts only its own mount
  points. "Open in Files" starts Files with `org.lineageos.pcfiles.extra.PATH`.

### Formatting and labels

pc-disksd uses the tools the system already ships (`/system/bin`), with the flags checked in their sources:

| File system | Tool | Arguments |
|---|---|---|
| ext4 | `mke2fs` (e2fsprogs) | `-F -q -t ext4 -E root_owner=1000:1000 [-L label]` |
| exFAT | `mkfs.exfat` (exfatprogs) | `[-L label]` |
| NTFS | `mkfs.ntfs` (ntfs-3g's mkntfs) | `-Q -F [-L label]` (quick format) |
| FAT32 | `newfs_msdos` | `-F 32 -A -O android [-L LABEL]` (FAT16 below 64 MiB) |

Before formatting it opens the partition with `O_EXCL` (nothing may hold it), zeroes its first and last MiB so no
old signature is seen, and after it sets the partition's table type to match: Linux data (GPT `0FC63DAF-...`,
MBR `0x83`) or Microsoft basic data (GPT `EBD0A0A2-...`, MBR `0x07`, FAT32 `0x0c`); an ESP formatted as FAT stays
an ESP.

Labels need the partition unmounted (the app unmounts and mounts it again): ext4 with `tune2fs -L`; Btrfs and
F2FS on a private mount with `FS_IOC_SETFSLABEL`; exFAT with `FS_IOC_SETFSLABEL`, else by writing the volume
label entry (0x83) in the root directory; FAT by writing the boot sector (and its FAT32 backup) and the root
directory's volume label entry; NTFS on a private ntfs3 mount through `/proc/fs/ntfs3/<dev>/label`. Limits:
ext4 16 bytes, FAT 11 ASCII characters without `"*+,./:;<=>?[\]|`, exFAT 11 characters, NTFS 128, Btrfs 255
bytes, F2FS 255 characters (the app checks the same in `core/Rules.kt`).

The listing reads labels itself: superblock fields, the exFAT label entry, NTFS's `$VOLUME_NAME` attribute of
MFT record 3.

### Partition tables

pc-disksd reads and writes GPT and MBR itself (`daemon/src/parttable.c`): both GPT copies with their CRC32s, a
protective MBR for a new GPT, primary MBR entries with LBA-only CHS. New partitions start and end on whole MiB,
in a gap of at least 4 MiB. After a change the kernel learns about just that partition with `BLKPG` add or
delete, which works while other partitions of the disk are mounted; when that is refused and nothing of the disk
is in use, `BLKRRPART`. If the kernel cannot learn of a new partition, the table is put back as it was
(`kernel_busy`). Creating a partition waits for its `/dev/block` node, then formats it. A new table opens the
disk with `O_EXCL`, zeroes its first and last MiB and writes the table.

### Health

- SATA (and USB bridges that pass ATA commands) through `SG_IO` with ATA PASS-THROUGH (16): IDENTIFY DEVICE
  (model, serial, firmware, SMART support), SMART READ DATA and READ THRESHOLDS, SMART RETURN STATUS (from the ATA
  status sense descriptor). Temperature from attribute 194 or 190, hours from 9, reallocated 5, pending 197,
  unreadable 198, cable errors 199, life used from the normalized value of 231, 233, 177, 202 or 169. Failing:
  RETURN STATUS says so or an attribute is at or below its threshold; needs attention: bad sectors or 90% of the
  life used.
- NVMe through `NVME_IOCTL_ADMIN_CMD`: the SMART / health log page (0x02) and IDENTIFY CONTROLLER. Failing:
  critical warning bits for spare, reliability, read only or backup memory, or spare below its threshold; needs
  attention: temperature warning, 90% used or media errors.
- Other disks (memory cards, virtual disks) and bridges that refuse: "Health not available".

## Protocol (version 1)

Unix stream socket `/dev/socket/pc_disksd` (`socket pc_disksd stream 0666 root system`); only uid 0 and the
system uid of any user (`uid % 100000 == 1000`) are served (`SO_PEERCRED`), each connection in its own process so
a long format never holds up a listing. The app starts the service with `ctl.start pc_disksd` and opens one
connection per task. A change on a disk takes an exclusive `flock` on it (`busy` while another runs).

Every line is `WORD key=value key=value...\n`. Values are percent-encoded UTF-8: every byte outside
`[A-Za-z0-9._/:+,-]` is written as `%XX`. A request gets zero or more data lines, then `OK` (some with fields) or
`ERR code=<error> [detail=<last output of the tool>]`.

| Request | Data lines | Meaning |
|---|---|---|
| `HELLO` | none: `OK version=1` | |
| `LIST` | `DISK name= model= vendor= serial= transport=nvme/sata/usb/mmc/virtio/scsi/other size= lbs= rotational= removable= read_only= table=gpt/mbr/none install=`, then `PART name= disk= number= dev=MAJ:MIN start= size= fs= label= uuid= type= part_name= mount= mounts= ours= vold= system= install= logical= extended= esp= [used= avail=]`, then `FREE disk= start= size=` | sizes and offsets in bytes; `number=0` is a disk formatted as a whole; `mount` is ours first, then vold's, then any |
| `MOUNT part= [read_only=1]` | none: `OK path=` | mounts under `/mnt/pcdisks` (already ours: its path) |
| `UNMOUNT part=` or `UNMOUNT path=` | | only our own mounts (`not_ours` otherwise) |
| `FORMAT part= fs=ext4/exfat/ntfs/vfat label=` | `STEP step=wipe/format/type` | |
| `LABEL part= label=` | | the partition must be unmounted |
| `NEW_TABLE disk= type=gpt/mbr` | | erases the disk; nothing of it may be in use |
| `CREATE disk= start= size= fs= label=` | `STEP step=table/wipe/format/type`, then `OK part=` | in a free gap, then formatted |
| `DELETE part=` | | primary and GPT partitions |
| `HEALTH disk=` | `HEALTH kind=ata/nvme status=good/warning/failing/unknown model= serial= firmware= [temperature= power_on_hours= life_used= reallocated= pending= uncorrectable= crc_errors= media_errors= error_entries= unsafe_shutdowns= power_cycles= available_spare= spare_threshold= critical_warning= bytes_read= bytes_written=]`, then `ATTR id= value= worst= threshold= raw= prefail=` | fields the disk does not report are left out |

### Errors

`bad_request`, `not_found`, `protected`, `mounted`, `busy`, `unsupported_fs`, `mount_failed`, `unmount_failed`,
`not_ours`, `not_mounted`, `format_failed`, `label_failed`, `label_too_long`, `label_invalid`, `table_failed`,
`no_table`, `no_space`, `kernel_busy`, `node_missing`, `read_only_entry`, `io_error`, `not_available`. The app
adds `unreachable`. Each has a one or two sentence text in `res/values*/strings.xml` (`src/.../Errors.kt`).

## Keyboard

| Keys | Action |
|---|---|
| F5, Ctrl+R | Refresh (and read the health again) |
| Enter, Ctrl+O | Open in Files (create a partition on free space) |
| Ctrl+M / Ctrl+E | Mount / Unmount |
| F2 | Change label |
| Ctrl+Shift+F | Format |
| Delete | Delete partition |
| Ctrl+N | Create partition |
| Ctrl+Shift+T | New partition table |
| Left / Right | Previous / next partition |
| Up / Down | Previous / next disk |
| Ctrl+1 / Ctrl+2 | Partitions / Health |
| F1, Ctrl+/ | Keyboard shortcuts |

## Code

- `core/`: `LineCodec` (the wire format), `DisksClient` (requests and replies), `Model` (disks, partitions, free
  space, health), `Rules` (what each action needs, label limits, confirmation warnings), `PartitionMap` (segments,
  bar widths, sizes, type names), `Shortcuts`.
- `src/`: `DaemonConnection` (LocalSocket, `ctl.start`), `VoldVolumes` (vold's volumes by device number),
  `DisksViewModel` (state, commands table, the job runner), `UnmountReceiver`, `FilesBridge`, `ui/` (sidebar,
  partition pane, health pane, dialogs and menus by class, theme).
- `daemon/src/`: `server.c` (handler table), `disks.c` (listing), `mounts.c` (mountinfo, the install),
  `mounting.c`, `formatting.c` (tools and label writers by file system), `fslabels.c` (exFAT, NTFS, FAT label
  readers and writers), `fsprobe.c` (signatures), `parttable.c` (GPT and MBR), `editing.c` (table changes),
  `health.c` (SMART, NVMe), `sysops.h` and `sysops_linux.c` (every privileged call, so host trials can point the
  paths at a temporary tree).

## How to test

The project has no automated tests (on purpose). Before a build:

```sh
tools/typecheck.sh                        # core alone (no Android), then core + UI against framework.jar
python3 -m unittest tools/check_strings.py  # both languages, placeholders, no em dash, every id exists
make -C daemon                            # host build of pc-disksd with -Wall -Wextra -Werror
```

A host trial of the daemon against a fake machine: make a tree with `sys/class/block/<disk>` (symlinks into a
`sys/devices/...` folder with `size`, `dev`, `queue/logical_block_size` and one folder per partition with
`partition`, `start`, `size`, `dev`), `sys/dev/block/MAJ:MIN` symlinks, image files under `dev/block/`, a
`mountinfo` and a `packages.list`, then:

```sh
daemon/build/pc-disksd --socket $XDG_RUNTIME_DIR/pcd.sock --root /path/to/tree &
```

and send lines (`LIST`, `LABEL part=sda1 label=Data`, `NEW_TABLE disk=sdb type=gpt`...) to the socket. Kernel
calls fail on a host (mounts, BLKPG, SG_IO), so those requests answer with their error code; labels, tables and
probes work on the image files.

On the device: open Disks from the launcher; plug a USB stick; check the system disk's lock; mount an internal
partition and open it in Files; format a USB stick as exFAT and FAT32; create, label and delete a partition on
a spare disk; read the Health pane of a SATA and an NVMe disk.

## Build integration

- `device.mk`: `PRODUCT_PACKAGES += PcDisks` (it requires `pc-disksd` and `privapp-permissions-pcdisks.xml`).
- `BoardConfig.mk`: `SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += packages/apps/PcDisks/daemon/sepolicy/private`.
- `local_manifest.xml`: `<project path="packages/apps/PcDisks" name="android_packages_apps_PcDisks" remote="pc" revision="lineage-24.0" />`.
- `daemon/pc-disksd.rc` (installed by `init_rc`) makes `/mnt/pcdisks` on `post-fs` and declares the service,
  `disabled`, started by the app.

## SELinux

`daemon/sepolicy/private`: the `pc_disksd` domain (permissive, like the rest of the device for now), its exec
and socket types, `pc_disks_mnt_file` for `/mnt/pcdisks` and `pc_disks_media_file` for the `context=` mounts;
`system_app` may start the service and connect. `pc_disksd.te` lists what an enforcing build still needs.

## Limits

- MBR: only primary partitions are created and deleted. Logical partitions inside an extended one are listed,
  mounted, formatted and relabeled, but their entries (the EBR chain) are not changed.
- LUKS, BitLocker, LVM and RAID are recognized and shown, not opened.
- Partitions are not resized or moved.
- Health needs ATA pass-through: USB bridges that do not pass ATA commands, memory cards and virtual disks show
  "Health not available".

## License

Apache License 2.0, see [LICENSE](LICENSE). Copyright 2026 Mateus Seiboth. Third-party code keeps its own
license (see Credits).

## Credits

This app is part of LineageOS for PCs and builds on:

- [LineageOS](https://lineageos.org) ([GitHub](https://github.com/LineageOS)): the platform and build tree.
- [The Android Open Source Project](https://source.android.com): the framework (StorageManager, vold), init, the
  Kotlin compiler and the Jetpack Compose and AndroidX prebuilts it is built with.
- The formatting tools the platform ships and Disks runs: [e2fsprogs](https://e2fsprogs.sourceforge.net)
  (`mke2fs`, `tune2fs`), [exfatprogs](https://github.com/exfatprogs/exfatprogs) (`mkfs.exfat`),
  [NTFS-3G](https://github.com/tuxera/ntfs-3g) (`mkfs.ntfs`) and `newfs_msdos` (from FreeBSD, in AOSP).
- [GNOME Disks](https://apps.gnome.org/DiskUtility/): the behavior and layout reference; no code or assets were
  taken from it.
- The UEFI specification (GPT), the ATA/ATAPI command set and SAT (SMART), the NVM Express specification (health
  log) and Microsoft's exFAT and FAT specifications: the on-disk formats pc-disksd reads and writes.

Thanks to everyone behind these projects. Files taken from them keep their original licenses and copyright notices.
