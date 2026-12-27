# WearOS TCP Client — Adaptive Communication Prototype

Mevcut Java/Wear OS TCP istemcisinden evrilen, platformdan bağımsız iletişim çekirdeği. Android Views ve mevcut uygulama kimliği korunur. Bu dal bir mühendislik prototipidir; üretime hazır ürün, sıfır kesinti veya exactly-once teslimat iddiası taşımaz.

## Yapı ve kapsam

- `app`: Wear OS arayüzü, kullanıcı onaylı ivmeölçer örnekleme ve Android yaşam döngüsü entegrasyonu.
- `communication`: Java 8 iletişim sözleşmeleri, TCP, UDP, WSS ve eşleştirilmiş DTLS adaptörleri, çerçeveleme, sürekli adaptif runtime, ölçüme dayalı seçim, sınırlı kurtarma ve mantıksal oturum geçişleri.
- `docs`: mimari kararlar, protokol araştırması, güvenlik sınırları ve doğrulama kayıtları.

| Yapılandırma | Güvenlik / teslimat | Karşı uç |
|---|---|---|
| Legacy TCP newline | Açıkça izin verilen güvensiz LAN/test; TCP sıralı bayt akışı | Mevcut satır protokolü, varsayılan port 5555 |
| Versioned TCP | TLS ile sunucu sertifikası ve host doğrulaması; açık metin yalnızca lab modu | CMW1 çerçeveleri ve oturum kontrol protokolü |
| Versioned UDP | Yalnızca güvensiz lab; best-effort, datagram boyutu en fazla 1200 bayt | CMW1 datagramları ve oturum kontrol protokolü |
| Secure WebSocket | TLS ve host doğrulaması, sıralı ikili mesajlar | `/cmw1` yolunda WSS ve CMW1 |
| Paired UDP | DTLS 1.2, cihaza özel anahtar, sıralama garantisi yok | Aynı portta TLS ile eşleştirme ve UDP ile DTLS |

Saatte **Paired UDP** seçip **Pair via TLS** düğmesine dokunun. Altı haneli kodu yalnızca kendi alıcınızda doğrulayın. Sonraki bağlantılarda aynı adres ve portu kullanın. [Alıcı sözleşmesi ve sertifika işlemleri](docs/SECURE-TRANSPORTS.md).

UDP, TCP'nin güvenilirliğini veya sıralamasını devralmaz. TLS, istemci kimlik doğrulaması/cihaz eşleştirme hizmeti değildir. QUIC, BLE, MQTT ve diğer araştırılan protokoller için adaptör uygulanmadı. Ayrıntılar: [protokol matrisi](docs/PROTOCOLS.md), [wire sözleşmesi](docs/WIRE.md), [güvenlik](docs/SECURITY.md).

## JVM doğrulaması

JDK 17 ile, Android SDK gerektirmeden çalıştırılabilir. İlk çalıştırmada betikler Bouncy Castle 1.87 bağımlılıklarını Maven Central üzerinden indirir ve SHA-256 değerlerini kontrol eder. `curl` ve `shasum` gerekir.

```sh
sh communication/run-checks.sh
sh app/run-mode-checks.sh
./gradlew :communication:check --no-daemon
./gradlew :communication:runtimeSoak --no-daemon
```

Script Java 8 API uyumuyla derler ve `*Checks` yürütülebilir testlerini çalıştırır. Gradle `check` aynı test sınıflarını açıkça çalıştırır; yalnızca `test` görevi bunların yerine geçmez. TLS testleri mevcut JDK `keytool` aracını ve geçici yerel sertifikaları kullanır. Testler loopback üzerinde çalışır; dış servise veya fiziksel saate bağlanmaz.

[JVM demo](docs/DEMO.md), gerçek TCP/UDP soketleriyle üretim oturum yöneticisini kullanır. Ölçülen değerler yalnızca çalıştırıldığı yerel senaryoya aittir; performans kazanımı ya da pil tasarrufu kanıtı değildir.

## Android derleme

Mevcut yapı: Java, AGP 9.5.3, Gradle 9.9.4, compile SDK 36, min SDK 28, target SDK 35. Derlemek için JDK 17 veya üstü, projeyi Android Studio'da açmak için Rabbit 2 (2026.2.2) veya daha yeni bir sürüm gerekir. SDK yolu yerel ortamda yapılandırıldıktan sonra:

```sh
./gradlew assembleDebug check
```

Bu komut APK'yı derler, lint'i ve bütün testleri çalıştırır; CI da aynı görevleri kullanır. Uygulama Wear OS emülatörlerinde (Android 11 ve 15) elle denendi. Fiziksel saat, güç tüketimi ve gerçek radyo geçişi doğrulanmadı; ayrıntılar [Android belgesinde](docs/ANDROID.md#verification). SDK yolu veya makineye özel ayarlar repoya eklenmez.

Legacy karşı uç denemesinde `nc -l 5555` kullanılabilir; bu komut dinleyici açar ve ortamınıza göre LAN'a açık olabilir. Yalnızca kendi yetkili test ağınızda kullanın. Legacy karşı uç versioned oturum protokolünü desteklemez. Repodaki JVM test alıcıları güvenlik amacıyla yalnızca loopback'e bağlanır.

## Teknik belgeler

- [İlk görev teslim raporu](docs/DELIVERY.md), [İkinci görev teslim raporu](docs/DELIVERY-II.md), [Android entegrasyonu ve sınırları](docs/ANDROID.md)
- [Sürekli runtime ve kurtarma](docs/RUNTIME.md)
- [Başlangıç analizi](docs/BASELINE.md) ve [ürün kapsamı](docs/PRODUCT.md)
- [Mimari kararlar](docs/ARCHITECTURE.md) ve [API sözleşmeleri](docs/CONTRACTS.md)
- [Ölçüm ve adaptif seçim](docs/INTELLIGENCE.md), [oturum/handover](docs/HANDOVER.md)
- [Test durumu](docs/TESTING.md), [bağımsız inceleme](docs/REVIEW.md), [yürütme kaydı](docs/EXECUTION.md)

## Lisans durumu

Önceki README MIT beyanı içeriyordu, ancak depoda bunu destekleyen LICENSE dosyası bulunamadı. Bu çalışma yeni bir lisans beyanı oluşturmaz. Ticari dağıtımdan önce kaynak kodu, mevcut ses/görsel varlıkları ve bağımlılıkların hakları/attribution gereksinimleri doğrulanmalıdır.
