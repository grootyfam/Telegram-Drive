# Rio Drive

Fork pribadi Rio Maulana dari [Telegram Drive](https://github.com/caamer20/Telegram-Drive)
karya Cameron Amer (GPL-3.0), dibuat 16 Desember 2026. Atribusi dan lisensi
upstream dipertahankan; nama, identifier, dan lapisan Android adalah milik
fork ini. Proyek ini tidak berafiliasi dengan Telegram FZ-LLC maupun
Cameron Amer.

Working name: **Rio Drive** · Identifier/package: `com.grootyfam.riodrive`

## Kenapa fork ini ada

Upstream tidak menerbitkan source Android-nya (hanya APK jadi), jadi fork
biasa tidak bisa di-build menjadi APK. Fork ini merekonstruksi lapisan
Android yang hilang dari call site Rust-nya, supaya seluruh aplikasi yang
berjalan di HP Rio bisa diaudit dan di-build sendiri.

## Yang diubah dari upstream (fase 1, MVP Android)

1. **Rebrand** — `productName`/judul window `Rio Drive`, identifier
   `com.grootyfam.riodrive`, referensi class Android dan nama layanan
   keyring diganti. Blok plugin updater upstream dihapus dari
   `tauri.conf.json` dan `createUpdaterArtifacts: false`.
2. **Sponsor/supporter/crash/updater dimatikan** dari jalur pengguna,
   seminimal mungkin tanpa menghapus modul:
   - `shouldShowSponsorContent`/`shouldOfferNewSupporterPurchase` selalu
     `false` (banner iklan, AdGateway, dan prompt supporter tidak pernah
     tampil); route iklan desktop juga dipaksa suppressed di Rust.
   - `SupporterProvider` mulai dari status `unavailable` dan renewal
     tidak pernah berjalan, jadi tidak ada panggilan backend supporter/
     PayPal. Tab License dihapus dari menu Settings desktop dan kartu
     supporter dihapus dari dashboard mobile.
   - `autoUpdate: false` dan cek update menjadi no-op;
     `crashReportingConsentSeen: true` dengan crash reporting tetap mati.
   - Backend sponsor/supporter/crash/updater masih ada tapi dormant;
     penghapusan total menyusul setelah MVP terbukti build.
3. **`app/src-tauri/src/jni_cache.rs` ditulis ulang** — cache global-ref
   ClassLoader + MainActivity class yang upstream simpan privat.
4. **Lapisan Android kita di `android-src/`** — `MainActivity.kt` dan
   `UploadForegroundService.kt` (package `com.grootyfam.riodrive`)
   mengimplementasikan 21 static method MainActivity + 3 method service
   yang dipanggil Rust. Yang esensial nyata: penyimpanan secret
   AndroidKeyStore AES-GCM, status jaringan/lingkungan transfer,
   simpan ke Downloads via MediaStore, buka file eksternal via
   FileProvider, cache file share/URI, autentikasi perangkat
   (confirm-credential), privacy screen (FLAG_SECURE), diagnostik.
   `android-src/patch_android.py` memasangnya ke project hasil
   `tauri android init` dan mem-patch AndroidManifest (permission,
   share intent, foreground service dataSync, FileProvider) secara
   idempoten.
5. **CI Android** — `.github/workflows/android-rio.yml` membangun APK
   debug arm64 (Java 17, Android SDK/NDK, Rust 1.93.1 target
   `aarch64-linux-android`, Node 22) dan mengunggahnya sebagai artifact.
6. **`.gitignore`** — `android-src/` dan `jni_cache.rs` tidak lagi
   diabaikan; project generated `gen/android` dan material signing
   tetap diabaikan.
7. **Ikon Rio Drive** (dipilih Rio 17 Desember 2026) — Blue kucing
   hitam berekspresi dingin mengintip dari folder biru gelap berlogo
   pesawat kertas, di dalam bentuk awan logo biru ber-outline putih
   di latar navy. Disimpan sebagai base64 teks
   (`android-src/icon.png.b64`, `icon_foreground.png.b64` untuk
   adaptive icon) karena push snapshot connector GitHub tidak bisa
   membawa binary PNG; `patch_android.py` men-decode dan menimpa
   `mipmap-*/ic_launcher*.png` hasil `tauri android init`.
8. **Crash startup tidak lagi diam** — kegagalan setup Rust dan panic
   Rust dicatat ke `crash-terakhir.txt` di storage privat aplikasi dan
   ditampilkan sebagai dialog pada peluncuran berikutnya (selain crash
   handler Java di `MainActivity.kt`), supaya penyebabnya bisa
   di-screenshot. Inisialisasi JNI di thread WebView dilindungi
   `catch_unwind` dan exception Java yang tertinggal selalu dibersihkan.
9. **Smoke test emulator** — `android-src/smoke-test.sh` memasang APK
   ke emulator/device yang sudah boot, menjalankan aplikasi, menunggu,
   dan gagal (exit non-zero) sambil mencetak logcat bila proses mati.
   Dipakai di CI lewat `reactivecircus/android-emulator-runner`.

## Cara build

Lokal (butuh Java 17, Android SDK + NDK, Rust, Node 22):

```bash
cd app
npm ci
npm run tauri -- android init
cd ..
python3 android-src/patch_android.py
cd app
npm run tauri -- android build --debug --apk --target aarch64
```

Atau lewat GitHub Actions: workflow **Rio Drive Android (debug APK)**
(`workflow_dispatch`, atau push ke branch `versi-rio/**`), lalu unduh
artifact `rio-drive-debug-arm64-apk`.

APK debug ditandatangani kunci debug, hanya untuk pengujian di perangkat
Rio sendiri. APK ini tidak bisa menimpa APK resmi upstream (package dan
signing berbeda) — keduanya bisa terpasang berdampingan.

## Batasan MVP yang diketahui

- `api_hash` masih dikembalikan ke frontend oleh `cmd_load_api_hash`
  (warisan upstream); target berikutnya: hanya hidup di Rust/native.
- File sesi Telegram (`telegram.session`) belum terenkripsi aplikasi;
  perlindungan saat ini sandbox Android + izin file.
- Method Android yang masih stub/default aman: `getPlaybackHistory`
  selalu `[]`, `openMediaStream` melempar stream ke player eksternal
  (belum ada player native/PiP/media session), penegakan biometric-lock
  timeout dan kebijakan `configureTransferRecovery` belum diterapkan di
  lapisan Kotlin (enforcement transfer ada di Rust).
- Ikon desktop (`app/src-tauri/icons/`) masih ikon upstream; ikon
  launcher Android sudah ikon Rio Drive sejak 17 Desember 2026.

## Lisensi / GPL

Kode upstream berlisensi GPL-3.0 dan fork ini juga GPL-3.0. Memakai dan
memodifikasi untuk diri sendiri tidak mewajibkan publikasi source. Tetapi
jika APK/binary modifikasi **dibagikan ke orang lain**, wajib menyediakan
Corresponding Source lengkap — termasuk lapisan Android di `android-src/`
dan script patch-nya — mempertahankan atribusi/lisensi upstream, dan
menandai modifikasi dengan jelas. Karena itu lapisan Android fork ini
sengaja masuk repo, berbeda dari kebijakan upstream yang hanya
menerbitkan binary Android.
