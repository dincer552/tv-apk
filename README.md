# TV Kumanda

Xiaomi/Redmi IR blaster ile Samsung TV için yerel Android kumandası.

- Mi Remote benzeri kumanda arayüzü.
- IR test laboratuvarı: frekans, ham mark/space süreleri ve tekrar sayısı.
- Her tuşa ayrı komut eşleme; önce TEST ET, TV'de doğrulayınca KABUL ET.
- Kabul edilen komutlar cihazda saklanır.

Not: Telefonun ConsumerIrManager bileşeni IR vericisidir; TV'den sinyal dinleyemez. Otomatik öğrenme yerine kod/protokol denemesi yapılır.

## Telefon günlük log ve AI tanılama altyapısı

Güncelleme: **18 Aralık 2026**

| Aşama | Durum | Kısa açıklama |
|---|---|---|
| 1. Günlük log motoru | **BİTTİ · YEREL TEST** | Tarih bazlı JSONL, dosya bölme, boyut sınırları ve eski SharedPreferences kayıtlarının arka planda taşınması. |
| 2. 7 günlük saklama/temizleme | **BİTTİ · YEREL TEST** | Tam 7×24 saatlik olay süzme; uygulama açılışında, yazma sırasında ve WorkManager ile günlük temizlik. 7 günlük sınır ve eski kayıt testi mevcut. |
| 3. Gün seçimi arayüzü | **BİTTİ · YEREL TEST** | AI Merkezi'nde gün, boyut, olay, hata ve uyarı sayıları; tarih seçimi. Android testleri 9/9 geçti ve debug APK üretildi. |
| 4. Güvenli parçalı VM yüklemesi | **BİTTİ · YEREL TEST** | Cihaz imzalı oturum, 256 KiB parçalar, devam/idempotency, GZIP+JSONL doğrulama, parça/arşiv SHA-256, sunucu redaksiyonu, WorkManager ağ koşulu/otomatik retry ve 24 saatlik yarım oturum temizliği. Backend 35/35; Android 9/9 ve debug APK başarılı. Kod PR/deploy bekliyor. |
| 5. Ticket taslağı ve son gönderim | **BİTTİ · YEREL TEST** | Ayrı SQLite taslakları, doğrulanmış 256 KiB parçalı günlük log referansı, son gönderimde yeniden SHA-256 kontrolü ve ticket/attempt/event/görsel/log metadata bağlantısı tek transaction'da. Backend 40/40 test; Android unit testleri ve debug APK derlemesi başarılı. |
| 6. Worker / AI log analizi | **BİTTİ · YEREL TEST** | Worker ticket arşivinin SHA-256 değerini tekrar doğrular; GZIP JSONL'yi akışla tarar, seviye/olay özeti ve zaman çizelgesi üretir, en fazla 64 ilişkili olayı seçer. Qoder'a ham arşiv değil, redakte edilmiş sınırlı analiz JSON'u verilir. Backend 45/45, Android 9/9 test; debug APK başarılı. |
| 7. Entegrasyon, yük testi ve yayın | **BEKLEMEDE** | 100.000 olay, ağ kesintisi, uygulama kapanması, bozuk GZIP/hash, bellek, E2E ve onaylı release. |

**Mimari sınır:** Yerel log saklama 7 gündür. VM'ye doğrulanarak yüklenen ticket ekleri yerel temizlikten bağımsızdır; sunucu tarafında ticket saklama politikası geçerlidir. Log seçimi isteğe bağlıdır; seçilmişse doğrulanmadan ticket worker kuyruğa alınmaz.

**Kod/yayın durumu:** Aşamalar 1–6 geliştirme worktree'sinde yerel olarak test edildi. Aşama 4–6 kaynak kodu, Worker analiz modülü ve 009–010 migration'ları henüz GitHub main'e aktarılmadı ve üretim VM'ye deploy edilmedi. Yönetici yetkisi/sudo parolası olmadığından üretim servislerine dokunulmadı. Debug APK imzalı production release değildir. ApkRunner cihaz testi bu oturumda hesap dakika limiti nedeniyle çalıştırılamadı; gerçek telefon–VM E2E ve ağır yük testleri aşama 7'de yapılacak. README'deki BİTTİ durumu yerel kod/test tamamlanmasını, production rollout'u değil, belirtir.

