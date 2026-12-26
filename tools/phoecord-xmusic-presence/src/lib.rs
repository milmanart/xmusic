//! xMusic Only Presence — a PhoeCord plugin for Discord Phoenix.
//!
//! Filters outgoing Gateway presence frames (`op: 3` PRESENCE_UPDATE) and the
//! presence block of `op: 2` IDENTIFY so Discord (and everyone else) sees only
//! xMusic Listening activities and, optionally, Custom Status. Games, Spotify
//! and every other activity are removed before the frame reaches Discord.
//!
//! The plugin is stateless per frame and reads its settings on each event.
//! It never drops a frame: when an activity is removed it returns `Changed`
//! with a freshly compacted WIT `tree` arena; otherwise it returns `Pass`.

use phoecord::{Event, EventKind, Manifest, Node, Outcome, Plugin, Tree, host};

/// Bundled xMusic Discord application id (`xmusic/discord_app.json`).
pub const BUNDLED_XMUSIC_APP_ID: u64 = 1_576_693_200_893_120_772;

const ACTIVITY_LISTENING: i64 = 2;
const ACTIVITY_CUSTOM_STATUS: i64 = 4;
const MAX_DEPTH: usize = 256;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FilterConfig {
    pub allowed_app_ids: Vec<u64>,
    pub keep_custom_status: bool,
    pub debug_log: bool,
}

impl Default for FilterConfig {
    fn default() -> Self {
        Self {
            allowed_app_ids: vec![BUNDLED_XMUSIC_APP_ID],
            keep_custom_status: true,
            debug_log: false,
        }
    }
}

/// Text of a string, atom, binary or charlist node (JSON and ETF encodings).
fn node_text(node: &Node) -> Option<&str> {
    match node {
        Node::String(s) | Node::Atom(s) => Some(s.as_str()),
        Node::Bin(bytes) | Node::Charlist(bytes) => core::str::from_utf8(bytes).ok(),
        _ => None,
    }
}

fn node_as_u64(node: &Node) -> Option<u64> {
    match node {
        Node::Int(n) => u64::try_from(*n).ok(),
        Node::Big((0, low)) => Some(*low),
        Node::String(s) | Node::Atom(s) => s.trim().parse::<u64>().ok(),
        Node::Bin(bytes) | Node::Charlist(bytes) => {
            core::str::from_utf8(bytes).ok()?.trim().parse::<u64>().ok()
        }
        _ => None,
    }
}

fn node_as_i64(node: &Node) -> Option<i64> {
    match node {
        Node::Int(n) => Some(*n),
        Node::Big((0, low)) => i64::try_from(*low).ok(),
        Node::String(s) | Node::Atom(s) => s.trim().parse::<i64>().ok(),
        Node::Bin(bytes) | Node::Charlist(bytes) => {
            core::str::from_utf8(bytes).ok()?.trim().parse::<i64>().ok()
        }
        _ => None,
    }
}

/// Value index of `wanted` in the map node at `map_idx`. Map keys may be JSON
/// strings, ETF atoms or UTF-8 binaries/charlists.
fn map_get(tree: &Tree, map_idx: u32, wanted: &str) -> Option<u32> {
    let Node::Map(pairs) = tree.nodes.get(map_idx as usize)? else {
        return None;
    };
    pairs.iter().find_map(|&(k, v)| {
        let key = tree.nodes.get(k as usize).and_then(node_text)?;
        (key == wanted).then_some(v)
    })
}

fn path_index(tree: &Tree, path: &[&str]) -> Option<u32> {
    let mut cur = 0u32;
    for &segment in path {
        cur = map_get(tree, cur, segment)?;
    }
    Some(cur)
}

