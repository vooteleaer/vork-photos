//! Photos on vØrk storage: every picture in the user's libraries (`type` an image
//! MIME type, ADR-0025), shown small by the thumbnails the extractor keeps
//! with each (ADR-0026); albums, which are only what photos say (`album`: a
//! name, or a list of them; an album is there while a photo is in it, and
//! one name in several libraries is one album); favourites; and people, who
//! are the user's contacts (`person:<contact id>`, ADR-0024). Front ends
//! share this.

pub mod pages;
pub mod views;

use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;

use libvork::{types, AttrValue, Client, RecordView, Request, Response, TxStep};

pub const ME: &str = "me";
/// The albums a photo is in: a name, or a list of names.
pub const ALBUM: &str = "album";
/// The albums a photo is the cover of, the same way.
pub const COVER_OF: &str = "cover-of";
/// Albums as records of their own, before 2026-11-05: photos said
/// `album:<album record id> = name`. Moved to [`ALBUM`] when seen.
const OLD_ALBUM_TYPE: &str = "application/x-vnd.vork.album";

/// A picture: where it lives and its record.
#[derive(Debug, Clone, PartialEq)]
pub struct Photo {
    pub ns: String,
    pub id: String,
    pub attrs: BTreeMap<String, AttrValue>,
    pub blocks: Vec<String>,
}

impl Photo {
    pub(crate) fn from_record(ns: &str, r: &RecordView) -> Photo {
        Photo { ns: ns.into(), id: r.id.clone(), attrs: r.attrs.iter().cloned().collect(), blocks: r.blocks.clone() }
    }

    pub fn text(&self, key: &str) -> Option<String> {
        match self.attrs.get(key)? {
            AttrValue::Str(s) => Some(s.clone()),
            AttrValue::Int(n) => Some(n.to_string()),
            AttrValue::Float(f) => Some(f.to_string()),
            AttrValue::Bool(b) => Some(b.to_string()),
            _ => None,
        }
    }

    /// When it was taken (`YYYY-MM-DDTHH:MM:SS`), else when the file was
    /// last changed, else nothing ("" sorts last).
    pub fn when(&self) -> String {
        self.text("taken").unwrap_or_else(|| match self.attrs.get("mtime") {
            Some(AttrValue::Int(ms)) => format_ms(*ms),
            _ => String::new(),
        })
    }

    /// Its month, for grouping: `YYYY-MM`.
    pub fn month(&self) -> String {
        self.when().get(..7).unwrap_or("").to_string()
    }

    pub fn title(&self) -> String {
        self.text("title")
            .or_else(|| self.text("path").map(|p| p.rsplit('/').next().unwrap_or(&p).to_string()))
            .or_else(|| self.text("name"))
            .unwrap_or_else(|| self.id[..8].to_string())
    }

    pub fn favorite(&self) -> bool {
        matches!(self.attrs.get("favorite"), Some(AttrValue::Bool(true)))
    }

    /// The block for `role` (`thumb`, `preview`; ADR-0026), else the
    /// content; a video's content is no picture, so a video without one has
    /// none.
    pub fn block(&self, role: &str) -> Option<&String> {
        let i = match self.attrs.get(&format!("block:{role}")) {
            Some(AttrValue::Int(i)) if *i > 0 => *i as usize,
            _ => 0,
        };
        if self.is_video() && self.blocks.get(i).is_none_or(|_| i == 0) {
            return None;
        }
        self.blocks.get(i).or_else(|| self.blocks.first())
    }

    /// Whether it has a small image of its own (else its whole content is shown).
    pub fn has_thumb(&self) -> bool {
        matches!(self.attrs.get("block:thumb"), Some(AttrValue::Int(i)) if (*i as usize) < self.blocks.len() && *i > 0)
    }

    /// A video (`type` video/…), not a picture.
    pub fn is_video(&self) -> bool {
        self.text("type").is_some_and(|t| t.starts_with("video/")) || self.text("mime").is_some_and(|t| t.starts_with("video/"))
    }

    /// How long it plays, in seconds (a video's, as the extractor read it).
    pub fn duration(&self) -> Option<i64> {
        match self.attrs.get("duration") {
            Some(AttrValue::Int(s)) => Some(*s),
            Some(AttrValue::Float(s)) => Some(s.round() as i64),
            _ => None,
        }
    }

    /// The albums it's in, by name.
    pub fn albums(&self) -> Vec<String> {
        names(self.attrs.get(ALBUM))
    }

    /// The albums it's the cover of.
    pub fn cover_of(&self) -> Vec<String> {
        names(self.attrs.get(COVER_OF))
    }

    /// The people tagged in it: (contact id, name hint).
    pub fn people(&self) -> Vec<(String, String)> {
        self.refs("person:")
    }

    /// Where the faces of people tagged in it are: (contact id, face), from
    /// `face:<contact id> = x1,y1,x2,y2` (fractions of the picture as shown,
    /// turned as its EXIF says).
    pub fn faces(&self) -> Vec<(String, Face)> {
        self.attrs.iter().filter_map(|(k, v)| Some((k.strip_prefix("face:")?.to_string(), Face::of(v)?))).collect()
    }

    fn refs(&self, prefix: &str) -> Vec<(String, String)> {
        self.attrs
            .iter()
            .filter_map(|(k, v)| {
                let id = k.strip_prefix(prefix)?;
                let hint = if let AttrValue::Str(s) = v { s.clone() } else { String::new() };
                Some((id.to_string(), hint))
            })
            .collect()
    }