### Aşama 5 — Ticket taslağı ve son gönderim: BİTTİ · YEREL TEST

- Ticket taslağı, worker'ın okuduğu `tickets` kuyruğundan ayrı `ticket_drafts` tablosunda tutulur. Taslak kaydı worker başlatmaz.
- Günlük log mevcut `/v1/log-uploads` akışıyla 256 KiB parçalar halinde yüklenir. Taslağa yalnızca aynı cihaz için VM tarafından doğrulanmış `upload_id` ve hash/boyut/gün metadata'sı bağlanır; arşiv SQLite BLOB olarak saklanmaz.
- Son gönderimde VM arşiv dosyasını yeniden okuyup SHA-256 değerini doğrular; ticket, attempt, mesaj, görsel metadata'sı, log eki ve queue event'i tek SQLite transaction'ında oluşturulur. Yalnızca commit sonrasında worker ticket'ı görebilir.
- Log eklemek isteğe bağlıdır. Seçilen log doğrulanmamışsa taslak kaydı reddedilir; logsuz taslak kaydedilip sonradan gönderilebilir. Taslaklar yedi gün sonra sona erer; gönderilen ticket'a bağlanan VM log eki yerel telefon temizliğinden etkilenmez.
- Yeni API uçları: `GET/POST /v1/tickets/drafts`, `GET /v1/tickets/drafts/{id}`, `POST /v1/tickets/drafts/{id}/submit`, `POST /v1/tickets/drafts/{id}/discard`. Eski doğrudan `POST /v1/tickets` istemcileri için geriye dönük uyumluluk korunur.
- Yerel doğrulama: backend regresyonu **40/40 geçti**; Android `testDebugUnitTest` ve `assembleDebug` başarılı. Debug APK üretildi; gerçek telefonda/production VM'de E2E henüz yapılmadı.
- Production API dağıtımı için backup-first `deploy.sh`, migrations `009_ticket_log_uploads.sql` ve `010_ticket_drafts.sql` ile güncellendi. Script henüz üretimde çalıştırılmadı.

### Aşama 6 — Worker / AI log analizi: BİTTİ · YEREL TEST

- Worker, ticket'a bağlı dosyanın korumalı dizinde olduğunu ve SHA-256 değerini yeniden doğrular. Kaynak arşiv hash'i ile VM'nin hassas veri temizliği sonrası oluşturduğu arşiv hash'i ayrı tutulur.
- GZIP JSONL bellek içine topluca alınmadan satır satır okunur. Sınırlar: 11 MiB sıkıştırılmış, 10 MiB açılmış, satır başına 256 KiB ve 200.000 olay.
- Analiz; seviye sayıları, en sık olaylar, UTC zaman aralığı ve dakikalık hata/uyarı zaman çizelgesi üretir. Hata, çökme, ANR/OOM, bağlantı, yeniden bağlanma, timeout ve yükleme/parça sinyallerinden en fazla 64 ilgili olay seçilir.
- Metinler redakte edilir; detay nesnesi açık bir alan izin listesiyle küçültülür. Ham arşiv Qoder'a verilmez. Worker yalnızca görev checkout'undaki, Git'e dahil edilmeyen ve 0600 izinli özet/olay JSON dosyasını Qoder prompt'una bağlar.
- Arşiv tekrar doğrulanamaz veya analiz edilemezse Qoder başlatılmaz; hata ticket olayına kaydedilir.
- Yerel test: **44/44 backend testi**, Android **9/9 unit test**, `assembleDebug` başarılı. Debug APK üretildi; telefon/production E2E yapılmadı.
- `deploy.sh`, yeni log_analyzer.py modülünü yedekleme/rollback ve kurulum akışına dahil edecek şekilde güncellendi. Production deploy yapılmadı.

## TV Kumanda AI Hata Çözüm Merkezi

