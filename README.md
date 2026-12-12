# TV Kumanda

Xiaomi/Redmi IR blaster ile Samsung TV için yerel Android kumandası.

- Mi Remote benzeri kumanda arayüzü.
- IR test laboratuvarı: frekans, ham mark/space süreleri ve tekrar sayısı.
- Her tuşa ayrı komut eşleme; önce TEST ET, TV'de doğrulayınca KABUL ET.
- Kabul edilen komutlar cihazda saklanır.

Not: Telefonun ConsumerIrManager bileşeni IR vericisidir; TV'den sinyal dinleyemez. Otomatik öğrenme yerine kod/protokol denemesi yapılır.

## TV Kumanda AI Hata Çözüm Merkezi

Android uygulamasından gönderilen hata notları ve tanılama verileri, mevcut Azure VM görev API'sine iletilir. Qoder kontrollü görev checkout'unda çalışır; değişiklikler GitHub PR ve CI sürecinden geçer.

### Mimari

```text
Android TV Kumanda
  └─ TicketCenterScreen
      └─ TicketApiClient
          └─ HTTPS REST + cihaz imzası
              └─ Azure VM: tv-ticket-agent API
                  ├─ SQLite görev/veri tabanı
                  ├─ Yetkili görev yöneticisi / worker
                  │   └─ İzole Qoder çalıştırıcısı
                  │       └─ Yalnızca göreve ait tv-apk checkout'u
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
- **Worker / görev yöneticisi:** Kuyruktan tek seferde bir görev alır; iptal, zaman aşımı, yeniden başlatma sonrası toparlanma ve idempotency kurallarını uygular. İlerleme, test sonuçları, değişen dosyalar ve hatalar SQLite olaylarına yazılır.
- **Qoder çalıştırıcısı:** Qoder CLI 1.1.111'i ayrı ve en az yetkili Linux kimliği/profili altında çalıştırır. Her görev için ayrı checkout kullanır. Ticket DB, API kimlik bilgileri, GitHub App özel anahtarı, kullanıcı ev dizinleri, imzalayıcı anahtarları veya ilgisiz depolar Qoder'a açılmaz. CLI izin modu tek başına güvenlik sınırı değildir; OS/systemd izolasyonu gerekir.
- **GitHub yayınlayıcısı:** Yalnızca `dincer552/tv-apk` deposuna sınırlandırılmış GitHub App yetkisiyle görev branch'ini gönderir ve PR açar. GitHub kimlik bilgileri Qoder sürecine verilmez.
- **CI ve imzalama:** PR üzerinde mevcut test/build kontrolleri çalışır. İlk aşamada merge insan onayı gerektirir. Merge sonrasında mevcut OIDC merkezi APK imzalayıcı ve release workflow'u kullanılır; ikinci bir CI/CD veya imzalama sistemi kurulmaz.

### Sabit mimari kararları

1. Android ile VM arasındaki iletişim **HTTPS REST** üzerinden yapılır. Olaylar mevcut REST polling mekanizmasıyla alınır; **WebSocket kullanılmaz**.
2. Görev kayıtları için mevcut **SQLite** korunur; ikinci kuyruk/veritabanı eklenmez.
3. Mevcut **TicketCenterScreen**, **TicketApiClient**, API ve worker geliştirilerek kullanılır; gereksiz yeniden tasarım yapılmaz.
4. Mevcut **OIDC merkezi APK imzalayıcı** korunur. İmzalama anahtarları worker'a veya Qoder'a kopyalanmaz.
5. Qoder yalnızca kendisine ayrılmış görev checkout'unda çalışır. Geniş yetkili/bypass izinleri veya ortak servis kullanıcısı güvenlik sınırı olarak kullanılmaz.
6. Gerçek kod değişiklikleri PR ile sunulur. CI başarılı olsa bile ilk aşamada otomatik merge yapılmaz; insan onayı gerekir.
7. Bir görev ancak CI başarılı olduktan, onaylı merge tamamlandıktan, imzalı APK'nın paket/sürüm/imza/checksum doğrulaması yapıldıktan ve release bağlantısı kaydedildikten sonra **resolved** sayılır.
8. Loglarda token, parola, özel anahtar veya diğer sırlar bulunmaz. Kullanıcıya gösterilen olaylar redakte edilir ve görevle sınırlı tutulur.

### Görev yaşam döngüsü

```text
Yeni kayıt
  → Kuyrukta
  → Çalışıyor
  → Qoder ilerleme / dosya değişiklikleri / testler
  → Branch ve PR
  → CI kontrolleri
  → İnsan onayı ve merge
  → OIDC imzalı APK
  → APK doğrulaması + release bağlantısı
  → Çözüldü
