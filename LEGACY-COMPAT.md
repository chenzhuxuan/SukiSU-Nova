# SukiSU Nova manager for legacy KernelSU v3.0.0 kernels

This repository builds the SukiSU Nova manager UI while keeping compatibility
with a KernelSU v3.0.0 legacy kernel (the kernel reports UAPI version 0 and
has no `GET_FULL_VERSION`, `NEW_GET_ALLOW_LIST`, `HOOK_TYPE`, KPM, SuSFS or
SukiSU extension supercalls).

## What was changed

- `Natives.isFullFeatured()` treats a crowned legacy manager kernel as
  full-featured so the Home / Superuser / Module / Settings pages are all
  available.
- Legacy kernels no longer show the "requires a newer kernel" warning.
- `Natives.getSuperuserCount()` falls back to the old `GET_ALLOW_LIST` ioctl.
- `KsuCli.getKsuDaemonPath()` selects `libksud_legacy.so` when the kernel
  reports UAPI 0, and `libksud.so` otherwise.
- `KsuCli.install()` uses the original `ksud install` arguments for legacy
  kernels and the SukiSU arguments for new kernels.
- `vendor/legacy-ksud/` contains the original KernelSU v3.0.0 `ksud` binaries
  extracted from the supplied `KernelSU_v3.0.0.apk`, plus `libmagiskboot.so`.
- Unknown feature probes now return `unsupported` instead of an empty string,
  so SukiSU-only toggles are shown disabled rather than appearing active.

## Signing and kernel recognition

The APK is signed with the public `manager/dummy.keystore` (certificate
SHA-256 `4359c171f32543394cbc23ef908c4bb94cad7c8087002ba164c8230948c21549`).

A KernelSU/RKSU kernel only crowns a manager whose APK certificate hash is
accepted by `kernel/manager/apk_sign.c` (or `KSU_EXPECTED_HASH` when the
kernel is built). The supplied KernelSU v3.0.0 APK was signed with a different
key (certificate SHA-256
`f415f4ed9435427e1fdf7f1fccd4dbc07b3d6b8751e4dbcec6f19671f427870b`).

Therefore, for this custom manager to be recognised as the manager, one of
the following must be true on the device:

1. The running kernel is an RKSU/rsuntk-lineage kernel that accepts the
   public `dummy.keystore` hash (newer RKSU kernels accept it in
   `kernel/manager/apk_sign.c`).
2. The kernel was built with `CONFIG_KSU_DEBUG`; after installing the APK,
   run as root:
   `ksud debug set-manager me.weishu.kernelsu`
3. The kernel is rebuilt/reflashed with the dummy certificate hash as
   `KSU_EXPECTED_HASH` (and the matching `KSU_EXPECTED_SIZE=0x363`).

If the kernel only accepts the old production key and has no debug mode, a
self-signed manager cannot be crowned. In that case the kernel must be
rebuilt or replaced with a SukiSU/RKSU kernel.

## Feature scope

Working on a legacy KernelSU v3.0.0 kernel:

- Superuser allowlist and app profiles (the trailing `flags` field is ignored
  by the old kernel)
- Module list/install/enable/disable/action/uninstall/WebUI
- `su_compat`, `kernel_umount`, module repository, manager updates
- All SukiSU Nova UI pages, themes, appearance and customisation

SukiSU-only kernel extensions (KPM, SuSFS, SULog, SELinux hide, mount hide,
AVC spoof, ADB root, built-in Zygisk, temporary root, dynamic managers, CPU
and version spoof) require a SukiSU kernel. On a KernelSU v3.0.0 kernel they
are shown as unsupported or are hidden by their feature probes; they are not
faked.

## Install notes

- The package name is kept as `me.weishu.kernelsu` so it matches a kernel
  built with `KSU_MANAGER_PACKAGE=me.weishu.kernelsu`.
- Because the signing key is different from the old APK, Android will refuse
  to update over it. Back up modules/settings, uninstall the old manager,
  then install the new APK. KernelSU data under `/data/adb` is preserved.
- Keep a copy of the old manager APK and know how to restore it in case the
  kernel does not accept the dummy key.
