//! vØrk Photos for Android: the photos core to Kotlin through JNI
//! (`org.vork.photos.Core`), answers as JSON (Kotlin parses them with
//! org.json). The same core as the GTK and Haiku front ends.
//!
//! vorkd's socket is in the vØrk storage app's files, out of this app's reach:
//! every connection comes from the vØrk storage app's access service, asked
//! through `org.vork.photos.VorkStorage.connect()` (a descriptor, or -1).

use std::cell::RefCell;
use std::collections::HashMap;
use std::os::fd::FromRawFd;
use std::sync::OnceLock;

use jni::objects::{GlobalRef, JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use libvork::AttrValue;
use vork_photos_core::views::{Group, GroupOp, GroupSpec, GroupWait, Groups, Op, Page, Spec, Wait};
use vork_photos_core::{Library, Person, Photo};
use serde_json::{json, Value};

static VM: OnceLock<(JavaVM, GlobalRef)> = OnceLock::new();

thread_local! {
    /// A core per thread (each with its own small runtime).
    static LIB: RefCell<Option<Library>> = const { RefCell::new(None) };
}

/// A connection from the access service, through Kotlin.
fn connect() -> Result<std::os::unix::net::UnixStream, String> {
    let (vm, class) = VM.get().ok_or("not set up")?;
    let mut env = vm.attach_current_thread().map_err(|e| e.to_string())?;
    let class: &JClass = class.as_obj().into();
    let fd = env.call_static_method(class, "connect", "()I", &[]).and_then(|v| v.i()).map_err(|e| e.to_string())?;
    if fd < 0 {
        return Err("vØrk storage hasn't let this app in, or isn't running".into());
    }
    // SAFETY: the descriptor was detached from its ParcelFileDescriptor for us.
    Ok(unsafe { std::os::unix::net::UnixStream::from_raw_fd(fd) })
}

fn with<T>(f: impl FnOnce(&Library) -> T) -> T {
    LIB.with(|l| {
        let mut l = l.borrow_mut();
        f(l.get_or_insert_with(|| Library::with_connector(Box::new(connect))))
    })
}

fn arg(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn out(env: &mut JNIEnv, s: impl Into<String>) -> jstring {
    env.new_string(s.into()).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

fn list(env: &mut JNIEnv, s: &JString) -> Vec<String> {
    serde_json::from_str(&arg(env, s)).unwrap_or_default()
}

fn photo_json(p: &Photo) -> Value {
    let geo = match p.attrs.get("geo") {
        Some(AttrValue::List(g)) => match g.as_slice() {
            [AttrValue::Float(lat), AttrValue::Float(lon)] => json!([lat, lon]),
            _ => Value::Null,
        },
        _ => Value::Null,
    };
    let thumb = p.has_thumb();
    json!({
        "ns": p.ns, "id": p.id, "when": p.when(), "title": p.title(), "favorite": p.favorite(),
        "thumb": if thumb { p.block("thumb").cloned() } else { None },
        "preview": if thumb { p.block("preview").cloned() } else { None },
        "original": p.blocks.first(),
        "type": p.text("type"),
        "video": p.is_video(), "duration": p.duration(),
        "details": p.details(), "geo": geo,
        "albums": p.albums(), "cover_of": p.cover_of(),
        "people": people_json(p),
    })
}

/// Who's in a photo: `[{id, name, face}]`, `face` their box on it
/// (`[x1, y1, x2, y2]`, fractions of the picture as shown) or null.
fn people_json(p: &Photo) -> Value {
    let faces: HashMap<String, vork_photos_core::Face> = p.faces().into_iter().collect();
    Value::Array(p.people().into_iter().map(|(id, name)| json!({ "face": faces.get(&id).map(|f| f.0), "id": id, "name": name })).collect())
}

fn person_json(p: &Person) -> Value {
    json!({ "ns": p.ns, "id": p.id, "name": p.name, "photo": p.photo, "face": p.face.map(|f| f.0), "picture": p.picture })
}

fn str_of(v: &Value, k: &str) -> String {
    v[k].as_str().unwrap_or_default().to_string()
}

/// A photo as the core needs it to change one: only where it is (`{ns, id}`).
fn photo_from(v: &Value) -> Photo {
    Photo { ns: str_of(v, "ns"), id: str_of(v, "id"), attrs: Default::default(), blocks: Vec::new() }
}

fn value(env: &mut JNIEnv, s: &JString) -> Value {
    serde_json::from_str(&arg(env, s)).unwrap_or_default()
}

/// Called once: the class whose static `connect()` gives connections.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_init<'l>(env: JNIEnv<'l>, _: JClass<'l>, storage: JClass<'l>) {
    if VM.get().is_some() {
        return;
    }
    if let (Ok(vm), Ok(class)) = (env.get_java_vm(), env.new_global_ref(storage)) {
        let _ = VM.set((vm, class));
    }
}

/// The libraries this app was let in to: `[{name, writable}]`, or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_libraries<'l>(mut env: JNIEnv<'l>, _: JClass<'l>) -> jstring {
    let r = with(|l| match l.libraries() {
        // The core always lists `me`; vorkd answers only for those the app may use.
        Ok(names) => Value::Array(
            names
                .iter()
                .filter(|n| *n != vork_photos_core::ME)
                .map(|n| json!({ "name": n, "writable": l.writable(n) }))
                .collect(),
        ),
        Err(e) => json!({ "error": e }),
    });
    out(&mut env, r.to_string())
}

/// Every picture in `libraries` (a JSON array), newest first, or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_photos<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>) -> jstring {
    let libraries = list(&mut env, &libraries);
    let r = with(|l| match l.photos(&libraries) {
        Ok(p) => Value::Array(p.iter().map(photo_json).collect()),
        Err(e) => json!({ "error": e }),
    });
    out(&mut env, r.to_string())
}

