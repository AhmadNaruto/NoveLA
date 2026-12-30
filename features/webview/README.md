# `features/webview` — Headless-by-Default GeckoView & Human-in-the-Loop Challenge Module

Modul ini mengimplementasikan alur **headless-by-default** menggunakan **GeckoView / GeckoSession** di Android tanpa flag `--headless` (karena tidak didukung di GeckoView Android), dengan eskalasi UI manual (**human-in-the-loop**) saat halaman target menampilkan Cloudflare Turnstile atau challenge interaktif lainnya.

> **Penting (Kepatuhan & Keamanan):**
> Solusi ini dirancang untuk verifikasi manual oleh pengguna (*human-in-the-loop*). Modul ini **tidak** mengotomatiskan penyelesaian CAPTCHA, **tidak** memalsukan (*spoof*) fingerprint browser/device, dan **tidak** mengekspos JavaScript bridge arbitrer ke halaman web.

---

## Cara Kerja Singkat

1. **Single Runtime & Profil Persisten** (`GeckoRuntimeHolder`, `SessionManager`):
   - Satu `GeckoRuntime` di-inisialisasi pada `applicationContext`.
   - `GeckoSessionSettings` memakai `usePrivateMode(false)`, `allowJavascript(true)`, dan `USER_AGENT_MODE_MOBILE` yang konsisten di seluruh sesi.
   - Cookie (termasuk `cf_clearance`) tersimpan di profil Gecko persisten dan disinkronkan ke `GeckoCookieJar` melalui WebExtension bawaan (`assets/gecko-cookie-bridge/`). Cookie tidak dibersihkan antar sesi normal.

2. **Headless by Default** (`SessionManager`, `HiddenGeckoViewHost`):
   - `GeckoSession` dibuka dan memuat URL tanpa menampilkan `GeckoView` ke pengguna (`isViewVisible == false`).
   - Saat di-host di `HeadlessChallengeActivity`, `HiddenGeckoViewHost` menjaga satu `GeckoView` tetap terpasang (*attached*) ke `GeckoSession` dalam mode tersembunyi (`View.GONE` atau `View.INVISIBLE` jika widget butuh ukuran viewport).

3. **Deteksi Challenge Multi-Sinyal** (`ChallengeStateMachine`, `ChallengeHeuristics`, `challenge_probe.js`):
   - **NavigationDelegate**: memvalidasi skema URL (`http`/`https`), memetakan pola URL/redirect challenge (`/cdn-cgi/challenge-platform`, `__cf_chl_`, `challenges.cloudflare.com`), dan mendeteksi IP block (`/cdn-cgi/error/`, `error=1020`, `error=1015`).
   - **ContentDelegate**: memantau perubahan judul (`"Just a moment..."`, `"Attention Required"`, dll.) serta `onCrash`/`onKill`.
   - **ProgressDelegate**: memantau `onPageStart`, `onProgressChange`, `onPageStop`, serta *stall watchdog* jika halaman macet di halaman challenge.
   - **Isolated WebExtension DOM Probe** (`challenge_probe.js`): berjalan di dunia terisolasi WebExtension (`all_frames: false`), melakukan polling terbatas (maks 12x tiap 750ms) terhadap selector Turnstile/challenge secara *read-only*, tanpa mengakses cookie atau nilai input, dan tanpa mengekspos API apa pun ke JS halaman.
   - **PromptDelegate** (`ChallengePromptDelegate`): menangani dialog native (`Alert`, `Confirm`/`ButtonPrompt`, `TextPrompt`, `AuthPrompt`, `ChoicePrompt`, `PopupPrompt`, `BeforeUnloadPrompt`, `RepostConfirmPrompt`) dan mempromosikan UI bila input pengguna dibutuhkan.
   - **Manual Trigger Fallback**: pengguna atau caller dapat memicu `requestManualIntervention()` jika halaman tidak terdeteksi otomatis.

