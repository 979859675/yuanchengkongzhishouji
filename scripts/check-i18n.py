#!/usr/bin/env python3
"""Validates Android strings.xml and tsfunnel/i18n/*.json translations.

Fails on syntax errors, unknown keys, format-specifier mismatches or invalid
percent escapes, missing locales_config.xml entries, or malformed plurals.
Missing translations in a non-English locale are allowed (Android and tsfunnel
fall back to English) and reported as coverage statistics so UI copy changes
never block development.
"""

from __future__ import annotations

import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID_RES = ROOT / "android-app" / "res"
LOCALES_CONFIG = ANDROID_RES / "xml" / "locales_config.xml"
GO_I18N_DIR = ROOT / "tsfunnel" / "i18n"

# Android strings in this project only use plain %s/%d or positional %1$s/%1$d.
JAVA_TOKEN_RE = re.compile(r"(?:(\d+)\$)?([sd])")
# Go strings in this project only use plain %s or %d (and %% for literal percent).
GO_TOKEN_RE = re.compile(r"([sd])")
# Keys whose single %s is replaced literally by consentIntroHTML (must stay %s).
GO_LITERAL_REPLACE_KEYS = {"consent_intro_full", "consent_intro_read"}

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def parse_java_placeholders(text: str) -> tuple[dict[int, str], list[str]]:
    """Validates every '%' in an Android string and returns {pos: verb}."""
    out: dict[int, str] = {}
    errs: list[str] = []
    implicit = 0
    non_positional = 0
    i = 0
    n = len(text)
    while i < n:
        if text[i] != "%":
            i += 1
            continue
        if i + 1 < n and text[i + 1] == "%":
            i += 2
            continue
        m = JAVA_TOKEN_RE.match(text, i + 1)
        if not m:
            snippet = text[i : min(n, i + 8)]
            errs.append(f"invalid format specifier starting at {snippet!r} (escape literal % as %%)")
            i += 1
            continue
        if m.group(1) is not None:
            pos = int(m.group(1))
            if pos < 1:
                errs.append(f"placeholder index must be >= 1, got %{m.group(0)}")
        else:
            implicit += 1
            non_positional += 1
            pos = implicit
        verb = m.group(2)
        if pos in out and out[pos] != verb:
            errs.append(f"conflicting types for argument {pos}: %{pos}${out[pos]} vs %{pos}${verb}")
        else:
            out[pos] = verb
        i = m.end()
    if len(out) > 1 and non_positional > 0:
        errs.append("multiple placeholders must use positional specifiers (e.g. %1$s, %2$s)")
    return out, errs


def parse_go_placeholders(text: str) -> tuple[list[str], list[str]]:
    """Validates every '%' in a Go translation string and returns ordered verbs."""
    out: list[str] = []
    errs: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        if text[i] != "%":
            i += 1
            continue
        if i + 1 < n and text[i + 1] == "%":
            i += 2
            continue
        m = GO_TOKEN_RE.match(text, i + 1)
        if not m:
            snippet = text[i : min(n, i + 8)]
            errs.append(f"unsupported Go placeholder starting at {snippet!r} (only %s, %d, %% allowed)")
            i += 1
            continue
        out.append(m.group(1))
        i = m.end()
    return out, errs


def qualifier_to_bcp47(dirname: str) -> str:
    """Converts Android values-<qualifier> directory name to a BCP 47 tag."""
    q = dirname[len("values-"):]
    if q.startswith("b+"):
        return q[2:].replace("+", "-")
    m = re.fullmatch(r"([a-z]{2,3})-r([A-Z]{2})", q)
    if m:
        return f"{m.group(1)}-{m.group(2)}"
    return q


