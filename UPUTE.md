# nikamp – upute

Android aplikacija za slušanje glazbe:
- **jedno polje za pretragu**: upišeš pjesmu, izvođača ili grupu, a aplikacija pronađe besplatne pjesme i skine ih jednim dodirom
- **playliste**: napraviš ih, dodaješ pjesme, slažeš redoslijed
- **equalizer**: pojasevi, gotove postavke (Rock, Pop, Jazz…) i pojačanje basa
- **svira uz ugašen zaslon**: kontrole su u obavijesti i na zaključanom zaslonu, a postoji i timer za spavanje
- glazbu koju već imaš na mobitelu možeš dodati gumbom „S mobitela”

Pretraga radi preko Jamenda, zbirke od oko pola milijuna besplatnih pjesama nezavisnih izvođača (Creative Commons). Poznate pjesme s radija ondje uglavnom nisu dostupne jer nisu besplatne.

---

## 1. Nabavi besplatni Jamendo ključ (5 minuta)

1. Otvori **https://devportal.jamendo.com** i registriraj se (besplatno).
2. Napravi novu aplikaciju („Create a new app”): za ime upiši npr. *nikamp*, a za web-stranicu bilo što, npr. `http://localhost`.
3. Dobit ćeš **Client ID**, kratki niz slova i brojeva. Zapiši ga.

Ključ upisuješ u aplikaciju kad je prvi put otvoriš. Kasnije ga možeš promijeniti ikonom zupčanika na kartici Traži.

## 2. Napravi aplikaciju na računalu

1. Instaliraj **Android Studio** (besplatno): https://developer.android.com/studio
2. Raspakiraj `nikamp.zip` u neku mapu.
3. U Android Studiju odaberi **File → Open** i otvori mapu `nikamp`.
4. Pričekaj da Studio skine sve što treba. Prvi put to traje nekoliko minuta i treba internet.
   Ako Studio ponudi nadogradnju („Upgrade Android Gradle Plugin”), slobodno je prihvati.
5. U izborniku odaberi **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
6. Kad završi, klikni **locate** u obavijesti dolje desno. Tamo je datoteka `app-debug.apk`.

## 3. Instaliraj na mobitel

**Najlakše:** pošalji `app-debug.apk` na mobitel (USB kabelom, mailom ili preko Google Drivea) i otvori je na mobitelu.
Mobitel će pitati smiješ li instalirati aplikacije iz tog izvora. Dopusti, pa dodirni Instaliraj.

**Druga mogućnost:** spoji mobitel USB kabelom, uključi „Otklanjanje pogrešaka putem USB-a” u opcijama za razvojne programere
i u Android Studiju klikni zeleni ▶ (Run).

## 4. Ako glazba stane kad ugasiš zaslon

Neki mobiteli (Xiaomi, Huawei, Samsung, Oppo) agresivno gase aplikacije radi štednje baterije.
Otvori **Postavke → Aplikacije → nikamp → Baterija** i odaberi **Bez ograničenja**.
Sama aplikacija dok je zaslon ugašen ne crta ništa i ne koristi internet, nego radi samo zvuk.

---

Tehnički: Kotlin, Jetpack Compose, Media3 ExoPlayer + MediaSessionService, android.media.audiofx Equalizer/BassBoost,
Jamendo API v3. Najmanja podržana verzija je Android 8.0.
