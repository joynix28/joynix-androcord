# Androcord

Enregistreur d’appels Android local, sans root. / Local Android call recorder, no root required.

## Français

Androcord enregistre vos appels téléphoniques directement sur votre téléphone. Les enregistrements restent sur l’appareil : aucun envoi vers un serveur, aucun compte requis.

### Fonctionnement

Android bloque l’accès direct aux flux audio d’appel pour les applications ordinaires. Androcord contourne cette limite proprement en lançant un petit processus d’enregistrement avec l’identité du shell Android (UID 2000), qui a le droit de capter les flux d’appel. Deux transports sont proposés :

- **Shizuku (par défaut)** : simple à mettre en place, idéal pour tester.
- **ADB intégré (option dans les réglages)** : après un appairage unique au débogage sans fil, le démon d’enregistrement tourne localement. Les appels fonctionnent ensuite en 4G et hors ligne. Après un redémarrage du téléphone, il faut relancer le démon une fois via le débogage sans fil ou USB.

### Stratégies de capture

Androcord essaie d’abord les sources d’appel classiques (montée + descente, micro + descente, appel stéréo/mono), puis des voies de secours activables dans les réglages : sortie système, micro communication, micro brut et micro caméra. Chaque stratégie est vérifiée (niveau audio réel) avant d’être retenue, et le résultat est mémorisé pour votre modèle et votre version d’Android.

### Installation

1. Téléchargez l’APK depuis la page **Releases** de ce dépôt.
2. Installez-la (autorisez l’installation depuis votre navigateur ou gestionnaire de fichiers).
3. Suivez l’assistant de démarrage : autorisations, puis Shizuku ou ADB intégré selon votre choix.
4. Passez un appel de test et vérifiez les deux côtés de la conversation.

### Compilation

Prérequis : JDK 21 et le SDK Android (compileSdk 37).

```bash
./gradlew :app:assembleDebug
```

L’APK est produite dans `app/build/outputs/apk/debug/`. Chaque push sur `main` déclenche aussi une compilation GitHub Actions qui publie l’APK dans les Releases.

### Cadre légal

Enregistrer une conversation peut être encadré par la loi selon votre pays. En France, prévenez votre interlocuteur et obtenez son accord avant d’enregistrer. Androcord ne peut pas injecter de bip dans l’oreille de l’interlocuteur : l’avertissement doit être fait oralement.

### Licence

GPL-3.0 — voir le fichier `LICENSE`.

---

## English

Androcord records your phone calls directly on your device. Recordings stay on the phone: no server upload, no account required.

### How it works

Android blocks ordinary apps from accessing call audio streams. Androcord works around this cleanly by running a small recorder process with the Android shell identity (UID 2000), which is allowed to capture call audio. Two transports are available:

- **Shizuku (default)**: easy to set up, great for testing.
- **Built-in ADB (option in Settings)**: after a one-time wireless-debugging pairing, the recorder daemon runs locally. Calls then work on mobile data and offline. After a phone reboot, start the daemon once again via wireless debugging or USB.

### Capture strategies

Androcord first tries the classic call sources (uplink + downlink, mic + downlink, stereo/mono call), then fallback paths you can toggle in Settings: system output, communication mic, raw mic and camcorder mic. Each strategy is verified against the real audio level before being kept, and the result is remembered for your device model and Android build.

### Install

1. Download the APK from this repository’s **Releases** page.
2. Install it (allow installs from your browser or file manager).
3. Follow the setup wizard: permissions, then Shizuku or built-in ADB.
4. Make a test call and check both sides of the conversation.

### Build

Requirements: JDK 21 and the Android SDK (compileSdk 37).

```bash
./gradlew :app:assembleDebug
```

The APK is produced in `app/build/outputs/apk/debug/`. Every push to `main` also triggers a GitHub Actions build that publishes the APK to Releases.

### Legal note

Recording a conversation may be regulated depending on your country. In France, tell the other party and get their consent before recording. Androcord cannot inject a beep into the other party’s earpiece: the warning must be given verbally.

### License

GPL-3.0 — see the `LICENSE` file.