```

Hata, iptal veya zaman aşımında görev sonucu ve redakte edilmiş hata olayı kaydedilir. Worker yeniden başlatıldığında yarım kalan görevler güvenli biçimde toparlanır; aynı isteğin tekrarı mükerrer görev oluşturmamalıdır.

### API ve Android entegrasyonu

- Temel API adresi: `https://tickets.dinceryuksek.com`
- Sağlık: `GET /v1/health`
- Hazır olma: `GET /v1/ready`
- Görev oluşturma/listeleme/detay/olaylar/yanıt/iptal işlemleri mevcut `/v1/tickets` REST uçları üzerinden yürütülür.
- Android olay yenileme aralığı: mevcut entegrasyonda 5 saniye.
- Hata notu ve tanılama JSON'u aynı görev oluşturma isteğinde birlikte gönderilir.

### Doğrulama ve güvenli yayın şartları

- API sağlık/hazır olma ve SQLite görev testleri.
- Ayrı Qoder kimliği, profil izinleri ve gerçek, zararsız headless model isteği.
- Qoder'ın görev dışı dosyalara ve sır saklanan dizinlere erişemediğinin kontrolü.
- Makine tarafından okunabilir, redakte edilmiş ilerleme/sonuç olayları; iptal, timeout ve worker restart testleri.
- GitHub App kurulumunun yalnızca `dincer552/tv-apk` için gerekli içerik ve PR izinlerine sahip olduğunun doğrulanması.
- PR CI sonuçları ve insan onaylı merge.
- Mevcut OIDC signer üzerinden imzalı APK; paket adı, sürüm, imza ve SHA-256 doğrulaması.
- Android'den görev oluşturma, listeleme, detay ve olayları okuma uçtan uca testi.

### Mevcut durum ve açık doğrulama noktaları

Aşağıdakiler son teknik denetimde gözlemlenen başlangıç durumudur; mimarinin tamamlandığı anlamına gelmez:

- REST/SQLite API ve Android görev merkezi entegrasyonu mevcut; API sağlık kontrolleri başarılı.
- API ve worker servisleri aktif olarak gözlemlendi.
- Mevcut merkezi OIDC imzalayıcı sağlık kontrolü başarılı; mevcut imzalama workflow'u korunmalıdır.
- Qoder CLI 1.1.111 kurulu; ancak ayrı kimlik/profil altında gerçek model isteği ve kimlik doğrulaması henüz kanıtlanmış değildir.
- API/worker/Qoder aynı Linux kimliğiyle çalıştığı için Qoder izolasyonu tamamlanmış sayılmaz.
- `/etc/tv-ticket-agent/` altında beklenen GitHub App kimlik dosyalarının mevcut olduğu doğrulanmamıştır. Yetkili, depo-sınırlı kurulum doğrulanmadan otomatik PR yayını hazır kabul edilmez.
- Bu engeller giderilene kadar görevler tamamlandı/çözüldü olarak işaretlenmemeli; imzalama altyapısı veya çalışan üretim servisleri riske atılmamalıdır.

**Güvenlik ilkesi:** Çalışan servisi koru, önce yedekle, en az yetkiyi uygula, her aşamayı test et ve yalnızca kanıtlanan sonucu başarılı olarak raporla.
