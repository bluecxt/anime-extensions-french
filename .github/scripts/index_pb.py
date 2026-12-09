#!/usr/bin/env python3
"""Encode and decode the extensions-lib v17 extension store index (``index.proto``).

The reference schema is ``index/index.proto`` of extensions-lib v17 and is
mirrored by the ``NetworkExtensionStore`` models of Animiru and AniZen:

    message Index { string name = 1; string badgeLabel = 2; string signingKey = 3;
                    Contact contact = 4;
                    oneof extensions { ExtensionList extensionList = 101;
                                       string extensionListUrl = 102; } }
    message Contact { string website = 1; optional string discord = 2; }
    message ExtensionList { repeated Extension extensions = 1; }
    message Extension { string name = 1; string packageName = 2; Resources resources = 3;
                        string extensionLib = 4; int64 versionCode = 5;
                        string versionName = 6; ContentWarning contentWarning = 7;
                        bool isTorrent = 8; repeated Source sources = 9; }
    message Resources { string apkUrl = 1; string iconUrl = 2; }
    message Source { int64 id = 1; string name = 2; string language = 3;
                     string homeUrl = 4; repeated string mirrorUrls = 5;
                     optional string message = 6; }
    enum ContentWarning { UNSPECIFIED = 0; SAFE = 1; MIXED = 2; NSFW = 3; }

``protoc`` and ``google.protobuf`` are not available in this environment, so the
wire format is encoded by hand (varints and length-delimited fields only). The
encoding follows proto3 implicit presence: scalar fields equal to their default
value are omitted, which keeps the payload canonical and lets the decoder prove
a byte-identical re-encoding.

The ``index.json`` twin follows the protobuf JSON mapping, with one deviation
required by the kotlinx.serialization models of Animiru and AniZen: ``int64``
fields (``versionCode``, ``Source.id``) are emitted as JSON numbers, because the
apps decode them into ``Long`` with a strict JSON parser. Enums use their
``CONTENT_WARNING_*`` name (accepted through ``@JsonNames``) and unset optional
fields are omitted.

Run ``python3 .github/scripts/index_pb.py --self-test`` to verify the codec, and
``python3 .github/scripts/index_pb.py --check <repo-dir>`` to verify a generated
store against its ``index.min.json``.
"""

import argparse
import hashlib
import json
import os
import re
import sys
import tempfile
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Any, Final, Iterable, Mapping, Sequence

# Files of a published channel directory.
STORE_INDEX_PB: Final = "index.pb"
STORE_INDEX_JSON: Final = "index.json"
LEGACY_INDEX_JSON: Final = "index.min.json"
REPO_JSON: Final = "repo.json"

# Extension API version in MAJOR format, as required by ``NetworkExtensionStore``.
EXTENSION_LIB: Final = "17"

# Protobuf wire types used by the schema.
WIRE_VARINT: Final = 0
WIRE_LENGTH: Final = 2
WIRE_FIXED64: Final = 1
WIRE_FIXED32: Final = 5

CONTENT_WARNING_UNSPECIFIED: Final = 0
CONTENT_WARNING_SAFE: Final = 1
CONTENT_WARNING_MIXED: Final = 2
CONTENT_WARNING_NSFW: Final = 3

CONTENT_WARNING_NAMES: Final[dict[int, str]] = {
    CONTENT_WARNING_UNSPECIFIED: "CONTENT_WARNING_UNSPECIFIED",
    CONTENT_WARNING_SAFE: "CONTENT_WARNING_SAFE",
    CONTENT_WARNING_MIXED: "CONTENT_WARNING_MIXED",
    CONTENT_WARNING_NSFW: "CONTENT_WARNING_NSFW",
}

# Labels the Inspector reports as the extension display name, minus the store
# prefix: Animiru uses the v2 ``name`` verbatim, while its legacy reader strips
# "Aniyomi: " (AniZen strips both prefixes).
_DISPLAY_NAME_PREFIXES: Final = ("Aniyomi: ", "AniZen: ", "Tachiyomi: ")

_SIGNING_KEY_REGEX: Final = re.compile(r"[0-9a-f]{64}")

_APK_SUFFIX: Final = ".apk"
_ICON_SUFFIX: Final = ".png"


@dataclass(frozen=True)
class Source:
    """A source exposed by an extension."""

    id: int
    name: str
    language: str
    home_url: str = ""
    mirror_urls: tuple[str, ...] = ()
    message: str | None = None


@dataclass(frozen=True)
class Resources:
    """Download resources of an extension."""

    apk_url: str
    icon_url: str


@dataclass(frozen=True)
class Extension:
    """An extension entry of the store."""

    name: str
    package_name: str
    resources: Resources
    version_code: int
    version_name: str
    content_warning: int
    sources: tuple[Source, ...]
    extension_lib: str = EXTENSION_LIB
    is_torrent: bool = False


@dataclass(frozen=True)
class Contact:
    """Contact and community information of the store."""

    website: str
    discord: str | None = None


@dataclass(frozen=True)
class StoreMeta:
    """Store level metadata, shared by ``Index`` and the legacy ``repo.json``."""

    name: str
    badge_label: str
    signing_key: str
    website: str
    base_url: str
    discord: str | None = None


@dataclass(frozen=True)
class Index:
    """The ``Index`` message: store metadata plus its extension list."""

    name: str
    badge_label: str
    signing_key: str
    contact: Contact
    extensions: tuple[Extension, ...] = ()
    extension_list_url: str | None = None


# A decoded wire field: (field number, wire type, value).
# Varints decode to ``int``, length-delimited and fixed fields to ``bytes``.
WireField = tuple[int, int, int | bytes]


def encode_varint(value: int) -> bytes:
    """Encode a non-negative integer as a base-128 varint."""
    if value < 0:
        raise ValueError(f"a varint cannot encode the negative value {value}")
    if value >= 1 << 64:
        raise ValueError(f"the value {value} does not fit in a 64 bit varint")
    encoded = bytearray()
    while value > 0x7F:
        encoded.append((value & 0x7F) | 0x80)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def _decode_varint(data: bytes, offset: int) -> tuple[int, int]:
    """Decode a base-128 varint, returning ``(value, next_offset)``."""
    value = 0
    shift = 0
    while True:
        if offset >= len(data):
            raise ValueError(f"truncated varint at offset {offset}")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, offset
        shift += 7
        if shift >= 70:
            raise ValueError(f"varint at offset {offset - 1} is longer than 10 bytes")


def _tag(field_number: int, wire_type: int) -> bytes:
    if field_number <= 0:
        raise ValueError(f"field number {field_number} is not positive")
    return encode_varint((field_number << 3) | wire_type)