/// The photos of `libraries` kept as a list of this load's own, which
/// [`Java_org_vork_photos_Core_photosPage`] hands out in pages until
/// `photosEnd` (ADR-0040): `{"id": ID, "count": N}`, or `{"error": …}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_photosBegin<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>) -> jstring {
    let libraries = list(&mut env, &libraries);
    let r = with(|l| match l.photos(&libraries) {
        Ok(p) => {
            let (id, count) = PHOTO_PAGES.lock().unwrap().begin(p.iter().map(photo_json).collect());
            json!({ "id": id, "count": count })
        }
        Err(e) => json!({ "error": e }),
    });
    out(&mut env, r.to_string())
}

/// Photos `offset .. offset + limit` of list `id` (`photosBegin`'s), as a
/// JSON array; `{"error": …}` if it ended.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_photosPage<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, id: jlong, offset: jint, limit: jint) -> jstring {
    let page = PHOTO_PAGES.lock().unwrap().page(id as u64, offset.max(0) as usize, limit.max(0) as usize);
    let r = match page {
        Some(p) => Value::Array(p),
        None => json!({ "error": "the photo list ended" }),
    };
    out(&mut env, r.to_string())
}

/// Lets list `id` go (its pages were taken).
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_photosEnd<'l>(_: JNIEnv<'l>, _: JClass<'l>, id: jlong) {
    PHOTO_PAGES.lock().unwrap().end(id as u64);
}

/// The photo lists pages are taken from, one per load.
static PHOTO_PAGES: std::sync::Mutex<vork_photos_core::pages::Snapshots<Value>> =
    std::sync::Mutex::new(vork_photos_core::pages::Snapshots::new());

fn page_json(p: &Page) -> Value {
    json!({ "view": p.view, "version": p.version, "total": p.total, "start": p.start, "rows": p.rows.iter().map(photo_json).collect::<Vec<_>>() })
}

fn group_json(g: &Group) -> Value {
    json!({ "value": g.value, "count": g.count, "first": photo_json(&g.first) })
}

fn groups_json(g: &Groups) -> Value {
    json!({ "view": g.view, "version": g.version, "total": g.total, "start": g.start, "groups": g.groups.iter().map(group_json).collect::<Vec<_>>() })
}

/// A row view's spec as Kotlin gives it: `{"timeline":true}`, `{"album":["A","a"]}`, `{"person":"id"}` or `{"library":true}`.
fn spec_of(v: &Value) -> Result<Spec, String> {
    if v["timeline"].as_bool() == Some(true) {
        Ok(Spec::Timeline)
    } else if let Some(names) = v["album"].as_array() {
        Ok(Spec::Album(names.iter().filter_map(|n| n.as_str().map(String::from)).collect()))
    } else if let Some(id) = v["person"].as_str() {
        Ok(Spec::Person(id.to_string()))
    } else if v["library"].as_bool() == Some(true) {
        Ok(Spec::Library)
    } else {
        Err("unknown view spec".into())
    }
}