    /// Lines about it for the viewer: (label, value).
    pub fn details(&self) -> Vec<(String, String)> {
        let mut out = Vec::new();
        let when = self.when().replace('T', " ");
        if !when.is_empty() {
            out.push(("Taken".into(), when));
        }
        if let (Some(w), Some(h)) = (self.text("width"), self.text("height")) {
            let mb = match self.attrs.get("size") {
                Some(AttrValue::Int(n)) => format!(" · {:.1} MB", *n as f64 / 1_048_576.0),
                _ => String::new(),
            };
            out.push(("Size".into(), format!("{w} × {h}{mb}")));
        }
        if let Some(c) = self.text("camera") {
            out.push(("Camera".into(), c));
        }
        let exif: Vec<String> = [("exif.exposure", "s"), ("exif.fnumber", ""), ("exif.iso", ""), ("exif.focal", " mm")]
            .iter()
            .filter_map(|(k, unit)| {
                self.text(k).map(|v| match *k {
                    "exif.fnumber" => format!("f/{v}"),
                    "exif.iso" => format!("ISO {v}"),
                    _ => format!("{v}{unit}"),
                })
            })
            .collect();
        if !exif.is_empty() {
            out.push(("Exposure".into(), exif.join("  ")));
        }
        if let Some(AttrValue::List(g)) = self.attrs.get("geo") {
            if let [AttrValue::Float(lat), AttrValue::Float(lon)] = g.as_slice() {
                out.push(("Place".into(), format!("{lat:.5}, {lon:.5}")));
            }
        }
        out.push(("Library".into(), self.ns.clone()));
        // Where it was before it came into the library (a phone's `DCIM/…`), not where it is.
        if let Some(p) = self.text("path") {
            out.push(("Imported from".into(), p));
        }
        out
    }
}

/// Names from an attribute: one, or a list.
fn names(v: Option<&AttrValue>) -> Vec<String> {
    match v {
        Some(AttrValue::Str(s)) if !s.trim().is_empty() => vec![s.clone()],
        Some(AttrValue::List(l)) => l.iter().filter_map(|v| if let AttrValue::Str(s) = v { Some(s.clone()) } else { None }).filter(|s| !s.trim().is_empty()).collect(),
        _ => Vec::new(),
    }
}

/// The attribute for `names`: one is a string, more a list, none unset.
fn names_value(names: &[String]) -> Option<AttrValue> {
    match names {
        [] => None,
        [one] => Some(AttrValue::Str(one.clone())),
        many => Some(AttrValue::List(many.iter().cloned().map(AttrValue::Str).collect())),
    }
}

/// The albums `photos` are in, by name (any case is one album): how many
/// each, and its cover (the photo that says so, else the newest).
pub fn albums_of(photos: &[Photo]) -> Vec<Album> {
    let mut by: BTreeMap<String, Album> = BTreeMap::new();
    for p in photos {
        for name in p.albums() {
            let a = by.entry(name.to_lowercase()).or_insert_with(|| Album { name: name.clone(), cover: None, count: 0, variants: vec![name.clone()] });
            a.count += 1;
            if a.cover.is_none() || p.cover_of().iter().any(|c| c.eq_ignore_ascii_case(&name)) {
                a.cover = Some((p.ns.clone(), p.id.clone()));
            }
        }
    }
    by.into_values().collect()
}

fn format_ms(ms: i64) -> String {
    // Days since 1970 to a civil date (Howard Hinnant's algorithm), no clock crate.
    let secs = ms.div_euclid(1000);
    let (days, rem) = (secs.div_euclid(86_400), secs.rem_euclid(86_400));
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!("{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}", rem / 3600, rem / 60 % 60, rem % 60)
}

/// An album: a name photos say they're in.
#[derive(Debug, Clone, PartialEq)]
pub struct Album {
    pub name: String,
    /// The cover photo: (library, record ID).
    pub cover: Option<(String, String)>,
    pub count: usize,
    /// The names it goes by in the library (differing in case): filter on all of them.
    pub variants: Vec<String>,
}

/// A person: a contact (ADR-0024), with their profile photo's record ID
/// and, when it's a photo with others in it, their face there.
#[derive(Debug, Clone, PartialEq)]
pub struct Person {
    pub ns: String,
    pub id: String,
    pub name: String,
    pub photo: Option<String>,
    /// Their face on `photo` (`photo.face`): what a profile picture is cut from.
    pub face: Option<Face>,
    /// Their own picture (the record's content: set on a phone, or brought
    /// with them), shown before one cut from a photo.
    pub picture: Option<String>,
}

/// A face on a picture: its box, `[x1, y1, x2, y2]` as fractions (0–1) of
/// the picture's width and height as shown (turned as its EXIF says).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Face(pub [f64; 4]);

impl Face {
    /// From a list of four numbers; none if it isn't one, or is no box.
    pub fn of(v: &AttrValue) -> Option<Face> {
        let AttrValue::List(l) = v else { return None };
        let n: Vec<f64> = l
            .iter()
            .filter_map(|v| match v {
                AttrValue::Float(f) => Some(*f),
                AttrValue::Int(i) => Some(*i as f64),
                _ => None,
            })
            .collect();
        let [x1, y1, x2, y2] = n[..] else { return None };
        let ok = |v: f64| (0.0..=1.0).contains(&v);
        (ok(x1) && ok(y1) && ok(x2) && ok(y2) && x2 > x1 && y2 > y1).then_some(Face([x1, y1, x2, y2]))
    }

    /// The square around it a profile picture shows: the face with room
    /// round it (`margin` times its size), in pixels of a `w` × `h` picture,
    /// kept inside it: (left, top, side).
    pub fn square(&self, w: f64, h: f64, margin: f64) -> (f64, f64, f64) {
        let [x1, y1, x2, y2] = self.0;
        let (cx, cy) = ((x1 + x2) / 2.0 * w, (y1 + y2) / 2.0 * h);
        let side = ((x2 - x1) * w).max((y2 - y1) * h) * (1.0 + margin);
        let side = side.min(w).min(h);
        let left = (cx - side / 2.0).clamp(0.0, w - side);
        let top = (cy - side / 2.0).clamp(0.0, h - side);
        (left, top, side)
    }
}

/// Opens a connection to `vorkd` some other way than its socket (on
/// Android: from the vØrk storage app's access service).
#[cfg(unix)]
pub type Connector = Box<dyn Fn() -> Result<std::os::unix::net::UnixStream, String> + Send + Sync>;

/// The connection to `vorkd`.
pub struct Library {
    rt: tokio::runtime::Runtime,
    store: PathBuf,
    #[cfg(unix)]
    connector: Option<Connector>,
}