def _field_varint(field_number: int, value: int) -> bytes:
    """Encode a varint field, omitting the proto3 default value zero."""
    if value == 0:
        return b""
    return _tag(field_number, WIRE_VARINT) + encode_varint(value)


def _field_bool(field_number: int, value: bool) -> bytes:
    return _field_varint(field_number, int(value))


def _field_bytes(field_number: int, payload: bytes) -> bytes:
    """Encode a length-delimited field (string or embedded message)."""
    return _tag(field_number, WIRE_LENGTH) + encode_varint(len(payload)) + payload


def _field_string(field_number: int, value: str) -> bytes:
    """Encode a string field, omitting the proto3 default value."""
    if not value:
        return b""
    return _field_bytes(field_number, value.encode("utf-8"))


def _field_optional_string(field_number: int, value: str | None) -> bytes:
    """Encode an ``optional string`` field, preserving the presence of ``""``."""
    if value is None:
        return b""
    return _field_bytes(field_number, value.encode("utf-8"))


def decode_fields(data: bytes) -> list[WireField]:
    """Decode any protobuf payload into its ``(number, wire type, value)`` fields.

    Groups (wire types 3 and 4) are rejected: the store schema never uses them.
    """
    fields: list[WireField] = []
    offset = 0
    while offset < len(data):
        key, offset = _decode_varint(data, offset)
        field_number = key >> 3
        wire_type = key & 0x07
        if field_number == 0:
            raise ValueError(f"invalid field number 0 at offset {offset}")
        if wire_type == WIRE_VARINT:
            value, offset = _decode_varint(data, offset)
        elif wire_type == WIRE_LENGTH:
            length, offset = _decode_varint(data, offset)
            end = offset + length
            if end > len(data):
                raise ValueError(
                    f"field {field_number} claims {length} bytes but only "
                    f"{len(data) - offset} remain"
                )
            value = data[offset:end]
            offset = end
        elif wire_type in (WIRE_FIXED64, WIRE_FIXED32):
            width = 8 if wire_type == WIRE_FIXED64 else 4
            end = offset + width
            if end > len(data):
                raise ValueError(f"truncated fixed field {field_number}")
            value = data[offset:end]
            offset = end
        else:
            raise ValueError(f"unsupported wire type {wire_type} for field {field_number}")
        fields.append((field_number, wire_type, value))
    return fields


def _matching(fields: Sequence[WireField], field_number: int) -> list[int | bytes]:
    return [value for number, _, value in fields if number == field_number]


def _check_known(fields: Sequence[WireField], allowed: set[int], where: str) -> None:
    for field_number, _, _ in fields:
        if field_number not in allowed:
            raise ValueError(f"{where}: unknown field {field_number}")


def _require_string(fields: Sequence[WireField], field_number: int, where: str) -> str:
    values = _matching(fields, field_number)
    if len(values) != 1:
        raise ValueError(f"{where}: field {field_number} appears {len(values)} times, expected once")
    value = values[0]
    if not isinstance(value, bytes):
        raise ValueError(f"{where}: field {field_number} is not length-delimited")
    return value.decode("utf-8")


def _optional_string(fields: Sequence[WireField], field_number: int, where: str) -> str | None:
    values = _matching(fields, field_number)
    if not values:
        return None
    if len(values) > 1:
        raise ValueError(f"{where}: field {field_number} appears {len(values)} times")
    value = values[0]
    if not isinstance(value, bytes):
        raise ValueError(f"{where}: field {field_number} is not length-delimited")
    return value.decode("utf-8")


def _require_varint(fields: Sequence[WireField], field_number: int, where: str) -> int:
    values = _matching(fields, field_number)
    if len(values) != 1:
        raise ValueError(f"{where}: field {field_number} appears {len(values)} times, expected once")
    value = values[0]
    if not isinstance(value, int):
        raise ValueError(f"{where}: field {field_number} is not a varint")
    return value


def _optional_varint(fields: Sequence[WireField], field_number: int, where: str) -> int:
    values = _matching(fields, field_number)
    if not values:
        return 0
    if len(values) > 1:
        raise ValueError(f"{where}: field {field_number} appears {len(values)} times")
    value = values[0]
    if not isinstance(value, int):
        raise ValueError(f"{where}: field {field_number} is not a varint")
    return value


def _require_message(fields: Sequence[WireField], field_number: int, where: str) -> bytes:
    values = _matching(fields, field_number)
    if len(values) != 1:
        raise ValueError(f"{where}: field {field_number} appears {len(values)} times, expected once")
    value = values[0]
    if not isinstance(value, bytes):
        raise ValueError(f"{where}: field {field_number} is not length-delimited")
    return value


def _repeated_strings(fields: Sequence[WireField], field_number: int, where: str) -> tuple[str, ...]:
    values: list[str] = []
    for number, wire_type, value in fields:
        if number != field_number:
            continue
        if wire_type != WIRE_LENGTH or not isinstance(value, bytes):
            raise ValueError(f"{where}: repeated field {field_number} is not length-delimited")
        values.append(value.decode("utf-8"))
    return tuple(values)


def _repeated_messages(fields: Sequence[WireField], field_number: int, where: str) -> list[bytes]:
    values: list[bytes] = []
    for number, wire_type, value in fields:
        if number != field_number:
            continue
        if wire_type != WIRE_LENGTH or not isinstance(value, bytes):
            raise ValueError(f"{where}: repeated field {field_number} is not length-delimited")
        values.append(value)
    return values


def _encode_source(source: Source) -> bytes:
    parts = [
        _field_varint(1, source.id),
        _field_string(2, source.name),
        _field_string(3, source.language),
        _field_string(4, source.home_url),
    ]
    parts.extend(_field_string(5, mirror) for mirror in source.mirror_urls)
    parts.append(_field_optional_string(6, source.message))
    return b"".join(parts)


def _decode_source(payload: bytes) -> Source:
    fields = decode_fields(payload)
    _check_known(fields, {1, 2, 3, 4, 5, 6}, "Source")
    return Source(
        id=_optional_varint(fields, 1, "Source"),
        name=_require_string(fields, 2, "Source"),
        language=_require_string(fields, 3, "Source"),
        home_url=_optional_string(fields, 4, "Source") or "",
        mirror_urls=_repeated_strings(fields, 5, "Source"),
        message=_optional_string(fields, 6, "Source"),
    )


def _encode_resources(resources: Resources) -> bytes:
    return _field_string(1, resources.apk_url) + _field_string(2, resources.icon_url)


def _decode_resources(payload: bytes) -> Resources:
    fields = decode_fields(payload)
    _check_known(fields, {1, 2}, "Resources")
    return Resources(
        apk_url=_require_string(fields, 1, "Resources"),
        icon_url=_require_string(fields, 2, "Resources"),
    )