Android uygulamasından gönderilen hata notları ve tanılama verileri, mevcut Azure VM görev API'sine iletilir. Qoder kontrollü görev checkout'unda çalışır; ilerleme ve sonuçlar SQLite olaylarına kaydedilir. Değişiklikler GitHub PR/CI sürecinden geçer.

### Mimari

```text
Android TV Kumanda
  └─ TicketCenterScreen
      └─ TicketApiClient
          └─ HTTPS REST + cihaz imzası
              └─ Azure VM: tv-ticket-agent API
                  ├─ SQLite görev/veri tabanı + olay akışı
                  ├─ Yetkili görev yöneticisi / worker
                  │   └─ Socket-activated Qoder broker
                  │       └─ tv-ticket-qoder (ayrı UID)
                  │           └─ Yalnızca göreve ait tv-apk checkout'u
                  │               └─ stream-json → redakte olay ayrıştırıcısı
                  └─ Güvenilir GitHub yayınlayıcısı
                      └─ Branch → Pull Request → CI
                          └─ İnsan onaylı merge
                              └─ Mevcut OIDC APK imzalayıcı
                                  └─ İmzalı APK / GitHub Release
```

### Bileşenlerin sorumlulukları

- **Android uygulaması:** Hata notunu ve tanılama anlık görüntüsünü tek işlemle gönderir. Görev listesi/detayı, olay akışını, geçmişi, yeniden denemeyi ve iptali mevcut REST API üzerinden gösterir.
- **TicketApiClient:** `https://tickets.dinceryuksek.com` adresine HTTPS istekleri gönderir. Cihaz imzası, nonce ve idempotency mekanizmalarını kullanır.
- **Ticket API + SQLite:** Cihaz kaydı, görevler, durumlar, denemeler ve olay kayıtları için tek doğruluk kaynağıdır. Qoder sürecine DB veya API kimlik bilgileri açılmaz.
- **Worker / görev yöneticisi:** Kuyruktan tek seferde bir görev alır; iptal, zaman aşımı, yeniden başlatma sonrası toparlanma ve idempotency kurallarını uygular. Qoder'ı doğrudan aynı kullanıcıyla başlatmaz; yalnızca görev checkout'una ACL açıp yerel broker soketine bağlanır.
- **Qoder broker:** `/run/tv-ticket-qoder-runner.sock` üzerinden yalnızca `tv-ticket-agent` grubundan istek alır. Task UUID ve checkout sahipliğini kontrol eder; her görev için ayrı systemd geçici birimi başlatır. Broker root servisidir ancak dar bir yetenek kümesiyle çalışır ve genel amaçlı komut çalıştırma API'si sunmaz.
- **Qoder çalıştırıcısı:** Qoder CLI 1.1.111'i `tv-ticket-qoder` UID/GID 992/983 altında çalıştırır. Profil `/var/lib/tv-ticket-qoder` altında, yalnızca Qoder tarafından okunabilir. Her görev kendi checkout'unda çalışır. Qoder CLI'nin araç onay pencereleri yalnızca bu dar OS sandbox'ı içinde otomatik kabul edilir; dosya erişimini systemd sınırları belirler. DB, API kimlik bilgileri, GitHub App anahtarı, eski profil, yedekler, imzalayıcı verileri, kullanıcı ev dizinleri, kardeş görev checkout'ları ve diğer uygulama depoları Qoder'a kapalıdır. Android SDK yalnızca salt-okunur derleme/test girdisi olarak bırakılır.
- **Stream-json olay ayrıştırıcısı:** Qoder'ın JSONL akışı bellekte satır satır ayrıştırılır. Araç argümanları ve araç çıktılarının ham metni saklanmaz; yalnızca araç adı, alan adları, hata göstergesi ve güvenli özetler SQLite'a yazılır. Thinking blokları atılır; token/JWT/anahtar/authorization değerleri redakte edilir. Satır başına 256 KiB ve görev başına 120 ilerleme olayı sınırı bulunur.
- **GitHub yayınlayıcısı:** Qoder sürecinden bağımsız, yalnızca `dincer552/tv-apk` deposuna ve gereken `contents:write` / `pull_requests:write` izinlerine sahip kısa ömürlü kurulum token'ı kullanır. Branch gönderme ve PR açma işlemi trusted worker/helper tarafından yapılır; kimlik bilgileri Qoder'a verilmez.
- **CI ve imzalama:** PR üzerinde mevcut test/build kontrolleri çalışır. İlk aşamada merge insan onayı gerektirir. Merge sonrasında mevcut OIDC merkezi APK imzalayıcı ve release workflow'u kullanılır; ikinci bir CI/CD veya imzalama sistemi kurulmaz.

