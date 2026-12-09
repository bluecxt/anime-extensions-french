import html
import json
import shutil
import sys
from pathlib import Path
from typing import Any

import index_pb

REMOTE_REPO: Path = Path.cwd()
LOCAL_REPO: Path = REMOTE_REPO.parent.joinpath(sys.argv[2])

to_delete: list[str] = json.loads(sys.argv[1])


def load_remote_index(repo_dir: Path) -> list[dict[str, Any]]:
    """Load the legacy extension list already published in the channel directory."""
    min_path = repo_dir.joinpath(index_pb.LEGACY_INDEX_JSON)
    if min_path.exists():
        with min_path.open(encoding="utf-8") as index_file:
            data = json.load(index_file)
        if not isinstance(data, list):
            raise SystemExit(f"{min_path} does not contain a JSON extension list")
        return data

    # A channel published before the v2 store only carries the pretty index.json.
    legacy_path = repo_dir.joinpath(index_pb.STORE_INDEX_JSON)
    if legacy_path.exists():
        with legacy_path.open(encoding="utf-8") as index_file:
            data = json.load(index_file)
        if isinstance(data, list):
            return data
        raise SystemExit(
            f"{legacy_path} is a store v2 file and {min_path.name} is missing: "
            "the legacy extension list cannot be recovered"
        )
    return []


for module in to_delete:
    apk_name = f"aniyomi-{module}-v*.*.apk"
    icon_name = f"eu.kanade.tachiyomi.animeextension.{module}.png"
    for file in REMOTE_REPO.joinpath("apk").glob(apk_name):
        print(file.name)
        file.unlink(missing_ok=True)
    for file in REMOTE_REPO.joinpath("icon").glob(icon_name):
        print(file.name)
        file.unlink(missing_ok=True)

shutil.copytree(src=LOCAL_REPO.joinpath("apk"), dst=REMOTE_REPO.joinpath("apk"), dirs_exist_ok = True)
shutil.copytree(src=LOCAL_REPO.joinpath("icon"), dst=REMOTE_REPO.joinpath("icon"), dirs_exist_ok = True)

remote_index = load_remote_index(REMOTE_REPO)

with LOCAL_REPO.joinpath("index.min.json").open() as local_index_file:
    local_index = json.load(local_index_file)

index = [
    item for item in remote_index
    if not any([item["pkg"].endswith(f".{module}") for module in to_delete])
]
index.extend(local_index)
index.sort(key=lambda x: x["pkg"])

for item in index:
    for source in item["sources"]:
        source.pop("versionId", None)
        # We keep baseUrl as it's often required for source identification

with REMOTE_REPO.joinpath("index.min.json").open("w", encoding="utf-8") as index_min_file:
    json.dump(index, index_min_file, ensure_ascii=False, separators=(",", ":"))

with REMOTE_REPO.joinpath("index.html").open("w", encoding="utf-8") as index_html_file:
    index_html_file.write('<!DOCTYPE html>\n<html>\n<head>\n<meta charset="UTF-8">\n<title>apks</title>\n</head>\n<body>\n<pre>\n')
    for entry in index:
        apk_escaped = 'apk/' + html.escape(entry["apk"])
        name_escaped = html.escape(entry["name"])
        index_html_file.write(f'<a href="{apk_escaped}">{name_escaped}</a>\n')
    index_html_file.write('</pre>\n</body>\n</html>\n')

if not REMOTE_REPO.joinpath(index_pb.REPO_JSON).exists():
    raise SystemExit(
        f"{REMOTE_REPO.joinpath(index_pb.REPO_JSON)} is missing: the v2 store needs "
        "the store metadata written by create-repo.py"
    )

# Store v2: index.pb (protobuf) and its index.json twin, rebuilt from the merged
# list so a merge never publishes a stale protobuf. index.min.json stays the
# legacy entry point.
store_meta = index_pb.store_meta_from_repo_json(index_pb.load_repo_json(REMOTE_REPO))
store = index_pb.build_index(store_meta, index)
pb_path, json_path = index_pb.write_store(store, REMOTE_REPO)
index_pb.write_repo_index_v2(REMOTE_REPO, f"{store_meta.base_url}/{index_pb.STORE_INDEX_PB}")
print(
    f"Regenerated {pb_path.name} ({pb_path.stat().st_size} bytes, "
    f"{len(store.extensions)} extensions) and {json_path.name}"
)