impl Default for Library {
    fn default() -> Self {
        Self::new()
    }
}

impl Library {
    pub fn new() -> Self {
        let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().expect("a tokio runtime");
        Library {
            rt,
            store: libvork::default_store_dir(),
            #[cfg(unix)]
            connector: None,
        }
    }

    /// Connections from `connector` instead of the daemon's socket.
    #[cfg(unix)]
    pub fn with_connector(connector: Connector) -> Self {
        Library { connector: Some(connector), ..Self::new() }
    }

    pub(crate) fn client(&self) -> Result<Client, String> {
        #[cfg(unix)]
        if let Some(connect) = &self.connector {
            let stream = connect()?;
            return self.rt.block_on(async { Client::from_std(stream) }).map_err(|e| e.to_string());
        }
        self.rt.block_on(Client::connect(&self.store)).map_err(|e| e.to_string())
    }

    pub(crate) fn call(&self, c: &mut Client, req: Request) -> Result<Response, String> {
        match self.rt.block_on(c.call(req)).map_err(|e| e.to_string())? {
            Response::Error { message } => Err(message),
            r => Ok(r),
        }
    }

    fn query(&self, c: &mut Client, ns: &str, term: String) -> Vec<RecordView> {
        match self.call(c, Request::Query { ns: ns.into(), terms: vec![term], at: None }) {
            Ok(Response::Records { records }) => records,
            _ => Vec::new(),
        }
    }

    /// Every library on this device, `me` first.
    pub fn libraries(&self) -> Result<Vec<String>, String> {
        let mut c = self.client()?;
        let mut names = match self.call(&mut c, Request::Namespaces)? {
            Response::Names { names } => names,
            _ => Vec::new(),
        };
        names.retain(|n| n != ME && !n.starts_with("ch-"));
        names.sort_by_key(|n| n.to_lowercase());
        names.insert(0, ME.into());
        Ok(names)
    }

    /// Whether this device may add to library `ns`.
    pub fn writable(&self, ns: &str) -> bool {
        let Ok(mut c) = self.client() else { return false };
        match self.call(&mut c, Request::NsInfo { ns: ns.into() }) {
            Ok(Response::Namespace(v)) => v.writers.iter().any(|(w, r)| *w == v.own_writer && r.iter().any(|x| x == "write")),
            _ => false,
        }
    }

    /// Every picture and video in `libraries`, newest first.
    pub fn photos(&self, libraries: &[String]) -> Result<Vec<Photo>, String> {
        let mut c = self.client()?;
        let mut out: Vec<Photo> = Vec::new();
        for ns in libraries {
            if let Err(e) = self.move_old_albums(&mut c, ns) {
                eprintln!("vork-photos: {ns}: moving albums: {e}");
            }
            // Image and video types (ADR-0025), and the words used before.
            for term in ["type^=image/", "type^=video/", "type=image", "type=photo"] {
                out.extend(self.query(&mut c, ns, term.into()).iter().filter(|r| !r.blocks.is_empty()).map(|r| Photo::from_record(ns, r)));
            }
        }
        out.sort_by(|a, b| b.when().cmp(&a.when()).then(a.id.cmp(&b.id)));
        out.dedup_by(|a, b| a.id == b.id);
        Ok(out)
    }

    /// One photo, by where it is: a single record read (a contact's chosen
    /// profile photo, say). `None` when there's no such record.
    pub fn photo(&self, ns: &str, id: &str) -> Result<Option<Photo>, String> {
        let mut c = self.client()?;
        match self.call(&mut c, Request::RecordGet { ns: ns.into(), id: id.into() })? {
            Response::Records { records } => Ok(records.first().map(|r| Photo::from_record(ns, r))),
            other => Err(format!("unexpected answer: {other:?}")),
        }
    }

    /// The bytes of a photo's block for `role` (`thumb`, `preview`), at most `max`.
    pub fn image(&self, photo: &Photo, role: &str, max: u64) -> Option<Vec<u8>> {
        self.read(&photo.ns, photo.block(role)?, max)
    }

    /// The bytes of block `cap` of a record in `ns`, if at most `max`.
    pub fn read(&self, ns: &str, cap: &str, max: u64) -> Option<Vec<u8>> {
        let size: u64 = cap.rsplit(':').next()?.parse().ok()?;
        if size > max {
            return None;
        }
        let mut c = self.client().ok()?;
        match self.call(&mut c, Request::ReadRange { cap: cap.into(), ns: Some(ns.into()), offset: 0, len: size, wait_ms: 30_000 }) {
            Ok(Response::Range { data }) => Some(data),
            _ => None,
        }
    }

    /// Bytes `offset..offset + len` of block `cap` of a record in `ns`
    /// (clamped to its end), fetching what isn't here: a video played as it
    /// comes. None if it can't be read now.
    pub fn read_range(&self, ns: &str, cap: &str, offset: u64, len: u64) -> Option<Vec<u8>> {
        let mut c = self.client().ok()?;
        match self.call(&mut c, Request::ReadRange { cap: cap.into(), ns: Some(ns.into()), offset, len, wait_ms: 30_000 }) {
            Ok(Response::Range { data }) => Some(data),
            _ => None,
        }
    }