def parse_android_strings(path: Path) -> tuple[dict[str, tuple[str, bool]], dict[str, dict[str, str]]]:
    tree = ET.parse(path)
    root = tree.getroot()
    strings: dict[str, tuple[str, bool]] = {}
    plurals: dict[str, dict[str, str]] = {}
    for child in root:
        if child.tag == "string":
            name = child.attrib.get("name", "")
            translatable = child.attrib.get("translatable", "true").lower() != "false"
            strings[name] = ("".join(child.itertext()), translatable)
        elif child.tag == "plurals":
            name = child.attrib.get("name", "")
            items: dict[str, str] = {}
            for item in child:
                if item.tag == "item":
                    items[item.attrib.get("quantity", "")] = "".join(item.itertext())
            plurals[name] = items
    return strings, plurals


def check_android(errors: list[str]) -> None:
    base_path = ANDROID_RES / "values" / "strings.xml"
    if not base_path.is_file():
        errors.append(f"Missing base file: {base_path}")
        return

    base_strings, base_plurals = parse_android_strings(base_path)
    base_rel = base_path.relative_to(ROOT)
    base_string_fmts: dict[str, dict[int, str]] = {}
    for key, (val, _) in base_strings.items():
        fmt, fmt_errs = parse_java_placeholders(val)
        for e in fmt_errs:
            errors.append(f"{base_rel}: string '{key}': {e}")
        base_string_fmts[key] = fmt

    base_plural_fmts: dict[str, dict[int, str]] = {}
    for key, items in base_plurals.items():
        if "other" not in items:
            errors.append(f"{base_rel}: plurals '{key}' must include quantity=\"other\"")
            continue
        other_fmt, other_errs = parse_java_placeholders(items["other"])
        for e in other_errs:
            errors.append(f"{base_rel}: plurals '{key}'[other]: {e}")
        base_plural_fmts[key] = other_fmt
        for qty, val in items.items():
            if qty == "other":
                continue
            fmt, fmt_errs = parse_java_placeholders(val)
            for e in fmt_errs:
                errors.append(f"{base_rel}: plurals '{key}'[{qty}]: {e}")
            if fmt != other_fmt:
                errors.append(f"{base_rel}: plurals '{key}'[{qty}] placeholders {fmt} != other {other_fmt}")

    translatable_strings = {k: v for k, (v, tr) in base_strings.items() if tr}
    non_translatable = {k for k, (_, tr) in base_strings.items() if not tr}

    # Verify locales_config.xml exists and parse declared locales.
    declared_locales: set[str] = set()
    if not LOCALES_CONFIG.is_file():
        errors.append(f"Missing {LOCALES_CONFIG}")
    else:
        cfg_root = ET.parse(LOCALES_CONFIG).getroot()
        for child in cfg_root:
            if child.tag == "locale":
                name = child.attrib.get(f"{ANDROID_NS}name", "")
                if name:
                    declared_locales.add(name)
        if "en" not in declared_locales:
            errors.append(f"{LOCALES_CONFIG}: missing default locale 'en'")

    found_locales: set[str] = {"en"}
    for values_dir in sorted(ANDROID_RES.glob("values-*")):
        xml_path = values_dir / "strings.xml"
        if not xml_path.is_file():
            continue
        bcp47 = qualifier_to_bcp47(values_dir.name)
        found_locales.add(bcp47)
        if bcp47 not in declared_locales:
            errors.append(
                f"{xml_path.relative_to(ROOT)}: locale '{bcp47}' is missing from "
                f"{LOCALES_CONFIG.relative_to(ROOT)}"
            )
        try:
            loc_strings, loc_plurals = parse_android_strings(xml_path)
        except ET.ParseError as exc:
            errors.append(f"{xml_path.relative_to(ROOT)}: XML parse error: {exc}")
            continue

        rel = xml_path.relative_to(ROOT)
        for key, (val, _) in loc_strings.items():
            if key in non_translatable:
                errors.append(f"{rel}: '{key}' is marked translatable=\"false\" in base strings.xml")
            elif key not in base_strings:
                errors.append(f"{rel}: unknown string key '{key}'")
            else:
                got_fmt, fmt_errs = parse_java_placeholders(val)
                for e in fmt_errs:
                    errors.append(f"{rel}: string '{key}': {e}")
                want_fmt = base_string_fmts[key]
                if not fmt_errs and got_fmt != want_fmt:
                    errors.append(
                        f"{rel}: string '{key}' format placeholders {got_fmt} != base {want_fmt}"
                    )

        for key, items in loc_plurals.items():
            if key not in base_plurals:
                errors.append(f"{rel}: unknown plurals key '{key}'")
                continue
            if "other" not in items:
                errors.append(f"{rel}: plurals '{key}' must include quantity=\"other\"")
            want_fmt = base_plural_fmts.get(key, {})
            for qty, val in items.items():
                got_fmt, fmt_errs = parse_java_placeholders(val)
                for e in fmt_errs:
                    errors.append(f"{rel}: plurals '{key}'[{qty}]: {e}")
                if not fmt_errs and got_fmt != want_fmt:
                    errors.append(
                        f"{rel}: plurals '{key}'[{qty}] format placeholders {got_fmt} != base {want_fmt}"
                    )

        covered_s = sum(1 for k in translatable_strings if k in loc_strings)
        covered_p = sum(1 for k in base_plurals if k in loc_plurals)
        total = len(translatable_strings) + len(base_plurals)
        covered = covered_s + covered_p
        pct = 100.0 * covered / total if total else 100.0
        print(
            f"[android] {bcp47:8s} ({values_dir.name}): "
            f"{covered_s}/{len(translatable_strings)} strings, "
            f"{covered_p}/{len(base_plurals)} plurals ({pct:.1f}%)"
        )

    for loc in sorted(declared_locales - found_locales):
        errors.append(
            f"{LOCALES_CONFIG.relative_to(ROOT)}: declares locale '{loc}' without a matching values-*/strings.xml"
        )