/// A group view's spec: only "days", "albums" and "people".
fn group_spec_of(s: &str) -> Result<GroupSpec, String> {
    match s {
        "days" => Ok(GroupSpec::Days),
        "albums" => Ok(GroupSpec::Albums),
        "people" => Ok(GroupSpec::People),
        _ => Err("unknown group spec".into()),
    }
}

fn wait_json(w: Result<Wait, String>) -> Value {
    match w {
        Ok(Wait::Ops { version, total, ops }) => {
            let ops: Vec<Value> = ops
                .iter()
                .map(|o| match o {
                    Op::Insert { pos, photo } => json!({ "op": "insert", "pos": pos, "row": photo.as_ref().map(photo_json) }),
                    Op::Remove { pos } => json!({ "op": "remove", "pos": pos, "row": null }),
                    Op::Update { pos, photo } => json!({ "op": "update", "pos": pos, "row": photo.as_ref().map(photo_json) }),
                })
                .collect();
            json!({ "version": version, "total": total, "ops": ops })
        }
        Ok(Wait::Reset(p)) => json!({ "reset": page_json(&p) }),
        Err(e) => json!({ "error": e }),
    }
}

fn group_wait_json(w: Result<GroupWait, String>) -> Value {
    match w {
        Ok(GroupWait::Ops { version, total, ops }) => {
            let ops: Vec<Value> = ops
                .iter()
                .map(|o| match o {
                    GroupOp::Upsert { pos, group } => json!({ "op": "upsert", "pos": pos, "group": group_json(group) }),
                    GroupOp::Remove { pos } => json!({ "op": "remove", "pos": pos, "group": null }),
                })
                .collect();
            json!({ "version": version, "total": total, "ops": ops })
        }
        Ok(GroupWait::Reset(g)) => json!({ "reset": groups_json(&g) }),
        Err(e) => json!({ "error": e }),
    }
}

/// Opens a row view (ADR-0041) on `libraries` and reads rows `pos .. pos + len`:
/// `{view, version, total, start, rows}`, or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_viewOpen<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, spec: JString<'l>, pos: jlong, len: jlong) -> jstring {
    let libraries = list(&mut env, &libraries);
    let spec = value(&mut env, &spec);
    let r = match spec_of(&spec) {
        Ok(s) => with(|l| l.view_open(&libraries, &s, pos.max(0) as u64, len.max(0) as u64)).map(|p| page_json(&p)),
        Err(e) => Err(e),
    };
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

/// Rows `pos .. pos + len` of row view `view`, as `viewOpen` answers.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_viewRead<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, pos: jlong, len: jlong) -> jstring {
    let r = with(|l| l.view_read(view as u64, pos.max(0) as u64, len.max(0) as u64)).map(|p| page_json(&p));
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

/// Waits up to `timeout_ms` for row view `view` to pass `version`: `{version, total, ops}`, `{reset: page}` or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_viewWait<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, version: jlong, pos: jlong, len: jlong, timeout_ms: jlong) -> jstring {
    let r = with(|l| l.view_wait(view as u64, version.max(0) as u64, pos.max(0) as u64, len.max(0) as u64, std::time::Duration::from_millis(timeout_ms.max(0) as u64)));
    out(&mut env, wait_json(r).to_string())
}

/// Lets row view `view` go.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_viewClose<'l>(_: JNIEnv<'l>, _: JClass<'l>, view: jlong) {
    with(|l| l.view_close(view as u64));
}

/// Opens a group view (`spec` "days", "albums" or "people") and reads groups `pos .. pos + len`: `{view, version, total, start, groups}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_groupOpen<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, spec: JString<'l>, pos: jlong, len: jlong) -> jstring {
    let libraries = list(&mut env, &libraries);
    let spec = arg(&mut env, &spec);
    let r = match group_spec_of(&spec) {
        Ok(s) => with(|l| l.group_open(&libraries, &s, pos.max(0) as u64, len.max(0) as u64)).map(|g| groups_json(&g)),
        Err(e) => Err(e),
    };
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_groupRead<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, pos: jlong, len: jlong) -> jstring {
    let r = with(|l| l.group_read(view as u64, pos.max(0) as u64, len.max(0) as u64)).map(|g| groups_json(&g));
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_groupWait<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, view: jlong, version: jlong, pos: jlong, len: jlong, timeout_ms: jlong) -> jstring {
    let r = with(|l| l.group_wait(view as u64, version.max(0) as u64, pos.max(0) as u64, len.max(0) as u64, std::time::Duration::from_millis(timeout_ms.max(0) as u64)));
    out(&mut env, group_wait_json(r).to_string())
}

