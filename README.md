# Git Agent

Plugin Git untuk CodeAssist: status, commit file terpilih, push, dan pull dengan konfirmasi di perangkat. Dibuat untuk CodeAssist (Android/Termux) dan dirancang dipakai komunitas, bukan hanya untuk satu proyek.

Tahap 1: perintah Git + halaman pengaturan.
Tahap 2 (setelah uji): endpoint localhost untuk agent luar, dengan token acak dan konfirmasi tetap di HP.

## Instal

1. Buka project ini di CodeAssist.
2. Build: `assembleDebug` (Akhir → Build, atau task `assemble:plugin:debug`).
3. Pasang APK hasil: `plugin/build/outputs/apk/debug/plugin-debug.apk` lewat CodeAssist, atau cabut lewat `adb install`.
4. Buka CodeAssist lagi. Plugin muncul di Settings > Plugins (Installed). Plugin dimuat saat startup.
5. Isi Settings > Plugins > Git Agent: nama, email, dan remote (mis. `origin`).
6. Simpan token GitHub lewat tombol “Token GitHub” di halaman yang sama. Token disimpan terenkripsi dengan Android Keystore (AES-GCM) di Shared Preferences aplikasi CodeAssist, **tidak** di file proyek, log, atau chat.

Jika plugin tidak muncul, lihat alasannya di baris plugin di Settings > Plugins. Jangan minify: R8 akan mengubah nama entry point.

## Membuat token GitHub dengan izin seminimal mungkin

Pakai **fine-grained token** (bukan token klasik):

1. GitHub → Settings → Developer settings → Personal access tokens → Fine-grained tokens → Generate new token.
2. Resource owner: akun/org pemilik repo.
3. Repository access: “Only select repositories” → pilih **satu** repo uji.
4. Permissions (minimal):
   - Contents: Read and write (untuk commit/push/pull)
   - Metadata: Read-only (otomatis, tidak bisa dipilih)
   - Pull requests: bila mau pull dari PR; tidak dipakai plugin ini
5. Set masa aktif singkat (mis. 7–30 hari) dan simpan token.
6. Simpan di CodeAssist lewat halaman Git Agent. Cabut token bila plugin tidak dipakai.

Token tidak pernah ditulis ke proyek, log, atau pesan error. Jangan masukkan token ke URL remote atau file apa pun.

## Perintah

Semua perintah berjalan di thread latar dengan indikator proses. Push dan pull menanyakan konfirmasi di HP sebelum mulai.

- **Git Status**: branch aktif, file berubah (`M`), file baru (`A`), file dihapus (`D`), konflik (`!`). Path yang dikecualikan (build, cache, .platform, dll) ditampilkan sebagai “Dikecualikan”, bukan dianggap perubahan.
- **Git Commit**: pilih file di dialog (mulai dari HEAD, bukan dari staging), isi pesan commit, lalu commit **hanya file itu**. Jangan pernah commit semua file diam-diam. Repo yang sedang merge/rebase, atau ada konflik, ditolak. Plugin tidak membatalkan perubahan user.
- **Git Push**: push branch aktif ke `origin` (remote HTTPS github.com). Sebelum apa pun ditulis, plugin membaca token dari Keystore dan memverifikasinya dengan read-only `ls-remote`. Token kosong/tidak terbaca dibaca langsung; ditolak (HTTP 401/403/404) ditampilkan spesifik tanpa isi token. Diminta konfirmasi. Tidak ada force push. Push non-fast-forward ditolak.
- **Git Pull**: pull branch aktif dari `origin`. Diminta konfirmasi. Hanya fast-forward; kalau riwayat bercabang, berhenti dan minta periksa manual. Konflik ditampilkan, tidak diselesaikan otomatis. File yang akan ditulis dicek (tidak menimpa file, tidak menimpa yang diabaikan, tanpa link/submodule). Bila status repo tidak bersih, pull dibatalkan.
- **Token GitHub**: tersimpan terenkripsi di Android Keystore. Ditampilkan sekali saat disimpan, tidak pernah ditampilkan lagi.

## Keamanan (tetap berlaku)

- Tidak ada force push, hapus branch, reset hard, atau checkout yang menimpa perubahan user.
- Tidak commit folder `app/build`, `.platform`, atau file cache lain. `.gitignore` dihormati; bila belum ada, konfirmasi dulu sebelum dibuat.
- Operasi git menolak repo dengan hook aktif, sparse checkout, worktree custom, atau submodule/link di jalur file.
- Bila ragu pada keadaan repo, berhenti dan laporkan; jangan menebak.
- Log terakhir (tahap 2) berisi waktu, jenis operasi, dan hasil — tanpa token.

## Tahap 2 (belum aktif di rilis ini)

Endpoint localhost untuk agent luar (mis. Yuki) akan memakai:
- Token akses acak yang ditampilkan sekali di Settings > Git Agent, dipasangkan sekali.
- `git_status` hanya baca; `git_commit` hanya menerima daftar file agent yang ditampilkan di HP; `git_push`/`git_pull` tetap menunggu konfirmasi di HP.
- Hanya `127.0.0.1`, tanpa port ekspos.

## README: English

Git Agent is a CodeAssist plugin for GitHub work: status, selected-file commits, push, and pull with on-device confirmation.

**Install:** build `assembleDebug`, install `plugin/build/outputs/apk/debug/plugin-debug.apk` via CodeAssist (or `adb install`), restart CodeAssist, then open Settings > Plugins > Installed. Fill name/email/remote in Settings > Plugins > Git Agent and store a GitHub token with the “Token GitHub” button. The token is encrypted with the Android Keystore (AES-GCM) in app storage; it is never written to project files, logs, or chat.

**Token (minimal permissions):** use a fine-grained token with “Only select repositories” for one repo, Contents: Read and write, Metadata: Read-only, short expiry. Do not put a token in a remote URL or any project file.

**Commands:** all git work runs off the main thread with progress. Push and pull ask for confirmation. Status shows branch and file states (`M`, `A`, `D`, `!`), and reports excluded paths. Commit starts from HEAD, never the staging area, and commits only chosen files. Push refuses non-fast-forward and never force-pushes. Pull only fast-forwards, stops on divergence or conflicts, and rejects anything that would overwrite user files.

**Safety:** no force push, no branch deletion, no hard reset, no overwriting user changes. Skips build/cache/.platform paths and respects .gitignore. Hooks, sparse checkout, custom worktrees, submodules, and symlinks are rejected. When unsure, stop and report rather than guess.

## Notes

- Build target: CodeAssist plugin API 4.56.0, Android minSdk 26.
- Git engine: Eclipse JGit 6.10.1 (pure Java), no external git binary.
- Tests: `tests/RepoTest.java` uses disposable local repositories only.
- License: this plugin may be licensed as you choose; the SPI uses the Classpath exception. Include the SPI's license files if you redistribute the plugin.