def check_go(errors: list[str]) -> None:
    base_path = GO_I18N_DIR / "en.json"
    if not base_path.is_file():
        errors.append(f"Missing base file: {base_path}")
        return
    base = json.loads(base_path.read_text(encoding="utf-8"))
    base_rel = base_path.relative_to(ROOT)
    base_fmts: dict[str, list[str]] = {}
    for key, val in base.items():
        if not isinstance(val, str):
            errors.append(f"{base_rel}: value for '{key}' must be a string")
            continue
        fmt, fmt_errs = parse_go_placeholders(val)
        for e in fmt_errs:
            errors.append(f"{base_rel}: key '{key}': {e}")
        if key in GO_LITERAL_REPLACE_KEYS and (val.count("%s") != 1 or fmt != ["s"]):
            errors.append(f"{base_rel}: key '{key}' must contain exactly one %s placeholder")
        base_fmts[key] = fmt

    for path in sorted(GO_I18N_DIR.glob("*.json")):
        if path.name == "en.json":
            continue
        rel = path.relative_to(ROOT)
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            errors.append(f"{rel}: JSON parse error: {exc}")
            continue
        if not isinstance(data, dict):
            errors.append(f"{rel}: top-level JSON value must be an object")
            continue
        for key, val in data.items():
            if not isinstance(val, str):
                errors.append(f"{rel}: value for '{key}' must be a string")
                continue
            if key not in base:
                errors.append(f"{rel}: unknown key '{key}' not in en.json")
                continue
            got_fmt, fmt_errs = parse_go_placeholders(val)
            for e in fmt_errs:
                errors.append(f"{rel}: key '{key}': {e}")
            if key in GO_LITERAL_REPLACE_KEYS and (val.count("%s") != 1 or got_fmt != ["s"]):
                errors.append(f"{rel}: key '{key}' must contain exactly one %s placeholder")
            elif not fmt_errs and got_fmt != base_fmts[key]:
                errors.append(f"{rel}: key '{key}' placeholders {got_fmt} != base {base_fmts[key]}")

        covered = sum(1 for k in base if isinstance(data.get(k), str) and data[k] != "")
        pct = 100.0 * covered / len(base) if base else 100.0
        print(f"[tsfunnel] {path.stem:7s}: {covered}/{len(base)} keys ({pct:.1f}%)")


def main() -> int:
    errors: list[str] = []
    check_android(errors)
    check_go(errors)
    if errors:
        print("\nTranslation check failed:", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print("Translation checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
