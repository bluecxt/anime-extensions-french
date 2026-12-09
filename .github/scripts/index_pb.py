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
"""

import json
import re
from dataclasses import dataclass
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
