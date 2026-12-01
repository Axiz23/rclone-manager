//! File operations. Device-only work uses `std::fs`; anything touching a remote goes through the server API:
//!  - device -> device: plain file copy / rename
//!  - server -> server: a background job on the server (copy / move run inside rclone, nothing passes through the
//!    phone); this side follows its progress and can cancel it
//!  - device -> server: streaming uploads
//!  - server -> device: downloads into `*.part` files that are renamed when complete
//! Every operation reports bytes, files and speed through `Events::on_progress` where it can know them.

use std::fs;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use tokio_util::sync::CancellationToken;

use crate::error::{Error, Result};
use crate::model::{ByteCb, Sink};
use crate::util::now_ms;
use crate::{api, cancel};

/// Cancel tag of file operations (the Kotlin side calls `cancel("op")`).
pub const TAG: &str = "op";

/// A location: on the device (`remote == None`, absolute path) or on a server remote (path relative to its root).
#[derive(Clone, Debug, PartialEq)]
pub struct Loc {
    pub remote: Option<String>,
    pub path: String,
}

impl Loc {
    pub fn child(&self, name: &str) -> String {
        child_path(self.remote.is_some(), &self.path, name)
    }
}

fn child_path(is_remote: bool, dir: &str, name: &str) -> String {
    if !is_remote {
        if dir == "/" || dir.is_empty() {
            format!("/{name}")
        } else {
            format!("{dir}/{name}")
        }
    } else if dir.is_empty() {
        name.to_string()
    } else {
        format!("{dir}/{name}")
    }
}

fn check(tok: &CancellationToken) -> Result<()> {
    if tok.is_cancelled() {
        Err(Error::Canceled)
    } else {
        Ok(())
    }
}

/// Progress of one operation: bytes, files and a smoothed speed. Reports at most ~5 times per second (a finished
/// file is always reported).
struct Prog {
    total: AtomicI64,
    files_total: AtomicI64,
    done: AtomicI64,
    files_done: AtomicI64,
    speed: AtomicI64,
    win_start: AtomicI64,
    win_bytes: AtomicI64,
    last: AtomicI64,
    events: Sink,
}

impl Prog {
    fn new(total: i64, files_total: i64, events: Sink) -> Arc<Prog> {
        Arc::new(Prog {
            total: AtomicI64::new(total),
            files_total: AtomicI64::new(files_total),
            done: AtomicI64::new(0),
            files_done: AtomicI64::new(0),
            speed: AtomicI64::new(0),
            win_start: AtomicI64::new(now_ms()),
            win_bytes: AtomicI64::new(0),
            last: AtomicI64::new(0),
            events,
        })
    }

    /// `n` more bytes were transferred.
    fn add(&self, n: i64) {
        self.done.fetch_add(n, Ordering::Relaxed);
        let acc = self.win_bytes.fetch_add(n, Ordering::Relaxed) + n;
        let now = now_ms();
        let span = now - self.win_start.load(Ordering::Relaxed);
        if span >= 700 {
            // speed over the last window, blended with the previous value so the number does not jump around
            let instant = acc * 1000 / span.max(1);
            let prev = self.speed.load(Ordering::Relaxed);
            self.speed.store(if prev == 0 { instant } else { (prev * 6 + instant * 4) / 10 }, Ordering::Relaxed);
            self.win_start.store(now, Ordering::Relaxed);
            self.win_bytes.store(0, Ordering::Relaxed);
        }
        self.emit(false);
    }

    fn file_done(&self) {
        self.files_done.fetch_add(1, Ordering::Relaxed);
        self.emit(true);
    }

    /// Values measured elsewhere (the server's job statistics).
    fn set_remote(&self, done: i64, total: i64, files: i64, files_total: i64, speed: i64) {
        self.done.store(done, Ordering::Relaxed);
        self.total.store(total, Ordering::Relaxed);
        self.files_done.store(files, Ordering::Relaxed);
        self.files_total.store(files_total, Ordering::Relaxed);
        self.speed.store(speed, Ordering::Relaxed);
        self.emit(true);
    }

    fn emit(&self, force: bool) {
        let now = now_ms();
        if !force && now - self.last.load(Ordering::Relaxed) <= 200 {
            return;
        }
        self.last.store(now, Ordering::Relaxed);
        if let Some(e) = &self.events {
            e.on_progress(
                self.done.load(Ordering::Relaxed),
                self.total.load(Ordering::Relaxed),
                self.files_done.load(Ordering::Relaxed),
                self.files_total.load(Ordering::Relaxed),
                self.speed.load(Ordering::Relaxed),
            );
        }
    }
}

