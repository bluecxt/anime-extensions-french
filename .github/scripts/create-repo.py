import hashlib
import json
import os
import re
import struct
import subprocess
from pathlib import Path
from zipfile import ZipFile

import index_pb

PACKAGE_NAME_REGEX = re.compile(r"package: name='([^']+)'")
VERSION_CODE_REGEX = re.compile(r"versionCode='([^']+)'")
VERSION_NAME_REGEX = re.compile(r"versionName='([^']+)'")
IS_NSFW_REGEX = re.compile(r"'tachiyomi.animeextension.nsfw' value='([^']+)'")
APPLICATION_LABEL_REGEX = re.compile(r"^application-label:'([^']+)'", re.MULTILINE)
APPLICATION_ICON_320_REGEX = re.compile(r"^application-icon-320:'([^']+)'", re.MULTILINE)
LANGUAGE_REGEX = re.compile(r"aniyomi-([^.]+)")

*_, ANDROID_BUILD_TOOLS = (Path(os.environ["ANDROID_HOME"]) / "build-tools").iterdir()
REPO_DIR = Path("repo")
REPO_APK_DIR = REPO_DIR / "apk"
REPO_ICON_DIR = REPO_DIR / "icon"

REPO_ICON_DIR.mkdir(parents=True, exist_ok=True)

with open("output.json", encoding="utf-8") as f:
    inspector_data = json.load(f)

index_min_data = []

def extract_apk_fingerprint(apk_path):
    with open(apk_path, "rb") as f:
        data = f.read()
    eocd_pos = data.rfind(b"\x50\x4b\x05\x06")
    if eocd_pos == -1:
        return ""
    cd_size, cd_offset = struct.unpack("<II", data[eocd_pos+12:eocd_pos+20])
    if cd_offset < 16 or data[cd_offset-16:cd_offset] != b"APK Sig Block 42":
        return ""
    block_size_trailer = struct.unpack("<Q", data[cd_offset-24:cd_offset-16])[0]
    block_start = cd_offset - 8 - block_size_trailer
    block_data = data[block_start+8:cd_offset-24]
    offset = 0
    while offset < len(block_data):
        pair_len = struct.unpack("<Q", block_data[offset:offset+8])[0]
        pair_id = struct.unpack("<I", block_data[offset+8:offset+12])[0]
        pair_value = block_data[offset+12:offset+8+pair_len]
        if pair_id in (0x7109871a, 0xf05368c0):
            # pair_value: signers_seq_len (4)
            # signer_1: signer_len (4), signed_data_len (4)
            # signed_data: digests_seq_len (4), digests...
            # certs_seq_len (4), cert_1_len (4), cert_1_bytes...
            signed_data_len = struct.unpack("<I", pair_value[8:12])[0]
            signed_data = pair_value[12:12+signed_data_len]
            digests_len = struct.unpack("<I", signed_data[0:4])[0]
            certs_pos = 4 + digests_len
            certs_seq_len = struct.unpack("<I", signed_data[certs_pos:certs_pos+4])[0]
            cert1_len = struct.unpack("<I", signed_data[certs_pos+4:certs_pos+8])[0]
            cert1_bytes = signed_data[certs_pos+8:certs_pos+8+cert1_len]
            return hashlib.sha256(cert1_bytes).hexdigest()
        offset += 8 + pair_len
    return ""

signing_fingerprints = {}

