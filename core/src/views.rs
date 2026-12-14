//! Live views of photos (ADR-0041): the daemon keeps the ordered, filtered
//! rows and groups; the app asks for a window of them and gets changes as
//! ops, so it reads only what it shows.

use std::time::Duration;

use libvork::{GroupOpView, GroupRow, Request, Response, ViewOp, ViewRow, WindowSpec};

use crate::{Album, Library, Photo};

/// The photos filter: an image or video, by `type`, as the timeline shows.
pub const PHOTO_FILTER: &str = "type^=image/ | type^=video/ | type=image | type=photo";
/// Newest first: when it was taken, else when the file changed.
pub const TIMELINE_ORDER: &str = "when|taken desc";
/// What a row carries: the attributes `Photo`'s accessors read.
pub const ROW_KEYS: &[&str] = &[
    "when", "taken", "mtime", "title", "path", "name", "type", "mime", "favorite", "block:*", "album", "cover-of", "person:*", "face:*",
    "duration", "width", "height", "size", "camera", "exif.*", "geo",
];

/// A row view the app opens.
#[derive(Debug, Clone, PartialEq)]
pub enum Spec {
    /// Every photo, newest first.
    Timeline,
    /// An album's photos; its names (the same album in several cases).
    Album(Vec<String>),
    /// The photos a person (contact id) is in.
    Person(String),
    /// The timeline filter, for a count (open with a window of length 0).
    Library,
}

/// A group view the app opens.
#[derive(Debug, Clone, PartialEq)]
pub enum GroupSpec {
    /// Photos by the day taken, newest first.
    Days,
    /// Photos by album name, each with its newest photo.
    Albums,
    /// Photos by person, each with their newest photo.
    People,
    /// Not a group view: see [`Library::covers`].
    Covers,
}

/// A window of a row view.
#[derive(Debug, Clone, PartialEq)]
pub struct Page {
    pub view: u64,
    pub version: u64,
    pub total: u64,
    pub start: u64,
    pub rows: Vec<Photo>,
}

/// One change to a row view; `photo` is there when the position is in the
/// window asked for.
#[derive(Debug, Clone, PartialEq)]
pub enum Op {
    Insert { pos: u64, photo: Option<Photo> },
    Remove { pos: u64 },
    Update { pos: u64, photo: Option<Photo> },
}

/// What a wait on a row view answers.
#[derive(Debug, Clone, PartialEq)]
pub enum Wait {
    /// The view moved on (or timed out: same version, no ops).
    Ops { version: u64, total: u64, ops: Vec<Op> },
    /// Too much changed: the window, read again.
    Reset(Page),
}

/// A group: its value, how many photos it holds, and the first of them.
#[derive(Debug, Clone, PartialEq)]
pub struct Group {
    pub value: String,
    pub count: u64,
    pub first: Photo,
}

/// A window of a group view.
#[derive(Debug, Clone, PartialEq)]
pub struct Groups {
    pub view: u64,
    pub version: u64,
    pub total: u64,
    pub start: u64,
    pub groups: Vec<Group>,
}

/// One change to a group view.
#[derive(Debug, Clone, PartialEq)]
pub enum GroupOp {
    Upsert { pos: u64, group: Group },
    Remove { pos: u64 },
}

/// What a wait on a group view answers.
#[derive(Debug, Clone, PartialEq)]
pub enum GroupWait {
    Ops { version: u64, total: u64, ops: Vec<GroupOp> },
    Reset(Groups),
}

fn strings(v: &[&str]) -> Vec<String> {
    v.iter().map(|s| s.to_string()).collect()
}

fn window(pos: u64, len: u64) -> WindowSpec {
    WindowSpec::Start { pos, len }
}

fn photo(row: &ViewRow) -> Photo {
    Photo::from_record(&row.library, &row.record)
}

fn op(o: ViewOp) -> Op {
    match o {
        ViewOp::Insert { pos, row } => Op::Insert { pos, photo: row.as_ref().map(photo) },
        ViewOp::Remove { pos } => Op::Remove { pos },
        ViewOp::Update { pos, row } => Op::Update { pos, photo: row.as_ref().map(photo) },
    }
}

fn group(g: &GroupRow) -> Group {
    Group { value: g.value.clone(), count: g.count, first: photo(&g.first) }
}

