# Push FCM EmAil — rancangan

Masalah: TECNO/Transsion membunuh foreground service latar walau
baterai bebas + terkunci di recent (studi dontkillmy-app,
urbandroid-team). Polling lokal jadi telat/mati; OTP baru muncul
pas app dibuka. Yang nembus Doze + pembunuh OEM cuma FCM
high-priority data message (jalur WhatsApp/Telegram).

## Rancangan paling ringan

- Server TIDAK pegang token Gmail, TIDAK baca email, OTP tidak
  lewat server. Server cuma kirim data message kosong
  `{wake:"1"}` ke token FCM HP.
- App kebangun (`FcmWakeService` -> `PushWake.wakeNow`), lalu poll
  Gmail API/IMAP sendiri pakai token yang tetap di HP.
- Pemicu: Gmail API `users.watch` -> Pub/Sub -> Cloudflare Worker
  relay yang sudah ada -> FCM HTTP v1. Watch diperpanjang tiap
  <7 hari. Alternatif kasar tanpa watch: Worker ping berkala
  (boros kuota FCM, tidak disarankan).

Sudah terpasang di v0.1.38: dependensi firebase-messaging,
`FcmWakeService`, simpan token FCM, status jujur di Pengaturan.
Tanpa `google-services.json` Firebase tidak terinisialisasi dan
app jalan polling lokal seperti sebelumnya (tidak crash).

## Yang dibutuhkan dari Bos (sekali)

1. Firebase Console (akun ferrdoid) -> buat project, tambah app
   Android package `com.emai.id`, unduh `google-services.json`,
   kirim ke NFD buat dipasang di `app/` + plugin google-services.
2. Service account Firebase (Project settings -> Service
   accounts -> generate key) buat Worker kirim FCM HTTP v1.
   Simpan sebagai secret Worker, jangan commit.
3. Pub/Sub topic + izin publish buat
   `gmail-api-push@system.gserviceaccount.com`, lalu Worker
   terima push Pub/Sub dan teruskan wake ke token FCM HP.
4. Token FCM HP didaftarkan ke Worker (app tampilkan/kirim
   sesudah Firebase aktif).

Sesudah 1-4: email masuk -> Gmail watch -> Pub/Sub -> Worker ->
FCM wake -> EmAil poll -> bubble OTP, tanpa app dibuka.

## Status 2026-12-16 malam
- google-services.json terpasang v0.1.39, Firebase aktif.
- Worker `emai-push` live: https://emai-push.vinoxda-24.workers.dev
  secret FCM_SA + REGISTER_KEY, KV EMAI_PUSH simpan token HP,
  cron tiap menit kirim wake FCM HIGH collapse_key, endpoint
  POST /register (app v0.1.40), POST /pubsub?key=... siap buat
  Pub/Sub Gmail watch, POST /wake manual.
- Belum: Pub/Sub topic di project email-87ad3 + IAM publish
  gmail-api-push@system.gserviceaccount.com + subscription push
  ke /pubsub + app panggil users.watch per akun. Butuh login
  Google Cloud ferrdoid (browser). Cron semenit jadi pemicu
  sementara: OTP maks telat ~60 detik + poll.