    /// A video taken here, into library `ns`, as [`Library::import`] a
    /// picture, but never whole in memory: its content is written a piece at
    /// a time. `mime` is its type as the phone knows it; `thumb` and
    /// `preview` are frames of it as JPEG (the phone makes them: no ffmpeg
    /// there), if any. Its record ID.
    pub fn import_video(&self, ns: &str, mut file: std::fs::File, path: &str, mtime_ms: i64, mime: &str, thumb: Option<Vec<u8>>, preview: Option<Vec<u8>>) -> Result<String, String> {
        use std::io::Read;
        use vork_extract::{extract, marker, MARKER};
        let size = file.metadata().map_err(|e| e.to_string())?.len();
        let name = path.rsplit('/').next().unwrap_or(path).to_string();
        let found = extract(&mut file, size, Some(&name));
        let mut attrs = found.attrs.clone();
        let mime = attrs
            .iter()
            .find(|(k, _)| k == "mime")
            .and_then(|(_, v)| if let AttrValue::Str(m) = v { Some(m.clone()) } else { None })
            .filter(|m| m.starts_with("video/"))
            .unwrap_or_else(|| if mime.starts_with("video/") { mime.to_string() } else { "video/mp4".into() });
        attrs.retain(|(k, _)| k != "type");
        attrs.push(("type".into(), AttrValue::Str(mime)));
        attrs.push(("path".into(), AttrValue::Str(path.into())));
        attrs.push(("mtime".into(), AttrValue::Int(mtime_ms)));
        let mut c = self.client()?;
        let id = match self.call(&mut c, Request::RecordCreate { ns: ns.into(), attrs, data: None })? {
            Response::Records { records } => records.first().map(|r| r.id.clone()).ok_or("nothing made")?,
            other => return Err(format!("unexpected answer: {other:?}")),
        };
        // The content, a piece at a time.
        let session = match self.call(&mut c, Request::WriteBegin { ns: ns.into(), id: id.clone(), truncate: true })? {
            Response::Session { session, .. } => session,
            other => return Err(format!("unexpected answer: {other:?}")),
        };
        use std::io::{Seek, SeekFrom};
        file.seek(SeekFrom::Start(0)).map_err(|e| e.to_string())?;
        let mut piece = vec![0u8; 4 << 20];
        let mut offset = 0u64;
        loop {
            let n = file.read(&mut piece).map_err(|e| e.to_string())?;
            if n == 0 {
                break;
            }
            if let Err(e) = self.call(&mut c, Request::WriteAt { session, offset, data: piece[..n].to_vec() }) {
                let _ = self.call(&mut c, Request::WriteAbort { session });
                return Err(e);
            }
            offset += n as u64;
        }
        let content = match self.call(&mut c, Request::WriteCommit { session, attrs: vec![("mtime".into(), AttrValue::Int(mtime_ms))] })? {
            Response::Records { records } => records.first().and_then(|r| r.blocks.first().cloned()).ok_or("no content stored")?,
            other => return Err(format!("unexpected answer: {other:?}")),
        };
        // Its frames as thumbnails (ADR-0026), and marked described.
        let mut set = vec![(MARKER.to_string(), AttrValue::Str(marker(&content)))];
        let mut blocks = vec![content];
        if let (Some(thumb), Some(preview)) = (thumb, preview) {
            for data in [thumb, preview] {
                match self.call(&mut c, Request::Put { data, public: false, compress: false, publish: false, record: None })? {
                    Response::Put { cap } => blocks.push(cap),
                    other => return Err(format!("unexpected answer: {other:?}")),
                }
            }
            set.push(("block:thumb".into(), AttrValue::Int(1)));
            set.push(("block:preview".into(), AttrValue::Int(2)));
        }
        self.call(&mut c, Request::Transaction { ns: ns.into(), steps: vec![TxStep::Set { id: id.clone(), attrs: set, unset: vec![], data: None, blocks: Some(blocks) }] })?;
        Ok(id)
    }

    /// A picture taken here, into library `ns` (a phone's camera roll, as
    /// Immich backs one up): described at once, as the extractor would
    /// (ADR-0023), with its thumbnails (ADR-0026), so every device shows it
    /// without waiting for one. `path` is where it was (`DCIM/Camera/…`),
    /// `mtime_ms` when it last changed there. Its record ID.
    pub fn import(&self, ns: &str, bytes: Vec<u8>, path: &str, mtime_ms: i64) -> Result<String, String> {
        use vork_extract::{extract, marker, thumbnails, MARKER};
        let name = path.rsplit('/').next().unwrap_or(path).to_string();
        let found = extract(&mut std::io::Cursor::new(&bytes), bytes.len() as u64, Some(&name));
        let orientation = found.attrs.iter().find_map(|(k, v)| match (k.as_str(), v) {
            ("exif.orientation", AttrValue::Int(o)) => Some(*o),
            _ => None,
        });
        let small = thumbnails(&bytes, orientation);
        let mut attrs = found.attrs.clone();
        let mime = attrs.iter().find(|(k, _)| k == "mime").and_then(|(_, v)| if let AttrValue::Str(m) = v { Some(m.clone()) } else { None });
        attrs.push(("type".into(), AttrValue::Str(mime.unwrap_or_else(|| "image/jpeg".into()))));
        attrs.push(("path".into(), AttrValue::Str(path.into())));
        attrs.push(("size".into(), AttrValue::Int(bytes.len() as i64)));
        attrs.push(("mtime".into(), AttrValue::Int(mtime_ms)));
        let mut c = self.client()?;
        let mut put = |data: Vec<u8>| match self.call(&mut c, Request::Put { data, public: false, compress: false, publish: false, record: None })? {
            Response::Put { cap } => Ok::<String, String>(cap),
            other => Err(format!("unexpected answer: {other:?}")),
        };
        let mut blocks = vec![put(bytes)?];
        attrs.push((MARKER.into(), AttrValue::Str(marker(&blocks[0]))));
        if let Some((thumb, preview)) = small {
            blocks.push(put(thumb)?);
            blocks.push(put(preview)?);
            attrs.push(("block:thumb".into(), AttrValue::Int(1)));
            attrs.push(("block:preview".into(), AttrValue::Int(2)));
        }
        // The record, then its content by reference (a new record can't name blocks).
        let id = match self.call(&mut c, Request::RecordCreate { ns: ns.into(), attrs, data: None })? {
            Response::Records { records } => records.first().map(|r| r.id.clone()).ok_or("nothing made")?,
            other => return Err(format!("unexpected answer: {other:?}")),
        };
        self.call(&mut c, Request::Transaction { ns: ns.into(), steps: vec![TxStep::Set { id: id.clone(), attrs: vec![], unset: vec![], data: None, blocks: Some(blocks) }] })?;
        Ok(id)
    }

    /// The albums in `libraries`, by name.
    pub fn albums(&self, libraries: &[String]) -> Vec<Album> {
        self.photos(libraries).map(|p| albums_of(&p)).unwrap_or_default()
    }