### Sabit mimari kararları

1. Android ile VM arasındaki iletişim **HTTPS REST** üzerinden yapılır. Olaylar mevcut REST polling mekanizmasıyla alınır; **WebSocket kullanılmaz**.
2. Görev kayıtları için mevcut **SQLite** korunur; ikinci kuyruk/veritabanı eklenmez.
3. Mevcut **TicketCenterScreen**, **TicketApiClient**, API ve worker geliştirilerek kullanılır; gereksiz yeniden tasarım yapılmaz.
4. Mevcut **OIDC merkezi APK imzalayıcı** korunur. İmzalama anahtarları worker'a veya Qoder'a kopyalanmaz.
5. Qoder yalnızca kendisine ayrılmış görev checkout'unda çalışır. CLI araç onayları yalnızca systemd OS sandbox'ı içinde otomatik kabul edilir; gerçek güvenlik sınırı ayrı UID, dosya sistemi erişim engelleri, salt-okunur sistem, CPU/bellek sınırları ve görev bazlı yazma alanıdır. Ortak servis kullanıcısı veya host genelinde yetki verilmez.
6. Gerçek kod değişiklikleri PR ile sunulur. CI başarılı olsa bile ilk aşamada otomatik merge yapılmaz; insan onayı gerekir.
7. Bir görev ancak CI başarılı olduktan, onaylı merge tamamlandıktan, imzalı APK'nın paket/sürüm/imza/checksum doğrulaması yapıldıktan ve release bağlantısı kaydedildikten sonra **resolved** sayılır.
8. Loglarda token, parola, özel anahtar veya diğer sırlar bulunmaz. Kullanıcıya gösterilen olaylar redakte edilir ve görevle sınırlı tutulur.

### Görev yaşam döngüsü

```text
Yeni kayıt
  → Kuyrukta
  → Çalışıyor
  → Qoder stream-json / ilerleme / araçlar
  → Değişen dosyalar / diff kontrolü / test raporu / commit
  → Branch ve PR
  → CI kontrolleri
  → İnsan onayı ve merge
  → OIDC imzalı APK
  → Paket / sürüm / imza / SHA-256 doğrulaması
  → Çözüldü
```

Hata, iptal veya zaman aşımında redakte edilmiş bir olay kaydedilir. Worker yeniden başlatıldığında yarım kalan görevler güvenli biçimde kuyruğa alınır; aynı isteğin tekrarı mükerrer görev oluşturmamalıdır. Qoder'ın bildirdiği testler, worker ayrıca doğrulamadıkça “Qoder tarafından bildirildi” olarak tutulur.

### API ve Android entegrasyonu

- Temel API adresi: `https://tickets.dinceryuksek.com`
- Sağlık: `GET /v1/health`
- Hazır olma: `GET /v1/ready`
- Görev oluşturma/listeleme/detay/olaylar/yanıt/iptal işlemleri mevcut `/v1/tickets` REST uçları üzerinden yürütülür.
- Android olay yenileme aralığı: mevcut entegrasyonda 5 saniye.
- Hata notu ve tanılama JSON'u aynı görev oluşturma isteğinde birlikte gönderilir.

## Uygulama aşamaları ve doğrulanmış durum

Güncelleme tarihi: **12 Aralık 2026**. Durumlar mevcut VM, SQLite, Qoder headless ve GitHub testleriyle doğrulanmıştır.

