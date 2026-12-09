# Passage à `extensions-lib` v17 — plan de migration

> Branche `feature/extensions-lib-v17`, worktree `v17`, basée sur `dev` (`e3b5a988`).
> Document de travail : à supprimer ou déplacer avant le merge final si tu préfères.
> Dernière vérification de l'upstream : tag `v17` de `aniyomiorg/extensions-lib` (10 commits, pas de release notes — tout ce qui suit vient du diff `v16…v17` et du code source).

---

## 1. Contexte et règles du jeu

- Dépendance actuelle : `com.github.aniyomiorg:extensions-lib:v16` (`gradle/libs.versions.toml:36`).
- Cible : **100 % v17 strict**, pas la version « à moitié » de `sb-extensions-source` (§4 bis).
- Décision : on reste sur le JitPack `aniyomiorg` + migration `memo`, **option B (vendoriser la lib) écartée**.

### 1.1 Matrice de compatibilité des apps (vérifiée dans leur code, 09/12/2026)

| App | Version lue où | Versions acceptées | Comportement |
|---|---|---|---|
| **Animiru** (`animiruorg/Animiru`, commit `e2639f3`) | `aniyomix.extensionLib` dans le manifeste, sinon le **majeur du `versionName`** | **14, 16, 17** (`SUPPORTED_LIB_VERSIONS`) | **stricte** : `supportsRelatedAnime` est **abstrait** partout (absent de `AnimeHttpSource`/`AnimeCatalogueSource` → toute source doit l'implémenter, sinon **ça ne compile pas**) ; `getRelatedAnimeList` a un défaut qui jette `Exception("Stub!")` (`AnimeCatalogueSource:61`), donc ça compile mais ça casse à l'appel si on déclare `supportsRelatedAnime = true` sans l'implémenter. `getAnimeEpisodeUpdate`/`getAnimeSeasonUpdate` bridge **en parallèle** (`supervisorScope` + `async`) vers les méthodes dépréciées. `getVideoThumbnails` et `createHttpServer` ont des défauts sûrs (`null`), `getImageTile` a un **vrai décodage par défaut** (`BitmapFactory` + headers). `Video`/`Hoster` gardent `internalData` + un constructeur legacy `HIDDEN`. |
| **AniZen** (`salmanbappi/AniZen`, v0.6.3 = commit `9af2dd2c`) | `aniyomix.extensionLib`, sinon `tachiyomix.extensionLib`, sinon majeur du `versionName` (`ExtensionLoader.kt:58-59`, `:297-308`) | **12 → 17** (`LIB_VERSION_MIN`/`MAX`) | bridge **séquentiel** vers les méthodes dépréciées (`AnimeSource.kt:96-114`) ; `supportsRelatedAnime` a un défaut `false` via l'alias `supportsRelatedAnimes` (`CatalogueSource`), **mais `AnimeHttpSource.kt:287` le force à `true`** → nos sources héritées d'`AnimeHttpSource` seraient vues « avec relations » : le `false` explicite de la décision (c) est **nécessaire**, pas cosmétique. Shims de compat ext-lib 16. |
| **Anikku** (`komikku-app/anikku`) | majeur du `versionName` | **12 → 16** (`LIB_VERSION_MIN`/`MAX`) | **refuse 17** (`UnsupportedLibVersion`) → gate de release. |

Conséquences directes :

1. Le majeur du `versionName` est le **signe de piste** lu par les apps : aujourd'hui `PluginExtensionLegacy.kt:65` code `versionName = "16.$versionCode"`. Il devra passer à `"17.$versionCode"`, sinon Animiru nous croit en lib 16 et Anikku continuera de charger des extensions v17 (crash sur `memo`).
2. On peut aussi déclarer explicitement `<meta-data android:name="aniyomix.extensionLib" android:value="17"/>` (notre build ne le fait pas aujourd'hui) : Animiru le préfère au `versionName`.
3. « 100 % strict » ne coûte **presque rien de plus** que le bump : `supportsRelatedAnime` (abstrait) se règle dans chaque **classe source** (23 classes concrètes : 21 modules, deux modules en exposent deux), `getRelatedAnimeList` une seule fois dans `core.Source`. Les extensions qui veulent de vraies relations surclassent ensuite.
4. **Règle** : ne rien merger sur `dev`/`main` tant qu'Anikku n'a pas le support v17. La branche reste expérimentale, `dev` reste en v16.
5. Le bump est **atomique** : dès que `aniyomi-lib = v17`, `internalData` devient une erreur de compilation (`DeprecationLevel.ERROR`) sur ~67 sites. Impossible de bumper sans migrer.


---

## 2. Ce que v17 apporte exactement

### 2.1 Bloquant : `internalData` → `memo`

```kotlin
// v17, model/Hoster.kt
class Hoster(
    val hosterUrl: String = "",
    val hosterName: String = "",
    val videoList: List<Video>? = null,
    @Deprecated("Use memo instead", level = DeprecationLevel.ERROR)
    val internalData: String = "",
    val lazy: Boolean = false,
    val memo: JsonObject = JsonObject(emptyMap()),
)

// idem sur Video (internalData passe en ERROR, memo ajouté)
```

- `memo` est un `kotlinx.serialization.json.JsonObject`, non visible par l'utilisateur, destiné aux données internes de la source.
- Nos payloads actuels (`LinkSet`, `MediaUrl`, `[[urls]]`) sont des **chaînes JSON** : il faut les convertir dans les deux sens.

### 2.2 API combinée de mise à jour (remplace les `fetch` séparés)

```kotlin
// AnimeSource (v17)
suspend fun getAnimeEpisodeUpdate(anime: SAnime, episodes: List<SEpisode>, fetchDetails: Boolean, fetchEpisodes: Boolean): SAnimeEpisodeUpdate
suspend fun getAnimeSeasonUpdate(anime: SAnime, seasons: List<SAnime>, fetchDetails: Boolean, fetchSeasons: Boolean): SAnimeSeasonUpdate

class SAnimeEpisodeUpdate(val anime: SAnime, val episodes: List<SEpisode>)
class SAnimeSeasonUpdate(val anime: SAnime, val seasons: List<SAnime>)

// dépréciés mais toujours présents
suspend fun getAnimeDetails(anime: SAnime): SAnime
suspend fun getEpisodeList(anime: SAnime): List<SEpisode>
suspend fun getSeasonList(anime: SAnime): List<SAnime>
```

- Les drapeaux `fetchDetails`/`fetchEpisodes` (et `fetchSeasons`) disent quoi aller chercher ; ce qui n'est pas demandé doit être **retourné tel quel** (`anime`, `episodes`/`seasons` passés en paramètre).
- AniZen **a un bridge** : son `getAnimeEpisodeUpdate` par défaut appelle `getAnimeDetails`/`getEpisodeList`. Donc ne rien migrer ne casse pas — mais on perd l'intérêt (un seul passage réseau, flags respectés).
- `SAnime.initialized` : l'app s'appuie dessus pour décider d'appeler la mise à jour. À ne mettre à `true` que quand le rafraîchissement a réellement abouti.

### 2.3 Métadonnées libres

- `SAnime.memo: JsonObject`, `SEpisode.memo: JsonObject` (en plus de `Hoster.memo`/`Video.memo`).
- `SAnime.status` : `UNKNOWN=0, ONGOING=1, COMPLETED=2, LICENSED=3, PUBLISHING_FINISHED=4, CANCELLED=5, ON_HIATUS=6, UPCOMING=7` (`SAnime.kt:61-68`).

### 2.4 Animés liés

```kotlin
val supportsRelatedAnime: Boolean
suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation>

class AnimeRelation(val name: String, val animes: List<SAnime>)
```

- Appelé **seulement** si `supportsRelatedAnime == true`.
- Chaque `SAnime` retourné doit avoir `url`, `title`, `thumbnail_url` remplis.

### 2.5 Aperçus au seeking (trickplay)

```kotlin
// AnimeHttpSource
open suspend fun getVideoThumbnails(video: Video): ThumbnailInfo? = throw Exception("Stub!")
open suspend fun getImageTile(url: String): Bitmap? = throw Exception("Stub!")

class ThumbnailInfo(val tileInfo: List<TileInfo>, val imageTileUrls: List<String>)
data class TileInfo(
    val imageIndex: Int, val timeMs: Long,
    val x: Int, val y: Int, val width: Int, val height: Int,
)
```

- `getVideoThumbnails` décrit la planche (VTT/sprite) ; `getImageTile` décode une tuile en `Bitmap` (l'extension décide du décodage).

### 2.6 Serveur local + torrent

```kotlin
open class HttpServer : NanoHTTPD(0) {
    val url: String              // http://127.0.0.1:<port>
    companion object { const val PLACEHOLDER_URL = "http://localhost:1" }
}

// torrentutils
object/class TorrentUtils, TorrentFile, TorrentInfo
```

- `HttpServer` : l'app démarre/arrête le serveur ; utile pour servir un flux local (déchiffrement, torrent, concat).
- `AnimeHttpSource.createHttpServer(): HttpServer?` (défaut `null`).
- `TorrentUtils`/`TorrentFile`/`TorrentInfo` : pour les sources torrent (nos deux modules `torrentio`).
- L'index de store gagne `Extension.isTorrent`.

### 2.7 Index de store en protobuf

`index/index.proto` (105 lignes) — schéma d'index de dépôt, équivalent JSON accepté, gzip optionnel :

```proto
message Index { string name; string badgeLabel; string signingKey; Contact contact;
                oneof extensions { ExtensionList extensionList; string extensionListUrl; } }
message Extension { string name; string packageName; Resources resources; string extensionLib;
                    int64 versionCode; string versionName; ContentWarning contentWarning;
                    bool isTorrent; repeated Source sources; }
message Source { int64 id; string name; string language; string homeUrl;
                 repeated string mirrorUrls; optional string message; }
enum ContentWarning { ... SAFE = 1; MIXED = 2; NSFW = 3; }
```

Notre CI publie aujourd'hui `index.min.json` au format keiyoushi (`create-repo.py`, `signingKeyFingerprint`). Le proto est un format de **store** plus riche.

### 2.8 Divers (sans impact attendu)

- `network/HttpException.kt` ajouté dans la lib (nous avons notre `Throwable.safeHttpCode` maison dans `core/utils/Helpers.kt:305` — possible dédoublonnage).
- `Requests.kt`, `OkHttpExtensions.kt`, `NetworkHelper.kt`, `JsonExtensions.kt`, `CoroutinesExtensions.kt` : ajouts mineurs.
- Les helpers `popularAnimeRequest/Parse`, `searchAnimeRequest/Parse`, `latestUpdatesRequest/Parse`, `animeDetailsRequest/Parse`, `episodeListRequest/Parse`, `videoListRequest/Parse` passent en `open` + dépréciés avec corps `throw Exception("Stub!")`. **Nous n'en dépendons pas** : nos sources implémentent déjà l'API publique (`getPopularAnime`, `getEpisodeList`, …). À vérifier quand même au premier build.

---

## 3. Inventaire chez nous

- 21 modules : 19 `src/fr` + `src/all/{torrentio,torrentioanime}`, 1 `lib-multisrc` (`madara`).
- 68 fichiers Kotlin / 15 369 lignes dans `src`, 14 644 dans `core`, 18 fichiers de tests (`samples/`).
- Surclassements actuels :

| Méthode | Fichiers |
|---|---|
| `getAnimeDetails` | 22 |
| `getEpisodeList` | 21 |
| `getSeasonList` | 10 |
| `getHosterList` | 22 |
| `getVideoList` | 22 |
| `getFilterList` | 1 |

- `internalData` : **67 occurrences / 21 fichiers** : 41 en argument nommé (ceux qui cassent) + 25 lectures `.internalData` + 1 divers :

| Fichier | Occ. |
|---|---|
| `src/fr/movix/.../BaseMovix.kt` | 11 |
| `src/fr/extensiontest/.../ExtensionTest.kt` | 9 |
| `src/fr/wiflix/.../Wiflix.kt` | 5 |
| `src/fr/dessinanime/.../DessinAnime.kt` | 4 |
| `src/fr/animeultime/.../AnimeUltime.kt` | 4 |
| `src/fr/animesama/.../AnimeSama.kt` | 4 |
| `src/fr/voiranime/.../VoirAnime.kt` | 3 |
| `src/fr/franime/.../FrAnime.kt` | 3 |
| `src/fr/animesama/.../legacy/LegacyAnimeSama.kt` | 3 |
| `src/fr/waveanime`, `src/fr/southtv`, `src/fr/movix/MovixAnime`, `src/fr/lesporoiniens`, `src/fr/animesamafan`, `src/all/torrentio*` | 2 chacun |
| `core/.../source/Source.kt`, `core/.../monitoring/SourceAuditor.kt`, `src/fr/movix/Movix.kt`, `src/fr/dessinanime/dto/Dto.kt`, `src/fr/animesama/model/LinkSet.kt` | 1–2 |

---

## 4. Plan de migration

### Phase 0 — Bump + `memo` + socle strict (bloquant, atomique)

0. **Harnais d'abord** (repo séparé `anime-extension-tester`) : `memo` dans `TestRunner`/`SafeModelMapper` + targets v17 + profil `--strict` (cf. §4 ter), test local sur un sample v16, puis **release/tag** (le CI télécharge un release).
1. `gradle/libs.versions.toml` : `aniyomi-lib = v17`.
2. `gradle/build-logic/src/main/kotlin/PluginExtensionLegacy.kt:65` : `versionName = "17.$versionCode"` (ou `"$libMajor.$versionCode"`). C'est ce que lisent Animiru et Anikku quand le manifeste ne déclare pas `aniyomix.extensionLib`.
3. Manifeste : ajouter `<meta-data android:name="aniyomix.extensionLib" android:value="17"/>` dans `core/src/main/AndroidManifest.xml` (là où vivent les placeholders `extClass`/`nsfw`), avec une valeur **entière** : Animiru lit avec `getInt`. Vérifier sur un APK réel (`aapt dump xmltree`), pas de manifeste fusionné dans ce worktree.
4. **Socle strict dans `core.Source`** :
   - `abstract override val supportsRelatedAnime: Boolean` (pas de défaut : chaque classe source doit **choisir**, décision (c)) ;
   - `override suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation> = emptyList()` (défaut sûr) ;
   - `override suspend fun getAnimeEpisodeUpdate(...)` / `getAnimeSeasonUpdate(...)` : bridge générique vers `getAnimeDetails`/`getEpisodeList`/`getSeasonList` (respect des flags), pour que les apps aient le chemin v17 même avant la migration par extension.

   Seul `supportsRelatedAnime` est **abstrait** : c'est lui qui bloquerait la compilation s'il n'était pas implémenté. Les deux `getAnime*Update` ont des défauts (`Stub!`) dans `AnimeCatalogueSource`, donc le bridge de `core` est un choix de cohérence (flags respectés, un seul passage), pas une obligation de compilation.
5. Helper `memo` dans `core` :

   ```kotlin
   /** Sérialise un payload maison dans le `memo` d'un hoster/vidéo. */
   fun Json.encodeMemo(element: JsonElement): JsonObject = element.jsonObject
   // ou : fun LinkSet.toMemo(json: Json): JsonObject = json.parseToJsonElement(toJsonString(json)).jsonObject
   ```
6. Écriture : `Hoster(..., memo = LinkSet(seasonPath, links).toMemo(json))`.
   Lecture : `hoster.memo.toString()` → `parseAs<LinkSet>(json)` (le `toString()` d'un `JsonObject` produit du JSON compact valide).
7. Passer **tous** les fichiers de l'inventaire §3, y compris `SourceAuditor` (audit des hosters) et `extensiontest`.
8. Garde-fou : `grep -rn "internalData" src core` ne doit plus renvoyer que des champs maison (DTO de `dessinanime`), à renommer au passage ; plus aucune utilisation de `Hoster`/`Video.internalData`.

> Astuce de vérification : `grep -rn "internalData =" src core` doit être vide (41 sites de départ), puis `grep -rn ".internalData" src core` doit l'être aussi (25 lectures).

### Phase 1 — API combinée

- Implémenter `getAnimeEpisodeUpdate` dans chaque source ; logique = `getAnimeDetails` + `getEpisodeList` fusionnés, avec `fetchDetails`/`fetchEpisodes` respectés.
- `getAnimeSeasonUpdate` pour les 10 qui ont des saisons.
- Supprimer les surclassements dépréciés une fois migrés (le bridge de l'app ne sert alors plus).
- Bénéfice : un seul passage par refresh, et `initialized`/statut cohérents.

### Phase 2 — Cas anime-sama « à venir / 0 épisode »

Idée validée : le site publie des fiches pour des animés pas encore sortis, avec une saison vide. Avec l'API combinée, la vérification est immédiate puisque détails et épisodes arrivent **ensemble** :

- `getAnimeEpisodeUpdate(anime, episodes, fetchDetails = true, fetchEpisodes = true)`
  → si le hub ne déclare aucun panneau/épisode et que le statut du site est « à venir » :
  - `updated.status = SAnime.UPCOMING`
  - `episodes` retourné = `emptyList()`
  - `updated.initialized = true` (rafraîchissement réussi, ne pas relancer en boucle)
- Test pratique : ajouter une œuvre à venir (ex. une fiche avec « Épisodes=0 »), lancer `GET_EPISODE_LIST` + `GET_DETAILS` dans le harnais, vérifier `status == 7` et `episodes.size == 0`.
- Garde-fou : ne pas marquer `UPCOMING` une œuvre **terminée** dont la page n'a simplement plus de liens.

### Phase 3 — Animés liés

- `supportsRelatedAnime = true` quand la fiche expose un bloc (site par site).
- Piste anime-sama : les **saisons du hub** sont déjà des `SAnime` → groupe `AnimeRelation("Saisons", …)` gratuitement, plus le vrai bloc « Voir aussi » si présent.
- Idées d'autres groupes : « Saisons », « Films », « OAV », « Recommandés » (site par site).
- Le harnais a déjà un target `FETCH_RELATED`, mais il appelle `fetchRelatedAnimeList` par réflexion : à adapter à `getRelatedAnimeList` (v17) pour tester.

### Phase 4 — Statut `UPCOMING` + `memo` maison

- Mapping du statut de chaque site (ONGOING/COMPLETED/ON_HIATUS/UPCOMING/CANCELLED).
- `memo` sur `SAnime`/`SEpisode` pour des données annexes uniquement : **ne pas** y déplacer `MediaUrl`, qui est la clé primaire (`anime.url`). À noter : `SAnime.memo` est persisté par Animiru mais **pas par AniZen** (pas de colonne) → aucune logique inter-sessions dessus.

### Phase 5 — Index protobuf (infra seule)

- Générer `index.pb` (+ `index.json` équivalent, gzip optionnel) dans `create-repo.py`/`merge-repo.py` à partir des mêmes données que `index.min.json`.
- Conserver l'ancien `index.min.json` (apps historiques) ; AniZen lit les deux.
- Points à valider : `signingKey` (empreinte), `resources.apkUrl`/`iconUrl`, `sources[]` (id/nom/langue/homeUrl/mirrors/message), `contentWarning`, `isTorrent` pour `torrentio*`.
- Aucun travail par extension.

### Phase 6 — Thumbnails de seeking (**dans cette branche**, un max d'extracteurs)

Objectif : `getVideoThumbnails`/`getImageTile` généralisés à un maximum de nos 33 extracteurs (`core/.../extractors/`). La brique est mutualisée, le travail par host est petit si le host expose une planche.

**Architecture (dans `core`)**

1. `core/.../utils/video/VideoThumbnails.kt` : parseur + tests (port de la recette sb) :
   - WebVTT : `^\s*((?:\d+:)?\d+:\d+(?:\.\d+)?)\s*-->` + `#xywh=(\d+),(\d+),(\d+),(\d+)`, URLs relatives résolues, credentials retirés (`Authorization`/`Proxy-Authorization`/`Cookie`) ;
   - HLS : `#EXT-X-IMAGE-STREAM-INF` (uri + `#EXT-X-TILES`/WebVTT de la piste image) ;
   - sortie : `List<TileInfo>` + `imageTileUrls` + headers.
2. `ExtractedSource` gagne un **hint** `thumbnails: ThumbnailHint?` (vttUrl / imageUrls / referer) ; `Source.kt` le recopie dans `Video.memo["thumbnails"]` au moment de construire `finalVideo`.
3. `core.Source.getVideoThumbnails(video)` : lit `video.memo`, parse (cache mémoire par URL), retourne `ThumbnailInfo` ; `getImageTile(url)` : `client.get(url, headers mis en cache).use { BitmapFactory.decodeStream(...) }` (défaut de la lib est équivalent, on garde le nôtre pour les en-têtes par host).
4. Découverte **partagée** : `JWplayerExtractor` et `PlaylistUtils` détectent `tracks: [{file: "…vtt", kind: "thumbnails"}]` et `#EXT-X-IMAGE-STREAM-INF`, pour éviter de recoder le parseur 33 fois.

**Audit des extracteurs** (statut au 09/12, à compléter host par host) :

| Famille | Extracteurs | Statut |
|---|---|---|
| JWPlayer dépacké | `Uqload`, `Dood`, `StreamWish/Hide`, `Filemoon`, `Vidara`, `Vidzy`, `Vudeo`, `StreamVid`, `StreamHub`, `Vido`, `Lulu`, `Voe` (une partie) | **Uqload confirmé** (VTT `_sli.vtt`, sprite `.jpg`) ; les autres à sonder : même page JW, souvent une piste `tracks` |
| HLS | `Vidmoly`, `Streamtape`, `Upstream`, `Minochinos`, `Waveplayer`, `Streamix`, `FSVid` | Vidmoly **non** (pas d'image stream) ; chercher `#EXT-X-IMAGE-STREAM-INF` |
| Hors sujet | `Sendvid`, `Okru`, `Sibnet`, `GoogleDrive`, `VK`, `Mymail`, `Kakaflix`, `Kokoflix`, `Abyss`, `Embed4me` | probablement aucun (lecteur maison / direct) |

**Méthode par host** (≈ 1–2 h si la planche existe) : récupérer un embed réel, dépacker le config JW ou lire le master HLS, vérifier la présence de la piste, brancher le hint, ajouter le test `GET_VIDEO_THUMBNAILS` dans le sample de l'extension concernée.

**Chiffrage** : brique + transport + tests **0,5–1 j** ; audit des 33 (≈ 2 h) ; implémentation des hosts qui publient une planche **1–3 j** selon le nombre (Uqload déjà validé).

### Phase 7 — Torrent (`HttpServer` + `torrentutils`, **dans cette branche**)

- `HttpServer` (NanoHTTPD est `compileOnly` dans la lib → ajouter la dépendance au classpath) + `TorrentUtils`/`TorrentFile`/`TorrentInfo` pour `torrentio`/`torrentioanime`, 8–13 j.
- Ordre proposé : d'abord `TorrentUtils` (lecture des métadonnées magnet/fichiers) sur les 2 modules, puis `createHttpServer()` pour servir les segments, puis tests de lecture.
- Points d'attention : le serveur doit rester sans état partagé avec la source (plusieurs instances possibles), `PLACEHOLDER_URL` dans les URLs vidéo, et vérifier le comportement dans Animiru/AniZen (les deux savent démarrer le serveur).

---

## 4 bis. Retour d'expérience : `salmanbappi/sb-extensions-source`

Regardé le 09/12/2026 (branche `master`, ~3 700 fichiers, dernier push 08/12). C'est le dépôt d'extensions de l'auteur d'AniZen, déjà passé à v17. Leur stratégie est **très différente de la nôtre**, et instructive.

### Leur approche : lib vendorée, pas de `memo`

- Ils ne consomment plus le JitPack : `settings.gradle.kts` fait `include(":extensions-lib")` (+ `:compiler`), avec un module Android local (`namespace = "eu.kanade.tachiyomi.animeextensions"`, `extensions-lib/`).
- Ce module expose bien l'API v17 (`getAnimeEpisodeUpdate`, `getRelatedAnimeList`, `supportsRelatedAnime`, `getVideoThumbnails`, `getImageTile`, `createHttpServer`) **mais garde les modèles v16** : `data class Video(…, val internalData: String = "", …)` **sans `memo`** et **sans** le `DeprecationLevel.ERROR`. Ils n'ont donc **rien migré** : `internalData` reste utilisé partout.
- Ça fonctionne parce que l'app (AniZen) fournit un constructeur de compatibilité `@Deprecated(…, level = HIDDEN)` « Used only for compatibility with ext lib 16 » : les appels compilés en forme v16 se lient à ce constructeur au runtime.
- Ce qu'ils ont réellement adopté :
  - **13 sources** avec `override suspend fun getVideoThumbnails` (dont `anidap`, `animex`, `lunar`) et **2** qui passent par `fetchVideoThumbnails` (API KMK : `reanime`, `gotaku`) ;
  - **1 seule** avec `getRelatedAnimeList` (`allanime`) ;
  - **0** n'utilise `createHttpServer` de la lib ; `moviebox` a son propre serveur NanoHTTPD vendoré (`lib/m3u8server`), `anipm` n'en a pas ;
  - **0** surclassement de `getAnimeEpisodeUpdate` (ils laissent le bridge de l'app faire `getAnimeDetails` + `getEpisodeList`).

### La recette thumbnails (à reprendre telle quelle)

1. Helper dans leur `core` : `keiyoushi/source/model/VideoThumbnails.kt` + **test JUnit** de 68 lignes.
   - parse du **WebVTT** : `^\s*((?:\d+:)?\d+:\d+(?:\.\d+)?)\s*-->` pour le timing, `#xywh=(\d+),(\d+),(\d+),(\d+)` pour la tuile ;
   - URLs relatives résolues contre l'URL du `.vtt` ;
   - `fromVtt(response)` récupère l'URL finale et les headers du VTT, en retirant les credentials (`Authorization`, `Proxy-Authorization`, `Cookie`) ;
   - cues sans aire ou illisibles ignorés ; `null` si aucune tuile.
2. Le **VTT est porté par la vidéo** : l'extracteur met `internalData = "$PREFIX$vttUrl\n$referer"` (chaque source a son préfixe : `thumbs:`, `thumbnails_vtt::`, `thumbnails:`), et `getVideoThumbnails(video)` vérifie le préfixe, fetch le VTT avec le `Referer`, parse, et retourne `ThumbnailInfo(tileInfo = tiles.map { TileInfo(…) }, imageTileUrls = urls)`.
3. `getImageTile(url)` n'a pas de paramètre headers → la source **mémorise** `imageTileHeaders: Map<String, Headers>` au moment du `getVideoThumbnails`, puis `client.get(url, headers).use { BitmapFactory.decodeStream(it.body.byteStream()) }`.
4. Pièges qu'ils ont corrigés en prod (leur log de commits) :
   - certains hosts exigent le `Referer` mais rejettent `Origin`/`Accept` sur le VTT et les tuiles (`Anidap`, `Animex`) ;
   - ne pas propager les cookies/credentials au CDN des tuiles ;
   - assainir les URLs malformées (IP/protocole) avant de fetcher ;
   - mipmap/`ic_launcher` et bumps de version par extension à chaque itération.

### Conséquence pour nous

- Ça confirme que **`getAnimeEpisodeUpdate` est optionnel** : personne ne l'a implémenté, l'app bridge fait le travail. À garder pour la fin (ou seulement pour anime-sama « à venir », où l'API combinée apporte une vraie garantie de cohérence).
- Sur les thumbnails, la brique manquante n'est pas le code mais **la source de sprites** : leurs 13 sources s'appuient sur des hosts (megaplay, anidap, animex, miroirs hianime) qui publient un `thumbnails.vtt`. **Correction (09/12) : Uqload en publie un aussi** — voir §10 ; la fonctionnalité est donc faisable dès maintenant pour nos sources Uqload.
- Deux stratégies possibles pour le bump, à trancher :
  - **A (notre plan actuel)** : JitPack `v17` + migration `memo` (41 sites). Propre, suit l'upstream, mais dépend d'AniZen ≥ 0.6.3 et Anikku v17.
  - **B (celle de sb)** : vendoriser la lib dans le repo, garder `internalData`, n'ajouter que les API v17 utiles. Zéro migration `memo`, mais on possède un fork de la lib et on dépend du constructeur de compatibilité de l'app.
- Si on reste en **A**, la recette thumbnails se transpose : le VTT voyage dans `memo` (`video.memo["thumbnails"] = …`) au lieu de `internalData`, et `getImageTile` garde son cache d'en-têtes.

## 4 ter. Le harnais `anime-extension-tester` : `memo` + mode strict

Le harnais n'a **pas** de notion de version de lib : il lie un seul jar d'API (`libs/anizen-source-api.jar`, celui d'AniZen 0.6.3, v17-capable). Le jar upstream v17 est un **stub** (`SAnime.create()`, `network`, `client` jettent `Stub!`) et le harnais appelle `SAnime.create()` (`SafeModelMapper.kt:56,83`) : impossible de l'utiliser tel quel. Un jar bâti sur l'API d'Animiru serait possible (son `source-api` est JVM, `create()` réel) mais lourd (`core.common`, `injekt`, `metro`, `rxjava`, `jsoup`, `nanohttpd`) et **pas plus strict** : Animiru bridge les updates en parallèle.

Le mode strict se fait donc **dans les tests**, en appelant l'API v17 directement (sans passer par les bridges) :

| Ajout | Ce que ça vérifie |
|---|---|
| target `GET_ANIME_EPISODE_UPDATE` (4 combinaisons de `fetchDetails`/`fetchEpisodes`) | bridge utilisé, flags ignorés, double fetch |
| target `GET_RELATED` (nom v17 `getRelatedAnimeList`) | `Stub!` / `UnsupportedOperationException` avalés |
| target `GET_VIDEO_THUMBNAILS` | tuiles hors bornes, images non fetchables |
| contrat `memoOnly` | hoster/vidéo avec `memo` vide ou `internalData` non vide → échec |
| contrat `noStub` | toute exception `Stub!`/`UnsupportedOperationException` sur une méthode v17 = **échec**, plus « résultat vide toléré » |
| contrat `relatedConsistency` | `supportsRelatedAnime = false` ⇒ liste vide ; `true` ⇒ non vide |
| contrat `thumbnailsValid` | `TileInfo` dans les bornes de l'image, URL du sprite = 200 |
| profil `--strict` | active tout ça ; sans le flag, comportement tolérant actuel |

Prérequis d'exécution :

- `TestRunner`/`SafeModelMapper` construisent et lisent `memo` (aujourd'hui `internalData`, `TestRunner.kt:257/346/496`, `SafeModelMapper.kt:97`).
- Le CI du dépôt d'extensions ne compile pas le harnais : il télécharge **un release** de `bluecxt/anime-extension-tester` (`.github/workflows/extension-tests.yml`). Modifier le clone local ne suffit donc pas : il faut **taguer un release**.
- À noter : la strictness *de compilation* (`memo` en `ERROR`, `supportsRelatedAnime` abstrait) est déjà vérifiée par le build ; le mode strict vérifie la strictness *runtime* (comportement, pas signature).

## 5. Chiffrage

| Poste | Charge |
|---|---|
| Phase 0 — bump + build-logic + socle strict + `memo` + harnais + fixtures | **3–5 j** |
| Phase 1 — API combinée | **3–5 j** |
| Phase 2 — anime-sama à venir | **0,5 j** |
| Phase 3 — animés liés | **2–4 j** |
| Phase 4 — statuts + `memo` | **1 j** |
| Phase 5 — index protobuf | **1–2 j** |
| dont harnais (repo séparé, à releaser) | ~1 j, inclus dans la phase 0 |
| Phase 6 — thumbnails (brique + N extracteurs) | **2–4 j** |
| Tests/samples (+25 %) | inclus ci-dessus, prévoir des retouches par extension |
| **Sous-total thumbnails compris, hors torrent** | **~17–26 j** (≈ 3,5–5 semaines) |
| Phase 7 — torrent (`HttpServer` + utils, dans la branche) | **8–13 j** |
| **Total (thumbnails + torrent dans cette branche)** | **~25–39 j** (≈ 5–8 semaines) |

## 6. Risques et garde-fous

1. **Compatibilité apps** : ne pas releaser hors AniZen ≥ 0.6.3 **et** Anikku v17. Garder `dev` en v16 tant que ce n'est pas le cas.
2. **Atomique** : bump + memo dans la même série de commits ; sinon le repo ne compile pas.
3. **`memo` mal relu** : une source qui écrit `memo` mais lit encore `internalData` renvoie `""` → hoster vide silencieux. Test de non-régression par extension (hoster → vidéos).
4. **`initialized`** : ne jamais le passer à `true` sur un échec de fetch (l'app ne réessaierait plus).
5. **`UPCOMING`** : ne pas confondre « pas encore sorti » et « plus d'épisodes sur le site ».
6. **Harnais** : ses targets `FETCH_RELATED` (nom de méthode v14) et l'absence de target pour `getAnimeEpisodeUpdate` demandent une mise à jour.

## 7. Checklist

- [ ] Bump `aniyomi-lib = v17` (branche uniquement)
- [ ] `PluginExtensionLegacy` : `versionName = "17.$versionCode"` + meta-data `aniyomix.extensionLib = 17`
- [ ] Socle strict : `supportsRelatedAnime` **abstrait** dans `core.Source` + `override val supportsRelatedAnime = false` dans les **23 classes sources** ; `getRelatedAnimeList = emptyList()` par défaut ; bridge `getAnimeEpisodeUpdate`/`getAnimeSeasonUpdate`
- [ ] Helper `memo` dans `core` + migration des 21 fichiers
- [ ] `grep -rn "internalData" src core` = 0, build vert
- [ ] Tests : `samples/french/animesama.json` + autres samples verts
- [ ] `getAnimeEpisodeUpdate` sur les 21 extensions (perf, pas blocage : le socle strict bridge déjà)
- [ ] `getAnimeSeasonUpdate` sur les 10 avec saisons
- [ ] Cas anime-sama « à venir / 0 épisode » + test
- [ ] `supportsRelatedAnime` + `getRelatedAnimeList`
- [ ] Statuts `UPCOMING`/`ON_HIATUS`/`CANCELLED` mappés
- [ ] `index.pb` publié + validé dans AniZen
- [ ] Thumbnails : `VideoThumbnails` (VTT `#xywh` + `#EXT-X-IMAGE-STREAM-INF`) + tests unitaires
- [ ] Thumbnails : `ExtractedSource.thumbnails` → `Video.memo`, `getVideoThumbnails`/`getImageTile` génériques dans `core.Source`
- [ ] Thumbnails : 33 extracteurs audités, hint branché sur ceux qui publient une planche, test `GET_VIDEO_THUMBNAILS` dans les samples concernés
- [ ] Harnais : `memo` dans `TestRunner`/`SafeModelMapper`, targets v17 (`GET_RELATED`, `GET_ANIME_EPISODE_UPDATE`, `GET_VIDEO_THUMBNAILS`), contrats `memoOnly`/`noStub`/`relatedConsistency`/`thumbnailsValid`, profil `--strict`, **release/tag**
- [ ] Torrent : dépendance `nanohttpd` (compileOnly dans la lib) + `TorrentUtils`/`TorrentFile`/`TorrentInfo` sur `torrentio`/`torrentioanime`
- [ ] Torrent : `createHttpServer()` sans état partagé + `PLACEHOLDER_URL` dans les URLs + test de lecture réel
- [ ] Validation sur **Animiru** (strict) et AniZen : install, popular/search/details/episodes/hosters/vidéos
- [ ] Merge sur `dev` **seulement** quand Anikku supporte v17

## 8. Décisions

- ~~Stratégie de bump~~ : **tranché → A** (JitPack `v17` + `memo`), 100 % strict, pas de vendorisation (cf. §4 bis pour la comparaison).
- ~~Metadata de lib~~ : **tranché → `aniyomix.extensionLib = 17` seul**, pas d'alias `tachiyomix.` (repo moderne, aucun fork visé ne l'utilise).
- ~~Index~~ : **tranché → on garde `index.min.json` + `repo.json` comme backup**, et on ajoute le **store v2** (`index.pb` protobuf + jumeau JSON) pointé par `repo.json.index_v2`, avec `extensionLib` rempli (cf. §8.1). **Attention : `index_v2` n'est pas un repli** — dès qu'il est présent, Animiru et AniZen l'utilisent sans retomber sur `index.min.json` : à ne publier qu'une fois le v2 validé (cf. §10).
- ~~Gzip de l'index~~ : à trancher avec le store v2 (Animiru décompresse le gzip avant de sniffer le format, donc les deux marchent).
- ~~`supportsRelatedAnime`/`getRelatedAnimeList`~~ : **tranché → (c)** : `supportsRelatedAnime` **abstrait** dans `core.Source` (une ligne explicite par extension, vérifiée par le compilateur), `getRelatedAnimeList` avec défaut `emptyList()` dans `core.Source`.
- Animés liés : inclure un groupe « Saisons » pour anime-sama, ou seulement le bloc « Voir aussi » du site ?
- ~~Torrent~~ : **tranché → dans cette branche** (phase 7, 8–13 j).
- Thumbnails : **dans cette branche**, un maximum d'extracteurs (phase 6).

### 8.1 Le store v2 d'Animiru (format exact, vérifié dans son code)

Animiru (`data/.../extension/service/ExtensionStoreService.kt`) :

1. Il fetch l'URL donnée, gunzip si nécessaire, puis **sniffe le premier octet** :
   - `[` → **legacy** : l'URL doit finir par `/index.min.json`, et il va chercher `/repo.json` pour les métadonnées (`NetworkLegacyExtensionRepo`) ;
   - `{` → JSON : `repo.json` legacy ou store v2 (`NetworkExtensionStore`) ;
   - autre → **protobuf** `NetworkExtensionStore` (c'est le fichier `index.pb`).
2. `repo.json` accepte `"index_v2": "<url>"` (`NetworkLegacyExtensionRepo.indexV2`) : il **suit** ce pointeur et re-sniffe. C'est le mécanisme de migration propre : legacy conservé, v2 à côté.
3. Schéma v2 = exactement `index/index.proto` de v17 : `name`, `badgeLabel`, `signingKey`, `contact{website,discord}`, `oneof extensionList(101)/extensionListUrl(102)` ; `Extension{name, packageName, resources{apkUrl,iconUrl}, extensionLib (string), versionCode (long), versionName, contentWarning, isTorrent, sources[]}` ; `Source{id, name, language, homeUrl, mirrorUrls, message}`.
4. Les entrées **legacy** n'ont pas de champ `extensionLib` : Animiru calcule `version.substringBeforeLast('.')` ; Anikku fait pareil ; AniZen lit `ext.extensionLib` avec défaut `16.0`. Donc l'ajouter aux entrées legacy (champ supplémentaire, ignoré par les modèles qui ne le connaissent pas) corrige l'affichage AniZen sans rien casser.
5. Côté génération, le plus simple est un **encodeur protobuf minimal en Python** dans `create-repo.py` (varints + longueurs, schéma figé, zéro dépendance), plutôt que d'embarquer `protoc`.

## 9. Vérifications (09/12/2026) — où chaque affirmation a été contrôlée

| Affirmation | Contrôle |
|---|---|
| `extensions-lib` v17 = 10 commits depuis `v16` | `gh api repos/aniyomiorg/extensions-lib/compare/v16...v17` ; tarballs `v16`/`v17` extraits pour lire le source |
| `Hoster`/`Video.internalData` en `DeprecationLevel.ERROR`, `memo` ajouté | `library/.../model/Hoster.kt`, `Video.kt` du tag `v17` |
| `supportsRelatedAnime` abstrait partout | `grep -rn supportsRelatedAnime` sur `library/src` de `v17` → uniquement `AnimeSource.kt` |
| `getAnimeEpisodeUpdate`/`SeasonUpdate` + `SAnime*Update` | `AnimeSource.kt`, `AnimeCatalogueSource.kt` de `v17` |
| `ThumbnailInfo`/`TileInfo` + `getVideoThumbnails`/`getImageTile` | `model/ThumbnailInfo.kt`, `online/AnimeHttpSource.kt` (v17) |
| `index.proto` (store protobuf) | `index/index.proto` + `index/README.md` du tag `v17` |
| Animiru lit la lib dans `aniyomix.extensionLib` ou le majeur du `versionName`, accepte 14/16/17 | `animiruorg/Animiru` @ `e2639f3`, `ExtensionLoader.kt:54/58/297-308` |
| Animiru strict sur `supportsRelatedAnime`, `getRelatedAnimeList` jette par défaut | `grep` sur le `source-api` extrait + `AnimeCatalogueSource.kt:61` |
| Animiru bridge parallèle des mises à jour | `AnimeCatalogueSource.kt:38-60` (`supervisorScope`/`async`) |
| Animiru : `getVideoThumbnails`/`createHttpServer` = `null`, `getImageTile` décode par défaut | `source-api/.../online/AnimeHttpSource.kt:511/522/533` |
| AniZen v0.6.3 accepte 12→17 et expose l'API v17 | release `v0.6.3` → commit `9af2dd2c` ; `ExtensionLoader.kt:58-59` ; `AnimeSource.kt` du commit |
| Anikku accepte 12→16 (donc refuse 17) | `komikku-app/anikku`, `ExtensionLoader.kt:64-65` |
| Notre repo : `aniyomi-lib = v16` | `gradle/libs.versions.toml:36` |
| `versionName` codé en dur à `16.` | `gradle/build-logic/src/main/kotlin/PluginExtensionLegacy.kt:65` |
| Aucun `aniyomix.extensionLib` dans nos manifestes | manifeste source de `animesama` + `core/src/main/AndroidManifest.xml` (aucun APK dans ce worktree) |
| 67 `internalData` (41 écritures nommées, 25 lectures) | `grep -rn "internalData *="` / `"\.internalData"` / total |
| 22 `getAnimeDetails`, 21 `getEpisodeList`, 10 `getSeasonList`, 22 `getHosterList`/`getVideoList` | `grep -rl` par surclassement |
| 13 sources sb avec `getVideoThumbnails` (+2 `fetchVideoThumbnails`), 1 avec related, 0 avec `getAnimeEpisodeUpdate`, 0 `createHttpServer` | tarball de `sb-extensions-source` @ `4241c9ad`, `grep -rl` |
| Nos hosts n'ont pas de planche de vignettes | contrôle direct du 09/12 (master HLS Vidmoly, page VOE, page Uqload) |
| Le harnais sait déjà charger du v17 | `libs/anizen-source-api.jar` contient `memo`, `ThumbnailInfo`, `AnimeRelation`, `HttpServer` |

### Les 3 points à trancher (faits vérifiés, 09/12)

**1. `supportsRelatedAnime` / `getRelatedAnimeList` : défaut dans `core` ou surclassement obligatoire ?**

- Fait côté apps : Animiru protège **les deux points d'appel** — `AnimeViewModel.kt:1778` (`if (!state.source.supportsRelatedAnime) return`) et `SyncRelatedAnimeWithSource.kt:21` (`.takeIf { it.supportsRelatedAnime } ?: return`). AniZen appelle `getRelatedAnimeList` sans garde mais avale `UnsupportedOperationException` (`GetRelatedAnime.kt:19`). Donc `false` ne casse rien, et « ne pas implémenter la liste » ne casse pas non plus.
- Le vrai choix est **de conception** : la lib v17 rend `supportsRelatedAnime` **abstrait**. Il faut donc que *quelqu'un* l'implémente. Trois niveaux possibles :
  - **(a) implicite** : `core.Source` fournit `supportsRelatedAnime = false` + `getRelatedAnimeList = emptyList()`. Zéro travail par extension, mais le choix n'est visible nulle part.
  - **(b) explicite** : `core.Source` redéclare les deux en `abstract`. Chaque extension doit donc écrire deux lignes (`supportsRelatedAnime = false`, `getRelatedAnimeList = emptyList()`), et le compilateur **force** la décision ; on les remplace par la vraie implémentation quand une source a des relations. Coût : 21 × 2 lignes.
  - **(c) hybride** (choisi) : `supportsRelatedAnime` **abstrait** dans `core.Source` (la décision est explicite et vérifiée par le compilateur, une ligne par extension), et `getRelatedAnimeList` avec un défaut `emptyList()` dans `core.Source` (c'est une donnée, pas une décision ; forcer son écriture 21 fois quand le flag vaut `false` produit du code mort).
- Contre-argument à (c) : si une extension passe `supportsRelatedAnime = true` et oublie d'implémenter la liste, elle renverra silencieusement une liste vide. Avec (b), le compilateur l'aurait forcée à écrire quelque chose — mais « quelque chose » peut aussi être `emptyList()`. Le vrai garde-fou reste un test par extension.

**2. `aniyomix.extensionLib` vs `tachiyomix.extensionLib`**

- Fait : AniZen lit `aniyomix.extensionLib`, puis l'ancien alias `tachiyomix.extensionLib`, puis le majeur du `versionName` (`ExtensionLoader.kt:297-308`). Animiru ne lit que `aniyomix.extensionLib` (+ versionName en repli, `ExtensionLoader.kt:54,362-370`). Anikku ne lit **aucune** metadata : uniquement `versionName.substringBeforeLast('.')` (`:273`).
- Le `versionName` seul suffirait donc aux trois (les trois ont un repli), la metadata ne sert qu'à lever toute ambiguïté de versionName.
- Décision : (a) déclarer `aniyomix.extensionLib = 17` uniquement (suffit, explicite) ; (b) déclarer aussi `tachiyomix.extensionLib = 17` pour les vieux forks qui ne connaissent que l'ancienne clé (2 lignes de manifeste, zéro risque) ; (c) ne rien déclarer et compter sur le `versionName`.

**3. `extensionLib` dans `index.min.json`**

- Fait : notre `create-repo.py` écrit `"version": <versionName>` (`:105`) et **pas** de champ `extensionLib`.
  - **Anikku** dérive la version de lib du champ `version` (`ExtensionApi.kt` : `version.substringBeforeLast('.')`), donc il verra `17` tout seul dès qu'on bump le `versionName` et filtrera correctement les extensions incompatibles.
  - **AniZen** lit un champ `extensionLib` séparé avec **défaut `16.0`** (`ExtensionApi.kt:116`) : dans notre index actuel, il considérera donc nos extensions comme lib 16 (c'est cosmétique — son *loader*, lui, lit l'APK et acceptera 17).
- Décision : (a) ajouter `extensionLib` (2 lignes dans `create-repo.py`, dérivé du `versionName`) pour qu'AniZen affiche la bonne version ; (b) ne rien ajouter et accepter qu'AniZen affiche 16 par défaut.

### Point harnais (à faire avec la phase 0)

`anime-extension-tester` construit `Hoster(hosterName, internalData)` (`TestRunner.kt:257` et `:346`) et lit `internalData` (`:496`). Dès que les sources liront `memo`, les tests `GET_VIDEO_LIST` renverront une liste vide : il faut y construire `memo = payload.toMemo()` et lire `memo` à la sérialisation du snapshot. C'est aussi l'occasion d'ajouter le profil `--strict` décrit au §4 ter (targets v17 + contrats `memoOnly`/`noStub`/`relatedConsistency`/`thumbnailsValid`), puis de **releaser** le harnais puisque le CI télécharge un release.

## 10. Audit adversarial (09/12) — résultats et points ouverts

Un auditeur indépendant a réfuté chaque affirmation du plan contre les sources primaires. Ce qui a été corrigé dans ce document : ordre des constantes `SAnime`, ubiquité de `supportsRelatedAnime` (AniZen force `true` via `AnimeHttpSource`), comptes sb (13 sources thumbnails, `anipm` sans `HttpServer`, 0 `createHttpServer`), **Uqload qui publie un VTT de vignettes**, `index_v2` qui n'est pas un repli, et la phase 4 qui ne doit pas toucher `MediaUrl`.

Points confirmés par l'audit et intégrés aux phases :

- **Le harnais est un prérequis externe** : le CI télécharge un *release* de `bluecxt/anime-extension-tester` (`.github/workflows/extension-tests.yml`), donc il faut le modifier **et le releaser** (memo dans `TestRunner`/`SafeModelMapper`) avant de pouvoir valider la phase 0. Ce n'est pas une simple édition locale.
- **10 des 18 samples** contiennent `internalData` : leurs fixtures devront être régénérées quand le schéma passe à `memo`.
- **Metadata au bon endroit** : les `<meta-data>` vivent dans `core/src/main/AndroidManifest.xml` (pas dans le build-logic), et Animiru lit `aniyomix.extensionLib` avec `getInt` → valeur entière (`android:value="17"`), pas `"17.0"`.
- **Piège `AnimesPage`** : en v17 c'est une classe simple ; `component1`/`component2`/`copy` existent mais **jettent** `Stub!`. Aucun usage chez nous aujourd'hui, mais toute déstructuration future compilerait puis crasherait.
- **`SAnime.memo` n'est pas durable sur AniZen** (pas de colonne) ; ne pas bâtir de logique inter-sessions dessus.
- **`getHomeUrl()`** est une nouvelle API ouverte : défaut `Stub!` dans la lib, l'app renvoie `baseUrl`. Aucun impact, rien à faire.
- **`NanoHTTPD` est `compileOnly`** dans la lib : sous-classer `HttpServer` exigera d'ajouter la dépendance au classpath (phase 6 seulement).
- **Pièges de l'encodeur protobuf** : `extensionLib` est une **chaîne** (`"17"`, sinon `toDouble()` d'Animiru lève), `contact` est non-nul, `contentWarning` est une **chaîne** (`CONTENT_WARNING_*`), `resources.apkUrl`/`iconUrl` doivent être **absolus** en v2 (le legacy est relatif), et `signingKey` doit être l'empreinte réelle.
- **Gate de release** : `build_push_dev.yml` publie à chaque push sur `dev`. Au premier merge, Anikku (12→16) **rejette** l'extension (filtre via `versionName`) et les Animiru/Aniyomi antérieurs à v17 aussi ; il n'y a **pas de repli v16**. Conditions à écrire noir sur blanc avant merge : version minimale Animiru, version minimale Aniyomi (archivé, accepte 17), et communication aux utilisateurs Anikku.

Estimés révisés après audit : phase 0 **3–5 j** (harnais + fixtures + 23 classes), total hors torrent **15–22 j**.

## 11. État d'implémentation (09/12/2026, soir)

La phase 0, les phases 2 à 6, et l'outillage du store v2 sont dans la branche
`feature/extensions-lib-v17`. La phase 7 (torrent) n'est **pas** faite, pour la
raison expliquée plus bas.

### 11.1 Ce qui est en place

| Phase | État | Commit(s) |
|---|---|---|
| Harnais `memo` + `--strict` | **fait**, release `v0.1.1` | `3c7f82a`, `f2f89be` (dépôt `anime-extension-tester`) |
| 0 — bump + build-logic + metadata | **fait** | `9869890a` |
| 0 — socle strict `core.Source` | **fait** | `9869890a` |
| 0 — payloads `internalData` → `memo` | **fait** (17 fichiers) | `9869890a` |
| 1 — API combinée | **fait** sur les 19 sources (dont `BaseMovix` et `FrenchManga`) | `04438d2e`, `ae27f640`…`1b1f09e5` |
| 2 — anime-sama « à venir / 0 épisode » | **fait** | `63085ac1` |
| 3 — animés liés | **fait** sur anime-sama, `false` ailleurs | `78f9d02e` |
| 4 — statuts `UPCOMING`/`ON_HIATUS`/`CANCELLED` | **fait** | `f95b04b5` |
| 5 — store v2 protobuf | **fait** (`index.pb` + `index.v2.json`) | `06754b07`…`3365c9f6` |
| 6 — thumbnails de seeking | **fait** (brique + 7 extracteurs) | `d9541273` |
| 7 — torrent | **non fait** (cf. 11.4) | — |

### 11.2 Ce qui a été vérifié, et comment

- **Metadata lue par les apps** : `aapt2 dump xmltree` sur l'APK `animesama`
  construit → `versionName="17.70"` et `aniyomix.extensionLib` avec
  `android:value=17` (entier, pas `"17"`), donc `getInt` d'Animiru fonctionne.
- **`memo` de bout en bout** : `GET_HOSTER_LIST` puis `GET_VIDEO_LIST` en
  direct sur anime-sama ; le hoster revient avec son `LinkSet` en `memo`, les
  vidéos Uqload avec
  `{"thumbnails":{"vttUrl":"…_sli.vtt"}}`. Contrat `memoOnly` actif : plus un
  seul `internalData` non vide.
- **API combinée** : les quatre combinaisons de drapeaux sur
  `GET_ANIME_EPISODE_UPDATE` donnent exactement ce qui est demandé
  (`true/true` → 25 épisodes, `true/false` → 0, `false/true` → 25,
  `false/false` → 0) et les objets sont recréés à chaque combinaison par le
  harnais, sinon une source qui mute `SAnime` fausse la mesure suivante.
- **Relations** : `GET_RELATED` sur `/catalogue/amanchu` renvoie 2 groupes
  non vides (« Saisons », « Œuvres similaires ») ; sur une fiche mono-saison,
  seul le groupe catalogue.
- **Thumbnails** : `GET_VIDEO_THUMBNAILS` sur une vidéo Uqload réelle →
  **25 tuiles de 200×112** sur une planche `…_z.jpg` joignable ; contrat
  `thumbnailsValid` (bornes, monotonie, sprite en 200) vert.
- **Parseur** : 18 tests unitaires dans `core` (`:core:testDebugUnitTest`,
  `VideoThumbnailsTest` + `StatusMappingTest`), dont la stabilité des valeurs
  numériques des statuts v17.
- **Store v2** : `index_pb.py --self-test` (wire format, aller-retour,
  déterminisme, cohérence `.pb` ↔ `.v2.json` ↔ `index.min.json`) et
  `--check` sur les 20 extensions du dépôt ; le `.pb` commence par `0x0a`,
  donc Animiru sniffe bien « protobuf ».

### 11.3 Décisions prises pendant l'implémentation

- **`index.v2.json`, pas `index.json`** : `repo/index.json` est l'alias
  historique de `index.min.json` et le workflow de publication continue de le
  recopier (`cp repo/index.min.json repo/index.json`). Nommer le jumeau v2
  `index.json` aurait fait écraser le jumeau juste après sa génération.
- **`internalData` n'est un `ERROR` qu'en lecture.** Le compilateur refuse
  `video.internalData` mais **accepte** `Video(internalData = …)` : c'est le
  contrat runtime `memoOnly` du harnais, pas le compilateur, qui garantit la
  fin de la migration. À retenir pour toute revue de code.
- ~~API combinée non implémentée partout~~ : **corrigé, elle est implémentée
  partout** (cf. §12). Le bridge de `core.Source` reste le défaut pour toute
  source qui ne surcharge pas, mais plus aucune source de `src/fr` n'en dépend.
- **Pas de `memo` sur `SAnime`/`SEpisode`** : `SAnime.memo` n'est pas persisté
  par AniZen, une logique inter-sessions dessus serait un piège. Le `memo` de
  `Hoster`/`Video` est éphémère par nature (reconstruit à chaque appel).
- **« À venir » dans le mapping partagé** : `String.parseStatus()` mappe
  désormais `à venir`/`planned`/`upcoming` vers `UPCOMING`, et TMDB `Planned` /
  `Canceled` vers `UPCOMING` / `CANCELLED`. Conséquence connue : une fiche dont
  le site dit « À venir » **et** qui publie déjà des épisodes (cas Fool Night)
  remonte `status = 7` avec ses 12 épisodes ; la liste d'épisodes n'est jamais
  vidée pour autant (garde du §11.4). Le libellé du site est pris au mot.
- **Thumbnails : détection mutualisée, pas 33 implémentations**. La piste HLS
  est détectée dans `PlaylistUtils.extractFromHls` (donc pour tous les hosts
  HLS d'un coup) et la piste JWPlayer dans les 7 extracteurs qui dépackent un
  script. Vidmoly ne publie pas de piste image (revérifié : master sans
  `#EXT-X-IMAGE-STREAM-INF`) ; Uqload oui.

### 11.4 Phase 7 (torrent) : pourquoi elle n'est pas faite

`TorrentUtils.getTorrentInfo`, `TorrentFile.toMagnetURI` et
`TorrentInfo.setTrackers` sont des **stubs `Stub!` dans la lib v17** : leur
implémentation est côté application (comme `ExtensionManager` ou `network`), et
l'APK d'extension se lie aux classes de l'app au runtime. Conséquences :

- le harnais ne peut pas les exercer (il n'a pas d'implémentation à offrir), et
  un `createHttpServer()` ne se valide pas sans une app qui démarre le serveur
  et un client qui lit le flux ;
- écrire `TorrentUtils`/`HttpServer` « à l'aveugle » dans cette branche
  produirait du code non testé sur le chemin le plus fragile du projet
  (streaming par segments, `PLACEHOLDER_URL`, cycle de vie du serveur).

La phase reste donc à faire **avec un test sur appareil** (AniZen 0.6.3 ou
Animiru installé, un épisode torrentio lu de bout en bout), ce qui est une
session de travail à part entière et pas une fin de branche.

### 11.5 Reste à faire avant merge

1. **Gate Anikku** : Anikku accepte 12→16, donc il rejettera nos extensions
   `17.*` sans repli v16. Décider : attendre Anikku v17, ou publier un canal
   séparé.
2. **Validation sur appareil** : Animiru (strict) et AniZen 0.6.3 — affichage
   des relations, refresh bibliothèque, seek avec vignettes, `memo` des
   hosters.
3. **`index_v2`** : à ne publier qu'après validation du `.pb` sur un build
   Animiru réel (§8.1) — ce n'est pas un repli.
4. **Samples** : les 12 entrées `input.hoster` sont passées de `internalData`
   au `memo` de leur module, et `samples/french/animesama.json` de
   `FETCH_RELATED` à `GET_RELATED`. Aucun snapshot n'a été régénéré : la suite
   complète donne **117/139**. Les 22 échecs sont environnementaux et
   préexistants, sauf à revérifier en CI où le proxy FlareSolverr tourne —
   `wiflix` (le domaine `flemmix.uno` redirige ailleurs, 5 tests),
   `dessinanime` (Cloudflare Turnstile, 7 tests), `papadustream` (recherche
   vide) et `movix` (FStream ne renvoie plus de lien) ; le reste est de la
   dérive de contenu sur les snapshots.
5. **Phase 1 étendue** (optionnelle) et **phase 7** (torrent) si le besoin se
   confirme.

## 12. Phase 1 — API combinée sur toutes les sources

Dix-neuf sources surclassent `getAnimeEpisodeUpdate` (les deux `Torrentio`
n'ont pas d'épisodes, `extensiontest` est `.ignore`). Le travail a été mené en
quatre lots parallèles sur des worktrees isolés, puis fusionné.

### 12.1 Ce que chaque source partage

| Source | Ressource commune | Requêtes évitées par refresh `true/true` |
|---|---|---|
| `animesama` | page du hub | 1 lecture de hub (et le cas « à venir ») |
| `adkami` | page Jsoup de la fiche | 1 GET |
| `voiranime` | page Jsoup de la fiche | 1 GET |
| `dessinanime` | page de l'œuvre | 1 GET |
| `papadustream` | page de la fiche | 1 GET |
| `wiflix` | page de la fiche | 1 GET |
| `animesamafan` | page de l'œuvre | 1 GET |
| `animoflix` | page de l'œuvre | 1 GET |
| `frenchanime` | page de l'œuvre | 1 GET |
| `waveanime` | `GET /api/series/{id}` | 1 GET |
| `southtv` | enregistrement TMDB | 1 lecture TMDB |
| `movix` / `MovixAnime` | document TMDB (mémoïsé par session) | 1 GET TMDB |
| `franime` | résolution dans le catalogue local | 0 réseau, 1 scan et 1 chaîne TMDB en moins |
| `animeultime` | rien (2 POST distincts) | 0, mais les 2 POST partent **en parallèle** |
| `frenchstream` | rien (3 endpoints) | 0, mais 3 GET en parallèle au lieu de 2 séries |
| `frenchmanga` | rien (page + API TMDB) | 0, séquentiel conservé |
| `lesporoiniens` | rien (détails déjà portés par la fiche) | 0 |
| `voirdrama` | rien depuis le module : `Madara` lit la page | 0 (le gain serait dans `lib-multisrc`) |

### 12.2 Contrat vérifié, source par source

Pour chacune : `true/true` et `false/true` renvoient **le même nombre
d'épisodes** (comparaison des tableaux, pas seulement du compte) ;
`false/*` renvoie une fiche **identique** à l'entrée (aucune mutation, donc
`fetchDetails=false` ne salit pas l'objet de l'application) ; `false/false`
n'émet **aucune** requête (prouvé par le journal d'un serveur local pour
`adkami`, `voiranime`, `lesporoiniens`, `waveanime`, `animesamafan` : 3 GET
pour 4 combinaisons, contre 4 avec le bridge).

Le harnais porte ce contrat : `episodeUpdateConsistency` (harnais ≥ 0.1.2),
activé par `--strict`. Les 19 suites `samples/v17/*.json` l'assertent avec
`minCount: 4`, sans snapshot d'épisodes (640 Ko de contenu vivant remplacés
par 116 Ko de contrats).

Deux modules ne sont pas prouvables en direct : `waveanime` (le site répond
502) et `animesamafan` (Cloudflare) ont une fixture locale committée sous
`samples/v17/fixtures/`, servie en `http.server` et atteinte par la préférence
`preferred_baseUrl` — c'est ce qui a révélé que le harnais ne liait les
préférences qu'à l'instanciation (corrigé en 0.1.2).

### 12.3 Effet de bord utile

`wiflix` a été trouvé sur un domaine mort : `flemmix.uno` renvoie une page de
redirection vers un domaine de parking, l'adresse officielle est
`flemmix.bio`. Corrigé (`fix(wiflix)`), la suite passe de 0/5 à 5/5.

### 12.4 Ce qui reste hors de la phase 1

- `Madara` (`lib-multisrc`) pourrait lire la page une seule fois pour `voirdrama`
  et tous ses futurs multisrc : non fait, pour ne pas toucher la bibliothèque
  partagée dans le même mouvement.
- `frenchstream` et `animeultime` ont gagné du **parallélisme**, pas des
  requêtes : le temps mural baisse, le nombre d'appels est inchangé.
- L'ordre de priorité des exceptions peut changer quand deux appels partent en
  parallèle (frenchstream) : le premier échec qui remonte n'est plus
  systématiquement celui des détails.