    /// Albums kept as records (before 2026-11-05) moved onto their photos:
    /// each photo's `album:<id>` keys become names in `album`, an album's
    /// cover the photo's `cover-of`, and the album records go. Only where
    /// this device may write; nothing to do once moved.
    fn move_old_albums(&self, c: &mut Client, ns: &str) -> Result<(), String> {
        let old = self.query(c, ns, format!("type={OLD_ALBUM_TYPE}"));
        if old.is_empty() || !self.writable(ns) {
            return Ok(());
        }
        let text = |r: &RecordView, k: &str| r.attrs.iter().find(|(key, _)| key == k).and_then(|(_, v)| if let AttrValue::Str(s) = v { Some(s.clone()) } else { None });
        let named: HashMap<String, String> = old.iter().map(|r| (r.id.clone(), text(r, "name").unwrap_or_else(|| "Untitled album".into()))).collect();
        let mut covers: HashMap<String, Vec<String>> = HashMap::new();
        for r in &old {
            if let Some(photo) = text(r, "cover") {
                covers.entry(photo).or_default().push(named[&r.id].clone());
            }
        }
        let mut steps = Vec::new();
        for r in self.query(c, ns, "has:type".into()) {
            let keys: Vec<(String, String)> = r.attrs.iter().filter_map(|(k, v)| Some((k.strip_prefix("album:")?.to_string(), if let AttrValue::Str(s) = v { s.clone() } else { String::new() }))).collect();
            let cover = covers.get(&r.id);
            if keys.is_empty() && cover.is_none() {
                continue;
            }
            let p = Photo::from_record(ns, &r);
            let mut albums = p.albums();
            for (id, hint) in &keys {
                let name = named.get(id).cloned().unwrap_or_else(|| hint.clone());
                if !name.trim().is_empty() && !albums.iter().any(|a| a.eq_ignore_ascii_case(&name)) {
                    albums.push(name);
                }
            }
            let mut attrs = Vec::new();
            if let Some(v) = names_value(&albums) {
                attrs.push((ALBUM.to_string(), v));
            }
            if let Some(names) = cover {
                let mut of = p.cover_of();
                of.extend(names.iter().cloned());
                if let Some(v) = names_value(&of) {
                    attrs.push((COVER_OF.to_string(), v));
                }
            }
            steps.push(TxStep::Set { id: r.id.clone(), attrs, unset: keys.iter().map(|(id, _)| format!("album:{id}")).collect(), data: None, blocks: None });
        }
        steps.extend(old.iter().map(|r| TxStep::Delete { id: r.id.clone() }));
        self.call(c, Request::Transaction { ns: ns.into(), steps })?;
        eprintln!("vork-photos: {ns}: {} album(s) moved onto their photos", old.len());
        Ok(())
    }

    /// The people (contacts) in `libraries`, by name.
    pub fn people(&self, libraries: &[String]) -> Vec<Person> {
        let Ok(mut c) = self.client() else { return Vec::new() };
        let mut out: Vec<Person> = Vec::new();
        for ns in libraries {
            for term in types::terms(types::PERSON) {
                for r in self.query(&mut c, ns, term) {
                    let get = |k: &str| r.attrs.iter().find(|(key, _)| key == k).and_then(|(_, v)| if let AttrValue::Str(s) = v { Some(s.clone()) } else { None });
                    let full = [get("given"), get("family")].into_iter().flatten().collect::<Vec<_>>().join(" ");
                    let name = [get("name"), Some(full)].into_iter().flatten().find(|s| !s.trim().is_empty()).unwrap_or_else(|| "No name".into());
                    let face = r.attrs.iter().find(|(k, _)| k == "photo.face").and_then(|(_, v)| Face::of(v));
                    let picture = r.blocks.first().filter(|cap| !cap.ends_with(":0")).cloned();
                    out.push(Person { ns: ns.clone(), id: r.id.clone(), name, photo: get("photo"), face, picture });
                }
            }
        }
        out.sort_by_key(|p| p.name.to_lowercase());
        out
    }

    fn set(&self, ns: &str, id: &str, attrs: Vec<(String, AttrValue)>, unset: Vec<String>) -> Result<(), String> {
        let mut c = self.client()?;
        self.call(&mut c, Request::RecordSet { ns: ns.into(), id: id.into(), attrs, unset, data: None }).map(|_| ())
    }

    /// A crash or trouble report to vØrk storage (ADR-0036), which keeps it for the
    /// user's crash library.
    pub fn crash_report(&self, kind: &str, source: &str, text: &str) -> Result<(), String> {
        let mut c = self.client()?;
        self.call(&mut c, Request::CrashReport { kind: kind.into(), source: source.into(), text: text.into() }).map(|_| ())
    }

    pub fn set_favorite(&self, p: &Photo, on: bool) -> Result<(), String> {
        if on {
            self.set(&p.ns, &p.id, vec![("favorite".into(), AttrValue::Bool(true))], vec![])
        } else {
            self.set(&p.ns, &p.id, vec![], vec!["favorite".into()])
        }
    }

    /// Tags (or untags) a person on a photo: `person:<contact id> = name`.
    pub fn tag_person(&self, p: &Photo, person: &Person, on: bool) -> Result<(), String> {
        let key = format!("person:{}", person.id);
        if on {
            self.set(&p.ns, &p.id, vec![(key, AttrValue::Str(person.name.clone()))], vec![])
        } else {
            self.set(&p.ns, &p.id, vec![], vec![key])
        }
    }

    /// A photo's names in `key` as its record says now (not as it was read).
    fn names_now(&self, c: &mut Client, ns: &str, id: &str, key: &str) -> Result<Vec<String>, String> {
        match self.call(c, Request::RecordGet { ns: ns.into(), id: id.into() })? {
            Response::Records { records } => Ok(records.first().map(|r| names(r.attrs.iter().find(|(k, _)| k == key).map(|(_, v)| v))).unwrap_or_default()),
            other => Err(format!("unexpected answer: {other:?}")),
        }
    }

