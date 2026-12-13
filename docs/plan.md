# İsabet — Uygulama kısmı planı (Ubuntu 24.04, iki kişi + ajanlar)

Dec 13, 2026 · @Enes İbrahim Doğan

## 1. Özet

Bu plan, A'nın sekiz işini (ortam, kayıt aracı, T1/T3/T5, PC iskeleti, uyarılar ve ses, model takma, Android, demo) iki kişinin ve ajanlarının Enes'in Ubuntu 24.04 makinesinde aynı anda yürüteceği biçimde düzenler. Bugünün gerçekçi hedefi: ortak kurulum, sözleşmeler, kayıt aracı ve PC iskeletinin kayıtlı videoyla uçtan uca çalışması (§9).

Belgede iki rol var. **Kişi 1 = Enes**: makinenin sahibi; kamera, hoparlör ve telefon onun yanında. **Kişi 2 = SSH ile bağlanan arkadaş**. Komutlarda `kisi2` yazan yere arkadaşının kullanıcı adını yaz. \[Tahmin\] etiketi PDF'teki anlamıyla kullanılıyor: başlangıç önerisi, ölçünce güncellenir.

Üç ilke bütün kararları belirliyor:

1. **Önce ekransız çalışma.** Her parça kamera, hoparlör ve pencere olmadan, kayıtlı videoyla da çalışır. Benzetme: motoru önce tezgâhta denersin, direksiyonu sonra takarsın. Neden: SSH'tan bağlanan ajan kamerayı, hoparlörü ve ekranı kullanamaz; otomatik testler de ancak böyle çalışır.
2. **Önce sözleşme.** Parçalar arasındaki veri biçimleri ilk saatte yazılır. Benzetme: priz–fiş standardı; kim hangi cihazı yaparsa yapsın, fiş prize uyar. Böylece iki kişi birbirini beklemeden ilerler.
3. **Tek kaynak.** Eşikler, süreler, uyarı metinleri ve ses dosyaları `shared/` klasöründe tek kopya durur. PC ve Android aynı dosyayı okur; bu, PDF'teki "ortak kurallar dosyası" ilkesinin genişletilmiş hâli.

| Konu | Karar | Neden |
| --- | --- | --- |
| İşletim sistemi | Ubuntu 24.04 (PDF'te 22.04) | Mevcut makine. Önemli fark: hazır gelen Python 3.12 |
| Python ortamı | `uv` ile proje içi sanal ortam, Python 3.12, `uv.lock` kilit dosyası | Hızlı, sudo istemez, iki kişide birebir aynı sürümleri kurar |
| Docker | Uygulama kısmında yok | Kamera, ses, pencere ve USB'deki telefon Docker'da ek iş çıkarır. MindSpore imajını zaten B kuracak |
| MediaPipe | Yalnızca yeni "Tasks" arayüzü (`FaceLandmarker`) | Eski `mp.solutions` arayüzü 0.10.30 sürümünden itibaren paketten çıkarıldı; eski örnek kodlar çalışmaz |
| Erişim | Her kişiye ayrı Linux kullanıcısı ve SSH anahtarı; farklı ağdaysanız Tailscale | Ajanlar birbirinin dosyasını ezmez, parola dolaşmaz |
| Kod | Özel GitHub deposu, herkesin kendi kopyası, dal + PR, GitHub Actions ile otomatik kontrol | Çakışma az, hata erken yakalanır |
| Veri | `/srv/isabet-data`, yalnızca `isabet` grubu erişir; depoya asla girmez | KVKK ve PDF'teki "videolar depoya girmez" kuralı |
| Android | Android Studio (Enes, ekranlı) + komut satırı SDK, JDK 21 ve Gradle (ajanlar, ekransız) | Ajan da APK derleyip test edebilsin |
| Modeller | Arayüz + sahte model; gerçek model B'den "model kartı" ile gelir | B'yi beklemeden ilerlenir |

## 2. Ortam kararı: Docker yok, proje içi sanal ortam var

Uygulama kısmı Docker'sız kurulur: Python için `uv` ile proje içi sanal ortam, Android için doğrudan Android Studio ve SDK. Docker'ı B, MindSpore imajı için kuracak; o ayrı bir planın konusu.

Üç kavram:

- **Sanal ortam (virtual environment):** Projeye özel kütüphane klasörü (`app/.venv`). Benzetme: her projenin kendi alet çantası; birinde çekici değiştirmek diğerini bozmaz.
- **uv:** Python'u ve kütüphaneleri kuran hızlı araç. Ürettiği `uv.lock` dosyası bir alışveriş fişi gibidir: hangi kütüphanenin tam hangi sürümü kurulduysa yazar. İkinci kişi aynı fişle birebir aynısını kurar.
- **Docker:** Programı, işletim sisteminin parçalarıyla birlikte kapalı bir kutuda (konteyner) çalıştırır. Benzetme: taşınabilir mutfak; içi tam, ama dışarıdaki ocağa bağlamak için ayrıca boru çekmek gerekir.

Uygulama kısmının "ocakları" kamera, hoparlör, ekran ve telefondur. Docker'da her biri için ayrı bağlantı kurmak gerekir:

| Gereken | Sanal ortamda | Docker'da |
| --- | --- | --- |
| Webcam | `/dev/video0` doğrudan açılır | Cihazı konteynere ayrıca bağlamak gerekir |
| Hoparlör | Masaüstünün ses sistemi (PipeWire) hazır | Ses soketini içeri bağlamak gerekir |
| Önizleme penceresi | Hazır | Ekran soketini bağlamak ve izin vermek gerekir |
| USB'deki telefon (adb) | Hazır | USB cihazını konteynere geçirmek gerekir |
| Sürümleri sabitlemek | `uv.lock` | Dockerfile |

Sürüm sabitlemeyi `uv.lock` zaten sağladığı için Docker bu kısma fayda değil, yalnızca ek iş getirir. Docker kurulduğunda bir uyarı: `docker` grubuna eklenen kullanıcı fiilen root yetkisi kazanır. Ajan çalışan hesapları bu gruba eklemeden önce iyi düşünün.

PDF'te Miniconda vardı; uygulama ortamında `uv` seçilmesinin dört nedeni var:

1. Ubuntu 24.04'te sistem Python'una `pip install` yapmak "externally-managed-environment" hatası verir. Bu bir korumadır; çözüm sanal ortamdır.
2. `uv`, her git çalışma kopyasına kendi `.venv`'ini kurar. Ortak önbellek sayesinde bu saniyeler sürer; paralel çalışan ajanlar için önemli (§7).
3. Python sürümünü gerekirse kendisi indirir ve `.python-version` dosyasına sabitler. Kimse sistem Python'una dokunmaz.
4. PDF'in istediği `requirements.txt` yine üretilir: `uv export --format requirements-txt > requirements.txt`.

PDF'teki `isabet-app` ortamı bu plandaki `app/` projesidir. `isabet-ms` ve `isabet-yolo` B'nin ortamlarıdır ve bu plana girmez.

| Konu | PDF | Bu plan | Neden |
| --- | --- | --- | --- |
| Ubuntu | 22.04 | 24.04 | Mevcut makine |
| Uygulama ortamının Python'u | 3.10, Miniconda | 3.12, uv | 24.04'ün Python'u 3.12; MediaPipe 3.12'yi destekliyor |
| Faz 0 geçiş koşulu | MediaPipe webcam örneği herkesin bilgisayarında çalışıyor | Enes'te canlı webcam testi; Kişi 2'de SSH üzerinden video dosyası testi | Herkes aynı makinede çalışıyor |
| Windows ve WSL notları | Var | Şimdilik yok | Herkes Ubuntu'da. Windows sürümü gerekirse ONNX Runtime yolu açık kalır |
| MediaPipe örnek kodları | Belirtilmemiş | Yalnızca Tasks API | `mp.solutions` 0.10.30'dan itibaren kaldırıldı |

## 3. Makine kurulumu (Enes, bir kez, sudo ile)

Bu bölümdeki her şey Enes'in hesabında, `sudo` ile ve bir kez yapılır. Kişi 2 ve ajanlar `sudo` kullanmaz; sistem paketi gerekirse Enes'e söylerler.

| Ne | Ne işe yarar | Kim, nasıl |
| --- | --- | --- |
| `openssh-server` | Kişi 2'nin makineye bağlanması | Enes, apt |
| `tmux` | SSH kopsa da terminal oturumu ve içindeki ajan çalışmaya devam eder | Enes, apt |
| `git`, `gh` | Kod sürüm takibi; `gh` GitHub'a terminalden giriş aracı | Enes, apt |
| `make`, `curl`, `unzip` | Kısa komutlar (Makefile), indirme, zip açma | Enes, apt |
| `ffmpeg` | Video dönüştürme; tarayıcıda izlenecek H.264 çıktı; yedek kayıt yolu | Enes, apt |
| `v4l-utils` | Kameranın desteklediği çözünürlük ve fps'i görmek (`v4l2-ctl`) | Enes, apt |
| `libportaudio2` | Python'dan hoparlöre ses; `sounddevice` kütüphanesi bunu kullanır | Enes, apt |
| `acl` | Ortak veri klasöründe grup izinlerini kalıcı yapmak | Enes, apt |
| `openjdk-21-jdk-headless` | Android projesini komut satırından derlemek (Gradle) | Enes, apt |
| `android-sdk-platform-tools-common` | Telefonu USB'den tanıyan izin kuralları (udev kuralı: Linux'a "bu USB cihazına normal kullanıcı da erişebilir" diyen kural) | Enes, apt |
| `uv` | Python ve kütüphaneler | Herkes kendi hesabına, sudo'suz (§4) |
| Android Studio | Android ekranlarını tasarlamak, hata ayıklamak | Enes (§4) |
| Android komut satırı araçları | Ajanın ekransız derleme yapması | Kişi 2 kendi hesabına (§4) |
| Tailscale | Farklı ağdan güvenli bağlantı; yalnızca gerekiyorsa | Enes ve Kişi 2 |
| `scrcpy`, `obs-studio` | Telefon ekranını PC'ye yansıtıp kaydetmek; demo ekran kaydı | Enes, apt, demo fazında |
| Bugün kurulmayacaklar | Docker, Huawei Cloud araçları, MindSpore | B'nin planına kaldı |

### Adım 1 — Paketler

```bash
sudo apt update && sudo apt upgrade -y
sudo apt install -y openssh-server tmux git gh make curl unzip ffmpeg \
  v4l-utils libportaudio2 acl openjdk-21-jdk-headless android-sdk-platform-tools-common
```

### Adım 2 — Kişi 2'nin hesabı ve ortak grup

```bash
sudo groupadd isabet
sudo usermod -aG isabet "$USER"     # Enes'i gruba ekler
sudo adduser kisi2                   # parola sorar; bu parola SSH'ta kullanılmayacak
sudo usermod -aG isabet kisi2
```