| Aşama | Durum | Doğrulama |
|---|---|---|
| 1. Başlangıç denetimi ve güvenli yedek | **BİTTİ** | VM, servisler, Qoder 1.1.111, workflow ve signer denetlendi; DB/config/profil yedeği alındı. |
| 2. Qoder çalışma izolasyonu | **BİTTİ** | Ayrı UID/profil, socket broker, systemd sandbox, erişim engeli testleri ve headless model isteği geçti. |
| 3. Worker olayları ve güvenli/makine-okunur loglar | **BİTTİ** | Stream-json ayrıştırması, redaksiyon, dosya/test/commit olayları, canlı sentetik görev ve iptal akışı doğrulandı; 16/16 test geçti. |
| 4. GitHub yayınlama ve güvenli PR/CI akışı | **DEVAM EDİYOR** | Repo-sınırlı token, branch push/PR, Qoder Bash izni ve worker diff/commit canlı sentetik testte geçti. PR #5 CI çalışıyor; insan onaylı merge ve main OIDC release doğrulaması bekliyor. |
| 5. Android arayüzü ve uçtan uca telefon testi | **BEKLEMEDE** | Mevcut ekran/API korunuyor; bu aşamanın yeni E2E telefon testi henüz yapılmadı. |

### Aşama 1 — Başlangıç denetimi ve güvenli yedek: BİTTİ

- Ubuntu 24.04 VM, API, worker ve merkezi `apk-signing.service` incelendi.
- Yerel API sağlık ve hazır olma uçları başarılı: `/v1/health` ve `/v1/ready`.
- Merkezi signer yerel sağlık sonucu: `ok:true`, `oidc:true`. Mevcut signer veya anahtarları değiştirilmedi.
- GitHub `dincer552/tv-apk` deposu ve `.github/workflows/android-build.yml` incelendi. PR doğrulama/build akışı ile main dalında mevcut OIDC release akışı korunuyor.
- Qoder CLI sürümü `1.1.111`; mevcut profilin yedeği alındı ve kopyalanan özel profil altında gerçek, zararsız headless model isteği başarılı oldu.
- API test takımı: **10/10 geçti**. Testlerde yetkilendirme, cihaz kapsamı, tekrar saldırısı/idempotency, event, iptal, geçmiş, yeniden başlatma ve DB geri yükleme davranışları kontrol edildi.
- Canlı SQLite için online backup alındı; yedek kopyada `PRAGMA integrity_check = ok`.
- Agent kodu/ayarları, systemd servis dosyaları ve eski Qoder profili aynı root-only arşive alındı. Yedek dizini root:root `0700`; DB, arşiv ve manifest `0600`. Yalnızca VM üzerinde saklanır:
  `/var/backups/tv-ticket-agent-phase1-20261212T171152Z`
- Yedek manifestinde SHA-256 değerleri kaydedildi; gizli dosya içerikleri loglara veya rapora yazdırılmadı.

### Aşama 2 — Qoder çalışma izolasyonu: BİTTİ