fn group_op(o: GroupOpView) -> GroupOp {
    match o {
        GroupOpView::Upsert { pos, group: g } => GroupOp::Upsert { pos, group: group(&g) },
        GroupOpView::Remove { pos } => GroupOp::Remove { pos },
    }
}

/// The `ViewOpen` for `spec`.
fn request(libraries: &[String], spec: &Spec, pos: u64, len: u64) -> Request {
    let mut terms = vec![PHOTO_FILTER.to_string()];
    let mut len = len;
    match spec {
        Spec::Timeline => {}
        Spec::Album(names) => terms.push(names.iter().map(|n| format!("album=\"{n}\"")).collect::<Vec<_>>().join(" | ")),
        Spec::Person(id) => terms.push(format!("has:person:{id}")),
        Spec::Library => len = 0,
    }
    Request::ViewOpen {
        libraries: libraries.to_vec(),
        terms,
        order: vec![TIMELINE_ORDER.to_string()],
        keys: strings(ROW_KEYS),
        blocks: true,
        window: window(pos, len),
    }
}

/// The `GroupOpen` for `spec`.
fn group_request(libraries: &[String], spec: &GroupSpec, pos: u64, len: u64) -> Request {
    let (key, bucket, order, keys, blocks) = match spec {
        GroupSpec::Days => ("when|taken", "day", vec![], vec![], false),
        GroupSpec::Albums => ("album", "value", vec![TIMELINE_ORDER.to_string()], strings(ROW_KEYS), true),
        GroupSpec::People => ("", "keys(person:)", vec![TIMELINE_ORDER.to_string()], strings(ROW_KEYS), true),
        // Covers are read as a row view; this only keeps the match whole.
        GroupSpec::Covers => ("album", "value", vec![], vec![], false),
    };
    Request::GroupOpen {
        libraries: libraries.to_vec(),
        terms: vec![PHOTO_FILTER.to_string()],
        key: key.to_string(),
        bucket: bucket.to_string(),
        order,
        desc: true,
        keys,
        blocks,
        window: window(pos, len),
    }
}

fn page(r: Response) -> Result<Page, String> {
    match r {
        Response::View { view, version, total, start, rows } => Ok(Page { view, version, total, start, rows: rows.iter().map(photo).collect() }),
        _ => Err("unexpected answer".into()),
    }
}

fn groups(r: Response) -> Result<Groups, String> {
    match r {
        Response::Groups { view, version, total, start, groups } => {
            Ok(Groups { view, version, total, start, groups: groups.iter().map(group).collect() })
        }
        _ => Err("unexpected answer".into()),
    }
}

/// Groups whose values differ only in case are one album: named by the
/// variant with most photos, `count` summed, `variants` all the values. Its
/// cover is the photo in `covers` that names it (`cover-of`, any case), else
/// the newest of the groups' first photos.
pub fn merge_album_groups(groups: Vec<Group>, covers: &[Photo]) -> Vec<Album> {
    let mut merged: Vec<Vec<Group>> = Vec::new();
    for g in groups {
        match merged.iter_mut().find(|m| m[0].value.to_lowercase() == g.value.to_lowercase()) {
            Some(m) => m.push(g),
            None => merged.push(vec![g]),
        }
    }
    merged
        .into_iter()
        .map(|m| {
            // The first of the most numerous: ties keep the earlier.
            let name = m.iter().fold(&m[0], |best, g| if g.count > best.count { g } else { best }).value.clone();
            let named = covers.iter().find(|c| c.cover_of().iter().any(|n| m.iter().any(|g| n.eq_ignore_ascii_case(&g.value))));
            let newest = m.iter().fold(&m[0], |best, g| if g.first.when() > best.first.when() { g } else { best });
            let cover = named.unwrap_or(&newest.first);
            Album {
                name,
                cover: Some((cover.ns.clone(), cover.id.clone())),
                count: m.iter().map(|g| g.count as usize).sum(),
                variants: m.iter().map(|g| g.value.clone()).collect(),
            }
        })
        .collect()
}

impl Library {
    /// Opens a row view and reads its window. Views live in the daemon: close
    /// it with [`Library::view_close`].
    pub fn view_open(&self, libraries: &[String], spec: &Spec, pos: u64, len: u64) -> Result<Page, String> {
        let mut c = self.client()?;
        page(self.call(&mut c, request(libraries, spec, pos, len))?)
    }