for apk in sorted(REPO_APK_DIR.glob("*.apk")):
    signing_fingerprints[apk.name] = extract_apk_fingerprint(apk)
    badging = subprocess.check_output(
        [
            ANDROID_BUILD_TOOLS / "aapt",
            "dump",
            "--include-meta-data",
            "badging",
            apk,
        ]
    ).decode()

    package_info = next(x for x in badging.splitlines() if x.startswith("package: "))
    package_name = PACKAGE_NAME_REGEX.search(package_info).group(1)
    application_icon = APPLICATION_ICON_320_REGEX.search(badging).group(1)

    with ZipFile(apk) as z, z.open(application_icon) as i, (
        REPO_ICON_DIR / f"{package_name}.png"
    ).open("wb") as f:
        f.write(i.read())

    language = LANGUAGE_REGEX.search(apk.name).group(1)
    sources = inspector_data[package_name]

    if len(sources) == 1:
        source_language = sources[0]["lang"]

        if (
            source_language != language
            and source_language not in {"all", "other"}
            and language not in {"all", "other"}
        ):
            language = source_language

    common_data = {
        "name": APPLICATION_LABEL_REGEX.search(badging).group(1),
        "pkg": package_name,
        "apk": apk.name,
        "lang": language,
        "code": int(VERSION_CODE_REGEX.search(package_info).group(1)),
        "version": VERSION_NAME_REGEX.search(package_info).group(1),
        "nsfw": int(IS_NSFW_REGEX.search(badging).group(1)),
    }
    min_data = {
        **common_data,
        "sources": [],
    }

    for source in sources:
        min_data["sources"].append(
            {
                "name": source["name"],
                "lang": source["lang"],
                "id": source["id"],
                "baseUrl": source["baseUrl"],
                "versionId": source["versionId"],
            }
        )

    index_min_data.append(min_data)

with REPO_DIR.joinpath("index.min.json").open("w", encoding="utf-8") as index_file:
    json.dump(index_min_data, index_file, ensure_ascii=False, separators=(",", ":"))

if not signing_fingerprints:
    raise SystemExit("No APK found in repo/apk: cannot determine the signing fingerprint")

unreadable = sorted(name for name, fp in signing_fingerprints.items() if not fp)
if unreadable:
    raise SystemExit(
        "Could not read the APK signing block (V1-only or unsigned APK?): "
        + ", ".join(unreadable)
    )

distinct_fingerprints = sorted(set(signing_fingerprints.values()))
if len(distinct_fingerprints) > 1:
    details = ", ".join(f"{name}={fp}" for name, fp in sorted(signing_fingerprints.items()))
    raise SystemExit(
        "APKs are not all signed with the same key, refusing to publish a fingerprint. "
        "Rebuild the whole set with one signing config. Details: " + details
    )

signing_fingerprint = distinct_fingerprints[0]
for apk_name, fingerprint in sorted(signing_fingerprints.items()):
    print(f"Verified signature of {apk_name}: {fingerprint}")

repo_name = os.environ.get("REPO_NAME")
if repo_name:
    channel = os.environ.get("CHANNEL", "dev")
    short_name = os.environ.get("SHORT_NAME", "repo")
    author = os.environ.get("AUTHOR", "bluecxt")
    base_url = os.environ.get(
        "REPO_BASE_URL",
        f"https://bluecxt.github.io/anime-extensions-french/{channel}",
    )
    website = "https://github.com/bluecxt/anime-extensions-french"
    store_meta = index_pb.StoreMeta(
        name=repo_name,
        badge_label=short_name,
        signing_key=signing_fingerprint,
        website=website,
        base_url=base_url,
        discord=os.environ.get("DISCORD_URL"),
    )
    repo_json_data = {
        "meta": {
            "name": repo_name,
            "shortName": short_name,
            "website": website,
            "signingKeyFingerprint": signing_fingerprint,
            "iconUrl": f"{base_url}/icon.png",
            "author": author,
        }
    }

    # Store v2: index.pb (protobuf) and its index.json twin, generated from the
    # same rows as index.min.json. index.min.json stays the legacy entry point.
    store = index_pb.build_index(store_meta, index_min_data)
    pb_path, json_path = index_pb.write_store(store, REPO_DIR)
    repo_json_data["index_v2"] = f"{base_url}/{index_pb.STORE_INDEX_PB}"

    with REPO_DIR.joinpath("repo.json").open("w", encoding="utf-8") as repo_file:
        json.dump(repo_json_data, repo_file, ensure_ascii=False, separators=(",", ":"))
    print(
        f"Successfully generated {pb_path.name} ({pb_path.stat().st_size} bytes, "
        f"{len(store.extensions)} extensions) and {json_path.name}"
    )
    print(f"Successfully generated repo.json with fingerprint: {signing_fingerprint}")
else:
    print("REPO_NAME is not set: skipped the v2 store (index.pb/index.json)")
