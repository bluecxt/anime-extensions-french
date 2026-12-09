# Passage à `extensions-lib` v17 — plan de migration

> Branche `feature/extensions-lib-v17`, worktree `v17`, basée sur `dev` (`e3b5a988`).
> Document de travail : à supprimer ou déplacer avant le merge final si tu préfères.
> Dernière vérification de l'upstream : tag `v17` de `aniyomiorg/extensions-lib` (10 commits, pas de release notes — tout ce qui suit vient du diff `v16…v17` et du code source).

---

## 1. Contexte et règles du jeu

- Dépendance actuelle : `com.github.aniyomiorg:extensions-lib:v16` (`gradle/libs.versions.toml:36`).
- Cible : `v17`.
- Trois consommateurs à garder en tête :
  - **AniZen ≥ 0.6.3** : sa `source-api` implémente déjà v17 (`memo`, `AnimeRelation`, `ThumbnailInfo`, `HttpServer`, `getVideoThumbnails`, `index.pb`).
  - **Anikku** : ne supporte pas encore v17 → **gate de release**. Une extension compilée en v17 installée sur une app < v17 lève `NoSuchMethodError` (ex. `memo`) ou `AbstractMethodError`.
  - Les anciennes apps : idem.
- **Règle** : ne rien merger sur `dev`/`main` tant qu'Anikku n'a pas le support v17. La branche reste expérimentale, `dev` reste en v16.
- Le bump est **atomique** : dès que `aniyomi-lib = v17`, `internalData` devient une erreur de compilation (`DeprecationLevel.ERROR`) sur ~67 sites. Impossible de bumper sans migrer.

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
- `SAnime.status` gagne **`UPCOMING = 7`** (en plus de ONGOING 0, COMPLETED 1, LICENSED 2, PUBLISHING_FINISHED 3, CANCELLED 5, ON_HIATUS 6).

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

### Phase 0 — Bump + `memo` (bloquant, atomique)

1. `gradle/libs.versions.toml` : `aniyomi-lib = v17`.
2. Helper unique dans `core` :

   ```kotlin
   /** Sérialise un payload maison dans le `memo` d'un hoster/vidéo. */
   fun Json.encodeMemo(element: JsonElement): JsonObject = element.jsonObject
   // ou : fun LinkSet.toMemo(json: Json): JsonObject = json.parseToJsonElement(toJsonString(json)).jsonObject
   ```
3. Écriture : `Hoster(..., memo = LinkSet(seasonPath, links).toMemo(json))`.
   Lecture : `hoster.memo.toString()` → `parseAs<LinkSet>(json)` (le `toString()` d'un `JsonObject` produit du JSON compact valide).
4. Passer **tous** les fichiers de l'inventaire §3, y compris `SourceAuditor` (audit des hosters) et `extensiontest`.
5. Garde-fou : `grep -rn "internalData" src core` ne doit plus renvoyer que des champs maison (DTO de `dessinanime`), à renommer au passage ; plus aucune utilisation de `Hoster`/`Video.internalData`.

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
- `memo` sur `SAnime`/`SEpisode` pour remplacer le JSON qu'on planque aujourd'hui dans `url` (ex. `MediaUrl`), quand c'est pertinent — **sans jamais toucher à la clé primaire**.

### Phase 5 — Index protobuf (infra seule)

- Générer `index.pb` (+ `index.json` équivalent, gzip optionnel) dans `create-repo.py`/`merge-repo.py` à partir des mêmes données que `index.min.json`.
- Conserver l'ancien `index.min.json` (apps historiques) ; AniZen lit les deux.
- Points à valider : `signingKey` (empreinte), `resources.apkUrl`/`iconUrl`, `sources[]` (id/nom/langue/homeUrl/mirrors/message), `contentWarning`, `isTorrent` pour `torrentio*`.
- Aucun travail par extension.

### Phase 6 — Optionnel, décidé plus tard

- **Thumbnails de seeking** : impossible aujourd'hui, aucun de nos hosts n'expose de planche (vérifié `EXT-X-IMAGE-STREAM-INF`, `.vtt`, sprite : Vidmoly ✗, Voe ✗, Uqload ✗). Plomberie prête (parse HLS image stream ou VTT → `TileInfo`) le jour où un host en publie.
- **`HttpServer` + `torrentutils`** : projet séparé (streaming torrent pour `torrentio`/`torrentioanime`), 8–13 j.

---

## 5. Chiffrage

| Poste | Charge |
|---|---|
| Phase 0 — bump + `memo` | **1,5 j** |
| Phase 1 — API combinée | **3–5 j** |
| Phase 2 — anime-sama à venir | **0,5 j** |
| Phase 3 — animés liés | **2–4 j** |
| Phase 4 — statuts + `memo` | **1 j** |
| Phase 5 — index protobuf | **1–2 j** |
| Tests/samples (+25 %) | inclus ci-dessus, prévoir des retouches par extension |
| **Sous-total sans torrent** | **~9–14 j** (≈ 2–3 semaines) |
| Phase 6 — torrent (`HttpServer` + utils) | **8–13 j** |
| **Total « vraiment tout »** | **~18–27 j** (≈ 4–5,5 semaines) |

## 6. Risques et garde-fous

1. **Compatibilité apps** : ne pas releaser hors AniZen ≥ 0.6.3 **et** Anikku v17. Garder `dev` en v16 tant que ce n'est pas le cas.
2. **Atomique** : bump + memo dans la même série de commits ; sinon le repo ne compile pas.
3. **`memo` mal relu** : une source qui écrit `memo` mais lit encore `internalData` renvoie `""` → hoster vide silencieux. Test de non-régression par extension (hoster → vidéos).
4. **`initialized`** : ne jamais le passer à `true` sur un échec de fetch (l'app ne réessaierait plus).
5. **`UPCOMING`** : ne pas confondre « pas encore sorti » et « plus d'épisodes sur le site ».
6. **Harnais** : ses targets `FETCH_RELATED` (nom de méthode v14) et l'absence de target pour `getAnimeEpisodeUpdate` demandent une mise à jour.

## 7. Checklist

- [ ] Bump `aniyomi-lib = v17` (branche uniquement)
- [ ] Helper `memo` dans `core` + migration des 21 fichiers
- [ ] `grep -rn "internalData" src core` = 0, build vert
- [ ] Tests : `samples/french/animesama.json` + autres samples verts
- [ ] `getAnimeEpisodeUpdate` sur les 21 extensions
- [ ] `getAnimeSeasonUpdate` sur les 10 avec saisons
- [ ] Cas anime-sama « à venir / 0 épisode » + test
- [ ] `supportsRelatedAnime` + `getRelatedAnimeList`
- [ ] Statuts `UPCOMING`/`ON_HIATUS`/`CANCELLED` mappés
- [ ] `index.pb` publié + validé dans AniZen
- [ ] Mise à jour du harnais (targets v17)
- [ ] Merge sur `dev` **seulement** quand Anikku supporte v17

## 8. Décisions à prendre

- Publier `index.pb` **en plus** de `index.min.json`, ou bascule complète ?
- Gzip de l'index : oui/non ?
- Animés liés : inclure un groupe « Saisons » pour anime-sama, ou seulement le bloc « Voir aussi » du site ?
- Torrent : dans le périmètre de cette branche, ou branche séparée ?
