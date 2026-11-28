# PcDisks: notes for agents

- Never run `m`/`lunch`/soong or boot VMs here: `tools/typecheck.sh`, `python3 -m unittest tools/check_strings.py`
  and `make -C daemon` (README, "How to test"). Keep JVMs at -Xmx1.5g and tools under 2 GB
  (`systemd-run --user --scope -p MemoryMax=2G`); nothing heavy while `systemctl --user is-active lineage-build`.
- The owner stopped automated tests for this project: do not add test files. Host trials of pc-disksd
  (`--socket`, `--root`) are fine, in a scratch folder.
- Logic goes in `core/` (plain Kotlin, no Android; `typecheck.sh` compiles it alone first); `src/` only wires
  Android and draws. The daemon's privileged calls go through `sys_ops`/`sys_env` (`daemon/src/sysops.h`).
- Tables over if/else: the daemon's `HANDLERS`, `FS_RULES`, `FORMATS`, `LABEL_RULES`, `LABEL_WRITERS`, `TYPES`,
  `SIGNATURES`; the app's `Rules.CHECKS`/`DISK_RULES`, `commands` in `DisksViewModel`, `DIALOGS`, `MENUS`,
  `STATE_VIEWS`, `PANE_VIEWS`, the text maps in `ui/Texts.kt` and `Errors.kt`. Names start with an English verb or
  prefix (is/has/on/with/build/read/find...); domain nouns may be Portuguese.
- The running install and Android's own mounts are protected in the daemon (`is_protected`), not only in the UI.
  Never weaken that check. Every destructive dialog names the disk and the partition.
- vold's volumes (`public:MAJ,MIN`) are mounted through `StorageManager`; everything else through pc-disksd under
  `/mnt/pcdisks`. Files (PcFiles) lists that folder from its mountinfo and ejects through `UnmountReceiver`.
- LUKS (`daemon/src/luks.c`) follows the public LUKS1 specification; after any change, check it against host
  cryptsetup on image files in a scratch folder (unlock gives the same master key, cryptsetup opens what Disks wrote).
- Long jobs (images, zeros, benchmark) stop when sending a line fails; the app's Stop closes the connection.
- Protocol changes: update `daemon/src/server.c`, `core/.../DisksClient.kt` and the README table together.
- UI text: pt-BR in `res/values-pt`, English in `res/values`; what happened and what to do, one or two sentences,
  no em dash, no design explanations, no jargon.
- Tool flags (mke2fs, mkfs.exfat, mkfs.ntfs, newfs_msdos, tune2fs) are checked against their sources in
  `external/`; check again before changing them.
- README in English, ending with the Credits section. Commits: no AI attribution lines. Never push.
