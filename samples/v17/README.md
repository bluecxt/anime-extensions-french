# Samples extensions-lib 17

Un fichier par module, chacun prouvant `getAnimeEpisodeUpdate` sur les quatre combinaisons de
drapeaux (`fetchDetails` × `fetchEpisodes`) que le harnais exécute pour la cible
`GET_ANIME_EPISODE_UPDATE`.

```
./gradlew run -q --console=plain --args="-s /home/moi/git/anime-extensions-french/v17/samples/v17/<module>.json -e /home/moi/git/anime-extensions-french/v17/src/fr/<module> -r 300 -c 1"
```

## WaveAnime : fixture locale

`waveanime.fr` répond `502` : la suite est jouée contre une fixture servie en local, déclarée par
`preferences.preferred_baseUrl`. Les quatre combinaisons font trois lectures de l'API (une seule
pour `fetchDetails=true, fetchEpisodes=true`, aucune pour `false/false`), ce qui se vérifie dans le
journal du serveur.

```
python3 -m http.server 8787 --directory /home/moi/git/anime-extensions-french/v17/samples/v17/fixtures/waveanime
```

## Contrat plutôt que snapshot

Chaque test `GET_ANIME_EPISODE_UPDATE` asserte `minCount: 4` et
`episodeUpdateConsistency` : même nombre d'épisodes quand seul `fetchDetails` change, entrées
rendues intactes quand un drapeau est faux, détails indépendants du drapeau des épisodes. Coller la
liste d'épisodes des quatre combinaisons (jusqu'à 220 lignes × 4) figeait du contenu vivant sans
rien prouver de plus.

## Fixtures locales

`samples/v17/fixtures/` sert aux modules dont le site est injoignable :

```
python3 -m http.server 8787 --directory samples/v17/fixtures/waveanime
python3 -m http.server 8765 --directory samples/v17/fixtures/animesamafan
```

La préférence `preferred_baseUrl` de la suite est lue pendant toute la durée du test (harnais
≥ 0.1.2), donc la source interroge bien le serveur local.