    /// Changes the names in a photo's `key`: `change` gets them as they are now.
    fn change_names(&self, ns: &str, id: &str, key: &str, change: impl FnOnce(&mut Vec<String>)) -> Result<(), String> {
        let mut c = self.client()?;
        let mut names = self.names_now(&mut c, ns, id, key)?;
        let before = names.clone();
        change(&mut names);
        if names == before {
            return Ok(());
        }
        let (attrs, unset) = match names_value(&names) {
            Some(v) => (vec![(key.to_string(), v)], vec![]),
            None => (vec![], vec![key.to_string()]),
        };
        self.call(&mut c, Request::RecordSet { ns: ns.into(), id: id.into(), attrs, unset, data: None }).map(|_| ())
    }

    /// Puts a photo in album `name` (or takes it out). A new name is a new album.
    pub fn file_in_album(&self, p: &Photo, name: &str, on: bool) -> Result<(), String> {
        let name = name.trim();
        if name.is_empty() {
            return Err("an album needs a name".into());
        }
        self.change_names(&p.ns, &p.id, ALBUM, |names| {
            names.retain(|n| !n.eq_ignore_ascii_case(name));
            if on {
                names.push(name.to_string());
            }
        })?;
        if !on {
            self.change_names(&p.ns, &p.id, COVER_OF, |names| names.retain(|n| !n.eq_ignore_ascii_case(name)))?;
        }
        Ok(())
    }

    /// Makes `p` album `name`'s cover, in place of the one in `libraries` that was.
    pub fn set_cover(&self, libraries: &[String], name: &str, p: &Photo) -> Result<(), String> {
        for q in self.in_album(libraries, name, COVER_OF)?.iter().filter(|q| (&q.ns, &q.id) != (&p.ns, &p.id)) {
            self.change_names(&q.ns, &q.id, COVER_OF, |names| names.retain(|n| !n.eq_ignore_ascii_case(name)))?;
        }
        self.change_names(&p.ns, &p.id, COVER_OF, |names| {
            if !names.iter().any(|n| n.eq_ignore_ascii_case(name)) {
                names.push(name.to_string());
            }
        })
    }

    /// Renames album `from` to `to` on every photo in it in `libraries`.
    pub fn rename_album(&self, libraries: &[String], from: &str, to: &str) -> Result<(), String> {
        let to = to.trim();
        if to.is_empty() {
            return Err("an album needs a name".into());
        }
        for key in [ALBUM, COVER_OF] {
            for p in self.in_album(libraries, from, key)? {
                self.change_names(&p.ns, &p.id, key, |names| {
                    names.retain(|n| !n.eq_ignore_ascii_case(from) && !n.eq_ignore_ascii_case(to));
                    names.push(to.to_string());
                })?;
            }
        }
        Ok(())
    }

    /// Moves a photo into library `to`: a record there with what its record
    /// says now and the same content (by reference: nothing is copied or
    /// encrypted again), and it leaves the library it was in. Its ID there.
    pub fn move_photo(&self, p: &Photo, to: &str) -> Result<String, String> {
        if p.ns == to {
            return Ok(p.id.clone());
        }
        if !self.writable(&p.ns) {
            return Err(format!("{} may not be changed here, so its photos can't leave it", p.ns));
        }
        let mut c = self.client()?;
        let r = match self.call(&mut c, Request::RecordGet { ns: p.ns.clone(), id: p.id.clone() })? {
            Response::Records { records } => records.into_iter().next().ok_or("the photo is gone")?,
            other => return Err(format!("unexpected answer: {other:?}")),
        };
        let id = match self.call(&mut c, Request::RecordCreate { ns: to.into(), attrs: r.attrs, data: None })? {
            Response::Records { records } => records.first().map(|r| r.id.clone()).ok_or("nothing made")?,
            other => return Err(format!("unexpected answer: {other:?}")),
        };
        self.call(&mut c, Request::Transaction { ns: to.into(), steps: vec![TxStep::Set { id: id.clone(), attrs: vec![], unset: vec![], data: None, blocks: Some(r.blocks) }] })?;
        self.call(&mut c, Request::RecordDelete { ns: p.ns.clone(), id: p.id.clone() })?;
        Ok(id)
    }

    /// Deletes a photo from its library, on every device that holds it. Its
    /// content goes once no record refers to it.
    pub fn delete_photo(&self, p: &Photo) -> Result<(), String> {
        if !self.writable(&p.ns) {
            return Err(format!("{} may not be changed here, so its photos can't be deleted", p.ns));
        }
        let mut c = self.client()?;
        self.call(&mut c, Request::RecordDelete { ns: p.ns.clone(), id: p.id.clone() }).map(|_| ())
    }

    /// Moves album `name` into library `to`: every photo of it in
    /// `libraries` that's elsewhere ([`Library::move_photo`]). How many moved.
    pub fn move_album(&self, libraries: &[String], name: &str, to: &str) -> Result<usize, String> {
        if !self.writable(to) {
            return Err(format!("Photos may not add to {to}"));
        }
        let mut moved = 0;
        for p in self.in_album(libraries, name, ALBUM)?.iter().filter(|p| p.ns != to) {
            self.move_photo(p, to)?;
            moved += 1;
        }
        Ok(moved)
    }

    /// The records in `libraries` whose `key` names album `name` (in any case).
    fn in_album(&self, libraries: &[String], name: &str, key: &str) -> Result<Vec<Photo>, String> {
        let mut c = self.client()?;
        let mut out = Vec::new();
        for ns in libraries {
            for r in self.query(&mut c, ns, format!("has:{key}")) {
                let p = Photo::from_record(ns, &r);
                if names(p.attrs.get(key)).iter().any(|n| n.eq_ignore_ascii_case(name)) {
                    out.push(p);
                }
            }
        }
        Ok(out)
    }

    fn create(&self, ns: &str, attrs: Vec<(String, AttrValue)>) -> Result<String, String> {
        let mut c = self.client()?;
        match self.call(&mut c, Request::RecordCreate { ns: ns.into(), attrs, data: None })? {
            Response::Records { records } => records.first().map(|r| r.id.clone()).ok_or_else(|| "nothing made".into()),
            other => Err(format!("unexpected answer: {other:?}")),
        }
    }

