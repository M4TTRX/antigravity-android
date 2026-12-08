#!/usr/bin/env python3
"""
addons/build_hooks.py - Build-time integration hooks for fork add-ons.

Keeps core upstream files (AndroidManifest.xml, web/index.html, web/src.manifest,
AGENTS.md) completely untouched by merging add-on fragments into staged build outputs.
"""
import glob
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from typing import List, Tuple

ANDROID_NS = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ANDROID_NS)


def _extract_inner_xml(xml_text: str, tag: str) -> str:
    """Return raw inner XML inside <tag>...</tag> preserving comments & formatting."""
    m = re.search(rf"<{tag}\b[^>]*>(.*?)</{tag}>", xml_text, flags=re.DOTALL)
    return m.group(1) if m else ""


def merge_manifest_fragments(project_root: str, manifest_path: str) -> int:
    """Merge all addons/*/manifest.fragment.xml files into the generated manifest."""
    addons_dir = os.path.join(project_root, "addons")
    fragments = sorted(glob.glob(os.path.join(addons_dir, "*", "manifest.fragment.xml")))
    if not fragments:
        return 0

    with open(manifest_path, "r", encoding="utf-8") as f:
        content = f.read()

    # Track already-declared permission names to keep merging idempotent.
    existing_perms = set(
        re.findall(r'<uses-permission\s+[^>]*android:name="([^"]+)"', content)
    )

    perm_lines: List[str] = []
    app_blocks: List[str] = []

    for frag_path in fragments:
        with open(frag_path, "r", encoding="utf-8") as f:
            frag_text = f.read()

        # Validate well-formed XML first so errors fail loudly.
        root = ET.fromstring(frag_text)

        perms_el = root.find("permissions")
        if perms_el is not None:
            for perm in perms_el.findall("uses-permission"):
                name = perm.attrib.get(f"{{{ANDROID_NS}}}name", "")
                if name and name not in existing_perms:
                    existing_perms.add(name)
                    perm_lines.append(f'    <uses-permission android:name="{name}" />')

        app_inner = _extract_inner_xml(frag_text, "application").strip("\r\n")
        if app_inner.strip():
            # Avoid duplicating if already merged.
            marker = f"<!-- addon-manifest:{os.path.relpath(frag_path, project_root)} -->"
            if marker not in content:
                app_blocks.append(f"        {marker}\n{app_inner}")

    if perm_lines:
        perm_insert = "\n".join(perm_lines) + "\n"
        # Insert right after the last existing <uses-permission ... /> line.
        matches = list(re.finditer(r'^[ \t]*<uses-permission\b[^>]*/>\s*$', content, flags=re.MULTILINE))
        if matches:
            idx = matches[-1].end()
            content = content[:idx] + "\n" + perm_insert + content[idx:].lstrip("\n")
        else:
            content = content.replace("<application", perm_insert + "\n    <application", 1)

    if app_blocks:
        app_insert = "\n" + "\n\n".join(app_blocks) + "\n"
        close_idx = content.rfind("</application>")
        if close_idx < 0:
            raise RuntimeError(f"Could not locate </application> in {manifest_path}")
        content = content[:close_idx] + app_insert + content[close_idx:]

    # Final XML sanity validation on the merged manifest.
    ET.fromstring(content)

    with open(manifest_path, "w", encoding="utf-8") as f:
        f.write(content)

    print(
        f"[addons] Merged {len(fragments)} manifest fragment(s) "
        f"(+{len(perm_lines)} permissions, +{len(app_blocks)} application blocks)"
    )
    return len(fragments)


def _is_already_iife(code: str) -> bool:
    """Mirror web/build.sh double-IIFE check in pure Python."""
    stripped = re.sub(r"/\*.*?\*/", "", code, flags=re.DOTALL)
    lines = []
    for raw in stripped.splitlines():
        s = raw.strip()
        if not s or s.startswith("//"):
            continue
        lines.append(s)
    if not lines:
        return False
    first, last = lines[0], lines[-1]
    opens = first.startswith("(function") or first.startswith("!function") or first.startswith("(()")
    closes = last.endswith(")();") or last.endswith(")()") or last.endswith("})();") or last.endswith("})()")
    return opens and closes


