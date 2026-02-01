# WearOS TCP Client

Bu proje, Wear OS tabanlı akıllı saatler için geliştirilmiş, hafif ve amaca yönelik bir TCP İstemci (Client) uygulamasıdır. Belirlenen bir sunucuya soket üzerinden bağlanarak mesaj alışverişi sağlar.

## 📱 Özellikler

* **TCP Bağlantısı:** Belirtilen IP ve Port (Varsayılan: 5555) üzerinden sunucuya bağlanır.
* **Görsel Geri Bildirim:**
    * 🟢 **Yeşil Arka Plan:** Bağlantı başarılı ve aktif.
    * 🔴 **Kırmızı Arka Plan:** Bağlantı koptu veya hata oluştu.
* **Sesli Geri Bildirim:**
    * Bağlantı durum değişikliklerinde ve mesaj alındığında özel ses efektleri (Ding/Samsung sesleri) çalar.
* **Çift Yönlü İletişim:** Sunucudan gelen mesajları ekranda gösterir ve kullanıcı buton ile "OK" yanıtı gönderebilir.
* **Wear OS UI:** Yuvarlak ve kare ekranlı saatler için `BoxInsetLayout` ile uyumlu arayüz.

## 🛠 Teknik Detaylar

* **Dil:** Java
* **Platform:** Android / Wear OS
* **Min SDK:** 28 (Android 9.0)
* **Target SDK:** 33 (Android 13)
* **Mimari:** Event-driven Socket Communication
* **Kullanılan Teknolojiler:** ViewBinding, Android Socket API, MediaPlayer

## 🚀 Kurulum ve Çalıştırma

1.  Projeyi Android Studio ile klonlayın veya indirin.
2.  `TcpClient.java` dosyası içerisindeki `SERVER_IP` (eğer sabitse) alanını kendi sunucu IP adresinizle güncelleyin.
3.  Bir Wear OS emülatörü veya fiziksel bir saat bağlayın.
4.  Projeyi derleyin ve çalıştırın (`Run` > `app`).

> **Not:** Test etmek için bilgisayarınızda Netcat kullanarak basit bir TCP sunucusu açabilirsiniz:
> `nc -l 5555`

## ⚠️ Bilinen Kısıtlamalar

* Uygulama şu anda geliştirme aşamasındadır (Prototype).
* Ağ işlemleri için `StrictMode` kullanıldığından, yoğun ağ trafiğinde arayüzde anlık takılmalar olabilir. (Gelecek sürümde Coroutines ile düzeltilmesi planlanmaktadır).

## 📂 Proje Yapısı

* `MainActivity.java`: UI işlemleri, izinler ve ses yönetimi.
* `TcpClient.java`: Soket bağlantısı, veri okuma/yazma döngüsü.

## 📄 Lisans

Bu proje açık kaynaklıdır ve MIT lisansı altında dağıtılmaktadır.