def _encode_extension(extension: Extension) -> bytes:
    if extension.content_warning not in CONTENT_WARNING_NAMES:
        raise ValueError(
            f"{extension.package_name}: invalid content warning {extension.content_warning}"
        )
    parts = [
        _field_string(1, extension.name),
        _field_string(2, extension.package_name),
        _field_bytes(3, _encode_resources(extension.resources)),
        _field_string(4, extension.extension_lib),
        _field_varint(5, extension.version_code),
        _field_string(6, extension.version_name),
        _field_varint(7, extension.content_warning),
        _field_bool(8, extension.is_torrent),
    ]
    parts.extend(_field_bytes(9, _encode_source(source)) for source in extension.sources)
    return b"".join(parts)


def _decode_extension(payload: bytes) -> Extension:
    fields = decode_fields(payload)
    _check_known(fields, set(range(1, 10)), "Extension")
    return Extension(
        name=_require_string(fields, 1, "Extension"),
        package_name=_require_string(fields, 2, "Extension"),
        resources=_decode_resources(_require_message(fields, 3, "Extension")),
        extension_lib=_optional_string(fields, 4, "Extension") or "",
        version_code=_optional_varint(fields, 5, "Extension"),
        version_name=_require_string(fields, 6, "Extension"),
        content_warning=_optional_varint(fields, 7, "Extension"),
        is_torrent=bool(_optional_varint(fields, 8, "Extension")),
        sources=tuple(
            _decode_source(source_payload)
            for source_payload in _repeated_messages(fields, 9, "Extension")
        ),
    )


def _encode_extension_list(extensions: Sequence[Extension]) -> bytes:
    return b"".join(_field_bytes(1, _encode_extension(extension)) for extension in extensions)


def _decode_extension_list(payload: bytes) -> tuple[Extension, ...]:
    fields = decode_fields(payload)
    _check_known(fields, {1}, "ExtensionList")
    return tuple(
        _decode_extension(message) for message in _repeated_messages(fields, 1, "ExtensionList")
    )


def _validate_index(index: Index) -> None:
    """Reject an index that would be published in an unusable state."""
    if not index.name:
        raise ValueError("Index.name must not be empty")
    if not index.badge_label:
        raise ValueError("Index.badgeLabel must not be empty")
    if not index.contact.website:
        raise ValueError("Index.contact.website must not be empty")
    if not _SIGNING_KEY_REGEX.fullmatch(index.signing_key):
        raise ValueError(
            "Index.signingKey must be the lowercase sha256 hex fingerprint of the APK certificate"
        )
    has_list = bool(index.extensions)
    has_url = index.extension_list_url is not None
    if has_list == has_url:
        raise ValueError(
            "Index must carry exactly one of extensionList or extensionListUrl"
        )
    for extension in index.extensions:
        if not extension.extension_lib:
            raise ValueError(f"{extension.package_name}: extensionLib must not be empty")
        if extension.content_warning not in CONTENT_WARNING_NAMES:
            raise ValueError(
                f"{extension.package_name}: invalid content warning {extension.content_warning}"
            )


def encode_index(index: Index) -> bytes:
    """Encode an ``Index`` message as protobuf wire format."""
    _validate_index(index)
    parts = [
        _field_string(1, index.name),
        _field_string(2, index.badge_label),
        _field_string(3, index.signing_key),
        _field_bytes(4, _field_string(1, index.contact.website)
                     + _field_optional_string(2, index.contact.discord)),
    ]
    if index.extension_list_url is not None:
        parts.append(_field_string(102, index.extension_list_url))
    else:
        parts.append(_field_bytes(101, _encode_extension_list(index.extensions)))
    return b"".join(parts)


def decode_index(payload: bytes) -> Index:
    """Decode a protobuf ``Index`` message, rejecting unknown fields."""
    fields = decode_fields(payload)
    _check_known(fields, {1, 2, 3, 4, 101, 102}, "Index")
    contact_fields = decode_fields(_require_message(fields, 4, "Index"))
    _check_known(contact_fields, {1, 2}, "Contact")
    contact = Contact(
        website=_require_string(contact_fields, 1, "Contact"),
        discord=_optional_string(contact_fields, 2, "Contact"),
    )

    urls = _matching(fields, 102)
    extension_lists = _matching(fields, 101)
    if urls and extension_lists:
        raise ValueError("Index carries both extensionList and extensionListUrl")
    if urls:
        extensions: tuple[Extension, ...] = ()
        extension_list_url: str | None = _require_string(fields, 102, "Index")
    elif extension_lists:
        extensions = _decode_extension_list(_require_message(fields, 101, "Index"))
        extension_list_url = None
    else:
        raise ValueError("Index carries neither extensionList nor extensionListUrl")

    return Index(
        name=_require_string(fields, 1, "Index"),
        badge_label=_require_string(fields, 2, "Index"),
        signing_key=_require_string(fields, 3, "Index"),
        contact=contact,
        extensions=extensions,
        extension_list_url=extension_list_url,
    )


def _extension_to_json(extension: Extension) -> dict[str, Any]:
    warning = CONTENT_WARNING_NAMES.get(extension.content_warning)
    if warning is None:
        raise ValueError(
            f"{extension.package_name}: invalid content warning {extension.content_warning}"
        )
    sources: list[dict[str, Any]] = []
    for source in extension.sources:
        source_json: dict[str, Any] = {
            "id": source.id,
            "name": source.name,
            "language": source.language,
            "homeUrl": source.home_url,
            "mirrorUrls": list(source.mirror_urls),
        }
        if source.message is not None:
            source_json["message"] = source.message
        sources.append(source_json)
    return {
        "name": extension.name,
        "packageName": extension.package_name,
        "resources": {
            "apkUrl": extension.resources.apk_url,
            "iconUrl": extension.resources.icon_url,
        },
        "extensionLib": extension.extension_lib,
        "versionCode": extension.version_code,
        "versionName": extension.version_name,
        "contentWarning": warning,
        "isTorrent": extension.is_torrent,
        "sources": sources,
    }


def index_to_json(index: Index) -> dict[str, Any]:
    """Build the protobuf JSON equivalent of an ``Index``.

    Unset optional fields are omitted, matching proto3 presence. ``int64`` values
    stay JSON numbers: Animiru and AniZen decode them into ``Long`` with a strict
    kotlinx.serialization parser, which rejects the quoted form of the canonical
    protobuf JSON mapping.
    """
    contact: dict[str, Any] = {"website": index.contact.website}
    if index.contact.discord is not None:
        contact["discord"] = index.contact.discord
    document: dict[str, Any] = {
        "name": index.name,
        "badgeLabel": index.badge_label,
        "signingKey": index.signing_key,
        "contact": contact,
    }
    if index.extension_list_url is not None:
        document["extensionListUrl"] = index.extension_list_url
    else:
        document["extensionList"] = {
            "extensions": [_extension_to_json(extension) for extension in index.extensions],
        }
    return document