    /// The photos in `libraries` tagged with person `id`.
    fn tagged(&self, libraries: &[String], id: &str) -> Result<Vec<Photo>, String> {
        let mut c = self.client()?;
        Ok(libraries.iter().flat_map(|ns| self.query(&mut c, ns, format!("has:person:{id}")).into_iter().map(|r| Photo::from_record(ns, &r)).collect::<Vec<_>>()).collect())
    }

    /// Changes photos, 200 to a transaction in each library.
    fn change_photos(&self, steps: Vec<(String, TxStep)>) -> Result<(), String> {
        let mut by: BTreeMap<String, Vec<TxStep>> = BTreeMap::new();
        for (ns, step) in steps {
            by.entry(ns).or_default().push(step);
        }
        let mut c = self.client()?;
        for (ns, list) in by {
            for chunk in list.chunks(200) {
                self.call(&mut c, Request::Transaction { ns: ns.clone(), steps: chunk.to_vec() })?;
            }
        }
        Ok(())
    }

    /// Gives person `p` a name: their record (a contact's given and family
    /// names, else its `name`), and the name their photos in `libraries`
    /// give them.
    pub fn rename_person(&self, libraries: &[String], p: &Person, name: &str) -> Result<(), String> {
        let name = name.trim();
        if name.is_empty() {
            return Err("a person needs a name".into());
        }
        if !self.writable(&p.ns) {
            return Err(format!("{} may not be changed here", p.ns));
        }
        let mut c = self.client()?;
        let record = match self.call(&mut c, Request::RecordGet { ns: p.ns.clone(), id: p.id.clone() })? {
            Response::Records { records } => records.into_iter().next().ok_or_else(|| format!("no person {}", p.id))?,
            other => return Err(format!("unexpected answer: {other:?}")),
        };
        let has = |k: &str| record.attrs.iter().any(|(key, _)| key == k);
        if has("given") || has("family") {
            // A contact (vork-contacts): the last word its family name.
            let (given, family) = match name.rsplit_once(' ') {
                Some((g, f)) => (g.trim(), Some(f)),
                None => (name, None),
            };
            let mut attrs = vec![("given".to_string(), AttrValue::Str(given.into()))];
            let mut unset = vec!["name".to_string()];
            match family {
                Some(f) => attrs.push(("family".into(), AttrValue::Str(f.into()))),
                None => unset.push("family".into()),
            }
            self.set(&p.ns, &p.id, attrs, unset.into_iter().filter(|k| has(k)).collect())?;
        } else {
            self.set(&p.ns, &p.id, vec![("name".into(), AttrValue::Str(name.into()))], vec![])?;
        }
        let key = format!("person:{}", p.id);
        let steps = self
            .tagged(libraries, &p.id)?
            .into_iter()
            .filter(|ph| self.writable(&ph.ns))
            .map(|ph| (ph.ns.clone(), TxStep::Set { id: ph.id, attrs: vec![(key.clone(), AttrValue::Str(name.into()))], unset: vec![], data: None, blocks: None }))
            .collect();
        self.change_photos(steps)
    }

    /// Person `from` is `into`: their photos in `libraries` are tagged with
    /// `into` instead (their face there too), and `from`'s record goes.
    /// How many photos changed.
    pub fn merge_person(&self, libraries: &[String], from: &Person, into: &Person) -> Result<usize, String> {
        if from.id == into.id {
            return Ok(0);
        }
        let (from_key, from_face) = (format!("person:{}", from.id), format!("face:{}", from.id));
        let (into_key, into_face) = (format!("person:{}", into.id), format!("face:{}", into.id));
        let mut steps = Vec::new();
        for ph in self.tagged(libraries, &from.id)? {
            if !self.writable(&ph.ns) {
                continue;
            }
            let mut attrs = Vec::new();
            if !ph.attrs.contains_key(&into_key) {
                attrs.push((into_key.clone(), AttrValue::Str(into.name.clone())));
                if let Some(face) = ph.attrs.get(&from_face) {
                    attrs.push((into_face.clone(), face.clone()));
                }
            }
            let unset = [from_key.clone(), from_face.clone()].into_iter().filter(|k| ph.attrs.contains_key(k)).collect();
            steps.push((ph.ns.clone(), TxStep::Set { id: ph.id, attrs, unset, data: None, blocks: None }));
        }
        let changed = steps.len();
        self.change_photos(steps)?;
        // Their profile picture, if `into` has none.
        if into.photo.is_none() && self.writable(&into.ns) {
            if let (Some(photo), Some(face)) = (&from.photo, from.face) {
                let face = AttrValue::List(face.0.iter().map(|v| AttrValue::Float(*v)).collect());
                let _ = self.set(&into.ns, &into.id, vec![("photo".into(), AttrValue::Str(photo.clone())), ("photo.face".into(), face)], vec![]);
            }
        }
        if self.writable(&from.ns) {
            let mut c = self.client()?;
            self.call(&mut c, Request::RecordDelete { ns: from.ns.clone(), id: from.id.clone() })?;
        }
        Ok(changed)
    }

    /// A new contact in the user's address book (`me`), for tagging someone
    /// not there yet (ADR-0024).
    pub fn new_person(&self, name: &str) -> Result<Person, String> {
        let id = self.create(ME, vec![("type".into(), AttrValue::Str(types::PERSON.into())), ("name".into(), AttrValue::Str(name.into()))])?;
        Ok(Person { ns: ME.into(), id, name: name.into(), photo: None, face: None, picture: None })
    }

    /// Each library's change count: a front end reloads when these differ.
    pub fn change_counts(&self, libraries: &[String]) -> HashMap<String, u64> {
        let Ok(mut c) = self.client() else { return HashMap::new() };
        libraries
            .iter()
            .filter_map(|ns| match self.rt.block_on(c.call(Request::Watch { ns: ns.clone(), since: 0, timeout_ms: 0 })) {
                Ok(Response::Changed { count }) => Some((ns.clone(), count)),
                _ => None,
            })
            .collect()
    }

