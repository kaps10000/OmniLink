//! Feature 8.1: the phone shows this computer's wallpaper, desktop → phone.
//!
//! Omarchy links the current background at
//! `$XDG_STATE_HOME/omarchy/current/background`; a theme's moving one has a
//! seamless video next to it, `loops/<same name>.mp4`. A device is off on
//! every new session until it sends `WallpaperSync{enabled: true}`; it then
//! gets a `Wallpaper` (names, hashes and sizes only) at once and on every
//! change, and asks for the files it lacks with `WallpaperRequest`, which
//! `files::send_wallpaper` answers. Only the current wallpaper's files can
//! be asked for, by hash, so a phone never names a path.
//!
//! The files go out as they are: fitting them to a phone's screen is the
//! phone's job, so the daemon needs no image or video code.

use crate::{files, server::Daemon};
use anyhow::{Context, Result};
use olp::v1;
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    fs::File,
    io,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::SystemTime,
};
use tracing::{debug, info};

/// Larger files are left out: no wallpaper Omarchy ships comes near it.
pub const MAX_SIZE: u64 = 64 * 1024 * 1024;

#[derive(Default)]
pub struct Wallpapers {
    state: Mutex<State>,
    /// The wallpaper as last read. Held while reading and sending, so an
    /// older one never overtakes a newer.
    current: tokio::sync::Mutex<Current>,
}

#[derive(Default)]
struct State {
    /// Devices with sync on → the last wallpaper sent to each.
    enabled: HashMap<String, Option<v1::Wallpaper>>,
    /// The poll task is running.
    polling: bool,
}

/// What tells a changed file from the one already hashed.
type Stamp = (PathBuf, u64, Option<SystemTime>);

#[derive(Default, Clone)]
struct Current {
    still: Option<(Stamp, v1::WallpaperFile)>,
    moving: Option<(Stamp, v1::WallpaperFile)>,
    wallpaper: v1::Wallpaper,
}

/// `WallpaperSync` from a connected device. Turning it on sends the current
/// wallpaper, also when it already was on.
pub async fn sync(daemon: &Arc<Daemon>, device_id: &str, message: v1::WallpaperSync) {
    let start_polling = {
        let mut state = daemon.wallpaper.state.lock().unwrap();
        if message.enabled {
            state.enabled.insert(device_id.into(), None);
        } else {
            state.enabled.remove(device_id);
        }
        let start = message.enabled && !state.polling;
        state.polling |= start;
        start
    };
    info!(peer = %device_id, enabled = message.enabled, "wallpaper sync");
    if start_polling {
        tokio::spawn(poll(daemon.clone()));
    }
    if message.enabled {
        // Hashing a video takes a moment; the session's reader must not wait.
        let daemon = daemon.clone();
        tokio::spawn(async move { publish(&daemon).await });
    }
}

/// `WallpaperRequest` from a connected device with sync on.
pub async fn requested(
    daemon: &Arc<Daemon>,
    device_id: &str,
    request: v1::WallpaperRequest,
) -> Result<()> {
    let on = |state: &State| state.enabled.contains_key(device_id);
    anyhow::ensure!(
        on(&daemon.wallpaper.state.lock().unwrap()),
        "wallpaper sync is off"
    );
    let path = {
        let current = daemon.wallpaper.current.lock().await;
        [&current.still, &current.moving]
            .into_iter()
            .flatten()
            .find(|(_, file)| file.sha256 == request.sha256)
            .map(|((path, ..), _)| path.clone())
            .context("not a file of the current wallpaper")?
    };
    files::send_wallpaper(daemon, device_id, &path)
}

/// The device's session ended, a new one began or it was unpaired: sync is
/// off again.
pub fn forget(daemon: &Daemon, device_id: &str) {
    daemon
        .wallpaper
        .state
        .lock()
        .unwrap()
        .enabled
        .remove(device_id);
}

// ponytail: polls a link and two file stamps with the theme's interval, only
// while a phone has it on; inotify comes with the theme's (8.2).
async fn poll(daemon: Arc<Daemon>) {
    loop {
        tokio::time::sleep(daemon.theme.poll).await;
        {
            let mut state = daemon.wallpaper.state.lock().unwrap();
            if state.enabled.is_empty() {
                state.polling = false;
                return;
            }
        }
        publish(&daemon).await;
    }
}

/// Sends the current wallpaper to every enabled device that does not have it.
async fn publish(daemon: &Daemon) {
    let mut current = daemon.wallpaper.current.lock().await;
    let (dir, before) = (daemon.theme.dir.clone(), current.clone());
    let Ok(now) = tokio::task::spawn_blocking(move || read(&dir, before)).await else {
        return;
    };
    *current = now;
    let wallpaper = &current.wallpaper;
    let targets: Vec<String> = daemon
        .wallpaper
        .state
        .lock()
        .unwrap()
        .enabled
        .iter_mut()
        .filter(|(_, last)| last.as_ref() != Some(wallpaper))
        .map(|(id, last)| {
            *last = Some(wallpaper.clone());
            id.clone()
        })
        .collect();
    for id in targets {
        if let Err(error) = daemon.send_to(&id, wallpaper).await {
            debug!(peer = %id, "wallpaper not sent: {error:#}");
        }
    }
}