4. **UI Intervensi & Kembali ke Mode Tersembunyi** (`InterventionUiChrome`, `HeadlessChallengeActivity`):
   - Saat state masuk `USER_INTERVENTION_REQUIRED`, `HiddenGeckoViewHost` me-reveal `GeckoView` yang **sama** (tanpa memindahkan `GeckoSession` antar view) bersama header `"Selesaikan verifikasi keamanan"`, tombol **Cancel**, dan tombol **Retry**.
   - Jika pengguna menekan **Cancel**, state langsung menjadi `CANCELLED` tanpa auto-retry.
   - Setelah challenge selesai dan `VERIFYING` mengonfirmasi akses/`cf_clearance`, state menjadi `SUCCESS` dan UI kembali tersembunyi.

---

## Catatan Turnstile First-Party vs Pihak Ketiga

- Jika Anda mengontrol situs target sendiri, pertimbangkan mode widget Cloudflare Turnstile **`interaction-only`** atau **`execute`** agar pengguna hanya berinteraksi saat benar-benar diperlukan.
- Untuk situs pihak ketiga, mode tersebut tidak selalu tersedia atau dapat dikonfigurasi; karena itu modul ini menyediakan deteksi multi-sinyal, fallback manual trigger, serta batas retry (`maxRetries`) dan timeout.

---

## Batasan & Risiko

1. **Tidak ada `--headless` resmi di Android**: beberapa skrip anti-bot dapat menunda eksekusi jika `GeckoView` diset `View.GONE` (ukuran `0x0`) atau `setActive(false)`. Gunakan `keepLayoutWhileHidden = true` (`View.INVISIBLE`) bila target membutuhkan layout viewport aktif saat loading latar belakang.
2. **Pengikatan `cf_clearance`**: Cloudflare mengikat `cf_clearance` ke **User-Agent persis** (`GeckoSession.getDefaultUserAgent()`) dan **IP address**. Klien OkHttp wajib memakai UA yang sama persis dan tidak berpindah jaringan/VPN di tengah sesi.
3. **Sinkronisasi cookie asinkron**: GeckoView tidak menyediakan `CookieManager` sinkron; terdapat jeda kecil (debounce 300ms + verifikasi 350ms) dari WebExtension ke `GeckoCookieJar`.
4. **Process death / Low-Memory Killer**: OS Android dapat menghentikan content process Gecko (`onCrash`/`onKill`) atau membunuh Activity di background. `HeadlessChallengeActivity` menyimpan `targetUrl` minimal di `savedInstanceState` untuk pemulihan aman.

---

## Cara Testing

### Unit Test (JVM)
Jalankan via GitHub Actions CI:
```bash
./gradlew :features:webview:testDebugUnitTest
```
Mencakup:
- `ChallengeStateMachineTest` (transisi seluruh 8 state, normal load tanpa UI, deteksi URL/title/DOM/stall, cancel tanpa loop, retry & batas `maxRetries`, cookie expired/repeat challenge).
- `ChallengeHeuristicsTest` (validasi skema URL, redaksi token log, deteksi marker).
- `ChallengePromptModelsTest` (proteksi *once-guard* `PromptResponse`).

### Instrumented / Manual Test Checklist
1. **Halaman normal tanpa UI**: buka URL normal via `HeadlessChallengeActivity` -> verify state `LOADING -> SUCCESS` dan `GeckoView` tetap tersembunyi hingga selesai.
2. **Halaman challenge memunculkan UI**: buka URL berproteksi Turnstile -> verify header `"Selesaikan verifikasi keamanan"` muncul dengan `GeckoView` interaktif.
3. **Selesai challenge**: selesaikan Turnstile secara manual -> verify `VERIFYING -> SUCCESS`, UI kembali tersembunyi, dan `cf_clearance` masuk ke `GeckoCookieJar`.
4. **Cancel oleh pengguna**: tekan tombol **Cancel** atau Back saat `USER_INTERVENTION_REQUIRED` -> verify state `CANCELLED` dan tidak ada retry otomatis.
5. **Persistensi cookie**: muat ulang URL yang sama pada sesi berikutnya -> verify halaman langsung terbuka tanpa mengulang challenge selama `cf_clearance` belum kedaluwarsa.
