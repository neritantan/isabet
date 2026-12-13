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
8. Sahiplik tablosundaki (docs/plan.md §7) başka birinin klasörüne dokunma; gerekiyorsa docs/notlar/ altına not bırak.
9. main'e doğrudan push yok: dal + PR. Commit öncesi `make check` geçmeli.
   (Tek istisna: ilk proje iskeleti commit'i main'e doğrudan gider.)
10. tests/test_safety.py silinmez, gevşetilmez: emin olunmayan durumda
    "bir damla daha damlat" uyarısı üretilemez.
11. Gizli anahtar, parola, token dosyaya yazılmaz; .env depoya girmez.

## Komutlar
make setup · make doctor · make check · make test · make run-file VIDEO=<yol> · make t1-report DIR=<klasör>

## Zincir
kaynak → MediaPipe FaceLandmarker (VIDEO modu) → ölçümler → Model 2/3 ya da sahtesi
→ olay dedektörü → durum makinesi → uyarı yöneticisi → ses; her kare frames.jsonl'a yazılır.