def extension_lib_from_version(version_name: str) -> str:
    """Return the MAJOR part of a ``versionName`` (``"17.70"`` -> ``"17"``)."""
    major = version_name.split(".", 1)[0].strip()
    if not major:
        raise ValueError(f"cannot derive extensionLib from versionName {version_name!r}")
    return major


def content_warning_from_nsfw(nsfw: int) -> int:
    """Map the legacy ``nsfw`` flag onto the ``ContentWarning`` enum.

    ``create-repo.py`` derives ``nsfw`` from the ``isNsfw`` build flag, so the
    legacy index only carries 0 or 1. Both Animiru and AniZen display a legacy
    ``nsfw == 1`` entry as NSFW, so the v2 store keeps that meaning.
    """
    return CONTENT_WARNING_SAFE if nsfw <= 0 else CONTENT_WARNING_NSFW


def is_torrent_package(package_name: str) -> bool:
    """Tell whether an extension needs torrent capabilities.

    The v17 build logic has no torrent marker: the ``torrentio*`` modules are the
    only ones linking ``TorrentUtils``, so their module name is the convention.
    """
    module = package_name.rsplit(".", 1)[-1].lower()
    return module.startswith("torrentio")


def _display_name(label: str) -> str:
    """Strip the store prefix the Inspector puts in the APK application label."""
    for prefix in _DISPLAY_NAME_PREFIXES:
        if label.startswith(prefix):
            return label[len(prefix):]
    return label


def _join_url(base_url: str, *parts: str) -> str:
    return "/".join([base_url.rstrip("/"), *parts])


def build_index(meta: StoreMeta, entries: Iterable[Mapping[str, Any]]) -> Index:
    """Build the v2 store from the entries of ``index.min.json``.

    The legacy entries are the keiyoushi/Aniyomi index rows produced by
    ``create-repo.py`` (``pkg``, ``apk``, ``name``, ``version``, ``code``,
    ``nsfw``, ``sources``). Extensions are sorted by package name so that the
    payload does not depend on the order of the input rows.
    """
    if not meta.base_url.startswith(("http://", "https://")):
        raise ValueError(f"the public base URL must be absolute, got {meta.base_url!r}")
    extensions: list[Extension] = []
    for entry in entries:
        package_name = str(entry["pkg"])
        apk = str(entry["apk"])
        version = str(entry["version"])
        sources = tuple(
            Source(
                id=int(source["id"]),
                name=str(source["name"]),
                language=str(source["lang"]),
                home_url=str(source.get("baseUrl") or ""),
                mirror_urls=tuple(str(mirror) for mirror in source.get("mirrorUrls") or ()),
                message=source.get("message"),
            )
            for source in entry.get("sources") or ()
        )
        extensions.append(
            Extension(
                name=_display_name(str(entry["name"])),
                package_name=package_name,
                resources=Resources(
                    apk_url=_join_url(meta.base_url, "apk", apk),
                    icon_url=_join_url(meta.base_url, "icon", f"{package_name}{_ICON_SUFFIX}"),
                ),
                version_code=int(entry["code"]),
                version_name=version,
                content_warning=content_warning_from_nsfw(int(entry["nsfw"])),
                is_torrent=is_torrent_package(package_name),
                sources=sources,
                extension_lib=extension_lib_from_version(version),
            )
        )
    extensions.sort(key=lambda extension: extension.package_name)
    if not extensions:
        raise ValueError("refusing to publish an empty extension store")
    return Index(
        name=meta.name,
        badge_label=meta.badge_label,
        signing_key=meta.signing_key,
        contact=Contact(website=meta.website, discord=meta.discord),
        extensions=tuple(extensions),
    )