fn prog_cb(p: &Arc<Prog>) -> ByteCb {
    let p = p.clone();
    Arc::new(move |n| p.add(n))
}

pub async fn mkdir(dir: &Loc, name: &str) -> Result<()> {
    match &dir.remote {
        None => {
            let f = Path::new(&dir.path).join(name);
            if f.exists() {
                return Err(Error::io(format!("\"{name}\" already exists")));
            }
            fs::create_dir_all(&f).map_err(|_| Error::io("Cannot create folder"))
        }
        Some(r) => api::mkdir(r, &dir.child(name), None).await,
    }
}

/// Files and folders below `p` (symbolic links are listed, not followed).
fn collect(p: &Path, files: &mut Vec<PathBuf>, dirs: &mut Vec<PathBuf>) {
    if let Ok(rd) = fs::read_dir(p) {
        for e in rd.flatten() {
            let path = e.path();
            match fs::symlink_metadata(&path) {
                Ok(md) if md.is_dir() => {
                    dirs.push(path.clone());
                    collect(&path, files, dirs);
                }
                Ok(_) => files.push(path),
                Err(_) => {}
            }
        }
    }
}

/// Deletes a device folder file by file, so the progress can show how many files are left.
fn delete_local_tree(root: &Path, name: &str, tok: &CancellationToken, prog: &Prog) -> Result<()> {
    let (mut files, mut dirs) = (Vec::new(), Vec::new());
    collect(root, &mut files, &mut dirs);
    prog.files_total.store(files.len() as i64, Ordering::Relaxed);
    prog.emit(true);
    for f in files {
        check(tok)?;
        fs::remove_file(&f).map_err(|_| Error::io(format!("Cannot delete {name}")))?;
        prog.file_done();
    }
    for d in dirs.iter().rev() {
        check(tok)?;
        fs::remove_dir(d).map_err(|_| Error::io(format!("Cannot delete {name}")))?;
    }
    fs::remove_dir(root).map_err(|_| Error::io(format!("Cannot delete {name}")))
}

/// Creates an empty file (on the device, or on a remote by uploading an empty one). The caller checks that the name is
/// free for remotes; on the device an existing file is never overwritten.
pub async fn new_file(dir: &Loc, name: &str) -> Result<()> {
    match &dir.remote {
        None => {
            let f = Path::new(&dir.path).join(name);
            fs::OpenOptions::new().write(true).create_new(true).open(&f).map(|_| ()).map_err(|e| {
                if e.kind() == std::io::ErrorKind::AlreadyExists {
                    Error::io(format!("\"{name}\" already exists"))
                } else {
                    Error::io("Cannot create file")
                }
            })
        }
        Some(r) => {
            let tmp = crate::state::paths()?.cache.join(format!("empty-{}", now_ms()));
            tokio::fs::write(&tmp, b"").await?;
            let result = api::upload(r, &dir.child(name), &tmp, TAG, None).await;
            let _ = tokio::fs::remove_file(&tmp).await;
            result
        }
    }
}

pub async fn delete(dir: &Loc, name: &str, is_dir: bool, events: Sink) -> Result<()> {
    let guard = cancel::register(TAG);
    check(&guard.token)?;
    match &dir.remote {
        None => {
            let target = Path::new(&dir.path).join(name);
            if !is_dir {
                return fs::remove_file(&target).map_err(|_| Error::io(format!("Cannot delete {name}")));
            }
            let (t, n) = (guard.token.clone(), name.to_string());
            tokio::task::spawn_blocking(move || delete_local_tree(&target, &n, &t, &Prog::new(0, 0, events)))
                .await
                .map_err(|e| Error::io(e.to_string()))?
        }
        // The server removes a folder in one go and cannot say how many files it holds.
        Some(r) => api::delete(r, &dir.child(name), is_dir, Some(TAG)).await,
    }
}

pub async fn rename(dir: &Loc, name: &str, new_name: &str) -> Result<()> {
    let guard = cancel::register(TAG);
    check(&guard.token)?;
    match &dir.remote {
        None => {
            let target = Path::new(&dir.path).join(new_name);
            if target.exists() {
                return Err(Error::io(format!("\"{new_name}\" already exists")));
            }
            fs::rename(Path::new(&dir.path).join(name), target).map_err(|_| Error::io("Cannot rename"))
        }
        Some(r) => api::rename(r, &dir.child(name), new_name, Some(TAG)).await,
    }
}

