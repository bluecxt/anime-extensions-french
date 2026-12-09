# Samples extensions-lib 17

Un fichier par module, chacun prouvant `getAnimeEpisodeUpdate` sur les quatre combinaisons de
drapeaux (`fetchDetails` × `fetchEpisodes`) que le harnais exécute pour la cible
`GET_ANIME_EPISODE_UPDATE`.

```
./gradlew run -q --console=plain --args="-s /tmp/v17-api-1/samples/v17/<module>.json -e /tmp/v17-api-1/src/fr/<module> -r 300 -c 1"
```

## WaveAnime : fixture locale

`waveanime.fr` répond `502` : la suite est jouée contre une fixture servie en local, déclarée par
`preferences.preferred_baseUrl`. Les quatre combinaisons font trois lectures de l'API (une seule
pour `fetchDetails=true, fetchEpisodes=true`, aucune pour `false/false`), ce qui se vérifie dans le
journal du serveur.

```
python3 -m http.server 8787 --directory /tmp/v17-api-1/samples/v17/fixtures/waveanime
```
