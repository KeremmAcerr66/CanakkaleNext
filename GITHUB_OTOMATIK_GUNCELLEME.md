# GitHub ile Otomatik PDF Sefer Saatleri Güncelleme Kurulumu

Bu depo, **Çanakkale Belediyesi** (`https://ulasim.canakkale.bel.tr/rehber/hatlar-otobus-saatleri/`) sayfasındaki **Hafta İçi** ve **Hafta Sonu** sefer saatleri PDF'lerini **3 saatte bir otomatik kontrol eder**. Yeni PDF yüklendiğinde `data/timetables.json` ve `app/src/main/assets/timetables.json` dosyalarını günceller; `CanakkaleNext` uygulaması da APK güncellemesine gerek kalmadan arka planda yeni saatleri indirip gösterir.

## 3 Adımda Etkinleştirme

1. **Projeyi GitHub'a yükle** (`CanakkaleNext` adında **Public** bir repo açıp bu klasörü push et):
   ```powershell
   cd "C:\Users\Kerem\AndroidStudioProjects\CanakkaleNext"
   git init
   git branch -M main
   git add .
   git commit -m "Initial commit: CanakkaleNext"
   git remote add origin https://github.com/KULLANICI_ADIN/CanakkaleNext.git
   git push -u origin main
   ```

2. **Uygulamaya GitHub kullanıcı adını yaz:**
   `app/src/main/res/values/strings.xml` dosyasındaki şu satırda `KULLANICI_ADIN` yerine kendi GitHub kullanıcı adını yazıp APK'yı bir kez derle:
   ```xml
   <string name="timetables_remote_url" translatable="false">https://raw.githubusercontent.com/KULLANICI_ADIN/CanakkaleNext/main/data/timetables.json</string>
   ```

3. **GitHub Actions'ı kontrol et:**
   - GitHub reponda **Actions** sekmesine gir.
   - **Sefer Saatlerini Otomatik Güncelle** iş akışını göreceksin.
   - İstediğin zaman **Run workflow** tuşuna basıp anında da çalıştırabilirsin; normalde her 3 saatte bir kendiliğinden çalışır.
   - Yeni PDF geldiğinde dosya otomatik güncellenir; uygulama açıldığında (veya Sefer Saatleri sağ üstündeki `↻` butonuna basıldığında) yeni saatler telefona iner.
