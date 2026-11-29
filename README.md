# Mes cours de 6e — application Android

L'application reprend l'interface de la page web « Mes cours de 6e » (cours une étape à la fois,
dessins, minuteurs, exercices autocorrigés, lecture à voix haute, retours de l'enfant, réglages de confort)
et la relie à Android :

- **Création des cours avec Claude** : ta clé API Claude, chiffrée sur le téléphone (jamais dans le code).
- **Lecture à voix haute** : la synthèse vocale d'Android, en français.
- **Partage entre téléphones** : Firebase (gratuit pour cet usage), facultatif.
- **Échange avec la page web** : export / import d'un fichier de cours.

## 1. Obtenir l'APK

**Avec GitHub (recommandé).** À chaque envoi sur la branche `main`, GitHub fabrique l'APK
et le publie dans la page **Releases** du dépôt, version « Dernière version de l'application ».
Ouvre cette page sur le téléphone et touche `mes-cours-6e.apk`
(lien direct : https://github.com/Seiyaben/cours6/releases/latest).

**Avec Android Studio.** Ouvre ce dossier, attends la synchronisation Gradle, puis
*Build > Build App Bundle(s) / APK(s) > Build APK(s)*.
Si tu as modifié `web/index.html` ou `web/shim.js`, lance d'abord `python3 tools/build_app_html.py`.

**Installer.** Copie l'APK sur le téléphone et ouvre-le. Android demande d'autoriser
« l'installation d'applications inconnues » pour l'application qui ouvre le fichier (Fichiers, Chrome…).
L'APK est toujours signé avec la même clé (`app/debug.keystore`) : une nouvelle version s'installe
par-dessus l'ancienne sans perdre les cours.

## 2. Clé API Claude (téléphone du parent seulement)

1. Va sur https://console.anthropic.com, crée un compte, ajoute un moyen de paiement (quelques euros suffisent).
2. *API Keys > Create Key*, copie la clé (`sk-ant-...`).
3. Dans l'application : **Espace parent > Réglages de l'agent > Clé API Claude**, colle la clé, **Enregistrer la clé**.

Un cours avec dessins coûte environ 0,10 à 0,25 €. Le modèle utilisé est Claude Opus 5.5.
Dans **Réglages de l'agent > Plafond de coût par cours**, choisis le montant maximum (0,30 € par défaut) :
Claude s'arrête avant de le dépasser. Le coût réel s'affiche sous l'aperçu de chaque cours.

La création continue en arrière-plan : tu peux changer d'application ou verrouiller le téléphone.
Une notification indique l'avancement, puis « Le cours est prêt ». Même si l'application a été fermée,
le cours terminé t'attend dans l'Espace parent.

## 3. Partage automatique entre téléphones (Firebase, gratuit)

À faire une seule fois (environ 10 minutes) :

1. https://console.firebase.google.com > **Ajouter un projet** (par exemple « cours-6e »). Google Analytics n'est pas utile.
2. **Build > Authentication > Commencer**. Dans *Sign-in method*, active **Anonyme** et **Adresse e-mail/Mot de passe**.
3. Toujours dans Authentication, onglet *Users* > **Ajouter un utilisateur** : ton e-mail et un mot de passe.
   C'est le **compte parent** (différent du mot de passe de l'Espace parent).
4. **Build > Firestore Database > Créer une base de données**, emplacement `eur3 (Europe)`, mode production.
5. Onglet **Règles** : colle le contenu du fichier `firestore.rules`, remplace `ADRESSE_DU_PARENT` par l'e-mail du
   compte parent, puis **Publier**.
6. Roue dentée > **Paramètres du projet** : note l'**ID du projet** et la **Clé API Web** (`AIza...`).

Puis, sur chaque téléphone : **Espace parent > Cours et retours > Partage entre téléphones** :

- **Ton téléphone** : ID du projet, clé web, e-mail et mot de passe du compte parent. Tu peux créer et modifier les cours.
- **Le téléphone de l'enfant** : seulement l'ID du projet et la clé web (laisse l'e-mail vide). Il lit les cours et envoie ses retours.

Les téléphones se mettent à jour à l'ouverture de l'application, puis toutes les 2 minutes.
Les cours restent lisibles sans Internet.

**Prénom de l'enfant** : réglé dans *Espace parent > Cours et retours*, il s'affiche sur l'accueil (« Bonjour … »).
Pour qu'il arrive sur le téléphone de l'enfant, recolle le fichier `firestore.rules` à jour dans Firebase (Firestore > Règles),
en remettant ton e-mail à la place de ADRESSE_DU_PARENT.

**Devoirs corrigés** : onglet « Mes devoirs ». Le parent (mot de passe de l'Espace parent) prend le devoir en photo,
Claude propose une correction bienveillante, visible ensuite sur les deux téléphones. Pour le partage, les règles
`firestore.rules` à jour doivent être collées dans Firebase.

**Notification « Nouveau cours disponible »** : quand le partage est actif, chaque téléphone vérifie
environ toutes les 15 minutes, même application fermée, et affiche une notification si un cours est arrivé.
Android peut retarder la vérification quand le téléphone économise la batterie.
Pour la désactiver : case « Prévenir par une notification » dans le même écran.

Limites gratuites de Firebase (formule Spark) : 50 000 lectures et 20 000 écritures par jour, 1 Go stocké.
Une famille en utilise quelques centaines par jour.

## 4. Passer les cours de la page web à l'application

Sur la page web : **Espace parent > Cours et retours > Exporter les cours**.
Dans l'application : même endroit, **Importer un fichier**. Les cours déjà présents ne sont pas copiés deux fois.

## Structure du projet

- `web/index.html` : l'interface (la même que la page web). `web/shim.js` : le pont vers Android.
- `tools/build_app_html.py` : assemble les deux dans `app/src/main/assets/app.html`.
- `app/src/main/java/.../MainActivity.kt` : la WebView, les fichiers, le bouton retour.
- `Bridge.kt` : les fonctions Android appelées par la page (données, Claude, voix, fichiers, partage).
- `ClaudeService.kt` : l'appel à Claude avec le SDK Java officiel d'Anthropic.
- `FirebaseSync.kt` : la synchronisation Firestore (API REST, pas de `google-services.json`).
- `Secrets.kt` : la clé API chiffrée (Android Keystore).
- `firestore.rules` : les règles de sécurité à coller dans Firebase.