#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_groupClose<'l>(_: JNIEnv<'l>, _: JClass<'l>, view: jlong) {
    with(|l| l.group_close(view as u64));
}

/// The albums of `libraries`, from the albums group view and the covers:
/// `[{name, count, variants, cover: photo|null}]`, or `{"error"}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_albums<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>) -> jstring {
    let libraries = list(&mut env, &libraries);
    let r = with(|l| -> Result<Value, String> {
        let first = l.group_open(&libraries, &GroupSpec::Albums, 0, 500)?;
        let view = first.view;
        let mut all = first.groups;
        let total = first.total as usize;
        let mut err = None;
        while all.len() < total {
            match l.group_read(view, all.len() as u64, 500) {
                Ok(g) if !g.groups.is_empty() => all.extend(g.groups),
                Ok(_) => break,
                Err(e) => {
                    err = Some(e);
                    break;
                }
            }
        }
        l.group_close(view);
        if let Some(e) = err {
            return Err(e);
        }
        let covers = l.covers(&libraries);
        // The cover as a photo: from the covers, else a group's first.
        let firsts: Vec<Photo> = all.iter().map(|g| g.first.clone()).collect();
        let albums = vork_photos_core::views::merge_album_groups(all, &covers);
        Ok(Value::Array(
            albums
                .iter()
                .map(|a| {
                    let cover = a.cover.as_ref().and_then(|(ns, id)| covers.iter().chain(firsts.iter()).find(|p| &p.ns == ns && &p.id == id));
                    json!({ "name": a.name, "count": a.count, "variants": a.variants, "cover": cover.map(photo_json) })
                })
                .collect(),
        ))
    });
    out(&mut env, r.unwrap_or_else(|e| json!({ "error": e })).to_string())
}

/// Block `cap` of a record in `ns` if at most `max` bytes, else null.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_read<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, cap: JString<'l>, max: jlong) -> jbyteArray {
    let (ns, cap) = (arg(&mut env, &ns), arg(&mut env, &cap));
    match with(|l| l.read(&ns, &cap, max.max(0) as u64)) {
        Some(data) => env.byte_array_from_slice(&data).map(JByteArray::into_raw).unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// Bytes `offset..offset + len` of block `cap` of a record in `ns` (a
/// video's, played as it comes), fetching what isn't here; null if it
/// can't be read now.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_readRange<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, cap: JString<'l>, offset: jlong, len: jlong) -> jbyteArray {
    let (ns, cap) = (arg(&mut env, &ns), arg(&mut env, &cap));
    match with(|l| l.read_range(&ns, &cap, offset.max(0) as u64, len.max(0) as u64)) {
        Some(data) => env.byte_array_from_slice(&data).map(JByteArray::into_raw).unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// Imports the video open at `fd` (owned from now on) into `ns`, a piece at
/// a time, with frames of it (`thumb`, `preview`: JPEG, or null): its record
/// ID, or "error: …".
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_importVideo<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, fd: jint, path: JString<'l>, mtime_ms: jlong, mime: JString<'l>, thumb: JByteArray<'l>, preview: JByteArray<'l>) -> jstring {
    let (ns, path, mime) = (arg(&mut env, &ns), arg(&mut env, &path), arg(&mut env, &mime));
    let bytes = |env: &mut JNIEnv, a: &JByteArray| if a.is_null() { None } else { env.convert_byte_array(a).ok() };
    let (thumb, preview) = (bytes(&mut env, &thumb), bytes(&mut env, &preview));
    // SAFETY: Kotlin detached the descriptor for us.
    let file = unsafe { std::fs::File::from_raw_fd(fd) };
    let r = with(|l| l.import_video(&ns, file, &path, mtime_ms, &mime, thumb, preview)).unwrap_or_else(|e| format!("error: {e}"));
    out(&mut env, r)
}

/// Imports the picture open at `fd` (owned from now on) into `ns`: its record ID, or "error: …".
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_importPhoto<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, ns: JString<'l>, fd: jint, path: JString<'l>, mtime_ms: jlong) -> jstring {
    use std::io::Read;
    let (ns, path) = (arg(&mut env, &ns), arg(&mut env, &path));
    // SAFETY: Kotlin detached the descriptor for us.
    let mut file = unsafe { std::fs::File::from_raw_fd(fd) };
    let mut bytes = Vec::new();
    let r = match file.read_to_end(&mut bytes) {
        Ok(_) => with(|l| l.import(&ns, bytes, &path, mtime_ms)).unwrap_or_else(|e| format!("error: {e}")),
        Err(e) => format!("error: {e}"),
    };
    out(&mut env, r)
}