/// Keep Listening (type 2) activities of allowlisted xMusic apps and, when
/// enabled, Custom Status (type 4). Everything else is removed.
fn should_keep_activity(tree: &Tree, activity_idx: u32, cfg: &FilterConfig) -> bool {
    let kind = map_get(tree, activity_idx, "type")
        .and_then(|idx| tree.nodes.get(idx as usize))
        .and_then(node_as_i64);
    match kind {
        Some(ACTIVITY_CUSTOM_STATUS) => cfg.keep_custom_status,
        Some(ACTIVITY_LISTENING) => map_get(tree, activity_idx, "application_id")
            .and_then(|idx| tree.nodes.get(idx as usize))
            .and_then(node_as_u64)
            .is_some_and(|id| cfg.allowed_app_ids.contains(&id)),
        _ => false,
    }
}

/// Copy the subtree at `idx` into a fresh, compact preorder arena. If `idx`
/// is the replaced list node, only the kept element indices are copied.
///
/// This drops removed activity subtrees instead of leaving orphaned nodes in
/// the arena (which PhoeCord's tree validator would reject and disable the
/// plugin for). Child indices are always greater than their parent's index.
fn copy_node(
    src: &Tree,
    idx: u32,
    replace: (u32, &[u32]),
    out: &mut Vec<Node>,
    depth: usize,
) -> Option<u32> {
    if depth > MAX_DEPTH {
        return None;
    }
    let node = src.nodes.get(idx as usize)?;
    let dst_idx = u32::try_from(out.len()).ok()?;
    match node {
        Node::List(items) => {
            out.push(Node::Null);
            let chosen: &[u32] = if idx == replace.0 {
                replace.1
            } else {
                items.as_slice()
            };
            let mut new_items = Vec::with_capacity(chosen.len());
            for &child in chosen {
                new_items.push(copy_node(src, child, replace, out, depth + 1)?);
            }
            out[dst_idx as usize] = Node::List(new_items);
        }
        Node::Tuple(items) => {
            out.push(Node::Null);
            let mut new_items = Vec::with_capacity(items.len());
            for &child in items {
                new_items.push(copy_node(src, child, replace, out, depth + 1)?);
            }
            out[dst_idx as usize] = Node::Tuple(new_items);
        }
        Node::Map(pairs) => {
            out.push(Node::Null);
            let mut new_pairs = Vec::with_capacity(pairs.len());
            for &(k, v) in pairs {
                let new_key = copy_node(src, k, replace, out, depth + 1)?;
                let new_val = copy_node(src, v, replace, out, depth + 1)?;
                new_pairs.push((new_key, new_val));
            }
            out[dst_idx as usize] = Node::Map(new_pairs);
        }
        other => out.push(other.clone()),
    }
    Some(dst_idx)
}

/// Returns `Some((new_tree, before_count, after_count))` only when at least
/// one activity was removed. Untouched frames return `None` so the plugin
/// answers `Pass` and PhoeCord forwards the original bytes unchanged.
pub fn filter_send_frame(
    op: i64,
    payload: &Tree,
    cfg: &FilterConfig,
) -> Option<(Tree, usize, usize)> {
    let path: &[&str] = match op {
        3 => &["d", "activities"],
        2 => &["d", "presence", "activities"],
        _ => return None,
    };
    let list_idx = path_index(payload, path)?;
    let Node::List(items) = payload.nodes.get(list_idx as usize)? else {
        return None;
    };
    if items.is_empty() {
        return None;
    }
    let kept: Vec<u32> = items
        .iter()
        .copied()
        .filter(|&activity| should_keep_activity(payload, activity, cfg))
        .collect();
    if kept.len() == items.len() {
        return None;
    }
    let mut out = Vec::with_capacity(payload.nodes.len());
    copy_node(payload, 0, (list_idx, &kept), &mut out, 0)?;
    Some((Tree { nodes: out }, items.len(), kept.len()))
}

fn parse_allowed_app_ids(tree: &Tree) -> Option<Vec<u64>> {
    let Node::List(items) = tree.nodes.first()? else {
        return None;
    };
    Some(
        items
            .iter()
            .filter_map(|&idx| tree.nodes.get(idx as usize).and_then(node_as_u64))
            .collect(),
    )
}

