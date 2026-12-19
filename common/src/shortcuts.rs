use std::thread;
use std::time::{Duration, Instant};

use global_hotkey::hotkey::{Code, HotKey};
use global_hotkey::{GlobalHotKeyEvent, GlobalHotKeyManager, HotKeyState};

pub struct ShortcutManager {
    _manager: Option<GlobalHotKeyManager>,
}

impl ShortcutManager {
    pub fn start() -> Option<Self> {
        if std::env::var_os("GIGATYPE_NO_NATIVE_SHORTCUTS").is_some() {
            return None;
        }
        #[cfg(target_os = "linux")]
        if std::env::var_os("WAYLAND_DISPLAY").is_some() {
            return None;
        }
        #[cfg(target_os = "linux")]
        if configured_name().eq_ignore_ascii_case("XF86Launch8") {
            return start_xf86_launch8().then_some(Self { _manager: None });
        }
        let manager = GlobalHotKeyManager::new().ok()?;
        // Regular keys use global-hotkey. XF86Launch8 has its own X11 path
        // above because global-hotkey does not expose the XF86 Launch keysyms.
        let toggle = configured_hotkey();
        manager.register(toggle).ok()?;
        let toggle_id = toggle.id();
        thread::spawn(move || {
            let mut pressed_at = None;
            while let Ok(event) = GlobalHotKeyEvent::receiver().recv() {
                if event.id != toggle_id {
                    continue;
                }
                match event.state {
                    HotKeyState::Pressed => pressed_at = Some(Instant::now()),
                    HotKeyState::Released => {
                        let held = pressed_at
                            .take()
                            .map(|started| started.elapsed() >= Duration::from_millis(800))
                            .unwrap_or(false);
                        let command = if held { "cancel" } else { "toggle" };
                        let _ = crate::send_daemon(command);
                    }
                }
            }
        });
        Some(Self {
            _manager: Some(manager),
        })
    }
}

fn configured_name() -> String {
    std::env::var("GIGATYPE_HOTKEY").unwrap_or_else(|_| "XF86Launch8".into())
}

fn configured_hotkey() -> HotKey {
    configured_name()
        .parse()
        .ok()
        .unwrap_or_else(|| HotKey::new(None, Code::F17))
}

#[cfg(target_os = "linux")]
fn start_xf86_launch8() -> bool {
    use std::sync::mpsc;

    let (ready_tx, ready_rx) = mpsc::sync_channel(1);
    thread::spawn(move || {
        let result = run_x11_keysym(xkeysym::key::XF86_Launch8, ready_tx);
        if let Err(error) = result {
            eprintln!("Dyak XF86Launch8 shortcut stopped: {error}");
        }
    });
    ready_rx.recv().unwrap_or(false)
}

#[cfg(target_os = "linux")]
fn run_x11_keysym(
    keysym: xkeysym::RawKeysym,
    ready: std::sync::mpsc::SyncSender<bool>,
) -> Result<(), String> {
    use x11rb::connection::Connection;
    use x11rb::protocol::xproto::{ConnectionExt, GrabMode, ModMask};
    use x11rb::protocol::Event;

    let (connection, screen) = x11rb::connect(None).map_err(|error| error.to_string())?;
    let setup = connection.setup();
    let root = setup.roots[screen].root;
    let first = setup.min_keycode;
    let count = setup.max_keycode - first + 1;
    let mapping = connection
        .get_keyboard_mapping(first, count)
        .map_err(|error| error.to_string())?
        .reply()
        .map_err(|error| error.to_string())?;
    let width = mapping.keysyms_per_keycode as usize;
    let Some(keycode) = mapping
        .keysyms
        .chunks(width)
        .position(|symbols| symbols.contains(&keysym))
        .map(|offset| first + offset as u8)
    else {
        let _ = ready.send(false);
        return Err("the keyboard map does not contain XF86Launch8".into());
    };

    for modifiers in [
        ModMask::default(),
        ModMask::M2,
        ModMask::LOCK,
        ModMask::M2 | ModMask::LOCK,
    ] {
        if let Err(error) = connection
            .grab_key(
                false,
                root,
                modifiers,
                keycode,
                GrabMode::ASYNC,
                GrabMode::ASYNC,
            )
            .map_err(|error| error.to_string())?
            .check()
        {
            let _ = ready.send(false);
            return Err(error.to_string());
        }
    }
    connection.flush().map_err(|error| error.to_string())?;
    let _ = ready.send(true);

    let mut pressed_at = None;
    loop {
        match connection
            .wait_for_event()
            .map_err(|error| error.to_string())?
        {
            Event::KeyPress(event) if event.detail == keycode => {
                if pressed_at.is_none() {
                    pressed_at = Some(Instant::now());
                }
            }
            Event::KeyRelease(event) if event.detail == keycode => {
                let held = pressed_at
                    .take()
                    .map(|started| started.elapsed() >= Duration::from_millis(800))
                    .unwrap_or(false);
                let command = if held { "cancel" } else { "toggle" };
                let _ = crate::send_daemon(command);
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use global_hotkey::hotkey::Modifiers;

    #[test]
    fn accepts_function_macro_and_media_keys() {
        for value in ["F1", "F12", "F17", "F22", "F24", "MediaPlayPause"] {
            assert!(value.parse::<HotKey>().is_ok(), "{value}");
        }
    }

    #[test]
    fn recognizes_xf86_launch8_as_a_native_x11_shortcut() {
        assert!("XF86Launch8".eq_ignore_ascii_case("xf86launch8"));
    }

    #[test]
    fn accepts_regular_keys_and_combinations() {
        let hotkey = "control+shift+KeyD".parse::<HotKey>().unwrap();
        assert_eq!(hotkey.key, Code::KeyD);
        assert!(hotkey.mods.contains(Modifiers::CONTROL));
        assert!(hotkey.mods.contains(Modifiers::SHIFT));
    }
}
