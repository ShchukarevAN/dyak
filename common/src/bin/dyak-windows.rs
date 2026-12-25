#![cfg_attr(target_os = "windows", windows_subsystem = "windows")]

#[cfg(not(target_os = "windows"))]
fn main() {
    eprintln!("dyak-windows can only run on Windows");
}

#[cfg(target_os = "windows")]
#[allow(dead_code)]
#[path = "../audio.rs"]
mod audio;

#[cfg(target_os = "windows")]
#[allow(dead_code)]
#[path = "../model.rs"]
mod model;

#[cfg(target_os = "windows")]
mod app {
    use std::env;
    use std::fs;
    use std::io::{BufRead, BufReader};
    use std::mem::{size_of, zeroed};
    use std::os::windows::process::CommandExt;
    use std::path::{Path, PathBuf};
    use std::process::{Command, Stdio};
    use std::ptr::{null, null_mut};
    use std::sync::atomic::{AtomicBool, AtomicIsize, AtomicU32, Ordering};
    use std::sync::mpsc::{self, Receiver, Sender};
    use std::sync::{Mutex, MutexGuard, OnceLock};
    use std::thread;
    use std::time::{SystemTime, UNIX_EPOCH};

    use crate::{audio, model};
    use serde::{Deserialize, Serialize};
    use windows::Media::Control::{
        GlobalSystemMediaTransportControlsSession,
        GlobalSystemMediaTransportControlsSessionManager,
        GlobalSystemMediaTransportControlsSessionPlaybackStatus,
    };
    use windows::Win32::System::WinRT::{RoInitialize, RoUninitialize, RO_INIT_MULTITHREADED};
    use windows_sys::Win32::Foundation::{
        CloseHandle, GetLastError, ERROR_ALREADY_EXISTS, HANDLE, HINSTANCE, HWND, LPARAM, LRESULT,
        POINT, WPARAM,
    };
    use windows_sys::Win32::Graphics::Gdi::{
        GetStockObject, UpdateWindow, COLOR_WINDOW, DEFAULT_GUI_FONT, HBRUSH,
    };
    use windows_sys::Win32::System::Diagnostics::Debug::MessageBeep;
    use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegCreateKeyExW, RegDeleteValueW, RegSetValueExW, HKEY, HKEY_CURRENT_USER,
        KEY_SET_VALUE, REG_OPTION_NON_VOLATILE, REG_SZ,
    };
    use windows_sys::Win32::System::Threading::{CreateMutexW, CREATE_NO_WINDOW};
    use windows_sys::Win32::UI::Controls::{
        InitCommonControlsEx, BST_CHECKED, BST_UNCHECKED, ICC_PROGRESS_CLASS, INITCOMMONCONTROLSEX,
        PBM_SETPOS, PBM_SETRANGE32, PBS_SMOOTH, PROGRESS_CLASSW,
    };
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
        keybd_event, GetKeyNameTextW, GetKeyState, RegisterHotKey, SetFocus, UnregisterHotKey,
        KEYEVENTF_KEYUP, MOD_ALT, MOD_CONTROL, MOD_NOREPEAT, MOD_SHIFT, MOD_WIN, VK_CONTROL,
        VK_INSERT, VK_LCONTROL, VK_LMENU, VK_LSHIFT, VK_LWIN, VK_MENU, VK_NUMPAD0, VK_RCONTROL,
        VK_RMENU, VK_RSHIFT, VK_RWIN, VK_SHIFT, VK_V,
    };
    use windows_sys::Win32::UI::Shell::{
        Shell_NotifyIconW, NIF_ICON, NIF_INFO, NIF_MESSAGE, NIF_TIP, NIIF_INFO, NIM_ADD,
        NIM_DELETE, NIM_MODIFY, NOTIFYICONDATAW,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::*;

    const APP_NAME: &str = "Дьяк";
    const WINDOW_CLASS: &str = "DyakSettingsWindow";
    const SINGLE_INSTANCE_MUTEX: &str = "Local\\Dyak-single-instance-v1";
    const HOTKEY_ID: i32 = 0xD1A6;
    const HOTKEY_NUMPAD_ALIAS_ID: i32 = HOTKEY_ID + 1;
    const WM_TRAY: u32 = WM_APP + 1;
    const WM_DOWNLOAD_PROGRESS: u32 = WM_APP + 2;
    const WM_DOWNLOAD_FINISHED: u32 = WM_APP + 3;
    const WM_CALIBRATION_RESULT: u32 = WM_APP + 4;
    const ID_HOTKEY: i32 = 101;
    const ID_AUTOSTART: i32 = 102;
    const ID_HIDE: i32 = 103;
    const ID_STATUS: i32 = 104;
    const ID_NOTIFICATIONS: i32 = 105;
    const ID_VERSION: i32 = 106;
    const ID_CALIBRATION: i32 = 107;
    const ID_TRAY_OPEN: usize = 201;
    const ID_TRAY_EXIT: usize = 202;

    static mut HOTKEY_BOX: HWND = null_mut();
    static mut AUTOSTART_BOX: HWND = null_mut();
    static mut HIDE_BOX: HWND = null_mut();
    static mut NOTIFICATIONS_BOX: HWND = null_mut();
    static mut STATUS_LABEL: HWND = null_mut();
    static mut VERSION_LABEL: HWND = null_mut();
    static mut CALIBRATION_BUTTON: HWND = null_mut();
    static mut CALIBRATION_LABEL: HWND = null_mut();
    static mut PROGRESS_BAR: HWND = null_mut();
    static mut AWAITING_KEY: bool = false;
    static mut DOWNLOAD_WINDOW_WAS_HIDDEN: bool = false;
    static CALIBRATION_ACTIVE: AtomicBool = AtomicBool::new(false);
    static RECORDING_ACTIVE: AtomicBool = AtomicBool::new(false);
    static CALIBRATION_RESULT: OnceLock<Mutex<Option<Result<String, String>>>> = OnceLock::new();

    struct InstanceGuard(HANDLE);

    impl Drop for InstanceGuard {
        fn drop(&mut self) {
            unsafe {
                CloseHandle(self.0);
            }
        }
    }

    const MODEL_TOTAL_BYTES: u64 = 892_652_679;
    const MODEL_FILES: [(&str, u64); 4] = [
        ("v3_e2e_rnnt_encoder.onnx", 885_084_535),
        ("v3_e2e_rnnt_decoder.onnx", 4_599_911),
        ("v3_e2e_rnnt_joint.onnx", 2_712_897),
        ("tokenizer.model", 255_336),
    ];

    #[derive(Clone, Default)]
    struct DownloadProgress {
        percent: u32,
        downloaded: u64,
        total: u64,
        eta_seconds: Option<u64>,
        checking: bool,
    }

    #[derive(Debug, Clone, Serialize, Deserialize)]
    struct Config {
        hotkey: Option<u32>,
        #[serde(default)]
        hotkey_modifiers: u32,
        hotkey_name: String,
        autostart: bool,
        hide_window: bool,
        #[serde(default = "enabled_by_default")]
        notifications: bool,
    }

    const fn enabled_by_default() -> bool {
        true
    }

    impl Default for Config {
        fn default() -> Self {
            Self {
                hotkey: None,
                hotkey_modifiers: 0,
                hotkey_name: String::new(),
                autostart: false,
                hide_window: false,
                notifications: true,
            }
        }
    }

    enum WorkerCommand {
        Toggle {
            target_window: isize,
            calibration: bool,
        },
        Quit,
    }

    #[derive(Clone)]
    struct CalibrationObservation {
        expected: String,
        recognized: String,
        score: f64,
    }

    #[derive(Default)]
    struct CalibrationRun {
        active: bool,
        phrases: Vec<String>,
        position: usize,
        observations: Vec<CalibrationObservation>,
    }

    static CALIBRATION: OnceLock<Mutex<CalibrationRun>> = OnceLock::new();

    struct WinRtApartment;

    impl WinRtApartment {
        fn initialize() -> Option<Self> {
            unsafe { RoInitialize(RO_INIT_MULTITHREADED).ok()? };
            Some(Self)
        }
    }

    impl Drop for WinRtApartment {
        fn drop(&mut self) {
            unsafe { RoUninitialize() };
        }
    }

    #[derive(Default)]
    struct MediaPlaybackGuard {
        paused_sessions: Vec<GlobalSystemMediaTransportControlsSession>,
    }

    impl MediaPlaybackGuard {
        fn pause_playing() -> Self {
            let Some(_apartment) = WinRtApartment::initialize() else {
                return Self::default();
            };
            let paused_sessions = (|| -> windows::core::Result<_> {
                let manager =
                    GlobalSystemMediaTransportControlsSessionManager::RequestAsync()?.get()?;
                let sessions = manager.GetSessions()?;
                let mut paused = Vec::new();
                for index in 0..sessions.Size()? {
                    let Ok(session) = sessions.GetAt(index) else {
                        continue;
                    };
                    let is_playing = session
                        .GetPlaybackInfo()
                        .and_then(|info| info.PlaybackStatus())
                        .is_ok_and(|status| {
                            status
                                == GlobalSystemMediaTransportControlsSessionPlaybackStatus::Playing
                        });
                    if is_playing
                        && session
                            .TryPauseAsync()
                            .and_then(|operation| operation.get())
                            .is_ok_and(|paused| paused)
                    {
                        paused.push(session);
                    }
                }
                Ok(paused)
            })()
            .unwrap_or_default();
            Self { paused_sessions }
        }

        fn resume(&mut self) {
            if self.paused_sessions.is_empty() {
                return;
            }
            let Some(_apartment) = WinRtApartment::initialize() else {
                self.paused_sessions.clear();
                return;
            };
            for session in self.paused_sessions.drain(..) {
                let _ = session.TryPlayAsync().and_then(|operation| operation.get());
            }
        }
    }

    impl Drop for MediaPlaybackGuard {
        fn drop(&mut self) {
            self.resume();
        }
    }

    static WORKER: OnceLock<Sender<WorkerCommand>> = OnceLock::new();
    static CONFIG: OnceLock<Mutex<Config>> = OnceLock::new();
    static APP_WINDOW: AtomicIsize = AtomicIsize::new(0);
    static DOWNLOAD_PROGRESS: OnceLock<Mutex<DownloadProgress>> = OnceLock::new();
    static TASKBAR_CREATED_MESSAGE: AtomicU32 = AtomicU32::new(0);

    fn config_state() -> MutexGuard<'static, Config> {
        CONFIG
            .get()
            .expect("configuration was initialized before the window")
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn wide(value: &str) -> Vec<u16> {
        value.encode_utf16().chain(Some(0)).collect()
    }

    unsafe fn app_icon() -> HICON {
        let icon = LoadIconW(GetModuleHandleW(null()), 1_usize as _);
        if icon.is_null() {
            LoadIconW(null_mut(), IDI_APPLICATION)
        } else {
            icon
        }
    }

    fn activate_existing_instance() {
        unsafe {
            let class_name = wide(WINDOW_CLASS);
            let hwnd = FindWindowW(class_name.as_ptr(), null());
            if !hwnd.is_null() {
                ShowWindow(hwnd, SW_RESTORE);
                SetForegroundWindow(hwnd);
            }
        }
    }

    fn acquire_single_instance() -> Result<Option<InstanceGuard>, String> {
        unsafe {
            let name = wide(SINGLE_INSTANCE_MUTEX);
            let handle = CreateMutexW(null(), 0, name.as_ptr());
            if handle.is_null() {
                return Err(format!(
                    "не удалось создать блокировку экземпляра: {}",
                    GetLastError()
                ));
            }
            if GetLastError() == ERROR_ALREADY_EXISTS {
                CloseHandle(handle);
                activate_existing_instance();
                return Ok(None);
            }
            Ok(Some(InstanceGuard(handle)))
        }
    }

    fn app_data_dir() -> PathBuf {
        env::var_os("APPDATA")
            .map(PathBuf::from)
            .unwrap_or_else(|| PathBuf::from("."))
            .join("Dyak")
    }

    fn config_path() -> PathBuf {
        app_data_dir().join("settings.json")
    }

    fn load_config() -> Config {
        fs::read_to_string(config_path())
            .ok()
            .and_then(|value| serde_json::from_str(&value).ok())
            .unwrap_or_default()
    }

    fn save_config(config: &Config) -> Result<(), String> {
        fs::create_dir_all(app_data_dir()).map_err(|error| error.to_string())?;
        let value = serde_json::to_string_pretty(config).map_err(|error| error.to_string())?;
        fs::write(config_path(), value).map_err(|error| error.to_string())
    }

    fn model_dir() -> PathBuf {
        app_data_dir().join("models").join("gigaam-v3-e2e-rnnt")
    }

    fn history_path() -> PathBuf {
        app_data_dir().join("history.jsonl")
    }

    fn calibration_profile_path() -> PathBuf {
        app_data_dir().join("calibration").join("profile.json")
    }

    fn normalize_calibration_text(input: &str) -> String {
        let mut output = String::new();
        let mut pending_space = false;
        for character in input.chars() {
            if character.is_alphabetic() {
                if pending_space && !output.is_empty() {
                    output.push(' ');
                }
                output.extend(character.to_lowercase());
                pending_space = false;
            } else if !output.is_empty() {
                pending_space = true;
            }
        }
        output.replace('ё', "е")
    }

    fn apply_personalization(input: &str) -> String {
        let Ok(profile_text) = fs::read_to_string(calibration_profile_path()) else {
            return input.to_string();
        };
        let Ok(profile) = serde_json::from_str::<serde_json::Value>(&profile_text) else {
            return input.to_string();
        };
        let normalized = normalize_calibration_text(input);
        if let Some(replacement) = profile
            .get("phrase_corrections")
            .and_then(|items| items.get(&normalized))
            .and_then(|item| item.get("to"))
            .and_then(serde_json::Value::as_str)
        {
            return replacement.to_string();
        }
        let Some(corrections) = profile
            .get("word_corrections")
            .and_then(serde_json::Value::as_object)
        else {
            return input.to_string();
        };
        input
            .split_whitespace()
            .map(|token| {
                let leading = token
                    .chars()
                    .take_while(|character| !character.is_alphabetic())
                    .collect::<String>();
                let trailing = token
                    .chars()
                    .rev()
                    .take_while(|character| !character.is_alphabetic())
                    .collect::<String>()
                    .chars()
                    .rev()
                    .collect::<String>();
                let start = leading.len();
                let end = token.len().saturating_sub(trailing.len());
                let word = token.get(start..end).unwrap_or(token);
                let Some(correction) = corrections.get(&normalize_calibration_text(word)) else {
                    return token.to_string();
                };
                let count = correction
                    .get("count")
                    .and_then(serde_json::Value::as_u64)
                    .unwrap_or_default();
                let Some(replacement) = correction.get("to").and_then(serde_json::Value::as_str)
                else {
                    return token.to_string();
                };
                if count < 2 {
                    return token.to_string();
                }
                format!("{leading}{replacement}{trailing}")
            })
            .collect::<Vec<_>>()
            .join(" ")
    }

    fn postprocess(input: &str) -> String {
        let mut text = format!(
            " {} ",
            input.split_whitespace().collect::<Vec<_>>().join(" ")
        );
        for (spoken, symbol) in [
            ("вопросительный знак", "?"),
            ("восклицательный знак", "!"),
            ("новая строка", "\n"),
            ("двоеточие", ":"),
            ("точка с запятой", ";"),
            ("многоточие", "…"),
            ("запятая", ","),
            ("точка", "."),
        ] {
            text = text.replace(&format!(" {spoken} "), &format!(" {symbol} "));
        }
        let mut text = text.trim().to_string();
        for mark in [",", ".", "!", "?", ":", ";", "…"] {
            text = text.replace(&format!(" {mark}"), mark);
        }
        if let Some(first) = text.chars().next() {
            text = first.to_uppercase().collect::<String>() + &text[first.len_utf8()..];
        }
        if !text.is_empty() && !text.ends_with(['.', '!', '?', '…']) {
            text.push('.');
        }
        text
    }

    fn save_history(text: &str) {
        let _ = fs::create_dir_all(app_data_dir());
        let timestamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let item = serde_json::json!({"timestamp": timestamp, "text": text});
        if let Ok(mut file) = fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(history_path())
        {
            use std::io::Write;
            let _ = writeln!(file, "{item}");
        }
    }

    fn modifier_mask_for_pressed_keys() -> Result<u32, String> {
        let is_pressed = |virtual_key| unsafe { GetKeyState(virtual_key as i32) < 0 };
        let modifiers = [
            (is_pressed(VK_CONTROL), MOD_CONTROL, "Ctrl"),
            (is_pressed(VK_SHIFT), MOD_SHIFT, "Shift"),
            (is_pressed(VK_MENU), MOD_ALT, "Alt"),
            (is_pressed(VK_LWIN) || is_pressed(VK_RWIN), MOD_WIN, "Win"),
        ]
        .into_iter()
        .filter_map(|(pressed, mask, name)| pressed.then_some((mask, name)))
        .collect::<Vec<_>>();
        match modifiers.as_slice() {
            [] => Ok(0),
            [(mask, _)] => Ok(*mask),
            _ => Err("можно назначить одну клавишу или сочетание ровно из двух клавиш".into()),
        }
    }

    fn modifier_name(mask: u32) -> Option<&'static str> {
        match mask {
            MOD_CONTROL => Some("Ctrl"),
            MOD_SHIFT => Some("Shift"),
            MOD_ALT => Some("Alt"),
            MOD_WIN => Some("Win"),
            _ => None,
        }
    }

    fn hotkey_name(key_name: &str, modifiers: u32) -> String {
        modifier_name(modifiers)
            .map(|name| format!("{name}+{key_name}"))
            .unwrap_or_else(|| key_name.to_string())
    }

    #[cfg(test)]
    mod hotkey_tests {
        use super::*;

        #[test]
        fn formats_single_keys_and_two_key_shortcuts() {
            assert_eq!(hotkey_name("F9", 0), "F9");
            assert_eq!(hotkey_name("F9", MOD_CONTROL), "Ctrl+F9");
            assert_eq!(hotkey_name("D", MOD_ALT), "Alt+D");
        }
    }

    fn focused_edit_control(target: HWND) -> Option<HWND> {
        unsafe {
            let thread = GetWindowThreadProcessId(target, null_mut());
            if thread == 0 {
                return None;
            }
            let mut info: GUITHREADINFO = zeroed();
            info.cbSize = size_of::<GUITHREADINFO>() as u32;
            if GetGUIThreadInfo(thread, &mut info) == 0 || info.hwndFocus.is_null() {
                return None;
            }
            let mut class_name = [0_u16; 64];
            let length = GetClassNameW(
                info.hwndFocus,
                class_name.as_mut_ptr(),
                class_name.len() as i32,
            );
            if length <= 0 {
                return None;
            }
            let class_name = String::from_utf16_lossy(&class_name[..length as usize]);
            class_name
                .to_ascii_uppercase()
                .contains("EDIT")
                .then_some(info.hwndFocus)
        }
    }

    fn paste_into_target(target: HWND) -> Result<(), String> {
        if target.is_null() || unsafe { IsWindow(target) } == 0 {
            return Err("The target window is no longer available".into());
        }
        let already_foreground = unsafe { GetForegroundWindow() == target };
        if !already_foreground {
            unsafe {
                SetForegroundWindow(target);
            }
            thread::sleep(std::time::Duration::from_millis(80));
            if unsafe { GetForegroundWindow() != target } {
                return Err("Windows did not focus the window selected for pasting".into());
            }
        }

        if let Some(edit) = focused_edit_control(target) {
            unsafe {
                SendMessageW(edit, WM_PASTE, 0, 0);
            }
            return Ok(());
        }

        unsafe {
            keybd_event(VK_CONTROL as u8, 0, 0, 0);
            keybd_event(VK_V as u8, 0, 0, 0);
            keybd_event(VK_V as u8, 0, KEYEVENTF_KEYUP, 0);
            keybd_event(VK_CONTROL as u8, 0, KEYEVENTF_KEYUP, 0);
        }
        Ok(())
    }

    #[allow(unreachable_code)]
    fn insert_text(text: &str, target_window: isize) -> Result<(), String> {
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(2);
        let mut clipboard = loop {
            match arboard::Clipboard::new() {
                Ok(mut clipboard) => match clipboard.set_text(text) {
                    Ok(()) => break clipboard,
                    Err(error) if std::time::Instant::now() < deadline => {
                        let _ = error;
                        thread::sleep(std::time::Duration::from_millis(40));
                    }
                    Err(error) => {
                        return Err(format!("не удалось записать текст в буфер: {error}"));
                    }
                },
                Err(error) if std::time::Instant::now() < deadline => {
                    let _ = error;
                    thread::sleep(std::time::Duration::from_millis(40));
                }
                Err(error) => {
                    return Err(format!("не удалось открыть буфер обмена: {error}"));
                }
            }
        };
        let clipboard_text = clipboard
            .get_text()
            .unwrap_or_default()
            .replace("\r\n", "\n");
        if clipboard_text != text.replace("\r\n", "\n") {
            return Err("проверка буфера обмена не подтвердила запись текста".into());
        }
        return paste_into_target(target_window as HWND);

        #[cfg(any())]
        {
            let target = target_window as HWND;
            unsafe {
                if !target.is_null() && IsWindow(target) != 0 {
                    SetForegroundWindow(target);
                }
            }
            thread::sleep(std::time::Duration::from_millis(150));
            let mut enigo = Enigo::new(&Settings::default()).map_err(|error| error.to_string())?;
            enigo
                .key(Key::Control, Direction::Press)
                .map_err(|error| error.to_string())?;
            let click = enigo.key(Key::V, Direction::Click);
            let release = enigo.key(Key::Control, Direction::Release);
            click
                .and(release)
                .map_err(|error| format!("не удалось нажать Ctrl+V: {error}"))
        }
    }

    fn model_complete(path: &Path) -> bool {
        MODEL_FILES.iter().all(|(name, expected_size)| {
            fs::metadata(path.join(name))
                .is_ok_and(|metadata| metadata.is_file() && metadata.len() == *expected_size)
        })
    }

    fn publish_download_progress(progress: DownloadProgress) {
        let state = DOWNLOAD_PROGRESS.get_or_init(|| Mutex::new(DownloadProgress::default()));
        *state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner()) = progress;
        let hwnd = APP_WINDOW.load(Ordering::Relaxed) as HWND;
        if !hwnd.is_null() {
            unsafe {
                PostMessageW(hwnd, WM_DOWNLOAD_PROGRESS, 0, 0);
            }
        }
    }

    fn format_eta(seconds: u64) -> String {
        if seconds < 60 {
            format!("около {seconds} с")
        } else if seconds < 3_600 {
            format!("около {} мин {} с", seconds / 60, seconds % 60)
        } else {
            format!("около {} ч {} мин", seconds / 3_600, (seconds % 3_600) / 60)
        }
    }

    fn finish_download_progress(success: bool) {
        let hwnd = APP_WINDOW.load(Ordering::Relaxed) as HWND;
        if !hwnd.is_null() {
            unsafe {
                PostMessageW(hwnd, WM_DOWNLOAD_FINISHED, usize::from(success), 0);
            }
        }
    }

    fn powershell_download_script(dir: &Path) -> String {
        let quoted_dir = dir.to_string_lossy().replace('\'', "''");
        const SCRIPT: &str = r#"
$ErrorActionPreference='Stop'
try {
  Add-Type -AssemblyName System.Net.Http
  $d='__MODEL_DIR__'
  $base='https://github.com/kpoxo6op/gigatype/releases/download/model-v3-e2e-rnnt'
  $files=@(
    @{Name='v3_e2e_rnnt_encoder.onnx'; Size=885084535L; Hash='e265db8db466e687685f46e173e8fc322e2fcc6c9892886be13fe1c95037b33a'},
    @{Name='v3_e2e_rnnt_decoder.onnx'; Size=4599911L; Hash='80c6882a28ae03542c80435937e49a141a35358ba8db595392b3e834198a2853'},
    @{Name='v3_e2e_rnnt_joint.onnx'; Size=2712897L; Hash='2695f02389cd3f13b00384fa234b86bf7ac35ff9ed9da4f9bedb908a309839b3'},
    @{Name='tokenizer.model'; Size=255336L; Hash='828c12c991019eef952a960661f25a92d6ad279591e2ea466b4aeddf1d20a18a'}
  )
  $total=892652679L
  $done=0L
  $valid=@{}
  foreach($f in $files) {
    $p=Join-Path $d $f.Name
    if(Test-Path $p) {
      $item=Get-Item $p
      if($item.Length -eq $f.Size -and (Get-FileHash -Algorithm SHA256 $p).Hash.ToLowerInvariant() -eq $f.Hash) {
        $valid[$f.Name]=$true
        $done += $f.Size
      } else {
        Remove-Item -Force $p
      }
    }
  }
  $initialDone=$done
  [Console]::Out.WriteLine(('DYAK_PROGRESS|{0}|{1}|{2}|-1' -f [Math]::Floor($done*100/$total),$done,$total))
  [Console]::Out.Flush()
  $client=[System.Net.Http.HttpClient]::new()
  $client.Timeout=[TimeSpan]::FromHours(2)
  $timer=[Diagnostics.Stopwatch]::StartNew()
  foreach($f in $files) {
    if($valid[$f.Name]) { continue }
    $p=Join-Path $d $f.Name
    $part=$p+'.part'
    if(Test-Path $part) { Remove-Item -Force $part }
    $response=$client.GetAsync(($base+'/'+$f.Name),[System.Net.Http.HttpCompletionOption]::ResponseHeadersRead).GetAwaiter().GetResult()
    $response.EnsureSuccessStatusCode()
    $input=$response.Content.ReadAsStreamAsync().GetAwaiter().GetResult()
    $output=[IO.File]::Create($part)
    try {
      $buffer=New-Object byte[] 1048576
      while(($read=$input.Read($buffer,0,$buffer.Length)) -gt 0) {
        $output.Write($buffer,0,$read)
        $done += $read
        $sessionDone=$done-$initialDone
        $rate=if($timer.Elapsed.TotalSeconds -gt 0) { $sessionDone/$timer.Elapsed.TotalSeconds } else { 0 }
        $eta=if($rate -gt 0) { [Math]::Ceiling(($total-$done)/$rate) } else { -1 }
        $percent=[Math]::Min(100,[Math]::Floor($done*100/$total))
        [Console]::Out.WriteLine(('DYAK_PROGRESS|{0}|{1}|{2}|{3}' -f $percent,$done,$total,$eta))
        [Console]::Out.Flush()
      }
    } finally {
      $output.Dispose()
      $input.Dispose()
      $response.Dispose()
    }
    if((Get-Item $part).Length -ne $f.Size) { throw ('Unexpected file size: '+$f.Name) }
    if((Get-FileHash -Algorithm SHA256 $part).Hash.ToLowerInvariant() -ne $f.Hash) { throw ('Checksum mismatch: '+$f.Name) }
    Move-Item -Force $part $p
  }
  $client.Dispose()
  [Console]::Out.WriteLine(('DYAK_PROGRESS|100|{0}|{0}|0' -f $total))
  [Console]::Out.Flush()
  exit 0
} catch {
  [Console]::Out.WriteLine(('DYAK_ERROR|'+$_.Exception.Message))
  [Console]::Out.Flush()
  exit 1
}
"#;
        SCRIPT.replace("__MODEL_DIR__", &quoted_dir)
    }

    fn ensure_model() -> Result<(), String> {
        let dir = model_dir();
        if model_complete(&dir) {
            return Ok(());
        }
        fs::create_dir_all(&dir).map_err(|error| error.to_string())?;
        publish_download_progress(DownloadProgress {
            total: MODEL_TOTAL_BYTES,
            checking: true,
            ..DownloadProgress::default()
        });
        let script = powershell_download_script(&dir);
        let mut process = match Command::new("powershell.exe")
            .args([
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-Command",
                &script,
            ])
            .creation_flags(CREATE_NO_WINDOW)
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
        {
            Ok(process) => process,
            Err(error) => {
                finish_download_progress(false);
                return Err(format!("не удалось запустить загрузку модели: {error}"));
            }
        };
        let Some(stdout) = process.stdout.take() else {
            finish_download_progress(false);
            return Err("не удалось прочитать ход загрузки модели".into());
        };
        let mut download_error = None;
        for line in BufReader::new(stdout).lines().map_while(Result::ok) {
            if let Some(value) = line.strip_prefix("DYAK_PROGRESS|") {
                let fields: Vec<_> = value.split('|').collect();
                if fields.len() == 4 {
                    let percent = fields[0].parse().unwrap_or(0);
                    let downloaded = fields[1].parse().unwrap_or(0);
                    let total = fields[2].parse().unwrap_or(MODEL_TOTAL_BYTES);
                    let eta = fields[3].parse::<i64>().unwrap_or(-1);
                    publish_download_progress(DownloadProgress {
                        percent,
                        downloaded,
                        total,
                        eta_seconds: (eta >= 0).then_some(eta as u64),
                        checking: false,
                    });
                }
            } else if let Some(error) = line.strip_prefix("DYAK_ERROR|") {
                download_error = Some(error.to_string());
            }
        }
        let status = match process.wait() {
            Ok(status) => status,
            Err(error) => {
                finish_download_progress(false);
                return Err(format!("не удалось дождаться загрузки модели: {error}"));
            }
        };
        let success = status.success() && model_complete(&dir);
        finish_download_progress(success);
        if success {
            Ok(())
        } else {
            Err(download_error
                .unwrap_or_else(|| "не удалось загрузить локальную модель распознавания".into()))
        }
    }

    fn show_message(title: &str, message: &str, error: bool) {
        unsafe {
            MessageBoxW(
                null_mut(),
                wide(message).as_ptr(),
                wide(title).as_ptr(),
                MB_OK
                    | MB_TOPMOST
                    | MB_SETFOREGROUND
                    | if error {
                        MB_ICONERROR
                    } else {
                        MB_ICONINFORMATION
                    },
            );
        }
    }

    fn worker_loop(rx: Receiver<WorkerCommand>) {
        let mut recorder: Option<audio::Recorder> = None;
        let mut recording_calibration = false;
        let mut transcriber: Option<model::GigaAm> = None;
        let mut media_guard = MediaPlaybackGuard::default();
        while let Ok(command) = rx.recv() {
            match command {
                WorkerCommand::Quit => break,
                WorkerCommand::Toggle { calibration, .. } if recorder.is_none() => {
                    let paused_media = MediaPlaybackGuard::pause_playing();
                    match audio::Recorder::start(None) {
                        Ok(active) => {
                            recorder = Some(active);
                            RECORDING_ACTIVE.store(true, Ordering::Relaxed);
                            recording_calibration = calibration;
                            media_guard = paused_media;
                            notify_tray("Дьяк", "Начало записи");
                            unsafe { MessageBeep(MB_ICONASTERISK) };
                        }
                        Err(error) => show_message(
                            APP_NAME,
                            &format!("Не удалось включить микрофон:\n{error}"),
                            true,
                        ),
                    }
                }
                WorkerCommand::Toggle { target_window, .. } => {
                    let active = recorder.take().expect("recording state was checked");
                    RECORDING_ACTIVE.store(false, Ordering::Relaxed);
                    let calibration = recording_calibration;
                    recording_calibration = false;
                    notify_tray("Дьяк", "Распознавание");
                    let audio_path = app_data_dir().join("recording.wav");
                    let stopped = active.stop(&audio_path);
                    media_guard.resume();
                    let result = stopped.and_then(|stats| {
                        ensure_model()?;
                        env::set_var("GIGATYPE_MODEL", model_dir());
                        if transcriber.is_none() {
                            transcriber = Some(model::GigaAm::load_default()?);
                        }
                        let raw = transcriber.as_mut().unwrap().transcribe_file(&audio_path)?;
                        if raw.trim().is_empty() {
                            return Err(format!(
                                "Model returned empty text. Recording: {:.2} s; peak: {:.5}; RMS: {:.5}.",
                                stats.duration_seconds, stats.peak, stats.rms
                            ));
                        }
                        Ok(raw)
                    });
                    let _ = fs::remove_file(audio_path);
                    match result {
                        Ok(raw) => {
                            if calibration {
                                publish_calibration_result(Ok(raw));
                                continue;
                            }
                            let personalized = apply_personalization(&raw);
                            let text = postprocess(&personalized);
                            if !text.is_empty() {
                                save_history(&text);
                                if let Err(error) = insert_text(&text, target_window) {
                                    show_message(
                                        APP_NAME,
                                        &format!(
                                            "Текст распознан, но не вставлен:\n{error}\n\n{text}"
                                        ),
                                        true,
                                    );
                                }
                                unsafe { MessageBeep(MB_OK) };
                            } else {
                                show_message(
                                    APP_NAME,
                                    "Речь записана, но модель вернула пустой текст. Буфер обмена не изменён.",
                                    true,
                                );
                            }
                        }
                        Err(error) => {
                            if calibration {
                                publish_calibration_result(Err(error));
                            } else {
                                show_message(
                                    APP_NAME,
                                    &format!("Ошибка распознавания:\n{error}"),
                                    true,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fn publish_calibration_result(result: Result<String, String>) {
        if let Some(slot) = CALIBRATION_RESULT.get() {
            *slot.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(result);
        }
        let hwnd = APP_WINDOW.load(Ordering::Relaxed) as HWND;
        if !hwnd.is_null() {
            unsafe { PostMessageW(hwnd, WM_CALIBRATION_RESULT, 0, 0) };
        }
    }

    fn calibration_confidence(run: &CalibrationRun) -> f64 {
        if run.observations.is_empty() {
            return 0.0;
        }
        let start = run.observations.len().saturating_sub(8);
        let recent = &run.observations[start..];
        recent.iter().map(|item| item.score).sum::<f64>() / recent.len() as f64
    }

    fn calibration_similarity(expected: &str, recognized: &str) -> f64 {
        let left = normalize_calibration_text(expected);
        let right = normalize_calibration_text(recognized);
        let left: Vec<_> = left.split_whitespace().collect();
        let right: Vec<_> = right.split_whitespace().collect();
        if left.is_empty() {
            return 0.0;
        }
        let mut previous = vec![0_usize; right.len() + 1];
        let mut current = vec![0_usize; right.len() + 1];
        for left_word in &left {
            for (index, right_word) in right.iter().enumerate() {
                current[index + 1] = if left_word == right_word {
                    previous[index] + 1
                } else {
                    current[index].max(previous[index + 1])
                };
            }
            std::mem::swap(&mut previous, &mut current);
            current.fill(0);
        }
        2.0 * previous[right.len()] as f64 / (left.len() + right.len()) as f64
    }

    fn shuffled_calibration_phrases() -> Vec<String> {
        let mut phrases: Vec<_> = include_str!("../../calibration-phrases.txt")
            .lines()
            .map(str::trim)
            .filter(|line| !line.is_empty())
            .map(str::to_string)
            .collect();
        let mut seed = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos() as u64
            | 1;
        for index in (1..phrases.len()).rev() {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            phrases.swap(index, (seed as usize) % (index + 1));
        }
        phrases
    }

    unsafe fn update_calibration_ui(status: &str) {
        let run = CALIBRATION
            .get()
            .expect("calibration state is initialized")
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if run.active && run.position < run.phrases.len() {
            let confidence = calibration_confidence(&run) * 100.0;
            set_text(
                CALIBRATION_LABEL,
                &format!(
                    "{}\nПройдено фраз: {} из 40 · уверенность: {:.0}%",
                    run.phrases[run.position],
                    run.observations.len(),
                    confidence
                ),
            );
            set_text(CALIBRATION_BUTTON, "Остановить калибровку");
            ShowWindow(PROGRESS_BAR, SW_SHOW);
            SendMessageW(PROGRESS_BAR, PBM_SETRANGE32, 0, 40);
            SendMessageW(PROGRESS_BAR, PBM_SETPOS, run.observations.len().min(40), 0);
        } else {
            set_text(CALIBRATION_BUTTON, "Калибровать голос…");
            set_text(CALIBRATION_LABEL, status);
            ShowWindow(PROGRESS_BAR, SW_HIDE);
            SendMessageW(PROGRESS_BAR, PBM_SETRANGE32, 0, 100);
            SendMessageW(PROGRESS_BAR, PBM_SETPOS, 0, 0);
        }
        drop(run);
    }

    unsafe fn toggle_calibration() {
        if CALIBRATION_ACTIVE.load(Ordering::Relaxed) {
            CALIBRATION_ACTIVE.store(false, Ordering::Relaxed);
            if let Some(run) = CALIBRATION.get() {
                run.lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner())
                    .active = false;
            }
            update_calibration_ui("Калибровка остановлена. Предыдущий профиль сохранён.");
            return;
        }
        if RECORDING_ACTIVE.load(Ordering::Relaxed) {
            show_message(
                APP_NAME,
                "Сначала завершите текущую запись, затем начните калибровку.",
                false,
            );
            return;
        }
        if config_state().hotkey.is_none() {
            show_message(
                APP_NAME,
                "Сначала выберите кнопку для диктовки в настройках.",
                false,
            );
            return;
        }
        let phrases = shuffled_calibration_phrases();
        if phrases.is_empty() {
            show_message(APP_NAME, "Не найден список фраз для калибровки.", true);
            return;
        }
        if let Some(run) = CALIBRATION.get() {
            *run.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = CalibrationRun {
                active: true,
                phrases,
                position: 0,
                observations: Vec::new(),
            };
        }
        if let Some(result) = CALIBRATION_RESULT.get() {
            *result
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner()) = None;
        }
        CALIBRATION_ACTIVE.store(true, Ordering::Relaxed);
        update_calibration_ui("Нажмите выбранную кнопку, произнесите фразу и нажмите её ещё раз.");
    }

    fn save_calibration_profile(run: &CalibrationRun, confidence: f64) -> Result<(), String> {
        use std::collections::HashMap;

        let mut phrase_corrections = serde_json::Map::new();
        let mut word_corrections: HashMap<String, (String, u32)> = HashMap::new();
        for observation in &run.observations {
            let expected = normalize_calibration_text(&observation.expected);
            let recognized = normalize_calibration_text(&observation.recognized);
            if recognized.is_empty() || recognized == expected || observation.score < 0.55 {
                continue;
            }
            let count = phrase_corrections
                .get(&recognized)
                .and_then(|item: &serde_json::Value| item.get("count"))
                .and_then(serde_json::Value::as_u64)
                .unwrap_or_default()
                + 1;
            phrase_corrections.insert(
                recognized.clone(),
                serde_json::json!({"to": observation.expected, "count": count}),
            );
            let old_words: Vec<_> = recognized.split_whitespace().collect();
            let new_words: Vec<_> = expected.split_whitespace().collect();
            if old_words.len() == new_words.len() {
                for (source, target) in old_words.into_iter().zip(new_words) {
                    if source == target {
                        continue;
                    }
                    let correction = word_corrections
                        .entry(source.to_string())
                        .or_insert_with(|| (target.to_string(), 0));
                    correction.0 = target.to_string();
                    correction.1 += 1;
                }
            }
        }
        let word_corrections = word_corrections
            .into_iter()
            .map(|(source, (target, count))| {
                (source, serde_json::json!({"to": target, "count": count}))
            })
            .collect::<serde_json::Map<_, _>>();
        let observations = run
            .observations
            .iter()
            .map(|item| {
                serde_json::json!({
                    "expected": item.expected,
                    "recognized": item.recognized,
                    "score": item.score,
                })
            })
            .collect::<Vec<_>>();
        let profile = serde_json::json!({
            "version": 1,
            "method": "calibration-correction-v1",
            "samples": run.observations.len(),
            "confidence": confidence,
            "observations": observations,
            "phrase_corrections": phrase_corrections,
            "word_corrections": word_corrections,
        });
        let path = calibration_profile_path();
        let parent = path
            .parent()
            .ok_or_else(|| "не удалось определить папку профиля".to_string())?;
        fs::create_dir_all(parent).map_err(|error| error.to_string())?;
        let temporary = path.with_extension("json.tmp");
        let data = serde_json::to_vec_pretty(&profile).map_err(|error| error.to_string())?;
        fs::write(&temporary, data).map_err(|error| error.to_string())?;
        if path.exists() {
            fs::remove_file(&path).map_err(|error| error.to_string())?;
        }
        fs::rename(temporary, path).map_err(|error| error.to_string())
    }

    unsafe fn handle_calibration_result() {
        let result = CALIBRATION_RESULT.get().and_then(|slot| {
            slot.lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .take()
        });
        let Some(result) = result else {
            return;
        };
        let Some(state) = CALIBRATION.get() else {
            return;
        };
        let mut run = state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if !run.active {
            return;
        }
        let recognized = match result {
            Ok(text) => text,
            Err(error) => {
                set_text(
                    CALIBRATION_LABEL,
                    &format!("Запись не принята: {error}\nПовторите текущую фразу."),
                );
                return;
            }
        };
        let Some(expected) = run.phrases.get(run.position).cloned() else {
            return;
        };
        let score = calibration_similarity(&expected, &recognized);
        run.observations.push(CalibrationObservation {
            expected,
            recognized: recognized.clone(),
            score,
        });
        let completed = run.observations.len();
        let confidence = calibration_confidence(&run);
        let recent_good = run
            .observations
            .iter()
            .rev()
            .take(8)
            .filter(|item| item.score >= 0.70)
            .count();
        let enough = completed >= 12 && confidence >= 0.82 && recent_good >= 6;
        let finished = enough || completed >= 40;
        if finished {
            match save_calibration_profile(&run, confidence) {
                Ok(()) => {
                    run.active = false;
                    CALIBRATION_ACTIVE.store(false, Ordering::Relaxed);
                    set_text(CALIBRATION_BUTTON, "Калибровать голос…");
                    set_text(
                        CALIBRATION_LABEL,
                        &format!(
                            "Калибровка завершена: {completed} фраз, уверенность {:.0}%. Профиль сохранён локально.",
                            confidence * 100.0
                        ),
                    );
                    ShowWindow(PROGRESS_BAR, SW_HIDE);
                    SendMessageW(PROGRESS_BAR, PBM_SETRANGE32, 0, 100);
                    SendMessageW(PROGRESS_BAR, PBM_SETPOS, 0, 0);
                }
                Err(error) => {
                    set_text(
                        CALIBRATION_LABEL,
                        &format!("Не удалось сохранить профиль: {error}"),
                    );
                }
            }
            return;
        }
        run.position += 1;
        set_text(
            CALIBRATION_LABEL,
            &format!(
                "{}\nРаспознано: {} · совпадение {:.0}% · пройдено {} из 40 · уверенность {:.0}%",
                run.phrases[run.position],
                recognized,
                score * 100.0,
                completed,
                confidence * 100.0
            ),
        );
        SendMessageW(PROGRESS_BAR, PBM_SETRANGE32, 0, 40);
        SendMessageW(PROGRESS_BAR, PBM_SETPOS, completed, 0);
    }

    fn set_autostart(enabled: bool) -> Result<(), String> {
        unsafe {
            let key_path = wide("Software\\Microsoft\\Windows\\CurrentVersion\\Run");
            let mut key: HKEY = null_mut();
            let result = RegCreateKeyExW(
                HKEY_CURRENT_USER,
                key_path.as_ptr(),
                0,
                null_mut(),
                REG_OPTION_NON_VOLATILE,
                KEY_SET_VALUE,
                null(),
                &mut key,
                null_mut(),
            );
            if result != 0 {
                return Err(format!("не удалось открыть автозапуск: код {result}"));
            }
            let name = wide(APP_NAME);
            let result = if enabled {
                let exe = env::current_exe().map_err(|error| error.to_string())?;
                let command = wide(&format!("\"{}\" --background", exe.display()));
                RegSetValueExW(
                    key,
                    name.as_ptr(),
                    0,
                    REG_SZ,
                    command.as_ptr().cast(),
                    (command.len() * size_of::<u16>()) as u32,
                )
            } else {
                RegDeleteValueW(key, name.as_ptr())
            };
            RegCloseKey(key);
            if result == 0 || (!enabled && result == 2) {
                Ok(())
            } else {
                Err(format!("не удалось изменить автозапуск: код {result}"))
            }
        }
    }

    unsafe fn checked(control: HWND) -> bool {
        SendMessageW(control, BM_GETCHECK, 0, 0) == BST_CHECKED as isize
    }

    unsafe fn set_checked(control: HWND, value: bool) {
        SendMessageW(
            control,
            BM_SETCHECK,
            if value { BST_CHECKED } else { BST_UNCHECKED } as usize,
            0,
        );
    }

    unsafe fn set_text(control: HWND, value: &str) {
        SetWindowTextW(control, wide(value).as_ptr());
    }

    fn notify_tray(title: &str, message: &str) {
        if !config_state().notifications {
            return;
        }
        unsafe {
            let hwnd = APP_WINDOW.load(Ordering::Relaxed) as HWND;
            if hwnd.is_null() {
                return;
            }
            let mut icon: NOTIFYICONDATAW = zeroed();
            icon.cbSize = size_of::<NOTIFYICONDATAW>() as u32;
            icon.hWnd = hwnd;
            icon.uID = 1;
            icon.uFlags = NIF_INFO;
            let title = wide(title);
            let title_len = title
                .len()
                .saturating_sub(1)
                .min(icon.szInfoTitle.len() - 1);
            icon.szInfoTitle[..title_len].copy_from_slice(&title[..title_len]);
            let message = wide(message);
            let message_len = message.len().saturating_sub(1).min(icon.szInfo.len() - 1);
            icon.szInfo[..message_len].copy_from_slice(&message[..message_len]);
            icon.dwInfoFlags = NIIF_INFO;
            icon.Anonymous.uTimeout = 3500;
            Shell_NotifyIconW(NIM_MODIFY, &mut icon);
        }
    }

    unsafe fn save_current_config() {
        if let Err(error) = save_config(&config_state()) {
            show_message(
                APP_NAME,
                &format!("Не удалось сохранить настройки:\n{error}"),
                true,
            );
        }
    }

    unsafe fn register_saved_hotkey(hwnd: HWND) {
        let config = config_state().clone();
        if let Some(key) = config.hotkey {
            let modifiers = config.hotkey_modifiers;
            if RegisterHotKey(hwnd, HOTKEY_ID, MOD_NOREPEAT | modifiers, key) == 0 {
                set_text(STATUS_LABEL, "Эта клавиша уже занята другой программой");
            }
            if is_numpad_zero_key(key, &config.hotkey_name) {
                RegisterHotKey(
                    hwnd,
                    HOTKEY_NUMPAD_ALIAS_ID,
                    MOD_NOREPEAT | modifiers,
                    VK_NUMPAD0 as u32,
                );
            }
        }
    }

    fn is_numpad_zero_key(key: u32, key_name: &str) -> bool {
        key == VK_INSERT as u32 && key_name.ends_with("Num 0")
    }

    unsafe fn unregister_saved_hotkeys(hwnd: HWND) {
        UnregisterHotKey(hwnd, HOTKEY_ID);
        UnregisterHotKey(hwnd, HOTKEY_NUMPAD_ALIAS_ID);
    }

    unsafe fn add_tray_icon(hwnd: HWND) {
        let mut icon: NOTIFYICONDATAW = zeroed();
        icon.cbSize = size_of::<NOTIFYICONDATAW>() as u32;
        icon.hWnd = hwnd;
        icon.uID = 1;
        icon.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        icon.uCallbackMessage = WM_TRAY;
        icon.hIcon = app_icon();
        let tip = wide("Дьяк — двойной щелчок открывает настройки");
        let tip_len = tip.len().min(icon.szTip.len());
        icon.szTip[..tip_len].copy_from_slice(&tip[..tip_len]);
        Shell_NotifyIconW(NIM_ADD, &mut icon);
    }

    unsafe fn remove_tray_icon(hwnd: HWND) {
        let mut icon: NOTIFYICONDATAW = zeroed();
        icon.cbSize = size_of::<NOTIFYICONDATAW>() as u32;
        icon.hWnd = hwnd;
        icon.uID = 1;
        Shell_NotifyIconW(NIM_DELETE, &mut icon);
    }

    unsafe fn show_tray_menu(hwnd: HWND) {
        let menu = CreatePopupMenu();
        AppendMenuW(
            menu,
            MF_STRING,
            ID_TRAY_OPEN,
            wide("Открыть настройки").as_ptr(),
        );
        AppendMenuW(menu, MF_SEPARATOR, 0, null());
        AppendMenuW(menu, MF_STRING, ID_TRAY_EXIT, wide("Выход").as_ptr());
        let mut point: POINT = zeroed();
        GetCursorPos(&mut point);
        SetForegroundWindow(hwnd);
        TrackPopupMenu(menu, TPM_RIGHTBUTTON, point.x, point.y, 0, hwnd, null());
        DestroyMenu(menu);
    }

    unsafe extern "system" fn window_proc(
        hwnd: HWND,
        message: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        let taskbar_created = TASKBAR_CREATED_MESSAGE.load(Ordering::Relaxed);
        if taskbar_created != 0 && message == taskbar_created {
            remove_tray_icon(hwnd);
            add_tray_icon(hwnd);
            return 0;
        }
        match message {
            WM_CREATE => {
                APP_WINDOW.store(hwnd as isize, Ordering::Relaxed);
                let font = GetStockObject(DEFAULT_GUI_FONT);
                let create_box = |id, y, label: &str| {
                    let handle = CreateWindowExW(
                        0,
                        wide("BUTTON").as_ptr(),
                        wide(label).as_ptr(),
                        WS_CHILD | WS_VISIBLE | BS_AUTOCHECKBOX as u32 | WS_TABSTOP,
                        24,
                        y,
                        430,
                        28,
                        hwnd,
                        id as isize as _,
                        null_mut(),
                        null(),
                    );
                    SendMessageW(handle, WM_SETFONT, font as usize, 1);
                    handle
                };
                HOTKEY_BOX = create_box(ID_HOTKEY, 24, "Настроить кнопку для диктовки");
                AUTOSTART_BOX = create_box(
                    ID_AUTOSTART,
                    68,
                    "Запускать автоматически при включении компьютера",
                );
                HIDE_BOX = create_box(ID_HIDE, 112, "Не показывать окно в дальнейшем");
                NOTIFICATIONS_BOX =
                    create_box(ID_NOTIFICATIONS, 156, "Показывать всплывающие уведомления");
                CALIBRATION_BUTTON = CreateWindowExW(
                    0,
                    wide("BUTTON").as_ptr(),
                    wide("Калибровать голос…").as_ptr(),
                    WS_CHILD | WS_VISIBLE | WS_TABSTOP | BS_PUSHBUTTON as u32,
                    26,
                    198,
                    190,
                    30,
                    hwnd,
                    ID_CALIBRATION as isize as _,
                    null_mut(),
                    null(),
                );
                SendMessageW(CALIBRATION_BUTTON, WM_SETFONT, font as usize, 1);
                CALIBRATION_LABEL = CreateWindowExW(
                    0,
                    wide("STATIC").as_ptr(),
                    wide("Калибровка использует выбранную кнопку диктовки.").as_ptr(),
                    WS_CHILD | WS_VISIBLE,
                    26,
                    237,
                    430,
                    68,
                    hwnd,
                    null_mut(),
                    null_mut(),
                    null(),
                );
                SendMessageW(CALIBRATION_LABEL, WM_SETFONT, font as usize, 1);
                STATUS_LABEL = CreateWindowExW(
                    0,
                    wide("STATIC").as_ptr(),
                    wide("Настройки сохраняются автоматически").as_ptr(),
                    WS_CHILD | WS_VISIBLE,
                    26,
                    312,
                    430,
                    42,
                    hwnd,
                    ID_STATUS as isize as _,
                    null_mut(),
                    null(),
                );
                SendMessageW(STATUS_LABEL, WM_SETFONT, font as usize, 1);
                PROGRESS_BAR = CreateWindowExW(
                    0,
                    PROGRESS_CLASSW,
                    null(),
                    WS_CHILD | PBS_SMOOTH,
                    26,
                    365,
                    430,
                    22,
                    hwnd,
                    null_mut(),
                    null_mut(),
                    null(),
                );
                SendMessageW(PROGRESS_BAR, PBM_SETRANGE32, 0, 100);
                VERSION_LABEL = CreateWindowExW(
                    0,
                    wide("STATIC").as_ptr(),
                    wide(&format!("Версия: {}", env!("CARGO_PKG_VERSION"))).as_ptr(),
                    WS_CHILD | WS_VISIBLE,
                    26,
                    401,
                    430,
                    22,
                    hwnd,
                    ID_VERSION as isize as _,
                    null_mut(),
                    null(),
                );
                SendMessageW(VERSION_LABEL, WM_SETFONT, font as usize, 1);
                {
                    let config = config_state();
                    set_checked(HOTKEY_BOX, config.hotkey.is_some());
                    set_checked(AUTOSTART_BOX, config.autostart);
                    set_checked(HIDE_BOX, config.hide_window);
                    set_checked(NOTIFICATIONS_BOX, config.notifications);
                    if config.hotkey.is_some() {
                        set_text(
                            STATUS_LABEL,
                            &format!("Кнопка диктовки: {}", config.hotkey_name),
                        );
                    }
                }
                register_saved_hotkey(hwnd);
                add_tray_icon(hwnd);
                0
            }
            WM_COMMAND => {
                let id = (wparam & 0xffff) as i32;
                match id {
                    ID_HOTKEY => {
                        if checked(HOTKEY_BOX) {
                            AWAITING_KEY = true;
                            SetFocus(hwnd);
                            set_text(
                                STATUS_LABEL,
                                "Нажмите клавишу, которой хотите включать и выключать диктовку…",
                            );
                        } else {
                            AWAITING_KEY = false;
                            unregister_saved_hotkeys(hwnd);
                            {
                                let mut config = config_state();
                                config.hotkey = None;
                                config.hotkey_modifiers = 0;
                                config.hotkey_name.clear();
                            }
                            set_text(STATUS_LABEL, "Кнопка диктовки отключена");
                            save_current_config();
                        }
                    }
                    ID_AUTOSTART => {
                        let enabled = checked(AUTOSTART_BOX);
                        match set_autostart(enabled) {
                            Ok(()) => {
                                config_state().autostart = enabled;
                                save_current_config();
                            }
                            Err(error) => {
                                set_checked(AUTOSTART_BOX, !enabled);
                                show_message(APP_NAME, &error, true);
                            }
                        }
                    }
                    ID_HIDE => {
                        config_state().hide_window = checked(HIDE_BOX);
                        save_current_config();
                    }
                    ID_NOTIFICATIONS => {
                        config_state().notifications = checked(NOTIFICATIONS_BOX);
                        save_current_config();
                    }
                    ID_CALIBRATION => toggle_calibration(),
                    x if x as usize == ID_TRAY_OPEN => {
                        ShowWindow(hwnd, SW_SHOW);
                        SetForegroundWindow(hwnd);
                    }
                    x if x as usize == ID_TRAY_EXIT => {
                        DestroyWindow(hwnd);
                    }
                    _ => {}
                }
                0
            }
            WM_KEYDOWN if AWAITING_KEY => {
                let key = wparam as u32;
                if [
                    VK_SHIFT as u32,
                    VK_LSHIFT as u32,
                    VK_RSHIFT as u32,
                    VK_CONTROL as u32,
                    VK_LCONTROL as u32,
                    VK_RCONTROL as u32,
                    VK_MENU as u32,
                    VK_LMENU as u32,
                    VK_RMENU as u32,
                    VK_LWIN as u32,
                    VK_RWIN as u32,
                ]
                .contains(&key)
                {
                    return 0;
                }
                let modifiers = match modifier_mask_for_pressed_keys() {
                    Ok(modifiers) => modifiers,
                    Err(error) => {
                        set_text(STATUS_LABEL, &error);
                        return 0;
                    }
                };
                unregister_saved_hotkeys(hwnd);
                if RegisterHotKey(hwnd, HOTKEY_ID, MOD_NOREPEAT | modifiers, key) == 0 {
                    set_text(STATUS_LABEL, "Эта клавиша уже занята — нажмите другую");
                    return 0;
                }
                let mut name = [0_u16; 64];
                let scan = ((lparam >> 16) & 0xff) as i32;
                let length = GetKeyNameTextW(scan << 16, name.as_mut_ptr(), name.len() as i32);
                let key_name = if length > 0 {
                    String::from_utf16_lossy(&name[..length as usize])
                } else {
                    format!("VK {key}")
                };
                if is_numpad_zero_key(key, &key_name) {
                    RegisterHotKey(
                        hwnd,
                        HOTKEY_NUMPAD_ALIAS_ID,
                        MOD_NOREPEAT | modifiers,
                        VK_NUMPAD0 as u32,
                    );
                }
                let hotkey_name = hotkey_name(&key_name, modifiers);
                {
                    let mut config = config_state();
                    config.hotkey = Some(key);
                    config.hotkey_modifiers = modifiers;
                    config.hotkey_name = hotkey_name.clone();
                }
                AWAITING_KEY = false;
                save_current_config();
                set_text(STATUS_LABEL, &format!("Кнопка диктовки: {hotkey_name}"));
                0
            }
            WM_HOTKEY if wparam as i32 == HOTKEY_ID || wparam as i32 == HOTKEY_NUMPAD_ALIAS_ID => {
                if let Some(worker) = WORKER.get() {
                    let _ = worker.send(WorkerCommand::Toggle {
                        target_window: GetForegroundWindow() as isize,
                        calibration: CALIBRATION_ACTIVE.load(Ordering::Relaxed),
                    });
                }
                0
            }
            WM_CALIBRATION_RESULT => {
                handle_calibration_result();
                0
            }
            WM_DOWNLOAD_PROGRESS => {
                if let Some(state) = DOWNLOAD_PROGRESS.get() {
                    let progress = state
                        .lock()
                        .unwrap_or_else(|poisoned| poisoned.into_inner())
                        .clone();
                    if IsWindowVisible(PROGRESS_BAR) == 0 {
                        DOWNLOAD_WINDOW_WAS_HIDDEN = IsWindowVisible(hwnd) == 0;
                    }
                    ShowWindow(PROGRESS_BAR, SW_SHOW);
                    SendMessageW(
                        PROGRESS_BAR,
                        PBM_SETPOS,
                        progress.percent.min(100) as usize,
                        0,
                    );
                    let message = if progress.checking {
                        "Проверка файлов модели…".to_string()
                    } else {
                        let downloaded_mib = progress.downloaded as f64 / 1_048_576.0;
                        let total_mib = progress.total.max(1) as f64 / 1_048_576.0;
                        let eta = progress
                            .eta_seconds
                            .map(format_eta)
                            .unwrap_or_else(|| "расчёт…".into());
                        format!(
                            "Загрузка модели: {}% — {:.1} / {:.1} MiB — осталось {eta}",
                            progress.percent, downloaded_mib, total_mib
                        )
                    };
                    set_text(STATUS_LABEL, &message);
                    ShowWindow(hwnd, SW_SHOWNOACTIVATE);
                }
                0
            }
            WM_DOWNLOAD_FINISHED => {
                ShowWindow(PROGRESS_BAR, SW_HIDE);
                if wparam != 0 {
                    set_text(STATUS_LABEL, "Модель загружена. Распознавание…");
                } else {
                    set_text(STATUS_LABEL, "Ошибка загрузки модели");
                }
                if DOWNLOAD_WINDOW_WAS_HIDDEN {
                    ShowWindow(hwnd, SW_HIDE);
                }
                DOWNLOAD_WINDOW_WAS_HIDDEN = false;
                0
            }
            WM_CLOSE => {
                ShowWindow(hwnd, SW_HIDE);
                0
            }
            WM_TRAY => {
                match lparam as u32 {
                    WM_LBUTTONDBLCLK => {
                        ShowWindow(hwnd, SW_SHOW);
                        SetForegroundWindow(hwnd);
                    }
                    WM_RBUTTONUP => show_tray_menu(hwnd),
                    _ => {}
                }
                0
            }
            WM_DESTROY => {
                APP_WINDOW.store(0, Ordering::Relaxed);
                remove_tray_icon(hwnd);
                unregister_saved_hotkeys(hwnd);
                if let Some(worker) = WORKER.get() {
                    let _ = worker.send(WorkerCommand::Quit);
                }
                PostQuitMessage(0);
                0
            }
            _ => DefWindowProcW(hwnd, message, wparam, lparam),
        }
    }

    pub fn run() -> Result<(), String> {
        let Some(_instance) = acquire_single_instance()? else {
            return Ok(());
        };
        CONFIG
            .set(Mutex::new(load_config()))
            .map_err(|_| "конфигурация уже инициализирована".to_string())?;
        CALIBRATION
            .set(Mutex::new(CalibrationRun::default()))
            .map_err(|_| "калибровка уже инициализирована".to_string())?;
        CALIBRATION_RESULT
            .set(Mutex::new(None))
            .map_err(|_| "результат калибровки уже инициализирован".to_string())?;
        let (worker, commands) = mpsc::channel();
        WORKER
            .set(worker)
            .map_err(|_| "фоновый обработчик уже инициализирован".to_string())?;
        thread::spawn(move || worker_loop(commands));
        unsafe {
            let controls = INITCOMMONCONTROLSEX {
                dwSize: size_of::<INITCOMMONCONTROLSEX>() as u32,
                dwICC: ICC_PROGRESS_CLASS,
            };
            if InitCommonControlsEx(&controls) == 0 {
                return Err("не удалось инициализировать индикатор загрузки".into());
            }
            let instance: HINSTANCE = GetModuleHandleW(null());
            TASKBAR_CREATED_MESSAGE.store(
                RegisterWindowMessageW(wide("TaskbarCreated").as_ptr()),
                Ordering::Relaxed,
            );
            let class_name = wide(WINDOW_CLASS);
            let window_class = WNDCLASSW {
                style: CS_HREDRAW | CS_VREDRAW,
                lpfnWndProc: Some(window_proc),
                hInstance: instance,
                hIcon: app_icon(),
                hCursor: LoadCursorW(null_mut(), IDC_ARROW),
                hbrBackground: (COLOR_WINDOW + 1) as HBRUSH,
                lpszClassName: class_name.as_ptr(),
                ..zeroed()
            };
            if RegisterClassW(&window_class) == 0 {
                return Err("не удалось зарегистрировать окно".into());
            }
            let hwnd = CreateWindowExW(
                0,
                class_name.as_ptr(),
                wide("Дьяк — локальная диктовка").as_ptr(),
                WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX,
                CW_USEDEFAULT,
                CW_USEDEFAULT,
                500,
                455,
                null_mut(),
                null_mut(),
                instance,
                null(),
            );
            if hwnd.is_null() {
                return Err("не удалось создать окно".into());
            }
            let start_hidden =
                env::args().any(|arg| arg == "--background") || config_state().hide_window;
            ShowWindow(hwnd, if start_hidden { SW_HIDE } else { SW_SHOW });
            UpdateWindow(hwnd);
            let mut message: MSG = zeroed();
            while GetMessageW(&mut message, null_mut(), 0, 0) > 0 {
                TranslateMessage(&message);
                DispatchMessageW(&message);
            }
        }
        Ok(())
    }
}

#[cfg(target_os = "windows")]
fn main() {
    if let Err(error) = app::run() {
        let title: Vec<u16> = "Дьяк\0".encode_utf16().collect();
        let message: Vec<u16> = format!("{error}\0").encode_utf16().collect();
        unsafe {
            windows_sys::Win32::UI::WindowsAndMessaging::MessageBoxW(
                std::ptr::null_mut(),
                message.as_ptr(),
                title.as_ptr(),
                windows_sys::Win32::UI::WindowsAndMessaging::MB_OK
                    | windows_sys::Win32::UI::WindowsAndMessaging::MB_ICONERROR,
            );
        }
    }
}