fn parse_bool_setting(tree: &Tree) -> Option<bool> {
    match tree.nodes.first()? {
        Node::Bool(value) => Some(*value),
        _ => None,
    }
}

fn load_config() -> FilterConfig {
    let mut cfg = FilterConfig::default();
    if let Some(tree) = host::setting("allowed_app_ids")
        && let Some(ids) = parse_allowed_app_ids(&tree)
    {
        // Keep defaults if the list only contains malformed entries. An
        // explicitly empty list means "allow no Listening activities".
        let explicitly_empty =
            matches!(tree.nodes.first(), Some(Node::List(items)) if items.is_empty());
        if !ids.is_empty() || explicitly_empty {
            cfg.allowed_app_ids = ids;
        }
    }
    if let Some(tree) = host::setting("keep_custom_status")
        && let Some(value) = parse_bool_setting(&tree)
    {
        cfg.keep_custom_status = value;
    }
    if let Some(tree) = host::setting("debug_log")
        && let Some(value) = parse_bool_setting(&tree)
    {
        cfg.debug_log = value;
    }
    cfg
}

struct XMusicOnlyPresence;

#[phoecord::plugin]
impl Plugin for XMusicOnlyPresence {
    fn new() -> Self {
        Self
    }

    fn manifest(&mut self) -> Manifest {
        let mut manifest = phoecord::manifest(
            "xmusic_only_presence",
            "xMusic Only Presence",
            "Shows only xMusic Listening activity (and Custom Status) in Discord, hiding games, Spotify and other activities.",
        );
        manifest.authors = vec!["xMusic".into()];
        manifest
    }

    fn wants(&mut self, kind: &EventKind) -> bool {
        matches!(kind, EventKind::Send(2 | 3))
    }

