# SamRemote 221 — télécommande Wi‑Fi pour Samsung UE50JU6870 (Tizen 2015)

Pilote la TV directement en local (WebSocket `ws://IP_TV:8001/api/v2/channels/samsung.remote.control`),
sans SmartThings ni compte Samsung.

## Obtenir l'APK (sans rien installer) — GitHub Actions
1. Créer un dépôt GitHub (privé possible) et y pousser ce dossier.
2. Onglet **Actions** → workflow « Build APK » (se lance tout seul à chaque push).
3. Après ~4 min : télécharger l'artefact **SamRemote221-apk** (zip contenant `app-release.apk`).
4. Sur le téléphone : ouvrir l'APK, autoriser « Installer des applis inconnues ».

Alternative : ouvrir le dossier dans Android Studio → Build → Build APK(s).

## Côté TV (à faire une fois)
- TV et téléphone sur le **même Wi‑Fi** (pas de réseau invité / isolation client sur le routeur).
- Au premier lancement, la TV affiche une demande d'accès → **Autoriser**.
- Si rien ne s'affiche ou si l'accès est refusé : Menu → Réseau → Paramètres expert →
  **Gestionnaire de connexion des périphériques** : activer « Notification d'accès »,
  et dans « Liste des périphériques » autoriser/supprimer « SamRemote 221 ».
- IP de la TV : Menu → Réseau → État du réseau. Idéalement, la fixer (bail DHCP réservé).

## Limites
- Allumer la TV depuis la veille n'est pas possible en réseau sur les modèles 2015 :
  le bouton ⏻ sert à l'éteindre.
- Le port 8001 doit répondre : test rapide depuis un PC → `http://IP_TV:8001/ms/1.0/`.

## Fonctions
Power, Source, HDMI, Muet, Volume/Chaîne (répétition à l'appui long), pavé directionnel
ou pavé tactile (glisser = flèches, toucher = OK, appui long = Retour), Smart Hub, Menu,
Guide, Outils, Info, Retour, Quitter, pavé numérique, touches couleur, lecture.
Les boutons volume physiques du téléphone pilotent le volume TV (désactivable).
Recherche automatique de la TV sur le réseau, reconnexion auto au démarrage.
