# ScreenShare

App Android che trasmette schermo e audio alle smart TV via **AirPlay 2**, lo stesso sistema usato da iPhone e iPad,
al posto di Miracast/Smart View. Funziona con le TV che hanno AirPlay (Samsung, Hisense, LG, Sony, TCL, Apple TV…).

**[Scarica l'APK](https://github.com/rimaturus/ScreenShare/releases/latest)** · Android 14 o successivo

## Uso

1. Telefono e TV sulla stessa rete Wi-Fi, TV accesa, AirPlay attivo nelle impostazioni della TV.
2. Tocca la TV nell'elenco. La prima volta inserisci il PIN che compare sullo schermo, poi non serve più.
3. Conferma la richiesta di cattura (Android la mostra ogni volta e non si può evitare).

| Modalità | Cosa fa |
|---|---|
| **Duplica** | La TV mostra il telefono, con qualsiasi app. I video vengono riconosciuti e riempiono da soli la TV, anche se l'app li mostra in piccolo nello schermo verticale. |
| **Schermo esterno** | La TV mostra browser, foto, video o PDF; il telefono fa da touchpad o resta libero. Si può anche condividere un link a ScreenShare da un'altra app. |

**Telefono nero** spegne i pixel del telefono mentre la TV continua: doppio tocco per tornare.
Non usare il tasto di blocco: Android interrompe la cattura quando il telefono è bloccato.

## Limiti

- Netflix, Disney+, Prime Video e simili bloccano la cattura: sulla TV l'immagine è nera.
- Alcune app non permettono la cattura dell'audio.
- Le app di altri non si possono spostare sullo Schermo esterno senza permessi di sistema.
- Il browser della TV non può accedere all'account Google (Google blocca l'accesso dai browser integrati).

## Privacy

Nessun account, pubblicità, statistica o server: lo schermo va dal telefono alla TV sulla rete locale.
Chiavi di abbinamento e registro restano sul telefono; il registro esce solo con «Condividi registro».
Internet serve al browser, che visita i siti che apri (e il controllo Safe Browsing di Android System WebView).

## Compilare

```bash
engine/build.sh && ./gradlew assembleRelease   # Go, JDK 17, SDK e NDK Android
```

GitHub Actions compila, prova l'app su un emulatore contro una finta TV e pubblica l'APK a ogni push su `main`.
Gli APK sono firmati con `signing/debug.keystore`, uguale per tutte le compilazioni ma **pubblica**: installa solo gli APK
di questa repo. Per una firma privata imposta i secret `KEYSTORE_BASE64` e `KEYSTORE_PASSWORD` (alias `screenshare`).

## Crediti e licenza

GPL-3.0. Motore AirPlay: [doubletake](https://github.com/omarroth/doubletake) (LGPL-3.0).
Ponte per Android ispirato a [android-display-mirror](https://github.com/jqssun/android-display-mirror) (GPL-3.0).
Progetto non affiliato ad Apple, Samsung o Hisense.
