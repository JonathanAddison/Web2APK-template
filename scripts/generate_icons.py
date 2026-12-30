#!/usr/bin/env python3
"""Fetch the website's declared icon and generate Android launcher resources."""
from __future__ import annotations

import ipaddress
import json
import os
import re
import socket
import sys
from html.parser import HTMLParser
from urllib.parse import urljoin, urlsplit, urlunsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from PIL import Image, ImageOps

MAX_BYTES = 2 * 1024 * 1024
USER_AGENT = "Web2APK-IconFetcher/1.0"


def validate_public_url(value: str) -> str:
    parsed = urlsplit(value)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError("Icon URL must be HTTP or HTTPS")
    if parsed.username or parsed.password:
        raise ValueError("Credentials are not allowed in icon URLs")
    if parsed.port not in (None, 80, 443, 8080, 8443):
        raise ValueError("Unusual icon URL port rejected")
    host = parsed.hostname.rstrip(".")
    try:
        addresses = {item[4][0] for item in socket.getaddrinfo(host, parsed.port or (443 if parsed.scheme == "https" else 80))}
    except OSError as exc:
        raise ValueError(f"Cannot resolve icon host {host}: {exc}") from exc
    if not addresses or any(not ipaddress.ip_address(address).is_global for address in addresses):
        raise ValueError(f"Non-public icon host rejected: {host}")
    return value


class SafeRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        validate_public_url(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


OPENER = build_opener(SafeRedirect())


def fetch(url: str, accept: str = "*/*") -> tuple[bytes, str, str]:
    validate_public_url(url)
    request = Request(url, headers={"User-Agent": USER_AGENT, "Accept": accept})
    with OPENER.open(request, timeout=12) as response:
        final_url = validate_public_url(response.geturl())
        content_type = response.headers.get_content_type().lower()
        length = response.headers.get("Content-Length")
        if length and int(length) > MAX_BYTES:
            raise ValueError("Icon response exceeds 2 MiB")
        data = response.read(MAX_BYTES + 1)
        if len(data) > MAX_BYTES:
            raise ValueError("Icon response exceeds 2 MiB")
        return data, content_type, final_url


class IconLinks(HTMLParser):
    def __init__(self):
        super().__init__()
        self.icons: list[tuple[int, str]] = []
        self.manifests: list[str] = []

    def handle_starttag(self, tag, attrs):
        if tag.lower() != "link":
            return
        values = {key.lower(): (value or "") for key, value in attrs}
        rel = set(values.get("rel", "").lower().split())
        href = values.get("href", "").strip()
        if not href:
            return
        if "manifest" in rel:
            self.manifests.append(href)
        if rel.intersection({"icon", "shortcut", "apple-touch-icon", "apple-touch-icon-precomposed"}):
            sizes = values.get("sizes", "").lower()
            match = re.search(r"(\d+)x(\d+)", sizes)
            score = int(match.group(1)) * int(match.group(2)) if match else 0
            self.icons.append((score, href))


def image_candidates(page_url: str, html: bytes) -> list[str]:
    parser = IconLinks()
    parser.feed(html.decode("utf-8", errors="replace"))
    candidates: list[tuple[int, str]] = list(parser.icons)

    for manifest_path in parser.manifests[:3]:
        try:
            manifest_url = urljoin(page_url, manifest_path)
            raw, content_type, final_url = fetch(manifest_url, "application/manifest+json, application/json")
            manifest = json.loads(raw.decode("utf-8"))
            for icon in manifest.get("icons", [])[:20]:
                src = icon.get("src")
                if not src:
                    continue
                sizes = str(icon.get("sizes", ""))
                match = re.search(r"(\d+)x(\d+)", sizes)
                score = int(match.group(1)) * int(match.group(2)) if match else 0
                candidates.append((score, urljoin(final_url, src)))
        except Exception as exc:
            print(f"Manifest icon lookup skipped: {exc}", file=sys.stderr)

    candidates.sort(key=lambda item: item[0], reverse=True)
    urls = []
    for _, href in candidates:
        resolved = urljoin(page_url, href)
        if resolved not in urls:
            urls.append(resolved)
    fallback = urljoin(page_url, "/favicon.ico")
    if fallback not in urls:
        urls.append(fallback)
    return urls


def load_icon(page_url: str) -> Image.Image:
    html, _, final_page_url = fetch(page_url, "text/html,application/xhtml+xml")
    errors = []
    for candidate in image_candidates(final_page_url, html):
        try:
            data, content_type, _ = fetch(candidate, "image/*")
            if not content_type.startswith("image/"):
                raise ValueError(f"Not an image content type: {content_type}")
            from io import BytesIO
            image = Image.open(BytesIO(data))
            image.load()
            if image.width < 16 or image.height < 16 or image.width > 4096 or image.height > 4096:
                raise ValueError(f"Unexpected image dimensions: {image.size}")
            if image.format not in ("PNG", "ICO", "JPEG", "WEBP", "GIF"):
                raise ValueError(f"Unsupported image format: {image.format}")
            return image.convert("RGBA")
        except Exception as exc:
            errors.append(f"{candidate}: {exc}")
    raise RuntimeError("No usable website icon found. " + " | ".join(errors[-4:]))


def save_launcher_resources(source: Image.Image, res_dir: str) -> None:
    density_sizes = {
        "mdpi": 48,
        "hdpi": 72,
        "xhdpi": 96,
        "xxhdpi": 144,
        "xxxhdpi": 192,
    }
    # Keep launcher art inside the adaptive-icon safe zone.
    foreground = Image.new("RGBA", (432, 432), (0, 0, 0, 0))
    mark = ImageOps.contain(source, (280, 280), Image.Resampling.LANCZOS)
    foreground.alpha_composite(mark, ((432 - mark.width) // 2, (432 - mark.height) // 2))

    for density, size in density_sizes.items():
        folder = os.path.join(res_dir, f"mipmap-{density}")
        os.makedirs(folder, exist_ok=True)
        legacy = ImageOps.fit(source, (size, size), method=Image.Resampling.LANCZOS, centering=(0.5, 0.5))
        legacy.save(os.path.join(folder, "ic_launcher.png"), format="PNG", optimize=True)
        legacy.save(os.path.join(folder, "ic_launcher_round.png"), format="PNG", optimize=True)
        foreground.resize((size * 9 // 4, size * 9 // 4), Image.Resampling.LANCZOS).save(
            os.path.join(folder, "ic_launcher_foreground.png"), format="PNG", optimize=True
        )

    anydpi = os.path.join(res_dir, "mipmap-anydpi-v26")
    values = os.path.join(res_dir, "values")
    os.makedirs(anydpi, exist_ok=True)
    os.makedirs(values, exist_ok=True)
    adaptive = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
"""
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        with open(os.path.join(anydpi, name), "w", encoding="utf-8") as output:
            output.write(adaptive)
    with open(os.path.join(values, "ic_launcher_background.xml"), "w", encoding="utf-8") as output:
        output.write("""<?xml version="1.0" encoding="utf-8"?>
<resources><color name="ic_launcher_background">#141414</color></resources>
""")


def main() -> None:
    page_url = os.environ["SITE_URL"].strip()
    image = load_icon(page_url)
    save_launcher_resources(image, "app/src/main/res")
    print(f"Generated launcher icons from the website icon ({image.width}x{image.height}).")


if __name__ == "__main__":
    main()
