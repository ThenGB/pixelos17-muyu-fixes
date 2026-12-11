# Integrasi jendela WPS PC di PixelOS

Port WPS sudah bisa menyinkronkan ukuran satu jendela dengan satu task freeform. Integrasi desktop membutuhkan pemetaan tiap jendela PC Frame ke WindowManager Android, serta kebijakan WMShell untuk memakai title bar WPS pada task yang mendukungnya. [Helper WPS](../../modules/muyu-wps-pc/helper-src/com/muyu/wps/MuyuWpsMwHelper.java#L227) · [Dekorasi freeform AOSP](https://android.googlesource.com/platform/frameworks/base/+/eabca05795af9a75de6657b6898ab185d756df1e/libs/WindowManager/Shell/src/com/android/wm/shell/windowdecor/DesktopModeWindowDecorViewModel.java#1646)

## HyperOS dan PC Frame

- Panduan Android 16 Xiaomi §2.11 menyatakan HyperOS menonaktifkan Desktop Windowing bawaan Google karena sudah menyediakan Workstation dan Infinite Windows. Panduan Workstation mendokumentasikan peluncuran dalam mode jendela, pengaturan ukuran dan posisi, serta `miui.window.CVW_ENABLED` dan `miui.window.CVW_MODE` untuk resize. Xiaomi menyebut WPS dapat membuka empat jendela dokumen bersamaan dalam Workstation pada Pad 7 Pro. Kebijakan header khusus WPS di ROM bawaan masih perlu diperiksa langsung. [Panduan Android 16 Xiaomi](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2035) · [Panduan Workstation](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2034) · [Xiaomi Pad 7 Pro](https://www.mi.com/prod/xiaomi-pad-7-pro?g_utm=Thirdparty.Baidu.ProductUnion.BrandZone-Baidu-PC.Brand-A-851)
- Pada APK terpasang, WPS Launcher `com.xiaomi.wpslauncher` versi 505 melakukan `bindService` ke aksi `com.xiaomi.mslgrdp.multiwindow.service` yang disediakan `MultiWindowService` milik PC Frame `com.xiaomi.mslgrdp` versi 302. `MslSurfaceInfo` membawa ID, posisi, ukuran, serta flag modal, popup, dan maximize. Cabang popup di `MultiWindowManager` mencari activity pemiliknya. `LinuxWindowPopWindow` membuat `PopupWindow` dengan `MslSurfaceView` yang diberi `windowId`, lalu memanggil `showAtLocation()` dan `update()` untuk penempatannya. Bukti APK tersedia di `build/qa/mslgrdp-manifest.txt` baris 91–99 dan `build/qa/wps-dex.txt` sekitar baris 305762, 415814, 416124, dan 518300.
- Launcher memanggil `miui.app.MiuiFreeFormManager.getActivityOptions()` pada alur ke freeform dan mengirim `miui.intent.action_launch_fullscreen_from_freeform` pada alur sebaliknya. Saat opsi Xiaomi gagal didapat, kodenya kembali ke `startActivity()` biasa. Bukti APK tersedia di `build/qa/wps-dex.txt` sekitar baris 558420–558535.

## Keadaan port pada perangkat

ADB pada `muyu` SDK 37 menunjukkan `LinuxVirtualActivity` dan `WPSDialogActivity` di task freeform `t92` pada `Desk #89`. Dialog punya window Android sendiri dalam task tersebut. `dumpsys window displays` melaporkan `captionBar` terlihat, inset atas `104 px`, dan `FORCE_CONSUMING_OPAQUE_CAPTION_BAR`. Nilai `Settings.System.miui_dkt_mode` pada perangkat ini `null`.

```sh
adb -P 5038 shell dumpsys activity activities | rg 'Task.*freeform|ActivityRecord.*(LinuxVirtualActivity|WPSDialogActivity)'
adb -P 5038 shell dumpsys window displays | rg 'captionBar'
adb -P 5038 shell settings get system miui_dkt_mode
```

- Helper Java menyembunyikan `navigation_bar_cover` dan membatasi posisi `iv_content` dialog ke area host. Hanya host utama yang menerbitkan `sys.mslg.mw_size`. JNI mengirim satu RAIL work area dengan origin `(0,0)`. [Helper Java](../../modules/muyu-wps-pc/helper-src/com/muyu/wps/MuyuWpsMwHelper.java#L175) · [Publikasi ukuran](../../modules/muyu-wps-pc/helper-src/com/muyu/wps/MuyuWpsMwHelper.java#L227) · [RAIL work area](../../modules/muyu-wps-pc/jni/wps_zygisk.cpp#L160)
- Monitor X11 memilih jendela utama WPS berdasarkan jenis dan ukuran. Daemon berhenti jika lebih dari satu task WPS yang cocok terlihat. Posisi sebelum maximize disimpan dalam satu berkas. Mekanisme resize saat ini hanya bisa menargetkan satu dokumen sekaligus. [Seleksi jendela X11](../../modules/muyu-wps-pc/files/desktop_window_state.py#L82) · [Seleksi task](../../modules/muyu-wps-pc/daemon/muyu_mslgd.cpp#L328) · [Bounds restore](../../modules/muyu-wps-pc/daemon/muyu_mslgd.cpp#L410)

## Jalur yang sudah ditemukan

- WPS Launcher 505 menyertakan `window_id` pada peluncuran activity dari PC Frame. Peluncuran dokumen mandiri memakai kombinasi `FLAG_ACTIVITY_NEW_TASK` dan `FLAG_ACTIVITY_MULTIPLE_TASK`. Rute modal memakai activity terikat pemilik. Handoff PixelOS memakai identitas dan flag dari launcher. WMShell menentukan penempatan task dokumen baru dan mempertahankan task pemilik saat membuka dialog. [Kebijakan handoff](../../modules/muyu-wps-pc/helper-src/com/muyu/wps/WpsDesktopLaunch.java) · [Uji handoff pada Android](../../modules/muyu-wps-pc/helper-tests/com/muyu/wps/WpsDesktopLaunchTest.java)
- Pustaka PC Frame 302 yang terpasang mengisi slot `ClientWindowMove` pada offset `0x58` dari `RailClientContext` di `rail_VirtualChannelEntryEx`. Pustaka itu mengirim satu ID dan empat koordinat melalui `rail_send_client_window_move_order`. Weston yang terpasang menerima order tersebut melalui `rail_client_WindowMove_callback`, mencari ID dengan `rdp_id_manager_lookup`, lalu menjadwalkan pembaruan jendela. Ini menyediakan jalur standar untuk menguji resize per jendela tanpa mencari XID berdasarkan ukuran. Bukti biner lokal tersedia di `build/qa/pcframe-libfreerdp-client2.so` dan `build/qa/pcframe-weston-rdp.so`. [Implementasi channel FreeRDP](https://raw.githubusercontent.com/FreeRDP/FreeRDP/2.11.7/channels/rail/client/rail_main.c#L803) · [Spesifikasi RAIL local move/resize](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/348a2e91-3ea5-415d-ad67-348d96c3f1bd)
- Pada SystemUI PixelOS build `1796060672`, `DesktopModeWindowDecoration.updateRelayoutParams` menetapkan `mIsCaptionVisible` dan `mIsInsetSource` saat relayout. Jalur ini memungkinkan kebijakan khusus satu task sambil mempertahankan dekorasi yang menangani resize. `CaptionVisibilityHelper.shouldCreateCaption` menentukan pembuatan dekorasi untuk keseluruhan task, sehingga menonaktifkan pembuatan dekorasi perlu mengembalikan fungsi resize secara eksplisit. Implementasi hook harus dimuat melalui Zygisk. Bukti APK lokal tersedia di `build/qa/wps-caption-smali.txt` sekitar baris 3654–3755 dan 5830–5975.

## Rancangan integrasi PixelOS

| Jendela dari PC Frame | Representasi Android yang diusulkan |
| --- | --- |
| Dokumen yang dapat dipindahkan dan ditutup sendiri | Task freeform dan surface tersendiri di desktop aktif. |
| Dialog modal | Window milik dokumen yang membukanya. Fokus kembali ke dokumen setelah dialog ditutup. |
| Menu, tooltip, atau panel sementara | Popup yang ditautkan ke token window pemilik. Posisi dihitung dari geometri jendela dan area layar. |

Model ini mengikuti pembukaan task desktop Android dan mekanisme window yang memiliki pemilik. Perilaku popup dekat tepi task dan layar perlu diuji pada PixelOS. [Android multi-instance](https://developer.android.com/develop/adaptive-apps/guides/support-desktop-windowing#multitasking_and_multi-instance_support) · [Dialog yang menempel ke window](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#TYPE_APPLICATION_ATTACHED_DIALOG) · [PopupWindow](https://developer.android.com/reference/android/widget/PopupWindow)

Gunakan pasangan `(sessionId, windowId)` dari PC Frame untuk menautkan tiap jendela ke task atau token Android, beserta pemilik dan posisi terakhir. Ikat pembuatan, resize, penutupan, aktivasi, dan susunan jendela ke ID tersebut. Saat pengguna drag, resize, maximize, atau restore lewat kontrol WPS, WMShell mengubah bounds task yang sama dan hasilnya dikirim balik ke jendela yang tepat. Abaikan pembaruan yang sudah diterapkan agar perubahan Android dan PC Frame tidak saling memicu berulang. Bersihkan child window ketika pemilik atau sesi ditutup. [RAIL window lifecycle](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/d75d9415-541e-4075-b7d8-61205ff25a39) · [RAIL local move/resize](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-rdperp/348a2e91-3ea5-415d-ad67-348d96c3f1bd)

Untuk satu title bar WPS di freeform biasa, terapkan kebijakan dekorasi di WMShell khusus pada task dokumen WPS yang sudah memasang pengganti header. Kontrol WPS tetap memakai operasi native untuk drag, resize, maximize/restore, minimize, close, dan fokus. Saat integrasi header gagal aktif, tampilkan kontrol sistem agar task tetap bisa dipindahkan atau ditutup. API publik caption transparan masih menampilkan tombol sistem. Mode full immersive AOSP memakai bounds selayar dan menyediakan header sementara. [Caption Android](https://developer.android.com/develop/adaptive-apps/guides/support-desktop-windowing#customizable-header-insets) · [Dekorasi freeform AOSP](https://android.googlesource.com/platform/frameworks/base/+/eabca05795af9a75de6657b6898ab185d756df1e/libs/WindowManager/Shell/src/com/android/wm/shell/windowdecor/DesktopModeWindowDecorViewModel.java#1646) · [Desktop immersive AOSP](https://android.googlesource.com/platform/frameworks/base/+/a4dc88d7199beb4416663c581e070c08ff20ace1/libs/WindowManager/Shell/src/com/android/wm/shell/desktopmode/DesktopImmersiveController.kt)

## Verifikasi untuk implementasi berikutnya

1. Buka dua dokumen WPS dan satu aplikasi Android lain. Pastikan kedua dokumen punya task terpisah dan masing-masing menampilkan satu title bar WPS. Periksa bahwa aplikasi lain tetap punya header sistem.
2. Pindahkan, resize, maximize dalam work area, lalu restore satu dokumen. Periksa ID task, mode freeform, dan desk tetap sama. Dokumen kedua tetap di tempatnya dan bounds awal kembali.
3. Buka modal dan menu dekat tepi jendela. Uji posisi, susunan layer, klik, keyboard, dan pemulihan fokus. Reproduksi overlay saat masuk, lalu cocokkan layer yang terlihat dengan transisi Android atau window WPS.
4. Minimize dan tutup dokumen dengan kontrol WPS. Periksa taskbar, pembersihan popup, serta pemulihan sesi setelah PC Frame terputus.

Inspeksi ini memverifikasi port pada PixelOS dan memeriksa APK Xiaomi yang terpasang. Perilaku header di ROM HyperOS bawaan dan rancangan integrasi di atas belum diuji secara langsung.