    fn on_event(&mut self, event: Event) -> Outcome {
        let Event::Send(send) = event else {
            return Outcome::pass();
        };
        let cfg = load_config();
        match filter_send_frame(send.op, &send.payload, &cfg) {
            Some((filtered, before, after)) => {
                if cfg.debug_log {
                    // Never log tokens, track titles, status text or user data.
                    host::log(&format!(
                        "op {}: activities {} -> {}",
                        send.op, before, after
                    ));
                }
                Outcome::changed(filtered)
            }
            None => {
                if cfg.debug_log {
                    host::log(&format!("op {}: activities unchanged", send.op));
                }
                Outcome::pass()
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{Value, json};

    fn tree_from_json(value: &Value) -> Tree {
        fn push(value: &Value, out: &mut Vec<Node>) -> u32 {
            let idx = u32::try_from(out.len()).unwrap();
            out.push(Node::Null);
            let node = match value {
                Value::Null => Node::Null,
                Value::Bool(b) => Node::Bool(*b),
                Value::Number(n) => {
                    if let Some(i) = n.as_i64() {
                        Node::Int(i)
                    } else if let Some(u) = n.as_u64() {
                        Node::Big((0, u))
                    } else {
                        Node::Float(n.as_f64().unwrap())
                    }
                }
                Value::String(s) => Node::String(s.clone()),
                Value::Array(items) => {
                    let mut children = Vec::with_capacity(items.len());
                    for item in items {
                        children.push(push(item, out));
                    }
                    Node::List(children)
                }
                Value::Object(map) => {
                    let mut pairs = Vec::with_capacity(map.len());
                    for (key, val) in map {
                        let k = push(&Value::String(key.clone()), out);
                        let v = push(val, out);
                        pairs.push((k, v));
                    }
                    Node::Map(pairs)
                }
            };
            out[idx as usize] = node;
            idx
        }

        let mut nodes = Vec::new();
        push(value, &mut nodes);
        Tree { nodes }
    }

    enum V {
        Bool(bool),
        Int(i64),
        Big(u64),
        Str(&'static str),
        Atom(&'static str),
        Bin(&'static [u8]),
        List(Vec<V>),
        Map(Vec<(V, V)>),
    }

    fn build_tree(value: &V) -> Tree {
        fn go(value: &V, out: &mut Vec<Node>) -> u32 {
            let idx = u32::try_from(out.len()).unwrap();
            out.push(Node::Null);
            let node = match value {
                V::Bool(b) => Node::Bool(*b),
                V::Int(i) => Node::Int(*i),
                V::Big(lo) => Node::Big((0, *lo)),
                V::Str(s) => Node::String((*s).to_string()),
                V::Atom(s) => Node::Atom((*s).to_string()),
                V::Bin(bytes) => Node::Bin(bytes.to_vec()),
                V::List(items) => {
                    let mut children = Vec::with_capacity(items.len());
                    for item in items {
                        children.push(go(item, out));
                    }
                    Node::List(children)
                }
                V::Map(pairs) => {
                    let mut children = Vec::with_capacity(pairs.len());
                    for (k, v) in pairs {
                        let key = go(k, out);
                        let val = go(v, out);
                        children.push((key, val));
                    }
                    Node::Map(children)
                }
            };
            out[idx as usize] = node;
            idx
        }

        let mut nodes = Vec::new();
        go(value, &mut nodes);
        Tree { nodes }
    }

    /// Check the WIT tree arena invariants enforced by PhoeCord: bounded
    /// indices, child > parent, depth <= 256, and every node reachable once.
    fn validate_tree(tree: &Tree) -> Result<(), String> {
        if tree.nodes.is_empty() {
            return Err("empty tree".into());
        }
        let mut refs = vec![0u32; tree.nodes.len()];
        refs[0] = 1;

        fn check_child(parent: u32, child: u32, refs: &mut [u32]) -> Result<(), String> {
            if child <= parent {
                return Err(format!("child {child} <= parent {parent}"));
            }
            let slot = refs
                .get_mut(child as usize)
                .ok_or_else(|| format!("child {child} out of bounds"))?;
            *slot += 1;
            if *slot > 1 {
                return Err(format!("node {child} referenced more than once"));
            }
            Ok(())
        }

        fn visit(tree: &Tree, idx: u32, depth: usize, refs: &mut [u32]) -> Result<(), String> {
            if depth > MAX_DEPTH {
                return Err("tree too deep".into());
            }
            let node = tree
                .nodes
                .get(idx as usize)
                .ok_or_else(|| format!("node {idx} out of bounds"))?;
            match node {
                Node::List(items) | Node::Tuple(items) => {
                    for &child in items {
                        check_child(idx, child, refs)?;
                        visit(tree, child, depth + 1, refs)?;
                    }
                }
                Node::Map(pairs) => {
                    for &(key, value) in pairs {
                        check_child(idx, key, refs)?;
                        visit(tree, key, depth + 1, refs)?;
                        check_child(idx, value, refs)?;
                        visit(tree, value, depth + 1, refs)?;
                    }
                }
                _ => {}
            }
            Ok(())
        }

        visit(tree, 0, 0, &mut refs)?;
        for (idx, count) in refs.iter().enumerate() {
            if *count != 1 {
                return Err(format!("node {idx} referenced {count} times"));
            }
        }
        Ok(())
    }

    fn list_items(tree: &Tree, path: &[&str]) -> Vec<u32> {
        match tree.at(path) {
            Some(Node::List(items)) => items.clone(),
            _ => Vec::new(),
        }
    }

    fn field_text<'a>(tree: &'a Tree, object_idx: u32, key: &str) -> Option<&'a str> {
        map_get(tree, object_idx, key)
            .and_then(|idx| tree.nodes.get(idx as usize))
            .and_then(node_text)
    }

    #[test]
    fn json_op3_keeps_only_xmusic_and_custom_status() {
        let payload = tree_from_json(&json!({
            "op": 3,
            "d": {
                "since": 123,
                "activities": [
                    {"type": 0, "name": "Game", "application_id": "1576693200893120772"},
                    {
                        "type": 2,
                        "name": "xMusic",
                        "application_id": "1576693200893120772",
                        "details": "Song"
                    },
                    {"type": 2, "name": "Spotify", "id": "spotify:1", "details": "Track"},
                    {"type": 4, "name": "Custom Status", "state": "hi", "id": "custom"}
                ],
                "status": "dnd",
                "afk": false
            }
        }));
        validate_tree(&payload).unwrap();

        let (filtered, before, after) =
            filter_send_frame(3, &payload, &FilterConfig::default()).expect("changed");
        assert_eq!((before, after), (4, 2));
        validate_tree(&filtered).unwrap();

        let activities = list_items(&filtered, &["d", "activities"]);
        assert_eq!(activities.len(), 2);
        assert_eq!(field_text(&filtered, activities[0], "name"), Some("xMusic"));
        assert_eq!(field_text(&filtered, activities[0], "details"), Some("Song"));
        assert_eq!(
            field_text(&filtered, activities[1], "name"),
            Some("Custom Status")
        );
        assert_eq!(filtered.str_at(&["d", "status"]), Some("dnd"));
        assert!(matches!(filtered.at(&["d", "since"]), Some(Node::Int(123))));
        assert!(matches!(
            filtered.at(&["d", "afk"]),
            Some(Node::Bool(false))
        ));
    }

    #[test]
    fn etf_atom_keys_and_big_app_id_are_kept() {
        let frame = build_tree(&V::Map(vec![
            (V::Atom("op"), V::Int(3)),
            (
                V::Atom("d"),
                V::Map(vec![
                    (V::Atom("status"), V::Atom("online")),
                    (
                        V::Atom("activities"),
                        V::List(vec![
                            V::Map(vec![
                                (V::Atom("type"), V::Int(0)),
                                (V::Atom("name"), V::Atom("Game")),
                            ]),
                            V::Map(vec![
                                (V::Atom("type"), V::Int(2)),
                                (V::Atom("application_id"), V::Big(BUNDLED_XMUSIC_APP_ID)),
                                (V::Atom("name"), V::Atom("xMusic")),
                            ]),
                            V::Map(vec![
                                (V::Atom("type"), V::Int(2)),
                                (V::Bin(b"application_id"), V::Bin(b"123456")),
                            ]),
                        ]),
                    ),
                    (V::Atom("afk"), V::Bool(false)),
                ]),
            ),
        ]));
        validate_tree(&frame).unwrap();

        let (filtered, before, after) =
            filter_send_frame(3, &frame, &FilterConfig::default()).expect("changed");
        assert_eq!((before, after), (3, 1));
        validate_tree(&filtered).unwrap();

        let activities = list_items(&filtered, &["d", "activities"]);
        assert_eq!(activities.len(), 1);
        assert_eq!(field_text(&filtered, activities[0], "name"), Some("xMusic"));
        // ETF node kinds and map keys survive the rebuild.
        assert!(matches!(filtered.at(&["d", "status"]), Some(Node::Atom(s)) if s == "online"));
        assert!(matches!(filtered.at(&["d", "afk"]), Some(Node::Bool(false))));
        let Node::Map(pairs) = filtered.nodes.get(activities[0] as usize).unwrap() else {
            panic!("activity is not a map");
        };
        let Node::Atom(first_key) = filtered.nodes.get(pairs[0].0 as usize).unwrap() else {
            panic!("ETF map key was not preserved as an atom");
        };
        assert_eq!(first_key, "type");
        assert!(matches!(
            filtered.at(&["d", "activities"]),
            Some(Node::List(items)) if items == &vec![activities[0]]
        ));
    }

    #[test]
    fn bin_keys_and_bin_application_id_are_supported() {
        let frame = build_tree(&V::Map(vec![
            (V::Bin(b"d"), V::Map(vec![(
                V::Bin(b"activities"),
                V::List(vec![
                    V::Map(vec![(V::Atom("type"), V::Int(0))]),
                    V::Map(vec![
                        (V::Bin(b"type"), V::Int(2)),
                        (V::Bin(b"application_id"), V::Bin(b"424242")),
                    ]),
                ]),
            )])),
        ]));
        let cfg = FilterConfig {
            allowed_app_ids: vec![424_242],
            ..FilterConfig::default()
        };
        let (filtered, before, after) = filter_send_frame(3, &frame, &cfg).expect("changed");
        assert_eq!((before, after), (2, 1));
        validate_tree(&filtered).unwrap();
        let activities = list_items(&filtered, &["d", "activities"]);
        assert_eq!(activities.len(), 1);
        assert_eq!(field_text(&filtered, activities[0], "application_id"), Some("424242"));
    }

    #[test]
    fn custom_allowlist_and_custom_status_toggle() {
        let payload = tree_from_json(&json!({
            "op": 3,
            "d": {
                "activities": [
                    {"type": 0, "name": "Game"},
                    {"type": 2, "name": "xMusic", "application_id": "1576693200893120772"},
                    {"type": 2, "name": "Own xMusic app", "application_id": "123456789"},
                    {"type": 4, "name": "Custom Status", "state": "hello"},
                    {"type": 2, "name": "Spotify", "application_id": "spotify:1"}
                ],
                "status": "online"
            }
        }));
        let cfg = FilterConfig {
            allowed_app_ids: vec![123_456_789],
            keep_custom_status: false,
            debug_log: false,
        };
        let (filtered, before, after) = filter_send_frame(3, &payload, &cfg).expect("changed");
        assert_eq!((before, after), (5, 1));
        validate_tree(&filtered).unwrap();
        let activities = list_items(&filtered, &["d", "activities"]);
        assert_eq!(activities.len(), 1);
        assert_eq!(
            field_text(&filtered, activities[0], "name"),
            Some("Own xMusic app")
        );
    }

    #[test]
    fn game_only_emits_empty_activities_not_drop() {
        let payload = tree_from_json(&json!({
            "op": 3,
            "d": {
                "activities": [{"type": 0, "name": "Game"}],
                "status": "idle",
                "since": 5
            }
        }));
        let (filtered, before, after) =
            filter_send_frame(3, &payload, &FilterConfig::default()).expect("changed");
        assert_eq!((before, after), (1, 0));
        assert!(matches!(
            filtered.at(&["d", "activities"]),
            Some(Node::List(items)) if items.is_empty()
        ));
        assert_eq!(filtered.str_at(&["d", "status"]), Some("idle"));
        assert!(matches!(filtered.at(&["d", "since"]), Some(Node::Int(5))));
        validate_tree(&filtered).unwrap();
    }

    #[test]
    fn untouched_frames_pass() {
        let cfg = FilterConfig::default();
        let only_music = tree_from_json(&json!({
            "op": 3,
            "d": {
                "activities": [{
                    "type": 2,
                    "name": "xMusic",
                    "application_id": "1576693200893120772"
                }],
                "status": "online"
            }
        }));
        assert!(filter_send_frame(3, &only_music, &cfg).is_none());

        let empty = tree_from_json(&json!({"op": 3, "d": {"activities": [], "status": "online"}}));
        assert!(filter_send_frame(3, &empty, &cfg).is_none());

        let missing = tree_from_json(&json!({"op": 3, "d": {"status": "online"}}));
        assert!(filter_send_frame(3, &missing, &cfg).is_none());

        let null_list = tree_from_json(&json!({"op": 3, "d": {"activities": null}}));
        assert!(filter_send_frame(3, &null_list, &cfg).is_none());

        let other_op = tree_from_json(&json!({"op": 4, "d": {"self_mute": false}}));
        assert!(filter_send_frame(4, &other_op, &cfg).is_none());
    }

    #[test]
    fn identify_filters_presence_without_touching_token() {
        let payload = tree_from_json(&json!({
            "op": 2,
            "d": {
                "token": "secret-token",
                "intents": 513,
                "properties": {"os": "Windows", "browser": "Discord"},
                "presence": {
                    "activities": [
                        {"type": 0, "name": "Game"},
                        {
                            "type": 2,
                            "name": "xMusic",
                            "application_id": "1576693200893120772"
                        }
                    ],
                    "status": "dnd",
                    "afk": false,
                    "since": 0
                }
            }
        }));
        let (filtered, before, after) =
            filter_send_frame(2, &payload, &FilterConfig::default()).expect("changed");
        assert_eq!((before, after), (2, 1));
        validate_tree(&filtered).unwrap();
        assert_eq!(filtered.str_at(&["d", "token"]), Some("secret-token"));
        assert_eq!(
            filtered.str_at(&["d", "properties", "os"]),
            Some("Windows")
        );
        assert_eq!(filtered.id_at(&["d", "intents"]), Some(513));
        assert_eq!(
            list_items(&filtered, &["d", "presence", "activities"]).len(),
            1
        );
        assert_eq!(
            filtered.str_at(&["d", "presence", "status"]),
            Some("dnd")
        );

        let no_presence = tree_from_json(&json!({"op": 2, "d": {"token": "secret-token"}}));
        assert!(filter_send_frame(2, &no_presence, &FilterConfig::default()).is_none());
        let null_presence =
            tree_from_json(&json!({"op": 2, "d": {"token": "secret-token", "presence": null}}));
        assert!(filter_send_frame(2, &null_presence, &FilterConfig::default()).is_none());
    }

    #[test]
    fn spotify_and_malformed_activities_are_dropped() {
        let payload = tree_from_json(&json!({
            "op": 3,
            "d": {
                "activities": [
                    {"type": 2, "name": "Spotify", "id": "spotify:1"},
                    {"type": 2, "name": "Other music", "application_id": "999"},
                    {"type": 0, "name": "Game"},
                    "not-an-object",
                    {"type": 5, "name": "Competing"},
                    {"name": "No type"}
                ],
                "status": "online"
            }
        }));
        let (filtered, before, after) =
            filter_send_frame(3, &payload, &FilterConfig::default()).expect("changed");
        assert_eq!((before, after), (6, 0));
        assert!(list_items(&filtered, &["d", "activities"]).is_empty());
        validate_tree(&filtered).unwrap();
    }

    #[test]
    fn settings_helpers_parse_lists_and_bools() {
        let list_tree = build_tree(&V::List(vec![
            V::Str("1576693200893120772"),
            V::Atom("42"),
            V::Bin(b"99"),
            V::Bool(true),
            V::Int(7),
        ]));
        assert_eq!(
            parse_allowed_app_ids(&list_tree),
            Some(vec![1_576_693_200_893_120_772, 42, 99, 7])
        );
        assert_eq!(
            parse_allowed_app_ids(&build_tree(&V::Bool(true))),
            None
        );
        let empty_list = build_tree(&V::List(vec![]));
        assert_eq!(parse_allowed_app_ids(&empty_list), Some(vec![]));
        assert_eq!(parse_bool_setting(&build_tree(&V::Bool(false))), Some(false));
        assert_eq!(parse_bool_setting(&build_tree(&V::Int(1))), None);
    }

    #[test]
    fn validator_rejects_broken_arenas() {
        // Orphan node: root map points only at its key/value, extra node unused.
        let orphan = Tree {
            nodes: vec![Node::Map(vec![(1, 2)]), Node::Null, Node::Null, Node::Int(1)],
        };
        assert!(validate_tree(&orphan).is_err());
        // Shared node referenced twice.
        let shared = Tree {
            nodes: vec![
                Node::List(vec![1, 1]),
                Node::String("x".into()),
            ],
        };
        assert!(validate_tree(&shared).is_err());
        // Forward reference: root's child index is not larger than its parent.
        let backwards = Tree {
            nodes: vec![Node::List(vec![0])],
        };
        assert!(validate_tree(&backwards).is_err());
    }
}
