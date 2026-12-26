"""The track model shared by the provider, the player and the UI."""
from __future__ import annotations

from collections.abc import Iterable
import re
from dataclasses import dataclass, field

_SIZE = re.compile(r"=w\d+-h\d+")
# «(Official Video)», «[MV]», «(Lyric Video)»: the clip of a song is the same song, a «(Live)» or «(Remix)» is not.
_VIDEO_TAG = re.compile(
    r"\s*[(\[]\s*(?:official\s*)?(?:music\s*|lyric\s*|audio\s*)?(?:video|mv|m/v|visualizer|audio)\s*[)\]]", re.I)
_SPACES = re.compile(r"\s+")
# ytmusicapi can parse YouTube's translated stats line ("Отметок «Нравится»: 77 тыс.", "Likes: 12K") in a
# watch-playlist subtitle as a second artist without a channel id. Such rows are counts, not artists.
_STATS_ROW = re.compile(
    r"(?i)(?:\b(?:likes?|views?|отметок|нравится|просмотр\w*|j['’]aime|me gusta|mi piace|いいね|再生回数|좋아요|조회수)\b"
    r".*\d|\d[\d\s\u00a0.,]*\s*(?:тыс|млн|млрд|k|m|b)\b)"
)


def _is_stats_row(name: str) -> bool:
    return bool(_STATS_ROW.search(name))


def clean_artists(artists, artist_ids=None) -> tuple[list[str], list[str]]:
    """Drop YouTube count rows («Likes: 12K», «Отметок "Нравится": 77 тыс.») that ytmusicapi may put into artists.
    A real artist may lack a channel id, so a nameless-id row is kept unless it looks like a stats line."""
    names = [str(a) for a in (artists or []) if a]
    ids = [str(a or "") for a in (artist_ids or [])]
    out_names: list[str] = []
    out_ids: list[str] = []
    has_ids = bool(ids)
    for i, name in enumerate(names):
        aid = ids[i] if i < len(ids) else ""
        if not aid and _is_stats_row(name):
            continue
        out_names.append(name)
        if has_ids:
            out_ids.append(aid)
    return out_names, out_ids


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
    counterpart_id: str | None = field(default=None, repr=False, compare=False)

    @property
    def artist_line(self) -> str:
        return ", ".join(self.artists) if self.artists else ""

    @property
    def url(self) -> str:
        return f"https://music.youtube.com/watch?v={self.video_id}"

    @property
    def same_song_key(self) -> tuple[str, str]:
        """Title + first artist, normalised: the audio and the video upload of one song get different video ids but the
        same key (the radio returns both, so the queue showed every song twice)."""
        title = _SPACES.sub(" ", _VIDEO_TAG.sub("", self.title or "")).strip().casefold()
        artist = _SPACES.sub(" ", self.artists[0] if self.artists else "").strip().casefold()
        return title, artist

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
        artists, artist_ids = clean_artists(d.get("artists"), d.get("artistIds"))
        return cls(
            video_id=str(d["videoId"]),
            title=str(d.get("title") or ""),
            artists=artists,
            album=d.get("album"),
            album_id=d.get("albumId"),
            duration=float(d["duration"]) if d.get("duration") else None,
            thumbnail=d.get("thumb"),
            like_status=d.get("like"),
            artist_ids=artist_ids,
        )

    @classmethod
    def from_ytm(cls, item: dict) -> "Track | None":
        """Build from any ytmusicapi song-like item (search, playlist, album, watch playlist, home)."""
        vid = item.get("videoId")
        if not vid:
            return None
        named = [a for a in (item.get("artists") or []) if isinstance(a, dict) and a.get("name")]
        artists, artist_ids = clean_artists([a["name"] for a in named], [a.get("id") or "" for a in named])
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
        cp = item.get("counterpart")
        counterpart_id = str(cp.get("videoId") or "") or None if isinstance(cp, dict) else None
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
            counterpart_id=counterpart_id,
        )


def dedupe_tracks(
    tracks: Iterable[Track],
    *,
    existing: Iterable[Track] = (),
    exclude_ids: Iterable[str] = (),
) -> list[Track]:
    """Drop duplicate tracks across radio/mix batches by ``video_id``, ``counterpart_id``, and ``same_song_key``."""
    have: set[str] = {str(x) for x in exclude_ids if x}
    songs: set[tuple[str, str]] = set()
    for t in existing:
        have.add(t.video_id)
        if t.counterpart_id:
            have.add(t.counterpart_id)
        if t.title:
            songs.add(t.same_song_key)
    out: list[Track] = []
    for t in tracks:
        cp = t.counterpart_id
        key = t.same_song_key
        if t.video_id in have or (cp and cp in have) or (t.title and key in songs):
            continue
        have.add(t.video_id)
        if cp:
            have.add(cp)
        if t.title:
            songs.add(key)
        out.append(t)
    return out
