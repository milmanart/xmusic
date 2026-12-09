"""The track model shared by the provider, the player and the UI."""
from __future__ import annotations

import re
from dataclasses import dataclass, field

_SIZE = re.compile(r"=w\d+-h\d+")


def big_thumb(url: str | None, size: int = 544) -> str | None:
    if not url:
        return None
    if _SIZE.search(url):
        return _SIZE.sub(f"=w{size}-h{size}", url)
    return url


def parse_duration(text: str | None) -> float | None:
    if not text:
        return None
    try:
        parts = [int(p) for p in str(text).split(":")]
    except ValueError:
        return None
    seconds = 0
    for p in parts:
        seconds = seconds * 60 + p
    return float(seconds)


@dataclass
class Track:
    video_id: str
    title: str
    artists: list[str] = field(default_factory=list)
    album: str | None = None
    album_id: str | None = None
    duration: float | None = None
    thumbnail: str | None = None
    like_status: str | None = None
    artist_ids: list[str] = field(default_factory=list)  # YouTube channel ids, aligned with ``artists`` ("" = unknown)

    @property
    def artist_line(self) -> str:
        return ", ".join(self.artists) if self.artists else ""

    @property
    def url(self) -> str:
        return f"https://music.youtube.com/watch?v={self.video_id}"

    def to_dict(self) -> dict:
        return {
            "videoId": self.video_id,
            "title": self.title,
            "artists": self.artists,
            "artistIds": self.artist_ids,
            "artist": self.artist_line,
            "album": self.album,
            "albumId": self.album_id,
            "duration": self.duration,
            "thumb": self.thumbnail,
            "art": big_thumb(self.thumbnail),
            "like": self.like_status,
        }

    @classmethod
    def from_dict(cls, d: dict) -> "Track":
        return cls(
            video_id=str(d["videoId"]),
            title=str(d.get("title") or ""),
            artists=[str(a) for a in (d.get("artists") or [])],
            album=d.get("album"),
            album_id=d.get("albumId"),
            duration=float(d["duration"]) if d.get("duration") else None,
            thumbnail=d.get("thumb"),
            like_status=d.get("like"),
            artist_ids=[str(a or "") for a in (d.get("artistIds") or [])],
        )

    @classmethod
    def from_ytm(cls, item: dict) -> "Track | None":
        """Build from any ytmusicapi song-like item (search, playlist, album, watch playlist, home)."""
        vid = item.get("videoId")
        if not vid:
            return None
        named = [a for a in (item.get("artists") or []) if isinstance(a, dict) and a.get("name")]
        artists = [a["name"] for a in named]
        artist_ids = [str(a.get("id") or "") for a in named]
        album = item.get("album")
        album_name = album.get("name") if isinstance(album, dict) else (album if isinstance(album, str) else None)
        album_id = album.get("id") if isinstance(album, dict) else None
        duration = item.get("duration_seconds")
        if not duration:
            duration = parse_duration(item.get("duration") or item.get("length"))
        thumbs = item.get("thumbnails") or item.get("thumbnail") or []
        if isinstance(thumbs, dict):
            thumbs = thumbs.get("thumbnails") or []
        thumb = thumbs[-1].get("url") if thumbs else None
        return cls(
            video_id=vid,
            title=item.get("title") or "",
            artists=artists,
            album=album_name,
            album_id=album_id,
            duration=float(duration) if duration else None,
            thumbnail=thumb,
            like_status=item.get("likeStatus"),
            artist_ids=artist_ids,
        )