- API ve görev worker'ı mevcut güvenilir servis kimliğinde kaldı: `tv-ticket-agent` UID 993 / GID 984.
- Qoder için bağımsız sistem hesabı oluşturuldu: `tv-ticket-qoder` UID 992 / GID 983. İki hesap arasında ortak çalışma grubu yoktur.
- Qoder profili `/var/lib/tv-ticket-qoder` altında yalnızca Qoder kullanıcısının erişebildiği `0700` izinlerle tutulur. Eski ortak profil içeriği yedek sonrasında temizlendi; eski yol root:root `000` izinli boş dizin olarak bırakıldı.
- `tv-ticket-qoder-runner.socket` ve `tv-ticket-qoder-runner.service` eklendi. Worker yalnızca yerel socket client üzerinden istek iletir. Broker task UUID/checkout sahipliğini doğrular ve Qoder'ı her görev için ayrı systemd geçici biriminde başlatır.
- Qoder birimi `NoNewPrivileges`, `ProtectSystem=strict`, `ProtectHome`, `PrivateTmp`, `PrivateDevices`, `ProtectProc`, boş capability kümesi, CPU/bellek/zaman sınırları ve görev bazlı `ReadWritePaths` kullanır. `bypass_permissions` yalnızca Qoder CLI içindeki araç onaylarını kaldırır; host izinlerini veya systemd sandbox sınırlarını kaldırmaz.
- Worker, yalnızca aktif görev checkout'una geçici ACL verir; görevden sonra Qoder ACL'leri kaldırılır ve dosya sahipliği worker kimliğine geri alınır.
- Qoder'ın erişemediği yollar arasında Ticket SQLite, API/GitHub credential dizini, eski profil, yedekler, agent kaynak kodu/logları, signer kodu/verisi, `/home` repo'ları, diğer `/opt` uygulamaları, web projeleri, Docker verisi ve kardeş görev checkout'ları bulunur. Android SDK salt-okunur derleme/test girdisi olarak kullanılabilir.
- Gerçek Qoder headless istekleri ayrı UID/profil altında başarılı oldu. Worker kimliği üzerinden broker client ile de zararsız entegrasyon smoke testi geçti.
- Ayrı sandbox erişim denetimi: **7/7 yasaklı alan engellendi**; görev checkout'u okuma/yazma başarılı oldu.
- Worker servisinin HOME yolu yeni profile taşındı; worker ve API servisleri, Qoder broker socket'i ve signer servisinin tamamı test sonrasında aktif kaldı.
- Python kaynak sözdizimi ve systemd unit doğrulaması başarılı; API test takımı yeniden **10/10 geçti**.

### Aşama 3 — Yapılandırılmış olaylar ve güvenli loglama: BİTTİ

- Qoder 1.1.111'in `--output-format stream-json` çıktısı gerçek headless model ve araç kullanımı testlerinde doğrulandı.
- Worker artık akışı dosyaya ham şekilde yazmaz; JSONL kayıtlarını bellekte ayrıştırır ve güvenli metadata'yı SQLite `ticket_events` tablosuna kaydeder.
- Araç çağrıları için yalnızca araç adı ve girdi alan adları; araç sonucu için yalnızca başarı/hata göstergesi ve çıktı uzunluğu saklanır. Araç argümanları, araç çıktısı ve Qoder'ın thinking içeriği kaydedilmez.
- Token, JWT, Bearer, parola, API anahtarı, PEM private key ve URL kimlik bilgileri redakte edilir. Başarısız worker/Qoder işlemlerinde ham stdout/stderr yerine güvenli hata türü ve kaynak konumu tutulur.
- İlerleme, session başlangıcı/bitişi, araç başlangıcı/bitişi, final JSON raporu, Qoder'ın bildirdiği testler, değişen dosyalar, `git diff --check`, branch ve commit SHA için SQLite olayları eklendi.
- Bir JSON satırı için 256 KiB, görev başına 120 ilerleme olayı sınırı bulunur; bozuk/aşırı uzun satırlar atılır ve yalnızca sayısal özet kaydedilir.
- Qoder'ın bildirdiği testler `verified_by_worker=false` olarak etiketlenir; worker'ın kendi çalıştırdığı `git diff --check` ayrı olaydır.
- İptal akışı canlı sentetik görevde doğrulandı: görev `cancelled` oldu, `qoder_cancelled` olayı yazıldı, Qoder systemd birimi durdu ve görev workspace ACL'i kaldırıldı. Worker flock kilidiyle ikinci worker örneği engellendi.
- Canlı worker üzerinden sentetik görev; dosya oluşturma, 5 araç olayı, stream özeti, final raporu, diff kontrolü ve yerel commit ile tamamlandı. Görev `needs_user` durumunda kaldı; otomatik merge/release yapılmadı.
- Test takımı **16/16 geçti**: 10 API testi ve 6 worker stream/redaksiyon/iptal/yeniden başlatma testi.
- Test PR'ı: [PR #4 — PHASE3 stream-json smoke validation](https://github.com/dincer552/tv-apk/pull/4). Yalnızca `PHASE3_STREAM_JSON_SMOKE.md` adlı tek satırlık, üretim kodu olmayan dosya içerir. PR açık bırakılmıştır; merge edilmemiştir.
- PR #4 Actions: [run 49006765897](https://github.com/dincer552/tv-apk/actions/runs/49006765897). `Build and validate TV Remote` başarılı; `Sign and publish TV Remote` PR dalında çalışmaması beklendiği için `skipped`. APK imzalama/release bu PR'da yapılmadı.
- Test sonrası API, worker, Qoder broker ve merkezi APK imzalayıcısı aktif; API health/readiness ve signer OIDC kontrolleri başarılıdır.