    /// Waits until one of the libraries in `known` (with their change counts)
    /// changes, for at most `timeout`: whether one did, its count in `known`
    /// brought up to date. vorkd answers the moment a change comes, so a
    /// front end waiting on this (on a thread, with a `Library` of its own)
    /// shows new photos at once instead of asking every few seconds.
    pub fn wait_change(&self, known: &mut HashMap<String, u64>, timeout: std::time::Duration) -> bool {
        let watches: Vec<_> = known.iter().filter_map(|(ns, n)| self.client().ok().map(|c| (c, ns.clone(), *n))).collect();
        if watches.is_empty() {
            std::thread::sleep(timeout.min(std::time::Duration::from_secs(5)));
            return false;
        }
        match self.rt.block_on(libvork::watch_any(watches, timeout)) {
            Ok(Some((ns, count))) => {
                known.insert(ns, count);
                // Changes come in bursts (a sync merging many): a second
                // more, then every count as it is, so one reload takes them all.
                std::thread::sleep(std::time::Duration::from_secs(1));
                let libraries: Vec<String> = known.keys().cloned().collect();
                known.extend(self.change_counts(&libraries));
                true
            }
            Ok(None) => false,
            // vorkd away (restarting): not at once again.
            Err(_) => {
                std::thread::sleep(std::time::Duration::from_secs(5));
                false
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn photo(attrs: &[(&str, AttrValue)], blocks: usize) -> Photo {
        Photo { ns: "photos".into(), id: "0123456789abcdef".into(), attrs: attrs.iter().map(|(k, v)| (k.to_string(), v.clone())).collect(), blocks: (0..blocks).map(|i| format!("cap{i}")).collect() }
    }

    #[test]
    fn blocks_by_role() {
        let p = photo(&[("block:thumb", AttrValue::Int(1)), ("block:preview", AttrValue::Int(2))], 3);
        assert_eq!(p.block("thumb").unwrap(), "cap1");
        assert_eq!(p.block("preview").unwrap(), "cap2");
        assert!(p.has_thumb());
        // Content replaced: the roles point past the list, the content is shown.
        let p = photo(&[("block:thumb", AttrValue::Int(1))], 1);
        assert_eq!(p.block("thumb").unwrap(), "cap0");
        assert!(!p.has_thumb());
    }

    #[test]
    fn videos() {
        let s = |v: &str| AttrValue::Str(v.into());
        // A frame of it: shown; none: no picture (its content is a video).
        let v = photo(&[("type", s("video/mp4")), ("duration", AttrValue::Int(83)), ("block:thumb", AttrValue::Int(1)), ("block:preview", AttrValue::Int(2))], 3);
        assert!(v.is_video());
        assert_eq!(v.duration(), Some(83));
        assert_eq!(v.block("thumb").unwrap(), "cap1");
        let v = photo(&[("type", s("video/mp4"))], 1);
        assert_eq!(v.block("thumb"), None);
        assert_eq!(v.block("preview"), None);
        assert!(!photo(&[("type", s("image/jpeg"))], 1).is_video());
    }

    #[test]
    fn dates_refs_and_details() {
        let p = photo(&[("taken", AttrValue::Str("2023-04-09T11:53:13".into())), ("album", AttrValue::List(vec![AttrValue::Str("Prangli".into()), AttrValue::Str("Suvi".into())])), ("person:bb", AttrValue::Str("Ema".into())), ("favorite", AttrValue::Bool(true)), ("exif.fnumber", AttrValue::Str("1.8".into()))], 1);
        assert_eq!(p.month(), "2023-04");
        assert_eq!(p.albums(), ["Prangli", "Suvi"]);
        assert_eq!(p.people(), [("bb".to_string(), "Ema".to_string())]);
        assert!(p.favorite());
        assert!(p.details().iter().any(|(k, v)| k == "Exposure" && v == "f/1.8"));
        let q = photo(&[("mtime", AttrValue::Int(1_759_842_332_000))], 1);
        assert_eq!(q.when(), "2025-10-07T13:05:32");
    }

    #[test]
    fn faces() {
        let s = |v: &str| AttrValue::Str(v.into());
        let f = |v: &[f64]| AttrValue::List(v.iter().map(|x| AttrValue::Float(*x)).collect());
        let p = photo(&[("person:aa", s("Kadri")), ("face:aa", f(&[0.4, 0.2, 0.5, 0.4])), ("face:bb", f(&[0.5, 0.2, 0.4, 0.4])), ("face:cc", s("x"))], 1);
        assert_eq!(p.faces(), [("aa".to_string(), Face([0.4, 0.2, 0.5, 0.4]))], "a box that isn't one is left out");
        // 100 × 200 pixels of a 1000 × 1000 picture: a square of 400 (twice the margin) around its middle.
        let (l, t, side) = Face([0.4, 0.2, 0.5, 0.4]).square(1000.0, 1000.0, 1.0);
        assert_eq!((l.round(), t.round(), side.round()), (250.0, 100.0, 400.0));
        // At an edge: kept inside the picture.
        let (l, t, _) = Face([0.0, 0.0, 0.1, 0.1]).square(1000.0, 500.0, 1.0);
        assert_eq!((l, t), (0.0, 0.0));
    }

    #[test]
    fn albums_from_photos() {
        let mut a = photo(&[("album", AttrValue::Str("Prangli".into()))], 1);
        a.id = "a".into();
        let mut b = photo(&[("album", AttrValue::List(vec![AttrValue::Str("prangli".into()), AttrValue::Str("Suvi".into())])), ("cover-of", AttrValue::Str("Prangli".into()))], 1);
        b.id = "b".into();
        let albums = albums_of(&[a, b]);
        assert_eq!(albums.iter().map(|a| (a.name.as_str(), a.count)).collect::<Vec<_>>(), [("Prangli", 2), ("Suvi", 1)], "one name in any case is one album");
        assert_eq!(albums[0].cover, Some(("photos".to_string(), "b".to_string())));
        assert_eq!(names_value(&[]), None);
        assert_eq!(names_value(&["x".into()]), Some(AttrValue::Str("x".into())));
    }
}
