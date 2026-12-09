# Store v2 (`index.pb`) — génération et vérification

Le dépôt publie, en plus de l'index historique `index.min.json`, un **store v2**
au format protobuf d'`extensions-lib` v17 (`index/index.proto`). Ce format est
celui que lit Animiru (`NetworkExtensionStore`) ; AniZen lit les deux.

| Fichier | Rôle | Consommateur |
|---|---|---|
| `index.min.json` | index keiyoushi historique (liste plate) | Aniyomi / Anikku, repli legacy d'Animiru et AniZen |
| `index.pb` | store v2, protobuf binaire | Animiru et AniZen via `repo.json.index_v2` |
| `index.json` | **jumeau JSON du `.pb`** (mapping JSON protobuf) | inspection humaine, clients alternatifs |
| `repo.json` | métadonnées legacy + pointeur `index_v2` | Animiru/AniZen pour suivre le store v2 |

`index_v2` n'est **pas** un repli : dès qu'il est présent, Animiru et AniZen
utilisent le store v2 et ne retombent pas sur `index.min.json`. Le publier est
donc une décision de release (cf. `docs/extensions-lib-v17.md` §8 et §10).

## Génération

`create-repo.py` (CI, canal complet) et `merge-repo.py` (fusion du canal)
produisent les trois fichiers à partir des **mêmes** lignes que
`index.min.json` ; aucune donnée n'est saisie deux fois.

```bash
# CI : lancé après l'inspection des APK (variables REPO_NAME/SHORT_NAME/CHANNEL/AUTHOR)
python3 .github/scripts/create-repo.py

# Fusion locale d'un canal (comme avant : liste des modules remplacés + dépôt local)
python3 .github/scripts/merge-repo.py '["fr.foo"]' ../staging
```

Le module `.github/scripts/index_pb.py` ne dépend de rien (ni `protoc`, ni
`google.protobuf`) : l'encodage protobuf est écrit à la main (varints +
champs length-delimited).

## Vérification

```bash
python3 .github/scripts/index_pb.py --self-test          # codec, déterminisme, cohérence fichiers
python3 .github/scripts/index_pb.py --check repo/        # vérifie un canal généré
python3 .github/scripts/index_pb.py --dump repo/index.pb # équivalent JSON, pour inspection
```

`--check` vérifie : décodage strict (numéros de champs inconnus refusés),
ré-encodage byte-identique, `index.json` identique au `.pb`, même nombre
d'extensions que `index.min.json`, mêmes `packageName`/`versionCode` /
`versionName`, `apkUrl`/`iconUrl` absolus, `extensionLib`, `contentWarning`
cohérent avec `nsfw`, `isTorrent`, sources (id/langue/nom/homeUrl), et
`repo.json.index_v2` pointant sur `index.pb` avec les mêmes `name`/`signingKey`.

## Correspondance des champs

| Champ proto | Source |
|---|---|
| `name` | `REPO_NAME` (CI) ou `repo.json.meta.name` |
| `badgeLabel` | `SHORT_NAME` (CI) ou `repo.json.meta.shortName` |
| `signingKey` | empreinte sha256 (minuscule, 64 hex) du certificat de signature des APK — la même que `repo.json.meta.signingKeyFingerprint` |
| `contact.website` / `contact.discord` | site du dépôt / `DISCORD_URL` (optionnel, absent si non défini) |
| `extensionList` | `index.min.json` (le `.pb` n'utilise pas `extensionListUrl`) |
| `extension.name` | nom legacy sans le préfixe `Aniyomi: ` (Animiru affiche le `name` v2 tel quel) |
| `extension.packageName` | `pkg` |
| `resources.apkUrl` / `iconUrl` | `https://…/<canal>/apk/<apk>` et `https://…/<canal>/icon/<pkg>.png` (absolus, contrairement au legacy) |
| `extensionLib` | partie MAJEURE de `versionName` (`17.70` → `17`), donc `"17"` sur cette branche |
| `versionCode` / `versionName` | `code` / `version` |
| `contentWarning` | `nsfw` : `0` → `SAFE`, `1` → `NSFW` (les deux apps affichent déjà `nsfw == 1` en 18+) |
| `isTorrent` | convention de module : `torrentio*` (le build v17 n'expose pas de marqueur) |
| `sources[]` | `id` (converti en int64), `name`, `language` = `lang`, `homeUrl` = `baseUrl` |

## Jumeau JSON

`index.json` suit le mapping JSON protobuf (noms `lowerCamelCase`, enums
`CONTENT_WARNING_*`, champs optionnels absents omis), avec **une** déviation
imposée par les clients : `versionCode` et `sources[].id` sont des **nombres**
JSON et non des chaînes. Animiru et AniZen décodent ces champs en `Long` avec un
`Json` strict (`isLenient = false`), qui rejette la forme entre guillemets du
mapping canonique. Leur `explicitNulls = false` rend en revanche les champs
optionnels absents (`discord`, `extensionListUrl`) équivalents à `null`.

## Déterminisme

Le `.pb` est canonique : champs à leur valeur par défaut omis (protobuf3),
extensions triées par `packageName`, aucun horodatage. Deux générations
successives des mêmes données produisent des octets identiques (le self-test
vérifie aussi qu'un ordre d'entrée inversé ne change pas le résultat).

## Limites connues

- `mirrorUrls` et `sources[].message` : l'index legacy n'expose qu'un `baseUrl`
  par source, ces champs restent donc vides/absents tant qu'une source de
  données ne les fournit pas.
- `contact.discord` n'est peuplé que si `DISCORD_URL` est défini.
- Le workflow de publication copie ensuite `repo/index.min.json` vers
  `repo/index.json` (`cp` dans `reusable_build_publish.yml`) : cette ligne doit
  être supprimée pour que le jumeau v2 publié ne soit pas écrasé.
- Valider le store v2 sur un build Animiru réel avant de publier `index_v2`
  (cf. `docs/extensions-lib-v17.md` §8.1 et §10).