/// The wallpaper `dir` (Omarchy's `current`) links to; files that did not
/// change since `before` are not hashed again.
fn read(dir: &Path, before: Current) -> Current {
    let Ok(path) = dir.join("background").canonicalize() else {
        return Current::default();
    };
    let describe = |path: PathBuf, before: Option<(Stamp, v1::WallpaperFile)>| {
        let mime_type = mime(&path)?;
        let meta = path.metadata().ok()?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_SIZE {
            return None;
        }
        let stamp = (path, meta.len(), meta.modified().ok());
        if let Some(before) = before.filter(|(old, _)| *old == stamp) {
            return Some(before);
        }
        let mut hasher = Sha256::new();
        let size = io::copy(
            &mut File::open(&stamp.0).ok()?,
            &mut files::HashWriter(&mut hasher),
        )
        .ok()?;
        let file = v1::WallpaperFile {
            sha256: hasher.finalize().to_vec(),
            size,
            mime_type: mime_type.into(),
        };
        Some((stamp, file))
    };
    let name = path.file_stem().unwrap_or_default().to_owned();
    let (still, moving) = if mime(&path).is_some_and(|m| m.starts_with("video/")) {
        (None, describe(path, before.moving))
    } else {
        let mut file = name.clone();
        file.push(".mp4");
        let looped = path.with_file_name("loops").join(file);
        (
            describe(path, before.still),
            describe(looped, before.moving),
        )
    };
    let wallpaper = match still.is_none() && moving.is_none() {
        true => v1::Wallpaper::default(),
        false => v1::Wallpaper {
            theme: std::fs::read_to_string(dir.join("theme.name"))
                .unwrap_or_default()
                .trim()
                .into(),
            name: name.to_string_lossy().into_owned(),
            still: still.as_ref().map(|(_, file)| file.clone()),
            r#loop: moving.as_ref().map(|(_, file)| file.clone()),
        },
    };
    Current {
        still,
        moving,
        wallpaper,
    }
}

/// The kinds of file every supported phone can show; None for others.
fn mime(path: &Path) -> Option<&'static str> {
    match path.extension()?.to_str()?.to_ascii_lowercase().as_str() {
        "jpg" | "jpeg" => Some("image/jpeg"),
        "png" => Some("image/png"),
        "webp" => Some("image/webp"),
        "mp4" => Some("video/mp4"),
        "webm" => Some("video/webm"),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn a_wallpaper_is_its_still_and_the_loop_next_to_it() {
        let dir = std::env::temp_dir().join(format!("omnilink-wallpaper-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let backgrounds = dir.join("theme/backgrounds");
        std::fs::create_dir_all(backgrounds.join("loops")).unwrap();
        assert_eq!(
            read(&dir, Current::default()).wallpaper,
            v1::Wallpaper::default()
        );

        std::fs::write(dir.join("theme.name"), "koi-pond\n").unwrap();
        std::fs::write(backgrounds.join("1-day.jpg"), "day").unwrap();
        std::fs::write(backgrounds.join("loops/1-day.mp4"), "moving").unwrap();
        std::fs::write(backgrounds.join("2-plain.webp"), "plain").unwrap();
        let link = |to: &str| {
            let _ = std::fs::remove_file(dir.join("background"));
            symlink(backgrounds.join(to), dir.join("background")).unwrap();
        };
        link("1-day.jpg");
        let day = read(&dir, Current::default());
        assert_eq!(
            (day.wallpaper.theme.as_str(), day.wallpaper.name.as_str()),
            ("koi-pond", "1-day")
        );
        let still = day.wallpaper.still.clone().unwrap();
        assert_eq!((still.size, still.mime_type.as_str()), (3, "image/jpeg"));
        assert_eq!(still.sha256, Sha256::digest("day").to_vec());
        assert_eq!(day.wallpaper.r#loop.clone().unwrap().mime_type, "video/mp4");

        // Another wallpaper: nothing of the old one is left.
        link("2-plain.webp");
        let plain = read(&dir, day).wallpaper;
        assert_eq!(plain.still.unwrap().mime_type, "image/webp");
        assert_eq!(plain.r#loop, None);

        // A video of its own, and a file phones cannot show.
        link("loops/1-day.mp4");
        let video = read(&dir, Current::default()).wallpaper;
        assert!(video.still.is_none() && video.r#loop.is_some());
        std::fs::write(backgrounds.join("x.svg"), "<svg/>").unwrap();
        link("x.svg");
        assert_eq!(
            read(&dir, Current::default()).wallpaper,
            v1::Wallpaper::default()
        );
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
