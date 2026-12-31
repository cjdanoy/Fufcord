#!/usr/bin/env python3
"""Builds news.json for Fufcord's News tab: headlines from gaming, tech and game-dev feeds,
plus what's new and selling on Steam. Runs on GitHub every couple of hours. Only headlines, a
short teaser and a link are kept; the stories stay on the sites that wrote them."""
import html, json, re, sys, time, urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime

FEEDS = {
    "gaming": [
        ("IGN", "https://feeds.feedburner.com/ign/all"),
        ("PC Gamer", "https://www.pcgamer.com/rss/"),
        ("Eurogamer", "https://www.eurogamer.net/feed"),
        ("Rock Paper Shotgun", "https://www.rockpapershotgun.com/feed"),
        ("GameSpot", "https://www.gamespot.com/feeds/mashup/"),
        ("Polygon", "https://www.polygon.com/rss/index.xml"),
    ],
    "tech": [
        ("The Verge", "https://www.theverge.com/rss/index.xml"),
        ("Ars Technica", "https://feeds.arstechnica.com/arstechnica/index"),
        ("TechCrunch", "https://techcrunch.com/feed/"),
        ("Hacker News", "https://hnrss.org/frontpage"),
    ],
    "dev": [
        ("Game Developer", "https://www.gamedeveloper.com/rss.xml"),
        ("GamesIndustry.biz", "https://www.gamesindustry.biz/feed"),
        ("Godot Engine", "https://godotengine.org/rss.xml"),
        ("Unity Blog", "https://unity.com/blog/rss"),
    ],
}
UA = {"User-Agent": "Mozilla/5.0 (compatible; FufcordNews/1.0; +https://github.com/cjdanoy/Fufcord)", "Accept": "*/*"}
PER_SOURCE, PER_SECTION = 8, 36


def get(url, timeout=20):
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=timeout) as r:
        return r.read()


def local(tag):
    return tag.rsplit("}", 1)[-1].lower()


def text_of(node, names):
    for child in node:
        if local(child.tag) in names:
            if local(child.tag) == "link" and child.get("href"):
                if child.get("rel") in (None, "alternate"):
                    return child.get("href")
                continue
            if child.text and child.text.strip():
                return child.text.strip()
    return ""


def clean(s, limit):
    s = re.sub(r"(?is)<(script|style).*?</\1>", " ", s or "")
    s = re.sub(r"<[^>]+>", " ", s)
    s = html.unescape(html.unescape(s))
    s = re.sub(r"\s+", " ", s).strip()
    if len(s) > limit:
        s = s[: limit - 1].rsplit(" ", 1)[0] + "…"
    return s


def when(s):
    if not s:
        return 0
    try:
        return int(parsedate_to_datetime(s).timestamp() * 1000)
    except Exception:
        pass
    try:
        d = datetime.fromisoformat(s.replace("Z", "+00:00"))
        if d.tzinfo is None:
            d = d.replace(tzinfo=timezone.utc)
        return int(d.timestamp() * 1000)
    except Exception:
        return 0


def read_feed(name, url):
    root = ET.fromstring(get(url))
    out = []
    for node in root.iter():
        if local(node.tag) not in ("item", "entry"):
            continue
        title = clean(text_of(node, ("title",)), 160)
        link = text_of(node, ("link",)) or text_of(node, ("guid", "id"))
        if not title or not link.startswith("http"):
            continue
        blurb = clean(text_of(node, ("description", "summary", "content", "encoded")), 170)
        if blurb.lower().startswith(title.lower()[:40]):
            blurb = ""
        out.append({"t": title, "u": link, "s": name, "d": when(text_of(node, ("pubdate", "published", "updated", "date"))), "b": blurb})
    return out


def steam():
    data = json.loads(get("https://store.steampowered.com/api/featuredcategories?cc=us&l=en"))
    def rows(key):
        seen, out = set(), []
        for it in (data.get(key) or {}).get("items", []):
            if it.get("id") in seen or not it.get("name"):
                continue
            seen.add(it.get("id"))
            cents = it.get("final_price")
            price = "Free" if cents == 0 else ("$%.2f" % (cents / 100) if isinstance(cents, int) else "")
            off = it.get("discount_percent") or 0
            out.append({"t": it["name"], "u": "https://store.steampowered.com/app/%s" % it["id"], "p": price, "off": off, "img": it.get("header_image") or ""})
        return out[:14]
    return {"new": rows("new_releases"), "top": rows("top_sellers"), "soon": rows("coming_soon")}


def main():
    now = int(time.time() * 1000)
    sections, failed = {}, []
    for sec, feeds in FEEDS.items():
        items = []
        for name, url in feeds:
            try:
                got = read_feed(name, url)
                got.sort(key=lambda x: -x["d"])
                items += got[:PER_SOURCE]
                print("ok   %-20s %d" % (name, len(got)))
            except Exception as e:
                failed.append(name)
                print("FAIL %-20s %s" % (name, str(e)[:120]))
        fresh = [i for i in items if not i["d"] or now - i["d"] < 6 * 86400 * 1000]
        fresh.sort(key=lambda x: -(x["d"] or 0))
        sections[sec] = fresh[:PER_SECTION]
    try:
        releases = steam()
        print("ok   Steam               ", {k: len(v) for k, v in releases.items()})
    except Exception as e:
        releases = {"new": [], "top": [], "soon": []}
        failed.append("Steam")
        print("FAIL Steam", str(e)[:120])
    total = sum(len(v) for v in sections.values())
    json.dump({"updated": now, "sections": sections, "releases": releases, "failed": failed}, open("news.json", "w"), ensure_ascii=False, separators=(",", ":"))
    print("total headlines:", total)
    sys.exit(0 if total >= 10 else 1)      # don't publish an empty paper


if __name__ == "__main__":
    main()