İki şey bilerek yapılmıyor. `kisi2`, `sudo` grubuna eklenmez; böylece ajanı sistemi bozamaz. `video` grubuna da eklenmez; böylece uzaktan kamera açılamaz (kamera tek ve Enes'te). Grup üyeliği yeni oturumda geçerli olur: Enes bir kez çıkış yapıp yeniden girmeli.

### Adım 3 — SSH anahtarı

SSH anahtarı bir kilit–anahtar çiftidir. Genel anahtar (`.pub`) kilittir ve makineye takılır; özel anahtar sahibinin cebinde kalır, kimseye gönderilmez.

Kişi 2, kendi bilgisayarında (Linux/macOS terminali ya da Windows PowerShell):

```bash
ssh-keygen -t ed25519 -C "kisi2-laptop"
# ~/.ssh/id_ed25519.pub dosyasındaki TEK satırı Enes'e gönder
```

Enes, kendi makinesinde:

```bash
sudo install -d -m 700 -o kisi2 -g kisi2 /home/kisi2/.ssh
echo 'ssh-ed25519 AAAA...kisi2-nin-tek-satiri... kisi2-laptop' | sudo tee -a /home/kisi2/.ssh/authorized_keys >/dev/null
sudo chown kisi2:kisi2 /home/kisi2/.ssh/authorized_keys
sudo chmod 600 /home/kisi2/.ssh/authorized_keys
hostname -I    # aynı ağdaysanız ilk IP, Kişi 2'nin bağlanacağı adres
```

Kişi 2 dener: `ssh kisi2@<adres>`. Parola sormadan girmesi gerekir.

### Adım 4 — Parolayla girişi kapat (anahtarla giriş çalıştıktan sonra)

```bash
echo "PasswordAuthentication no" | sudo tee /etc/ssh/sshd_config.d/10-isabet.conf
sudo sshd -t && sudo systemctl restart ssh
ssh -o PubkeyAuthentication=no kisi2@localhost   # beklenen: Permission denied (publickey)
```

`sshd -t` ayar dosyasını sınar; hata varsa yeniden başlatma hiç yapılmaz. Ubuntu 24.04'te SSH "soket etkinleştirme" ile çalışır, yani bağlantı gelince başlar. Port değiştirmek ayrıca `systemctl daemon-reload` ister; bu planda port değişmiyor.

### Adım 5 — Farklı ağdaysanız: Tailscale

Tailscale, iki bilgisayar arasında şifreli özel bir ağ kurar; modemde port açmak gerekmez. Benzetme: iki ev arasına kendi özel tünelini kazmak.

```bash
curl -fsSL https://tailscale.com/install.sh | sh
sudo tailscale up
```

Sonra Tailscale yönetim panelinde makineyi Kişi 2'nin hesabıyla paylaş (Share). Kişi 2, Tailscale'i kendi bilgisayarına kurup daveti kabul eder ve `ssh kisi2@<makinenin-tailscale-adı>` ile bağlanır. Aynı Wi-Fi'deyseniz bu adımı atlayın.

### Adım 6 — Ortak veri klasörü

```bash
sudo mkdir -p /srv/isabet-data/{raw,feasibility,derived,models,demo}
sudo chown -R root:isabet /srv/isabet-data
sudo find /srv/isabet-data -type d -exec chmod 2770 {} +
sudo setfacl -R -m g:isabet:rwX,d:g:isabet:rwX /srv/isabet-data
```

- `770`: sahip ve grup her şeyi yapar, başkaları hiçbir şey göremez. Yüz videoları hassas veri olduğu için böyle.
- Baştaki `2` (setgid): klasöre konan her dosya kendiliğinden `isabet` grubuna ait olur.
- `d:` ile başlayan varsayılan izin (ACL): sonradan oluşan dosyalar da grup için yazılabilir olur. Kimin hangi ayarla dosya yarattığı fark etmez.

Alt klasörler: `raw/` ham kayıtlar, `feasibility/` T1 ve T3 kayıtları, `derived/` işlenmiş çıktılar (kare günlükleri, işaretli videolar), `models/` model dosyaları, `demo/` demo yedekleri. Boş yeri `df -h /srv` ile kontrol et; ne kadar yer gerektiği §11'de adım adım hesaplı.

### Adım 7 — Kamerayı ve hoparlörü tanı

```bash
v4l2-ctl --list-devices
v4l2-ctl -d /dev/video0 --list-formats-ext    # MJPG altında 1920x1080 ve 60 fps var mı?
speaker-test -t wav -c 2 -l 1                 # hoparlörden ses geliyor mu?
```

Bir USB kamera birden çok `/dev/videoN` oluşturabilir; görüntü veren çoğunlukla ilkidir, diğeri meta veri içindir. 1080p'de 60 fps yalnızca MJPG biçiminde listeleniyorsa kayıt aracı MJPG isteyecek (§8).

## 4. Kişisel kurulum (herkes kendi hesabında, sudo'suz)

Enes ve Kişi 2 aşağıdaki adımları kendi hesaplarında ayrı ayrı yapar; hiçbir adım `sudo` istemez. Adım 3'teki `make` komutları, depo iskeleti kurulduktan sonra (§9, Blok 0) çalışır.

### Adım 1 — Git kimliği ve GitHub girişi

```bash
git config --global user.name "Ad Soyad"
git config --global user.email "github-e-postan@ornek.com"
gh auth login        # GitHub.com → HTTPS → Login with a web browser
gh auth setup-git
```

`gh auth login` SSH üzerinden de çalışır: ekrana bir kod ve bir adres yazar. Adresi kendi bilgisayarının tarayıcısında açıp kodu girersin.

### Adım 2 — uv

```bash
curl -LsSf https://astral.sh/uv/install.sh | sh
source "$HOME/.local/bin/env"      # ya da terminali kapatıp aç
uv --version
```

### Adım 3 — Depoyu al ve kur

**Sıra önemli:** Bu adım, depoda iskelet olduktan sonra çalışır. Depo boşken `make` hiçbir şey bulamaz. İskeleti Kişi 2 (Sadık), Blok 0'da kurar ve gönderir (§9); Enes ancak ondan sonra depoyu alır. İlk gün `make setup` bilerek bir kez durur: model dosyası iner, ama `MODEL_SHA256` henüz boş olduğu için kontrol başarısız olur. `sha256sum` çıktısı Makefile'a yazılınca geçer. `make doctor` ise `isabet doctor` alt komutu yazılana kadar çalışmaz; Sadık'ın ajanı bunu Blok 0'da en basit hâliyle yazar.

```bash
gh repo clone <github-kullanicisi>/isabet ~/isabet
cd ~/isabet
make setup     # Python 3.12 + kütüphaneler + pre-commit kancaları + MediaPipe model dosyası
make doctor    # eksik olanı tek tek söyler
```

`make setup` arka planda `uv sync --locked` çalıştırır: `uv.lock`'taki sürümlerin aynısını `app/.venv` klasörüne kurar. Python 3.12'yi `uv` bulur (Ubuntu 24.04'te zaten var) ya da gerekirse kendisi indirir; sistem Python'una hiçbir paket kurulmaz.

### Adım 4 — tmux ve ajan

tmux, terminal için bir park yeridir: SSH bağlantısı kopsa bile içindeki program çalışmaya devam eder, geri dönüp kaldığın yerden alırsın.

```bash
tmux new -s isabet       # ilk açılış
# Ctrl-b, ardından d → oturumdan çık (program çalışmaya devam eder)
tmux attach -t isabet    # geri dön
```

Ajanı bu tmux oturumunun içinde, depo klasöründe başlat. Ajan makinedeki dosya ve araçlarla çalışır; kurallarını depodaki `AGENTS.md`'den okur (§7). VS Code kullanan, "Remote - SSH" eklentisiyle aynı klasöre bağlanabilir.

### Adım 5 — Android araçları (Android fazında; bugün şart değil)

**Enes, ekranlı çalışma için Android Studio kurar.** developer.android.com/studio sayfasından Linux `.tar.gz` dosyasını indirir, ev klasörüne açar (`tar -xzf android-studio-*-linux.tar.gz -C ~`) ve `~/android-studio/bin/studio.sh` ile başlatır; sudo gerekmez. İlk açılışta SDK `~/Android/Sdk` altına kurulur. Android projesinin ilk iskeleti de burada, "New Project" sihirbazıyla oluşturulur.

**Kişi 2 ve ajanlar, ekransız derleme için komut satırı araçlarını kurar.** Aynı sayfadaki "Command line tools only" bölümünden Linux zip bağlantısını kopyala:

```bash
mkdir -p ~/Android/Sdk && cd ~/Android/Sdk
curl -LO <sayfadaki-commandlinetools-linux-zip-baglantisi>
unzip commandlinetools-linux-*_latest.zip     # cmdline-tools/ klasörü çıkar
mv cmdline-tools latest && mkdir cmdline-tools && mv latest cmdline-tools/
cat >> ~/.bashrc <<'EOF'
export ANDROID_HOME=$HOME/Android/Sdk
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH
export ANDROID_ADB_SERVER_PORT=5038
EOF
source ~/.bashrc
yes | sdkmanager --licenses
sdkmanager "platform-tools"
```

- `mv` satırı bir tuhaflığı düzeltir: araçlar `cmdline-tools/latest/` altında durmazsa `sdkmanager` çalışmaz.
- Lisanslar kabul edildikten sonra Gradle, eksik SDK parçalarını (platform, build-tools) derleme sırasında kendisi indirir.
- Android Gradle eklentisinin 9.x sürümleri en az JDK 17 ister; JDK 21 bu şartı karşılar. Android Studio'da da "Gradle JDK" ayarını aynı JDK 21'e ayarla ki iki ortam aynı derlesin.
- `ANDROID_ADB_SERVER_PORT=5038` satırı yalnızca Kişi 2'nin hesabına yazılır. Aynı makinede iki kullanıcının `adb` sunucusu aynı portu (5037) paylaşırsa birbirini kapatıp telefon bağlantısını koparabilir.

Telefonla test Enes'in işidir: telefon USB ile onun makinesine takılıdır (`adb devices` ile görünür). Kişi 2 APK'yı derler, Enes kurar. Telefon aynı ağdaysa Kişi 2, Android 11 ve sonrasındaki "Kablosuz hata ayıklama" ile `adb pair` ve `adb connect` kullanarak da bağlanabilir.

## 5. Depo yapısı ve mimari

Tek depo kullanılır: PC uygulaması, Android uygulaması ve ikisinin ortak okuduğu `shared/` klasörü aynı yerde durur. Ağaç, PDF'teki `app/ mobile/ models/ tools/ docs/` düzenini korur; yalnızca `shared/` eklenir. Sağdaki K1/K2 işaretleri klasörün sahibini gösterir (§7).

```text
isabet/
├── AGENTS.md               ajan kuralları (§7)
├── CLAUDE.md               tek satır: @AGENTS.md (Claude Code kullanan için)
├── README.md
├── Makefile                tek giriş noktası: make setup / check / run-file ... (§10)
├── .gitignore  .pre-commit-config.yaml  .github/workflows/ci.yml
├── shared/                 PC ve Android'in ortak okuduğu tek kaynak (ortak; PR + iki onay)
│   ├── contracts/          JSON şemaları: rules, alerts, model_card, frame_log, session_result, scenario
│   ├── rules/rules.json    eşikler ve süreler (ilk sürümü A yazar, ayarını B yapar)
│   ├── alerts/alerts.json  uyarı kataloğu: kimlik, metin, ses dosyası, öncelik, bekleme
│   ├── audio/tr/*.wav      önceden kaydedilmiş Türkçe uyarılar
│   └── fixtures/scenarios/ sentetik senaryolar (görüntü yok, kişi verisi yok)
├── app/                    PC uygulaması = PDF'teki "isabet-app" ortamı (uv projesi)
│   ├── pyproject.toml  uv.lock  .python-version
│   ├── src/isabet/
│   │   ├── contracts.py    Python arayüzleri ve veri sınıfları (ortak)
│   │   ├── io/             kamera, video dosyası, ses çıkışı, pencere, video yazıcı (K1)
│   │   ├── record/         kayıt aracı (K1)
│   │   ├── perception/     MediaPipe FaceLandmarker sarmalayıcısı (K2)
│   │   ├── measures/       EAR, kırpma, baş açısı, iris ölçeği, mesafe (K2)
│   │   ├── infer/          model çalıştırıcılar ve sahte modeller (K2)
│   │   ├── events/         olay dedektörü arayüzü + geçici taklit (arayüz A, kurallar B)
│   │   ├── guidance/       durum makinesi ve uyarı yöneticisi (K2)
│   │   ├── pipeline.py     hepsini birleştiren döngü (K1 + K2)
│   │   └── cli.py          isabet record | run | doctor | t1-report ...
│   └── tests/
├── mobile/                 Android (Gradle projesi)
│   ├── core/               saf Kotlin: ölçümler, durum makinesi, kurallar; JVM'de test edilir (K2)
│   └── app/                CameraX, MediaPipe, sensörler, ekranlar, ses (K1)
├── models/                 B'nin eğitim kodu (bugün boş)
├── tools/                  betikler: t1_report, frame_stepper, fps_check, make_audio
└── docs/                   kararlar, fizibilite raporları (T1, T3, T5), günlükler
```

Uygulamadaki model klasörünün adı bilerek `infer/` seçildi; üst düzeydeki B'ye ait `models/` ile karışmasın.

### İşlem zinciri

&#91;embedded content: PC işlem zinciri · 8 parça\]

Vurgulu üç uç (kaynak, modeller, ses) canlıda ve testte farklı parçalarla değiştirilir; aradaki zincir hiç değişmez. Durum makinesi kurulum uyarıları için ölçümleri de doğrudan okur.

### Dış bağlantılar takılıp çıkarılabilir uçlardır

Zincirin içi hep aynıdır; yalnızca dış uçlar değişir. Benzetme: aynı müzik seti, kulaklığa da hoparlöre de bağlanır. Ajanlar, testler ve CI her zaman sağdaki sütunu kullanır.

| Uç | Canlı (makinedeki insan) | Ekransız (ajan, test, CI) |
| --- | --- | --- |
| Görüntü kaynağı | Kamera: `--source camera` | Video dosyası: `--source file --video <yol>` |
| Ses | Hoparlör: `--audio speaker` | Günlük: `--audio log` (çalınacak uyarı yazıya dökülür) |
| Görüntü çıkışı | Pencere: `--show` | İşaretli video: `--out-video <yol>` |
| Model 2 ve 3 | Gerçek model ya da renkli etiket taklidi | Senaryodan okunan sahte çıktı |

### Canlı ve kayıttan oynatma aynı yoldan geçer

PC'de MediaPipe her iki durumda da VIDEO modunda çalışır: kareler zaman damgasıyla sırayla işlenir. Google'ın belgesi bu modu kare atlamayan, eşzamanlı çalışma olarak tanımlar ve web'deki canlı kamera örneğini de bu modla kurar. Sonuç: aynı video iki kez işlenince aynı uyarılar çıkar; bu hem test hem demo yedeği için gerekli.

Android'de canlı akış LIVE\_STREAM moduyla çalışır. PC ile Android'in aynı kararı verdiği, görüntü katmanında değil mantık katmanında (ölçüm → uyarı) sınanır (§10).

## 6. Sözleşmeler: dosya biçimleri ve arayüzler

Sözleşme, iki parçanın birbirine ne vereceğini önceden yazan anlaşmadır. Bugünün ilk ortak işi bu dosyaların ilk sürümlerini yazmak; sonra herkes kendi tarafını bunlara göre geliştirir ve kimse kimseyi beklemez.

Her JSON dosyasının bir JSON Schema'sı (`shared/contracts/` altında) olur. JSON Schema, dosyanın boş form şablonudur: hangi alan zorunlu, hangi tipte, hangi aralıkta. Doldurulan dosya şablona uymazsa otomatik kontrol (pre-commit ve CI, §10) reddeder.

| Dosya | Kim yazar → kim okur | İçerik | Ne zaman değişir |
| --- | --- | --- | --- |
| `shared/rules/rules.json` | İlk sürümü A, ayarını B yapar; PC ve Android okur | Eşikler ve süreler | B kuralları ayarladıkça, PR ile |
| `shared/alerts/alerts.json` | A yazar; PC ve Android okur | Uyarı kimliği, metni, ses dosyası, önceliği, bekleme süreleri | Uyarı eklenince |
| `model_card.json` | B yazar, A okur | Her model dosyasının yanında: girdi, çıktı, sürüm, sha256 | Her yeni model sürümünde |
| `frames.jsonl` | A yazar, B'nin değerlendirme aracı okur | Her kare için bir satır: zaman, ölçümler, model çıktıları, durum, uyarılar | Uygulama sürümüyle |
| `result.json` | A yazar; değerlendirme aracı ve bulut servisi okur | Oturum sonucu (PDF Faz 6'daki alanlar) ve sürümler | Uygulama sürümüyle |
| `scenario.json` | A (iki kişi) | Ölçüm zaman serisi + beklenen uyarılar ve sonuç | Test eklendikçe |
| `isabet` komutu | A yazar, B kullanır | `isabet run --source file --video <yol> --out-dir <klasör>` | Uygulama sürümüyle |

### rules.json ilk değerleri ve nereden geldikleri

| Alan | İlk değer | Nereden |
| --- | --- | --- |
| `timers_s.close_eye` | 120 | PDF Faz 3: göz kapalı tutma varsayılanı 2 dakika, ayarlanabilir |
| `timers_s.second_drug_wait` | 300 | PDF Faz 3: ikinci ilaç için 5 dakika |
| `measures.iris_diameter_mm` | 11.7 | PDF Faz 3: ortalama iris çapı |
| `camera.min_fps_phone` | 15 | PDF hedefi: telefonda saniyede 15 kareden hızlı \[Tahmin\] |
| `alerts.max_latency_ms` | 500 | PDF hedefi: uyarı gecikmesi yarım saniyenin altında \[Tahmin\] |
| `ear.closed_ratio` | 0.6 | Yer tutucu \[Tahmin\]: EAR, kişinin açık göz değerinin %60'ının altına inince "kapalı" |
| `head_pitch_deg.min` / `max` | 20 / 60 | Yer tutucu \[Tahmin\]; T1 sonucu belirler |
| `distance_mm.min` / `max` | 250 / 600 | Yer tutucu \[Tahmin\]; T3 sonucu belirler |
| `aim.tip_over_eye_tolerance_mm` | 5 | Yer tutucu \[Tahmin\]; B kayıtlı videolarla ayarlar |
| `alerts.default_cooldown_s` | 4 | Yer tutucu \[Tahmin\]: aynı uyarı 4 saniye içinde yeniden çalmaz |
| `alerts.default_min_persist_ms` | 300 | Yer tutucu \[Tahmin\]: durum 0,3 saniye sürmeden uyarı çalmaz |
| `safety.redrop_prompt_enabled` | false | PDF güvenlik kuralı: ilk sürümde "bir damla daha damlat" uyarısı yok |

Bekleme süresi ile gecikme hedefi birbirine bağlıdır: 0,5 saniyelik hedef, bu 0,3 saniyelik beklemeyi de kapsar. Bu yüzden acil uyarılar (uç göze çok yakın) kendi `min_persist_ms` değerini alır, ör. 100 ms \[Tahmin\]; hesap §11'de.

### Örnek kayıtlar

`alerts.json`'dan iki satır. Ayarlanabilir süreler ses metnine yazılmaz; yoksa süre 3 dakikaya çıkınca kayıtlı ses "iki dakika" demeye devam eder.

```json
{"id": "UC_COK_YAKIN", "phase": "nisan", "text": "Şişenin ucu gözüne çok yakın. Biraz uzaklaştır.",
 "audio": "tr/uc_cok_yakin.wav", "priority": 90, "cooldown_s": 2, "min_persist_ms": 100}
{"id": "GOZU_YAVASCA_KAPAT", "phase": "damla_sonrasi", "text": "Gözünü yavaşça kapat. Süre bitince haber vereceğim.",
 "audio": "tr/gozu_yavasca_kapat.wav", "priority": 60, "cooldown_s": 0, "min_persist_ms": 0}
```

`frames.jsonl`'dan bir satır (her kare bir satır). Sayılar §11'deki örnekle tutarlı: iris 41 piksel ise ölçek 11,7 / 41 = 0,285 mm/piksel ve mesafe 1371 × 11,7 / 41 ≈ 391 mm.

```json
{"t_ms": 1533, "i": 92, "face": true, "ear_l": 0.29, "ear_r": 0.31, "blink": false,
 "pitch_deg": 34.2, "yaw_deg": -3.1, "roll_deg": 1.0, "iris_px": 41.0, "mm_per_px": 0.285, "dist_mm": 391,
 "tip": {"x": 812, "y": 455, "score": 0.81}, "p_drop": null, "events": [], "state": "NISAN",
 "alerts": ["UC_GOZUN_USTUNDE_DEGIL"]}
```

`result.json`: PDF Faz 6'daki alanlar; ad ve soyad yok. `decision` alanı "evet", "hayir" ya da "emin\_degil" olur.

```json
{"schema_version": 1, "started_at": "2026-12-13T14:05:00+03:00", "eye": "sol",
 "entered_eye": {"p": 0.82, "decision": "evet"}, "tip_contact": false, "drop_count": 1, "eye_closed_s": 118,
 "app_version": "0.1.0", "rules_version": "0.1.0", "models": {"tip_detector": "fake-marker"}}
```

`model_card.json` (değerler örnektir; gerçeğini B yazar). `mindspore_lite_version` alanı zorunludur: B'nin dönüştürücü sürümü ile Android'deki MindSpore Lite sürümü aynı olmalı.

```json
{"schema_version": 1, "model": "tip_detector", "model_no": 2, "version": "0.1.0",
 "files": {"ms": "tip_detector-0.1.0.ms", "onnx": "tip_detector-0.1.0.onnx"}, "sha256": {"ms": "...", "onnx": "..."},
 "mindspore_lite_version": "<B'nin dönüştürücü sürümü>",
 "input": {"shape": [1, 3, 320, 320], "dtype": "float32", "layout": "NCHW", "color": "RGB", "range": [0, 1], "resize": "letterbox"},
 "output": {"format": "xyxy_score_class", "classes": ["sise", "uc"], "coords": "input_pixels"},
 "postprocess": {"score_min": 0.25, "nms_iou": 0.5}}
```

### Python arayüzleri (`app/src/isabet/contracts.py`)

Arayüz (Protocol), bir parçanın "ne yapabildiğini" söyler, "nasıl yaptığını" söylemez. Gerçek model de sahte model de aynı arayüzü taşır; zincir hangisinin takıldığını bilmez.

```python
from dataclasses import dataclass
from typing import Iterator, Protocol

import numpy as np


@dataclass(frozen=True)
class Frame:
    idx: int
    t_ms: int          # monoton artan zaman
    bgr: np.ndarray    # OpenCV görüntüsü (BGR sırası)


@dataclass(frozen=True)
class Box:
    x1: float
    y1: float
    x2: float
    y2: float
    score: float
    cls: str           # "sise" ya da "uc"


class FrameSource(Protocol):
    def frames(self) -> Iterator[Frame]: ...


class AudioSink(Protocol):
    def play(self, alert_id: str) -> None: ...


class TipDetector(Protocol):       # Model 2 ya da sahtesi
    def detect(self, frame: Frame) -> list[Box]: ...


class DropClassifier(Protocol):    # Model 3 ya da sahtesi
    def p_drop(self, frame: Frame, tip: Box) -> float: ...


class EventDetector(Protocol):     # B'nin olay kuralları ya da taklidi
    def update(self, measures: "FrameMeasures", tip: Box | None,
               p_drop: float | None) -> list["Event"]: ...
```

### A ile B arasındaki teslimler

B'nin değerlendirme aracı A'nın kare günlüğünü ve sonuç dosyasını okur; bu yüzden tabloda A'dan B'ye ikinci bir teslim var.

| Kim → kime | Ne | Biçim ve yer | Ne zaman |
| --- | --- | --- | --- |
| A → B | Kayıt aracı ve kayıtlı videolar | `isabet record`; `/srv/isabet-data/raw/P07_S2_T05.*` | Veri toplama başında |
| A → B | Kare günlüğü ve oturum sonucu | `frames.jsonl`, `result.json`, `isabet run` komutu | PC iskeleti bitince |
| B → A | Model dosyaları ve "ne alır, ne verir" açıklaması | `.ms` / `.onnx` + `model_card.json`; OBS'de `manifest.json` | Her yeni model sürümünde |
| B → A | Kural ve eşik dosyası | `shared/rules/rules.json`, şemaya uygun, PR ile | Kurallar her güncellendiğinde |
| B → A | Bulut servisinin adresi ve kullanımı | OpenAPI belgesi (servisin adreslerini ve ne alıp verdiğini yazan standart belge) | Android'e bulut eklenirken |

## 7. Paralel çalışma düzeni ve ajan kuralları

Çakışmayı üç kural önler: herkes kendi kullanıcısında, kendi kopyasında çalışır; her klasörün tek sahibi vardır; kamera, hoparlör ve telefon yalnızca makinenin başındaki insanındır.

### Kopyalar, dallar, worktree

- **Kopya:** Herkes depoyu kendi ev klasörüne alır (`~/isabet`). Kimse başkasının klasöründe çalışmaz.
- **Dal (branch):** Ana koddan ayrılan kendi çalışma hattın. İş bitince PR (birleştirme isteği) ile ana dala (`main`) döner. Adlar: `feat/kayit-araci`, `feat/olcumler`, `fix/...`, `docs/...`.
- **Commit mesajı:** Başına türünü yazan kısa mesaj, örneğin `feat(record): gerçek fps raporu`. Geçmişi okumak ve sürüm notu çıkarmak kolaylaşır.
- **PR:** Küçük tutulur (yarım günden kısa iş). CI yeşil olmadan birleşmez, diğer kişi göz atar, tek commit'e indirilerek (squash) birleşir.
- **Güncel kalmak:** Her sabah ve her PR öncesi `git fetch && git rebase origin/main`.
- **main koruması:** GitHub'ın "protected branch" özelliği özel depolarda ücretsiz planda yok; GitHub Pro'da var. Öğrenci paketiyle Pro'nuz varsa açın; yoksa kural AGENTS.md'de yazılı kalır.

Bir kişi aynı anda iki ajan çalıştıracaksa git worktree kullanır. Worktree, aynı deponun ikinci çalışma masasıdır: ayrı klasör, ayrı dal, ortak geçmiş.

```bash
git worktree add ../isabet-wt/kayit -b feat/kayit-araci
cd ../isabet-wt/kayit && make setup      # her çalışma masasının kendi .venv'i olur
# iş bitince, ana kopyaya dönüp:
git worktree remove ../isabet-wt/kayit
```

### Sahiplik tablosu

| Klasör ya da dosya | Sahibi | Değiştirmek için |
| --- | --- | --- |
| `shared/` (şemalar, rules, alerts, senaryolar) ve `contracts.py` | Ortak | PR + iki kişinin onayı; şema, Python ve Kotlin aynı PR'da |
| `app/src/isabet/io/`, `record/` | K1 (Enes) | K2 not bırakır |
| `perception/`, `measures/`, `infer/`, `guidance/`, `events/` (arayüz) | K2 | K1 not bırakır |
| `pipeline.py`, `cli.py` | K1 + K2 | Küçük PR, önce haber ver |
| `mobile/app/` | K1 | K2 not bırakır |
| `mobile/core/` | K2 | K1 not bırakır |
| `Makefile`, `.github/`, `.pre-commit-config.yaml` | K2 | PR |
| `tools/`, `docs/` | Yazan kişi | Serbest |

### Tek olan kaynaklar

| Kaynak | Kim kullanır | Ajanlar ne yapar |
| --- | --- | --- |
| Webcam | Yalnızca Enes, makinenin başında | Kayıtlı videoyla çalışır; `kisi2` zaten `video` grubunda değil |
| Hoparlör | Enes'in masaüstü oturumu | `--audio log` kullanır |
| Ekran | Enes | `--out-video` ile dosyaya yazar |
| Telefon (USB) | Enes | APK derler, kurulumu Enes yapar |
| İşlemci | İkisi | Onlarca videoyu işleyen uzun işleri aynı anda değil, sırayla başlatır |

Uzaktaki kişi işaretli videoyu iki yoldan izler. Birincisi dosyayı kendi bilgisayarına almaktır: `scp kisi2@<makine>:/srv/isabet-data/derived/ornek.mp4 .`. İkincisi tarayıcıdan bakmaktır:

```bash
# Kişi 2, kendi bilgisayarında (tüneli açar):
ssh -L 8101:localhost:8101 kisi2@<makine>
# Aynı SSH oturumunun içinde, makinede:
python3 -m http.server 8101 --bind 127.0.0.1 --directory /srv/isabet-data/derived
# Kendi tarayıcısında: http://localhost:8101
```

`--bind 127.0.0.1` sayesinde bu sayfa ağa açılmaz; yalnızca SSH tünelinden görülür. Enes aynı işi gerekirse 8100 portuyla yapar, böylece portlar çakışmaz. Tarayıcıda oynamak için video H.264 olmalı (§12).

### AGENTS.md

AGENTS.md, ajanların her oturumda ilk okuduğu kural dosyasıdır; birçok kodlama ajanı bu adı tanır. Claude Code'un güncel sürümleri, yanında CLAUDE.md yoksa AGENTS.md'yi doğrudan okur. Eski sürümler için yanına tek satırlık bir `CLAUDE.md` (`@AGENTS.md`) konur; bu içe aktarma iki durumda da çalışır. Dosya kısa tutulur; Claude Code belgesi 200 satırı aşan dosyalara uyumun düşebileceğini söylüyor.

```markdown
# İsabet — ajan kuralları

Bu depo İsabet'in uygulama kısmı: PC (Python, app/) ve Android (Kotlin, mobile/).
Kamera görüntüsünden göz damlası kullanımını izler, sesli yönlendirir. Ayrıntılı plan: docs/plan.md

## Kesin kurallar
1. Depoya video, fotoğraf, yüz görüntüsü ya da gerçek kişiden çıkmış ölçüm verisi koyma.
   Veri yalnızca $ISABET_DATA (/srv/isabet-data) altındadır.
2. Kamera, hoparlör ya da telefon kullanan komutları çalıştırma (make record, make live,
   make install-phone). Bunları makinedeki insan çalıştırır. Sen kayıtlı videoyla çalış: make run-file.
3. sudo kullanma, sistem paketi kurma. Gerekirse insana yaz.
4. Python bağımlılığını yalnızca `uv add` ile ekle; pip kullanma. opencv-python ekleme:
   MediaPipe zaten opencv-contrib-python getiriyor, iki paket aynı cv2'yi ezer.
5. MediaPipe'ta yalnızca Tasks API kullan (mediapipe.tasks.python.vision). mp.solutions artık yok.
6. Eşik ve süreleri koda gömme; shared/rules/rules.json'dan oku. Uyarı metinleri shared/alerts/alerts.json'da.
7. shared/ altında bir şey değişirse aynı PR'da şemayı, Python'u ve Kotlin'i güncelle;
   PR başlığına [SÖZLEŞME] yaz. Bu PR iki kişinin onayını ister.
8. Sahiplik tablosundaki başka birinin klasörüne dokunma; gerekiyorsa docs/notlar/ altına not bırak.
9. main'e doğrudan push yok: dal + PR. Commit öncesi `make check` geçmeli.
10. tests/test_safety.py silinmez, gevşetilmez: emin olunmayan durumda
    "bir damla daha damlat" uyarısı üretilemez.
11. Gizli anahtar, parola, token dosyaya yazılmaz; .env depoya girmez.

## Komutlar
make setup · make doctor · make check · make test · make run-file VIDEO=<yol> · make t1-report DIR=<klasör>

## Zincir
kaynak → MediaPipe FaceLandmarker (VIDEO modu) → ölçümler → Model 2/3 ya da sahtesi
→ olay dedektörü → durum makinesi → uyarı yöneticisi → ses; her kare frames.jsonl'a yazılır.
```

## 8. İş paketleri

A'nın sekiz maddesi sekiz iş paketine (İP1–İP8) dönüşür. Her paketin sahibi, neye bağlı olduğu ve "bitti" sayılma koşulu yazılıdır; PDF'teki geçiş koşulu mantığıyla, koşul sağlanmadan paket kapanmaz.

| Paket | Sahibi | Neye bağlı | Sıra |
| --- | --- | --- | --- |
| İP1 Ortam | K1 makine; herkes kendi hesabı | — | Bugün, ilk iş |
| İP2 Kayıt aracı | K1 | İP1 | Bugün |
| İP3 Fizibilite T1, T3, T5 | T1 ve T3: K1 kayıt, K2 rapor; T5: K1 | İP2; İP4'ün algı kısmı; T5 için İP7 iskeleti | T1 ve T3 bugün başlar, T5 Android'le |
| İP4 PC iskeleti | K2 algı ve ölçüm; K1 canlı bağlantı | İP1, sözleşmeler | Bugün |
| İP5 Uyarılar ve ses | K2 mantık; K1 ses dosyaları ve hoparlör | İP4 | Bugün başlar |
| İP6 Model takma ve sahte model | K2 | Sözleşmeler; gerçek modeller B'den | Sahtesi bugün, gerçeği B hazır olunca |
| İP7 Android | K1 `:app`; K2 `:core` | PC'de oturmuş İP4–İP6; T5 | Sonraki günler |
| İP8 Demo | K1; yedek akış K2 | Hepsi | En son |

### İP1 — Ortam

Yapılacaklar §3 ve §4'te. PDF'teki Faz 0 koşulu, herkesin aynı makinede çalışmasına göre uyarlandı.

**Bitti sayılır:**

- `make doctor` iki kullanıcıda da sorunsuz.
- Enes `make live` ile canlı webcam'de yüz noktalarını pencerede görüyor.
- Kişi 2, SSH üzerinden `make run-file VIDEO=...` ile bir videodan `frames.jsonl` üretiyor.
- Android fazında: Android Studio açılıyor; Kişi 2 boş projeyi `./gradlew assembleDebug` ile ekransız derliyor.

### İP2 — Kayıt aracı (`isabet record`)

Araç webcam'den kayıt alır ve her karenin zamanını saklar. Veri toplamada iki taraf da bunu kullanacak.

- OpenCV'nin Linux kamera sürücüsüyle (V4L2) önce MJPG biçimi, sonra 1920×1080 ve 60 fps istenir. Kameranın gerçekten verdiği fps ölçülür; istenen değere güvenilmez.
- İki iş parçacığı (thread) kullanılır. İş parçacığı, aynı programda aynı anda çalışan ikinci koldur. Biri kameradan okur, diğeri diske yazar; aradaki kuyruk tampon olur ve yazma yavaşlarsa okuma kare kaçırmaz.
- Aynı adla üç dosya yazılır: `P07_S2_T05.avi` (MJPG: her kare ayrı bir JPEG, kare kare ileri geri gitmek kolay), `P07_S2_T05.frames.csv` (kare numarası ve yakalama zamanı) ve `P07_S2_T05.meta.json` (kamera, istenen ve gerçek fps, çözünürlük, kayıt yapan, git sürümü, tarih).
- Ad doğrulanır. Veri kayıtları: `P07_S2_T05` (PDF biçimi). Fizibilite kayıtları: `T1_P01_A30` (test, kişi, açı) ve `T3_P01_K2_D03` (test, kişi, konum, deneme). Bilinmeyen biçim reddedilir.
- Önizleme yalnızca ekran varsa açılır. Boşluk tuşu kaydı başlatır ya da durdurur, `q` çıkar.
- Kayıt sonunda rapor yazılır: gerçek fps ve kaçan kare sayısı. İki kare arası beklenen aralığın 1,5 katından uzunsa kaçak sayılır.
- Araç yalnızca `$ISABET_DATA/raw` ve `$ISABET_DATA/feasibility` altına yazar, depo klasörüne asla.
- Yedek yol: 1080p60'ta kare kaçıyorsa ffmpeg görüntüyü yeniden sıkıştırmadan kopyalar, işlemciyi yormaz (önizleme yok):

```bash
ffmpeg -f v4l2 -input_format mjpeg -video_size 1920x1080 -framerate 60 -i /dev/video0 -c copy kayit.mkv
```

**Bitti sayılır:** 60 saniyelik deneme kaydında kaçan kare %1'in altında \[Tahmin\] ya da kaçış raporda açıkça yazıyor. B, README'deki beş satırlık talimatla kayıt yapabiliyor. Loş ışıkta fps düşüyorsa meta dosyasında görünüyor; birçok webcam karanlıkta pozlamayı uzatıp fps'i kendiliğinden düşürür.

### İP3 — Fizibilite testleri: T1, T3, T5

PDF'in Faz 1 kuralı geçerli: yalnızca suni gözyaşı kullanılır, uç göze değdirilmez. PDF'e göre etik onay gelene kadar yalnızca ekip üyeleri kaydedilir. T1'in "en az 5 kişi" şartı ekip dışından kişi gerektiriyorsa bunu önce ekiple ve etik başvurusuyla netleştirin.

**T1 — Baş geriye yatıkken yüz modeli** (K1 kayıt, K2 rapor betiği)

- Her kişi için hedef açılar belirlenir, örneğin geriye 0°, 15°, 30°, 45°, 60° \[Tahmin, ekip belirler\]. Her açıda 10 saniye kayıt alınır (PDF).
- Açı MediaPipe'tan bağımsız ölçülür, çünkü MediaPipe yüzü bulamadığı karede açı da veremez; açıyı ondan almak başarısızlıkları gizler.
- Pratik yöntem: başın üstüne (şapka ya da bant üzerine) konan bir telefondaki eğim ölçer uygulaması. Telefon alına konmaz; yüzün bir kısmını kapatır.
- Açı dosya adına yazılır: `T1_P01_A30`.
- `make t1-report DIR=/srv/isabet-data/feasibility/T1` her açı için yüzün bulunduğu karelerin oranını ve iris çapının kararlılığını çıkarır. Ani sıçramalar güvenilmezlik işareti sayılır. Çıktı: `docs/feasibility/T1.md` ve bir CSV.
- Geçme ölçütü (PDF): hedef açı aralığında karelerin %95'inden fazlasında yüz ve iris bulunur. Tutmazsa kamera ya da telefon da geriye eğilir (PDF).

**T3 — Kamera konumu ve el örtmesi** (K1)

- Üç konumda kayıt alınır (PDF): gözün tam karşısı, hafif yanı, hafif altı. Her konumda birkaç damlatma yapılır.
- `tools/frame_stepper.py` videoyu ok tuşlarıyla kare kare ilerletir. Tuşla "göz görünüyor", "uç görünüyor", "örtülü" işaretlenir ve CSV'ye yazılır. Bu araç B'nin olay etiketleme aracına temel olabilir; B ile konuşun.
- Geçme ölçütü (PDF): damla anında göz ve uç aynı karede görünür. Kamera konumu kararı `docs/decisions/` altına yazılır.

**T5 — Telefonda hız** (K1; İP7'deki Android iskeleti gerekir)

- Ölçüm uygulaması: CameraX, MediaPipe FaceLandmarker ve MindSpore Lite ile küçük bir model. Kamera, MediaPipe, model ve toplam süre ayrı ayrı ölçülür.
- Model, B'nin T6'da çıkaracağı küçük `.ms` dosyasıdır. Hız ağırlıklara değil modelin yapısına ve girdi boyutuna bağlıdır; eğitilmemiş aynı yapı da yeter.
- B'nin dosyası gelene kadar ölçüm düzeni MindSpore Lite örneklerindeki hazır bir `.ms` modelle kurulur.
- İki telefonda (bir Huawei, bir başka marka) ve farklı ışıklarda denenir.
- Geçme ölçütü (PDF): toplam işlem saniyede 15 kareden fazla. Tutmazsa daha küçük girdi kullanılır; model her N karede bir çalışır, arada takip yapılır (PDF).

### İP4 — PC iskeleti

- **Algı (K2):** FaceLandmarker, Tasks API, VIDEO modu. Seçenekler: `num_faces=1`, `output_face_blendshapes=True`, `output_facial_transformation_matrixes=True` ("matrixes" yazımı MediaPipe'ın kendi yazımıdır). Görüntü 478 nokta verir; son 10 nokta (468–477) iris noktalarıdır.
- **Model dosyası:** `face_landmarker.task`, Google'ın Face Landmarker sayfasındaki Hugging Face adresinden indirilir. sha256 değeri depoya yazılır; `make setup` indirdiği dosyayı bu değerle doğrular.
- **Göz açıklığı (K2):** EAR (Eye Aspect Ratio, göz açıklık oranı), gözün dikey açıklığının yatay genişliğine oranıdır. Formül ve sayılı örnek aşağıda. İkinci sinyal olarak MediaPipe'ın `eyeBlinkLeft` ve `eyeBlinkRight` puanları kullanılır.
- **Hangi noktalar:** Her göz için 6 nokta seçilir (iki köşe, iki üst kapak, iki alt kapak). Numaralar `measures/landmarks.py` içinde tek yerde durur. Doğruluğu, noktalar kareye çizilip gözle bakılarak sınanır.
- **Baş açısı (K2):** MediaPipe'ın verdiği 4×4 dönüşüm matrisinden eğilm (pitch), sapma (yaw) ve yuvarlanma (roll) açıları hesaplanır. PDF'teki OpenCV yolu (`solvePnP`) çapraz kontrol olarak kalır.
- **Ölçek ve mesafe (K2):** İris çapı yaklaşık 11,7 mm'dir (PDF). Bundan milimetre/piksel ölçeği ve kameraya uzaklık çıkar; adım adım hesap §11'de.
- **Kalibrasyon (K2, PDF):** İlk açılışta 10–15 saniye; kişinin açık göz EAR'ı ve iris çapı kaydedilir, eşikler kişiye göre ölçeklenir.
- **Canlı bağlantı (K1):** Kamera kaynağı, pencere çizimi ve `make live` hedefi.
- **Komut:** `isabet run --source camera|file --video <yol> --show --out-video <yol> --audio speaker|log|none --tip-model fake-marker|scripted:<yol>|onnx:<yol>`

```latex
\mathrm{EAR} = \frac{\lVert p_2 - p_6 \rVert + \lVert p_3 - p_5 \rVert}{2\,\lVert p_1 - p_4 \rVert}
```

Buradaki p1 ve p4 göz köşeleri, p2 ve p3 üst kapak, p5 ve p6 alt kapak noktalarıdır (Soukupová ve Čech, 2016). Örnek: göz genişliği |p1 − p4| = 30 piksel ve iki dikey mesafe 9'ar piksel ise EAR = (9 + 9) / (2 × 30) = 18 / 60 = 0,30; göz açık. Göz kapanırken dikey mesafeler 2'şer piksele inerse EAR = (2 + 2) / 60 = 4 / 60 ≈ 0,07; göz kapalı. Kişinin açık EAR'ı 0,30 ise kapalı eşiği 0,30 × 0,6 = 0,18 olur (`ear.closed_ratio`, §6).

**Bitti sayılır:** Kayıtlı bir videodan `frames.jsonl`, işaretli video ve `result.json` çıkıyor. Ölçüm fonksiyonlarının birim testleri geçiyor. Canlı modda kare hızı ekrana yazılıyor; hedef en az 25 fps \[Tahmin\]. Gerekirse görüntü MediaPipe'a küçültülerek verilir.

### İP5 — Uyarılar ve ses

Durum makinesi (K2), uygulamanın her an hangi aşamada olduğunu tutar. Benzetme: asansör; her katta yalnızca o kata uygun düğmeler çalışır.

1. **KALİBRASYON:** 10–15 saniye; yüz ve göz görünmeli.
2. **KURULUM:** Yüz, göz ve şişe görünüyor mu; ışık, mesafe ve baş açısı aralıkta mı. Hepsi tamamsa NIŞAN'a geçilir.
3. **NIŞAN:** Uç gözün üstünde mi, göze çok mu yakın. Sıkma ya da damla olayı gelince DAMLA'ya geçilir.
4. **DAMLA:** Göze girdi mi, kaç damla, uç değdi mi ölçülür.
5. **GÖZ KAPALI:** "Gözünü yavaşça kapat" uyarısı ve sayacı (varsayılan 120 s); göz sıkılırsa uyarı.
6. **SONUÇ:** Sonuç bildirimi ve `result.json`.
7. **İKİNCİ İLAÇ BEKLEME** (isteğe bağlı): 300 saniyelik sayacın sonunda "şimdi ikinci ilacı damlatabilirsin".

KURULUM ve NIŞAN sırasında yüz kaybolursa KURULUM'a dönülür. GÖZ KAPALI sırasında kaybolursa sayaç durmaz, kapalı tutma süresi "ölçülemedi" yazılır (öneri).

Uyarı yöneticisi (K2) dört kuralı uygular:

- **Öncelik:** Aynı anda iki uyarı varsa yüksek öncelikli olan çalar (ör. `UC_COK_YAKIN` 90, kurulum uyarıları 30).
- **Tek ses:** Çalan ses bitmeden yenisi başlamaz; yalnızca 80 ve üstü öncelikli acil uyarı araya girer \[Tahmin\].
- **Bekleme (cooldown):** Aynı uyarı, `cooldown_s` dolmadan yeniden çalmaz.
- **Kalıcılık (debounce):** Durum `min_persist_ms` boyunca sürmedikçe uyarı çalmaz. Benzetme: kapı zili, el titredi diye üç kez çalmasın.

Güvenlik kuralı bir testle korunur: `tests/test_safety.py`, hiçbir senaryoda belirsiz sonuçtan sonra "bir damla daha" uyarısı çıkmadığını sınar. İlk sürümde bu uyarı katalogda hiç yok (`safety.redrop_prompt_enabled = false`).

İlk uyarı kataloğu (metinler taslak; yaşlı kullanıcılar için kısa ve tek iş söyleyen cümleler):

| Kimlik | Aşama | Taslak metin |
| --- | --- | --- |
| `YUZ_GORUNMUYOR` | Kurulum | Yüzün görünmüyor. Kameraya doğru bak. |
| `GOZ_GORUNMUYOR` | Kurulum | Gözün görünmüyor. Elini ya da saçını gözünün önünden çek. |
| `SISE_GORUNMUYOR` | Kurulum | Şişe görünmüyor. Şişeyi kameranın görebileceği yerde tut. |
| `ISIK_YETERSIZ` | Kurulum | Ortam karanlık. Işığı aç. |
| `COK_YAKIN`, `COK_UZAK` | Kurulum | Kameraya biraz fazla yakınsın, biraz geri çekil. / Kameraya biraz yaklaş. |
| `BASI_GERIYE_YATIR`, `BASI_COK_YATIK` | Kurulum | Başını biraz daha geriye yatır. / Başını biraz öne getir. |
| `TELEFONU_SABITLE` | Kurulum (Android) | Telefonu sabit tut. |
| `UC_GOZUN_USTUNDE_DEGIL` | Nişan | Şişenin ucu gözünün tam üstünde değil. |
| `UC_COK_YAKIN` | Nişan | Şişenin ucu gözüne çok yakın. Biraz uzaklaştır. |
| `GOZU_YAVASCA_KAPAT` | Damla sonrası | Gözünü yavaşça kapat. Süre bitince haber vereceğim. |
| `GOZU_SIKMA` | Damla sonrası | Gözünü sıkma, hafifçe kapalı tut. |
| `SURE_DOLDU` | Damla sonrası | Süre doldu. Gözünü açabilirsin. |
| `IKINCI_ILAC_BEKLE`, `IKINCI_ILAC_HAZIR` | İkinci ilaç | İkinci ilaç için biraz bekle, ben haber vereceğim. / Şimdi ikinci ilacı damlatabilirsin. |

Ses dosyaları (K1):

- **Hızlı taslak:** Piper, internetsiz çalışan bir metinden-sese aracıdır; Python paketi `piper-tts`, Türkçe sesler `tr_TR` altında (ör. `tr_TR-dfki-medium`). Paket artık `piper_tts` adıyla içe aktarılır; eski `import piper` kullanımdan kalkıyor.
- **Otomasyon:** `tools/make_audio.py`, alerts.json'daki her metni `PiperVoice.load(...)` ve `synthesize_wav(...)` ile `shared/audio/tr/<kimlik>.wav` dosyasına yazar. `make audio` bunu çalıştırır; metin değişince sesler tek komutla yenilenir.
- **Lisans:** `tr_TR-dfki` sesinin eğitildiği veri setinin lisansı (CC BY-NC-SA 4.0) ticari kullanıma izin vermiyor; ses, Piper'ın ticari kullanıma uygun sesler listesinde de yok. Yarışma için engel değil; ürünleşirse insan sesi gerekir.
- **Son sürüm:** İnsan sesi (PDF: önceden kaydedilmiş ses en güvenilir yol). Sessiz odada, aynı kişi, aynı mesafe.
- **Biçim:** WAV, mono, 16 bit; PC ve Android aynı dosyaları çalar.
- **PC'de çalma:** `sounddevice` (MediaPipe zaten getiriyor) ve Python'un kendi `wave` modülü yeter; ek paket gerekmez.

**Bitti sayılır:** Senaryo testleri her senaryoda beklenen uyarı sırasını veriyor. Güvenlik testi geçiyor. Canlıda aynı uyarı arka arkaya tekrarlanmıyor. Her uyarının ses dosyası var; eksik dosyayı `make check` yakalıyor.

### İP6 — B'nin modellerini takma ve sahte model (K2)

Her model için `infer/` altında bir çalıştırıcı olur; hepsi §6'daki arayüzü taşır. Hangisinin takılacağını tek bir bayrak seçer: `--tip-model`.

| Seçenek | Ne yapar | Ne zaman |
| --- | --- | --- |
| `scripted:<senaryo>` | Uç konumunu ve damla olasılığını senaryo dosyasından okur; her çalışmada aynı sonuç | Testler ve CI |
| `fake-marker` | Şişe ucunun yanına yapıştırılan küçük, parlak renkli bir etiketi OpenCV renk eşiğiyle bulur | Model gelmeden canlı akışı uçtan uca göstermek |
| `keyboard` (olay taklidi) | Canlıda `d` tuşu "damla koptu" olayı üretir | Olay kuralları B'den gelene kadar |
| `onnx:<dosya>` | ONNX Runtime ile gerçek model | B'nin ilk modeli gelince |
| `mslite:<dosya>` | MindSpore Lite'ın Python paketiyle gerçek model | Python 3.12 desteği teyit edilirse (§12) |

- Çalıştırıcı model kartını okur ve sha256'yı doğrular. Girdi hazırlığını (boyut, renk sırası, ölçek) ve çıktı çözümünü karta göre yapar; kart şemaya uymazsa açık bir hata verir.
- PyPI'daki `mindspore-lite` paketi eskidir (2.0.0, yalnız Python 3.7). MindSpore Lite'ın Python paketi MindSpore'un kendi indirme sayfasından alınır; Python 3.12 için yoksa PC'de ONNX Runtime kullanılır. Android'de MindSpore Lite zaten ayrı yoldan (AAR) gelir.

**Bitti sayılır:** Aynı videoda sahte ve gerçek model arasında geçiş tek bayrakla oluyor. B'nin ilk modeli geldiğinde kod değişmeden çalışıyor.

### İP7 — Android uygulaması

- **Proje (Enes, Android Studio):** Kotlin ve Jetpack Compose; iki modül: `:core` (saf Kotlin) ve `:app`.
- **`:core` (K2):** Ölçümler, durum makinesi, uyarı yöneticisi, rules ve alerts okuma (kotlinx.serialization). `shared/fixtures/scenarios` ile Python'un verdiği sonucun aynısını verdiği test edilir: `./gradlew :core:test`, telefon gerekmez.
- **`:app` (K1):** CameraX ile ön kamera; MediaPipe Tasks Vision FaceLandmarker, LIVE\_STREAM modunda; B'nin `.ms` dosyaları için MindSpore Lite AAR (sürüm, model kartındaki sürümle aynı).
- **Sensörler:** Yerçekimi ya da ivmeölçer sensörüyle telefonun eğimi, jiroskopla sallanma; sallanıyorsa "telefonu sabitle". Gerçek baş açısı = kameranın ölçtüğü açı + telefonun eğimi (PDF); örnek §11'de.
- **Ses ve ekranlar:** Kısa uyarı sesleri SoundPool ile çalınır (düşük gecikme). Ekranlar PDF'teki gibi: kalibrasyon, damlatma, sonuç, geçmiş, ayarlar. Geçmiş önce yerelde tutulur; bulut Faz 6'da.
- **Ortak dosyalar:** `shared/` klasörü Gradle ayarıyla uygulamanın assets klasörüne bağlanır; kopya tutulmaz.
- **Kayıttan oynatma:** Telefona kopyalanan video kare kare işlenebilir (`MediaMetadataRetriever.getFrameAtIndex`, Android 9 ve sonrası). PDF'teki "aynı test videosunda PC ile aynı sonuç" şartı böyle sınanır.
- **Sürüm sabitleme:** MediaPipe belgesi bağımlılığı `latest.release` diye yazıyor; onun yerine o günkü sürüm numarası yazılır. Maven'de `0.20230731` adlı bir gece derlemesi, numarası yüksek olduğu için en yeni sürüm gibi görünüyordu; böyle bir numara görürseniz seçmeyin.
- **Huawei telefon:** Google servisleri olmayabilir. MediaPipe ve MindSpore Lite uygulamaya gömülü geldiği için çalışması bekleniyor \[Muhtemel, PDF\]; T5'te doğrulanır. APK, Play Store yerine `adb install` ile kurulur.
- **Kare hızı:** Ön kameraların çoğu 30 fps'te kalır. Destekleyen cihazda 60 fps Camera2 ayarıyla istenir ve gerçek değer ölçülür.

**Bitti sayılır (PDF Faz 5):** Telefon test videolarında PC ile aynı sonucu veriyor; canlı kullanımda saniyede 15 kareden hızlı \[Tahmin\].

### İP8 — Demo

- **Canlı akış (PDF Faz 8):** Kurulum, üç aşamadaki uyarılar, bir ıskalama, manken başında bir uç teması ve sonuç ekranı.
- **Yedek 1, kayıttan oynatma:** Aynı yazılım kayıtlı videoyu işler ve sesler gerçekten çalar. Canlı demo bozulursa aynı akış birkaç saniyede başlar (PDF).
- **Yedek 2, ekran kaydı videosu:** PC için OBS Studio (ekran kayıt programı; Huawei Cloud'un OBS depolama servisiyle karıştırmayın). Telefon için `scrcpy --record demo.mp4`; scrcpy telefon ekranını PC'ye yansıtır ve kaydeder.
- **Kontrol listesi:** Işık, şarj, kablolar, ses seviyesi, yedek videoların masaüstünde hazır olması. Uygulama internetsiz çalışır; demo ağa bağlı olmamalı.

**Bitti sayılır (PDF Faz 8):** Yedekle birlikte en az bir prova yapıldı.

## 9. Bugünün planı

Bugün beş blokta ilerlenir: birlikte kurulum, birlikte sözleşmeler, iki paralel geliştirme bloğu ve birlikte birleştirme. Süreler tahmindir \[Tahmin\]; ajanlar kodu hızlandırır ama kurulum ve kayıt gibi fiziksel işler insan hızında ilerler. Android uygulamasının tamamı, gerçek modeller, bulut ve demo bugünün işi değil.

&#91;embedded content: bugünün akışı · 5 blok, 2 şerit\]

Blok 0'da iki kişi ayrı işlerle başlar ve SSH kapısında buluşur. Sözleşmeler yazılınca 2. ve 3. bloklarda birbirini beklemeden çalışır, Blok 4'te yeniden birleşir.

**Blok 0 — Kurulum (birlikte, \~1 saat)**

- Enes: §3'ün tamamı (paketler, kullanıcı, SSH, veri klasörü; gerekiyorsa Tailscale).
- Kişi 2, aynı anda kendi bilgisayarından: SSH anahtarını üretip Enes'e gönderir. GitHub'da boş, özel `isabet` deposunu açar ve Enes'i ortak çalışan (collaborator) olarak ekler.
- SSH çalışır çalışmaz Kişi 2, kendi hesabında iskeleti kurar ve gönderir (aşağıdaki komutlar). Ardından Enes depoyu alır; ikisi de §4'ü yapıp `make doctor` çalıştırır.

```bash
gh repo clone <depo-sahibi>/isabet ~/isabet && cd ~/isabet
mkdir -p shared/{contracts,rules,alerts,audio/tr,fixtures/scenarios} mobile models tools \
  docs/{decisions,feasibility,gunluk,notlar}
uv init --package --name isabet --python 3.12 --vcs none app
cd app
uv add mediapipe onnxruntime jsonschema      # opencv, numpy ve sounddevice MediaPipe ile gelir
uv add --dev pytest ruff pre-commit
uv add --group tts piper-tts                  # yalnızca ses üretmek için
cd ..
# AGENTS.md, CLAUDE.md, Makefile, .gitignore, .pre-commit-config.yaml: §7 ve §10'daki içerikle
git add -A && git commit -m "chore: proje iskeleti"
git branch -M main && git push -u origin main
```

`--vcs none`, `uv`'un `app/` içinde ikinci bir git deposu açmasını engeller. Bu çözümleme 13 Aralık 2026'da denendi: MediaPipe 1.4.0, OpenCV (contrib) 5.1.0.95, NumPy 2.5.5, ONNX Runtime 1.32.0 ve sounddevice 0.5.6 Python 3.12'de sorunsuz kilitlendi.

**Blok 1 — Sözleşmeler (birlikte, \~1 saat)**

- `shared/contracts/*.schema.json`, `rules.json` 0.1.0 (§6'daki değerler), `alerts.json` (§8'deki katalog) ve `contracts.py` yazılır.
- Tek PR açılır, ikisi onaylar, main'e girer. Bundan sonra herkes kendi klasöründe çalışır.

**Blok 2 — Paralel geliştirme I (\~2–3 saat)**

- Enes: kayıt aracı (İP2) ve fps raporu; Piper ile taslak sesler; T1 kayıtları (ekip üyeleri, farklı açılar) ve T3 kayıtları (üç konum).
- Kişi 2: algı ve ölçümler (İP4); dosyadan `frames.jsonl` ve işaretli video; birim testleri; `t1-report` betiği; CI iş akışı.

**Blok 3 — Paralel geliştirme II (\~2 saat)**

- Enes: canlı mod (`make live`: kamera → zincir → pencere ve hoparlör); `fake-marker` ve `keyboard` taklitleri.
- Kişi 2: durum makinesi ve uyarı yöneticisi (İP5); senaryo dosyaları; güvenlik testi; `scripted` sahte modeller (İP6).

**Blok 4 — Birleştirme (birlikte, \~45 dakika)**

- T1 raporu Enes'in kayıtlarında çalıştırılır. Canlı akış uçtan uca denenir: renkli etiketli şişe ve `d` tuşuyla.
- `docs/gunluk/2026-12-13.md` yazılır: ne bitti, ne kaldı, hangi eşik değişti.
- Yarının işleri seçilir: T3 kararı, Android iskeleti (İP7), T5 hazırlığı.

### Gün sonu ölçütü

- [ ] İki kullanıcı da SSH ile bağlanıyor; `make check` ikisinde de geçiyor; CI yeşil.
- [ ] Kayıt aracı 1080p kaydediyor; gerçek fps ve kaçan kare raporu var.
- [ ] Bir videodan `frames.jsonl` ve işaretli video çıkıyor.
- [ ] T1 için ekip üyelerinin kayıtları alındı, ilk rapor çıktı.
- [ ] Senaryo testleri ve güvenlik testi geçiyor.
- [ ] Canlı modda kurulum uyarıları (yüz yok, uzak ya da yakın, baş açısı) hoparlörden çalıyor.

## 10. Otomasyon: Makefile, pre-commit, CI, testler

Otomasyonun omurgası tek komutlu işlerdir: insan da ajan da aynı `make` hedeflerini çalıştırır, aynı kontroller her commit'te ve her PR'da kendiliğinden çalışır. Benzetme: kapıdaki görevli (pre-commit) her commit'i, ikinci görevli (CI) her PR'ı kontrol eder.

### Makefile hedefleri

| Hedef | Ne yapar | Ajan çalıştırabilir mi |
| --- | --- | --- |
| `make setup` | `uv sync --locked`; pre-commit kancalarını kurar; `face_landmarker.task`'ı indirip sha256 ile doğrular | Evet |
| `make doctor` | Python sürümü, paketler, model dosyası, `$ISABET_DATA` yazma izni, kamera listesi, ses aygıtı, `ANDROID_HOME` ve `JAVA_HOME` | Evet |
| `make fmt`, `make lint` | Ruff ile biçimlendirme ve kod kontrolü; JSON şema kontrolü | Evet |
| `make test` | `pytest -m "not data and not live"` | Evet |
| `make check` | lint + test + her uyarının ses dosyası var mı; commit öncesi zorunlu | Evet |
| `make run-file VIDEO=<yol>` | Kayıtlı videoyu işler: `frames.jsonl`, işaretli video, `result.json` | Evet |
| `make t1-report DIR=<klasör>` | T1 raporu | Evet |
| `make test-data` | Gerçek videolarla testler (`pytest -m data`) | Evet, yalnızca bu makinede |
| `make audio` | `alerts.json`'dan Türkçe WAV dosyaları üretir | Evet |
| `make android` | Model dosyalarını assets'e kopyalar (git dışı), `./gradlew :core:test :app:assembleDebug` | Evet |
| `make record ID=<ad>` | Kayıt aracı | Hayır, insan |
| `make live` | Canlı mod: kamera, pencere, hoparlör | Hayır, insan |
| `make install-phone` | APK'yı USB'deki telefona kurar | Hayır, insan |

Makefile'ın çekirdeği aşağıda. İlk satırdaki `.RECIPEPREFIX`, komut satırlarının TAB yerine `>` ile başlamasını sağlar; kopyala-yapıştırda TAB kaybolsa da Makefile bozulmaz. `MODEL_SHA256` değeri ilk indirmeden sonra `sha256sum` çıktısından yazılır; o zamana kadar kontrol bilerek başarısız olur.

```makefile
.RECIPEPREFIX = >
SHELL := /bin/bash
ISABET_DATA ?= /srv/isabet-data
export ISABET_DATA
RUN := uv run --project app
MODEL := $(ISABET_DATA)/models/face_landmarker.task
MODEL_URL := https://huggingface.co/litert-community/MediaPipe-FaceLandmarker/resolve/main/face_landmarker.task
MODEL_SHA256 := ILK-INDIRMEDEN-SONRA-YAZILACAK

.PHONY: setup doctor fmt lint test check run-file t1-report test-data audio android record live install-phone

setup:
> uv sync --project app --locked
> $(RUN) pre-commit install
> test -f $(MODEL) || curl -fL -o $(MODEL) $(MODEL_URL)
> echo "$(MODEL_SHA256)  $(MODEL)" | sha256sum -c -

doctor:
> $(RUN) isabet doctor

fmt:
> $(RUN) ruff format app tools

lint:
> $(RUN) ruff check app tools
> $(RUN) pre-commit run check-jsonschema --all-files

test:
> $(RUN) pytest app/tests -m "not data and not live"

check: lint test
> $(RUN) isabet check-audio

run-file:
> $(RUN) isabet run --source file --video $(VIDEO) --audio log --out-dir $(ISABET_DATA)/derived

t1-report:
> $(RUN) python tools/t1_report.py $(DIR)

test-data:
> $(RUN) pytest app/tests -m data

audio:
> uv run --project app --group tts python tools/make_audio.py

android:
> mkdir -p mobile/app/src/main/assets && cp $(MODEL) mobile/app/src/main/assets/
> cd mobile && ./gradlew :core:test :app:assembleDebug

record:
> $(RUN) isabet record --id $(ID)

live:
> $(RUN) isabet run --source camera --show --audio speaker

install-phone:
> adb install -r mobile/app/build/outputs/apk/debug/app-debug.apk
```

### pre-commit

pre-commit, her `git commit` anında kontrolleri çalıştıran kapı görevlisidir; kontrol geçmezse commit olmaz. Sürümler 13 Aralık 2026'daki en güncel etiketlerdir; ileride `pre-commit autoupdate` ile güncellenir.

```yaml
repos:
  - repo: https://github.com/pre-commit/pre-commit-hooks
    rev: v6.0.0
    hooks:
      - id: check-added-large-files
        args: [--maxkb=2048]
      - id: check-json
      - id: check-yaml
      - id: detect-private-key
      - id: end-of-file-fixer
  - repo: https://github.com/astral-sh/ruff-pre-commit
    rev: v0.17.7
    hooks:
      - id: ruff-check
      - id: ruff-format
  - repo: https://github.com/python-jsonschema/check-jsonschema
    rev: 0.40.0
    hooks:
      - id: check-jsonschema
        name: rules.json semasi
        files: ^shared/rules/rules\.json$
        args: [--schemafile, shared/contracts/rules.schema.json]
      - id: check-jsonschema
        name: alerts.json semasi
        files: ^shared/alerts/alerts\.json$
        args: [--schemafile, shared/contracts/alerts.schema.json]
  - repo: local
    hooks:
      - id: veri-dosyasi-yasak
        name: Video, goruntu ve model dosyasi depoya giremez
        entry: Bu dosya /srv/isabet-data altinda durmali, depoda degil
        language: fail
        files: \.(mp4|avi|mkv|mov|jpg|jpeg|png|bmp|task|ms|onnx)$
        exclude: ^(docs/img/|mobile/app/src/main/res/)
```

### .gitignore

Android şablonu uygulama simgelerini `res/` altında resim olarak üretir; resim yasağı o klasörü ve `docs/img/`'yi bilerek dışarıda bırakır.

```gitignore
# veri asla depoya girmez
*.mp4
*.avi
*.mkv
*.mov
*.jpg
*.jpeg
*.png
!docs/img/**
!mobile/app/src/main/res/**
# model dosyaları veri klasöründe ya da OBS'de durur
*.task
*.ms
*.onnx
# ortamlar ve önbellekler
.venv/
__pycache__/
.pytest_cache/
.ruff_cache/
# Android
mobile/.gradle/
mobile/**/build/
mobile/local.properties
# gizli bilgiler
.env
*.keystore
*.jks
```

### CI (GitHub Actions)

CI, her PR'da GitHub'ın sunucusunda temiz bir Ubuntu 24.04 açıp kurulumu ve testleri baştan çalıştırır. Böylece "benim bilgisayarımda çalışıyordu" sorunu biter. CI'da gerçek video ve model dosyası yoktur; yalnızca sentetik testler çalışır. Ücretsiz kişisel hesapta özel depolar için ayda 2.000 dakika var; bu iş akışı birkaç dakika sürer.

```yaml
name: ci
on:
  pull_request:
  push:
    branches: [main]
jobs:
  python:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v7
      - uses: astral-sh/setup-uv@v10.4.2
      - run: sudo apt-get update && sudo apt-get install -y libportaudio2 libgl1
      - run: uv sync --project app --locked
      - run: uv run --project app ruff check app tools
      - run: uv run --project app pytest app/tests -m "not data and not live"
  android:            # İP7 başlayınca açılır
    if: false
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v7
      - uses: actions/setup-java@v6
        with:
          distribution: temurin
          java-version: '21'
      - uses: gradle/actions/setup-gradle@v6
      - run: cd mobile && ./gradlew :core:test
```

`astral-sh/setup-uv` deposu `v10` gibi kısa bir sürüm etiketi yayınlamıyor; tam sürüm (`v10.4.2`) yazılmalı. Diğer üç eylemin kısa etiketleri (`v7`, `v6`) mevcut.

### Test katmanları

| Katman | Neyi sınar | Girdi | Nerede çalışır |
| --- | --- | --- | --- |
| Birim | EAR, açı, mesafe; uyarı yöneticisinin kuralları | Elle yazılmış küçük nokta kümeleri | CI ve herkes |
| Senaryo | Durum makinesi ve uyarı sırası | `shared/fixtures/scenarios/*.json` (sentetik ölçüm dizileri) | CI; Python ve Kotlin aynı dosyaları kullanır |
| Güvenlik | Belirsiz durumda "bir damla daha" asla çıkmaz | Senaryolar ve uç durumlar | CI |
| Veri | Gerçek videoda MediaPipe ve zincir | `/srv/isabet-data` | Yalnızca bu makinede: `make test-data` |
| Canlı | Kamera, ses, pencere | İnsan | Kontrol listesiyle |

Senaryo dosyalarındaki beklenen çıktılar "altın çıktı"dır: davranış bilerek değişince yeniden üretilir ve fark PR'da gözle incelenir. Depoya yalnızca programla üretilmiş sentetik nokta ve ölçüm dizileri girer. Gerçek kişilerden çıkan nokta dizileri de veri sayılır ve `/srv/isabet-data`'da kalır.

Her çıktı dosyası (`meta.json`, `result.json`) uygulama sürümünü, `rules_version`'ı, model sürümlerini ve git commit'ini taşır. Böylece hangi sonucun hangi yazılımla çıktığı her zaman izlenebilir.

## 11. Hesaplar adım adım

Plandaki sayıların nereden geldiği burada adım adım gösterilir. \[Tahmin\] etiketli değerler ilk kayıtla ölçülüp güncellenir.

### Kare süresi bütçesi

Bir saniye 1000 ms'dir; kare hızına bölününce bir kareye düşen süre çıkar.

- 60 fps: 1000 / 60 = 16,7 ms
- 30 fps: 1000 / 30 = 33,3 ms
- 15 fps (PDF'in telefon alt sınırı): 1000 / 15 = 66,7 ms

Canlı çalışmada MediaPipe, ölçümler, model ve uyarı bu süreye sığmalıdır. 60 fps'te 16,7 ms işlemcide zor olabilir; o zaman kayıt 60 fps kalır, canlı işleme her ikinci kareyi alır.

PDF'teki "30 fps'de damla yaklaşık 2 karede, 60 fps'de 4 karede görünür" bilgisi aynı süreyi anlatır: 2 × 33,3 = 66,7 ms ve 4 × 16,7 = 66,7 ms. Yani damla görüntüde yaklaşık 67 ms kalıyor.

### USB bant genişliği: 1080p60 neden MJPG ister

Sıkıştırılmamış YUYV biçiminde her piksel 2 bayt tutar.

1. Bir karedeki piksel: 1920 × 1080 = 2 073 600
2. Bir karenin boyutu: 2 073 600 × 2 bayt = 4 147 200 bayt ≈ 4,15 MB
3. Saniyede 60 kare: 4,15 MB × 60 ≈ 248,8 MB/s, yani yaklaşık 1,99 Gbit/s
4. USB 2.0'ın kuramsal sınırı 480 Mbit/s = 480 / 8 = 60 MB/s

248,8 MB/s, 60 MB/s'nin dört katından fazladır; 1080p30 bile 124,4 MB/s eder. Bu yüzden USB 2.0 webcam'ler 1080p'yi yüksek fps'te yalnızca sıkıştırılmış MJPG olarak verir. Kayıt aracı bu yüzden MJPG ister.

### Disk ihtiyacı

Bir MJPG karesinin boyutu sahneye ve kaliteye göre değişir; 1080p'de 150–300 KB varsayılır \[Tahmin\]. İlk kayıttan sonra gerçek değer `du -h` ile ölçülür.

1. Saniyede: 60 × 0,15–0,3 MB = 9–18 MB
2. 10 saniyelik bir deneme: 90–180 MB
3. PDF'teki ilk tur: yaklaşık 10 kişi × 10–20 damlatma = 100–200 deneme
4. Alt sınır: 100 × 90 MB = 9 GB; üst sınır: 200 × 180 MB = 36 GB

T1 ve T3 kayıtları ve işlenmiş çıktılarla birlikte `/srv` altında en az 50 GB boş yer ayırın \[Tahmin\].

### İris ölçeği ve kameraya uzaklık

Kamera, uzaktaki nesneyi küçük görür; bu ilişkiyi kameraya özgü tek bir sayı belirler: piksel cinsinden odak uzaklığı (f). f bir kez ölçülür. Genişliği W olan bir nesne kameradan D uzaklıkta tutulur ve görüntüdeki genişliği w piksel olarak okunur:

```latex
f = \frac{w \times D}{W}
```

Örnek: A4 kağıdın kısa kenarı W = 210 mm'dir (A4, 210 × 297 mm). Kağıt D = 500 mm'de tutulur ve görüntüde w = 576 piksel çıkar. f = 576 × 500 / 210 = 288 000 / 210 ≈ 1371 piksel.

Sonra her karede iris çapı piksel olarak ölçülür ve gerçek çap (11,7 mm, PDF) ile karşılaştırılır:

```latex
d = \frac{f \times 11{,}7}{\text{iris}_{px}}
```

- Uzaklık: iris 40 piksel ise d = 1371 × 11,7 / 40 = 16 040,7 / 40 ≈ 401 mm, yani yaklaşık 40 cm.
- Ölçek: 11,7 / 40 ≈ 0,29 mm/piksel. Bu ölçekle, uç ile göz merkezi arasındaki 30 piksel 30 × 0,29 ≈ 8,8 mm eder. Bu, ucun gözle yaklaşık aynı derinlikte olduğu varsayımıyla bir yaklaşımdır.
- f, görüntünün işlendiği çözünürlüğe bağlıdır. Görüntü 1920'den 960 piksel genişliğe küçültülürse f de yarıya iner: 1371 × 960 / 1920 ≈ 686 piksel. İris de yarıya indiği için uzaklık değişmez; yeter ki ikisi aynı çözünürlükte ölçülsün.
- İris çapı kişiden kişiye biraz değişir; mesafe bu yüzden yaklaşık bir değerdir. Her kamera ve her telefon için f ayrı ölçülür.

### Telefon eğimi ve gerçek baş açısı

Android'in yerçekimi sensörü üç eksende ivme verir (m/s²). Masada ekranı yukarı bakarak yatan telefonda z ekseni yaklaşık +9,81 okur. Dik duran telefon arkaya θ kadar yatınca değerler y = 9,81 × cos θ ve z = 9,81 × sin θ olur; eğim bunlardan geri hesaplanır:

```latex
\theta = \operatorname{atan2}(z,\; y)
```

Örnek: y = 9,48 ve z = 2,54 okunursa z / y = 0,268 ve θ = atan(0,268) ≈ 15,0°. Kamera başı kendine göre 30° geriye yatık ölçerse, PDF'teki formülle gerçek baş açısı = 30° + 15° = 45° olur. İşaretlerin yönü (hangi yatış artı, hangisi eksi) kodda bir birim testiyle sabitlenir.

### Uyarı gecikmesi bütçesi

PDF'in hedefi, olay ile sesli uyarı arasında yarım saniyeden (500 ms) az süre geçmesi \[Tahmin\]. Bu süre dört parçadan oluşur; 30 fps için yaklaşık değerler:

| Parça | Acil uyarı | Normal uyarı | Nereden |
| --- | --- | --- | --- |
| Kameranın kareyi teslim etmesi | 67 ms | 67 ms | 2 kare × 33,3 ms \[Tahmin\] |
| İşleme | 33 ms | 33 ms | 30 fps kare bütçesi |
| Kalıcılık beklemesi (`min_persist_ms`) | 100 ms | 300 ms | `alerts.json` ve `rules.json` (§6) |
| Sesin hoparlörden çıkması | 100 ms | 100 ms | Ses sisteminin gecikmesi \[Tahmin\] |
| **Toplam** | **300 ms** | **500 ms** | Toplama |

Acil uyarı rahatça hedefin altında kalır; normal uyarı tam sınırdadır. Bu yüzden uç teması gibi olay uyarıları acil sınıfında tutulur. Gerçek gecikme `frames.jsonl`'dan ölçülür: olay karesinin zamanı ile ses komutunun zamanı arasındaki fark.

## 12. Riskler, sık hatalar ve teyit edilecekler

A tarafının riskleri çoğunlukla donanımdan ve sürüm uyumundan gelir; her birinin erken işareti ve B planı aşağıda. Sık hatalar listesi, ajanların da en sık düştüğü tuzakları toplar.

### Riskler ve B planları

| Risk | Erken işaret | B planı |
| --- | --- | --- |
| Webcam 1080p60 vermiyor ya da karanlıkta fps düşüyor | `v4l2-ctl` listesi; kayıt raporundaki gerçek fps | Daha iyi ışık (PDF: halka ışık), 720p60, ffmpeg kopya kaydı |
| Baş geriye yatınca yüz kayboluyor | T1'de oran %95'in altında | Kamera ya da telefon da geriye eğilir (PDF); hedef açı aralığı daraltılır |
| Canlıda kare bütçesi aşılıyor | Canlı fps 25'in altında \[Tahmin\] | Görüntü küçültülerek işlenir; her ikinci kare işlenir |
| MindSpore Lite'ın Python paketi Python 3.12'yi desteklemiyor | MindSpore indirme sayfası | PC'de ONNX Runtime; MindSpore Lite Android'de kalır |
| B'nin modelleri gecikiyor | Model kartı gelmedi | Akış ve uyarılar sahte modellerle bitirilir; jüriye gösterilecek demo yine gerçek model ister |
| Ajanlar aynı dosyalarda çakışıyor | PR'larda sık birleştirme çakışması | Sahiplik tablosu sıkılaştırılır; sözleşme değişiklikleri tek PR'da toplanır |
| Huawei telefonda uygulama çalışmıyor | T5 | Başka marka Android telefonla devam; HarmonyOS NEXT için ayrı uygulama ikinci aşamada (PDF) |

### Sık hatalar

1. **`pip install` "externally-managed-environment" hatası veriyor.** Sistem Python'u korumalıdır; paket `uv add` ile eklenir.
2. **`opencv-python` ayrıca ekleniyor.** MediaPipe zaten `opencv-contrib-python` getirir; ikisi aynı `cv2` klasörünü ezer ve tuhaf hatalar çıkar.
3. **`mp.solutions` ile yazılmış eski örnek kod.** MediaPipe ekibine göre bu arayüz 0.10.30'dan itibaren kaldırıldı; Tasks API kullanılır.
4. **BGR ile RGB karışıyor.** OpenCV kareyi BGR sırasında verir, MediaPipe RGB ister: `cv2.cvtColor(kare, cv2.COLOR_BGR2RGB)`, ardından `mp.Image(image_format=mp.ImageFormat.SRGB, data=rgb)`.
5. **VIDEO modunda zaman damgası geri gidiyor.** Damga hep artmalıdır; kayıtlı videoda kare zamanı, canlıda okuma anı kullanılır.
6. **Webcam düşük fps'te kalıyor.** Önce MJPG biçimi, sonra çözünürlük ve fps ayarlanır; sıra bozulursa kamera yavaş biçimde kalabilir.
7. **"Device busy" hatası.** Kamera aynı anda tek programa açılır; ikinci program kamerayı alamaz.
8. **SSH'tan pencere ve ses yok.** Bu beklenen durumdur; Kişi 2'nin ajanı `--out-video` ve `--audio log` kullanır.
9. **OpenCV penceresi açılmıyor.** Ubuntu 24.04'ün masaüstü oturumu çoğunlukla Wayland'dir; Qt hatası görülürse `QT_QPA_PLATFORM=xcb` ile denenir.
10. **Tarayıcı işaretli videoyu oynatmıyor.** pip'ten gelen OpenCV H.264 yazamayabilir. Video MJPG ile yazılır, izlemek için çevrilir: `ffmpeg -i girdi.avi -c:v libx264 -pix_fmt yuv420p cikti.mp4`.
11. **Model telefonda yüklenmiyor.** B'nin MindSpore Lite dönüştürücüsü ile Android'deki AAR aynı sürüm olmalıdır; model kartı bu sürümü taşır.
12. **`/srv/isabet-data`'ya yazılamıyor.** Grup üyeliği yeni oturumda geçerli olur; çıkış yapıp yeniden girilir.
13. **"OBS" karışıklığı.** Huawei Cloud OBS bir depolama servisidir; OBS Studio ise ekran kayıt programıdır.
14. **Telefon bağlantısı kendiliğinden kopuyor.** İki kullanıcının `adb` sunucusu aynı portta çakışıyordur; Kişi 2'de `ANDROID_ADB_SERVER_PORT=5038` olmalı (§4).

### Teyit edilecekler (A tarafı)

- [ ] Webcam gerçekten 1080p60 MJPG veriyor mu (`v4l2-ctl`)?
- [ ] MindSpore Lite'ın Python paketi (MindSpore indirme sayfası) Python 3.12'yi destekliyor mu? Desteklemiyorsa PC'de ONNX Runtime kullanılır.
- [ ] Android'deki MindSpore Lite AAR sürümü, B'nin dönüştürücü sürümüyle aynı mı?
- [ ] MediaPipe Android kütüphanesinin sabitlenecek sürüm numarası (Maven).
- [ ] T1'deki "en az 5 kişi" şartı ile etik onay arasındaki ilişki (ekip kararı).
- [ ] Test edilecek Huawei telefonun modeli ve işletim sistemi Android uygulaması çalıştırıyor mu (PDF: HarmonyOS NEXT çalıştırmıyor \[Muhtemel\])?
- [ ] Yarışma kuralları MediaPipe gibi Huawei dışı hazır modellere izin veriyor mu? A için kritik: PC'de ve Android'de yüz modeli MediaPipe.
- [ ] Türkçe sesler: insan sesi mi, TTS mi; TTS sesinin lisansı.
- [ ] Depo sahibinin GitHub Pro'su (öğrenci paketi) var mı; varsa `main` koruması açılır.

### Kaynaklar

Sürüm bilgileri 13 Aralık 2026'da doğrulandı: Python bağımlılıkları `uv` ile Python 3.12 için kilitlendi, MediaPipe 1.4.0'ın Tasks arayüzü kurulup incelendi, GitHub eylemlerinin ve pre-commit kancalarının etiketleri doğrudan depolarından okundu, Makefile ve pre-commit ayarı denendi. Kaynak belge: İsabet — Proje Planı (PDF).

- [MediaPipe Face Landmarker: model indirme adresi, 478 nokta, blendshape ve dönüşüm matrisi](https://developers.google.com/edge/mediapipe/solutions/vision/face_landmarker)
- [MediaPipe sorun kaydı #6192: Solutions arayüzünün kaldırılması](https://github.com/google-ai-edge/mediapipe/issues/6192)
- [MediaPipe sorun kaydı #5588: Maven'deki yanıltıcı sürüm numarası](https://github.com/google-ai-edge/mediapipe/issues/5588)
- [PyPI: mediapipe](https://pypi.org/project/mediapipe) · [PyPI: mindspore-lite (eski 2.0.0)](https://pypi.org/project/mindspore-lite) · [PyPI: piper-tts](https://pypi.org/project/piper-tts)
- [Ubuntu hata kaydı 2069041: 24.04'te SSH soket etkinleştirme ve port değişikliği](https://bugs.launchpad.net/bugs/2069041)
- [GitHub: korumalı dalların hangi planlarda olduğu](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-protected-branches/about-protected-branches)
- [GitHub planları: Actions dakikaları](https://docs.github.com/en/get-started/learning-about-github/githubs-plans)
- [Android Gradle eklentisi 9.0 sürüm notları: en az JDK 17 ve Gradle 9.1](https://developer.android.com/build/releases/agp-9-0-0-release-notes)
- [Claude Code belgesi: CLAUDE.md, AGENTS.md ve @ ile içe aktarma](https://code.claude.com/docs/en/memory)
- [Açık kaynak Türkçe TTS modelleri ve lisansları (Piper tr\_TR-dfki)](https://www.ssdnodes.com/learn/open-source-turkish-tts-models-compared)
- Soukupová, T. ve Čech, J. (2016). Real-Time Eye Blink Detection using Facial Landmarks. EAR formülünün kaynağı.
