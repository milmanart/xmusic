"""Home's "Recommended genres" shelf: navigation buttons must survive parsing and become topic chips."""
from xmusic.providers.ytmusic import _home_sections, _mood_groups, _nav_topics


def _nav(label, params, browse_id="FEmusic_moods_and_genres_category"):
    return {"musicNavigationButtonRenderer": {
        "buttonText": {"runs": [{"text": label}]},
        "clickCommand": {"browseEndpoint": {"browseId": browse_id, "params": params}},
    }}


def _carousel(title, entries):
    return {"musicCarouselShelfRenderer": {
        "header": {"musicCarouselShelfBasicHeaderRenderer": {"title": {"runs": [{"text": title}]}}},
        "contents": entries,
    }}


def test_home_sections_keep_recommended_genres_topics():
    rows = [
        _carousel("Рекомендуемые жанры", [
            _nav("Поп", "pop-params"),
            _nav("Рок", "rock-params"),
            _nav("Поп", "pop-params"),
            _nav("Не жанр", "x", browse_id="FEmusic_other"),
            {"musicNavigationButtonRenderer": {}},
        ]),
    ]
    sections = _home_sections(rows)
    assert sections == [{
        "title": "Рекомендуемые жанры",
        "items": [],
        "compact": False,
        "topics": [{"title": "Поп", "params": "pop-params"}, {"title": "Рок", "params": "rock-params"}],
    }]
    # The Explore moods view groups the same buttons, and empty/topic-only shelves stay harmless there too.
    assert _mood_groups(rows) == [{
        "title": "Рекомендуемые жанры",
        "topics": [{"title": "Поп", "params": "pop-params"}, {"title": "Рок", "params": "rock-params"}],
    }]
    assert _nav_topics([]) == []


def test_topic_only_shelf_does_not_break_regular_home_shelves():
    # A continuation/placeholder row without cards or topics is still ignored.
    assert _home_sections([{"continuationItemRenderer": {}}]) == []
