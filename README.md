# Hidupku (Android)

Aplikasi pengatur hidup pribadi (keuangan, jadwal, dan tugas) yang berjalan **sepenuhnya offline** di HP Android.
Aplikasi ini tidak punya izin internet, jadi data keuangan tidak bisa keluar dari HP.

## Fitur

- **Agenda & tugas**: jadwal harian/berulang, to-do dengan prioritas, tenggat, sub-tugas dan pengulangan, pengingat tepat waktu (tombol Selesai / Tunda), deteksi jadwal bentrok, waktu luang, dan perkiraan biaya acara yang ikut memengaruhi jatah belanja.
- **Tambah cepat bahasa alami**: tombol + menerima kalimat seperti "rapat KP besok jam 9", "kumpulkan laporan jumat", "gym tiap senin jam 6 pagi", atau "kopi 25rb". Jenisnya (acara/tugas/transaksi) dikenali otomatis.
- **Google Calendar (hanya-baca, offline)**: acara di kalender HP ikut tampil di Agenda, ringkasan harian, dan widget.
- **Ringkasan pagi "Hari ini" dan malam "Besok kamu"**: jadwal, tugas, tagihan, dan jatah belanja dalam satu notifikasi.
- **Aman belanja**: jatah hari ini, surplus/defisit minggu ini dan bulan ini. Tampil di aplikasi, di widget layar utama, dan di notifikasi pagi.
- **Catat otomatis dari notifikasi** m-banking, e-wallet, dan SMS bank. Hasilnya masuk ke kotak konfirmasi, atau langsung tersimpan bila diatur begitu.
- **Scan struk** dengan OCR offline (Google ML Kit, modelnya ikut di dalam APK).
- **Fitur pintar** (machine learning di HP):
  - tebak kategori otomatis (Naive Bayes yang belajar dari catatan Anda)
  - catat cepat dengan kalimat
  - prakiraan pengeluaran akhir bulan
  - deteksi transaksi tak biasa dan langganan berulang
  - proyeksi saldo 30 hari dan prediksi kapan target tercapai
- **Berjalan di latar belakang, hemat baterai**: tanpa layanan yang jalan terus. Saat ada notifikasi transaksi, aplikasi mencatat otomatis atau mengirim notifikasi Simpan/Abaikan, lalu memberi peringatan bila jatah harian atau anggaran terlewati.
- **Pengingat tepat waktu** (alarm sistem, dijadwalkan ulang setelah HP restart): pagi (jatah + tagihan jatuh tempo) dan malam (ringkasan + transaksi yang menunggu konfirmasi).
- **Tema** Ikuti HP / Terang / Gelap, tampilan penuh layar (edge-to-edge), geser ke bawah untuk menutup, urungkan hapus, getaran halus, nominal cepat, dan daftar transaksi yang sering dicatat.
- **Anggaran, target** (memperhitungkan kenaikan harga), **utang/piutang, tagihan rutin, investasi**, kuis profil risiko.
- **Kalkulator zakat**, **tantangan hemat** (streak, 52 minggu), **patungan/split bill**.
- **Kalender pengeluaran** dan **laporan bulanan PDF**.
- **Kunci** sidik jari / PIN HP, sembunyikan angka, cadangan JSON, dan ekspor CSV.

## Cara membuat APK lewat GitHub (gratis)

1. Buat repository baru di GitHub dan pilih **Private**. Repo wajib privat karena berisi kunci tanda tangan aplikasi.
2. Unggah seluruh isi folder ini ke repo tersebut, termasuk folder `.github`.
3. Buka tab **Actions**. Workflow **Build APK** berjalan otomatis, kira-kira 5–8 menit.
4. Setelah selesai, buka **Releases**, lalu unduh `Hidupku-v1.0.X.apk` dari HP.
5. Pasang APK-nya. Android akan meminta izin "Instal aplikasi tidak dikenal" untuk browser atau file manager; izinkan sekali.

Setiap kali kode diubah dan diunggah lagi, APK baru akan muncul di Releases. Pasang di atas aplikasi lama; data tetap aman karena kunci tanda tangannya sama.

## Setelah dipasang

- **Pengaturan → Izinkan akses notifikasi** untuk mengaktifkan catat otomatis.
- Ikuti daftar **Siapkan aplikasi** di Beranda: izinkan notifikasi dan **tanpa pembatasan baterai**.
- Khusus Samsung: Setelan → Baterai → Batas penggunaan latar belakang → **Aplikasi yang tidak pernah tidur** → tambahkan Hidupku.
- **Widget**: tekan lama layar utama → Widget → Hidupku.
- **Pindah dari versi web**: di versi web, buka Data → Unduh cadangan (JSON). Lalu di aplikasi, buka Pengaturan → Pulihkan dari cadangan.
- Buat cadangan rutin, karena data ikut terhapus bila aplikasi di-uninstall.

## Struktur

- `app/src/main/assets/index.html` — tampilan dan seluruh logika (termasuk ML).
- `app/src/main/java/.../MainActivity.kt` — WebView, jembatan ke fitur HP, OCR, kunci, cetak PDF.
- `NotifListener.kt` — membaca notifikasi transaksi.
- `Reminders.kt` — pengingat harian (WorkManager).
- `SafeWidget.kt` — widget layar utama.
- `Core.kt` — penyimpanan, rumus aman belanja (sama dengan versi JS), dan penyaring notifikasi.
