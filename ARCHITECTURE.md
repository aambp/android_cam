# Vigilis — plan du code

| Fichier | Rôle |
|---|---|
| `Core.kt` | Application, état partagé (`AppState`), réglages (`Prefs`), vibrations, captures en attente, enregistrement MediaStore |
| `MainActivity.kt` | Thème, navigation (Accueil / Galerie / Réglages), raccourcis, démarrage auto de la pastille |
| `HomeScreen.kt` | Écran d'accueil : caméra, pastille, stockage |
| `GalleryScreen.kt` | Galerie des captures et vidéos |
| `SettingsScreen.kt` | Réglages et fonctions activables |
| `Components.kt` | Composants UI partagés (cartes, puces, lignes de réglage) |
| `RecordingService.kt` | Caméra en arrière-plan (écran éteint), lampe, découpage |
| `OverlayService.kt` | Service de la pastille : cycle de vie, autorisation de capture, notification |
| `Bubble.kt` | Pastille : gestes, languette de bord, palette |
| `Capture.kt` | Capture instantanée, capture longue, aperçu flottant |
| `ScreenRecording.kt` | Enregistrement d'écran, pause, vignette caméra |
| `ScreenEncoder.kt` | Encodage H.264 + AAC (son interne / micro) → MP4 |
| `Stitcher.kt` | Assemblage de la capture longue |
| `EditorActivity.kt`, `EditCanvas.kt` | Éditeur : rogner, annoter, flouter |
| `ProjectionActivity.kt` | Demande d'autorisation de capture Android |
| `Tiles.kt` | Tuiles Réglages rapides |
| `Scheduler.kt` | Démarrage programmé, démarrage au boot |
| `Updater.kt` | Mise à jour automatique depuis les releases GitHub |