/// "name.ext" -> "name (copy).ext"
fn copy_name(n: &str) -> String {
    match n.rfind('.') {
        Some(dot) if dot > 0 => format!("{} (copy){}", &n[..dot], &n[dot..]),
        _ => format!("{n} (copy)"),
    }
}

/// (bytes, files) of a device file or folder.
fn local_totals(p: &Path) -> (i64, i64) {
    match fs::metadata(p) {
        Ok(md) if md.is_file() => (md.len() as i64, 1),
        Ok(md) if md.is_dir() => {
            let mut t = (0i64, 0i64);
            if let Ok(rd) = fs::read_dir(p) {
                for e in rd.flatten() {
                    let c = local_totals(&e.path());
                    t = (t.0 + c.0, t.1 + c.1);
                }
            }
            t
        }
        _ => (0, 0),
    }
}

/// Copies one file in 1 MiB steps, so the progress moves and Cancel works even on a huge file.
fn copy_file(src: &Path, dst: &Path, tok: &CancellationToken, prog: &Prog) -> Result<()> {
    let result = (|| -> Result<()> {
        let mut r = fs::File::open(src)?;
        let mut w = fs::File::create(dst)?;
        let mut buf = vec![0u8; 1 << 20];
        loop {
            check(tok)?;
            let n = r.read(&mut buf)?;
            if n == 0 {
                break;
            }
            w.write_all(&buf[..n])?;
            prog.add(n as i64);
        }
        w.flush()?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(dst); // never leave a half-written copy behind
    } else if let Ok(md) = fs::metadata(src) {
        let _ = fs::set_permissions(dst, md.permissions());
    }
    result
}

/// Recursive copy that overwrites existing files, like `File.copyRecursively(overwrite = true)`.
fn copy_tree(src: &Path, dst: &Path, tok: &CancellationToken, prog: &Prog) -> Result<()> {
    check(tok)?;
    let md = fs::metadata(src)?;
    if md.is_dir() {
        if dst.exists() && !dst.is_dir() {
            fs::remove_file(dst)?;
        }
        fs::create_dir_all(dst)?;
        for ent in fs::read_dir(src)? {
            let ent = ent?;
            copy_tree(&ent.path(), &dst.join(ent.file_name()), tok, prog)?;
        }
    } else {
        if dst.is_dir() {
            fs::remove_dir_all(dst)?;
        }
        copy_file(src, dst, tok, prog)?;
        prog.file_done();
    }
    Ok(())
}

fn remove_local(p: &Path, is_dir: bool) -> std::io::Result<()> {
    if is_dir {
        fs::remove_dir_all(p)
    } else {
        fs::remove_file(p)
    }
}

/// (bytes, files) of a remote folder (for the progress display).
async fn remote_totals(remote: &str, path: &str, tok: &CancellationToken) -> Result<(i64, i64)> {
    let (mut bytes, mut files) = (0i64, 0i64);
    let mut stack = vec![path.to_string()];
    while let Some(p) = stack.pop() {
        for c in api::list(remote, &p).await? {
            check(tok)?;
            if c.is_dir {
                stack.push(format!("{p}/{}", c.name));
            } else {
                bytes += c.size;
                files += 1;
            }
        }
    }
    Ok((bytes, files))
}

async fn upload_tree(root: &Path, remote: &str, dest: &str, tok: &CancellationToken, prog: &Arc<Prog>) -> Result<()> {
    let mut stack: Vec<(PathBuf, String)> = vec![(root.to_path_buf(), dest.to_string())];
    while let Some((local, rpath)) = stack.pop() {
        check(tok)?;
        let md = tokio::fs::metadata(&local).await?;
        if md.is_dir() {
            api::mkdir(remote, &rpath, Some(TAG)).await?;
            let name = local.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            let mut rd = tokio::fs::read_dir(&local)
                .await
                .map_err(|_| Error::io(format!("Cannot read {name}")))?;
            while let Some(ent) = rd.next_entry().await? {
                let n = ent.file_name().to_string_lossy().into_owned();
                stack.push((ent.path(), format!("{rpath}/{n}")));
            }
        } else {
            api::upload(remote, &rpath, &local, TAG, Some(prog_cb(prog))).await?;
            prog.file_done();
        }
    }
    Ok(())
}

async fn download_tree(
    remote: &str,
    path: &str,
    is_dir: bool,
    dest: &Path,
    tok: &CancellationToken,
    prog: &Arc<Prog>,
    version: Option<(i64, i64)>,
) -> Result<()> {
    let mut stack: Vec<(String, bool, PathBuf)> = vec![(path.to_string(), is_dir, dest.to_path_buf())];
    while let Some((rpath, dir, local)) = stack.pop() {
        check(tok)?;
        let name = local.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
        if dir {
            if !local.is_dir() && fs::create_dir_all(&local).is_err() {
                return Err(Error::io(format!("Cannot create {name}")));
            }
            for c in api::list(remote, &rpath).await? {
                stack.push((format!("{rpath}/{}", c.name), c.is_dir, local.join(&c.name)));
            }
        } else {
            let tmp = local.with_file_name(format!("{name}.part"));
            // For a single file the caller knows size and time; files found in a folder are listed without them here.
            let r = api::download(remote, &rpath, &tmp, TAG, Some(prog_cb(prog)), if rpath == path { version } else { None }).await;
            let finished = match r {
                Ok(()) => {
                    let _ = fs::remove_file(&local);
                    fs::rename(&tmp, &local).map_err(|_| Error::io(format!("Cannot write {name}")))
                }
                Err(e) => Err(e),
            };
            let _ = fs::remove_file(&tmp); // no-op after a successful rename
            finished?;
            prog.file_done();
        }
    }
    Ok(())
}

/// Copy / move between two remotes: the server does it in the background; follow it until it ends.
async fn remote_transfer(
    sr: &str,
    s_path: &str,
    dr: &str,
    d_path: &str,
    cut: bool,
    tok: &CancellationToken,
    events: Sink,
) -> Result<()> {
    let id = match api::start_transfer(sr, s_path, dr, d_path, cut, Some(TAG)).await? {
        Some(id) => id,
        None => return Ok(()), // an older server did the whole transfer inside the request
    };
    let prog = Prog::new(0, 0, events);
    let mut failures = 0u32;
    loop {
        tokio::select! {
            _ = tok.cancelled() => {
                api::job_cancel(&id).await; // stops rclone on the server as well
                return Err(Error::Canceled);
            }
            _ = tokio::time::sleep(Duration::from_millis(500)) => {}
        }
        match api::job_status(&id).await {
            Ok(st) => {
                failures = 0;
                prog.set_remote(st.bytes, st.total_bytes, st.files, st.total_files, st.speed);
                match st.state.as_str() {
                    "running" => {}
                    "done" => return Ok(()),
                    "cancelled" => return Err(Error::Canceled),
                    _ => {
                        let message = if st.error.is_empty() { "Transfer failed".to_string() } else { st.error };
                        return Err(Error::Api { status: 502, message });
                    }
                }
            }
            // A network hiccup while polling must not abandon a transfer that keeps running on the server.
            Err(e) => {
                failures += 1;
                if failures >= 6 {
                    return Err(e);
                }
            }
        }
    }
}

/// Copies or moves one entry from directory `src` to directory `dst` (existing files are overwritten).
/// `size` / `modified` of the entry (0 = unknown) give a progress total and let the server skip a lookup.
pub async fn paste(
    src: &Loc,
    name: &str,
    is_dir: bool,
    size: i64,
    modified: i64,
    dst: &Loc,
    cut: bool,
    events: Sink,
) -> Result<()> {
    if src == dst && cut {
        return Ok(());
    }
    let dst_name = if src == dst { copy_name(name) } else { name.to_string() };
    let s_path = src.child(name);
    let d_path = dst.child(&dst_name);
    if is_dir && src.remote == dst.remote && (dst.path == s_path || dst.path.starts_with(&format!("{s_path}/"))) {
        return Err(Error::io("Cannot copy a folder into itself"));
    }
    let guard = cancel::register(TAG);
    let tok = guard.token.clone();
    check(&tok)?;

    match (&src.remote, &dst.remote) {
        // device -> device
        (None, None) => {
            let (s, d, t) = (PathBuf::from(&s_path), PathBuf::from(&d_path), tok.clone());
            tokio::task::spawn_blocking(move || -> Result<()> {
                if cut && fs::rename(&s, &d).is_ok() {
                    return Ok(()); // same file system: instant, nothing to show
                }
                let (bytes, files) = local_totals(&s);
                let prog = Prog::new(bytes, files, events);
                copy_tree(&s, &d, &t, &prog)?;
                if cut {
                    let _ = remove_local(&s, s.is_dir());
                }
                Ok(())
            })
            .await
            .map_err(|e| Error::io(e.to_string()))?
        }
        // server -> server
        (Some(sr), Some(dr)) => remote_transfer(sr, &s_path, dr, &d_path, cut, &tok, events).await,
        // device -> server
        (None, Some(dr)) => {
            let root = PathBuf::from(&s_path);
            let (bytes, files) = local_totals(&root);
            let prog = Prog::new(bytes, files, events);
            upload_tree(&root, dr, &d_path, &tok, &prog).await?;
            if cut && remove_local(&root, is_dir).is_err() {
                return Err(Error::io("Copied, but cannot delete the original"));
            }
            Ok(())
        }
        // server -> device
        (Some(sr), None) => {
            let (bytes, files) = if is_dir { remote_totals(sr, &s_path, &tok).await? } else { (size.max(0), 1) };
            let prog = Prog::new(bytes, files, events);
            let version = if size > 0 && modified > 0 { Some((size, modified)) } else { None };
            download_tree(sr, &s_path, is_dir, Path::new(&d_path), &tok, &prog, version).await?;
            if cut {
                api::delete(sr, &s_path, is_dir, Some(TAG)).await?;
            }
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn copy_names() {
        assert_eq!(copy_name("a.txt"), "a (copy).txt");
        assert_eq!(copy_name("noext"), "noext (copy)");
        assert_eq!(copy_name(".hidden"), ".hidden (copy)");
    }

    #[test]
    fn child_paths() {
        assert_eq!(child_path(false, "/", "a"), "/a");
        assert_eq!(child_path(false, "/x", "a"), "/x/a");
        assert_eq!(child_path(true, "", "a"), "a");
        assert_eq!(child_path(true, "d", "a"), "d/a");
    }

    #[test]
    fn folder_into_itself_is_refused() {
        let l = Loc { remote: None, path: "/tmp/rcm-none".into() };
        let sub = Loc { remote: None, path: "/tmp/rcm-none/dir/sub".into() };
        let r = crate::state::block_on(paste(&l, "dir", true, 0, 0, &sub, false, None));
        assert!(r.is_err());
    }

    #[test]
    fn new_file_never_overwrites() {
        let base = std::env::temp_dir().join(format!("rcm-newfile-{}", now_ms()));
        fs::create_dir_all(&base).unwrap();
        let dir = Loc { remote: None, path: base.to_string_lossy().into_owned() };
        crate::state::block_on(new_file(&dir, "a.txt")).unwrap();
        assert_eq!(fs::metadata(base.join("a.txt")).unwrap().len(), 0);
        fs::write(base.join("a.txt"), b"keep").unwrap();
        let again = crate::state::block_on(new_file(&dir, "a.txt"));
        assert!(again.is_err());
        assert_eq!(fs::read(base.join("a.txt")).unwrap(), b"keep");
        let _ = fs::remove_dir_all(&base);
    }

    /// Copies a small tree on the device and checks the numbers that the progress display would show.
    #[test]
    fn local_copy_and_delete_report_files_and_bytes() {
        use std::sync::Mutex;
        struct Rec(Mutex<Vec<(i64, i64, i64, i64)>>);
        impl crate::model::Events for Rec {
            fn on_progress(&self, d: i64, t: i64, fd: i64, ft: i64, _s: i64) {
                self.0.lock().unwrap().push((d, t, fd, ft));
            }
        }
        let base = std::env::temp_dir().join(format!("rcm-ops-{}", now_ms()));
        let src = base.join("src");
        fs::create_dir_all(src.join("sub")).unwrap();
        fs::write(src.join("a.bin"), vec![1u8; 3000]).unwrap();
        fs::write(src.join("sub").join("b.bin"), vec![2u8; 2000]).unwrap();
        let rec = Arc::new(Rec(Mutex::new(Vec::new())));
        let sink: Sink = Some(rec.clone());
        let here = Loc { remote: None, path: base.to_string_lossy().into_owned() };
        let other = Loc { remote: None, path: base.join("dst").to_string_lossy().into_owned() };
        fs::create_dir_all(base.join("dst")).unwrap();

        crate::state::block_on(paste(&here, "src", true, 0, 0, &other, false, sink.clone())).unwrap();
        assert_eq!(fs::read(base.join("dst/src/sub/b.bin")).unwrap().len(), 2000);
        let last = *rec.0.lock().unwrap().last().unwrap();
        assert_eq!(last, (5000, 5000, 2, 2));

        rec.0.lock().unwrap().clear();
        crate::state::block_on(delete(&other, "src", true, sink)).unwrap();
        assert!(!base.join("dst/src").exists());
        assert_eq!(*rec.0.lock().unwrap().last().unwrap(), (0, 0, 2, 2));
        let _ = fs::remove_dir_all(&base);
    }
}