    pub fn view_read(&self, view: u64, pos: u64, len: u64) -> Result<Page, String> {
        let mut c = self.client()?;
        page(self.call(&mut c, Request::ViewRead { view, window: window(pos, len) })?)
    }

    /// Waits up to `timeout` for the view to pass `version`.
    pub fn view_wait(&self, view: u64, version: u64, pos: u64, len: u64, timeout: Duration) -> Result<Wait, String> {
        let mut c = self.client()?;
        let req = Request::ViewWait { view, version, window: window(pos, len), timeout_ms: timeout.as_millis() as u64 };
        match self.call(&mut c, req)? {
            Response::ViewChanged { version, total, ops: Some(ops) } => Ok(Wait::Ops { version, total, ops: ops.into_iter().map(op).collect() }),
            Response::ViewChanged { ops: None, .. } => Ok(Wait::Reset(self.view_read(view, pos, len)?)),
            _ => Err("unexpected answer".into()),
        }
    }

    pub fn view_close(&self, view: u64) {
        if let Ok(mut c) = self.client() {
            let _ = self.call(&mut c, Request::ViewClose { view });
        }
    }

    /// Opens a group view and reads its window.
    pub fn group_open(&self, libraries: &[String], spec: &GroupSpec, pos: u64, len: u64) -> Result<Groups, String> {
        let mut c = self.client()?;
        groups(self.call(&mut c, group_request(libraries, spec, pos, len))?)
    }

    pub fn group_read(&self, view: u64, pos: u64, len: u64) -> Result<Groups, String> {
        let mut c = self.client()?;
        groups(self.call(&mut c, Request::GroupRead { view, window: window(pos, len) })?)
    }

    pub fn group_wait(&self, view: u64, version: u64, pos: u64, len: u64, timeout: Duration) -> Result<GroupWait, String> {
        let mut c = self.client()?;
        let req = Request::GroupWait { view, version, window: window(pos, len), timeout_ms: timeout.as_millis() as u64 };
        match self.call(&mut c, req)? {
            Response::GroupsChanged { version, total, ops: Some(ops) } => {
                Ok(GroupWait::Ops { version, total, ops: ops.into_iter().map(group_op).collect() })
            }
            Response::GroupsChanged { ops: None, .. } => Ok(GroupWait::Reset(self.group_read(view, pos, len)?)),
            _ => Err("unexpected answer".into()),
        }
    }

    pub fn group_close(&self, view: u64) {
        if let Ok(mut c) = self.client() {
            let _ = self.call(&mut c, Request::GroupClose { view });
        }
    }