/// Marks photos (a JSON array of `{ns, id}`) favourite, or not.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_setFavorite<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, photos: JString<'l>, on: jboolean) -> jstring {
    let photos = value(&mut env, &photos);
    let mut err = String::new();
    with(|l| {
        for p in photos.as_array().into_iter().flatten() {
            if let Err(e) = l.set_favorite(&photo_from(p), on == JNI_TRUE) {
                err = e;
            }
        }
    });
    out(&mut env, err)
}

/// The people (contacts) in `libraries`: `[{ns, id, name, photo}]`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_people<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>) -> jstring {
    let libraries = list(&mut env, &libraries);
    let r = with(|l| Value::Array(l.people(&libraries).iter().map(person_json).collect()));
    out(&mut env, r.to_string())
}

/// A person as Kotlin gives one: `{ns, id, name, photo, face}`.
fn person_from(v: &Value) -> Person {
    let face = v["face"].as_array().and_then(|a| {
        let n: Vec<f64> = a.iter().filter_map(Value::as_f64).collect();
        <[f64; 4]>::try_from(n).ok().map(vork_photos_core::Face)
    });
    Person { ns: str_of(v, "ns"), id: str_of(v, "id"), name: str_of(v, "name"), photo: v["photo"].as_str().map(String::from), face, picture: None }
}

/// Names `person` (`{ns, id, …}`) `name`, on their record and photos in `libraries`: "" when fine, else the error.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_renamePerson<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, person: JString<'l>, name: JString<'l>) -> jstring {
    let (libraries, person, name) = (list(&mut env, &libraries), value(&mut env, &person), arg(&mut env, &name));
    let r = with(|l| l.rename_person(&libraries, &person_from(&person), &name));
    out(&mut env, r.err().unwrap_or_default())
}

/// Person `from` is `into` (each `{ns, id, …}`): their photos in `libraries` tagged with `into`, `from` gone. "" when fine, else the error.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_mergePerson<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, from: JString<'l>, into: JString<'l>) -> jstring {
    let (libraries, from, into) = (list(&mut env, &libraries), value(&mut env, &from), value(&mut env, &into));
    let r = with(|l| l.merge_person(&libraries, &person_from(&from), &person_from(&into)));
    out(&mut env, r.err().unwrap_or_default())
}

/// Puts photos (a JSON array of `{ns, id}`) in album `name`, or takes them out.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_fileInAlbum<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, photos: JString<'l>, name: JString<'l>, on: jboolean) -> jstring {
    let (photos, name) = (value(&mut env, &photos), arg(&mut env, &name));
    let mut err = String::new();
    with(|l| {
        for p in photos.as_array().into_iter().flatten() {
            if let Err(e) = l.file_in_album(&photo_from(p), &name, on == JNI_TRUE) {
                err = e;
            }
        }
    });
    out(&mut env, err)
}

/// Makes `photo` (`{ns, id}`) the cover of album `name` in `libraries`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_setCover<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, name: JString<'l>, photo: JString<'l>) -> jstring {
    let (libraries, name, photo) = (list(&mut env, &libraries), arg(&mut env, &name), value(&mut env, &photo));
    let r = with(|l| l.set_cover(&libraries, &name, &photo_from(&photo)));
    out(&mut env, r.err().unwrap_or_default())
}

/// Renames album `from` to `to` on its photos in `libraries`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_renameAlbum<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, from: JString<'l>, to: JString<'l>) -> jstring {
    let (libraries, from, to) = (list(&mut env, &libraries), arg(&mut env, &from), arg(&mut env, &to));
    let r = with(|l| l.rename_album(&libraries, &from, &to));
    out(&mut env, r.err().unwrap_or_default())
}