def _parse_web_manifest(manifest_path: str) -> List[Tuple[str, bool, List[str]]]:
    """Parse an addon web manifest into [(out_name, is_iife, [src_rel_paths])]."""
    bundles: List[Tuple[str, bool, List[str]]] = []
    current_out = None
    current_iife = False
    current_srcs: List[str] = []

    with open(manifest_path, "r", encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line or line.startswith("#") or line.startswith(";"):
                continue
            if line.startswith("bundle "):
                if current_out is not None:
                    bundles.append((current_out, current_iife, current_srcs))
                parts = line.split()
                if len(parts) == 3 and parts[1] == "iife":
                    current_iife = True
                    current_out = parts[2]
                elif len(parts) == 2:
                    current_iife = False
                    current_out = parts[1]
                else:
                    raise ValueError(f"Invalid bundle directive in {manifest_path}: {line}")
                current_srcs = []
            else:
                if current_out is None:
                    raise ValueError(f"Source entry before bundle in {manifest_path}: {line}")
                current_srcs.append(line)

    if current_out is not None:
        bundles.append((current_out, current_iife, current_srcs))
    return bundles


def build_web_addons(project_root: str, out_dir: str) -> List[str]:
    """Build all addons/web/*.manifest bundles into out_dir and return relative bundle paths."""
    web_addons_dir = os.path.join(project_root, "addons", "web")
    manifests = sorted(glob.glob(os.path.join(web_addons_dir, "*.manifest")))
    if not manifests:
        return []

    os.makedirs(out_dir, exist_ok=True)
    emitted: List[str] = []
    node_bin = shutil.which("node")

    for manifest_path in manifests:
        for out_rel, is_iife, srcs in _parse_web_manifest(manifest_path):
            parts: List[str] = []
            for src_rel in srcs:
                src_path = os.path.join(web_addons_dir, src_rel)
                if not os.path.isfile(src_path):
                    raise FileNotFoundError(f"Missing web addon source: {src_path}")
                with open(src_path, "r", encoding="utf-8") as sf:
                    parts.append(sf.read())
            body = "\n".join(parts) + "\n"
            if is_iife and not _is_already_iife(body):
                body = "(function(){\n" + body + "\n})();\n"

            dest_path = os.path.join(out_dir, out_rel)
            os.makedirs(os.path.dirname(dest_path), exist_ok=True)
            with open(dest_path, "w", encoding="utf-8") as df:
                df.write(body)

            if node_bin:
                subprocess.check_call([node_bin, "--check", dest_path])

            emitted.append(out_rel)

    print(f"[addons] Built {len(emitted)} web addon bundle(s) -> {out_dir}")
    return emitted


def inject_web_addon_scripts(index_html_path: str, addon_bundles: List[str]) -> None:
    """Inject <script src="./generated/addons/..."> tags into staged web/index.html."""
    if not addon_bundles or not os.path.isfile(index_html_path):
        return

    with open(index_html_path, "r", encoding="utf-8") as f:
        html = f.read()

    tags = []
    for rel in addon_bundles:
        script_src = f"./generated/addons/{rel.replace(os.sep, '/')}"
        tag = f'    <script src="{script_src}"></script>'
        if script_src not in html:
            tags.append(tag)

    if not tags:
        return

    block = "\n".join(tags) + "\n"
    anchor = '    <script src="./generated/bridge.core.js"></script>'
    if anchor in html:
        html = html.replace(anchor, block + anchor, 1)
    elif "</body>" in html:
        html = html.replace("</body>", block + "  </body>", 1)
    else:
        html += "\n" + block

    with open(index_html_path, "w", encoding="utf-8") as f:
        f.write(html)


def _merge_agents_addons(project_root: str, assets_dir: str) -> int:
    """Append addons/*/AGENTS.addon.md to staged runtime & env AGENTS.md and refresh manifests."""
    addons_dir = os.path.join(project_root, "addons")
    snippets = sorted(glob.glob(os.path.join(addons_dir, "*", "AGENTS.addon.md")))
    if not snippets:
        return 0

    parts = []
    for sp in snippets:
        with open(sp, "r", encoding="utf-8") as f:
            text = f.read().strip()
        if text:
            parts.append(text)
    if not parts:
        return 0

    combined_addon = "\n\n" + "\n\n".join(parts) + "\n"

    # 1. Runtime seed/AGENTS.md + runtime/manifest.json
    runtime_dir = os.path.join(assets_dir, "runtime")
    runtime_agents = os.path.join(runtime_dir, "seed", "AGENTS.md")
    if os.path.isfile(runtime_agents):
        with open(runtime_agents, "r", encoding="utf-8") as f:
            base_text = f.read()
        if parts[0] not in base_text:
            with open(runtime_agents, "w", encoding="utf-8") as f:
                f.write(base_text.rstrip() + combined_addon)
            manifest_mod_dir = os.path.join(project_root, "modules", "core", "manifest")
            if manifest_mod_dir not in sys.path:
                sys.path.insert(0, manifest_mod_dir)
            import manifest_builder  # type: ignore

            manifest_builder.build_manifest(
                runtime_dir, os.path.join(runtime_dir, "manifest.json")
            )

    # 2. Env overlay/etc/antigravity/AGENTS.md + env/manifest.json
    env_dir = os.path.join(assets_dir, "env")
    env_agents = os.path.join(env_dir, "overlay", "etc", "antigravity", "AGENTS.md")
    if os.path.isfile(env_agents):
        with open(env_agents, "r", encoding="utf-8") as f:
            base_text = f.read()
        if parts[0] not in base_text:
            with open(env_agents, "w", encoding="utf-8") as f:
                f.write(base_text.rstrip() + combined_addon)
            make_manifest = os.path.join(project_root, "env", "scripts", "make_manifest.py")
            if os.path.isfile(make_manifest):
                subprocess.check_call([sys.executable, make_manifest, env_dir])

    print(f"[addons] Appended {len(parts)} AGENTS.addon.md snippet(s) into staged assets")
    return len(parts)


def stage_addons(project_root: str, assets_dir: str) -> None:
    """Stage all web add-on bundles, index.html script tags, and AGENTS.md add-ons."""
    web_dst = os.path.join(assets_dir, "web")
    if os.path.isdir(web_dst):
        addons_web_out = os.path.join(web_dst, "generated", "addons")
        bundles = build_web_addons(project_root, addons_web_out)
        inject_web_addon_scripts(os.path.join(web_dst, "index.html"), bundles)

    _merge_agents_addons(project_root, assets_dir)


if __name__ == "__main__":
    # CLI helper for tests / scripts:
    #   python3 addons/build_hooks.py build-web <out_dir>
    if len(sys.argv) >= 3 and sys.argv[1] == "build-web":
        proj_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        build_web_addons(proj_root, sys.argv[2])
    else:
        print("Usage: build_hooks.py build-web <out_dir>", file=sys.stderr)
        sys.exit(2)