def write_store(index: Index, repo_dir: Path) -> tuple[Path, Path]:
    """Write ``index.pb`` and its ``index.json`` twin, returning their paths."""
    payload = encode_index(index)
    repo_dir.mkdir(parents=True, exist_ok=True)
    pb_path = repo_dir.joinpath(STORE_INDEX_PB)
    json_path = repo_dir.joinpath(STORE_INDEX_JSON)
    pb_path.write_bytes(payload)
    json_path.write_text(
        json.dumps(index_to_json(index), ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    return pb_path, json_path


def load_repo_json(repo_dir: Path) -> dict[str, Any]:
    """Load the legacy ``repo.json`` of a channel directory."""
    path = repo_dir.joinpath(REPO_JSON)
    with path.open(encoding="utf-8") as repo_file:
        data = json.load(repo_file)
    if not isinstance(data, dict):
        raise ValueError(f"{path} does not contain a JSON object")
    return data


def store_meta_from_repo_json(repo_data: Mapping[str, Any]) -> StoreMeta:
    """Build the store metadata from a legacy ``repo.json`` payload."""
    meta = repo_data.get("meta")
    if not isinstance(meta, Mapping):
        raise ValueError("repo.json has no 'meta' object")
    try:
        name = str(meta["name"])
        signing_key = str(meta["signingKeyFingerprint"])
        website = str(meta["website"])
    except KeyError as error:
        raise ValueError(f"repo.json meta is missing {error.args[0]!r}") from None
    icon_url = meta.get("iconUrl")
    if not isinstance(icon_url, str) or not icon_url.endswith(f"/icon{_ICON_SUFFIX}"):
        raise ValueError("repo.json meta.iconUrl cannot be used to derive the public base URL")
    base_url = icon_url[: -len(f"/icon{_ICON_SUFFIX}")]
    short_name = meta.get("shortName")
    return StoreMeta(
        name=name,
        badge_label=str(short_name) if short_name else name,
        signing_key=signing_key,
        website=website,
        base_url=base_url,
    )


def write_repo_index_v2(repo_dir: Path, index_url: str) -> bool:
    """Point ``repo.json`` at the v2 index, returning whether the file changed."""
    repo_data = load_repo_json(repo_dir)
    if repo_data.get("index_v2") == index_url:
        return False
    repo_data["index_v2"] = index_url
    repo_dir.joinpath(REPO_JSON).write_text(
        json.dumps(repo_data, ensure_ascii=False, separators=(",", ":")),
        encoding="utf-8",
    )
    return True


def _as_int(value: Any) -> int | None:
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def _check_legacy_consistency(index: Index, entries: Sequence[Mapping[str, Any]]) -> list[str]:
    """Compare a decoded ``index.pb`` with the legacy ``index.min.json`` rows."""
    errors: list[str] = []
    legacy_by_package = {str(entry.get("pkg")): entry for entry in entries}
    if len(legacy_by_package) != len(entries):
        errors.append(f"{LEGACY_INDEX_JSON} contains duplicate package names")
    if len(index.extensions) != len(entries):
        errors.append(
            f"extension count mismatch: {len(index.extensions)} in {STORE_INDEX_PB}, "
            f"{len(entries)} in {LEGACY_INDEX_JSON}"
        )
    for extension in index.extensions:
        package = extension.package_name
        entry = legacy_by_package.get(package)
        if entry is None:
            errors.append(f"{package}: missing from {LEGACY_INDEX_JSON}")
            continue
        version_code = _as_int(entry.get("code"))
        if version_code != extension.version_code:
            errors.append(
                f"{package}: versionCode is {extension.version_code} in {STORE_INDEX_PB} "
                f"but {entry.get('code')} in {LEGACY_INDEX_JSON}"
            )
        if str(entry.get("version")) != extension.version_name:
            errors.append(
                f"{package}: versionName is {extension.version_name!r} in {STORE_INDEX_PB} "
                f"but {entry.get('version')!r} in {LEGACY_INDEX_JSON}"
            )
        expected_warning = content_warning_from_nsfw(_as_int(entry.get("nsfw")) or 0)
        if extension.content_warning != expected_warning:
            errors.append(
                f"{package}: contentWarning {CONTENT_WARNING_NAMES[extension.content_warning]} "
                f"does not match nsfw={entry.get('nsfw')}"
            )
        if extension.is_torrent != is_torrent_package(package):
            errors.append(f"{package}: isTorrent does not match the package convention")
        if extension.extension_lib != extension_lib_from_version(extension.version_name):
            errors.append(
                f"{package}: extensionLib {extension.extension_lib!r} does not match "
                f"versionName {extension.version_name!r}"
            )
        for label, url in (
            ("apkUrl", extension.resources.apk_url),
            ("iconUrl", extension.resources.icon_url),
        ):
            if not url.startswith(("http://", "https://")):
                errors.append(f"{package}: {label} is not an absolute URL: {url!r}")
        apk = entry.get("apk")
        if isinstance(apk, str) and not extension.resources.apk_url.endswith(f"/{apk}"):
            errors.append(f"{package}: apkUrl does not point at {apk!r}")
        legacy_sources = entry.get("sources") or ()
        if len(legacy_sources) != len(extension.sources):
            errors.append(
                f"{package}: source count mismatch ({len(extension.sources)} in {STORE_INDEX_PB}, "
                f"{len(legacy_sources)} in {LEGACY_INDEX_JSON})"
            )
            continue
        for position, (legacy_source, source) in enumerate(
            zip(legacy_sources, extension.sources)
        ):
            where = f"{package} source #{position}"
            if _as_int(legacy_source.get("id")) != source.id:
                errors.append(
                    f"{where}: id is {source.id} in {STORE_INDEX_PB} but "
                    f"{legacy_source.get('id')!r} in {LEGACY_INDEX_JSON}"
                )
            if str(legacy_source.get("name")) != source.name:
                errors.append(f"{where}: name does not match {LEGACY_INDEX_JSON}")
            if str(legacy_source.get("lang")) != source.language:
                errors.append(f"{where}: language does not match {LEGACY_INDEX_JSON}")
            if str(legacy_source.get("baseUrl") or "") != source.home_url:
                errors.append(f"{where}: homeUrl does not match {LEGACY_INDEX_JSON}")
    return errors


def check_store(repo_dir: Path) -> list[str]:
    """Verify ``index.pb``, ``index.json``, ``index.min.json`` and ``repo.json``.

    Returns a list of human readable errors; an empty list means the published
    store is consistent.
    """
    errors: list[str] = []
    pb_path = repo_dir.joinpath(STORE_INDEX_PB)
    json_path = repo_dir.joinpath(STORE_INDEX_JSON)
    min_path = repo_dir.joinpath(LEGACY_INDEX_JSON)
    missing = [path.name for path in (pb_path, json_path, min_path) if not path.exists()]
    if missing:
        return [f"missing file(s) in {repo_dir}: {', '.join(missing)}"]

    payload = pb_path.read_bytes()
    try:
        index = decode_index(payload)
    except ValueError as error:
        return [f"{STORE_INDEX_PB} does not decode: {error}"]
    try:
        reencoded = encode_index(index)
    except ValueError as error:
        return [f"{STORE_INDEX_PB} cannot be re-encoded: {error}"]
    if reencoded != payload:
        errors.append(f"{STORE_INDEX_PB} is not canonical: re-encoding produces different bytes")
    if index.extension_list_url is not None:
        errors.append(f"{STORE_INDEX_PB} uses extensionListUrl instead of inlining extensions")

    expected_json = index_to_json(index)
    try:
        actual_json = json.loads(json_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        errors.append(f"{STORE_INDEX_JSON} is unreadable: {error}")
        actual_json = None
    if isinstance(actual_json, list):
        errors.append(
            f"{STORE_INDEX_JSON} is the legacy extension list, not the store v2 twin "
            "(the publish workflow overwrites it with `cp repo/index.min.json repo/index.json`)"
        )
    elif actual_json is not None and actual_json != expected_json:
        errors.append(f"{STORE_INDEX_JSON} does not match {STORE_INDEX_PB}")

    try:
        legacy_entries = json.loads(min_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        errors.append(f"{LEGACY_INDEX_JSON} is unreadable: {error}")
        legacy_entries = None
    if legacy_entries is not None:
        if not isinstance(legacy_entries, list):
            errors.append(f"{LEGACY_INDEX_JSON} does not contain a JSON list")
        else:
            errors.extend(_check_legacy_consistency(index, legacy_entries))

    repo_path = repo_dir.joinpath(REPO_JSON)
    if repo_path.exists():
        try:
            repo_data = load_repo_json(repo_dir)
            repo_meta = store_meta_from_repo_json(repo_data)
        except (OSError, ValueError, json.JSONDecodeError) as error:
            errors.append(f"{REPO_JSON} is unusable: {error}")
        else:
            expected_index_v2 = f"{repo_meta.base_url}/{STORE_INDEX_PB}"
            if repo_data.get("index_v2") != expected_index_v2:
                errors.append(
                    f"{REPO_JSON} index_v2 is {repo_data.get('index_v2')!r}, "
                    f"expected {expected_index_v2!r}"
                )
            if repo_meta.name != index.name:
                errors.append(f"{REPO_JSON} meta.name does not match {STORE_INDEX_PB}")
            if repo_meta.badge_label != index.badge_label:
                errors.append(f"{REPO_JSON} meta.shortName does not match badgeLabel")
            if repo_meta.signing_key != index.signing_key:
                errors.append(f"{REPO_JSON} meta.signingKeyFingerprint does not match signingKey")
    return errors


def _assert_true(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


_SAMPLE_SIGNING_KEY: Final = "0123456789abcdef" * 4

_SAMPLE_ENTRIES: Final[list[dict[str, Any]]] = [
    {
        "name": "Aniyomi: Anime-Sama",
        "pkg": "eu.kanade.tachiyomi.animeextension.fr.animesama",
        "apk": "aniyomi-fr.animesama-v17.70.apk",
        "lang": "fr",
        "code": 70,
        "version": "17.70",
        "nsfw": 0,
        "sources": [
            {
                "name": "Anime-Sama",
                "lang": "fr",
                "id": "3688044905832724625",
                "baseUrl": "https://anime-sama.to",
                "versionId": 1,
            },
            {
                "name": "Anime-Sama VF",
                "lang": "fr",
                "id": "42",
                "baseUrl": "https://anime-sama.to/vf",
                "versionId": 1,
            },
        ],
    },
    {
        "name": "Aniyomi: Torrentio (Torrent / Debrid)",
        "pkg": "eu.kanade.tachiyomi.animeextension.all.torrentio",
        "apk": "aniyomi-all.torrentio-v17.13.apk",
        "lang": "all",
        "code": 13,
        "version": "17.13",
        "nsfw": 0,
        "sources": [
            {
                "name": "Torrentio (Torrent / Debrid)",
                "lang": "all",
                "id": "3688044905832724626",
                "baseUrl": "https://torrentio.strem.fun",
                "versionId": 1,
            },
        ],
    },
    {
        "name": "Aniyomi: Movix",
        "pkg": "eu.kanade.tachiyomi.animeextension.fr.movix",
        "apk": "aniyomi-fr.movix-v17.25.apk",
        "lang": "fr",
        "code": 25,
        "version": "17.25",
        "nsfw": 1,
        "sources": [
            {
                "name": "Movix",
                "lang": "fr",
                "id": "111",
                "baseUrl": "https://movix.xyz",
                "versionId": 2,
            },
        ],
    },
]


def _sample_meta() -> StoreMeta:
    return StoreMeta(
        name="Sample Store",
        badge_label="SAMPLE",
        signing_key=_SAMPLE_SIGNING_KEY,
        website="https://example.com",
        base_url="https://example.com/store",
        discord="https://discord.gg/example",
    )


def _codec_index() -> Index:
    """An index covering every optional field, mirror URL and the MIXED warning."""
    return Index(
        name="Codec Store",
        badge_label="CS",
        signing_key=_SAMPLE_SIGNING_KEY,
        contact=Contact(website="https://example.com", discord=None),
        extensions=(
            Extension(
                name="Mixed Source",
                package_name="com.example.mixed",
                resources=Resources(
                    apk_url="https://example.com/apk/mixed.apk",
                    icon_url="https://example.com/icon/com.example.mixed.png",
                ),
                version_code=300,
                version_name="17.300",
                content_warning=CONTENT_WARNING_MIXED,
                sources=(
                    Source(
                        id=1,
                        name="Main",
                        language="fr",
                        home_url="https://example.com",
                        mirror_urls=("https://mirror1.example.com", "https://mirror2.example.com"),
                        message="**Work in progress**",
                    ),
                    Source(id=1 << 40, name="Mirror only", language="en"),
                ),
                extension_lib="17",
                is_torrent=False,
            ),
        ),
    )


def _write_legacy_min(repo_dir: Path, entries: Sequence[Mapping[str, Any]]) -> None:
    repo_dir.joinpath(LEGACY_INDEX_JSON).write_text(
        json.dumps(entries, ensure_ascii=False, separators=(",", ":")),
        encoding="utf-8",
    )


def _write_repo_json(repo_dir: Path, meta: StoreMeta) -> None:
    repo_dir.joinpath(REPO_JSON).write_text(
        json.dumps(
            {
                "meta": {
                    "name": meta.name,
                    "shortName": meta.badge_label,
                    "website": meta.website,
                    "signingKeyFingerprint": meta.signing_key,
                    "iconUrl": f"{meta.base_url}/icon.png",
                },
            },
            ensure_ascii=False,
            separators=(",", ":"),
        ),
        encoding="utf-8",
    )


def _test_wire_layout() -> str:
    payload = encode_index(_codec_index())
    fields = decode_fields(payload)
    tags = [(number, wire_type) for number, wire_type, _ in fields]
    _assert_true(
        tags == [(1, WIRE_LENGTH), (2, WIRE_LENGTH), (3, WIRE_LENGTH), (4, WIRE_LENGTH),
                 (101, WIRE_LENGTH)],
        f"Index wire layout is {tags}",
    )
    _assert_true(_require_string(fields, 1, "Index") == "Codec Store", "name field 1")
    _assert_true(_require_string(fields, 2, "Index") == "CS", "badgeLabel field 2")
    _assert_true(_require_string(fields, 3, "Index") == _SAMPLE_SIGNING_KEY, "signingKey field 3")

    contact_fields = decode_fields(_require_message(fields, 4, "Index"))
    _assert_true(
        [(number, wire_type) for number, wire_type, _ in contact_fields] == [(1, WIRE_LENGTH)],
        "Contact must only carry website when discord is unset",
    )
    _assert_true(
        _require_string(contact_fields, 1, "Contact") == "https://example.com",
        "Contact.website field 1",
    )

    extension_list_fields = decode_fields(_require_message(fields, 101, "Index"))
    _assert_true(
        [(number, wire_type) for number, wire_type, _ in extension_list_fields] == [(1, WIRE_LENGTH)],
        "ExtensionList.extensions field 1",
    )
    extension_payloads = _repeated_messages(extension_list_fields, 1, "ExtensionList")
    _assert_true(len(extension_payloads) == 1, "one extension expected")
    extension_fields = decode_fields(extension_payloads[0])
    extension_tags = [(number, wire_type) for number, wire_type, _ in extension_fields]
    _assert_true(
        extension_tags == [
            (1, WIRE_LENGTH), (2, WIRE_LENGTH), (3, WIRE_LENGTH), (4, WIRE_LENGTH),
            (5, WIRE_VARINT), (6, WIRE_LENGTH), (7, WIRE_VARINT), (9, WIRE_LENGTH),
            (9, WIRE_LENGTH),
        ],
        f"Extension wire layout is {extension_tags}",
    )
    _assert_true(_require_varint(extension_fields, 5, "Extension") == 300, "versionCode field 5")
    _assert_true(
        _require_varint(extension_fields, 7, "Extension") == CONTENT_WARNING_MIXED,
        "contentWarning field 7",
    )
    _assert_true(
        not _matching(extension_fields, 8),
        "isTorrent=false must be omitted (proto3 default)",
    )

    resources_fields = decode_fields(_require_message(extension_fields, 3, "Extension"))
    _assert_true(
        [(number, wire_type) for number, wire_type, _ in resources_fields]
        == [(1, WIRE_LENGTH), (2, WIRE_LENGTH)],
        "Resources.apkUrl/iconUrl fields 1 and 2",
    )

    source_payloads = _repeated_messages(extension_fields, 9, "Extension")
    _assert_true(len(source_payloads) == 2, "two sources expected")
    full_source = decode_fields(source_payloads[0])
    _assert_true(
        [(number, wire_type) for number, wire_type, _ in full_source]
        == [(1, WIRE_VARINT), (2, WIRE_LENGTH), (3, WIRE_LENGTH), (4, WIRE_LENGTH),
            (5, WIRE_LENGTH), (5, WIRE_LENGTH), (6, WIRE_LENGTH)],
        "Source wire layout with mirrors and message",
    )
    _assert_true(_require_varint(full_source, 1, "Source") == 1, "Source.id field 1")
    _assert_true(
        _repeated_strings(full_source, 5, "Source")
        == ("https://mirror1.example.com", "https://mirror2.example.com"),
        "Source.mirrorUrls field 5",
    )
    _assert_true(
        _optional_string(full_source, 6, "Source") == "**Work in progress**",
        "Source.message field 6",
    )
    sparse_source = decode_fields(source_payloads[1])
    _assert_true(
        [(number, wire_type) for number, wire_type, _ in sparse_source]
        == [(1, WIRE_VARINT), (2, WIRE_LENGTH), (3, WIRE_LENGTH)],
        "empty homeUrl, mirrors and message must be omitted",
    )
    _assert_true(_require_varint(sparse_source, 1, "Source") == 1 << 40, "large Source.id")

    _assert_true(len(encode_varint(1)) == 1, "varint 1 must be one byte")
    _assert_true(len(encode_varint(1 << 40)) == 6, "varint 2^40 must be six bytes")
    _assert_true(
        len(encode_varint(3688044905832724625)) == 9,
        "a 62 bit id must use a nine byte varint",
    )
    _assert_true(encode_varint(300) == b"\xac\x02", "varint 300 must encode as ac 02")
    _assert_true(
        encode_varint(3688044905832724625)
        == bytes((0x91, 0xF1, 0xE4, 0xFE, 0xD3, 0xA9, 0xA4, 0x97, 0x33)),
        "a 62 bit id must use the protobuf varint bytes",
    )
    _assert_true(
        _field_string(1, "abc") == b"\x0a\x03abc",
        "string fields must use tag 0x0a and a length prefix",
    )
    _assert_true(
        CONTENT_WARNING_NAMES
        == {
            0: "CONTENT_WARNING_UNSPECIFIED",
            1: "CONTENT_WARNING_SAFE",
            2: "CONTENT_WARNING_MIXED",
            3: "CONTENT_WARNING_NSFW",
        },
        "ContentWarning enum numbers",
    )
    return f"{len(payload)} bytes, field numbers and wire types verified"


def _test_round_trip() -> str:
    codec = _codec_index()
    decoded = decode_index(encode_index(codec))
    _assert_true(decoded == codec, "extensions branch does not round-trip")
    _assert_true(decoded.contact.discord is None, "unset optional discord must stay None")

    for warning, name in CONTENT_WARNING_NAMES.items():
        variant = replace(
            codec,
            extensions=(replace(codec.extensions[0], content_warning=warning),),
        )
        _assert_true(
            decode_index(encode_index(variant)) == variant,
            f"ContentWarning {name} does not round-trip",
        )

    url_index = replace(
        codec,
        extensions=(),
        extension_list_url="https://example.com/extensions.pb",
    )
    url_payload = encode_index(url_index)
    url_tags = [(number, wire_type) for number, wire_type, _ in decode_fields(url_payload)]
    _assert_true(
        url_tags == [(1, WIRE_LENGTH), (2, WIRE_LENGTH), (3, WIRE_LENGTH), (4, WIRE_LENGTH),
                     (102, WIRE_LENGTH)],
        f"extensionListUrl wire layout is {url_tags}",
    )
    _assert_true(
        decode_index(url_payload) == url_index,
        "extensionListUrl branch does not round-trip",
    )
    _assert_true(
        index_to_json(url_index).get("extensionListUrl") == "https://example.com/extensions.pb",
        "JSON twin must use the extensionListUrl key",
    )

    for bad in (
        replace(codec, signing_key="not-a-fingerprint"),
        replace(codec, name=""),
        replace(codec, extensions=(), extension_list_url=None),
        replace(
            codec,
            extensions=(replace(codec.extensions[0], content_warning=9),),
        ),
    ):
        try:
            encode_index(bad)
        except ValueError:
            continue
        raise AssertionError(f"invalid index was encoded: {bad!r}")
    return "Index/Contact/ExtensionList/Extension/Resources/Source and all enum values"


def _test_build(index: Index) -> str:
    packages = [extension.package_name for extension in index.extensions]
    _assert_true(packages == sorted(packages), "extensions must be sorted by packageName")
    _assert_true(
        packages
        == [
            "eu.kanade.tachiyomi.animeextension.all.torrentio",
            "eu.kanade.tachiyomi.animeextension.fr.animesama",
            "eu.kanade.tachiyomi.animeextension.fr.movix",
        ],
        f"unexpected extension set {packages}",
    )
    by_package = {extension.package_name: extension for extension in index.extensions}
    anime_sama = by_package["eu.kanade.tachiyomi.animeextension.fr.animesama"]
    _assert_true(anime_sama.name == "Anime-Sama", "the Aniyomi label prefix must be stripped")
    _assert_true(anime_sama.version_code == 70, "versionCode comes from the legacy code")
    _assert_true(anime_sama.extension_lib == EXTENSION_LIB, "extensionLib comes from the major")
    _assert_true(anime_sama.content_warning == CONTENT_WARNING_SAFE, "nsfw=0 is SAFE")
    _assert_true(not anime_sama.is_torrent, "anime-sama is not a torrent extension")
    _assert_true(
        anime_sama.resources.apk_url
        == "https://example.com/store/apk/aniyomi-fr.animesama-v17.70.apk",
        "apkUrl must be absolute",
    )
    _assert_true(
        anime_sama.resources.icon_url
        == "https://example.com/store/icon/eu.kanade.tachiyomi.animeextension.fr.animesama.png",
        "iconUrl must be absolute",
    )
    torrentio = by_package["eu.kanade.tachiyomi.animeextension.all.torrentio"]
    _assert_true(torrentio.is_torrent, "torrentio must be flagged as a torrent extension")
    movix = by_package["eu.kanade.tachiyomi.animeextension.fr.movix"]
    _assert_true(movix.content_warning == CONTENT_WARNING_NSFW, "nsfw=1 is NSFW")
    _assert_true(
        int(_SAMPLE_ENTRIES[0]["sources"][0]["id"]) == 3688044905832724625,
        "string ids must be converted to int64",
    )
    return f"{len(index.extensions)} extensions, sorted, absolute resources, extensionLib {EXTENSION_LIB}"


def _test_determinism(index: Index) -> str:
    payload = encode_index(index)
    shuffled = build_index(_sample_meta(), list(reversed(_SAMPLE_ENTRIES)))
    _assert_true(
        encode_index(shuffled) == payload,
        "the payload must not depend on the order of the legacy rows",
    )
    _assert_true(encode_index(index) == payload, "encoding must be idempotent")
    _assert_true(
        index_to_json(shuffled) == index_to_json(index),
        "the JSON twin must not depend on the order of the legacy rows",
    )
    return f"sha256 {hashlib.sha256(payload).hexdigest()} on every generation"


def _test_files(index: Index) -> str:
    meta = _sample_meta()
    with tempfile.TemporaryDirectory(prefix="index-pb-") as tmp:
        root = Path(tmp)
        first = root.joinpath("first")
        second = root.joinpath("second")
        for directory in (first, second):
            write_store(index, directory)
            _write_legacy_min(directory, _SAMPLE_ENTRIES)
            _write_repo_json(directory, meta)
            _assert_true(
                write_repo_index_v2(directory, f"{meta.base_url}/{STORE_INDEX_PB}"),
                "repo.json must gain index_v2",
            )
            _assert_true(
                not write_repo_index_v2(directory, f"{meta.base_url}/{STORE_INDEX_PB}"),
                "writing the same index_v2 twice must be a no-op",
            )
            errors = check_store(directory)
            _assert_true(not errors, f"store check failed: {errors}")
        _assert_true(
            first.joinpath(STORE_INDEX_PB).read_bytes()
            == second.joinpath(STORE_INDEX_PB).read_bytes(),
            "two generations must produce a byte-identical index.pb",
        )
        _assert_true(
            first.joinpath(STORE_INDEX_JSON).read_bytes()
            == second.joinpath(STORE_INDEX_JSON).read_bytes(),
            "two generations must produce a byte-identical index.json",
        )

        tampered = [dict(entry) for entry in _SAMPLE_ENTRIES]
        tampered[0] = {**tampered[0], "code": 999}
        _write_legacy_min(first, tampered)
        errors = check_store(first)
        _assert_true(
            any("versionCode" in error for error in errors),
            f"a stale versionCode must be reported, got {errors}",
        )
        _write_legacy_min(first, _SAMPLE_ENTRIES)

        first.joinpath(STORE_INDEX_JSON).write_text(
            json.dumps(_SAMPLE_ENTRIES, separators=(",", ":")),
            encoding="utf-8",
        )
        errors = check_store(first)
        _assert_true(
            any("legacy extension list" in error for error in errors),
            f"a legacy index.json must be reported, got {errors}",
        )
    return "index.pb / index.json / index.min.json / repo.json consistent, tampering detected"


def _self_test() -> None:
    print("index_pb self-test")
    index = build_index(_sample_meta(), _SAMPLE_ENTRIES)
    print(f"  [1/5] wire layout   {_test_wire_layout()}")
    print(f"  [2/5] round-trip    {_test_round_trip()}")
    print(f"  [3/5] build_index   {_test_build(index)}")
    print(f"  [4/5] determinism   {_test_determinism(index)}")
    print(f"  [5/5] files         {_test_files(index)}")
    print("self-test OK")


def _run_check(repo_dir: Path) -> int:
    errors = check_store(repo_dir)
    if errors:
        print(f"store check FAILED for {repo_dir}", file=sys.stderr)
        for error in errors:
            print(f"  - {error}", file=sys.stderr)
        return 1
    payload = repo_dir.joinpath(STORE_INDEX_PB).read_bytes()
    index = decode_index(payload)
    print(f"store check OK for {repo_dir}")
    print(f"  {STORE_INDEX_PB}: {len(payload)} bytes, sha256 {hashlib.sha256(payload).hexdigest()}")
    print(
        f"  store: {index.name} [{index.badge_label}], "
        f"signingKey {index.signing_key}, contact {index.contact.website}"
    )
    for extension in index.extensions:
        flags = [CONTENT_WARNING_NAMES[extension.content_warning]]
        if extension.is_torrent:
            flags.append("torrent")
        print(
            f"  - {extension.package_name} {extension.version_name} "
            f"(code {extension.version_code}, lib {extension.extension_lib}, "
            f"{', '.join(flags)}, {len(extension.sources)} source(s))"
        )
    return 0


def _run_dump(path: Path) -> int:
    try:
        index = decode_index(path.read_bytes())
    except (OSError, ValueError) as error:
        print(f"cannot decode {path}: {error}", file=sys.stderr)
        return 1
    document = json.dumps(index_to_json(index), ensure_ascii=False, indent=2)
    try:
        sys.stdout.write(document + "\n")
        sys.stdout.flush()
    except BrokenPipeError:
        # The reader closed the pipe early (e.g. `--dump index.pb | head`).
        os.dup2(os.open(os.devnull, os.O_WRONLY), sys.stdout.fileno())
    return 0


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Encode, decode and verify the extensions-lib v17 store index.",
    )
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument(
        "--self-test",
        action="store_true",
        help="verify the wire codec, determinism and the file consistency checks",
    )
    group.add_argument(
        "--check",
        metavar="REPO_DIR",
        type=Path,
        help="verify the index.pb/index.json/index.min.json/repo.json of a channel directory",
    )
    group.add_argument(
        "--dump",
        metavar="INDEX_PB",
        type=Path,
        help="print the protobuf JSON equivalent of an index.pb file",
    )
    args = parser.parse_args(argv)

    if args.self_test:
        try:
            _self_test()
        except AssertionError as error:
            print(f"self-test FAILED: {error}", file=sys.stderr)
            return 1
        return 0
    if args.check is not None:
        if not args.check.is_dir():
            print(f"error: {args.check} is not a directory", file=sys.stderr)
            return 2
        return _run_check(args.check)
    return _run_dump(args.dump)


if __name__ == "__main__":
    raise SystemExit(main())