    /// The photos that are an album's cover: few, read whole.
    pub fn covers(&self, libraries: &[String]) -> Vec<Photo> {
        let req = Request::ViewOpen {
            libraries: libraries.to_vec(),
            terms: vec!["has:cover-of".to_string()],
            order: vec![],
            keys: strings(ROW_KEYS),
            blocks: true,
            window: window(0, 1000),
        };
        let Ok(mut c) = self.client() else { return Vec::new() };
        let Ok(p) = self.call(&mut c, req).and_then(page) else { return Vec::new() };
        let mut rows = p.rows;
        let mut pos = rows.len() as u64;
        while pos < p.total {
            match self.call(&mut c, Request::ViewRead { view: p.view, window: window(pos, 1000) }).and_then(page) {
                Ok(more) if !more.rows.is_empty() => {
                    pos += more.rows.len() as u64;
                    rows.extend(more.rows);
                }
                _ => break,
            }
        }
        let _ = self.call(&mut c, Request::ViewClose { view: p.view });
        rows
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use libvork::{AttrValue, RecordView};

    fn pic(id: &str, taken: &str, extra: &[(&str, &str)]) -> Photo {
        let mut attrs = vec![("taken".to_string(), AttrValue::Str(taken.into()))];
        attrs.extend(extra.iter().map(|(k, v)| (k.to_string(), AttrValue::Str(v.to_string()))));
        Photo::from_record("lib", &RecordView { id: id.into(), attrs, blocks: vec![] })
    }

    fn g(value: &str, count: u64, first: Photo) -> Group {
        Group { value: value.into(), count, first }
    }

    #[test]
    fn merge_album_groups_merges_case_and_sums() {
        let newer = pic("n", "2026-02-01T00:00:00", &[]);
        let older = pic("o", "2025-01-01T00:00:00", &[]);
        let x = pic("x", "2024-01-01T00:00:00", &[]);
        let a = merge_album_groups(vec![g("Budapest", 3, newer.clone()), g("budapest", 2, older), g("Starship", 1, x)], &[]);
        assert_eq!(a.len(), 2);
        assert_eq!(a[0].name, "Budapest");
        assert_eq!(a[0].count, 5);
        assert_eq!(a[0].variants, vec!["Budapest", "budapest"]);
        assert_eq!(a[0].cover, Some(("lib".to_string(), "n".to_string())));
        assert_eq!(a[1].name, "Starship");
    }

    #[test]
    fn merge_album_groups_takes_the_named_cover() {
        let newer = pic("n", "2026-02-01T00:00:00", &[]);
        let older = pic("o", "2025-01-01T00:00:00", &[]);
        let cover = pic("c", "2020-01-01T00:00:00", &[("cover-of", "budapest")]);
        let a = merge_album_groups(vec![g("Budapest", 3, newer), g("budapest", 2, older)], &[cover]);
        assert_eq!(a[0].cover, Some(("lib".to_string(), "c".to_string())));
    }

    #[test]
    fn spec_requests() {
        let libs = vec!["l".to_string()];
        let Request::ViewOpen { terms, order, keys, blocks, window, libraries } = request(&libs, &Spec::Timeline, 4, 20) else { panic!() };
        assert_eq!(libraries, libs);
        assert_eq!(terms, vec![PHOTO_FILTER]);
        assert_eq!(order, vec!["when|taken desc"]);
        assert_eq!(keys, strings(ROW_KEYS));
        assert!(blocks);
        assert_eq!(window, WindowSpec::Start { pos: 4, len: 20 });

        let Request::ViewOpen { terms, .. } = request(&libs, &Spec::Album(vec!["A".into(), "a".into()]), 0, 5) else { panic!() };
        assert_eq!(terms, vec![PHOTO_FILTER.to_string(), "album=\"A\" | album=\"a\"".to_string()]);
        let Request::ViewOpen { terms, .. } = request(&libs, &Spec::Person("c1".into()), 0, 5) else { panic!() };
        assert_eq!(terms[1], "has:person:c1");
        let Request::ViewOpen { window, .. } = request(&libs, &Spec::Library, 3, 50) else { panic!() };
        assert_eq!(window, WindowSpec::Start { pos: 3, len: 0 });

        let Request::GroupOpen { key, bucket, desc, keys, blocks, order, .. } = group_request(&libs, &GroupSpec::Days, 0, 10) else { panic!() };
        assert_eq!((key.as_str(), bucket.as_str(), desc, blocks), ("when|taken", "day", true, false));
        assert!(keys.is_empty() && order.is_empty());
        let Request::GroupOpen { bucket, order, blocks, .. } = group_request(&libs, &GroupSpec::People, 0, 10) else { panic!() };
        assert_eq!((bucket.as_str(), order, blocks), ("keys(person:)", vec![TIMELINE_ORDER.to_string()], true));
    }

    #[test]
    fn row_without_blocks_or_date() {
        let row = ViewRow { library: "lib".into(), record: RecordView { id: "0123456789abcdef".into(), attrs: vec![], blocks: vec![] }, key: vec![] };
        let p = photo(&row);
        assert_eq!(p.when(), "");
        assert_eq!(p.block("thumb"), None);
    }

    #[test]
    fn ops_convert() {
        assert_eq!(op(ViewOp::Insert { pos: 3, row: None }), Op::Insert { pos: 3, photo: None });
        let row = ViewRow { library: "lib".into(), record: RecordView { id: "i".into(), attrs: vec![], blocks: vec![] }, key: vec![] };
        let go = group_op(GroupOpView::Upsert { pos: 1, group: GroupRow { value: "v".into(), count: 7, first: row } });
        let GroupOp::Upsert { pos, group } = go else { panic!() };
        assert_eq!((pos, group.value.as_str(), group.count), (1, "v", 7));
    }
}