### Doğrulama ve güvenli yayın şartları

### Aşama 4 — GitHub yayınlama ve güvenli PR/CI akışı: DEVAM EDİYOR

- GitHub App helper'ı düzeltildi: kurulum keşfi için geniş yetkili installation token üretilmiyor. App JWT ile kurulum ve public repository ID bulunuyor; token doğrudan yalnızca `dincer552/tv-apk` repository ID'si ve `contents:write` / `pull_requests:write` izinleriyle isteniyor.
- Canlı token doğrulaması: `GET /installation/repositories` yanıtında yalnızca `dincer552/tv-apk` görüldü. Geçici doğrulama dalı oluşturuldu ve aynı token ile silindi. Başka depo erişimi doğrulanmadı/sağlanmadı.
- Qoder'ın Bash aracı için eksik olan güvenilir çalışma dizini izni bulundu. Profilde yalnızca `/var/lib/tv-ticket-agent/workspaces` güvenilir dizin listesine eklendi; önceki profil dosyası root-only yedeklendi. `bypass_permissions` yalnızca dar systemd sandbox içinde etkinleştirildi; ayrı UID, dosya sistemi engelleri ve kaynak sınırları korundu.
- Qoder'ın Git `dubious ownership` kontrolü için broker, her görev sürecine yalnızca o görevin checkout yolunu `safe.directory` olarak tanımlayan geçici Git environment ayarını geçirir; genel Git güven sınırı genişletilmez.
- Canlı sentetik görevde Qoder dosya oluşturdu; worker `git diff --check` kontrolünü **başarılı** çalıştırdı, tek dosyayı commit etti ve güvenilir yayınlayıcı branch push + PR açtı. Qoder GitHub token'ını almadı.
- Uçtan uca smoke PR: [PR #5 — Phase 4 publisher E2E](https://github.com/dincer552/tv-apk/pull/5). Yalnızca `PHASE4_PUBLISHER_E2E.md` tek satırlık test dosyasını içerir; üretim uygulama kodu/workflow değişikliği değildir ve merge edilmeyecektir.
- PR #5 Actions: [run 49010107015](https://github.com/dincer552/tv-apk/actions/runs/49010107015). Android unit testleri ve debug/release APK build başarılı; debug APK `tv-remote-debug-1.0.127` artifact olarak yüklendi (9.97 MB). PR bağlamında imzalı release işi beklendiği gibi `skipped`; test PR'ı kapatıldı, merge edilmedi.
- API/worker test takımı yeniden **16/16 geçti**. API health/readiness, SQLite hazır olma ve mevcut signer `oidc:true` kontrolü başarılı; beş üretim servisi aktif kaldı.
- Eski geniş token akışı kaldırıldı; mevcut OIDC imzalayıcıya ve imzalama anahtarlarına dokunulmadı.

**Kalan yayın aşaması:** PR #5 CI sonucunun başarılı olması, insan tarafından onaylanmış gerçek bir değişiklik PR'ının merge edilmesi ve merge sonrasında main workflow'un mevcut OIDC signer üzerinden imzalı APK üretip paket adı/sürüm/imza/SHA-256 doğrulamasını geçmesi gerekiyor. PR #5 yalnızca smoke testidir; merge edilmeyecektir. İnsan onayı olmadan otomatik merge yapılmaz. Android telefon E2E testi Aşama 5 kapsamındadır.

**Güvenlik ilkesi:** Çalışan servisi koru, önce yedekle, en az yetkiyi uygula, her aşamayı test et ve yalnızca kanıtlanan sonucu başarılı olarak raporla.