/// Moves `photos` (`[{ns, id}]`) into library `to`; the last error, "" when fine.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_movePhotos<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, photos: JString<'l>, to: JString<'l>) -> jstring {
    let (photos, to) = (value(&mut env, &photos), arg(&mut env, &to));
    let mut err = String::new();
    with(|l| {
        for p in photos.as_array().into_iter().flatten() {
            if let Err(e) = l.move_photo(&photo_from(p), &to) {
                err = e;
            }
        }
    });
    out(&mut env, err)
}

/// Deletes `photos` (`[{ns, id}]`) from their libraries; the last error, "" when fine.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_deletePhotos<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, photos: JString<'l>) -> jstring {
    let photos = value(&mut env, &photos);
    let mut err = String::new();
    with(|l| {
        for p in photos.as_array().into_iter().flatten() {
            if let Err(e) = l.delete_photo(&photo_from(p)) {
                err = e;
            }
        }
    });
    out(&mut env, err)
}

/// Moves album `name`'s photos in `libraries` into library `to`: "" when fine, else the error.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_moveAlbum<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>, name: JString<'l>, to: JString<'l>) -> jstring {
    let (libraries, name, to) = (list(&mut env, &libraries), arg(&mut env, &name), arg(&mut env, &to));
    let r = with(|l| l.move_album(&libraries, &name, &to));
    out(&mut env, r.err().unwrap_or_default())
}

/// Each library's change count (`libraries` a JSON array): `{name: count}`.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_changeCounts<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, libraries: JString<'l>) -> jstring {
    let libraries = list(&mut env, &libraries);
    let r = with(|l| json!(l.change_counts(&libraries)));
    out(&mut env, r.to_string())
}

/// Waits until a library in `known` (`{name: count}`) changes, for at most
/// `timeout_ms`: `{"changed", "known"}`, the counts brought up to date. On
/// this thread's own core, so the other calls aren't held up meanwhile.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_waitChange<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, known: JString<'l>, timeout_ms: jlong) -> jstring {
    let mut known: HashMap<String, u64> = serde_json::from_value(value(&mut env, &known)).unwrap_or_default();
    let changed = with(|l| l.wait_change(&mut known, std::time::Duration::from_millis(timeout_ms.max(0) as u64)));
    out(&mut env, json!({ "changed": changed, "known": known }).to_string())
}

/// Where the core's own panics are written (vØrk storage ADR-0036): `dir`, each
/// report starting with `header`; the app sends them to vØrk storage at its next start.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_crashDir<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, dir: JString<'l>, header: JString<'l>) {
    let (dir, header) = (text(&mut env, &dir), text(&mut env, &header));
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        previous(info);
        let ms = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0);
        let thread = std::thread::current().name().unwrap_or("unnamed").to_string();
        let report = format!("{header}Panic in the photos core, thread '{thread}': {info}\n\n--- backtrace ---\n{}", std::backtrace::Backtrace::force_capture());
        let part = format!("{dir}/.{ms}-app_panic.txt.part");
        if std::fs::write(&part, report).is_ok() {
            let _ = std::fs::rename(&part, format!("{dir}/{ms}-app_panic.txt"));
        }
    }));
}

/// A crash or trouble report to vØrk storage (vØrk storage ADR-0036): whether it took it.
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_crashReport<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, kind: JString<'l>, source: JString<'l>, report: JString<'l>) -> jboolean {
    let (kind, source, report) = (text(&mut env, &kind), text(&mut env, &source), text(&mut env, &report));
    (with(|l| l.crash_report(&kind, &source, &report).is_ok())) as jboolean
}

fn text(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(Into::into).unwrap_or_default()
}

/// Keeps libvork's query cache in `path` (the app's cache folder), so the
/// next start asks vorkd only what changed since (ADR-0040).
#[no_mangle]
pub extern "system" fn Java_org_vork_photos_Core_keepQueryCache<'l>(mut env: JNIEnv<'l>, _: JClass<'l>, path: JString<'l>) {
    if let Ok(path) = env.get_string(&path) {
        libvork::keep_query_cache(std::path::PathBuf::from(String::from(path)));
    }
}
